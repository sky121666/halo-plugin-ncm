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
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

/**
 * 端到端 WebFlux 路由、Base64URL 特殊字符往返、Showcase 关闭后 Range 立即失效、
 * SVG 封面拦截、重复单值参数拒绝与旧版网易云分享链接兼容测试。
 */
class FrontstageAndProxyTest {

    private FakeExtensionClient fake;
    private AccountPoolService poolService;
    private V1SecretStore secretStore;
    private MusicAccessService access;
    private WebTestClient web;
    private AtomicReference<SafeHttpClient.Response> nextUpstreamResp;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        Instant now = Instant.parse("2026-12-08T12:00:00Z");
        MusicProvider.MusicClock clock = () -> now;
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");

        nextUpstreamResp = new AtomicReference<>(new SafeHttpClient.Response(206,
            Map.of("Content-Type", List.of("audio/mpeg"), "Content-Range", List.of("bytes 0-3/100")),
            new byte[] {1, 2, 3, 4}));

        SafeHttpClient stubHttp = req -> {
            if (req.url().contains("getPlaylist")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\",\"playlist\":{\"id\":\"pl/1+a:b\",\"name\":\"Demo\",\"entry\":[{\"id\":\"tr/1%2F+a:b\",\"title\":\"Song\",\"duration\":60,\"coverArt\":\"cov-1\"}]}}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("getSong")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\",\"song\":{\"id\":\"tr/1%2F+a:b\",\"suffix\":\"mp3\",\"contentType\":\"audio/mpeg\",\"bitRate\":320}}}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.just(nextUpstreamResp.get());
        };

        var subsonic = new SubsonicProvider(stubHttp, clock);
        var registry = new ProviderRegistry(List.of(subsonic));
        var tickets = new MediaTicketService(MediaTicketService.randomKey(), clock);
        access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override public Mono<Frontstage> frontstage() { return Mono.just(Frontstage.DEFAULT); }
            @Override public Mono<Player> player() { return Mono.just(Player.DEFAULT); }
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
            @Override public Mono<Ai> ai() { return Mono.just(Ai.DEFAULT); }
        };
        var proxy = new MediaProxyHandler(access, guard, settings, stubHttp);
        var front = new MusicFrontstageRouter(registry, poolService, access, proxy, guard, settings, new RateLimiter(1024, clock), fake.client());
        var legacy = new LegacyNcmCardAdapter(front);

        web = WebTestClient.bindToRouterFunction(
            front.musicV1Routes().and(legacy.legacyNcmRoutes()).and(front.musicSpaRoutes())).build();
    }

    @Test
    void showcaseRangeSeekImmediatelyFailsAfterShowcaseDisabledAndBlocksSvgAndMultiRange() {
        String srvId = UUID.randomUUID().toString();
        ServerDefinition.Spec ss = new ServerDefinition.Spec();
        ss.setDisplayName("NAS");
        ss.setBaseUrl("https://nas.example.com");
        fake.client().create(ServerDefinition.create("subsonic", srvId, ss)).block();
        poolService.registerServer("subsonic", srvId).block();

        String op = UUID.randomUUID().toString();
        String scSecret = poolService.prepareShowcaseSecret("subsonic", srvId, op).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            scSecret, "subsonic", "showcase", srvId, op, Instant.parse("2026-12-08T13:00:00Z"), true, "sc"),
            Map.of("authType", "apiKey", "apiKey", "ro-key")).block();
        poolService.commitShowcase("subsonic", srvId, op, "ro-user", "k1").block();

        // 发布该 Showcase 歌单
        FeaturedPlaylist.Spec fs = new FeaturedPlaylist.Spec();
        fs.setProviderId("subsonic");
        fs.setServerId(srvId);
        fs.setPlaylistId("pl/1+a:b");
        fs.setPublished(true);
        fs.setUsesShowcase(true);
        fake.client().create(FeaturedPlaylist.create("f1", fs)).block();

        // 1. 含 / + : 的 Base64URL 歌单往返，自动登记子资源白名单并返回 Cache-Control: no-store
        String plRef = ResourceRefCodec.encode(new ResourceRef("subsonic", srvId, ResourceKind.PLAYLIST, "pl/1+a:b"));
        web.get().uri("/music/v1/catalog/" + plRef)
            .exchange()
            .expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store");

        // 2. 获取曲目播放票据（含 / % + : 的不透明 ID）
        String trRef = ResourceRefCodec.encode(new ResourceRef("subsonic", srvId, ResourceKind.TRACK, "tr/1%2F+a:b"));
        @SuppressWarnings("unchecked")
        Map<String, Object> playBody = web.get().uri("/music/v1/play/" + trRef)
            .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(playBody).isNotNull();
        assertThat(playBody.get("deliveryType")).isEqualTo("proxy");
        String proxyUrl = (String) playBody.get("url");

        // 3. 合法单 Range 拖动成功返回 206 + no-store
        web.get().uri(proxyUrl)
            .header(HttpHeaders.RANGE, "bytes=0-3")
            .exchange()
            .expectStatus().isEqualTo(206)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff");

        // 4. 多区间 Range 拒绝 416
        web.get().uri(proxyUrl)
            .header(HttpHeaders.RANGE, "bytes=0-3,5-8")
            .exchange()
            .expectStatus().isEqualTo(416);

        // 5. 伪装成 image/png 的 SVG 封面拒绝 415
        ResourceRef covRef = new ResourceRef("subsonic", srvId, ResourceKind.COVER, "cov-1");
        var auth = access.resolvePlaybackOrRead("subsonic", srvId, RequestGuard.ResolvedCaller.anonymous(), false, true, covRef).block();
        String covTicket = access.issueMediaTicket(auth, covRef);
        nextUpstreamResp.set(new SafeHttpClient.Response(200,
            Map.of("Content-Type", List.of("image/png")),
            "<svg onload=alert(1)>".getBytes(StandardCharsets.UTF_8)));
        web.get().uri("/music/v1/media/" + ResourceRefCodec.encode(covRef) + "?ticket=" + covTicket)
            .exchange()
            .expectStatus().isEqualTo(415);

        // 6. 关闭 Showcase 后，拿着同一张未过期票据再次拖动 Range 必须立即 403！
        poolService.disableShowcase("subsonic", srvId).block();
        access.clearShowcasePublishedItems(srvId);
        nextUpstreamResp.set(new SafeHttpClient.Response(206,
            Map.of("Content-Type", List.of("audio/mpeg"), "Content-Range", List.of("bytes 4-7/100")),
            new byte[] {5, 6, 7, 8}));
        web.get().uri(proxyUrl)
            .header(HttpHeaders.RANGE, "bytes=4-7")
            .exchange()
            .expectStatus().isForbidden();
    }

    @Test
    void json404NotSwallowedBySpaDuplicateSingleQueryRejectedAndLegacyShareRedirects() {
        web.get().uri("/music/v1/nonexistent")
            .exchange()
            .expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("not_found");

        web.get().uri("/music/v1/search/subsonic?q=a&q=b")
            .exchange()
            .expectStatus().isBadRequest()
            .expectBody().jsonPath("$.error").isEqualTo("invalid_argument");

        web.get().uri("/music/song/24381616")
            .exchange()
            .expectStatus().isEqualTo(301)
            .expectHeader().valueEquals(HttpHeaders.LOCATION, "/music/netease/track/24381616");

        web.get().uri("/music/playlist/999")
            .exchange()
            .expectStatus().isEqualTo(301)
            .expectHeader().valueEquals(HttpHeaders.LOCATION, "/music/netease/playlist/999");
    }
}
