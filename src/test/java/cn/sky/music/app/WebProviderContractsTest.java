package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsInAnyOrder;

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
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.CatalogCapability;
import cn.sky.music.spi.MusicProvider.LibraryReadCapability;
import cn.sky.music.spi.MusicProvider.LibraryWriteCapability;
import cn.sky.music.spi.MusicProvider.MediaProxyCapability;
import cn.sky.music.spi.MusicProvider.PlaybackCapability;
import cn.sky.music.spi.MusicProvider.RecommendationCapability;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceChanges;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceChoice;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceLabel;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceOption;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceRatio;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferences;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferencesSaveResult;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.TrackMetadata;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class WebProviderContractsTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final String PROVIDER = "test-source";
    private static final String ME = "/providers/" + PROVIDER + "/me";
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final TestProvider provider = new TestProvider();
    private final MusicProvider.MusicClock clock = () -> NOW;
    private final V1SecretStore secrets = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", new byte[32])));
    private final AccountPoolService pools = new AccountPoolService(fake.client(), secrets, clock, PoolAdmission.defaults(), "test-node");
    private WebTestClient guest;
    private WebTestClient alice;
    private WebTestClient bob;
    private UserLibraryService userLibrary;

    @BeforeEach
    void setUp() {
        var registry = new ProviderRegistry(List.of(provider));
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(Network.DEFAULT);
            }
        };
        var limiter = new RateLimiter(1024, clock);
        MusicProvider.SafeHttpClient noOutbound = request -> Mono.error(new AssertionError("Unexpected outbound HTTP"));
        var front = new MusicFrontstageRouter(registry, pools, access, new MediaProxyHandler(access, guard, settings, noOutbound),
            guard, settings, limiter, fake.client());
        var uc = new MusicUcEndpoint(registry, pools, secrets, fake.client(), access, guard, clock, "test-node", settings, limiter,
            new byte[32]);
        userLibrary = new UserLibraryService(fake.client(), registry, access, settings, clock);
        var router = front.musicV1Routes().and(uc.endpoint());
        guest = WebTestClient.bindToRouterFunction(router).build();
        alice = createMember("alice", router);
        bob = createMember("bob", router);
    }

    @Test
    void advertisesAudioRoutesWithoutResolvingTracksOrInferringFromCoverProxySupport() {
        MusicProvider.SafeHttpClient offline = request -> {
            throw new AssertionError("Provider list must not probe upstream audio");
        };
        var registry = new ProviderRegistry(List.of(new NeteaseProvider(offline, clock),
            new QqProvider(offline, clock), new KugouProvider(offline, clock),
            new SubsonicProvider(offline, clock), new FnMusicProvider(offline, clock)));
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null);
        var front = new MusicFrontstageRouter(registry, pools, access, new MediaProxyHandler(access, guard, settings, offline),
            guard, settings, new RateLimiter(1024, clock), fake.client());
        WebTestClient.bindToRouterFunction(front.musicV1Routes()).build()
            .get().uri("/music/v1/providers").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[?(@.trackDelivery == 'DIRECT')].id")
            .value(containsInAnyOrder("netease", "qq", "kugou"))
            .jsonPath("$.items[?(@.trackDelivery == 'PROXY')].id")
            .value(containsInAnyOrder("subsonic", "fnmusic"))
            .jsonPath("$.items[?(@.cloudTrackDelivery == 'PROXY')].id")
            .value(containsInAnyOrder("netease", "kugou"))
            .jsonPath("$.items[?(@.cloudPlaybackEnabled == true)].id")
            .value(containsInAnyOrder("netease", "kugou"))
            .jsonPath("$.items[?(@.id == 'qq')].cloudTrackDelivery").isEmpty()
            .jsonPath("$.items[?(@.id == 'qq')].cloudPlaybackEnabled").isEmpty();
    }

    @Test
    void togglingKugouCloudLeavesOtherPoliciesAndOrdinaryPlaybackAlone() {
        MusicProvider.SafeHttpClient offline = request -> Mono.error(new AssertionError("Unexpected upstream request"));
        var registry = new ProviderRegistry(List.of(new NeteaseProvider(offline, clock),
            new QqProvider(offline, clock), new KugouProvider(offline, clock)));
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null);
        var access = new MusicAccessService(registry, pools, secrets, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), clock), clock);
        var console = new MusicConsoleEndpoint(registry, pools, secrets, fake.client(), access, null, guard, clock, null, settings);
        var web = createMember("operator", console.endpoint());
        var pool = pools.getOrCreatePool("kugou").block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.DISABLED);
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.DISABLED);
        var version = fake.client().update(pool).block().getMetadata().getVersion();
        // Adding a single policy field must not reset the omitted audience and write modes.
        web.put().uri("/providers/kugou/policy").header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("enabled", true, "cloudPlaybackEnabled", false, "expectedPoolVersion", version))
            .exchange().expectStatus().isBadRequest().expectBody().jsonPath("$.error").isEqualTo("invalid_argument");
        var change = Map.of("cloudPlaybackEnabled", false, "expectedPoolVersion", version);
        web.put().uri("/providers/kugou/policy").header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(change).exchange().expectStatus().isOk();
        web.get().uri("/providers/kugou/policy").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.cloudPlaybackEnabled").isEqualTo(false)
            .jsonPath("$.bindMode").isEqualTo("AUTHENTICATED")
            .jsonPath("$.publicReadMode").isEqualTo("DISABLED")
            .jsonPath("$.libraryWriteMode").isEqualTo("DISABLED");
        web.get().uri("/providers/netease/policy").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.cloudPlaybackEnabled").isEqualTo(true);
        web.put().uri("/providers/qq/policy").header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(change).exchange().expectStatus().isBadRequest();
    }

    @Test
    void announcesOnlyAvailableOperationsAndReadsCatalogPagesThroughTheirOwnMethods() {
        guest.get().uri("/music/v1/providers").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.items[0].operations").isArray()
            .jsonPath("$.items[0].operations[?(@ == 'ALBUM_TRACKS')]").isNotEmpty()
            .jsonPath("$.items[0].operations[?(@ == 'SEARCH_PLAYLISTS')]").isEmpty()
            .jsonPath("$.items[0].operations[?(@ == 'ARTIST_ALBUMS')]").isEmpty()
            .jsonPath("$.items[0].trackDetailsPerRequest").isEqualTo(2)
            .jsonPath("$.items[0].trackDelivery").doesNotHaveJsonPath()
            .jsonPath("$.items[0].cloudTrackDelivery").isEqualTo("PROXY")
            .jsonPath("$.items[0].effective.canReadLibrary").isEqualTo(false);

        guest.get().uri("/music/v1/catalog/" + ref(ResourceKind.ALBUM, "album") + "/tracks?offset=3&limit=2")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items").isEmpty()
            .jsonPath("$.hasMore").isEqualTo(true)
            .jsonPath("$.nextOffset").isEqualTo(5);

        guest.get().uri("/music/v1/catalog/" + ref(ResourceKind.ARTIST, "artist") + "/albums")
            .exchange().expectStatus().isNotFound().expectBody()
            .jsonPath("$.error").isEqualTo("unsupported_operation");

        guest.get().uri("/music/v1/tracks/" + PROVIDER + "?id=catalog&id=missing")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].ref.itemId").isEqualTo("catalog")
            .jsonPath("$.items[0].metadata.aliases[0]").isEqualTo("Alias")
            .jsonPath("$.items[1]").isEmpty();
        guest.get().uri("/music/v1/tracks/" + PROVIDER + "?id=x&id=y&id=z")
            .exchange().expectStatus().isBadRequest();
        alice.get().uri("/music/v1/tracks/" + PROVIDER + "?id=catalog&expectedBindingId=bob-binding")
            .exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.error").isEqualTo("auth_expired");
        alice.get().uri("/music/v1/tracks/" + PROVIDER + "?id=catalog&expectedBindingId=alice-binding")
            .exchange().expectStatus().isOk().expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store");
    }

    @Test
    void searchAndEmptySuggestionsRespectTheDeclaredOperationAndReadPolicy() {
        guest.get().uri("/music/v1/search/" + PROVIDER + "?q=sample").exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("unsupported_operation");
        guest.get().uri("/music/v1/suggest/" + PROVIDER).exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("unsupported_operation");
        guest.get().uri("/music/v1/suggest/unknown-provider").exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("not_found");

        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setPublicReadMode(AudiencePolicy.Mode.DISABLED);
        fake.client().update(pool).block();
        guest.get().uri("/music/v1/suggest/" + PROVIDER).exchange().expectStatus().isForbidden()
            .expectBody().jsonPath("$.error").isEqualTo("forbidden");
    }

    @Test
    void explicitBindingExpiresAsSoonAsTheBindingIsRemoved() {
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().getBindings().entrySet().removeIf(entry -> "alice-binding".equals(entry.getValue().getBindingId()));
        fake.client().update(pool).block();
        alice.get().uri(ME + "/cloud-tracks?expectedBindingId=alice-binding").exchange().expectStatus().isUnauthorized()
            .expectBody().jsonPath("$.error").isEqualTo("auth_expired");
        alice.get().uri(ME + "/cloud-tracks").exchange().expectStatus().isForbidden()
            .expectBody().jsonPath("$.error").isEqualTo("forbidden");
        assertThat(provider.lastAccount).isNull();
    }

    @Test
    void privateReadsUseTheCurrentBoundAccountAndPreserveEmptyPageContinuations() {
        guest.get().uri(ME + "/cloud-tracks")
            .exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.error").isEqualTo("auth_required");
        alice.get().uri(ME + "/cloud-tracks?expectedBindingId=bob-binding")
            .exchange().expectStatus().isUnauthorized().expectBody().jsonPath("$.error").isEqualTo("auth_expired");
        alice.get().uri(ME + "/cloud-tracks?serverId=other-server")
            .exchange().expectStatus().isForbidden();
        assertThat(provider.lastAccount).isNull();

        alice.get().uri(ME + "/cloud-tracks?offset=3&limit=2&expectedBindingId=alice-binding&userId=bob")
            .exchange().expectStatus().isOk().expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.items").isEmpty().jsonPath("$.hasMore").isEqualTo(true)
            .jsonPath("$.nextOffset").isEqualTo(5).jsonPath("$.total").doesNotExist();
        assertThat(provider.lastAccount).isEqualTo("alice");
        bob.get().uri(ME + "/cloud-tracks")
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.items[0].ref.kind").isEqualTo("CLOUD_TRACK");
        assertThat(provider.lastAccount).isEqualTo("bob");

        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.DISABLED);
        fake.client().update(pool).block();
        alice.get().uri(ME + "/cloud-tracks").exchange().expectStatus().isForbidden();
        assertThat(provider.lastAccount).isEqualTo("bob");
        alice.get().uri("/music/v1/providers")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].effective.bound").isEqualTo(true)
            .jsonPath("$.items[0].effective.canReadLibrary").isEqualTo(false);
    }

    @Test
    void cloudPlaybackCannotFallBackToGuestsOrExposeDirectPrivateMedia() {
        String path = "/music/v1/play/" + ref(ResourceKind.CLOUD_TRACK, "cloud-item");
        guest.get().uri(path).exchange().expectStatus().isUnauthorized();
        alice.get().uri(path + "?expectedBindingId=bob-binding").exchange().expectStatus().isUnauthorized();
        assertThat(provider.lastAccount).isNull();

        alice.get().uri(path).header(RequestGuard.EXPECTED_OWNER_HEADER, "someone-else")
            .exchange().expectStatus().isUnauthorized();
        alice.get().uri(path).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.deliveryType").isEqualTo("proxy");
        assertThat(provider.lastAccount).isEqualTo("alice");

        provider.directCloud = true;
        alice.get().uri(path).exchange().expectStatus().isEqualTo(502)
            .expectBody().jsonPath("$.error").isEqualTo("protocol_error").jsonPath("$.url").doesNotExist();
    }

    @Test
    void librarySnapshotsKeepCloudResourceAndItsBindingIdentity() {
        var track = new ObjectMapper().createObjectNode();
        track.put("provider", PROVIDER);
        track.put("mediaId", "cloud-item");
        track.put("encodedRef", ref(ResourceKind.CLOUD_TRACK, "cloud-item"));
        assertThatThrownBy(() -> userLibrary.sanitizeTrack(track, "library-item"))
            .hasMessageContaining("haloBindingId");

        track.putObject("opaqueIds").put("haloBindingId", "alice-binding");
        var sanitized = userLibrary.sanitizeTrack(track, "library-item");
        assertThat(ResourceRefCodec.decode(sanitized.getEncodedRef()).kind()).isEqualTo(ResourceKind.CLOUD_TRACK);
        assertThat(sanitized.getOpaqueIds()).containsEntry("haloBindingId", "alice-binding");

        track.put("encodedRef", ref(ResourceKind.TRACK, "cloud-item"));
        assertThat(ResourceRefCodec.decode(userLibrary.sanitizeTrack(track, "library-item").getEncodedRef()).kind())
            .isEqualTo(ResourceKind.TRACK);
    }

    @Test
    void subscriptionStatusAndMutationSeparateRefusalFromARealNegativeResult() {
        String read = ME + "/subscription-status?kind=album&itemId=album";
        alice.get().uri(read).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.subscribed").isEqualTo(false);
        alice.get().uri(read.replace("kind=album", "kind=playlist")).exchange().expectStatus().isNotFound()
            .expectBody().jsonPath("$.error").isEqualTo("unsupported_operation");

        String write = ME + "/subscribe-album";
        alice.post().uri(write).bodyValue(Map.of("albumId", "album")).exchange().expectStatus().isForbidden();
        alice.post().uri(write).header(RequestGuard.WRITE_HEADER, "1").header(HttpHeaders.ORIGIN, "https://offsite.example")
            .bodyValue(Map.of("albumId", "album")).exchange().expectStatus().isForbidden();
        assertThat(provider.subscription).isNull();
        alice.post().uri(write).header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of("albumId", "blocked"))
            .exchange().expectStatus().isForbidden().expectBody().jsonPath("$.error").isEqualTo("forbidden");
        assertThat(provider.subscription).isNull();
        alice.post().uri(write).header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of("albumId", "album"))
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.ok").isEqualTo(true);
        assertThat(provider.subscription).isTrue();
        alice.method(HttpMethod.DELETE).uri(write).header(RequestGuard.WRITE_HEADER, "1").bodyValue(Map.of("albumId", "album"))
            .exchange().expectStatus().isOk().expectBody().jsonPath("$.ok").isEqualTo(true);
        assertThat(provider.subscription).isFalse();
    }

    @Test
    void recommendationPreferencesAreTypedAndWriteAccessIsIndependentOfReading() {
        String path = ME + "/recommendation-preferences";
        alice.get().uri("/music/v1/providers").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].recommendationPreferenceEntries[0]").isEqualTo("personal-fm");
        alice.get().uri(path).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.items[0].kind").isEqualTo("choice")
            .jsonPath("$.items[0].value").isEqualTo("same")
            .jsonPath("$.items[1].kind").isEqualTo("ratio")
            .jsonPath("$.items[1].value").isEqualTo(50.0);
        alice.post().uri(path).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("mood", List.of("same"))).exchange().expectStatus().isBadRequest();
        assertThat(provider.preferenceChanges).isNull();
        alice.post().uri(path).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("mood", "same", "mix", 40)).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.confirmed").isEqualTo(false);
        assertThat(provider.preferenceChanges).isEqualTo(
            new RecommendationPreferenceChanges(Map.of("mood", "same"), Map.of("mix", 40.0)));

        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.DISABLED);
        fake.client().update(pool).block();
        alice.post().uri(path).header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("mix", 30)).exchange().expectStatus().isForbidden();
        assertThat(provider.preferenceChanges.ratios()).containsEntry("mix", 40.0);
        alice.get().uri(path).exchange().expectStatus().isOk();
    }

    private WebTestClient createMember(String username, RouterFunction<ServerResponse> router) {
        var user = new User();
        var metadata = new Metadata();
        metadata.setName(username);
        metadata.setCreationTimestamp(NOW);
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        String owner = AccountPoolService.deriveOwnerKey(user);
        String secretName = "cred-" + username;
        secrets.createImmutable(new V1SecretStore.SecretMeta(secretName, PROVIDER, "cred", owner, null, null, false, null),
            Map.of("account", username)).block();
        var pool = pools.getOrCreatePool(PROVIDER).block();
        pool.getSpec().setBindMode(AudiencePolicy.Mode.AUTHENTICATED);
        pool.getSpec().setLibraryWriteMode(ProviderAccountPool.LibraryWriteMode.INHERIT_BIND);
        var binding = new ProviderAccountPool.Binding();
        binding.setSecretName(secretName);
        binding.setBindingId(username + "-binding");
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();

        var userAuth = new UsernamePasswordAuthenticationToken(username, "test",
            List.of(new SimpleGrantedAuthority("ROLE_authenticated")));
        return WebTestClient.bindToRouterFunction(router)
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(userAuth)))
            .build();
    }

    private static String ref(ResourceKind kind, String id) {
        return ResourceRefCodec.encode(new ResourceRef(PROVIDER, null, kind, id));
    }

    private static final class TestProvider implements MusicProvider, CatalogCapability, LibraryReadCapability,
        LibraryWriteCapability, PlaybackCapability, MediaProxyCapability, RecommendationCapability {

        private String lastAccount;
        private Boolean subscription;
        private boolean directCloud;
        private RecommendationPreferenceChanges preferenceChanges;

        @Override public ProviderDescriptor descriptor() {
            return new ProviderDescriptor(PROVIDER, "Test source", new Badge("T", "#111111"), 1, "audio",
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM,
                Set.of(CapabilityFamily.CATALOG, CapabilityFamily.LIBRARY_READ, CapabilityFamily.PLAYBACK),
                List.of(), Set.of(), false, List.of());
        }

        @Override public Set<Operation> operations() {
            return Set.of(Operation.ALBUM_TRACKS, Operation.SEARCH_PLAYLISTS, Operation.TRACK_DETAILS, Operation.CLOUD_TRACKS,
                Operation.CLOUD_PLAYBACK, Operation.ALBUM_SUBSCRIPTION_STATUS, Operation.ALBUM_SUBSCRIBE,
                Operation.RECOMMENDATION_PREFERENCES, Operation.RECOMMENDATION_PREFERENCES_SAVE);
        }

        @Override public int trackDetailsPerRequest() {
            return 2;
        }

        @Override public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
            return Mono.just(trackIds.contains("catalog") ? List.of(track(ResourceKind.TRACK, "catalog")) : List.of());
        }

        @Override public Mono<AlbumDetail> getAlbum(CallerContext ctx, String id) {
            return Mono.error(new AssertionError("Tracks paging must not use legacy album details"));
        }

        @Override public Mono<ArtistDetail> getArtist(CallerContext ctx, String id) {
            return Mono.error(new AssertionError("An undeclared operation must not invoke legacy artist details"));
        }

        @Override public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String id, int offset, int limit) {
            return Mono.error(new AssertionError("Unexpected playlist detail"));
        }

        @Override public Mono<PageResult<Track>> getAlbumTracks(CallerContext ctx, String id, int offset, int limit) {
            return Mono.just(new PageResult<>(List.of(), offset, limit, -1, true, offset + limit));
        }

        @Override public Mono<UserProfile> getProfile(CallerContext ctx) {
            return Mono.error(new AssertionError("Unexpected profile lookup"));
        }

        @Override public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
            return Mono.just(List.of());
        }

        @Override public Mono<PageResult<Track>> getCloudTracks(CallerContext ctx, int offset, int limit) {
            lastAccount = ctx.credentials().get("account");
            return Mono.just(offset > 0
                ? new PageResult<>(List.of(), offset, limit, -1, true, offset + limit)
                : new PageResult<>(List.of(track(ResourceKind.CLOUD_TRACK, "cloud-item")), offset, limit, 1, false));
        }

        @Override public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String quality) {
            return Mono.error(new AssertionError("Cloud playback must not use catalog playback"));
        }

        @Override public Mono<PlayResolution> resolveCloudPlay(CallerContext ctx, String trackId, String quality) {
            lastAccount = ctx.credentials().get("account");
            var delivery = directCloud ? new MediaModels.DirectHttpsUrl("https://example.test/cloud", true)
                : new MediaModels.SameOriginMediaRef(new ResourceRef(PROVIDER, null, ResourceKind.MEDIA, trackId), "audio/mpeg", true);
            return Mono.just(new PlayResolution(MediaModels.PlayStatus.FULL, delivery, null, quality, quality,
                "mp3", "mp3", 128_000, null, NOW.plusSeconds(60), ctx.identityKind(), null));
        }

        @Override public Mono<MediaModels.UpstreamMediaRequest> buildMediaRequest(
            CallerContext ctx, ResourceRef ref, String range, String ifRange, String size
        ) {
            return Mono.error(new AssertionError("Unexpected media request"));
        }

        @Override public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
            return Mono.error(new AssertionError("Unexpected track like"));
        }

        @Override public Mono<Boolean> getSubscriptionStatus(CallerContext ctx, ResourceKind kind, String id) {
            return Mono.just(false);
        }

        @Override public Mono<Void> setAlbumSubscribed(CallerContext ctx, String id, boolean subscribed) {
            if (id.equals("blocked")) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Upstream refused the subscription"));
            }
            subscription = subscribed;
            return Mono.empty();
        }

        @Override public List<String> recommendationPreferenceEntries() {
            return List.of("personal-fm");
        }

        @Override public Mono<RecommendationPreferences> getRecommendationPreferences(CallerContext ctx) {
            var label = new RecommendationPreferenceLabel(null, "Preference");
            return Mono.just(new RecommendationPreferences(List.of(
                new RecommendationPreferenceChoice("mood", label, List.of(new RecommendationPreferenceOption("same", label)),
                    "same", "same"),
                new RecommendationPreferenceRatio("mix", label, 1, 99, 50, null, 50)
            ), null, recommendationPreferenceEntries()));
        }

        @Override public Mono<RecommendationPreferencesSaveResult> saveRecommendationPreferences(
            CallerContext ctx, RecommendationPreferenceChanges changes
        ) {
            preferenceChanges = changes;
            return Mono.just(new RecommendationPreferencesSaveResult(false));
        }

        private Track track(ResourceKind kind, String id) {
            return new Track(new ResourceRef(PROVIDER, null, kind, id), "Track", List.of(), null, 60_000, null,
                null, false, AvailabilityHint.UNKNOWN, Map.of(), new TrackMetadata(List.of("Alias"), List.of(), null, null, null));
        }
    }
}
