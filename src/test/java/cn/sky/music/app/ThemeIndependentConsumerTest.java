package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.legacy.LegacyNcmCardAdapter;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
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
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * 独立非 Folia 主题消费契约回归测试：
 * <ul>
 *   <li>{@link MusicFinder} 只读多源列表、精选歌单排序过滤（不返回草稿）、匿名单曲查询；</li>
 *   <li>新版多源卡片 {@code /music/v1/cards/{ref}} 与旧版 {@code /music/card/{type}/{id}} 兼容路由；</li>
 *   <li>可选 {@code ai-foundation} 未接入时静默降级为 {@link MusicErrorCode#UPSTREAM_UNAVAILABLE}（HTTP 503）。</li>
 * </ul>
 */
class ThemeIndependentConsumerTest {

    @Test
    void musicFinderAndMultiSourceCardWorkWithoutFoliaAndAiDegradesGracefully() {
        var fake = new FakeExtensionClient();
        Instant now = Instant.parse("2026-12-08T12:00:00Z");
        MusicProvider.MusicClock clock = () -> now;
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        var poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");

        SafeHttpClient stubHttp = req -> {
            if (req.url().contains("musicu.fcg")) {
                String rpcKey = new String(req.body(), StandardCharsets.UTF_8).contains("\"q0\"") ? "q0" : "req";
                String json = """
                    {"code":0,"%s":{"code":0,"data":{"track_info":{
                      "id":97773,"mid":"001JD2","name":"晴天","interval":269,
                      "file":{"media_mid":"001JD2"},
                      "album":{"mid":"000MkM","name":"叶惠美"},
                      "singer":[{"mid":"0025NhlN","name":"周杰伦"}],
                      "pay":{"pay_play":0}
                    }}}}""".formatted(rpcKey);
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), "{}".getBytes(StandardCharsets.UTF_8)));
        };

        var qq = new QqProvider(stubHttp, clock, null);
        var kugou = new KugouProvider(stubHttp, clock);
        var registry = new ProviderRegistry(List.of(qq, kugou));
        var tickets = new MediaTicketService(MediaTicketService.randomKey(), clock);
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override public Mono<Frontstage> frontstage() { return Mono.just(Frontstage.DEFAULT); }
            @Override public Mono<Player> player() { return Mono.just(Player.DEFAULT); }
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
            @Override public Mono<Ai> ai() { return Mono.just(new Ai(true, 10)); }
        };

        // 写入 2 条已发布 + 1 条草稿精选歌单
        var fp1 = new FeaturedPlaylist.Spec();
        fp1.setProviderId("qq"); fp1.setPlaylistId("1001"); fp1.setTitle("Second"); fp1.setSortOrder(2); fp1.setPublished(true);
        fp1.setEncodedRef(ResourceRefCodec.encode(new ResourceRef("qq", null, ResourceKind.PLAYLIST, "1001")));
        var fp2 = new FeaturedPlaylist.Spec();
        fp2.setProviderId("kugou"); fp2.setPlaylistId("2002"); fp2.setTitle("First"); fp2.setSortOrder(1); fp2.setPublished(true);
        fp2.setEncodedRef(ResourceRefCodec.encode(new ResourceRef("kugou", null, ResourceKind.PLAYLIST, "2002")));
        var draft = new FeaturedPlaylist.Spec();
        draft.setProviderId("qq"); draft.setPlaylistId("3003"); draft.setTitle("Hidden Draft"); draft.setSortOrder(0); draft.setPublished(false);
        fake.client().create(FeaturedPlaylist.create("f1", fp1)).block();
        fake.client().create(FeaturedPlaylist.create("f2", fp2)).block();
        fake.client().create(FeaturedPlaylist.create("f3", draft)).block();

        var finder = new MusicFinder(registry, access, fake.client());
        assertThat(finder.providers()).extracting(MusicProvider.ProviderDescriptor::id).containsExactly("qq", "kugou");
        var published = finder.featuredPlaylists().collectList().block();
        assertThat(published).extracting(FeaturedPlaylist.Spec::getTitle).containsExactly("First", "Second");

        var track = finder.track("qq", "001JD2").block();
        assertThat(track).isNotNull();
        assertThat(track.title()).isEqualTo("晴天");

        // 非 Folia 新版多源文章卡片 API
        var proxy = new MediaProxyHandler(access, guard, settings, stubHttp);
        var front = new MusicFrontstageRouter(registry, poolService, access, proxy, guard, settings, new RateLimiter(1024, clock), fake.client());
        var legacy = new LegacyNcmCardAdapter(front);
        var web = WebTestClient.bindToRouterFunction(front.musicV1Routes().and(legacy.legacyNcmRoutes())).build();

        String qqRef = ResourceRefCodec.encode(new ResourceRef("qq", null, ResourceKind.TRACK, "001JD2"));
        web.get().uri("/music/v1/cards/" + qqRef)
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.provider").isEqualTo("qq")
            .jsonPath("$.title").isEqualTo("晴天")
            .jsonPath("$.path").isEqualTo("/music/qq/track/001JD2");

        // /music/v1/providers 暴露当前调用者的隔离分区字段（未登录严格为 guest）
        web.get().uri("/music/v1/providers")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.items[0].effective.ownerKey").isEqualTo("guest");

        // 旧版文章分享链接 301 重定向到固定 netease 新路径
        web.get().uri("/music/album/18905")
            .exchange()
            .expectStatus().isEqualTo(301)
            .expectHeader().valueEquals("Location", "/music/netease/album/18905");

        // 可选 ai-foundation 未接入时优雅降级为 UPSTREAM_UNAVAILABLE (503)
        StepVerifier.create(OptionalAiFoundationBridge.generateTheme(null, "晴天", "故事的小黄花", false))
            .expectErrorMatches(err -> err instanceof MusicException me && me.errorCode() == MusicErrorCode.UPSTREAM_UNAVAILABLE)
            .verify();
    }
}
