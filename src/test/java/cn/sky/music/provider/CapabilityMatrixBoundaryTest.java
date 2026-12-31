package cn.sky.music.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import cn.sky.music.provider.fnmusic.FnMusicProvider;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.AccessModel;
import cn.sky.music.spi.MusicProvider.CapabilityFamily;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * Independent capability-matrix verification for the five Java providers.
 * <p>
 * Boundary inputs are issued against an in-memory HTTP stub; no real credentials, upstream
 * service or network is involved. The contract under test: an out-of-range offset/limit, a
 * blank quality, or a malformed payload must produce either a valid domain result or a typed
 * {@link MusicException} — never a raw JDK exception (NPE / IllegalArgumentException / ...).
 */
class CapabilityMatrixBoundaryTest {

    private static final SafeHttpClient EMPTY_HTTP = req ->
        Mono.just(new SafeHttpClient.Response(200, Map.of(), "{}".getBytes(StandardCharsets.UTF_8)));

    private static final CallerContext GUEST = CallerContext.guest(Map.of());
    private static final CallerContext USER = CallerContext.user(
        "owner", "binding", null, null, null, Map.of("userid", "1", "cookie", "fixture"), Map.of());

    private static NeteaseProvider netease() { return new NeteaseProvider(EMPTY_HTTP, Instant::now); }
    private static KugouProvider kugou() { return new KugouProvider(EMPTY_HTTP, Instant::now); }
    private static QqProvider qq() { return new QqProvider(EMPTY_HTTP, Instant::now, null); }
    private static FnMusicProvider fnmusic() { return new FnMusicProvider(EMPTY_HTTP, Instant::now); }
    private static SubsonicProvider subsonic() { return new SubsonicProvider(EMPTY_HTTP, Instant::now); }

    private static List<MusicProvider> all() {
        return List.of(netease(), kugou(), qq(), fnmusic(), subsonic());
    }

    /**
     * Invokes and completes a provider capability; a typed MusicException (thrown either
     * synchronously during validation or on subscription) is an accepted boundary outcome.
     */
    private static void expectDomainOnly(Supplier<Mono<?>> call) {
        try {
            call.get().block();
        } catch (MusicException accepted) {
            // malformed fixture / auth boundary -> typed domain error is fine
        } catch (Throwable raw) {
            fail("Boundary input leaked a non-domain exception: " + raw, raw);
        }
    }

    // ------------------------------------------------------------------ 公开目录 / 元数据

    @Test
    void descriptorsDeclareTheExpectedAccessServerAndCapabilityMatrix() {
        var n = netease().descriptor();
        assertThat(n.id()).isEqualTo("netease");
        assertThat(n.accessModel()).isEqualTo(AccessModel.PUBLIC_GUEST_AND_ACCOUNT);
        assertThat(n.serverModel()).isEqualTo(MusicProvider.ServerModel.FIXED_UPSTREAM);
        assertThat(n.capabilities()).contains(CapabilityFamily.CATALOG, CapabilityFamily.SEARCH,
            CapabilityFamily.LYRICS, CapabilityFamily.PLAYBACK, CapabilityFamily.MEDIA_PROXY);
        assertThat(n.lyricFormats()).containsExactlyInAnyOrder("lrc", "enhanced-lrc", "yrc");
        assertThat(n.supportsGuestPreflight()).isTrue();

        var k = kugou().descriptor();
        assertThat(k.id()).isEqualTo("kugou");
        assertThat(k.accessModel()).isEqualTo(AccessModel.PUBLIC_GUEST_AND_ACCOUNT);
        assertThat(k.lyricFormats()).containsExactlyInAnyOrder("lrc", "krc");

        var q = qq().descriptor();
        assertThat(q.id()).isEqualTo("qq");
        assertThat(q.accessModel()).isEqualTo(AccessModel.PUBLIC_GUEST_AND_ACCOUNT);
        assertThat(q.lyricFormats()).containsExactlyInAnyOrder("lrc", "qrc");

        var f = fnmusic().descriptor();
        assertThat(f.id()).isEqualTo("fnmusic");
        assertThat(f.accessModel()).isEqualTo(AccessModel.ACCOUNT_ONLY);
        assertThat(f.serverModel()).isEqualTo(MusicProvider.ServerModel.ADMIN_MANAGED_SERVER);

        var s = subsonic().descriptor();
        assertThat(s.id()).isEqualTo("subsonic");
        assertThat(s.accessModel()).isEqualTo(AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE);
        assertThat(s.serverModel()).isEqualTo(MusicProvider.ServerModel.ADMIN_MANAGED_SERVER);
        assertThat(s.lyricFormats()).containsExactlyInAnyOrder("lrc", "plain");
    }

    @Test
    void operationGatingMatchesDeclaredCloudAndNasCapabilities() {
        var n = netease();
        assertThat(Operation.CLOUD_TRACK_DETAIL.supportedBy(n)).isTrue();
        assertThat(Operation.CLOUD_PLAYBACK.supportedBy(n)).isTrue();
        assertThat(Operation.CLOUD_LYRICS.supportedBy(n)).isTrue();
        assertThat(Operation.CLOUD_TRACKS.supportedBy(n)).isTrue();
        assertThat(Operation.BOUND_ALBUMS.supportedBy(n)).isFalse();

        var k = kugou();
        assertThat(Operation.CLOUD_PLAYBACK.supportedBy(k)).isTrue();
        assertThat(Operation.CLOUD_LYRICS.supportedBy(k)).isTrue();
        assertThat(Operation.CLOUD_TRACK_DETAIL.supportedBy(k)).isTrue();

        // QQ advertises a cloud collection but intentionally no private cloud playback/lyrics.
        var q = qq();
        assertThat(Operation.CLOUD_COLLECTION.supportedBy(q)).isTrue();
        assertThat(Operation.CLOUD_TRACKS.supportedBy(q)).isTrue();
        assertThat(Operation.CLOUD_PLAYBACK.supportedBy(q)).isFalse();
        assertThat(Operation.CLOUD_LYRICS.supportedBy(q)).isFalse();
        assertThat(Operation.CLOUD_TRACK_DETAIL.supportedBy(q)).isFalse();

        // Private/NAS sources never declare public cloud drive.
        assertThat(Operation.CLOUD_TRACKS.supportedBy(fnmusic())).isFalse();
        assertThat(Operation.CLOUD_TRACKS.supportedBy(subsonic())).isFalse();
        // NAS bound-server reads are exclusive to Subsonic.
        assertThat(Operation.BOUND_SERVER_PROFILE.supportedBy(subsonic())).isTrue();
        assertThat(Operation.BOUND_ALBUMS.supportedBy(subsonic())).isTrue();
        assertThat(Operation.BOUND_ARTISTS.supportedBy(subsonic())).isTrue();
        assertThat(Operation.BOUND_RANDOM_TRACKS.supportedBy(subsonic())).isTrue();
        assertThat(Operation.BOUND_SERVER_PROFILE.supportedBy(fnmusic())).isFalse();
    }

    // ------------------------------------------------------------------ 搜索 / 可用条件

    @Test
    void searchAccountRequirementMatchesAccessModel() {
        assertThat(netease().requiresAccountForSearch()).isFalse();
        assertThat(kugou().requiresAccountForSearch()).isFalse();
        assertThat(qq().requiresAccountForSearch()).isFalse();
        assertThat(fnmusic().requiresAccountForSearch()).isTrue();
        assertThat(subsonic().requiresAccountForSearch()).isTrue();
    }

    @Test
    void accountOnlySourcesRejectGuestSearch() {
        var f = fnmusic();
        var s = subsonic();
        assertThatThrownBy(() -> f.search(GUEST, "q", SearchScope.TRACK, 0, 20).block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.AUTH_REQUIRED));
        assertThatThrownBy(() -> s.search(GUEST, "q", SearchScope.TRACK, 0, 20).block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.AUTH_REQUIRED));
    }

    @Test
    void searchBoundaryInputsNeverLeakRawExceptions() {
        for (MusicProvider p : all()) {
            var cap = (MusicProvider.SearchCapability) p;
            expectDomainOnly(() -> cap.search(USER, " q ", SearchScope.TRACK, -5, 0));
            expectDomainOnly(() -> cap.search(USER, "q", SearchScope.ALBUM, 0, 100_000));
            expectDomainOnly(() -> cap.search(USER, "q", SearchScope.PLAYLIST, Integer.MAX_VALUE, 1));
        }
    }

    // ------------------------------------------------------------------ 云盘 / 分页

    @Test
    void cloudTrackPaginationBoundaryNeverLeaksRawExceptions() {
        var n = netease();
        var k = kugou();
        var q = qq();
        expectDomainOnly(() -> n.getCloudTracks(USER, -5, 0));
        expectDomainOnly(() -> n.getCloudTracks(USER, 0, 1_000_000));
        expectDomainOnly(() -> k.getCloudTracks(USER, -5, 0));
        expectDomainOnly(() -> k.getCloudTracks(USER, 0, 1_000_000));
        expectDomainOnly(() -> q.getCloudTracks(USER, -5, 0));
        expectDomainOnly(() -> q.getCloudTracks(USER, 0, 1_000_000));
    }

    @Test
    void neteaseCloudPaginationClampsNegativeOffsetAndOversizedLimit() {
        var owner = CallerContext.user("owner", "binding", null, null, null,
            Map.of("cookie", "MUSIC_U=fixture-user-cookie"), Map.of("deviceId", "device"));
        var provider = new NeteaseProvider(req ->
            Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":200,\"count\":0,\"hasMore\":false,\"data\":[]}".getBytes(StandardCharsets.UTF_8))),
            Instant::now);
        var clampedLow = provider.getCloudTracks(owner, -5, 0).block();
        assertThat(clampedLow.offset()).isEqualTo(0);
        assertThat(clampedLow.limit()).isEqualTo(1);
        var clampedHigh = provider.getCloudTracks(owner, 3, 1_000_000).block();
        assertThat(clampedHigh.offset()).isEqualTo(3);
        assertThat(clampedHigh.limit()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ 歌词 / 播放 / 音质

    @Test
    void lyricBoundaryNeverLeaksRawExceptions() {
        for (MusicProvider p : all()) {
            var cap = (MusicProvider.LyricsCapability) p;
            expectDomainOnly(() -> cap.getLyrics(USER, "track"));
        }
    }

    @Test
    void audioQualityLevelsAreAdvertisedPerSource() {
        assertThat(netease().audioQualityLevels()).contains("standard", "higher", "exhigh", "lossless", "hires");
        assertThat(qq().audioQualityLevels()).containsExactly("standard", "exhigh", "lossless");
        assertThat(fnmusic().audioQualityLevels()).containsExactly("standard");
        assertThat(subsonic().audioQualityLevels()).containsExactly("standard");
        // KuGou negotiates quality in resolvePlay (standard/high/lossless/hires) but does not
        // enumerate levels; the frontstage falls back to its default quality set for it.
        assertThat(kugou().audioQualityLevels()).isEmpty();
    }

    @Test
    void playbackQualityBoundaryNeverLeaksRawExceptions() {
        for (MusicProvider p : all()) {
            var cap = (MusicProvider.PlaybackCapability) p;
            assertThat(cap.audioQualityLevels()).isNotNull();
            expectDomainOnly(() -> cap.resolvePlay(USER, "track", null));
            expectDomainOnly(() -> cap.resolvePlay(USER, "track", "unrecognized-quality"));
        }
    }
}
