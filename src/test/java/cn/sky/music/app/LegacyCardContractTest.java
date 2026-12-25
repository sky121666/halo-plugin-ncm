package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.legacy.LegacyNcmCardAdapter;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.Track;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

/**
 * 旧版网易云卡片 {@code /music/card/{song|playlist|album}/{id}} 的字段兼容回归。
 *
 * <p>站外已发布的卡片渲染器与 JSON 抓取方按 v0.1.1 的字段名取值（{@code sub/cover/path/total}、
 * {@code tracks[].{id,title,artist,cover,availability}}）。旧路由必须在保留新版多源字段的同时双写这些
 * 旧字段，而新版 {@code /music/v1/cards/{ref}} 不携带旧字段，维持单一多源契约。</p>
 */
class LegacyCardContractTest {

    private static final String PROVIDER = "netease";
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final String COVER = "https://p1.music.126.net/cover.jpg";

    private WebTestClient web;
    private KeepCatalog source;

    @BeforeEach
    void setUp() {
        var fake = new FakeExtensionClient();
        byte[] key = new byte[32];
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> NOW, PoolAdmission.defaults(), "node-1");
        source = new KeepCatalog();
        var registry = new ProviderRegistry(List.of(source));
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
        var legacy = new LegacyNcmCardAdapter(front);
        web = WebTestClient.bindToRouterFunction(front.musicV1Routes().and(front.musicSpaRoutes())
            .and(legacy.legacyNcmRoutes())).build();
    }

    @Test
    void legacySongCardKeepsV011FieldsAlongsideTheNewMultiSourceFields() {
        web.get().uri("/music/card/song/97773").exchange().expectStatus().isOk().expectBody()
            // v0.1.1 字段
            .jsonPath("$.type").isEqualTo("song")
            .jsonPath("$.id").isEqualTo("97773")
            .jsonPath("$.title").isEqualTo("晴天")
            .jsonPath("$.sub").isEqualTo("周杰伦 · 叶惠美")
            .jsonPath("$.cover").isNotEmpty()
            .jsonPath("$.path").isEqualTo("/music/song/97773")
            .jsonPath("$.tracks[0].id").isEqualTo("97773")
            .jsonPath("$.tracks[0].src").isEqualTo("/music/play/97773?level=standard")
            .jsonPath("$.tracks[0].title").isEqualTo("晴天")
            .jsonPath("$.tracks[0].artist").isEqualTo("周杰伦")
            .jsonPath("$.tracks[0].cover").isNotEmpty()
            .jsonPath("$.tracks[0].availability").isEqualTo("full")
            // 新版字段继续双写，站内 card.js 不受影响
            .jsonPath("$.provider").isEqualTo(PROVIDER)
            .jsonPath("$.coverUrl").isNotEmpty()
            .jsonPath("$.durationMs").isEqualTo(269000)
            .jsonPath("$.artists[0]").isEqualTo("周杰伦")
            .jsonPath("$.ref").isNotEmpty();
    }

    @Test
    void theLegacyAudioAddressUsesTheCurrentPolicyAndResolvesOnlyOnPlayback() {
        web.get().uri("/music/card/song/97773").exchange().expectStatus().isOk();
        assertThat(source.playRequests.get()).isZero();
        web.get().uri("/music/play/97773?level=standard").header("Sec-Fetch-Site", "cross-site")
            .exchange().expectStatus().isForbidden();
        assertThat(source.playRequests.get()).isZero();
        web.get().uri("/music/play/97773?level=standard").exchange().expectStatus().isFound()
            .expectHeader().valueEquals(HttpHeaders.LOCATION, "https://m1.music.126.net/fixture.mp3")
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store");
        assertThat(source.playRequests.get()).isEqualTo(1);
    }

    @Test
    void legacyAlbumAndPlaylistCardsKeepTotalsAndLegacyPaths() {
        web.get().uri("/music/card/album/18905").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.type").isEqualTo("album")
            .jsonPath("$.sub").isEqualTo("周杰伦 · 2003-07-31")
            .jsonPath("$.cover").isNotEmpty()
            .jsonPath("$.total").isEqualTo(2)
            .jsonPath("$.trackCount").isEqualTo(2)
            .jsonPath("$.path").isEqualTo("/music/album/18905")
            .jsonPath("$.tracks.length()").isEqualTo(2)
            .jsonPath("$.tracks[1].availability").isEqualTo("trial");

        web.get().uri("/music/card/playlist/1001").exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.type").isEqualTo("playlist")
            .jsonPath("$.sub").isEqualTo("网易云音乐 · 2 首")
            .jsonPath("$.total").isEqualTo(2)
            .jsonPath("$.path").isEqualTo("/music/playlist/1001")
            .jsonPath("$.tracks.length()").isEqualTo(2)
            .jsonPath("$.tracks[1].artist").isEqualTo("周杰伦 / 叶惠美");
    }

    @Test
    void newCardApiKeepsTheSingleMultiSourceContractWithoutLegacyFieldsOrLegacyPaths() {
        String ref = ResourceRefCodec.encode(new ResourceRef(PROVIDER, null, ResourceKind.TRACK, "97773"));
        web.get().uri("/music/v1/cards/" + ref).exchange().expectStatus().isOk().expectBody()
            .jsonPath("$.provider").isEqualTo(PROVIDER)
            .jsonPath("$.type").isEqualTo("song")
            .jsonPath("$.title").isEqualTo("晴天")
            .jsonPath("$.path").isEqualTo("/music/netease/track/97773")
            .jsonPath("$.coverUrl").isNotEmpty()
            .jsonPath("$.sub").doesNotExist()
            .jsonPath("$.cover").doesNotExist()
            .jsonPath("$.total").doesNotExist()
            .jsonPath("$.tracks").doesNotExist();
    }

    @Test
    void legacyCardAndLyricEndpointsEnforcePublicRateLimit() {
        var fake = new FakeExtensionClient();
        byte[] key = new byte[32];
        var secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        var poolService = new AccountPoolService(fake.client(), secretStore, () -> NOW, PoolAdmission.defaults(), "node-1");
        var limitedCatalog = new KeepCatalogWithLyrics();
        var registry = new ProviderRegistry(List.of(limitedCatalog));
        var access = new MusicAccessService(registry, poolService, secretStore, fake.client(),
            new MediaTicketService(MediaTicketService.randomKey(), () -> NOW), () -> NOW);
        var guard = new RequestGuard(fake.client(), null);
        var tightNet = new MusicSettings.Network("", false, List.of(), 1, 1, 120, 30, 300, 600, 16, 2);
        var settings = new MusicSettings(null) {
            @Override
            public Mono<Network> network() {
                return Mono.just(tightNet);
            }
        };
        var front = new MusicFrontstageRouter(registry, poolService, access,
            new MediaProxyHandler(access, guard, settings, request -> Mono.error(new AssertionError("Unexpected HTTP"))),
            guard, settings, new RateLimiter(1024, () -> NOW), fake.client());
        var legacy = new LegacyNcmCardAdapter(front);
        var limitedWeb = WebTestClient.bindToRouterFunction(legacy.legacyNcmRoutes()).build();

        limitedWeb.get().uri("/music/card/song/97773").exchange().expectStatus().isOk();
        limitedWeb.get().uri("/music/card/song/97773").exchange().expectStatus().isEqualTo(429);

        limitedWeb.get().uri("/music/lyric/97773").exchange().expectStatus().isOk();
        limitedWeb.get().uri("/music/lyric/97773").exchange().expectStatus().isEqualTo(429);
    }

    private static final class KeepCatalogWithLyrics extends KeepCatalog implements MusicProvider.LyricsCapability {
        @Override
        public Set<Operation> operations() {
            return Set.of(Operation.TRACK_DETAIL, Operation.ALBUM_DETAIL, Operation.PLAYLIST_DETAIL,
                Operation.PLAYBACK, Operation.LYRICS);
        }

        @Override
        public Mono<cn.sky.music.spi.model.MusicModels.LyricDocument> getLyrics(CallerContext ctx, String trackId) {
            return Mono.just(new cn.sky.music.spi.model.MusicModels.LyricDocument(
                new ResourceRef(PROVIDER, null, ResourceKind.TRACK, trackId), false, false,
                List.of(new cn.sky.music.spi.model.MusicModels.LyricTrack(
                    "orig", "main", "lrc", "1", "ms", "[00:01.00]hello", "hello", null))));
        }
    }

    private static class KeepCatalog implements MusicProvider, MusicProvider.CatalogCapability,
        MusicProvider.PlaybackCapability {

        private final AtomicInteger playRequests = new AtomicInteger();

        private static final ResourceRef ALBUM_REF = new ResourceRef(PROVIDER, null, ResourceKind.ALBUM, "18905");
        private static final AlbumSummary ALBUM = new AlbumSummary(ALBUM_REF, "叶惠美", COVER, null,
            Instant.parse("2003-07-31T00:00:00Z").toEpochMilli());

        @Override
        public ProviderDescriptor descriptor() {
            return new ProviderDescriptor(PROVIDER, "Fixture", new Badge("N", "#c20c0c"), 1, "audio",
                AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM,
                Set.of(CapabilityFamily.CATALOG, CapabilityFamily.PLAYBACK),
                List.of(), Set.of(), false, List.of());
        }

        @Override
        public Set<Operation> operations() {
            return Set.of(Operation.TRACK_DETAIL, Operation.ALBUM_DETAIL, Operation.PLAYLIST_DETAIL, Operation.PLAYBACK);
        }

        @Override
        public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String quality) {
            playRequests.incrementAndGet();
            return Mono.just(new PlayResolution(PlayStatus.FULL, new DirectHttpsUrl("https://m1.music.126.net/fixture.mp3", false),
                null, quality, "standard", "mp3", "mp3", 0L, null, NOW.plusSeconds(120),
                ctx.identityKind(), null));
        }

        @Override
        public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
            return Mono.just(trackIds.stream().map(KeepCatalog::track).toList());
        }

        @Override
        public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
            return Mono.just(new AlbumDetail(ALBUM,
                List.of(new ArtistSummary(null, "周杰伦", null, null)),
                "叶惠美", List.of(track("97773"), track("97774"))));
        }

        @Override
        public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
            return Mono.error(new AssertionError("Unexpected artist lookup"));
        }

        @Override
        public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
            var summary = new PlaylistSummary(
                new ResourceRef(PROVIDER, null, ResourceKind.PLAYLIST, playlistId), "精选", "desc", COVER, null,
                "网易云音乐", "creator-1", 2, false, false, "v1");
            return Mono.just(new PlaylistDetail(summary, List.of(track("97773"), track("97774")), false, 2, null));
        }

        private static Track track(String id) {
            List<ArtistSummary> artists = id.equals("97774")
                ? List.of(new ArtistSummary(null, "周杰伦", null, null),
                    new ArtistSummary(null, "叶惠美", null, null))
                : List.of(new ArtistSummary(null, "周杰伦", null, null));
            return new Track(new ResourceRef(PROVIDER, null, ResourceKind.TRACK, id), "晴天", artists, ALBUM,
                269000, COVER, null, false,
                id.equals("97774") ? AvailabilityHint.TRIAL_ONLY : AvailabilityHint.FREE_FULL, Map.of());
        }
    }
}
