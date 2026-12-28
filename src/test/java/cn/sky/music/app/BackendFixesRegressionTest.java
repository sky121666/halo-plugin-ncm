package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.featured.PreflightJobService;
import cn.sky.music.core.model.ClientConfigExtension;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.AudiencePolicy.CallerRoles;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.qq.QqMqttClient;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.AuthModels;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;

class BackendFixesRegressionTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T10:00:00Z");

    @Test
    void configDefaultsAllowsDelegatedAuthenticatedUserAndUsesInjectedClock() {
        var fake = new FakeExtensionClient();
        var clockNow = new AtomicReference<>(FIXED_NOW);
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
        var poolService = new AccountPoolService(fake.client(), secretStore, clockNow::get, PoolAdmission.defaults(), "node-1");
        var registry = new ProviderRegistry(List.of());
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clockNow::get), clockNow::get);
        // 模拟被授予 plugin-music-v1-role-manage-providers 的非超管已认证用户
        var delegatedGuard = new RequestGuard(fake.client(), null) {
            @Override
            public Mono<ResolvedCaller> resolveCaller(ServerRequest req) {
                return Mono.just(new ResolvedCaller(true, "editor-1", "editor-1",
                    new CallerRoles(true, Set.of("plugin-music-v1-role-manage-providers"), false, Set.of())));
            }
        };
        var settings = new MusicSettings(null, fake.client());
        var endpoint = new MusicPublicEndpoint(registry, poolService, access, delegatedGuard, fake.client(),
            settings, null, new RateLimiter(1024, clockNow::get), clockNow::get);
        var web = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();

        // 1. 发布首版站点默认配置
        web.put().uri("/config-defaults/folia")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"expectedRevision\":0,\"config\":{\"theme\":\"dark\"}}")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.revision").isEqualTo(1);

        // 2. 更新到第 2 版并校验使用注入的 MusicClock
        Instant t2 = FIXED_NOW.plusSeconds(120);
        clockNow.set(t2);
        web.put().uri("/config-defaults/folia")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"expectedRevision\":1,\"config\":{\"theme\":\"light\"}}")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.revision").isEqualTo(2);

        ClientConfigExtension stored = fake.client()
            .fetch(ClientConfigExtension.class, ClientConfigExtension.siteDefaultsName("folia")).block();
        assertThat(stored).isNotNull();
        assertThat(stored.getSpec().getUpdatedAt()).isEqualTo(t2);

        // 3. 非超管可委派用户可回滚站点默认配置
        Instant t3 = FIXED_NOW.plusSeconds(240);
        clockNow.set(t3);
        web.post().uri("/config-defaults/folia/rollback")
            .header(RequestGuard.WRITE_HEADER, "1")
            .header("X-Music-Expected-Revision", "2")
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.revision").isEqualTo(3);

        stored = fake.client()
            .fetch(ClientConfigExtension.class, ClientConfigExtension.siteDefaultsName("folia")).block();
        assertThat(stored.getSpec().getUpdatedAt()).isEqualTo(t3);
    }

    @Test
    void publicReadEndpointsEnforcePublicRateLimit() {
        var fake = new FakeExtensionClient();
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> FIXED_NOW, PoolAdmission.defaults(), "node-1");
        var registry = new ProviderRegistry(List.of());
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), () -> FIXED_NOW), () -> FIXED_NOW);
        var settings = new MusicSettings(null, fake.client()) {
            @Override
            public Mono<Network> network() {
                return Mono.just(new Network("", "", false, List.of(), 1, 1, 120, 30, 300, 600, 16, 2));
            }
        };
        var endpoint = new MusicPublicEndpoint(registry, poolService, access, new RequestGuard(fake.client(), null),
            fake.client(), settings, null, new RateLimiter(1024, () -> FIXED_NOW), () -> FIXED_NOW);
        var web = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();

        for (String path : List.of("/branding", "/providers", "/config-defaults?client=folia")) {
            web.get().uri(path).exchange().expectStatus().isOk();
            web.get().uri(path).exchange()
                .expectStatus().isEqualTo(429)
                .expectBody().jsonPath("$.error").isEqualTo("rate_limited");
        }
    }

    @Test
    void resolveLinkRejectsOversizedBody() {
        var fake = new FakeExtensionClient();
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> FIXED_NOW, PoolAdmission.defaults(), "node-1");
        var registry = new ProviderRegistry(List.of());
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), () -> FIXED_NOW), () -> FIXED_NOW);
        var authGuard = new RequestGuard(fake.client(), null) {
            @Override
            public Mono<ResolvedCaller> resolveCaller(ServerRequest req) {
                return Mono.just(new ResolvedCaller(true, "user-1", "user-1",
                    new CallerRoles(true, Set.of("authenticated"), false, Set.of())));
            }
        };
        var endpoint = new MusicPublicEndpoint(registry, poolService, access, authGuard, fake.client(),
            new MusicSettings(null, fake.client()), null, new RateLimiter(1024, () -> FIXED_NOW), () -> FIXED_NOW);
        var web = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();

        String hugeBody = "{\"text\":\"" + "a".repeat(20_000) + "\"}";
        web.post().uri("/link-resolve")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(hugeBody)
            .exchange().expectStatus().isBadRequest();
    }

    @Test
    void siteDarkLogoFallbackWorksInBrandingAndFoliaShellAndRejectsUnsafeUrls() {
        var fake = new FakeExtensionClient();
        ConfigMap systemCm = new ConfigMap();
        Metadata meta = new Metadata();
        meta.setName("system");
        systemCm.setMetadata(meta);
        systemCm.setData(Map.of("basic", "{\"logo\":\"/upload/light.svg\",\"darkLogo\":\"/upload/dark.svg\"}"));
        fake.client().create(systemCm).block();

        var settings = new MusicSettings(null, fake.client());
        assertThat(settings.siteDarkLogo().block()).isEqualTo("/upload/dark.svg");

        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> FIXED_NOW, PoolAdmission.defaults(), "node-1");
        var registry = new ProviderRegistry(List.of());
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), () -> FIXED_NOW), () -> FIXED_NOW);
        var guard = new RequestGuard(fake.client(), null);
        var endpoint = new MusicPublicEndpoint(registry, poolService, access, guard, fake.client(),
            settings, null, null, () -> FIXED_NOW);
        var web = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();

        web.get().uri("/branding").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.darkIcon").isEqualTo("/upload/dark.svg");

        String rendered = MusicFrontstageRouter.renderFoliaShellHtml(
            "<html><head><title>Folia</title><!-- __MUSIC_FOLIA_HEAD__ --></head><body>__MUSIC_FOLIA_CONFIG__</body></html>",
            MusicSettings.Frontstage.DEFAULT, "/upload/dark.svg", "{}");
        assertThat(rendered).contains("media=\"(prefers-color-scheme: dark)\"");
        assertThat(rendered).contains("href=\"/upload/dark.svg\"");

        // 非法 javascript: darkLogo 必须被忽略
        systemCm.setData(Map.of("basic", "{\"darkLogo\":\"javascript:alert(1)\"}"));
        fake.client().update(systemCm).block();
        assertThat(settings.siteDarkLogo().block()).isEmpty();
    }

    @Test
    void consoleEndpointValidatesProviderOwnershipInPutShowcaseAndCreateFeatured() {
        var fake = new FakeExtensionClient();
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> FIXED_NOW, PoolAdmission.defaults(), "node-1");
        var subsonic = new StubManagedProvider("subsonic");
        var fnmusic = new StubManagedProvider("fnmusic");
        var registry = new ProviderRegistry(List.of(subsonic, fnmusic));
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), () -> FIXED_NOW), () -> FIXED_NOW);
        var adminGuard = new RequestGuard(fake.client(), null) {
            @Override
            public Mono<ResolvedCaller> resolveCaller(ServerRequest req) {
                return Mono.just(new ResolvedCaller(true, "admin", "admin",
                    new CallerRoles(true, Set.of("super-role"), false, Set.of())));
            }
        };
        var console = new MusicConsoleEndpoint(registry, poolService, secretStore, fake.client(), access,
            new PreflightJobService(() -> FIXED_NOW), adminGuard, () -> FIXED_NOW,
            (cn.sky.music.core.http.SafeHttpClientImpl) null, (MusicSettings) null);
        var web = WebTestClient.bindToRouterFunction(console.endpoint()).build();

        // 创建归属于 fnmusic 的服务器
        ServerDefinition.Spec srvSpec = new ServerDefinition.Spec();
        srvSpec.setProviderId("fnmusic");
        srvSpec.setDisplayName("NAS-FN");
        srvSpec.setBaseUrl("https://nas.example.com");
        fake.client().create(ServerDefinition.create("fnmusic", "srv-fn-1", srvSpec)).block();

        // putShowcase 用 subsonic 路径指向 fnmusic 服务器 -> 410 GONE
        web.put().uri("/providers/subsonic/showcase")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of(
                "serverId", "srv-fn-1",
                "acknowledgeCopyrightAndBandwidth", true,
                "credentials", Map.of("username", "u", "password", "p")))
            .exchange().expectStatus().isEqualTo(410);

        // createFeatured 对 NAS 缺省 serverId -> 400
        web.post().uri("/featured-playlists")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("providerId", "subsonic", "playlistId", "pl-1", "title", "Test"))
            .exchange().expectStatus().isBadRequest();

        // createFeatured 对 NAS 传错归属的 serverId -> 410 GONE
        web.post().uri("/featured-playlists")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("providerId", "subsonic", "serverId", "srv-fn-1", "playlistId", "pl-1", "title", "Test"))
            .exchange().expectStatus().isEqualTo(410);

        // createFeatured 传正确归属的 serverId -> 200 OK
        web.post().uri("/featured-playlists")
            .header(RequestGuard.WRITE_HEADER, "1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("providerId", "fnmusic", "serverId", "srv-fn-1", "playlistId", "pl-1", "title", "Test"))
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.serverId").isEqualTo("srv-fn-1");
    }

    @Test
    void musicFinderSearchTracksRespectsPublicSearchAudience() {
        var fake = new FakeExtensionClient();
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> FIXED_NOW, PoolAdmission.defaults(), "node-1");
        var provider = new StubSearchableProvider();
        var registry = new ProviderRegistry(List.of(provider));
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), () -> FIXED_NOW), () -> FIXED_NOW);

        var authOnlySettings = new MusicSettings(null) {
            @Override
            public Mono<Frontstage> frontstage() {
                return Mono.just(new Frontstage(true, "网抑云", "AUTHENTICATED"));
            }
        };
        var restrictedFinder = new MusicFinder(registry, access, fake.client(), authOnlySettings);
        assertThat(restrictedFinder.searchTracks("netease", "晴天", 10).block()).isNull();

        var openSettings = new MusicSettings(null) {
            @Override
            public Mono<Frontstage> frontstage() {
                return Mono.just(new Frontstage(true, "网抑云", "ALL"));
            }
        };
        var openFinder = new MusicFinder(registry, access, fake.client(), openSettings);
        MusicModels.SearchResult res = openFinder.searchTracks("netease", "晴天", 10).block();
        assertThat(res).isNotNull();
        assertThat(res.tracks().items()).hasSize(1);
    }

    @Test
    void mediaTrafficServiceHandlesNullConfigMapDataWithoutNpe() {
        var fake = new FakeExtensionClient();
        ConfigMap cm = new ConfigMap();
        Metadata meta = new Metadata();
        meta.setName("plugin-ncm-v1-media-traffic");
        meta.setLabels(Map.of(
            "music.5ee.net/generation", "v1",
            "music.5ee.net/purpose", "media-traffic"));
        cm.setMetadata(meta);
        cm.setData(null);
        fake.client().create(cm).block();

        var svc = new MediaTrafficService(() -> FIXED_NOW, fake.client());
        var summary = svc.snapshot().block();
        assertThat(summary).isNotNull();
        assertThat(summary.items()).isEmpty();
    }

    @Test
    void qqMqttClientShutdownClosesAutoCloseableTransport() {
        AtomicBoolean closed = new AtomicBoolean(false);
        class CloseableTransport implements QqMqttClient.MqttTransport, AutoCloseable {
            @Override
            public CompletableFuture<QqMqttClient.MqttSocket> connect(
                String wssUrl, String subprotocol, QqMqttClient.MqttSocketListener listener
            ) {
                return CompletableFuture.failedFuture(new UnsupportedOperationException());
            }

            @Override
            public void close() {
                closed.set(true);
            }
        }
        var mqtt = new QqMqttClient(new CloseableTransport(), () -> FIXED_NOW);
        mqtt.shutdown();
        assertThat(closed.get()).isTrue();

        var jdk = QqMqttClient.jdkTransport();
        var jdkClient = new QqMqttClient(jdk, () -> FIXED_NOW);
        jdkClient.shutdown();
        assertThatThrownBy(() -> jdk.connect("wss://mu.y.qq.com/ws/handshake", "mqtt",
            new QqMqttClient.MqttSocketListener() {
                @Override public void onBinary(byte[] chunk) {}
                @Override public void onError(Throwable error) {}
                @Override public void onClose(String reason) {}
            }))
            .isInstanceOf(IllegalStateException.class);
    }

    private static final class StubManagedProvider implements MusicProvider, MusicProvider.AuthCapability {
        private final String id;

        private StubManagedProvider(String id) {
            this.id = id;
        }

        @Override
        public ProviderDescriptor descriptor() {
            return new ProviderDescriptor(id, id, new Badge("S", "#111"), 1, "audio",
                AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE, ServerModel.ADMIN_MANAGED_SERVER,
                Set.of(CapabilityFamily.AUTH), List.of(), Set.of(), false, List.of());
        }

        @Override
        public Mono<AuthModels.AuthStartResult> startAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> inputFields, Map<String, String> deviceFields
        ) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public Mono<AuthModels.AuthConfirmResult> confirmAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> inputFields, Map<String, String> sessionData, Map<String, String> encryptedSessionFields
        ) {
            return Mono.just(new AuthModels.AuthConfirmResult(
                "acc-1", null, Map.of("token", "t"), Map.of(), false, false, null));
        }
    }

    private static final class StubSearchableProvider implements MusicProvider, MusicProvider.SearchCapability {
        @Override
        public ProviderDescriptor descriptor() {
            return new ProviderDescriptor("netease", "Netease", new Badge("N", "#c20c0c"), 1, "audio",
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM,
                Set.of(CapabilityFamily.SEARCH), List.of(), Set.of(), false, List.of());
        }

        @Override
        public Set<Operation> operations() {
            return Set.of(Operation.SEARCH_TRACKS);
        }

        @Override
        public boolean requiresAccountForSearch() {
            return false;
        }

        @Override
        public Mono<MusicModels.SearchResult> search(
            CallerContext ctx, String query, MusicModels.SearchScope scope, int offset, int limit
        ) {
            var track = new MusicModels.Track(
                new ResourceRef("netease", null, ResourceKind.TRACK, "1"), "晴天",
                List.of(), null, 180_000L, null, null, false, MusicModels.AvailabilityHint.FREE_FULL, Map.of());
            return Mono.just(new MusicModels.SearchResult(
                MusicModels.SearchScope.TRACK,
                new MusicModels.PageResult<>(List.of(track), 0, 10, 1, false, null),
                null, null, null));
        }
    }
}
