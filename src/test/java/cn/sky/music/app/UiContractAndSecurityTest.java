package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.featured.PreflightJobService;
import cn.sky.music.core.http.SafeHttpClientImpl;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool.LibraryWriteMode;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.SafeNetworkGuard;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.fnmusic.FnMusicProvider;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.MediaModels;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.Track;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.model.AttributeValueQuotes;
import org.thymeleaf.model.IModel;
import org.thymeleaf.model.IModelFactory;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.Secret;
import run.halo.app.plugin.PluginContext;

/**
 * 覆盖 P0/P1 后台 UI 契约与安全边界：
 * bindMode 禁 ALL、名额上限绑定 HARD_DELETE_QUEUE_CAP/2、代理凭据走 Secret 且禁止 URL 明文 userinfo、
 * resolveClientIp 空 CIDR fail-closed、分享链接数据驱动解析、预检取消续跑与问题明细。
 */
class UiContractAndSecurityTest {

    private static final MusicProvider.MusicClock FIXED_CLOCK = () -> Instant.parse("2026-12-09T02:00:00Z");

    private AccountPoolService newPoolService() {
        var fake = new FakeExtensionClient();
        var box = SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32]));
        var store = new V1SecretStore(fake.client(), box);
        return new AccountPoolService(fake.client(), store, FIXED_CLOCK, PoolAdmission.defaults(), "node-test");
    }

    @Test
    void rejectsBindModeAllAndQuotaAboveHardDeleteSafeCap() {
        AccountPoolService svc = newPoolService();
        var quota = svc.readQuota("netease").block();
        assertThat(quota).isNotNull();
        assertThat(quota.maxAllowedBindings()).isEqualTo(PoolAdmission.defaults().hardDeleteQueueCap() / 2);

        assertThatThrownBy(() -> svc.updatePolicy("netease", new AccountPoolService.PolicyUpdate(
            true, AudiencePolicy.Mode.ALL, Set.of(),
            AudiencePolicy.Mode.ALL, Set.of(),
            LibraryWriteMode.INHERIT_BIND, quota.poolVersion())).block())
            .isInstanceOf(MusicException.class)
            .hasMessageContaining("bindMode cannot be ALL");

        assertThatThrownBy(() -> svc.updateQuota("netease", quota.maxAllowedBindings() + 1, quota.poolVersion()).block())
            .isInstanceOf(MusicException.class)
            .hasMessageContaining("maxBindings must be between 0 and " + quota.maxAllowedBindings());

        var updated = svc.updateQuota("netease", 5, quota.poolVersion()).block();
        assertThat(updated).isNotNull();
        assertThat(updated.effectiveMaxBindings()).isEqualTo(5);
    }

    @Test
    void outboundProxyResolvesHaloSecretAndRejectsPlaintextUrlUserInfo() {
        var fake = new FakeExtensionClient();
        Secret sec = new Secret();
        Metadata meta = new Metadata();
        meta.setName("proxy-auth-secret");
        sec.setMetadata(meta);
        sec.setStringData(Map.of("username", "alice", "password", "p@ss:word"));
        fake.client().create(sec).block();

        MusicSettings settings = new MusicSettings(null, fake.client()) {
            @Override
            public Mono<Network> network() {
                return Mono.just(new Network(
                    "http://127.0.0.1:7890", "proxy-auth-secret", false, List.of(), 1,
                    120, 120, 30, 300, 600, 16, 2));
            }
        };
        SafeHttpClientImpl.OutboundProxy resolved = settings.resolveOutboundProxy().block();
        assertThat(resolved).isNotNull();
        assertThat(resolved.url()).isEqualTo("http://127.0.0.1:7890");
        assertThat(resolved.username()).isEqualTo("alice");
        assertThat(resolved.password()).isEqualTo("p@ss:word");

        // URL 内嵌 user:pass@ 必须被拒绝
        var badHttp = SafeHttpClientImpl.withProxyConfig(
            id -> Mono.empty(),
            () -> Mono.just(new SafeHttpClientImpl.OutboundProxy("http://user:pass@127.0.0.1:7890", "", "")));
        assertThatThrownBy(() -> badHttp.execute(
            MusicProvider.SafeHttpClient.Request.get("https://example.com/", Map.of(), null)).block())
            .isInstanceOf(MusicException.class)
            .hasMessageContaining("outboundProxySecret");
        badHttp.shutdown();

        // https:// 代理未实现代理端 TLS 握手前必须明确拒绝
        var httpsProxy = SafeHttpClientImpl.withProxyConfig(
            id -> Mono.empty(),
            () -> Mono.just(new SafeHttpClientImpl.OutboundProxy("https://proxy.example.com:8443", "", "")));
        assertThatThrownBy(() -> httpsProxy.execute(
            MusicProvider.SafeHttpClient.Request.get("https://example.com/", Map.of(), null)).block())
            .isInstanceOf(MusicException.class)
            .hasMessageContaining("HTTPS proxy");
        httpsProxy.shutdown();
    }

    @Test
    void resolveClientIpFailsClosedWhenTrustedProxiesEmpty() {
        var req = MockServerHttpRequest.get("/music/v1/providers")
            .remoteAddress(new InetSocketAddress("203.0.113.5", 12345))
            .header("X-Forwarded-For", "198.51.100.7")
            .build();
        ServerRequest sr = ServerRequest.create(MockServerWebExchange.from(req), List.of());

        var unsafeEnabledEmpty = new MusicSettings.Network(
            "", "", true, List.of(), 1, 120, 120, 30, 300, 600, 16, 2);
        assertThat(MusicSettings.resolveClientIp(sr, unsafeEnabledEmpty)).isEqualTo("203.0.113.5");

        var trusted = new MusicSettings.Network(
            "", "", true, List.of(SafeNetworkGuard.Cidr.parse("203.0.113.0/24")), 1, 120, 120, 30, 300, 600, 16, 2);
        assertThat(MusicSettings.resolveClientIp(sr, trusted)).isEqualTo("198.51.100.7");

        // XFF 链短于 proxyHops 时必须回退到 TCP 对端，绝不退回到第一段
        var multiHop = new MusicSettings.Network(
            "", "", true, List.of(SafeNetworkGuard.Cidr.parse("203.0.113.0/24")), 2, 120, 120, 30, 300, 600, 16, 2);
        assertThat(MusicSettings.resolveClientIp(sr, multiHop)).isEqualTo("203.0.113.5");

        // 非法 IP 文本必须回退到 TCP 对端，绝不污染限流桶键
        var bogusReq = MockServerHttpRequest.get("/music/v1/providers")
            .remoteAddress(new InetSocketAddress("203.0.113.5", 12345))
            .header("X-Forwarded-For", "not-an-ip, spoofed.host")
            .build();
        assertThat(MusicSettings.resolveClientIp(
            ServerRequest.create(MockServerWebExchange.from(bogusReq), List.of()), trusted))
            .isEqualTo("203.0.113.5");

        // 合法 IPv4-mapped IPv6 应规范化为标准 IPv4 字符串
        var mappedReq = MockServerHttpRequest.get("/music/v1/providers")
            .remoteAddress(new InetSocketAddress("203.0.113.5", 12345))
            .header("X-Forwarded-For", "[::ffff:198.51.100.77]")
            .build();
        assertThat(MusicSettings.resolveClientIp(
            ServerRequest.create(MockServerWebExchange.from(mappedReq), List.of()), trusted))
            .isEqualTo("198.51.100.77");
    }

    @Test
    void defaultPageTitleIsWangYiYun() {
        assertThat(MusicSettings.Frontstage.DEFAULT.pageTitle()).isEqualTo("网抑云");
    }

    @Test
    void providersParseTheirOwnShareLinksWithoutCentralHardcoding() {
        var noop = new SafeHttpClientImpl(id -> Mono.empty());
        var ncm = new NeteaseProvider(noop, FIXED_CLOCK);
        var qq = new QqProvider(noop, FIXED_CLOCK);
        var kugou = new KugouProvider(noop, FIXED_CLOCK);
        try {
            assertThat(ncm.parseShareLink("分享歌单 https://music.163.com/#/playlist?id=24381616&userid=1"))
                .contains(new MusicProvider.ParsedLink(ResourceKind.PLAYLIST, "24381616"));
            assertThat(ncm.parseShareLink("https://y.music.163.com/m/song?id=186016"))
                .contains(new MusicProvider.ParsedLink(ResourceKind.TRACK, "186016"));
            assertThat(qq.parseShareLink("https://y.qq.com/n/ryqq/songDetail/0039MnYb0qxYhV"))
                .contains(new MusicProvider.ParsedLink(ResourceKind.TRACK, "0039MnYb0qxYhV"));
            assertThat(qq.parseShareLink("https://y.qq.com/n/ryqq/playlist/8812345678"))
                .contains(new MusicProvider.ParsedLink(ResourceKind.PLAYLIST, "8812345678"));
            assertThat(kugou.parseShareLink("https://www.kugou.com/yy/special/single/123456.html"))
                .contains(new MusicProvider.ParsedLink(ResourceKind.PLAYLIST, "123456"));
            assertThat(ncm.parseShareLink("https://y.qq.com/n/ryqq/playlist/8812345678")).isEmpty();
        } finally {
            noop.shutdown();
        }
    }

    @Test
    void preflightJobResumesFromCanceledAndExposesIssuesAndListing() throws Exception {
        var svc = new PreflightJobService(FIXED_CLOCK);
        Track t1 = sampleTrack("1", "晴天", AvailabilityHint.UNKNOWN);
        Track t2 = sampleTrack("2", "VIP 曲目", AvailabilityHint.TRIAL_ONLY);
        Track t3 = sampleTrack("3", "无版权", AvailabilityHint.UNAVAILABLE);
        AtomicInteger probesForT1 = new AtomicInteger();
        CountDownLatch t1Done = new CountDownLatch(1);
        CountDownLatch blockT4 = new CountDownLatch(1);
        Track t4 = sampleTrack("4", "慢探针", AvailabilityHint.UNKNOWN);

        var first = svc.startOrReuse("fp-1", "rev-1", List.of(t1, t2, t3, t4), 1, id -> {
            if ("1".equals(id)) {
                probesForT1.incrementAndGet();
                t1Done.countDown();
                return Mono.just(MediaModels.PlayStatus.FULL);
            }
            return Mono.fromCallable(() -> {
                blockT4.await(2, TimeUnit.SECONDS);
                return MediaModels.PlayStatus.FULL;
            });
        }, null);

        assertThat(t1Done.await(3, TimeUnit.SECONDS)).isTrue();
        // 等待 t1/t2/t3 推进后取消
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            var cur = svc.get(first.jobId()).orElseThrow();
            if (cur.full() + cur.trial() + cur.unavailable() >= 3) break;
            Thread.sleep(20);
        }
        assertThat(svc.cancel(first.jobId())).isTrue();
        blockT4.countDown();

        // 同版本续跑：已核验的 t1 不应重复探测
        CountDownLatch finished = new CountDownLatch(1);
        var resumed = svc.startOrReuse("fp-1", "rev-1", List.of(t1, t2, t3, t4), 2, id -> {
            if ("1".equals(id)) probesForT1.incrementAndGet();
            return Mono.just(MediaModels.PlayStatus.FULL);
        }, summary -> {
            finished.countDown();
            return Mono.empty();
        });

        assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
        long doneDeadline = System.currentTimeMillis() + 3000;
        var done = svc.get(resumed.jobId()).orElseThrow();
        while (done.state() == PreflightJobService.JobState.RUNNING && System.currentTimeMillis() < doneDeadline) {
            Thread.sleep(10);
            done = svc.get(resumed.jobId()).orElseThrow();
        }
        assertThat(done.state()).isEqualTo(PreflightJobService.JobState.COMPLETED);
        assertThat(done.full()).isEqualTo(2);
        assertThat(done.trial()).isEqualTo(1);
        assertThat(done.unavailable()).isEqualTo(1);
        assertThat(done.issues()).extracting(PreflightJobService.TrackIssue::itemId)
            .containsExactlyInAnyOrder("2", "3");
        assertThat(probesForT1.get()).isEqualTo(1);
        assertThat(svc.listLatestByFeatured()).extracting(PreflightJobService.JobStatus::jobId)
            .contains(resumed.jobId());
    }

    @Test
    void consoleServerEndpointsEnforceLanAllowlistOnCreateAndUpdateInPlace() {
        var fake = new FakeExtensionClient();
        User admin = new User();
        Metadata uMeta = new Metadata();
        uMeta.setName("admin");
        uMeta.setCreationTimestamp(FIXED_CLOCK.now());
        uMeta.setAnnotations(Map.of("rbac.authorization.halo.run/role-names", "[\"super-role\"]"));
        admin.setMetadata(uMeta);
        admin.setSpec(new User.UserSpec());
        fake.client().create(admin).block();

        var box = SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32]));
        var store = new V1SecretStore(fake.client(), box);
        var pool = new AccountPoolService(fake.client(), store, FIXED_CLOCK, PoolAdmission.defaults(), "node-test");
        List<String> evicted = new ArrayList<>();
        var safeHttp = new SafeHttpClientImpl(id -> Mono.empty()) {
            @Override
            public void evictServer(String serverId) {
                evicted.add(serverId);
                super.evictServer(serverId);
            }
        };
        try {
            var fnProvider = new FnMusicProvider(safeHttp, FIXED_CLOCK);
            var registry = new ProviderRegistry(List.of(fnProvider));
            var tickets = new MediaTicketService(box.deriveSubKeyOrNull("media-ticket-hmac-v1"), FIXED_CLOCK);
            var access = new MusicAccessService(registry, pool, store, fake.client(), tickets, FIXED_CLOCK);
            var guard = new RequestGuard(fake.client(), null);
            var settings = new MusicSettings(null);
            var endpoint = new MusicConsoleEndpoint(
                registry, pool, store, fake.client(), access,
                new PreflightJobService(FIXED_CLOCK), guard, FIXED_CLOCK, safeHttp, settings);

            var auth = new UsernamePasswordAuthenticationToken("admin", "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_super-role"), new SimpleGrantedAuthority("ROLE_authenticated")));
            WebTestClient web = WebTestClient.bindToRouterFunction(endpoint.endpoint())
                .webFilter((exchange, chain) -> chain.filter(exchange)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
                .build();

            // 1. 创建内网服务器但未开启 allowLan -> 必须当场拦截返回 403
            web.post().uri("/providers/fnmusic/servers/create")
                .header(RequestGuard.WRITE_HEADER, "1")
                .bodyValue(Map.of(
                    "displayName", "飞牛内网",
                    "baseUrl", "http://10.255.255.246:5666/",
                    "allowLan", false))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.message").value(msg ->
                    assertThat(String.valueOf(msg)).contains("Private LAN address rejected"));

            // 2. 开启 allowLan 且 CIDR 覆盖目标 IP -> 创建成功
            web.post().uri("/providers/fnmusic/servers/create")
                .header(RequestGuard.WRITE_HEADER, "1")
                .bodyValue(Map.of(
                    "displayName", "飞牛内网",
                    "baseUrl", "http://10.255.255.246:5666/",
                    "allowLan", true,
                    "allowedLanCidrs", List.of("10.255.255.246/32")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.allowLan").isEqualTo(true)
                .jsonPath("$.allowedLanCidrs[0]").isEqualTo("10.255.255.246/32");

            // 3. 历史遗留的 allowLan=false 内网服务器，支持通过 update 原地开启 allowLan + CIDR 并驱逐连接池缓存
            String legacyId = UUID.randomUUID().toString();
            ServerDefinition.Spec legacySpec = new ServerDefinition.Spec();
            legacySpec.setDisplayName("飞牛test");
            legacySpec.setBaseUrl("http://10.255.255.246:5666/");
            legacySpec.setAllowLan(false);
            legacySpec.setAllowedLanCidrs(List.of());
            fake.client().create(ServerDefinition.create("fnmusic", legacyId, legacySpec)).block();
            pool.registerServer("fnmusic", legacyId).block();

            // 仅改名称（未传 allowLan）保持向后兼容
            web.put().uri("/providers/fnmusic/servers/" + legacyId)
                .header(RequestGuard.WRITE_HEADER, "1")
                .bodyValue(Map.of("displayName", "飞牛test-renamed"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.displayName").isEqualTo("飞牛test-renamed");

            // 原地开启 allowLan + CIDR 成功且触发 evictServer
            web.put().uri("/providers/fnmusic/servers/" + legacyId)
                .header(RequestGuard.WRITE_HEADER, "1")
                .bodyValue(Map.of(
                    "displayName", "飞牛test",
                    "allowLan", true,
                    "allowedLanCidrs", List.of("10.255.255.246/32")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.allowLan").isEqualTo(true)
                .jsonPath("$.allowedLanCidrs[0]").isEqualTo("10.255.255.246/32");
            assertThat(evicted).contains(legacyId);

            // 在内网地址上再关闭 allowLan -> 拒绝 403
            web.put().uri("/providers/fnmusic/servers/" + legacyId)
                .header(RequestGuard.WRITE_HEADER, "1")
                .bodyValue(Map.of("allowLan", false))
                .exchange()
                .expectStatus().isForbidden();
        } finally {
            safeHttp.shutdown();
        }
    }

    @Test
    void optionalAiSegmentationAlignsShiftedAndMismatchedLinesSafely() {
        List<String> input = List.of("第一句", "", "1: 原文数字", "第三句", "第四句");
        // Simulate LLM skipping the blank line and echoing "3: " prefix on one line while hallucinating the last line
        Map<String, Object> raw = Map.of("lines", List.of(
            List.of("第一", "句"),
            List.of("1:", " ", "原文", "数字"),
            List.of("3: ", "第", "三句"),
            List.of("胡说八道")
        ));
        Map<String, Object> normalized = OptionalAiFoundationBridge.normalizeSegmentationOutput(input, raw);
        @SuppressWarnings("unchecked")
        List<List<String>> rows = (List<List<String>>) normalized.get("lines");
        assertThat(rows).hasSize(5);
        assertThat(rows.get(0)).containsExactly("第一", "句");
        assertThat(rows.get(1)).isEmpty();
        assertThat(rows.get(2)).containsExactly("1:", " ", "原文", "数字");
        assertThat(rows.get(3)).containsExactly("第", "三句");
        assertThat(rows.get(4)).isNull();

        assertThatThrownBy(() -> OptionalAiFoundationBridge.normalizeSegmentationOutput(
            List.of("你好世界", "再见"),
            Map.of("lines", List.of(List.of("完全无关"), List.of("也无关")))))
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void musicSettingsFrontstageNormalizesBrandingAndPublicBrandingEndpointReturnsConfig() {
        var customFront = new MusicSettings.Frontstage(
            true, " 极光音乐 ", "私人多源音乐站", "javascript:alert(1)", "local", false, true, "AUTHENTICATED");
        assertThat(customFront.pageTitle()).isEqualTo("极光音乐");
        assertThat(customFront.pageSubtitle()).isEqualTo("私人多源音乐站");
        assertThat(customFront.pageIcon()).isEqualTo(MusicSettings.DEFAULT_PAGE_ICON);
        assertThat(customFront.defaultHomeTab()).isEqualTo("local");
        assertThat(customFront.showMyPlaylistsTab()).isFalse();
        assertThat(customFront.showLocalTab()).isTrue();
        assertThat(MusicSettings.normalizePageIcon("/upload/2026/brand.webp")).isEqualTo("/upload/2026/brand.webp");
        assertThat(MusicSettings.normalizePageIcon("https://cdn.5ee.net/icon.png")).isEqualTo("https://cdn.5ee.net/icon.png");
        assertThat(MusicSettings.normalizePageIcon("//evil.example.com/a.png")).isEqualTo(MusicSettings.DEFAULT_PAGE_ICON);

        var fake = new FakeExtensionClient();
        var pool = newPoolService();
        var registry = new ProviderRegistry(List.of());
        var tickets = new MediaTicketService(MediaTicketService.randomKey(), FIXED_CLOCK);
        var access = new MusicAccessService(registry, pool,
            new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32]))),
            fake.client(), tickets, FIXED_CLOCK);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Frontstage> frontstage() {
                return Mono.just(new Frontstage(
                    true, "极光音乐", "多源音乐站", "/upload/brand.png", "featured", false, false, "ALL"));
            }
        };
        var endpoint = new MusicPublicEndpoint(
            registry, pool, access, new RequestGuard(fake.client(), null), fake.client(), settings,
            (run.halo.app.plugin.extensionpoint.ExtensionGetter) null);
        WebTestClient web = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();
        web.get().uri("/branding")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.title").isEqualTo("极光音乐")
            .jsonPath("$.subtitle").isEqualTo("多源音乐站")
            .jsonPath("$.icon").isEqualTo("/upload/brand.png")
            .jsonPath("$.defaultHomeTab").isEqualTo("featured")
            .jsonPath("$.showMyPlaylistsTab").isEqualTo(false)
            .jsonPath("$.showLocalTab").isEqualTo(false);
    }

    @Test
    void disabledMusicPageDoesNotInjectAPlayerWhoseEngineWouldReturn404() {
        var settings = Mockito.mock(MusicSettings.class);
        Mockito.when(settings.frontstage()).thenReturn(Mono.just(new MusicSettings.Frontstage(false, "Music", "ALL")));
        Mockito.when(settings.player()).thenReturn(Mono.just(
            new MusicSettings.Player(true, true, "bottom-left", "bottom-right", false, true)));
        var processor = new MusicHeadProcessors.MiniPlayerHeadProcessor(Mockito.mock(PluginContext.class), settings);
        ITemplateContext context = Mockito.mock(ITemplateContext.class);
        Mockito.when(context.getModelFactory()).thenReturn(Mockito.mock(IModelFactory.class));
        IModel model = Mockito.mock(IModel.class);
        processor.process(context, model, null).block();
        Mockito.verifyNoInteractions(model);
    }

    @Test
    void miniPlayerHeadProcessorInjectsAssetFingerprintAndBrandTitle() {
        PluginContext ctx = Mockito.mock(PluginContext.class);
        Mockito.when(ctx.getVersion()).thenReturn("1.2.3");
        MusicSettings settings = new MusicSettings(null) {
            @Override
            public Mono<Frontstage> frontstage() {
                return Mono.just(new Frontstage(
                    true, "星海音乐", "", "/upload/star.png", "auto", true, true, "ALL"));
            }

            @Override
            public Mono<Player> player() {
                return Mono.just(new Player(true, true, "bottom-left", "bottom-right", false, true));
            }
        };
        var processor = new MusicHeadProcessors.MiniPlayerHeadProcessor(ctx, settings);
        ITemplateContext tplCtx = Mockito.mock(ITemplateContext.class);
        IModelFactory factory = Mockito.mock(IModelFactory.class);
        IModel model = Mockito.mock(IModel.class);
        Mockito.when(tplCtx.getModelFactory()).thenReturn(factory);
        List<Map<String, String>> capturedAttrs = new ArrayList<>();
        Mockito.when(factory.createStandaloneElementTag(Mockito.anyString(), Mockito.anyMap(), Mockito.any(AttributeValueQuotes.class), Mockito.anyBoolean(), Mockito.anyBoolean()))
            .thenAnswer(inv -> {
                capturedAttrs.add(Map.copyOf(inv.getArgument(1)));
                return null;
            });
        Mockito.when(factory.createOpenElementTag(Mockito.anyString(), Mockito.anyMap(), Mockito.any(AttributeValueQuotes.class), Mockito.anyBoolean()))
            .thenAnswer(inv -> {
                capturedAttrs.add(Map.copyOf(inv.getArgument(1)));
                return null;
            });

        processor.process(tplCtx, model, null).block();
        Map<String, String> indexScript = capturedAttrs.stream()
            .filter(m -> "true".equals(m.get("data-ncm-mini-player")))
            .findFirst()
            .orElseThrow();
        assertThat(indexScript.get("src")).matches(".*/mini-player/index\\.js\\?v=1\\.2\\.3-[0-9a-f]+");
        assertThat(indexScript.get("data-brand-title")).isEqualTo("星海音乐");
    }

    @Test
    void consoleFeaturedUpdateClearsStaleCoverRefAndFoliaShellRendersConfiguredFavicon() {
        var fake = new FakeExtensionClient();
        User admin = new User();
        Metadata uMeta = new Metadata();
        uMeta.setName("admin");
        uMeta.setCreationTimestamp(FIXED_CLOCK.now());
        uMeta.setAnnotations(Map.of("rbac.authorization.halo.run/role-names", "[\"super-role\"]"));
        admin.setMetadata(uMeta);
        admin.setSpec(new User.UserSpec());
        fake.client().create(admin).block();

        var existingSpec = new FeaturedPlaylist.Spec();
        existingSpec.setId("fp-cover");
        existingSpec.setProviderId("netease");
        existingSpec.setPlaylistId("12345");
        existingSpec.setTitle("老歌单");
        existingSpec.setCoverRef("ref-old-proxy");
        existingSpec.setCoverUrl("https://old.example.com/old.jpg");
        existingSpec.setPublished(true);
        existingSpec.setUpdatedAt(FIXED_CLOCK.now());
        fake.client().create(FeaturedPlaylist.create("fp-cover", existingSpec)).block();

        var box = SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32]));
        var store = new V1SecretStore(fake.client(), box);
        var pool = new AccountPoolService(fake.client(), store, FIXED_CLOCK, PoolAdmission.defaults(), "node-test");
        var registry = new ProviderRegistry(List.of());
        var tickets = new MediaTicketService(box.deriveSubKeyOrNull("media-ticket-hmac-v1"), FIXED_CLOCK);
        var access = new MusicAccessService(registry, pool, store, fake.client(), tickets, FIXED_CLOCK);
        var guard = new RequestGuard(fake.client(), null);
        var endpoint = new MusicConsoleEndpoint(
            registry, pool, store, fake.client(), access,
            new PreflightJobService(FIXED_CLOCK), guard, FIXED_CLOCK, null, new MusicSettings(null));
        var auth = new UsernamePasswordAuthenticationToken("admin", "n/a",
            List.of(new SimpleGrantedAuthority("ROLE_super-role"), new SimpleGrantedAuthority("ROLE_authenticated")));
        WebTestClient web = WebTestClient.bindToRouterFunction(endpoint.endpoint())
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();

        web.put().uri("/featured-playlists/fp-cover")
            .header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("coverUrl", "https://cdn.example.com/new-cover.jpg"))
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.coverUrl").isEqualTo("https://cdn.example.com/new-cover.jpg");

        FeaturedPlaylist updated = fake.client().fetch(FeaturedPlaylist.class, FeaturedPlaylist.extensionName("fp-cover")).block();
        assertThat(updated).isNotNull();
        assertThat(updated.getSpec().getCoverUrl()).isEqualTo("https://cdn.example.com/new-cover.jpg");
        assertThat(updated.getSpec().getCoverRef()).isNull();

        String viteBuiltHtml = """
            <!DOCTYPE html>
            <html><head>
            <meta name="description" content="一个动态歌词播放器，支持 AI 主题生成" />
            <link rel="icon" type="image/svg+xml" href="/plugins/plugin-ncm/assets/static/folia/icon.svg" />
            <link rel="apple-touch-icon" href="/plugins/plugin-ncm/assets/static/folia/icon.svg" />
            <title>Folia</title>
            <!-- __MUSIC_FOLIA_HEAD__ -->
            <script id="halo-music-config" type="application/json">__MUSIC_FOLIA_CONFIG__</script>
            </head><body></body></html>
            """;
        var customFront = new MusicSettings.Frontstage(
            true, "网抑云", "私人音乐页", "/upload/brand-mark.png", "auto", true, true, "ALL");
        String rendered = MusicFrontstageRouter.renderFoliaShellHtml(viteBuiltHtml, customFront, "{\"title\":\"网抑云\"}");
        assertThat(rendered)
            .doesNotContain("icon.svg")
            .doesNotContain("一个动态歌词播放器")
            .contains("<link rel=\"icon\" href=\"/upload/brand-mark.png\" />")
            .contains("<link rel=\"apple-touch-icon\" href=\"/upload/brand-mark.png\" />")
            .containsOnlyOnce("name=\"description\"")
            .contains("<meta name=\"description\" content=\"私人音乐页\" />")
            .contains("<title>网抑云</title>")
            .contains("{\"title\":\"网抑云\"}");

        var blankSubtitleFront = new MusicSettings.Frontstage(
            true, "网抑云", "", "/upload/brand-mark.png", "auto", true, true, "ALL");
        String renderedDefaultDesc = MusicFrontstageRouter.renderFoliaShellHtml(
            viteBuiltHtml, blankSubtitleFront, "{\"title\":\"网抑云\"}");
        assertThat(renderedDefaultDesc)
            .containsOnlyOnce("name=\"description\"")
            .contains("<meta name=\"description\" content=\"一个动态歌词播放器，支持 AI 主题生成\" />");
    }

    @Test
    void cardHeadProcessorEmitsPageEnabledAttributeForArticleTemplates() {
        PluginContext ctx = Mockito.mock(PluginContext.class);
        Mockito.when(ctx.getVersion()).thenReturn("1.2.3");
        for (boolean pageEnabled : new boolean[] {true, false}) {
            MusicSettings settings = Mockito.mock(MusicSettings.class);
            Mockito.when(settings.frontstage())
                .thenReturn(Mono.just(new MusicSettings.Frontstage(pageEnabled, "网抑云", "ALL")));
            var processor = new MusicHeadProcessors.CardHeadProcessor(ctx, settings);
            ITemplateContext tplCtx = Mockito.mock(ITemplateContext.class);
            Mockito.when(tplCtx.getVariable(run.halo.app.theme.router.ModelConst.TEMPLATE_ID)).thenReturn("post");
            IModelFactory factory = Mockito.mock(IModelFactory.class);
            IModel model = Mockito.mock(IModel.class);
            Mockito.when(tplCtx.getModelFactory()).thenReturn(factory);
            List<Map<String, String>> capturedAttrs = new ArrayList<>();
            Mockito.when(factory.createStandaloneElementTag(
                    Mockito.anyString(), Mockito.anyMap(), Mockito.any(AttributeValueQuotes.class),
                    Mockito.anyBoolean(), Mockito.anyBoolean()))
                .thenAnswer(inv -> {
                    capturedAttrs.add(Map.copyOf(inv.getArgument(1)));
                    return null;
                });
            Mockito.when(factory.createOpenElementTag(
                    Mockito.anyString(), Mockito.anyMap(), Mockito.any(AttributeValueQuotes.class),
                    Mockito.anyBoolean()))
                .thenAnswer(inv -> {
                    capturedAttrs.add(Map.copyOf(inv.getArgument(1)));
                    return null;
                });

            processor.process(tplCtx, model, null).block();
            Map<String, String> cardScript = capturedAttrs.stream()
                .filter(m -> m.containsKey("data-music-card-api"))
                .findFirst()
                .orElseThrow();
            assertThat(cardScript.get("data-music-page-enabled")).isEqualTo(String.valueOf(pageEnabled));
        }
    }

    private static Track sampleTrack(String id, String title, AvailabilityHint hint) {
        return new Track(
            new ResourceRef("netease", null, ResourceKind.TRACK, id),
            title,
            List.of(new ArtistSummary(new ResourceRef("netease", null, ResourceKind.ARTIST, "a1"), "周杰伦", null, null)),
            null,
            240000L,
            null,
            null,
            false,
            hint,
            Map.of());
    }
}
