package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class NeteasePlaybackReportUnavailableTest {

    private static final String PROVIDER = "netease";
    private static final String REPORT = "/providers/netease/me/playback-report";
    private static final String BINDING_ID = "fixture-binding";
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final Map<String, Object> REPORT_BODY = Map.of(
        "trackId", "42", "playedSeconds", 45, "totalSeconds", 200);

    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final MusicProvider.MusicClock clock = () -> NOW;
    private final V1SecretStore secrets = new V1SecretStore(fake.client(),
        SecretBox.fromMasterKeys("fixture", Map.of("fixture", new byte[32])));
    private final AccountPoolService pools = new AccountPoolService(fake.client(), secrets, clock,
        PoolAdmission.defaults(), "fixture-node");
    private final AtomicInteger outboundRequests = new AtomicInteger();
    private WebTestClient guest;
    private WebTestClient owner;
    private WebTestClient unbound;
    private MusicAccessService access;
    private String ownerKey;

    @BeforeEach
    void setUp() {
        MusicProvider.SafeHttpClient transport = request -> {
            outboundRequests.incrementAndGet();
            return Mono.error(new AssertionError("An unavailable report must never reach the provider transport"));
        };
        var registry = new ProviderRegistry(List.of(new NeteaseProvider(transport, clock),
            new SubsonicProvider(transport, clock)));
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var guard = new RequestGuard(fake.client(), null);
        var rateLimiter = new RateLimiter(1024, clock);
        var uc = new MusicUcEndpoint(registry, pools, secrets, fake.client(), access, guard, clock, "fixture-node",
            settings, rateLimiter, new byte[32]);
        var frontstage = new MusicFrontstageRouter(registry, pools, access,
            new MediaProxyHandler(access, guard, settings, transport), guard, settings, rateLimiter, fake.client());
        var routes = frontstage.musicV1Routes().and(uc.endpoint());

        guest = WebTestClient.bindToRouterFunction(routes).build();
        User boundUser = createUser("fixture-owner");
        owner = authenticate(routes, boundUser);
        unbound = authenticate(routes, createUser("fixture-unbound"));
        ownerKey = AccountPoolService.deriveOwnerKey(boundUser);
        String secretName = "fixture-report-cred";
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, PROVIDER, "cred", ownerKey, null, null,
            false, null), Map.of("cookie", "MUSIC_U=fixture")).block();
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName(secretName);
        binding.setBindingId(BINDING_ID);
        pool.getSpec().getBindings().put(ownerKey, binding);
        fake.client().update(pool).block();
    }

    @AfterEach
    void confirmsNoOutboundTraffic() {
        assertThat(outboundRequests.get()).isZero();
    }

    @Test
    void reportsAreUndeclaredAndEvenTheAuthorizedOwnerGetsAnExplicitUnsupportedError() {
        owner.get().uri("/music/v1/providers").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].id").isEqualTo(PROVIDER)
            .jsonPath("$.items[0].effective.canWrite").isEqualTo(true)
            .jsonPath("$.items[0].operations[?(@ == 'PLAYBACK_REPORT')]").isEmpty();

        owner.post().uri(REPORT + "?expectedBindingId=" + BINDING_ID)
            .header(RequestGuard.WRITE_HEADER, "1").header(RequestGuard.EXPECTED_OWNER_HEADER, ownerKey)
            .bodyValue(REPORT_BODY).exchange().expectStatus().isNotFound().expectBody()
            .jsonPath("$.error").isEqualTo("unsupported_operation")
            .jsonPath("$.ok").doesNotExist();
    }

    @Test
    void rejectsGuestsAndUsersWithoutTheirOwnBinding() {
        guest.post().uri(REPORT).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(REPORT_BODY).exchange().expectStatus().isUnauthorized().expectBody()
            .jsonPath("$.error").isEqualTo("auth_required");
        unbound.post().uri(REPORT).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(REPORT_BODY).exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("forbidden");
    }

    @Test
    void aPublishedShowcaseProvidesReadAccessWithoutGrantingAReportIdentity() {
        String providerId = "subsonic";
        String serverId = "fixture-server";
        var server = new ServerDefinition.Spec();
        server.setBaseUrl("https://showcase.example.test");
        fake.client().create(ServerDefinition.create(providerId, serverId, server)).block();
        pools.registerServer(providerId, serverId).block();

        String operationId = "fixture-showcase-operation";
        String secretName = pools.prepareShowcaseSecret(providerId, serverId, operationId).block();
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, providerId, "showcase", serverId,
            operationId, NOW.plusSeconds(60), true, "fixture-showcase"), Map.of("apiKey", "fixture")).block();
        pools.commitShowcase(providerId, serverId, operationId, "fixture-showcase", "fixture").block();
        var pool = pools.getOrCreatePool(providerId).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        fake.client().update(pool).block();
        var playlist = new FeaturedPlaylist.Spec();
        playlist.setProviderId(providerId);
        playlist.setServerId(serverId);
        playlist.setPlaylistId("fixture-playlist");
        playlist.setPublished(true);
        playlist.setUsesShowcase(true);
        fake.client().create(FeaturedPlaylist.create("fixture-showcase-playlist", playlist)).block();

        var publishedRef = new ResourceRef(providerId, serverId, ResourceKind.PLAYLIST, playlist.getPlaylistId());
        var authorized = access.resolvePlaybackOrRead(providerId, serverId, RequestGuard.ResolvedCaller.anonymous(),
            true, true, publishedRef).block();
        assertThat(authorized.callerContext().identityKind()).isEqualTo(IdentityKind.SHOWCASE);
        assertThat(authorized.provider().operations()).doesNotContain(MusicProvider.Operation.PLAYBACK_REPORT);

        owner.post().uri("/providers/subsonic/me/playback-report?serverId=" + serverId)
            .header(RequestGuard.WRITE_HEADER, "1").bodyValue(REPORT_BODY)
            .exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("forbidden")
            .jsonPath("$.message").isEqualTo("No active binding for provider: subsonic");
    }

    @Test
    void rejectsCrossOriginWritesAndUsersWhoseWritePermissionWasRevoked() {
        owner.post().uri(REPORT).header(RequestGuard.WRITE_HEADER, "1")
            .header(HttpHeaders.ORIGIN, "https://elsewhere.test")
            .bodyValue(REPORT_BODY).exchange().expectStatus().isForbidden();

        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.DISABLED);
        fake.client().update(pool).block();
        owner.post().uri(REPORT).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(REPORT_BODY).exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error").isEqualTo("forbidden");
    }

    @Test
    void rejectsDelayedRequestsFromAnotherOwnerOrBinding() {
        unbound.post().uri(REPORT).header(RequestGuard.WRITE_HEADER, "1")
            .header(RequestGuard.EXPECTED_OWNER_HEADER, ownerKey)
            .bodyValue(REPORT_BODY).exchange().expectStatus().isUnauthorized().expectBody()
            .jsonPath("$.error").isEqualTo("auth_expired");
        owner.post().uri(REPORT + "?expectedBindingId=old-binding")
            .header(RequestGuard.WRITE_HEADER, "1").header(RequestGuard.EXPECTED_OWNER_HEADER, ownerKey)
            .bodyValue(REPORT_BODY).exchange().expectStatus().isUnauthorized().expectBody()
            .jsonPath("$.error").isEqualTo("auth_expired");
    }

    private User createUser(String name) {
        var user = new User();
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        return fake.client().create(user).block();
    }

    private static WebTestClient authenticate(RouterFunction<ServerResponse> routes, User user) {
        var auth = new UsernamePasswordAuthenticationToken(user.getMetadata().getName(), "fixture",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        return WebTestClient.bindToRouterFunction(routes)
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();
    }
}
