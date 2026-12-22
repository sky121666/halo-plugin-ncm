package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import cn.sky.music.provider.fnmusic.FnMusicProvider;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.AuthModels;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels;
import cn.sky.music.spi.model.MusicModels;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.ReasonPayload;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.json.JsonMapper;

class BindingNotificationAndHealthTest {
    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {};
    private static final String BASE = "/providers/netease/";
    private static final String SECRET_COOKIE = "MUSIC_U=secret_live_token_abc123; __csrf=csrf_999";
    private static final String VALID_PROFILE = """
        {"code":200,"account":{"id":17},"profile":{"userId":17,"nickname":"SkyListener"}}
        """;

    private final List<Subscription.Subscriber> subscribedUsers = new ArrayList<>();
    private final List<Subscription.InterestReason> subscribedReasons = new ArrayList<>();
    private final List<EmittedEvent> emittedEvents = new ArrayList<>();
    private final List<SafeHttpClient.Request> requests = new ArrayList<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-22T00:00:00Z"));
    private Mono<SafeHttpClient.Response> upstream;

    private ReactiveExtensionClient client;
    private V1SecretStore secrets;
    private AccountPoolService pools;
    private NeteaseProvider provider;
    private MusicMaintenanceScheduler scheduler;
    private WebTestClient member;
    private WebTestClient console;
    private NotificationCenter notificationCenter;
    private NotificationReasonEmitter emitter;
    private ExternalUrlSupplier externalUrl;
    private ProviderRegistry registry;
    private MusicAccessService access;
    private String owner;
    private User user;
    private final AtomicReference<MusicSettings.Notifications> notifSettings =
        new AtomicReference<>(MusicSettings.Notifications.DEFAULT);

    private record EmittedEvent(String reasonType, ReasonPayload payload) {
    }

    @BeforeEach
    void setUp() throws Exception {
        client = new FakeExtensionClient().client();
        MusicProvider.MusicClock clock = now::get;
        secrets = new V1SecretStore(client, SecretBox.fromMasterKeys("test", Map.of("test", new byte[32])));
        pools = new AccountPoolService(client, secrets, clock, PoolAdmission.defaults(), "node");
        var pool = pools.getOrCreatePool("netease").block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        client.update(pool).block();

        provider = new NeteaseProvider(req -> {
            requests.add(req);
            return upstream;
        }, clock);
        registry = new ProviderRegistry(List.of(provider));
        access = new MusicAccessService(registry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);

        notificationCenter = mock(NotificationCenter.class);
        when(notificationCenter.subscribe(any(), any())).thenAnswer(inv -> {
            subscribedUsers.add(inv.getArgument(0));
            subscribedReasons.add(inv.getArgument(1));
            return Mono.just(new Subscription());
        });

        emitter = (reasonType, customizer) -> {
            ReasonPayload.ReasonPayloadBuilder builder = ReasonPayload.builder();
            customizer.accept(builder);
            emittedEvents.add(new EmittedEvent(reasonType, builder.build()));
            return Mono.empty();
        };

        URL rawUrl = URI.create("https://blog.example.com/").toURL();
        externalUrl = mock(ExternalUrlSupplier.class);
        when(externalUrl.getRaw()).thenReturn(rawUrl);

        JsonMapper jsonMapper = JsonMapper.builder().build();
        ReactiveSettingFetcher fetcher = mock(ReactiveSettingFetcher.class);
        when(fetcher.getSettingValue("notifications")).thenAnswer(inv -> {
            var cfg = notifSettings.get();
            String json = "{\"expiryNotificationsEnabled\":" + cfg.expiryNotificationsEnabled()
                + ",\"backgroundProbeIntervalHours\":\"" + cfg.backgroundProbeIntervalHours() + "\"}";
            return Mono.just(jsonMapper.readTree(json));
        });
        when(fetcher.getSettingValue(org.mockito.ArgumentMatchers.argThat(k -> !"notifications".equals(k))))
            .thenReturn(Mono.empty());
        MusicSettings settings = new MusicSettings(fetcher);

        var notifications = new BindingNotificationService(notificationCenter, emitter, externalUrl, client, clock, settings);
        var rateLimiter = new RateLimiter(1024, clock);
        var guard = new RequestGuard(client, externalUrl);
        var uc = new MusicUcEndpoint(registry, pools, secrets, client, access, guard,
            clock, "node", settings, rateLimiter, new byte[32], null, notifications);
        var consoleEndpoint = new MusicConsoleEndpoint(registry, pools, secrets, client, access,
            new cn.sky.music.core.featured.PreflightJobService(clock), guard, clock, null, settings, null,
            notifications, rateLimiter);
        scheduler = new MusicMaintenanceScheduler(registry, pools, client, secrets, clock, notifications, settings);

        user = new User();
        var metadata = new Metadata();
        metadata.setName("member");
        metadata.setCreationTimestamp(now.get());
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        client.create(user).block();
        owner = AccountPoolService.deriveOwnerKey(user);

        var auth = new UsernamePasswordAuthenticationToken("member", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        member = WebTestClient.bindToRouterFunction(uc.endpoint()).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).configureClient()
            .defaultHeader(RequestGuard.WRITE_HEADER, "1")
            .defaultHeader(RequestGuard.EXPECTED_OWNER_HEADER, owner)
            .build();
        console = WebTestClient.bindToRouterFunction(consoleEndpoint.endpoint()).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).configureClient()
            .defaultHeader(RequestGuard.WRITE_HEADER, "1")
            .build();
    }

    private void bindCookie() {
        reply(200, VALID_PROFILE);
        String op = (String) member.post().uri(BASE + "binding/start")
            .bodyValue(Map.of("flowId", "cookie"))
            .exchange().expectStatus().isOk().expectBody(JSON).returnResult().getResponseBody().get("opId");
        String risk = (String) member.post().uri(BASE + "binding/risk-ack")
            .exchange().expectStatus().isOk().expectBody(JSON).returnResult().getResponseBody().get("riskToken");
        member.post().uri(BASE + "binding/confirm")
            .bodyValue(Map.of("opId", op, "riskToken", risk, "input", Map.of("cookie", SECRET_COOKIE)))
            .exchange().expectStatus().isOk();
    }

    private void reply(int status, String body) {
        upstream = Mono.just(new SafeHttpClient.Response(status, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private ProviderAccountPool.Binding binding() {
        return pools.getOrCreatePool("netease").block().getSpec().getBindings().get(owner);
    }

    @Test
    void bindingSubscribesUserAndProfileCheckEmitsNotificationExactlyOnceWithoutLeakingCookie() {
        bindCookie();
        assertThat(subscribedUsers).extracting(Subscription.Subscriber::getName).contains("member");
        assertThat(subscribedReasons).extracting(Subscription.InterestReason::getReasonType)
            .contains(BindingNotificationService.REASON_TYPE_BINDING_EXPIRED);
        assertThat(binding().getAuthFlowId()).isEqualTo("cookie");
        assertThat(binding().getVerifiedAt()).isEqualTo(now.get());

        // 首次检测到 301：状态转为 REBIND_REQUIRED 并触发 1 次通知
        reply(200, "{\"code\":301,\"message\":\"need login\"}");
        member.get().uri(BASE + "binding/status?refreshProfile=true")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED")
            .jsonPath("$.binding.authFlowId").isEqualTo("cookie");

        assertThat(emittedEvents).hasSize(1);
        var event = emittedEvents.getFirst();
        assertThat(event.reasonType()).isEqualTo(BindingNotificationService.REASON_TYPE_BINDING_EXPIRED);
        Reason.Subject subject = event.payload().getSubject();
        assertThat(subject.getUrl()).isEqualTo("https://blog.example.com/uc/music?provider=netease");
        Map<String, Object> attrs = event.payload().getAttributes();
        assertThat(attrs)
            .containsEntry("recipient", "member")
            .containsEntry("providerId", "netease")
            .containsEntry("accountDisplay", "SkyListener")
            .containsEntry("authMethodLabel", "Cookie 导入")
            .containsEntry("reconnectUrl", "https://blog.example.com/uc/music?provider=netease");
        assertThat(attrs.toString()).doesNotContain("MUSIC_U", "secret_live_token_abc123", "csrf_999");

        // 重复刷新不再重复发送通知
        member.get().uri(BASE + "binding/status?refreshProfile=true")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED");
        assertThat(emittedEvents).hasSize(1);
    }

    @Test
    void libraryReadRejectionMarksBindingExpiredAndNotifiesOnce() {
        bindCookie();
        reply(200, "{\"code\":301,\"message\":\"expired\"}");
        member.get().uri(BASE + "me/playlists")
            .exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("rebind_required");

        assertThat(binding().getStatus()).isEqualTo(ProviderAccountPool.BindingStatus.REBIND_REQUIRED);
        assertThat(emittedEvents).hasSize(1);
        assertThat(emittedEvents.getFirst().payload().getAttributes().toString())
            .doesNotContain("secret_live_token_abc123");

        member.get().uri(BASE + "me/playlists").exchange().expectStatus().isForbidden();
        assertThat(emittedEvents).hasSize(1);
    }

    @Test
    void schedulerIsDisabledByDefaultAndRunsWhenEnabledWithJitterAndBackoff() {
        bindCookie();
        requests.clear();

        // 默认关闭定时巡检：即使经过 30 小时也不产生额外外呼
        now.set(now.get().plus(Duration.ofHours(30)));
        assertThat(scheduler.probeStaleNonRefreshableBindings(provider).block()).isEqualTo(0);
        assertThat(requests).isEmpty();

        // 显式开启 12 小时巡检：重置时间基准为当前 boundAt + 6h（未满 12h 不探测）
        notifSettings.set(new MusicSettings.Notifications(true, 12));
        Instant base = binding().getVerifiedAt();
        now.set(base.plus(Duration.ofHours(6)));
        assertThat(scheduler.probeStaleNonRefreshableBindings(provider).block()).isEqualTo(0);
        assertThat(requests).isEmpty();

        // 推进 14 小时（覆盖 0-89 分钟随机抖动）：上游返回 429，退避 30 分钟且保持 ACTIVE、不发通知
        now.set(base.plus(Duration.ofHours(14)));
        reply(429, "rate limited");
        assertThat(scheduler.probeStaleNonRefreshableBindings(provider).block()).isEqualTo(0);
        assertThat(requests).hasSize(1);
        assertThat(binding().getStatus()).isEqualTo(ProviderAccountPool.BindingStatus.ACTIVE);
        assertThat(emittedEvents).isEmpty();

        // 退避窗口内不再重复探测
        now.set(now.get().plus(Duration.ofMinutes(10)));
        assertThat(scheduler.probeStaleNonRefreshableBindings(provider).block()).isEqualTo(0);
        assertThat(requests).hasSize(1);

        // 退避到期后探测成功：更新 verifiedAt
        now.set(now.get().plus(Duration.ofMinutes(25)));
        reply(200, VALID_PROFILE);
        assertThat(scheduler.probeStaleNonRefreshableBindings(provider).block()).isEqualTo(1);
        assertThat(binding().getVerifiedAt()).isEqualTo(now.get());
        assertThat(binding().getStatus()).isEqualTo(ProviderAccountPool.BindingStatus.ACTIVE);

        // 再次推进 14 小时：上游 301，标记 REBIND_REQUIRED 并通知
        now.set(now.get().plus(Duration.ofHours(14)));
        reply(200, "{\"code\":301}");
        assertThat(scheduler.probeStaleNonRefreshableBindings(provider).block()).isEqualTo(1);
        assertThat(binding().getStatus()).isEqualTo(ProviderAccountPool.BindingStatus.REBIND_REQUIRED);
        assertThat(emittedEvents).hasSize(1);
    }

    @Test
    void disabledExpiryNotificationsSuppressesNotificationOnExpiry() {
        notifSettings.set(new MusicSettings.Notifications(false, 0));
        bindCookie();
        reply(200, "{\"code\":301,\"message\":\"expired\"}");
        member.get().uri(BASE + "me/playlists").exchange().expectStatus().isForbidden();
        assertThat(binding().getStatus()).isEqualTo(ProviderAccountPool.BindingStatus.REBIND_REQUIRED);
        assertThat(emittedEvents).isEmpty();
    }

    @Test
    void consoleVerifyBindingChecksUpstreamWithoutLeakingCookieAndNotifiesOnce() {
        bindCookie();
        String bindingId = binding().getBindingId();

        // 1. VALID
        now.set(now.get().plus(Duration.ofMinutes(5)));
        reply(200, VALID_PROFILE);
        console.post().uri("/providers/netease/accounts/verify")
            .bodyValue(Map.of("bindingId", bindingId))
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.outcome").isEqualTo("VALID")
            .jsonPath("$.status").isEqualTo("ACTIVE")
            .jsonPath("$.notified").isEqualTo(false);
        assertThat(binding().getVerifiedAt()).isEqualTo(now.get());

        // 2. 429 -> UNAVAILABLE（不误标失效）
        reply(429, "rate limited");
        console.post().uri("/providers/netease/accounts/verify")
            .bodyValue(Map.of("bindingId", bindingId))
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.outcome").isEqualTo("UNAVAILABLE")
            .jsonPath("$.status").isEqualTo("ACTIVE")
            .jsonPath("$.notified").isEqualTo(false);
        assertThat(emittedEvents).isEmpty();

        // 3. 301 -> INVALID + 通知且零 Cookie 明文
        reply(200, "{\"code\":301}");
        var body = console.post().uri("/providers/netease/accounts/verify")
            .bodyValue(Map.of("bindingId", bindingId))
            .exchange().expectStatus().isOk()
            .expectBody(JSON).returnResult().getResponseBody();
        assertThat(body).containsEntry("outcome", "INVALID")
            .containsEntry("status", "REBIND_REQUIRED")
            .containsEntry("notified", true);
        assertThat(body.toString()).doesNotContain("MUSIC_U", "secret_live_token_abc123", "csrf_999");
        assertThat(emittedEvents).hasSize(1);
    }

    @Test
    void consoleTestNotificationSendsOnlyToCurrentAdmin() {
        console.post().uri("/notifications/test")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.sent").isEqualTo(true)
            .jsonPath("$.notificationsEnabled").isEqualTo(true)
            .jsonPath("$.recipient").isEqualTo("member");
        assertThat(emittedEvents).hasSize(1);
        assertThat(emittedEvents.getFirst().payload().getAttributes())
            .containsEntry("recipient", "member")
            .containsEntry("authMethodLabel", "通知渠道自检");
    }

    @Test
    void schedulerSkipsDeletedOrRecreatedUsers() {
        notifSettings.set(new MusicSettings.Notifications(true, 12));
        bindCookie();
        requests.clear();
        now.set(now.get().plus(Duration.ofHours(14)));
        client.delete(user).block();

        User recreated = new User();
        Metadata md = new Metadata();
        md.setName("member");
        md.setCreationTimestamp(now.get());
        recreated.setMetadata(md);
        recreated.setSpec(new User.UserSpec());
        client.create(recreated).block();

        reply(200, "{\"code\":301}");
        assertThat(scheduler.probeStaleNonRefreshableBindings(provider).block()).isEqualTo(0);
        assertThat(requests).isEmpty();
        assertThat(emittedEvents).isEmpty();
    }

    @Test
    void otherNonRefreshableProvidersEmitLocalizedBindingExpiredNotification() {
        var notifications = new BindingNotificationService(notificationCenter, emitter, externalUrl, client, now::get);
        SafeHttpClient unusedHttp = req -> Mono.error(new AssertionError("Unexpected HTTP call"));
        var subsonic = new SubsonicProvider(unusedHttp, now::get);
        var fnmusic = new FnMusicProvider(unusedHttp, now::get);
        var kugou = new KugouProvider(unusedHttp, now::get);

        record Case(MusicProvider provider, String flowId, String expectedLabel) {
        }
        List<Case> cases = List.of(
            new Case(subsonic, "apikey", "API Key"),
            new Case(fnmusic, "password", "密码登录"),
            new Case(kugou, "qr", "扫码登录")
        );

        for (Case tc : cases) {
            emittedEvents.clear();
            var b = new ProviderAccountPool.Binding();
            b.setBindingId("bind-" + tc.provider().descriptor().id());
            b.setAccountId("acc-1");
            b.setAuthFlowId(tc.flowId());
            var profile = new ProviderAccountPool.ProfileSummary();
            profile.setNickname("User-" + tc.provider().descriptor().id());
            b.setProfile(profile);

            notifications.notifyBindingExpired(tc.provider(), owner, b).block();

            assertThat(emittedEvents).hasSize(1);
            var attrs = emittedEvents.getFirst().payload().getAttributes();
            String pid = tc.provider().descriptor().id();
            assertThat(attrs)
                .containsEntry("recipient", "member")
                .containsEntry("providerId", pid)
                .containsEntry("providerName", tc.provider().descriptor().displayName())
                .containsEntry("authMethodLabel", tc.expectedLabel())
                .containsEntry("actionHint", "请前往个人中心重新连接该音乐账号。")
                .containsEntry("reconnectUrl", "https://blog.example.com/uc/music?provider=" + pid);
        }
    }

    @Test
    void qqRefreshFailureAndExpiredLeaseNotifyExactlyOnce() {
        var settings = new MusicSettings(null);
        var notifications = new BindingNotificationService(notificationCenter, emitter, externalUrl, client, now::get, settings);
        AtomicReference<Mono<MusicModels.UserProfile>> profileReply = new AtomicReference<>(
            Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "qq rejected")));
        AtomicReference<Mono<AuthModels.RefreshResult>> refreshReply = new AtomicReference<>(
            Mono.just(new AuthModels.RefreshResult(false, true, Map.of(), null, "expired")));

        var qq = new StubProvider(
            "qq", "QQ 音乐", "qqmusic", MusicProvider.AuthFlowKind.QR, true,
            ctx -> profileReply.get(),
            ctx -> refreshReply.get(),
            (ctx, trackId) -> Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "play rejected"))
        );
        var qqRegistry = new ProviderRegistry(List.of(qq));
        var qqPool = pools.getOrCreatePool("qq").block();
        qqPool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        client.update(qqPool).block();

        var qqAccess = new MusicAccessService(qqRegistry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), now::get), now::get);
        var guard = new RequestGuard(client, externalUrl);
        var qqUc = new MusicUcEndpoint(qqRegistry, pools, secrets, client, qqAccess, guard,
            now::get, "node", settings, new RateLimiter(1024, now::get), new byte[32], null, notifications);
        var auth = new UsernamePasswordAuthenticationToken("member", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        var qqMember = WebTestClient.bindToRouterFunction(qqUc.endpoint())
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .configureClient()
            .defaultHeader(RequestGuard.WRITE_HEADER, "1")
            .defaultHeader(RequestGuard.EXPECTED_OWNER_HEADER, owner)
            .build();

        // Case A: 续期明确返回 rebindRequired=true -> 标 REBIND_REQUIRED 并通知一次
        seedActiveBinding("qq", "qq-bind-1", "qqmusic", null);
        emittedEvents.clear();
        qqMember.get().uri("/providers/qq/binding/status?refreshProfile=true")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED");

        assertThat(emittedEvents).hasSize(1);
        assertThat(emittedEvents.getFirst().payload().getAttributes())
            .containsEntry("providerId", "qq")
            .containsEntry("authMethodLabel", "QQ 音乐扫码")
            .containsEntry("reconnectUrl", "https://blog.example.com/uc/music?provider=qq");

        // 重复刷新不重复发通知
        qqMember.get().uri("/providers/qq/binding/status?refreshProfile=true")
            .exchange().expectStatus().isOk();
        assertThat(emittedEvents).hasSize(1);

        // Case B: 一次性续期租约已过期 -> claimRejectedRefresh 回收并标 REBIND_REQUIRED -> 通知一次
        var expiredLease = new ProviderAccountPool.RefreshLease();
        expiredLease.setOpId("expired-op-1");
        expiredLease.setAttemptId("expired-att-1");
        expiredLease.setHolderNodeId("other-node");
        expiredLease.setLeaseEpoch(1L);
        expiredLease.setState(ProviderAccountPool.DispatchState.DISPATCHED);
        expiredLease.setOneTimeRefreshToken(true);
        expiredLease.setIdempotencyKey(null);
        expiredLease.setCandidateCredSecretName("music-v1-cred-qq-cand-expired");
        expiredLease.setDispatchedAt(now.get().minus(Duration.ofMinutes(5)));
        expiredLease.setExpiresAt(now.get().minus(Duration.ofSeconds(10)));
        seedActiveBinding("qq", "qq-bind-2", "qqmusic", expiredLease);
        emittedEvents.clear();

        qqMember.get().uri("/providers/qq/binding/status?refreshProfile=true")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.binding.status").isEqualTo("REBIND_REQUIRED");

        assertThat(emittedEvents).hasSize(1);
        assertThat(emittedEvents.getFirst().payload().getAttributes())
            .containsEntry("providerId", "qq")
            .containsEntry("authMethodLabel", "QQ 音乐扫码");

        qqMember.get().uri("/providers/qq/binding/status?refreshProfile=true")
            .exchange().expectStatus().isOk();
        assertThat(emittedEvents).hasSize(1);
    }

    @Test
    void frontstagePlayTracksPersonalNonRefreshableRebindAndIgnoresGuestOrRefreshable() {
        var settings = new MusicSettings(null);
        var notifications = new BindingNotificationService(notificationCenter, emitter, externalUrl, client, now::get, settings);
        AtomicReference<Mono<MediaModels.PlayResolution>> nePlay = new AtomicReference<>(
            Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "play rejected")));
        AtomicReference<Mono<MediaModels.PlayResolution>> qqPlay = new AtomicReference<>(
            Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "qq play rejected")));

        var neStub = new StubProvider(
            "netease", "网抑云", "cookie", MusicProvider.AuthFlowKind.COOKIE, false,
            ctx -> Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "unused")),
            ctx -> Mono.just(new AuthModels.RefreshResult(false, false, Map.of(), null, "unsupported")),
            (ctx, trackId) -> nePlay.get()
        );
        var qqStub = new StubProvider(
            "qq", "QQ 音乐", "qqmusic", MusicProvider.AuthFlowKind.QR, true,
            ctx -> Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "unused")),
            ctx -> Mono.just(new AuthModels.RefreshResult(false, true, Map.of(), null, "expired")),
            (ctx, trackId) -> qqPlay.get()
        );
        var frontRegistry = new ProviderRegistry(List.of(neStub, qqStub));
        var qqPool = pools.getOrCreatePool("qq").block();
        qqPool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        client.update(qqPool).block();

        var frontAccess = new MusicAccessService(frontRegistry, pools, secrets, client,
            new MediaTicketService(MediaTicketService.randomKey(), now::get), now::get);
        var guard = new RequestGuard(client, externalUrl);
        var proxy = new MediaProxyHandler(frontAccess, guard, settings, req -> Mono.error(new AssertionError("No proxy")));
        var front = new MusicFrontstageRouter(frontRegistry, pools, frontAccess, proxy, guard,
            settings, new RateLimiter(1024, now::get), client, null, notifications);

        var auth = new UsernamePasswordAuthenticationToken("member", "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        var memberFront = WebTestClient.bindToRouterFunction(front.musicV1Routes())
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .configureClient()
            .build();
        var guestFront = WebTestClient.bindToRouterFunction(front.musicV1Routes()).build();

        String neRef = ResourceRefCodec.encode(new ResourceRef("netease", null, ResourceKind.TRACK, "123"));
        String qqRef = ResourceRefCodec.encode(new ResourceRef("qq", null, ResourceKind.TRACK, "456"));

        // Case A: 非续期音源个人播放抛 MusicException(REBIND_REQUIRED) -> 标失效并通知 1 次
        seedActiveBinding("netease", "ne-play-1", "cookie", null);
        emittedEvents.clear();
        nePlay.set(Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "play rejected")));
        memberFront.get().uri("/music/v1/play/" + neRef)
            .exchange().expectStatus().isForbidden();
        assertThat(pools.getOrCreatePool("netease").block().getSpec().getBindings().get(owner).getStatus())
            .isEqualTo(ProviderAccountPool.BindingStatus.REBIND_REQUIRED);
        assertThat(emittedEvents).hasSize(1);
        assertThat(emittedEvents.getFirst().payload().getAttributes())
            .containsEntry("providerId", "netease")
            .containsEntry("authMethodLabel", "Cookie 导入");

        // Case B: 非续期音源个人播放返回 PlayResolution.rebindRequired -> 标失效并通知 1 次
        seedActiveBinding("netease", "ne-play-2", "cookie", null);
        emittedEvents.clear();
        nePlay.set(Mono.just(MediaModels.PlayResolution.rebindRequired("standard", "expired")));
        memberFront.get().uri("/music/v1/play/" + neRef)
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.status").isEqualTo("REBIND_REQUIRED");
        assertThat(pools.getOrCreatePool("netease").block().getSpec().getBindings().get(owner).getStatus())
            .isEqualTo(ProviderAccountPool.BindingStatus.REBIND_REQUIRED);
        assertThat(emittedEvents).hasSize(1);

        // Case C: 可续期 QQ 个人播放抛 REBIND_REQUIRED -> 不直接标失效、不通知
        seedActiveBinding("qq", "qq-play-1", "qqmusic", null);
        emittedEvents.clear();
        memberFront.get().uri("/music/v1/play/" + qqRef)
            .exchange().expectStatus().isForbidden();
        assertThat(pools.getOrCreatePool("qq").block().getSpec().getBindings().get(owner).getStatus())
            .isEqualTo(ProviderAccountPool.BindingStatus.ACTIVE);
        assertThat(emittedEvents).isEmpty();

        // Case D: 游客播放非续期音源抛 REBIND_REQUIRED -> 不影响已绑定用户、不通知
        seedActiveBinding("netease", "ne-play-3", "cookie", null);
        emittedEvents.clear();
        nePlay.set(Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "guest rejected")));
        guestFront.get().uri("/music/v1/play/" + neRef)
            .exchange().expectStatus().isForbidden();
        assertThat(pools.getOrCreatePool("netease").block().getSpec().getBindings().get(owner).getStatus())
            .isEqualTo(ProviderAccountPool.BindingStatus.ACTIVE);
        assertThat(emittedEvents).isEmpty();
    }

    private void seedActiveBinding(
        String providerId,
        String bindingId,
        String authFlowId,
        ProviderAccountPool.RefreshLease refreshLease
    ) {
        String secretName = "music-v1-cred-" + providerId + "-" + bindingId;
        var meta = new V1SecretStore.SecretMeta(secretName, providerId, "cred", owner,
            "op-" + bindingId, now.get().plus(Duration.ofDays(1)), false, "test");
        secrets.createImmutable(meta, Map.of("token", "tok-" + bindingId, "uin", "17")).block();
        var pool = pools.getOrCreatePool(providerId).block();
        var b = new ProviderAccountPool.Binding();
        b.setBindingId(bindingId);
        b.setAccountId("17");
        b.setSecretName(secretName);
        b.setCredentialVersion(1L);
        b.setAuthzEpoch(pool.getSpec().getAuthzEpoch());
        b.setStatus(ProviderAccountPool.BindingStatus.ACTIVE);
        b.setAuthFlowId(authFlowId);
        var profile = new ProviderAccountPool.ProfileSummary();
        profile.setNickname("SkyListener");
        b.setProfile(profile);
        b.setBoundAt(now.get());
        b.setVerifiedAt(now.get());
        b.setRefreshLease(refreshLease);
        pool.getSpec().getBindings().put(owner, b);
        client.update(pool).block();
    }

    private static final class StubProvider implements
        MusicProvider,
        MusicProvider.AuthCapability,
        MusicProvider.LibraryReadCapability,
        MusicProvider.PlaybackCapability {

        private final ProviderDescriptor desc;
        private final boolean refreshable;
        private final Function<CallerContext, Mono<MusicModels.UserProfile>> profileFn;
        private final Function<CallerContext, Mono<AuthModels.RefreshResult>> refreshFn;
        private final java.util.function.BiFunction<CallerContext, String, Mono<MediaModels.PlayResolution>> playFn;

        StubProvider(
            String id,
            String displayName,
            String flowId,
            AuthFlowKind flowKind,
            boolean refreshable,
            Function<CallerContext, Mono<MusicModels.UserProfile>> profileFn,
            Function<CallerContext, Mono<AuthModels.RefreshResult>> refreshFn,
            java.util.function.BiFunction<CallerContext, String, Mono<MediaModels.PlayResolution>> playFn
        ) {
            this.desc = new ProviderDescriptor(
                id, displayName, new Badge("M", "#000000"), 1, ProviderDescriptor.SURFACE_AUDIO,
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM,
                Set.of(CapabilityFamily.AUTH, CapabilityFamily.LIBRARY_READ, CapabilityFamily.PLAYBACK),
                List.of(new AuthFlowDescriptor(flowId, flowKind, flowId, true, false, List.of())),
                Set.of(), false, List.of());
            this.refreshable = refreshable;
            this.profileFn = profileFn;
            this.refreshFn = refreshFn;
            this.playFn = playFn;
        }

        @Override
        public ProviderDescriptor descriptor() {
            return desc;
        }

        @Override
        public Set<Operation> operations() {
            return Set.of(Operation.AUTH, Operation.PROFILE, Operation.PLAYBACK);
        }

        @Override
        public Mono<AuthModels.AuthStartResult> startAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> input, Map<String, String> deviceFields
        ) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public Mono<AuthModels.AuthConfirmResult> confirmAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
        ) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public boolean supportsCredentialRefresh() {
            return refreshable;
        }

        @Override
        public Mono<AuthModels.RefreshResult> refreshCredentials(CallerContext ctx) {
            return refreshFn.apply(ctx);
        }

        @Override
        public Mono<MusicModels.UserProfile> getProfile(CallerContext ctx) {
            return profileFn.apply(ctx);
        }

        @Override
        public Mono<List<MusicModels.PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
            return Mono.just(List.of());
        }

        @Override
        public Mono<MediaModels.PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
            return playFn.apply(ctx, trackId);
        }
    }
}
