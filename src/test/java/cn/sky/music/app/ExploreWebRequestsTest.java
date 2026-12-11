package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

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
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.ExploreCapability;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
import cn.sky.music.spi.model.MusicModels.ExploreItemsPage;
import cn.sky.music.spi.model.MusicModels.ExplorePage;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class ExploreWebRequestsTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final String PROVIDER = "netease";
    private static final String BASE = "/music/v1/explore/" + PROVIDER + "/";
    private static final String TAB_A = "a".repeat(32);
    private static final String GUEST_A = "guest." + TAB_A;
    private static final String GUEST_B = "guest." + "b".repeat(32);
    private static final String MEMBER_A = "member." + TAB_A;
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final MusicProvider.MusicClock clock = () -> NOW;
    private final V1SecretStore secrets = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("key", Map.of("key", new byte[32])));
    private final AccountPoolService pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "test-node");
    private final TestExplore provider = new TestExplore(PROVIDER);
    private final TestExplore feedOnly = new TestExplore("feedonly", Set.of(MusicProvider.Operation.EXPLORE_FEED));
    private final TestExplore capabilityOnly = new TestExplore("unlisted", Set.of());
    private RouterFunction<ServerResponse> router;
    private WebTestClient guest;

    @BeforeEach
    void setUp() {
        var registry = new ProviderRegistry(List.of(provider, new TestExplore("qq"), feedOnly, capabilityOnly));
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        var front = new MusicFrontstageRouter(registry, pools, access,
            new MediaProxyHandler(access, guard, settings, request -> Mono.error(new AssertionError("Unexpected HTTP"))),
            guard, settings, new RateLimiter(1024, clock), fake.client());
        router = front.musicV1Routes();
        guest = WebTestClient.bindToRouterFunction(router).build();
    }

    @Test
    void filtersSeedsAndKeepsSeparatePrivateCursorsForGuestTabsAndViews() {
        String header = seed("netease", ResourceKind.TRACK, "101") + "," + seed("qq", ResourceKind.TRACK, "202")
            + "," + seed("netease", ResourceKind.CLOUD_TRACK, "303");
        var a = open(guest, GUEST_A, header);
        var b = open(guest, GUEST_B, seed("netease", ResourceKind.TRACK, "202"));
        assertThat(provider.starts).containsExactly("guest:[101]", "guest:[202]");
        assertThat(a.nextCursor()).isNotEqualTo(b.nextCursor()).doesNotStartWith("raw-");
        get(guest, BASE + "feed", GUEST_B, a.nextCursor()).expectStatus().isBadRequest();
        get(guest, BASE + "feed", GUEST_A, a.sections().getFirst().moreCursor()).expectStatus().isBadRequest();
        get(guest, BASE + "section", GUEST_A, a.nextCursor()).expectStatus().isBadRequest();
        get(guest, "/music/v1/explore/qq/feed", GUEST_A, a.nextCursor()).expectStatus().isBadRequest();
        get(guest, BASE + "feed", null, a.nextCursor()).expectStatus().isBadRequest();
        guest.get().uri(BASE + "feed?cursor=" + a.nextCursor()).header(ExploreWebRequests.SESSION_HEADER, GUEST_A)
            .header(ExploreWebRequests.SEEDS_HEADER, seed("netease", ResourceKind.TRACK, "202"))
            .exchange().expectStatus().isBadRequest();

        get(guest, BASE + "section", GUEST_A, a.sections().getFirst().moreCursor()).expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "private, no-store").expectBody().jsonPath("$.moreCursor").doesNotExist();
        get(guest, BASE + "feed", GUEST_A, a.nextCursor()).expectStatus().isOk()
            .expectHeader().valueEquals("X-Music-Access-Scope", "private")
            .expectBody().jsonPath("$.nextCursor").doesNotExist();
        get(guest, BASE + "feed", null, null).expectStatus().isOk()
            .expectBody().jsonPath("$.nextCursor").isEqualTo("raw-feed");
    }

    @Test
    void authorizesBeforeReadingSeedsAndPreservesCurrentRoundAfterFailedRefresh() {
        WebTestClient alice = member("alice");
        WebTestClient bob = member("bob");
        String seed = seed(PROVIDER, ResourceKind.TRACK, "101");
        var first = open(alice, MEMBER_A, seed);
        var second = open(bob, MEMBER_A, seed);
        get(bob, BASE + "feed", MEMBER_A, first.nextCursor()).expectStatus().isBadRequest();
        get(guest, BASE + "feed", GUEST_A, first.nextCursor()).expectStatus().isBadRequest();
        get(alice, BASE + "feed", GUEST_A, null).expectStatus().isUnauthorized();
        get(guest, BASE + "feed", MEMBER_A, null).expectStatus().isUnauthorized();

        provider.failFirst = true;
        get(alice, BASE + "feed", MEMBER_A, null).expectStatus().is5xxServerError();
        get(alice, BASE + "feed", MEMBER_A, first.nextCursor()).expectStatus().isOk();
        get(alice, BASE + "section", MEMBER_A, first.sections().getFirst().moreCursor()).expectStatus().isOk();
        provider.failFirst = false;
        var refreshed = open(alice, MEMBER_A, seed(PROVIDER, ResourceKind.TRACK, "202"));
        get(alice, BASE + "feed", MEMBER_A, first.nextCursor()).expectStatus().isBadRequest();
        get(alice, BASE + "section", MEMBER_A, first.sections().getFirst().moreCursor()).expectStatus().isBadRequest();
        get(bob, BASE + "feed", MEMBER_A, second.nextCursor()).expectStatus().isOk();
        assertThat(provider.starts).containsExactly("alice:[101]", "bob:[101]", "alice:[202]");

        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().getBindings().values().stream().filter(binding -> "alice-binding".equals(binding.getBindingId()))
            .findFirst().orElseThrow().setBindingId("rebound");
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.DISABLED);
        fake.client().update(pool).block();
        get(alice, BASE + "feed", MEMBER_A, refreshed.nextCursor()).expectStatus().isBadRequest();
        String malformed = seed + "," + seed + "," + seed + "," + seed;
        guest.get().uri(BASE + "feed").header(ExploreWebRequests.SESSION_HEADER, GUEST_A)
            .header(ExploreWebRequests.SEEDS_HEADER, malformed).exchange().expectStatus().isForbidden();
        alice.get().uri(BASE + "feed").header(ExploreWebRequests.SESSION_HEADER, MEMBER_A)
            .header(ExploreWebRequests.SEEDS_HEADER, malformed).exchange().expectStatus().isBadRequest();
        assertThat(provider.starts).hasSize(3);
    }

    @Test
    void admitsAnyProviderByDeclaredExploreOperationsInsteadOfProviderId() {
        String session = "guest." + "c".repeat(32);
        guest.get().uri("/music/v1/explore/feedonly/feed")
            .header(ExploreWebRequests.SESSION_HEADER, session)
            .header(ExploreWebRequests.SEEDS_HEADER, seed("feedonly", ResourceKind.TRACK, "404"))
            .exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "private, no-store")
            .expectHeader().valueEquals("X-Music-Access-Scope", "private")
            .expectBody().jsonPath("$.nextCursor").value(v -> assertThat((String) v).doesNotStartWith("raw-"));
        assertThat(feedOnly.starts).containsExactly("guest:[404]");

        // 同一音源未声明 EXPLORE_SECTION_ITEMS：会话请求按操作返回 404，而不是按 providerId 整体放行或拒绝。
        guest.get().uri("/music/v1/explore/feedonly/section?cursor=raw-section")
            .header(ExploreWebRequests.SESSION_HEADER, session)
            .exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("unsupported_operation");

        // 只实现 ExploreCapability 却未在 operations() 声明：会话层同样 404，并且不触达上游。
        guest.get().uri("/music/v1/explore/unlisted/feed")
            .header(ExploreWebRequests.SESSION_HEADER, "guest." + "d".repeat(32))
            .header(ExploreWebRequests.SEEDS_HEADER, seed("unlisted", ResourceKind.TRACK, "9"))
            .exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("unsupported_operation");
        assertThat(capabilityOnly.starts).isEmpty();
    }

    private WebTestClient member(String username) {
        var user = new User();
        var metadata = new Metadata();
        metadata.setName(username);
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        String credential = "cred-" + username;
        secrets.createImmutable(new V1SecretStore.SecretMeta(credential, PROVIDER, "cred", owner, null, null, false, null),
            Map.of("account", username)).block();
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName(credential);
        binding.setBindingId(username + "-binding");
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();
        var auth = new UsernamePasswordAuthenticationToken(username, "fixture", List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        return WebTestClient.bindToRouterFunction(router).webFilter((exchange, chain) -> chain.filter(exchange)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))).build();
    }

    private static String seed(String provider, ResourceKind kind, String id) {
        return ResourceRefCodec.encode(new ResourceRef(provider, null, kind, id));
    }

    private static ExplorePage open(WebTestClient client, String session, String seeds) {
        return client.get().uri(BASE + "feed").header(ExploreWebRequests.SESSION_HEADER, session)
            .header(ExploreWebRequests.SEEDS_HEADER, seeds).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "private, no-store")
            .expectBody(ExplorePage.class).returnResult().getResponseBody();
    }

    private static WebTestClient.ResponseSpec get(WebTestClient client, String path, String session, String cursor) {
        var request = client.get().uri(cursor == null ? path : path + "?cursor=" + cursor);
        if (session != null) request.header(ExploreWebRequests.SESSION_HEADER, session);
        return request.exchange();
    }

    private static final class TestExplore implements MusicProvider, ExploreCapability {
        final List<String> starts = new ArrayList<>();
        final String providerId;
        final Set<Operation> operations;
        boolean failFirst;

        TestExplore(String providerId) {
            this(providerId, Set.of(Operation.EXPLORE_FEED, Operation.EXPLORE_SECTION_ITEMS));
        }

        TestExplore(String providerId, Set<Operation> operations) {
            this.providerId = providerId;
            this.operations = operations;
        }

        @Override public ProviderDescriptor descriptor() {
            return new ProviderDescriptor(providerId, providerId, new Badge("E", "#333333"), 1, "audio",
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM, Set.of(CapabilityFamily.EXPLORE),
                List.of(), Set.of(), false, List.of());
        }

        @Override public Set<Operation> operations() {
            return operations;
        }

        @Override public Mono<List<ExploreBlock>> homeBlocks(CallerContext ctx, int limit) {
            return Mono.just(List.of());
        }

        @Override public Mono<ExplorePage> startExploreFeed(CallerContext ctx, List<ResourceRef> seeds) {
            if (failFirst) return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Fixture first page unavailable"));
            starts.add(ctx.credentials().getOrDefault("account", "guest") + ":" + seeds.stream().map(ResourceRef::itemId).toList());
            return getExploreFeed(ctx, null);
        }

        @Override public Mono<ExplorePage> getExploreFeed(CallerContext ctx, String cursor) {
            if (cursor != null && !"raw-feed".equals(cursor)) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid fixture cursor"));
            }
            return Mono.just(new ExplorePage(List.of(new ExploreSection("one", "Shelf", List.of(), "raw-section", false)),
                "raw-feed", true));
        }

        @Override public Mono<ExploreItemsPage> getExploreSectionItems(CallerContext ctx, String cursor) {
            assertThat(cursor).isEqualTo("raw-section");
            return Mono.just(new ExploreItemsPage(List.of(), "raw-section"));
        }
    }
}
