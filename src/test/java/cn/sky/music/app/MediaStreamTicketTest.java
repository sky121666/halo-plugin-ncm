package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.legacy.LegacyNcmCardAdapter;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * 伪时钟下验证：已接受的音频流跨票据过期继续，新 Range 用过期票据仍 401，
 * 撤权在轮询时限内生效，30 分钟硬上限仍然有效。
 */
class MediaStreamTicketTest {

    private static final String PLAYLIST_ID = "stream-pl";
    private static final String TRACK_ID = "stream-track";

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-08T12:00:00Z"));
    private final MusicProvider.MusicClock clock = now::get;
    private FakeExtensionClient fake;
    private AccountPoolService poolService;
    private V1SecretStore secretStore;
    private MusicAccessService access;
    private MediaTicketService tickets;
    private ProviderRegistry registry;
    private String serverId;
    private Sinks.Many<byte[]> chunks;
    private final AtomicReference<Runnable> streamCloser = new AtomicReference<>();
    private final java.util.concurrent.CountDownLatch streamStarted = new java.util.concurrent.CountDownLatch(1);
    private WebTestClient web;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");

        chunks = Sinks.many().unicast().onBackpressureBuffer();
        SafeHttpClient http = new SafeHttpClient() {
            @Override
            public Mono<Response> execute(Request request) {
                if (request.url().contains("getPlaylist")) {
                    return Mono.just(playlist(TRACK_ID));
                }
                if (request.url().contains("getSong")) {
                    String rawId = UriComponentsBuilder.fromUriString(request.url()).build()
                        .getQueryParams().getFirst("id");
                    String id = URLDecoder.decode(rawId, StandardCharsets.UTF_8);
                    return Mono.just(jsonResponse("""
                        {"subsonic-response":{"status":"ok","song":{"id":"%s","suffix":"mp3","contentType":"audio/mpeg","bitRate":320}}}
                        """.formatted(id)));
                }
                return Mono.just(new Response(404, Map.of(), new byte[0]));
            }

            @Override
            public <T> Mono<T> executeStream(Request request, Function<StreamResponse, Mono<T>> handler) {
                streamStarted.countDown();
                Runnable closer = () -> streamCloser.get().run();
                streamCloser.set(() -> {});
                return handler.apply(new StreamResponse(206,
                    Map.of("Content-Type", List.of("audio/mpeg"), "Content-Range", List.of("bytes 0-7/100")),
                    chunks.asFlux(), closer));
            }
        };

        registry = new ProviderRegistry(List.of(new SubsonicProvider(http, clock)));
        tickets = new MediaTicketService(MediaTicketService.randomKey(), clock);
        access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);
        serverId = UUID.randomUUID().toString();
        registerShowcase(serverId);
        publishPlaylist(serverId);
        web = frontend(access, http, Duration.ofMillis(50), Duration.ofMinutes(30));
    }

    @Test
    void acceptedStreamContinuesPastTicketExpiryButNewRangeStillNeedsAFreshTicket() throws Exception {
        String url = playUrl();
        var body = fetchAsync(url, "bytes=0-3");
        assertThat(streamStarted.await(5, TimeUnit.SECONDS)).isTrue();
        emit(1, 2, 3, 4);

        now.set(now.get().plus(Duration.ofMinutes(11)));
        Thread.sleep(250);
        emit(5, 6, 7, 8);
        chunks.tryEmitComplete();

        assertThat(body.get(5, TimeUnit.SECONDS)).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);

        web.get().uri(url).header(HttpHeaders.RANGE, "bytes=0-3").exchange()
            .expectStatus().isUnauthorized();
    }

    @Test
    void revocationEndsAnAcceptedStreamWithinThePollInterval() throws Exception {
        String url = playUrl();
        var body = fetchAsync(url, "bytes=0-3");
        assertThat(streamStarted.await(5, TimeUnit.SECONDS)).isTrue();
        emit(1, 2, 3, 4);

        poolService.disableShowcase("subsonic", serverId).block();
        access.clearShowcasePublishedItems(serverId);

        assertThat(body.get(2, TimeUnit.SECONDS)).containsExactly(1, 2, 3, 4);
        web.get().uri(url).header(HttpHeaders.RANGE, "bytes=0-3").exchange()
            .expectStatus().isForbidden();
    }

    @Test
    void publishedNasCoverCanBeRenewedUntilTheShowcaseIsWithdrawn() {
        String ref = encoded(serverId, ResourceKind.PLAYLIST, PLAYLIST_ID);
        var response = web.get().uri("/music/v1/catalog/" + ref + "?limit=1").exchange()
            .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(response).isNotNull();
        String cover = (String) ((Map<?, ?>) response.get("summary")).get("coverUrl");
        assertThat(cover).startsWith("/music/v1/media/").contains("#exp=");
        String request = cover.split("#", 2)[0] + "&renewCover=1";

        now.set(now.get().plus(Duration.ofMinutes(11)));
        web.get().uri(request).exchange().expectStatus().isOk().expectBody().jsonPath("$.coverUrl").value(value ->
            assertThat((String) value).startsWith(cover.split("\\?", 2)[0] + "?ticket=").contains("#exp="));

        poolService.disableShowcase("subsonic", serverId).block();
        web.get().uri(request).exchange().expectStatus().isForbidden();
    }

    @Test
    void hardCapEndsTheStreamEvenWithoutAnyAuthorizationChange() throws Exception {
        web = frontend(access, streamHttpOnly(), Duration.ofMillis(50), Duration.ofMillis(300));
        String url = playUrl();

        long started = System.nanoTime();
        var body = fetchAsync(url, "bytes=0-3");
        assertThat(body.get(2, TimeUnit.SECONDS)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
    }

    private SafeHttpClient streamHttpOnly() {
        return new SafeHttpClient() {
            @Override
            public Mono<Response> execute(Request request) {
                if (request.url().contains("getPlaylist")) {
                    return Mono.just(playlist(TRACK_ID));
                }
                if (request.url().contains("getSong")) {
                    return Mono.just(jsonResponse("""
                        {"subsonic-response":{"status":"ok","song":{"id":"stream-track","suffix":"mp3","contentType":"audio/mpeg","bitRate":320}}}
                        """));
                }
                return Mono.just(new Response(404, Map.of(), new byte[0]));
            }

            @Override
            public <T> Mono<T> executeStream(Request request, Function<StreamResponse, Mono<T>> handler) {
                streamStarted.countDown();
                return handler.apply(new StreamResponse(206,
                    Map.of("Content-Type", List.of("audio/mpeg"), "Content-Range", List.of("bytes 0-7/100")),
                    Flux.never(), () -> {}));
            }
        };
    }

    private WebTestClient frontend(MusicAccessService access, SafeHttpClient http,
        Duration pollInterval, Duration lifetime) {
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override public Mono<Frontstage> frontstage() { return Mono.just(Frontstage.DEFAULT); }
            @Override public Mono<Player> player() { return Mono.just(Player.DEFAULT); }
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
            @Override public Mono<Ai> ai() { return Mono.just(Ai.DEFAULT); }
        };
        var proxy = new MediaProxyHandler(access, guard, settings, http, fake.client(), pollInterval, lifetime);
        var front = new MusicFrontstageRouter(registry, poolService, access, proxy, guard, settings,
            new RateLimiter(1024, clock), fake.client());
        var legacy = new LegacyNcmCardAdapter(front);
        return WebTestClient.bindToRouterFunction(
            front.musicV1Routes().and(legacy.legacyNcmRoutes()).and(front.musicSpaRoutes())).build();
    }

    private void emit(int... bytes) {
        byte[] chunk = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            chunk[i] = (byte) bytes[i];
        }
        chunks.tryEmitNext(chunk);
    }

    private CompletableFuture<byte[]> fetchAsync(String url, String range) {
        return CompletableFuture.supplyAsync(() -> {
            var result = web.get().uri(url).header(HttpHeaders.RANGE, range)
                .exchange().expectBody(byte[].class).returnResult();
            assertThat(result.getStatus().value()).isEqualTo(206);
            return result.getResponseBody() == null ? new byte[0] : result.getResponseBody();
        });
    }

    private String playUrl() {
        Map<?, ?> body = web.get().uri("/music/v1/play/" + encoded(serverId, ResourceKind.TRACK, TRACK_ID))
            .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(body).isNotNull();
        assertThat(body.get("deliveryType")).isEqualTo("proxy");
        return (String) body.get("url");
    }

    private void registerShowcase(String serverId) {
        var spec = new ServerDefinition.Spec();
        spec.setDisplayName("NAS");
        spec.setBaseUrl("https://nas.example.test");
        fake.client().create(ServerDefinition.create("subsonic", serverId, spec)).block();
        poolService.registerServer("subsonic", serverId).block();
        String op = UUID.randomUUID().toString();
        String secret = poolService.prepareShowcaseSecret("subsonic", serverId, op).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(secret, "subsonic", "showcase", serverId, op,
            Instant.parse("2026-12-08T13:00:00Z"), true, "sc"),
            Map.of("authType", "apiKey", "apiKey", "ro-key")).block();
        poolService.commitShowcase("subsonic", serverId, op, "ro-user", "k1").block();
    }

    private void publishPlaylist(String serverId) {
        var spec = new FeaturedPlaylist.Spec();
        spec.setProviderId("subsonic");
        spec.setServerId(serverId);
        spec.setPlaylistId(PLAYLIST_ID);
        spec.setPublished(true);
        spec.setUsesShowcase(true);
        fake.client().create(FeaturedPlaylist.create(serverId, spec)).block();
    }

    private static SafeHttpClient.Response playlist(String... trackIds) {
        var tracks = new ArrayList<String>();
        for (String trackId : trackIds) {
            tracks.add("""
                {"id":"%s","title":"Song","duration":60,"coverArt":"cover-%s",
                "artists":[{"id":"artist-%s","name":"Artist","coverArt":"avatar-%s"}]}
                """.formatted(trackId, trackId, trackId, trackId));
        }
        return jsonResponse("""
            {"subsonic-response":{"status":"ok","playlist":{"id":"%s","name":"Demo","coverArt":"playlist-cover",
            "changed":"v1","songCount":%d,"entry":[%s]}}}
            """.formatted(PLAYLIST_ID, trackIds.length, String.join(",", tracks)));
    }

    private static SafeHttpClient.Response jsonResponse(String json) {
        return new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8));
    }

    private static String encoded(String serverId, ResourceKind kind, String id) {
        return ResourceRefCodec.encode(new ResourceRef("subsonic", serverId, kind, id));
    }
}
