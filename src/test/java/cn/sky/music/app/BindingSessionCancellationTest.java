package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.featured.PreflightJobService;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool.LibraryWriteMode;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.qq.QqMqttClient;
import cn.sky.music.provider.qq.QqMqttCodec;
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.AuthFlowDescriptor;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class BindingSessionCancellationTest {

    private static final String PROVIDER = "/providers/qq";
    private static final String QR_FIXTURE = "upstream-qr-fixture";
    private static final String PNG_FIXTURE = "iVBORw0KGgoAAAANSUhEUgEC";

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2099-01-03T12:00:00Z"));
    private final AtomicLong qrLifetimeSeconds = new AtomicLong(120);
    private final List<AtomicBoolean> closedSockets = new CopyOnWriteArrayList<>();
    private final AtomicBoolean failSocketClose = new AtomicBoolean();
    private final AtomicReference<DelayedQr> delayNextQr = new AtomicReference<>();
    private AccountPoolService pool;
    private QqProvider qq;
    private QqProvider qqWithoutMqtt;
    private MusicMaintenanceScheduler maintenance;
    private MusicAccessService access;
    private WebTestClient alice;
    private WebTestClient bob;
    private WebTestClient aliceOnOtherReplica;
    private WebTestClient console;
    private String aliceOwner;

    @BeforeEach
    void setUp() {
        var client = new FakeExtensionClient().client();
        var box = SecretBox.fromMasterKeys("fixture", Map.of("fixture", new byte[32]));
        var secrets = new V1SecretStore(client, box);
        pool = new AccountPoolService(client, secrets, now::get, PoolAdmission.defaults(), "fixture-node");
        var configured = pool.updatePolicy("qq", new AccountPoolService.PolicyUpdate(true, AudiencePolicy.Mode.ALL,
            Set.of(), AudiencePolicy.Mode.AUTHENTICATED, Set.of(), LibraryWriteMode.DISABLED, null)).block();
        pool.updateQuota("qq", 2, configured.getMetadata().getVersion()).block();

        qq = new QqProvider(request -> {
            assertThat(new String(request.body(), StandardCharsets.UTF_8)).contains("\"method\":\"CreateQRCode\"");
            DelayedQr delayed = delayNextQr.getAndSet(null);
            if (delayed == null) return Mono.just(qrReply(qrLifetimeSeconds.get()));
            delayed.requested().complete(null);
            return delayed.reply().asMono();
        }, now::get, this::connectFixtureSocket);

        var registry = new ProviderRegistry(List.of(qq));
        maintenance = new MusicMaintenanceScheduler(registry, pool);
        access = new MusicAccessService(registry, pool, secrets, client, null, now::get);
        var guard = new RequestGuard(client, null);
        var settings = new MusicSettings(null);
        var uc = new MusicUcEndpoint(registry, pool, secrets, client, null, guard, now::get,
            "fixture-node", settings, new RateLimiter(1024, now::get), null);
        var remotePool = new AccountPoolService(client, secrets, now::get, PoolAdmission.defaults(), "other-replica");
        qqWithoutMqtt = new QqProvider(request ->
            Mono.error(new AssertionError("No upstream request expected on this fixture")), now::get, null);
        var remoteRegistry = new ProviderRegistry(List.of(qqWithoutMqtt));
        var remote = new MusicUcEndpoint(remoteRegistry, remotePool, secrets, client, null, guard, now::get,
            "other-replica", settings, new RateLimiter(1024, now::get), null);
        var admin = new MusicConsoleEndpoint(registry, pool, secrets, client, null,
            new PreflightJobService(now::get), guard, now::get, null, settings);
        for (String username : List.of("alice", "bob", "admin")) {
            var user = new User();
            var metadata = new Metadata();
            metadata.setName(username);
            metadata.setCreationTimestamp(now.get());
            user.setMetadata(metadata);
            user.setSpec(new User.UserSpec());
            client.create(user).block();
        }
        aliceOwner = "alice#" + now.get();
        alice = asUser(uc.endpoint(), "alice", "authenticated");
        bob = asUser(uc.endpoint(), "bob", "authenticated");
        aliceOnOtherReplica = asUser(remote.endpoint(), "alice", "authenticated");
        console = asUser(admin.endpoint(), "admin", "super-role");
    }

    @AfterEach
    void closeFixtureSockets() {
        if (qq != null) qq.mqttSessions().closeAll();
    }

    @Test
    void selfCancelClosesOnlyTheOwnedRoundAndIsSafeToRepeat() {
        String aliceOp = start(alice, "qq");
        String bobOp = start(bob, "qqmusic");
        assertWaiting(alice, aliceOp);
        assertWaiting(bob, bobOp);

        long version = pool.getOrCreatePool("qq").block().getMetadata().getVersion();
        cancel(bob, Map.of("opId", aliceOp, "ownerKey", aliceOwner), false);
        assertThat(pool.getOrCreatePool("qq").block().getMetadata().getVersion()).isEqualTo(version);
        assertThat(closedSockets).allMatch(closed -> !closed.get());

        cancel(alice, Map.of("opId", aliceOp), true);
        cancel(alice, Map.of("opId", aliceOp), false);
        assertThat(closedSockets.get(0)).isTrue();
        assertThat(closedSockets.get(1)).isFalse();
        assertWaiting(bob, bobOp);
        alice.get().uri(PROVIDER + "/binding/poll?opId={op}", aliceOp).exchange().expectStatus().isEqualTo(410);
    }

    @Test
    void replacingRoundAndClosingOldDialogLeavesTheNewSocketOpen() {
        String oldOp = start(alice, "qq");
        String newOp = start(alice, "qqmusic");
        assertThat(newOp).isNotEqualTo(oldOp);
        assertThat(qq.mqttSessions().activeCount()).isEqualTo(1);
        assertThat(closedSockets.get(0)).isTrue();
        cancel(alice, Map.of("opId", oldOp), false);
        assertThat(closedSockets.get(1)).isFalse();
        assertWaiting(alice, newOp);
    }

    @Test
    void lateQrCreationCannotPublishOrInterruptAReplacementRound() throws Exception {
        var delayed = new DelayedQr(new CompletableFuture<>(), Sinks.one());
        delayNextQr.set(delayed);
        var earlier = CompletableFuture.supplyAsync(() -> startRequest(alice, "qq"));
        delayed.requested().get(5, TimeUnit.SECONDS);

        String oldOp = pool.getOrCreatePool("qq").block().getSpec().getReservations().get(aliceOwner).getOpId();
        cancel(aliceOnOtherReplica, Map.of("opId", oldOp), true);
        String currentOp = start(alice, "qqmusic");
        delayed.reply().emitValue(qrReply(120), Sinks.EmitFailureHandler.FAIL_FAST);
        earlier.get(5, TimeUnit.SECONDS).expectStatus().isEqualTo(410)
            .expectBody().jsonPath("$.qrImageDataUrl").doesNotExist();
        assertWaiting(alice, currentOp);
        assertThat(closedSockets).extracting(AtomicBoolean::get).containsExactly(false, true);
    }

    @Test
    void retryOnHoldingReplicaClosesAnAlreadyRetiredRound() {
        String op = start(alice, "qq");
        cancel(aliceOnOtherReplica, Map.of("opId", op), true);
        assertThat(closedSockets.getFirst()).isFalse();
        alice.get().uri(PROVIDER + "/binding/poll?opId={op}", op).exchange().expectStatus().isEqualTo(410);
        cancel(alice, Map.of("opId", op), false);
        assertThat(closedSockets.getFirst()).isTrue();
    }

    @Test
    void expiryClosesLocalSocketWhenCancellationDoesNotReachItsHolder() {
        String op = start(alice, "qq");
        cancel(aliceOnOtherReplica, Map.of("opId", op), true);
        now.updateAndGet(time -> time.plusSeconds(121));

        assertThat(qq.purgeExpiredSessions()).isEqualTo(1);
        assertThat(closedSockets.getFirst()).isTrue();
        assertThat(qq.mqttSessions().activeCount()).isZero();
    }

    @Test
    void announcesOnlyConfiguredLoginChannelsInDefaultOrder() {
        var spec = pool.getOrCreatePool("qq").block().getSpec();
        var caller = RequestGuard.ResolvedCaller.anonymous();
        assertThat((List<?>) access.describeForCaller(qq, spec, caller).get("authFlows"))
            .extracting(flow -> ((AuthFlowDescriptor) flow).id())
            .containsExactly("qqmusic", "qq", "wechat", "ptlogin");
        assertThat((List<?>) access.describeForCaller(qqWithoutMqtt, spec, caller).get("authFlows"))
            .extracting(flow -> ((AuthFlowDescriptor) flow).id())
            .containsExactly("wechat", "ptlogin");
        startRequest(aliceOnOtherReplica, "mobile").expectStatus().isEqualTo(503);
    }

    @Test
    void sharesEarliestQrDeadlineWithUcAndConsoleAndReleasesCapacityAtExpiry() {
        qrLifetimeSeconds.set(12);
        var issuedAt = now.get();
        var deadline = issuedAt.plusSeconds(12).toString();
        var body = startRequest(alice, "qqmusic").expectStatus().isOk()
            .expectBody(new ParameterizedTypeReference<Map<String, Object>>() {}).returnResult().getResponseBody();
        assertThat(body).containsEntry("slotDeadline", deadline);
        var op = (String) body.get("opId");
        for (var reader : List.of(alice, aliceOnOtherReplica)) {
            reader.get().uri(PROVIDER + "/binding/poll?opId={op}", op).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.state").isEqualTo("WAITING")
                .jsonPath("$.slotDeadline").isEqualTo(deadline);
        }
        console.get().uri(PROVIDER + "/accounts").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.reservations[0].slotDeadline").isEqualTo(deadline);

        now.set(issuedAt.plusSeconds(12));
        assertThat(pool.readQuota("qq").block().activeReservations()).isZero();
        for (var reader : List.of(alice, aliceOnOtherReplica)) {
            reader.get().uri(PROVIDER + "/binding/poll?opId={op}", op).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.state").isEqualTo("EXPIRED")
                .jsonPath("$.slotDeadline").isEqualTo(deadline);
        }
        alice.get().uri(PROVIDER + "/binding/status").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.activeReservation").doesNotExist();
        console.get().uri(PROVIDER + "/accounts").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.reservations").isEmpty();
        assertThat(closedSockets.getFirst()).isTrue();
        assertThat(start(alice, "qqmusic")).isNotEqualTo(op);
    }

    @Test
    void replacementKeepsTheQuotaLimitAndGetsItsOwnQrDeadline() {
        qrLifetimeSeconds.set(12);
        String old = start(alice, "qqmusic");
        now.updateAndGet(time -> time.plusSeconds(10));
        qrLifetimeSeconds.set(120);

        var body = startRequest(alice, "qqmusic").expectStatus().isOk()
            .expectBody(new ParameterizedTypeReference<Map<String, Object>>() {}).returnResult().getResponseBody();
        assertThat(body).containsEntry("slotDeadline", now.get().plusSeconds(120).toString());
        assertThat(body.get("opId")).isNotEqualTo(old);
        assertThat(closedSockets.getFirst()).isTrue();

        now.updateAndGet(time -> time.plusSeconds(2));
        assertWaiting(aliceOnOtherReplica, (String) body.get("opId"));
    }

    @Test
    void holderMaintenanceObservesCancellationFromTheOtherReplica() {
        String retired = start(alice, "qq");
        String stillActive = start(bob, "qqmusic");
        cancel(aliceOnOtherReplica, Map.of("opId", retired), true);
        assertThat(closedSockets.getFirst()).isFalse();

        maintenance.runOnce().collectList().block();

        assertThat(closedSockets.getFirst()).isTrue();
        assertThat(closedSockets.get(1)).isFalse();
        assertWaiting(bob, stillActive);
    }

    @Test
    void cancelPreventsAnAlreadyDispatchedConfirmationFromCommitting() {
        String op = start(alice, "qq");
        var caller = AudiencePolicy.CallerRoles.session(Set.of(AudiencePolicy.ROLE_AUTHENTICATED));
        String attemptId = pool.claimConfirmDispatch(new AccountPoolService.ClaimConfirmRequest(
            "qq", aliceOwner, op, caller, RequestGuard.DEFAULT_ROLE_CONTAINS, null, null, null, Duration.ofSeconds(30)
        )).block();
        cancel(alice, Map.of("opId", op), true);
        String next = start(alice, "qqmusic");

        assertThatThrownBy(() -> pool.commit(new AccountPoolService.CommitRequest(
            "qq", aliceOwner, op, attemptId, "fixture", caller, RequestGuard.DEFAULT_ROLE_CONTAINS, "fixture-account", null
        )).block()).isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.GONE));
        assertWaiting(alice, next);
    }

    @Test
    void consoleCancelReleasesTheSocketEvenIfTransportCloseFails() {
        String op = start(alice, "qq");
        failSocketClose.set(true);
        for (boolean first : List.of(true, false)) {
            console.post().uri(PROVIDER + "/accounts/cancel-reservation")
                .header(RequestGuard.WRITE_HEADER, "1")
                .bodyValue(Map.of("opId", op, "ownerKey", aliceOwner))
                .exchange().expectStatus().isOk()
                .expectBody().json("{\"canceled\":" + first + "}", JsonCompareMode.STRICT);
        }
        assertThat(closedSockets.getFirst()).isTrue();
        assertThat(qq.mqttSessions().activeCount()).isZero();
        alice.get().uri(PROVIDER + "/binding/poll?opId={op}", op).exchange().expectStatus().isEqualTo(410);
        assertWaiting(alice, start(alice, "qqmusic"));
    }

    @Test
    void aStaleBrowserOwnerCannotCancelTheCurrentUsersRound() {
        String op = start(alice, "qq");
        alice.post().uri(PROVIDER + "/binding/cancel")
            .header(RequestGuard.WRITE_HEADER, "1")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, "earlier-owner")
            .bodyValue(Map.of("opId", op))
            .exchange().expectStatus().isUnauthorized();
        assertWaiting(alice, op);
        assertThat(closedSockets.getFirst()).isFalse();
    }

    private static WebTestClient asUser(RouterFunction<ServerResponse> routes, String name, String role) {
        var authentication = new UsernamePasswordAuthenticationToken(
            name, "fixture", List.of(new SimpleGrantedAuthority("ROLE_" + role)));
        return WebTestClient.bindToRouterFunction(routes)
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)))
            .build();
    }

    private static String start(WebTestClient client, String flowId) {
        var body = startRequest(client, flowId).expectStatus().isOk()
            .expectBody(new ParameterizedTypeReference<Map<String, Object>>() {}).returnResult().getResponseBody();
        assertThat(body).isNotNull();
        return (String) body.get("opId");
    }

    private static WebTestClient.ResponseSpec startRequest(WebTestClient client, String flowId) {
        return client.post().uri(PROVIDER + "/binding/start")
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of("flowId", flowId)).exchange();
    }

    private static void cancel(WebTestClient client, Map<String, String> body, boolean canceled) {
        client.post().uri(PROVIDER + "/binding/cancel")
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(body)
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "private, no-store")
            .expectBody().json("{\"canceled\":" + canceled + ",\"opId\":\"" + body.get("opId") + "\"}",
                JsonCompareMode.STRICT);
    }

    private static void assertWaiting(WebTestClient client, String op) {
        client.get().uri(PROVIDER + "/binding/poll?opId={op}", op)
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.state").isEqualTo("WAITING");
    }

    private record DelayedQr(CompletableFuture<Void> requested, Sinks.One<SafeHttpClient.Response> reply) {
    }

    private static SafeHttpClient.Response qrReply(long expiresIn) {
        String json = """
            {"req":{"code":0,"data":{"qrcodeID":"%s","qrcode":"%s","expiresIn":%d}}}
            """.formatted(QR_FIXTURE, PNG_FIXTURE, expiresIn);
        return new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8));
    }

    private CompletableFuture<QqMqttClient.MqttSocket> connectFixtureSocket(
        String url, String protocol, QqMqttClient.MqttSocketListener listener
    ) {
        var closed = new AtomicBoolean();
        closedSockets.add(closed);
        return CompletableFuture.completedFuture(new QqMqttClient.MqttSocket() {
            @Override
            public void send(byte[] data) {
                int type = data[0] & 0xF0;
                if (type == QqMqttCodec.TYPE_CONNECT) {
                    listener.onBinary(new byte[] {QqMqttCodec.TYPE_CONNACK, 3, 0, 0, 0});
                } else if (type == (QqMqttCodec.TYPE_SUBSCRIBE & 0xF0)) {
                    listener.onBinary(new byte[] {QqMqttCodec.TYPE_SUBACK, 4, 0, 1, 0, 0});
                }
            }

            @Override
            public void close() {
                if (closed.compareAndSet(false, true)) {
                    listener.onClose("fixture socket closed");
                    if (failSocketClose.get()) throw new IllegalStateException("fixture socket failure");
                }
            }
        });
    }
}
