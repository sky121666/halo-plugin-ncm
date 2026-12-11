package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.LikelyCause;
import cn.sky.music.spi.model.MediaModels.PlayFailure;
import cn.sky.music.spi.model.MediaModels.PlayFailureReason;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.TrialWindow;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class PlaybackResponseContractTest {

    private static final String PROVIDER = "play-fixture";
    private static final String KUGOU_HASH = "0123456789abcdef0123456789abcdef";
    private static final String BINDING = "kugou-play-fixture-binding";
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private WebTestClient client;
    private WebTestClient kugouBound;
    private MusicProvider.SafeHttpClient upstream;

    @BeforeEach
    void setUp() {
        var fake = new FakeExtensionClient();
        MusicProvider.MusicClock clock = () -> NOW;
        MusicProvider.SafeHttpClient fixtureHttp = request -> upstream.execute(request);
        var registry = new ProviderRegistry(List.of(new PlaybackFixture(),
            new NeteaseProvider(fixtureHttp, clock), new KugouProvider(fixtureHttp, clock)));
        var secrets = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
        var pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "test-node");
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        MusicProvider.SafeHttpClient noOutbound = request -> Mono.error(new AssertionError("Unexpected outbound HTTP"));
        var router = new MusicFrontstageRouter(registry, pools, access,
            new MediaProxyHandler(access, guard, settings, noOutbound), guard, settings,
            new RateLimiter(1024, clock), fake.client());
        client = WebTestClient.bindToRouterFunction(router.musicV1Routes()).build();

        var user = new User();
        var metadata = new Metadata();
        metadata.setName("listener");
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        secrets.createImmutable(new V1SecretStore.SecretMeta("kugou-play-fixture", "kugou", "cred", owner, null,
            null, false, null), Map.of("userid", "12345", "token", "fixture-only")).block();
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName("kugou-play-fixture");
        binding.setBindingId(BINDING);
        var pool = pools.getOrCreatePool("kugou").block();
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.ALL);
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();
        var auth = new UsernamePasswordAuthenticationToken("listener", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        kugouBound = WebTestClient.bindToRouterFunction(router.musicV1Routes()).webFilter((exchange, chain) ->
            chain.filter(exchange).contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
    }

    @Test
    void distinguishesLegacyEmptyStreamFromRetryableResolutionOnThePublicRoute() {
        request("empty").expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.status").isEqualTo("UNAVAILABLE")
            .jsonPath("$.failure.reason").isEqualTo("NO_AUDIO")
            .jsonPath("$.failure.likelyCause").doesNotExist()
            .jsonPath("$.url").doesNotHaveJsonPath();
        request("temporary").expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("UPSTREAM_ERROR")
            .jsonPath("$.failure.reason").isEqualTo("UPSTREAM_ERROR")
            .jsonPath("$.url").doesNotHaveJsonPath();
    }

    @Test
    void preservesHttpErrorsAndTheUpstreamRetryDelayOnThePublicRoute() {
        request("expired").expectStatus().isUnauthorized().expectBody()
            .jsonPath("$.error").isEqualTo("auth_expired");
        request("forbidden").expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("forbidden");
        request("limited").expectStatus().isEqualTo(429)
            .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "7")
            .expectBody().jsonPath("$.error").isEqualTo("rate_limited")
            .jsonPath("$.retryAfterSeconds").isEqualTo(7);
        request("upstream").expectStatus().isEqualTo(503).expectBody()
            .jsonPath("$.error").isEqualTo("upstream_unavailable");
    }

    @Test
    void emitsOnlyKnownFactsAndNoDeliveryForRefusals() {
        request("taken-down").expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("UNAVAILABLE")
            .jsonPath("$.failure.reason").isEqualTo("TAKEN_DOWN")
            .jsonPath("$.url").doesNotHaveJsonPath();
        request("guess").expectStatus().isOk().expectBody()
            .jsonPath("$.failure.reason").isEqualTo("NO_AUDIO")
            .jsonPath("$.failure.likelyCause").isEqualTo("SUBSCRIPTION");
        request("limited-resolution").expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("RATE_LIMITED")
            .jsonPath("$.failure.reason").isEqualTo("RATE_LIMITED")
            .jsonPath("$.failure.retryAfterSeconds").isEqualTo(4)
            .jsonPath("$.url").doesNotHaveJsonPath();
    }

    @Test
    void deliversFullAndTrialWithTheLegacyFieldsAndKeepsAnUnknownClipStartNull() {
        request("full").expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("FULL")
            .jsonPath("$.requestedQuality").isEqualTo("lossless")
            .jsonPath("$.actualQuality").isEqualTo("exhigh")
            .jsonPath("$.url").isEqualTo("https://media.example.test/full.m4a")
            .jsonPath("$.failure").doesNotHaveJsonPath();
        request("trial").expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("TRIAL")
            .jsonPath("$.url").isEqualTo("https://media.example.test/trial.m4a")
            .jsonPath("$.trial.originStartMs").isEqualTo(12_000)
            .jsonPath("$.trial.originEndMs").isEqualTo(42_000)
            .jsonPath("$.trial.durationMs").isEqualTo(30_000)
            .jsonPath("$.failure").doesNotHaveJsonPath();
        request("trial-unknown").expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("TRIAL")
            .jsonPath("$.trial.originStartMs").hasJsonPath()
            .jsonPath("$.trial.originStartMs").isEmpty()
            .jsonPath("$.trial.durationMs").isEqualTo(30_000);
    }

    @ParameterizedTest
    @CsvSource({"1, SUBSCRIPTION", "4, PURCHASE", "8,", "0,"})
    void neteaseEntitlementResponseCarriesOnlyAnEvidenceBasedPossibleCause(int fee, String likelyCause) {
        upstream = request -> {
            if (request.url().endsWith("/weapi/register/anonimous")) return reply("{\"code\":200,\"musicA\":\"fixture\"}");
            if (request.url().endsWith("/eapi/song/enhance/player/url/v1")) {
                return reply("""
                    {"code":200,"data":[{"id":222,"url":null,"code":-110,"fee":%d}]}
                    """.formatted(fee));
            }
            throw new AssertionError(request.url());
        };
        var ref = new ResourceRef("netease", null, ResourceKind.TRACK, "222");
        var result = client.get().uri("/music/v1/play/" + ResourceRefCodec.encode(ref)).exchange()
            .expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("UNAVAILABLE")
            .jsonPath("$.failure.reason").isEqualTo("ENTITLEMENT_REQUIRED")
            .jsonPath("$.failure.upstreamCode").isEqualTo(-110)
            .jsonPath("$.url").doesNotHaveJsonPath();
        if (likelyCause == null) result.jsonPath("$.failure.likelyCause").doesNotHaveJsonPath();
        else result.jsonPath("$.failure.likelyCause").isEqualTo(likelyCause);
    }

    @ParameterizedTest
    @CsvSource({"-701", "200"})
    void neteaseMissingStreamCarriesTheTrackCodeWithoutInferringMembership(int code) {
        upstream = neteaseTrackReply("""
            {"code":200,"data":[{"id":222,"url":null,"code":%d,"fee":1}]}
            """.formatted(code));
        client.get().uri(playPath("netease", "222")).exchange()
            .expectStatus().isOk().expectBody()
            .jsonPath("$.failure.reason").isEqualTo("NO_AUDIO")
            .jsonPath("$.failure.upstreamCode").isEqualTo(code)
            .jsonPath("$.failure.likelyCause").doesNotHaveJsonPath()
            .jsonPath("$.url").doesNotHaveJsonPath();
    }

    @ParameterizedTest
    @CsvSource({"401,403,rebind_required", "403,403,forbidden", "429,429,rate_limited", "503,503,upstream_unavailable"})
    void neteaseKnownTrackRejectionsKeepTheirErrorSemanticsAndCode(int code, int httpStatus, String error) {
        upstream = neteaseTrackReply("""
            {"code":200,"data":[{"id":222,"url":null,"code":%d,"fee":1}]}
            """.formatted(code));
        client.get().uri(playPath("netease", "222")).exchange().expectStatus().isEqualTo(httpStatus).expectBody()
            .jsonPath("$.error").isEqualTo(error)
            .jsonPath("$.upstreamCode").isEqualTo(code)
            .jsonPath("$.url").doesNotHaveJsonPath();
    }

    @Test
    void kugouKeepsAnObservedBusinessRejectionAfterLaterQualitiesAlsoHaveNoUrl() {
        List<String> queries = new ArrayList<>();
        upstream = request -> {
            var uri = URI.create(request.url());
            assertThat(uri.getPath()).isEqualTo("/v5/url");
            queries.add(uri.getQuery());
            return reply(uri.getQuery().contains("quality=flac")
                ? "{\"status\":0,\"error_code\":42701,\"url\":[]}"
                : "{\"status\":1,\"error_code\":0,\"url\":[]}");
        };

        client.get().uri(playPath("kugou", KUGOU_HASH) + "?quality=lossless").exchange()
            .expectStatus().isEqualTo(502).expectBody()
            .jsonPath("$.error").isEqualTo("protocol_error")
            .jsonPath("$.upstreamCode").isEqualTo(42701)
            .jsonPath("$.url").doesNotHaveJsonPath();
        assertThat(queries).satisfiesExactly(
            query -> assertThat(query).contains("quality=flac", "IsFreePart=0"),
            query -> assertThat(query).contains("quality=320", "IsFreePart=0"),
            query -> assertThat(query).contains("quality=128", "IsFreePart=0"),
            query -> assertThat(query).contains("quality=128", "IsFreePart=1"));
    }

    @Test
    void kugouStillDeliversALowerQualityFullStreamAfterAnEarlierBusinessRejection() {
        List<String> queries = new ArrayList<>();
        upstream = request -> {
            var uri = URI.create(request.url());
            assertThat(uri.getPath()).isEqualTo("/v5/url");
            queries.add(uri.getQuery());
            return reply(uri.getQuery().contains("quality=flac") ? "{\"status\":0,\"errcode\":\"42701\"}" : """
                {"status":1,"url":["https://fs.w.kugou.com/fixture.mp3"],"extName":"mp3","bitRate":320000}
                """);
        };

        client.get().uri(playPath("kugou", KUGOU_HASH) + "?quality=lossless").exchange()
            .expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("FULL")
            .jsonPath("$.actualQuality").isEqualTo("exhigh")
            .jsonPath("$.url").isEqualTo("https://fs.w.kugou.com/fixture.mp3")
            .jsonPath("$.failure").doesNotHaveJsonPath();
        assertThat(queries).satisfiesExactly(
            query -> assertThat(query).contains("quality=flac", "IsFreePart=0"),
            query -> assertThat(query).contains("quality=320", "IsFreePart=0"));
    }

    @Test
    void kugouEmptyStreamsCarryTheStatusAndOnlyGuestsSeeThePossibleBindingHint() {
        List<Boolean> boundRequests = new ArrayList<>();
        upstream = request -> {
            var uri = URI.create(request.url());
            assertThat(uri.getPath()).isEqualTo("/v5/url");
            boundRequests.add(uri.getQuery().contains("userid=12345"));
            return reply("{\"status\":3,\"errcode\":\"0\",\"url\":[]}");
        };
        String path = playPath("kugou", KUGOU_HASH);
        client.get().uri(path).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.failure.reason").isEqualTo("NO_AUDIO")
            .jsonPath("$.failure.upstreamCode").isEqualTo(3)
            .jsonPath("$.failure.likelyCause").isEqualTo("SIGN_IN")
            .jsonPath("$.url").doesNotHaveJsonPath();
        kugouBound.get().uri(path + "?expectedBindingId=" + BINDING).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.identityKind").isEqualTo("USER")
            .jsonPath("$.failure.reason").isEqualTo("NO_AUDIO")
            .jsonPath("$.failure.upstreamCode").isEqualTo(3)
            .jsonPath("$.failure.likelyCause").doesNotHaveJsonPath();
        kugouBound.get().uri(path + "?expectedBindingId=old-binding").exchange().expectStatus().isUnauthorized();
        assertThat(boundRequests).containsExactly(false, false, true, true);
    }

    @Test
    void neteaseCatalogKeepsTheConfirmedTakedownLabelAlongsideLegacyAvailability() {
        upstream = request -> {
            if (request.url().endsWith("/weapi/register/anonimous")) return reply("{\"code\":200,\"musicA\":\"fixture\"}");
            if (request.url().endsWith("/weapi/v3/song/detail")) {
                return reply("""
                    {"code":200,"songs":[{"id":11,"name":"Removed","noCopyrightRcmd":{"typeDesc":"版权到期"}},
                                       {"id":12,"name":"Restricted","noCopyrightRcmd":{"typeDesc":"不应显示"}},
                                       {"id":13,"name":"Normal"}],
                     "privileges":[{"id":11,"st":-200,"pl":0,"cs":false},
                                   {"id":12,"st":-1,"fee":4},{"id":13,"st":0,"fee":0}]}
                    """);
            }
            throw new AssertionError(request.url());
        };
        client.get().uri("/music/v1/tracks/netease?id=11&id=12&id=13").exchange()
            .expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].availabilityHint").isEqualTo("TAKEN_DOWN")
            .jsonPath("$.items[0].metadata.availabilityLabel").isEqualTo("版权到期")
            .jsonPath("$.items[0].metadata.pageUrl").isEqualTo("https://music.163.com/#/song?id=11")
            .jsonPath("$.items[1].availabilityHint").isEqualTo("UNAVAILABLE")
            .jsonPath("$.items[1].metadata.availabilityLabel").doesNotHaveJsonPath()
            .jsonPath("$.items[1].opaqueIds.fee").isEqualTo("4")
            .jsonPath("$.items[2].availabilityHint").isEqualTo("FREE_FULL");
    }

    @Test
    void kugouCollectionExposesAnExplicitBusinessRefusalWithoutInferringPrivacy() {
        String path = "/music/v1/catalog/" + ResourceRefCodec.encode(
            new ResourceRef("kugou", null, ResourceKind.PLAYLIST, "collection_3_123_4_0"));
        upstream = request -> reply("{\"status\":0,\"error_code\":34201,\"data\":{}}");
        client.get().uri(path).exchange().expectStatus().isEqualTo(502).expectBody()
            .jsonPath("$.error").isEqualTo("protocol_error")
            .jsonPath("$.upstreamCode").isEqualTo(34201);
        upstream = request -> reply("{\"status\":0,\"error_code\":true,\"data\":{}}");
        client.get().uri(path).exchange().expectStatus().isEqualTo(502).expectBody()
            .jsonPath("$.error").isEqualTo("protocol_error")
            .jsonPath("$.upstreamCode").doesNotHaveJsonPath();
        upstream = request -> reply("{\"status\":0,\"error_code\":20010}");
        client.get().uri(path).exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("forbidden");
        upstream = request -> reply("{\"status\":1,\"data\":{\"list_info\":{\"name\":\"Public empty\"},\"songs\":[]}}");
        client.get().uri(path).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.summary.title").isEqualTo("Public empty")
            .jsonPath("$.tracks").isEmpty();
    }

    private static Mono<MusicProvider.SafeHttpClient.Response> reply(String body) {
        return Mono.just(new MusicProvider.SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private static MusicProvider.SafeHttpClient neteaseTrackReply(String body) {
        return request -> {
            if (request.url().endsWith("/weapi/register/anonimous")) return reply("{\"code\":200,\"musicA\":\"fixture\"}");
            if (request.url().endsWith("/eapi/song/enhance/player/url/v1")) return reply(body);
            throw new AssertionError(request.url());
        };
    }

    private static String playPath(String provider, String id) {
        return "/music/v1/play/" + ResourceRefCodec.encode(new ResourceRef(provider, null, ResourceKind.TRACK, id));
    }

    private WebTestClient.ResponseSpec request(String id) {
        return client.get().uri(playPath(PROVIDER, id) + "?quality=lossless").exchange();
    }

    private static final class PlaybackFixture implements MusicProvider, MusicProvider.PlaybackCapability {
        @Override
        public ProviderDescriptor descriptor() {
            return new ProviderDescriptor(PROVIDER, "Playback fixture", new Badge("P", "#111111"), 1, "audio",
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM,
                Set.of(CapabilityFamily.PLAYBACK), List.of(), Set.of(), false, List.of());
        }

        @Override
        public Set<Operation> operations() {
            return Set.of(Operation.PLAYBACK);
        }

        @Override
        public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String quality) {
            return switch (trackId) {
                case "empty" -> Mono.just(PlayResolution.unavailable(quality, ctx.identityKind(), "No URL"));
                case "temporary" -> Mono.just(new PlayResolution(PlayStatus.UPSTREAM_ERROR, null, null,
                    quality, null, null, null, 0, null, null, ctx.identityKind(), "Temporary failure"));
                case "taken-down" -> Mono.just(PlayResolution.unavailable(quality, ctx.identityKind(), "Track removed",
                    PlayFailureReason.TAKEN_DOWN));
                case "guess" -> Mono.just(PlayResolution.unavailable(quality, ctx.identityKind(), "No URL",
                    new PlayFailure(PlayFailureReason.NO_AUDIO, LikelyCause.SUBSCRIPTION, null)));
                case "limited-resolution" -> Mono.just(new PlayResolution(PlayStatus.RATE_LIMITED, null, null,
                    quality, null, null, null, 0, null, null, ctx.identityKind(), "Rate limited",
                    new PlayFailure(PlayFailureReason.RATE_LIMITED, null, 4L)));
                case "expired" -> Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "Session expired"));
                case "forbidden" -> Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Access denied"));
                case "limited" -> Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED,
                    "Playback rate limited", Duration.ofSeconds(7), null));
                case "upstream" -> Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Upstream unavailable"));
                case "full" -> delivered(ctx, trackId, quality, null);
                case "trial" -> delivered(ctx, trackId, quality, new TrialWindow(12_000L, 42_000L, 30_000L));
                case "trial-unknown" -> delivered(ctx, trackId, quality, new TrialWindow(null, null, 30_000L));
                default -> Mono.error(new AssertionError("Unknown playback fixture: " + trackId));
            };
        }

        private Mono<PlayResolution> delivered(CallerContext ctx, String id, String quality, TrialWindow trial) {
            return Mono.just(new PlayResolution(trial == null ? PlayStatus.FULL : PlayStatus.TRIAL,
                new DirectHttpsUrl("https://media.example.test/" + id + ".m4a", true), trial,
                quality, "exhigh", "aac", "m4a", 256_000, null, NOW.plusSeconds(60), ctx.identityKind(), null));
        }
    }
}
