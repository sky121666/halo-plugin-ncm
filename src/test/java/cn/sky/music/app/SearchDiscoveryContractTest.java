package cn.sky.music.app;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.SuggestItem;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

/**
 * 搜索联想与热搜的外部能力契约回归。
 *
 * <p>两个路由都保留兼容：{@code /music/v1/suggest/{provider}} 对已声明 {@code SEARCH_SUGGEST} 的音源可用；
 * {@code /music/v1/hot-keywords/{provider}} 需要音源声明 {@code SEARCH_HOT_KEYWORDS}，当前没有音源声明，
 * 因此固定返回 404 {@code unsupported_operation}，而不是被悄悄删除或伪造数据。</p>
 */
class SearchDiscoveryContractTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private WebTestClient web;

    @BeforeEach
    void setUp() {
        var fake = new FakeExtensionClient();
        byte[] key = new byte[32];
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> NOW, PoolAdmission.defaults(), "node-1");
        var registry = new ProviderRegistry(List.of(
            new SearchFixture("netease", Set.of(MusicProvider.Operation.SEARCH_TRACKS, MusicProvider.Operation.SEARCH_SUGGEST), false),
            new SearchFixture("hotfixture", Set.of(MusicProvider.Operation.SEARCH_TRACKS, MusicProvider.Operation.SEARCH_HOT_KEYWORDS), true)));
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), () -> NOW), () -> NOW);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        var front = new MusicFrontstageRouter(registry, poolService, access,
            new MediaProxyHandler(access, guard, settings, request -> Mono.error(new AssertionError("Unexpected HTTP"))),
            guard, settings, new RateLimiter(1024, () -> NOW), fake.client());
        web = WebTestClient.bindToRouterFunction(front.musicV1Routes()).build();
    }

    @Test
    void suggestStaysAvailableForProvidersThatDeclareIt() {
        web.get().uri("/music/v1/suggest/netease?q=%E6%99%B4").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.items[0].text").isEqualTo("晴天");
        web.get().uri("/music/v1/suggest/netease").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.items.length()").isEqualTo(0);
    }

    @Test
    void hotKeywordsReturnsDocumentedUnsupportedStatusUntilAProviderDeclaresIt() {
        web.get().uri("/music/v1/hot-keywords/netease").exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("unsupported_operation");

        // 路由本身按音源声明的能力工作：声明 SEARCH_HOT_KEYWORDS 的音源即可用，说明兼容路由可保留而不必暗删。
        web.get().uri("/music/v1/hot-keywords/hotfixture").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.items[0]").isEqualTo("晴天");
    }

    private record SearchFixture(String id, Set<MusicProvider.Operation> operations, boolean hotKeywords)
        implements MusicProvider, MusicProvider.SearchCapability {

        @Override
        public ProviderDescriptor descriptor() {
            return new ProviderDescriptor(id, id, new Badge("S", "#333333"), 1, "audio",
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM, Set.of(CapabilityFamily.SEARCH),
                List.of(), Set.of(), false, List.of());
        }

        @Override
        public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
            return Mono.error(new AssertionError("Unexpected search"));
        }

        @Override
        public Mono<List<SuggestItem>> suggest(CallerContext ctx, String query) {
            return Mono.just(List.of(new SuggestItem("晴天", SearchScope.TRACK, null)));
        }

        @Override
        public boolean requiresAccountForSearch() {
            return false;
        }

        @Override
        public Mono<List<String>> hotKeywords(CallerContext ctx) {
            return hotKeywords ? Mono.just(List.of("晴天")) : MusicProvider.SearchCapability.super.hotKeywords(ctx);
        }
    }
}
