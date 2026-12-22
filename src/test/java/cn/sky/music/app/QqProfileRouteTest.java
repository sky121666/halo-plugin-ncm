package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.pool.ProviderAccountPool.BindingStatus;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class QqProfileRouteTest {
    private static final String STATUS = "/providers/qq/binding/status";
    private static final String CHECK = STATUS + "?refreshProfile=true";
    private static final String PROFILE = "/providers/qq/me/profile";
    private static final String REJECTED = """
        {"code":0,"req":{"code":1000}}
        """;
    private static final String RENEWED = """
        {"code":0,"req_0":{"code":0,"data":{"str_musicid":"123456","musickey":"renewed"}}}
        """;
    private static final String GOOD_PROFILE = """
        {"code":0,"req":{"code":0,"data":{"info":{"uin":"123456","nick":"Fresh","logo":"https://thirdqq.qlogo.cn/test.jpg"}}}}
        """;
    private static final Instant NOW = Instant.parse("2026-12-12T00:00:00Z");
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final MusicProvider.MusicClock clock = () -> NOW;
    private final V1SecretStore secrets = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("test", Map.of("test", new byte[32])));
    private final AccountPoolService pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "test-node");
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private SafeHttpClient upstream;
    private WebTestClient alice;
    private WebTestClient guest;
    private String owner;

    @BeforeEach
    void setUp() {
        var client = fake.client();
        var qq = new QqProvider(request -> {
            String body = new String(request.body(), StandardCharsets.UTF_8);
            if (body.contains("GetLoginUserInfo")) calls.add(body.contains("renewed") ? "retry" : "profile");
            else if (body.contains("music.login.LoginServer")) calls.add("renew");
            else if (body.contains("SRFVipQuery_V2")) {
                calls.add("vip");
                return reply(200, "{\"req_0\":{\"code\":0,\"data\":{}}}");
            } else throw new AssertionError("Unexpected upstream operation");
            return upstream.execute(request);
        }, clock, null);
        var registry = new ProviderRegistry(List.of(qq));
        var access = new MusicAccessService(registry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var uc = new MusicUcEndpoint(registry, pools, secrets, client, access, new RequestGuard(client, null),
            clock, "test-node", new MusicSettings(null), new RateLimiter(1024, clock), null);
        var user = new User();
        var metadata = new Metadata();
        metadata.setName("alice");
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        client.create(user).block();
        owner = AccountPoolService.deriveOwnerKey(user);
        var pool = pools.getOrCreatePool("qq").block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        client.update(pool).block();
        bind("first", true);
        var auth = new UsernamePasswordAuthenticationToken("alice", "test",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        alice = WebTestClient.bindToRouterFunction(uc.endpoint()).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
        guest = WebTestClient.bindToRouterFunction(uc.endpoint()).build();
    }

    private void bind(String id, boolean renewable) {
        var pool = pools.getOrCreatePool("qq").block();
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName("profile-" + id);
        binding.setBindingId(id);
        binding.setAccountId("123456");
        binding.setCredentialVersion(1);
        var summary = new ProviderAccountPool.ProfileSummary();
        summary.setNickname("Saved");
        binding.setProfile(summary);
        secrets.createImmutable(new V1SecretStore.SecretMeta(binding.getSecretName(), "qq", "cred", owner, null, null, false, null),
            renewable ? Map.of("uin", "123456", "musickey", "old", "refresh_key", "test-refresh")
                : Map.of("uin", "123456", "musickey", "old")).block();
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();
    }

    private ProviderAccountPool.Binding current() {
        return pools.getOrCreatePool("qq").block().getSpec().getBindings().get(owner);
    }

    @Test
    void statusIsLocalByDefaultAndExplicitCheckMergesTheAuthenticatedProfile() {
        upstream = req -> reply(200, GOOD_PROFILE);
        alice.get().uri(STATUS).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.profile.nickname").isEqualTo("Saved");
        assertThat(calls).isEmpty();
        alice.get().uri(CHECK).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "private, no-store")
            .expectBody().jsonPath("$.binding.profile.nickname").isEqualTo("Fresh")
            .jsonPath("$.binding.profile.avatarUrl").value(v -> assertThat((String) v).startsWith("/music/v1/media/"))
            .jsonPath("$.binding.status").isEqualTo("ACTIVE");
        assertThat(calls).containsExactly("profile", "vip");
        assertThat(current().getProfile().getAvatarUrl()).startsWith("https://");
    }

    @Test
    void profileRecoversOnceAndTheNextReadUsesTheNewAccountCredential() {
        upstream = req -> switch (calls.getLast()) {
            case "renew" -> reply(200, RENEWED);
            case "retry" -> reply(200, GOOD_PROFILE);
            default -> reply(200, REJECTED);
        };
        for (int i = 0; i < 2; i++) {
            alice.get().uri(PROFILE).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.nickname").isEqualTo("Fresh").jsonPath("$.accountId").isEqualTo("123456");
        }
        assertThat(calls).containsExactly("profile", "renew", "retry", "vip", "retry", "vip");
        assertThat(current().getBindingId()).isEqualTo("first");
        assertThat(current().getCredentialVersion()).isEqualTo(2);
        assertThat(current().getRefreshLease()).isNull();
    }

    @Test
    void refusalIsARecoverableBindingStateAndNeverAuthenticatesUsingTheSavedNickname() {
        upstream = req -> reply(200, calls.getLast().equals("renew") ? "{\"code\":1000}" : REJECTED);
        for (int i = 0; i < 2; i++) {
            alice.get().uri(CHECK).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.bound").isEqualTo(true).jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED")
                .jsonPath("$.binding.profile.nickname").isEqualTo("Saved");
        }
        alice.get().uri(PROFILE).exchange().expectStatus().isForbidden()
            .expectBody().jsonPath("$.error").isEqualTo("rebind_required");
        assertThat(calls).containsExactly("profile", "renew");
        assertThat(current().getRefreshLease()).isNull();
        assertThat(current().getCredentialVersion()).isOne();
    }

    @Test
    void noRefreshMaterialDoesNotTriggerAnotherUpstreamRequest() {
        bind("legacy", false);
        upstream = req -> reply(200, REJECTED);
        alice.get().uri(PROFILE).exchange().expectStatus().isForbidden()
            .expectBody().jsonPath("$.error").isEqualTo("rebind_required");
        alice.get().uri(CHECK).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED");
        assertThat(calls).containsExactly("profile");
    }

    @Test
    void renewedButStillRejectedStopsAfterOneRetry() {
        upstream = req -> reply(200, calls.getLast().equals("renew") ? RENEWED : REJECTED);
        alice.get().uri(CHECK).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED");
        assertThat(calls).containsExactly("profile", "renew", "retry");
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 429, 503})
    void temporaryOrPolicyFailureDoesNotInvalidateAnActiveAccount(int status) {
        upstream = req -> reply(status, "{}");
        alice.get().uri(CHECK).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("ACTIVE")
            .jsonPath("$.binding.profile.nickname").isEqualTo("Saved")
            .jsonPath("$.profileUnavailable").isEqualTo(true);
        alice.get().uri(PROFILE).exchange().expectStatus().isEqualTo(status);
        assertThat(calls).containsExactly("profile", "profile");
        assertThat(current().getRefreshLease()).isNull();
    }

    @Test
    void differentOwnerOrUnavailableBindingCannotTriggerRefresh() {
        guest.get().uri(CHECK).exchange().expectStatus().isUnauthorized();
        alice.get().uri(CHECK).header(RequestGuard.EXPECTED_OWNER_HEADER, "previous-owner")
            .exchange().expectStatus().isUnauthorized();
        alice.get().uri(PROFILE + "?expectedBindingId=earlier").exchange().expectStatus().isUnauthorized();
        alice.get().uri(STATUS + "?refreshProfile=wrong").exchange().expectStatus().isBadRequest();
        var pool = pools.getOrCreatePool("qq").block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.DISABLED);
        fake.client().update(pool).block();
        alice.get().uri(CHECK).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.profile.nickname").isEqualTo("Saved")
            .jsonPath("$.profileUnavailable").isEqualTo(true);
        alice.get().uri(STATUS).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.profileUnavailable").doesNotExist();
        alice.get().uri(PROFILE).exchange().expectStatus().isForbidden();
        assertThat(calls).isEmpty();
    }

    @Test
    void replacementDuringTheRejectedReadCannotRenewOrInvalidateTheNewAccount() {
        upstream = req -> pools.getOrCreatePool("qq").flatMap(pool -> {
            pool.getSpec().getBindings().get(owner).setBindingId("replacement");
            return fake.client().update(pool).then(reply(200, REJECTED));
        });
        alice.get().uri(CHECK).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.bindingId").isEqualTo("replacement")
            .jsonPath("$.profileUnavailable").isEqualTo(true)
            .jsonPath("$.binding.status").isEqualTo("ACTIVE");
        assertThat(calls).containsExactly("profile");
        assertThat(current().getCredentialVersion()).isOne();
    }

    @Test
    void evenASuccessfulProfileReadDoesNotVerifyAReplacementBinding() {
        upstream = req -> pools.getOrCreatePool("qq").flatMap(pool -> {
            pool.getSpec().getBindings().get(owner).setBindingId("replacement");
            return fake.client().update(pool).then(reply(200, GOOD_PROFILE));
        });
        alice.get().uri(CHECK).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.bindingId").isEqualTo("replacement")
            .jsonPath("$.binding.profile.nickname").isEqualTo("Saved")
            .jsonPath("$.profileUnavailable").isEqualTo(true);
    }

    @Test
    void rateLimitedRenewalKeepsTheBindingAvailableForALaterCheck() {
        upstream = req -> calls.getLast().equals("renew") ? reply(429, "{}") : reply(200, REJECTED);
        alice.get().uri(CHECK).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.profileUnavailable").isEqualTo(true)
            .jsonPath("$.binding.status").isEqualTo("ACTIVE");
        assertThat(current().getRefreshLease()).isNull();
        assertThat(calls).containsExactly("profile", "renew");
        upstream = req -> reply(200, GOOD_PROFILE);
        alice.get().uri(CHECK).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.profileUnavailable").doesNotExist()
            .jsonPath("$.binding.profile.nickname").isEqualTo("Fresh");
    }

    @Test
    void revokedWhileRefreshingDoesNotInstallTheLateResult() throws Exception {
        var dispatched = new CompletableFuture<Void>();
        Sinks.One<SafeHttpClient.Response> renewal = Sinks.one();
        upstream = req -> {
            if (calls.getLast().equals("profile")) return reply(200, REJECTED);
            dispatched.complete(null);
            return renewal.asMono();
        };
        var pending = CompletableFuture.runAsync(() -> alice.get().uri(CHECK).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.bindingId").isEqualTo("new")
            .jsonPath("$.profileUnavailable").isEqualTo(true));
        dispatched.get(2, TimeUnit.SECONDS);
        assertThat(pools.unbindSelf("qq", owner, "first", true).block()).isTrue();
        bind("new", true);
        renewal.tryEmitValue(response(200, RENEWED)).orThrow();
        pending.get(3, TimeUnit.SECONDS);
        assertThat(current().getCredentialVersion()).isOne();
        assertThat(current().getStatus()).isEqualTo(BindingStatus.ACTIVE);
        assertThat(calls).containsExactly("profile", "renew");
        // 旧请求未检查新账号。新账号自己的下一次验活仍能成功。
        upstream = req -> reply(200, GOOD_PROFILE);
        alice.get().uri(CHECK).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.bindingId").isEqualTo("new")
            .jsonPath("$.binding.profile.nickname").isEqualTo("Fresh")
            .jsonPath("$.profileUnavailable").doesNotExist();
        assertThat(calls).containsExactly("profile", "renew", "profile", "vip");
    }

    @Test
    void failedReadFromAnOlderVersionUsesTheAlreadyRenewedBinding() throws Exception {
        var dispatched = new CompletableFuture<Void>();
        Sinks.One<SafeHttpClient.Response> stale = Sinks.one();
        upstream = req -> {
            if (calls.size() == 1) {
                dispatched.complete(null);
                return stale.asMono();
            }
            return switch (calls.getLast()) {
                case "renew" -> reply(200, RENEWED);
                case "retry" -> reply(200, GOOD_PROFILE);
                default -> reply(200, REJECTED);
            };
        };
        var first = CompletableFuture.runAsync(() -> alice.get().uri(PROFILE).exchange().expectStatus().isOk());
        dispatched.get(2, TimeUnit.SECONDS);
        alice.get().uri(PROFILE).exchange().expectStatus().isOk();
        stale.tryEmitValue(response(200, REJECTED)).orThrow();
        first.get(3, TimeUnit.SECONDS);
        assertThat(current().getCredentialVersion()).isEqualTo(2);
        assertThat(calls).containsExactly("profile", "profile", "renew", "retry", "vip", "retry", "vip");
    }

    @Test
    void overlappingReadsDispatchOnlyOneRenewal() throws Exception {
        var started = new CompletableFuture<Void>();
        var secondRejected = new CompletableFuture<Void>();
        Sinks.One<SafeHttpClient.Response> renewal = Sinks.one();
        upstream = req -> {
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("music.login.LoginServer")) {
                started.complete(null);
                return renewal.asMono();
            }
            if (body.contains("renewed")) return reply(200, GOOD_PROFILE);
            if (started.isDone()) return reply(200, REJECTED).doAfterTerminate(() -> secondRejected.complete(null));
            return reply(200, REJECTED);
        };
        var first = CompletableFuture.runAsync(() -> alice.get().uri(PROFILE).exchange().expectStatus().isOk());
        started.get(2, TimeUnit.SECONDS);
        var second = CompletableFuture.runAsync(() -> alice.get().uri(PROFILE).exchange().expectStatus().isOk());
        secondRejected.get(2, TimeUnit.SECONDS);
        renewal.tryEmitValue(response(200, RENEWED)).orThrow();
        CompletableFuture.allOf(first, second).get(4, TimeUnit.SECONDS);
        assertThat(calls.stream().filter("renew"::equals)).hasSize(1);
        assertThat(current().getStatus()).isEqualTo(BindingStatus.ACTIVE);
    }

    private static SafeHttpClient.Response response(int code, String payload) {
        return new SafeHttpClient.Response(code, Map.of(), payload.getBytes(StandardCharsets.UTF_8));
    }

    private static Mono<SafeHttpClient.Response> reply(int code, String payload) {
        return Mono.just(response(code, payload));
    }
}
