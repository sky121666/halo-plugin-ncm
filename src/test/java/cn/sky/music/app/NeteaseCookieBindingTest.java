package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.app.dto.MusicApiDtos;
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
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.media.Schema;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class NeteaseCookieBindingTest {
    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {};
    private static final String BASE = "/providers/netease/binding/";
    private static final String VALID = """
        {"code":200,"account":{"id":17},"profile":{"userId":17,"nickname":"Member"}}
        """;
    private static final String COOKIE = "MUSIC_U=fixture+/==; __csrf=test-only";
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final List<SafeHttpClient.Request> requests = new ArrayList<>();
    private Mono<SafeHttpClient.Response> upstream;
    private V1SecretStore secrets;
    private AccountPoolService pools;
    private WebTestClient member;
    private String owner;

    @BeforeEach
    void setUp() {
        var client = fake.client();
        MusicProvider.MusicClock clock = () -> Instant.parse("2026-12-22T00:00:00Z");
        secrets = new V1SecretStore(client, SecretBox.fromMasterKeys("test", Map.of("test", new byte[32])));
        pools = new AccountPoolService(client, secrets, clock, PoolAdmission.defaults(), "node");
        var pool = pools.getOrCreatePool("netease").block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        client.update(pool).block();
        var provider = new NeteaseProvider(req -> {
            requests.add(req);
            return upstream;
        }, clock);
        var registry = new ProviderRegistry(List.of(provider));
        var access = new MusicAccessService(registry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var uc = new MusicUcEndpoint(registry, pools, secrets, client, access, new RequestGuard(client, null),
            clock, "node", new MusicSettings(null), new RateLimiter(1024, clock), new byte[32]);
        var user = new User();
        var metadata = new Metadata();
        metadata.setName("member");
        metadata.setCreationTimestamp(clock.now());
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        client.create(user).block();
        owner = AccountPoolService.deriveOwnerKey(user);
        var auth = new UsernamePasswordAuthenticationToken("member", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        member = WebTestClient.bindToRouterFunction(uc.endpoint()).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).configureClient()
            .defaultHeader(RequestGuard.WRITE_HEADER, "1").defaultHeader(RequestGuard.EXPECTED_OWNER_HEADER, owner).build();
    }

    private ProviderAccountPool.Spec spec() {
        return pools.getOrCreatePool("netease").block().getSpec();
    }

    private String start() {
        return start(null);
    }

    private String start(String expectedBindingId) {
        var start = begin(expectedBindingId).expectStatus().isOk().expectBody(JSON).returnResult().getResponseBody();
        assertThat(start).containsEntry("immediateConfirmReady", true).containsEntry("flowId", "cookie");
        if (expectedBindingId != null) assertThat(start).containsEntry("kind", "REBIND");
        return (String) start.get("opId");
    }

    private WebTestClient.ResponseSpec begin(String expectedBindingId) {
        return member.post().uri(BASE + "start").bodyValue(expectedBindingId == null
            ? Map.of("flowId", "cookie")
            : Map.of("flowId", "cookie", "expectedBindingId", expectedBindingId)).exchange();
    }

    private void cancel(String opId) {
        member.post().uri(BASE + "cancel").bodyValue(Map.of("opId", opId)).exchange().expectStatus().isOk();
    }

    private String riskAck() {
        return (String) member.post().uri(BASE + "risk-ack").exchange().expectStatus().isOk()
            .expectBody(JSON).returnResult().getResponseBody().get("riskToken");
    }

    private WebTestClient.ResponseSpec confirm(String op, String risk, String cookie) {
        return member.post().uri(BASE + "confirm").bodyValue(Map.of(
            "opId", op, "riskToken", risk, "input", Map.of("cookie", cookie))).exchange();
    }

    private void reply(int status, String body) {
        upstream = Mono.just(new SafeHttpClient.Response(status, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void advertisesCookieAsAnOptionalMethodAfterTheExistingLoginChoices() {
        var flows = new NeteaseProvider(request -> Mono.error(new AssertionError()), Instant::now)
            .descriptor().authFlows();
        assertThat(flows).extracting(MusicProvider.AuthFlowDescriptor::id)
            .containsExactly("qr", "sms", "password", "cookie");
        assertThat(flows.getLast().fields()).containsExactly("cookie");
        assertThat(flows.getLast().kind()).isEqualTo(MusicProvider.AuthFlowKind.COOKIE);
        var models = ModelConverters.getInstance().readAll(MusicApiDtos.ProviderListResponse.class);
        Schema<?> descriptor = models.get("MusicAuthFlowView");
        Schema<?> kind = descriptor.getProperties().get("kind");
        assertThat(kind.getEnum()).extracting(Object::toString).contains("COOKIE");
        Schema<?> request = ModelConverters.getInstance().readAll(MusicApiDtos.UcBindingStartRequest.class)
            .get("MusicUcBindingStartRequest");
        assertThat(request.getProperties().get("expectedBindingId").getType()).isEqualTo("string");
        assertThat(request.getRequired()).contains("flowId").doesNotContain("expectedBindingId");
    }

    @Test
    void verifiesOnlyWithProfileAndKeepsOnlySessionFieldsInTheOwnersSecret() {
        String op = start();
        assertThat(requests).isEmpty();
        var reservation = spec().getReservations().get(owner);
        assertThat(secrets.read(reservation.getSessionSecretName(), "netease", "session", owner).block().fields())
            .doesNotContainKey("cookie");
        reply(200, VALID);
        String risk = riskAck();
        confirm(op, "", COOKIE).expectStatus().isForbidden();
        assertThat(requests).isEmpty();
        var response = confirm(op, risk, "Cookie: other=discard; " + COOKIE + "; deviceId=injected; MUSIC_A=guest")
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "private, no-store")
            .expectBody(JSON).returnResult().getResponseBody();
        assertThat(response).containsEntry("accountId", "17");
        assertThat(response.toString()).doesNotContain("fixture", "test-only", "discard");
        var binding = spec().getBindings().get(owner);
        assertThat(binding.getAuthFlowId()).isEqualTo("cookie");
        assertThat(binding.getVerifiedAt()).isNotNull();
        assertThat(secrets.read(binding.getSecretName(), "netease", "cred", owner).block().fields())
            .isEqualTo(Map.of("cookie", COOKIE));
        confirm(start(binding.getBindingId()), risk, COOKIE).expectStatus().isEqualTo(409);
        assertThat(requests).singleElement().satisfies(req -> {
            assertThat(req.url()).isEqualTo("https://music.163.com/weapi/w/nuser/account/get");
            assertThat(req.headers().get("Cookie").getFirst()).contains(COOKIE)
                .doesNotContain("discard", "injected", "MUSIC_A");
        });
        member.get().uri(BASE + "status?refreshProfile=true").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("ACTIVE")
            .jsonPath("$.binding.authFlowId").isEqualTo("cookie")
            .jsonPath("$.binding.verifiedAt").isNotEmpty();
    }

    @Test
    void failedImportCannotReplaceABindingAndOnlyExplicitLogoutRequiresReimport() {
        reply(200, VALID);
        confirm(start(), riskAck(), "MUSIC_U=fixture").expectStatus().isOk();
        var previous = spec().getBindings().get(owner);
        reply(429, "rate limited");
        String limited = start(previous.getBindingId());
        confirm(limited, riskAck(), COOKIE).expectStatus().isEqualTo(429)
            .expectBody().jsonPath("$.error").isEqualTo("rate_limited");
        cancel(limited);
        member.get().uri(BASE + "status?refreshProfile=true").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("ACTIVE").jsonPath("$.profileUnavailable").isEqualTo(true);
        reply(200, "{\"code\":301,\"message\":\"fixture\"}");
        String rejected = start(previous.getBindingId());
        confirm(rejected, riskAck(), COOKIE).expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("rebind_required")
            .jsonPath("$.message").value(message -> assertThat(message.toString()).contains("重新导入").doesNotContain("fixture"));
        cancel(rejected);
        assertThat(spec().getBindings().get(owner).getSecretName()).isEqualTo(previous.getSecretName());
        assertThat(spec().getBindings().get(owner).getStatus()).isEqualTo(ProviderAccountPool.BindingStatus.ACTIVE);
        member.get().uri(BASE + "status?refreshProfile=true").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED");
        reply(200, VALID);
        begin(previous.getBindingId()).expectStatus().isEqualTo(409);
        confirm(start(), riskAck(), COOKIE).expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("ACTIVE");
        assertThat(spec().getBindings().get(owner).getSecretName()).isNotEqualTo(previous.getSecretName());
    }

    @Test
    void confirmRetryMustReturnOnlyTheBindingCreatedByThatOperation() {
        reply(200, VALID);
        String first = start();
        String ack = riskAck();
        confirm(first, ack, COOKIE).expectStatus().isOk();
        String originalId = spec().getBindings().get(owner).getBindingId();
        confirm(first, ack, COOKIE).expectStatus().isOk().expectBody()
            .jsonPath("$.bindingId").isEqualTo(originalId);
        assertThat(requests).hasSize(1);

        String next = start(originalId);
        confirm(next, riskAck(), "MUSIC_U=updated").expectStatus().isOk();
        var current = spec().getBindings().get(owner);
        assertThat(current.getBindingId()).isNotEqualTo(originalId);
        confirm(first, ack, COOKIE).expectStatus().isEqualTo(409).expectBody()
            .jsonPath("$.error").isEqualTo("conflict")
            .jsonPath("$.bindingId").doesNotExist();
        assertThat(spec().getBindings().get(owner)).isEqualTo(current);
        assertThat(pools.unbindSelf("netease", owner, current.getBindingId(), true).block()).isTrue();
        confirm(next, "", COOKIE).expectStatus().isEqualTo(410);
        assertThat(requests).hasSize(2);
    }

    @Test
    void onlyTheCurrentAccountCanUpdateAnActiveBindingWithoutUnbinding() {
        reply(200, VALID);
        confirm(start(), riskAck(), "MUSIC_U=original").expectStatus().isOk();
        var original = spec().getBindings().get(owner);
        var bindingId = original.getBindingId();
        String wrong = start(bindingId);
        var candidate = spec().getReservations().get(owner).getCandidateCredSecretName();
        reply(200, VALID.replace("17", "19"));
        confirm(wrong, riskAck(), COOKIE).expectStatus().isEqualTo(409)
            .expectBody().jsonPath("$.error").isEqualTo("conflict");
        assertThat(secrets.read(candidate, "netease", "cred", owner).block()).isNull();
        assertThat(spec().getBindings().get(owner)).isEqualTo(original);
        cancel(wrong);

        reply(200, VALID);
        confirm(start(bindingId), riskAck(), COOKIE).expectStatus().isOk()
            .expectBody().jsonPath("$.accountId").isEqualTo("17").jsonPath("$.status").isEqualTo("ACTIVE");
        var current = spec().getBindings().get(owner);
        assertThat(current.getBindingId()).isNotEqualTo(bindingId);
        assertThat(current.getDeviceSecretName()).isEqualTo(original.getDeviceSecretName());
        assertThat(secrets.read(current.getSecretName(), "netease", "cred", owner).block().fields())
            .isEqualTo(Map.of("cookie", COOKIE));
        begin(bindingId).expectStatus().isEqualTo(409);
        assertThat(spec().getReservations()).isEmpty();
        member.get().uri(BASE + "status?refreshProfile=true").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.binding.bindingId").isEqualTo(current.getBindingId())
            .jsonPath("$.profileUnavailable").doesNotExist();
        assertThat(requests.getLast().headers().get("Cookie").getFirst()).contains(COOKIE).doesNotContain("original");
    }

    @Test
    void staleOrConcurrentCookieStartsCannotReplaceAnExistingReservation() {
        begin("missing").expectStatus().isEqualTo(409);
        reply(200, VALID);
        confirm(start(), riskAck(), COOKIE).expectStatus().isOk();
        var id = spec().getBindings().get(owner).getBindingId();
        begin(null).expectStatus().isEqualTo(409);
        begin("stale").expectStatus().isEqualTo(409);
        begin(" ").expectStatus().isBadRequest();
        member.post().uri(BASE + "start").bodyValue(Map.of("flowId", "password", "expectedBindingId", id))
            .exchange().expectStatus().isBadRequest();
        var op = start(id);
        begin(id).expectStatus().isEqualTo(409);
        assertThat(spec().getReservations().get(owner).getOpId()).isEqualTo(op);
        assertThat(requests).hasSize(1);
        confirm(op, riskAck(), COOKIE).expectStatus().isOk();
    }

    @Test
    void updateCannotTakeOverAnotherFlowAndRechecksPermissionsBeforeContactingTheProvider() {
        reply(200, VALID);
        confirm(start(), riskAck(), COOKIE).expectStatus().isOk();
        var original = spec().getBindings().get(owner);
        var id = original.getBindingId();
        var other = member.post().uri(BASE + "start").bodyValue(Map.of("flowId", "password"))
            .exchange().expectStatus().isOk().expectBody(JSON).returnResult().getResponseBody();
        begin(id).expectStatus().isEqualTo(409);
        assertThat(spec().getReservations().get(owner).getOpId()).isEqualTo(other.get("opId"));
        cancel((String) other.get("opId"));

        var update = start(id);
        var pool = pools.getOrCreatePool("netease").block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.DISABLED);
        fake.client().update(pool).block();
        confirm(update, riskAck(), COOKIE).expectStatus().isForbidden();
        assertThat(requests).hasSize(1);
        assertThat(spec().getBindings().get(owner)).isEqualTo(original);
    }

    @Test
    void recoveryStartingDuringCookieValidationPreventsTheLateCommit() {
        reply(200, VALID);
        confirm(start(), riskAck(), "MUSIC_U=original").expectStatus().isOk();
        var original = spec().getBindings().get(owner);
        var update = start(original.getBindingId());
        var response = upstream;
        upstream = pools.getOrCreatePool("netease").flatMap(pool -> {
            pool.getSpec().getBindings().get(owner).setStatus(BindingStatus.PENDING_RECOVERY);
            return fake.client().update(pool).then(response);
        });
        confirm(update, riskAck(), COOKIE).expectStatus().isEqualTo(409);
        cancel(update);
        begin(original.getBindingId()).expectStatus().isEqualTo(409);
        begin(null).expectStatus().isEqualTo(409);
        var current = spec().getBindings().get(owner);
        assertThat(current.getStatus()).isEqualTo(BindingStatus.PENDING_RECOVERY);
        assertThat(current.getSecretName()).isEqualTo(original.getSecretName());
    }

    @Test
    void malformedOrAmbiguousInputIsRejectedWithoutContactingTheProvider() {
        for (String input : List.of("", "MUSIC_A=fixture", "MUSIC_U=", "other_MUSIC_U=fixture",
            "MUSIC_U=fixture; MUSIC_U=duplicate", "MUSIC_U=fixture; __csrf=x; __csrf=y",
            "MUSIC_U=fixture\r\nX-Bad: test", "MUSIC_U=fixture; bad=x\n", "MUSIC_U=a b",
            "MUSIC_U=" + "a".repeat(4097), "MUSIC_U=fixture; ignored=" + "b".repeat(8192))) {
            confirm(start(), riskAck(), input).expectStatus().isBadRequest().expectBody()
                .jsonPath("$.error").isEqualTo("invalid_argument")
                .jsonPath("$.message").value(message -> assertThat(message.toString()).doesNotContain("fixture"));
        }
        assertThat(requests).isEmpty();
        assertThat(spec().getBindings()).isEmpty();
    }

    @Test
    void incompleteOrInconsistentProfilesCannotCreateCredentials() {
        for (String response : List.of("{\"code\":200}", "{\"code\":200,\"account\":{\"id\":17},\"profile\":null}",
            VALID.replace("\"userId\":17", "\"userId\":19"))) {
            reply(200, response);
            confirm(start(), riskAck(), COOKIE).expectStatus().isEqualTo(502);
        }
        upstream = Mono.empty();
        confirm(start(), riskAck(), COOKIE).expectStatus().isEqualTo(502);
        assertThat(spec().getBindings()).isEmpty();
    }
}
