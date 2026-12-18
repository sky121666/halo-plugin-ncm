package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.fnmusic.FnMusicProvider;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

/** Exercise the UC routes with the real provider decoders and an in-memory upstream. */
class ProviderProfileRouteTest {
    private static final Instant NOW = Instant.parse("2026-12-12T00:00:00Z");
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final MusicProvider.MusicClock clock = () -> NOW;
    private final V1SecretStore secrets = new V1SecretStore(fake.client(),
        SecretBox.fromMasterKeys("test", Map.of("test", new byte[32])));
    private final AccountPoolService pools = new AccountPoolService(fake.client(), secrets, clock,
        PoolAdmission.defaults(), "test-node");
    private final AtomicInteger calls = new AtomicInteger();
    private Mono<SafeHttpClient.Response> upstream;
    private WebTestClient member;
    private String status;
    private String check;
    private String profile;

    enum Source {
        NETEASE("/weapi/w/nuser/account/get", Map.of("cookie", "MUSIC_U=fixture"),
            """
            {"code":200,"account":{"id":17},"profile":{"userId":17,"nickname":"Fresh"}}
            """,
            """
            {"code":301}
            """, """
            {"code":403}
            """, """
            {"code":200}
            """),
        KUGOU("/v3/get_my_info", Map.of("userid", "17", "token", "fixture"),
            """
            {"status":1,"data":{"user_info":{"userid":17,"nickname":"Fresh","is_vip":1}}}
            """, """
            {"status":0,"error_code":20018}
            """, """
            {"status":0,"error_code":20010}
            """, """
            {"status":1,"data":{}}
            """),
        FNMUSIC("/user/me", Map.of("username", "user", "accountId", "17", "musicToken", "fixture"),
            """
            {"code":0,"data":{"user":{"guid":"17","nickname":"Fresh"}}}
            """, """
            {"code":120001}
            """, """
            {"code":403}
            """, """
            {"code":0,"data":{}}
            """),
        SUBSONIC("/rest/getUser.view", Map.of("authType", "apiKey", "apiKey", "fixture", "accountUsername", "17"),
            """
            {"subsonic-response":{"status":"ok","user":{"username":"17"}}}
            """, """
            {"subsonic-response":{"status":"failed","error":{"code":44}}}
            """, """
            {"subsonic-response":{"status":"failed","error":{"code":50}}}
            """, """
            {"subsonic-response":{"status":"ok","user":{}}}
            """);

        final String path;
        final Map<String, String> fields;
        final String valid;
        final String expired;
        final String forbidden;
        final String malformed;

        Source(String path, Map<String, String> fields, String valid, String expired, String forbidden, String malformed) {
            this.path = path;
            this.fields = fields;
            this.valid = valid;
            this.expired = expired;
            this.forbidden = forbidden;
            this.malformed = malformed;
        }
    }

    private void bind(Source source, boolean withCredentials) {
        var client = fake.client();
        String serverId = source == Source.FNMUSIC || source == Source.SUBSONIC ? "nas" : null;
        SafeHttpClient transport = req -> {
            assertThat(URI.create(req.url()).getPath()).endsWith(source.path);
            assertThat(req.serverId()).isEqualTo(serverId);
            calls.incrementAndGet();
            return upstream;
        };
        MusicProvider provider = switch (source) {
            case NETEASE -> new NeteaseProvider(transport, clock);
            case KUGOU -> new KugouProvider(transport, clock);
            case FNMUSIC -> new FnMusicProvider(transport, clock);
            case SUBSONIC -> new SubsonicProvider(transport, clock);
        };
        String id = provider.descriptor().id();
        var registry = new ProviderRegistry(List.of(provider));
        var access = new MusicAccessService(registry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var uc = new MusicUcEndpoint(registry, pools, secrets, client, access, new RequestGuard(client, null),
            clock, "test-node", new MusicSettings(null), new RateLimiter(1024, clock), null);
        var user = new User();
        var metadata = new Metadata();
        metadata.setName("member");
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        client.create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        if (serverId != null) {
            var server = new ServerDefinition.Spec();
            server.setDisplayName("Fixture");
            server.setBaseUrl("https://nas.example.test");
            client.create(ServerDefinition.create(id, serverId, server)).block();
            pools.registerServer(id, serverId).block();
        }
        var pool = pools.getOrCreatePool(id).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName("profile-fixture");
        binding.setBindingId("current");
        binding.setAccountId("17");
        binding.setServerId(serverId);
        binding.setCredentialVersion(1);
        var summary = new ProviderAccountPool.ProfileSummary();
        summary.setNickname("Saved");
        binding.setProfile(summary);
        if (withCredentials) {
            secrets.createImmutable(new V1SecretStore.SecretMeta(binding.getSecretName(), id, "cred",
                owner, null, null, false, null), source.fields).block();
        }
        pool.getSpec().getBindings().put(owner, binding);
        client.update(pool).block();
        var auth = new UsernamePasswordAuthenticationToken("member", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        member = WebTestClient.bindToRouterFunction(uc.endpoint()).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
        status = "/providers/" + id + "/binding/status";
        check = status + "?refreshProfile=true";
        profile = "/providers/" + id + "/me/profile?expectedBindingId=current"
            + (serverId == null ? "" : "&serverId=" + serverId);
    }

    private void reply(int http, String body) {
        upstream = Mono.just(new SafeHttpClient.Response(http, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private void expectTemporary(int http, String error) {
        int before = calls.get();
        member.get().uri(check).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "private, no-store")
            .expectBody().jsonPath("$.binding.status").isEqualTo("ACTIVE")
            .jsonPath("$.binding.profile.nickname").isEqualTo("Saved")
            .jsonPath("$.profileUnavailable").isEqualTo(true);
        member.get().uri(profile).exchange().expectStatus().isEqualTo(http)
            .expectBody().jsonPath("$.error").isEqualTo(error);
        assertThat(calls.get()).isEqualTo(before + 2);
    }

    private void expectExpired(int expectedCalls) {
        for (int i = 0; i < 2; i++) {
            member.get().uri(check).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED")
                .jsonPath("$.binding.profile.nickname").isEqualTo("Saved")
                .jsonPath("$.profileUnavailable").doesNotExist();
        }
        member.get().uri(profile).exchange().expectStatus().isForbidden()
            .expectBody().jsonPath("$.error").isEqualTo("rebind_required");
        assertThat(calls.get()).isEqualTo(expectedCalls);
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void localStatusDoesNotProbeAndValidCheckUpdatesExactlyOnce(Source source) {
        bind(source, true);
        member.get().uri(status).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.profile.nickname").isEqualTo("Saved");
        assertThat(calls.get()).isZero();
        reply(200, source.valid);
        member.get().uri(check).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.profile.nickname").isEqualTo(source == Source.SUBSONIC ? "17" : "Fresh")
            .jsonPath("$.profileUnavailable").doesNotExist();
        assertThat(calls.get()).isOne();
        member.get().uri(profile).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.accountId").isEqualTo("17");
        assertThat(calls.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void forbiddenTemporarilyUnavailableAndRateLimitedBindingsCanRecover(Source source) {
        bind(source, true);
        reply(403, "Forbidden");
        expectTemporary(403, "forbidden");
        reply(200, source.forbidden);
        expectTemporary(403, "forbidden");
        reply(429, "");
        expectTemporary(429, "rate_limited");
        reply(503, "offline");
        expectTemporary(503, "upstream_unavailable");
        reply(200, source.valid);
        member.get().uri(check).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("ACTIVE")
            .jsonPath("$.profileUnavailable").doesNotExist();
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void malformedSuccessCannotPermanentlyDisableTheBinding(Source source) {
        bind(source, true);
        reply(200, source.malformed);
        expectTemporary(502, "protocol_error");
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void transportFailuresPreserveTheLocalSummary(Source source) {
        bind(source, true);
        upstream = Mono.error(new ConnectException("unreachable"));
        expectTemporary(503, "upstream_unavailable");
        upstream = Mono.empty();
        expectTemporary(502, "protocol_error");
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void anotherAccountCannotReplaceTheSavedProfile(Source source) {
        bind(source, true);
        reply(200, source.valid.replace("17", "18"));
        expectTemporary(502, "protocol_error");
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void explicitSessionRejectionStopsSubsequentProbes(Source source) {
        bind(source, true);
        reply(200, source.expired);
        expectExpired(1);
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void unauthorizedHttpResponseAlsoStopsProbes(Source source) {
        bind(source, true);
        reply(401, "Unauthorized");
        expectExpired(1);
    }

    @ParameterizedTest
    @EnumSource(Source.class)
    void missingBindingMaterialOffersReconnectionWithoutUpstreamCalls(Source source) {
        bind(source, false);
        expectExpired(0);
    }

    @Test
    void neteaseExplicitGuestResponseIsStillAnExpiredSession() {
        bind(Source.NETEASE, true);
        reply(200, "{\"code\":200,\"account\":null,\"profile\":null}");
        expectExpired(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"code\":200,\"account\":{\"id\":17},\"profile\":{\"userId\":18}}",
        "{\"code\":200,\"account\":{}}"
    })
    void inconsistentNeteaseDataIsNotProofOfLogout(String body) {
        bind(Source.NETEASE, true);
        reply(200, body);
        expectTemporary(502, "protocol_error");
    }
}
