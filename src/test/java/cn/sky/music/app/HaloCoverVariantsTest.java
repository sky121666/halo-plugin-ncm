package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.provider.netease.NeteaseProvider;
import cn.sky.music.provider.qq.QqProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class HaloCoverVariantsTest {

    private static final MusicProvider.SafeHttpClient NO_HTTP = request ->
        Mono.error(new AssertionError("Cover request construction must not contact the CDN"));
    private static final MusicProvider.MusicClock CLOCK = () -> Instant.EPOCH;
    private static final CallerContext GUEST = CallerContext.guest(Map.of());

    @Test
    void qqAlbumAndArtistUsePhotoBucketsAndAnUnsizedOriginal() {
        var qq = new QqProvider(NO_HTTP, CLOCK, null);
        var album = new ResourceRef("qq", null, ResourceKind.COVER, "a:000ALB");
        assertThat(target(qq, album, "256")).isEqualTo("https://y.gtimg.cn/music/photo_new/T002R300x300M000000ALB.jpg");
        assertThat(target(qq, album, "512")).isEqualTo("https://y.gtimg.cn/music/photo_new/T002R800x800M000000ALB.jpg");
        assertThat(target(qq, album, "1024")).isEqualTo("https://y.gtimg.cn/music/photo_new/T002R1200x1200M000000ALB.jpg");
        assertThat(target(qq, album, "original")).isEqualTo("https://y.gtimg.cn/music/photo_new/T002M000000ALB.jpg");

        var artist = cover("qq", "https://y.qq.com/music/photo_new/T001R300x300M000artist.jpg");
        assertThat(target(qq, artist, "1024")).isEqualTo("https://y.qq.com/music/photo_new/T001R1200x1200M000artist.jpg");
        assertThat(target(qq, artist, "original")).isEqualTo("https://y.qq.com/music/photo_new/T001M000artist.jpg");
    }

    @Test
    void qqPlaylistsKeepTheirOwnThreeBuckets() {
        var qq = new QqProvider(NO_HTTP, CLOCK, null);
        var playlist = cover("qq", "https://qpic.y.qq.com/music_cover/sample/300");
        assertThat(target(qq, playlist, "128")).isEqualTo("https://qpic.y.qq.com/music_cover/sample/150");
        assertThat(target(qq, playlist, "256")).isEqualTo("https://qpic.y.qq.com/music_cover/sample/300");
        assertThat(target(qq, playlist, "1024")).isEqualTo("https://qpic.y.qq.com/music_cover/sample/600");
    }

    @Test
    void kugouRewritesSongAndCollectionPathsToTheRequestedDimensions() {
        var kugou = new KugouProvider(NO_HTTP, CLOCK);
        var song = cover("kugou", "https://c1.kgimg.com/stdmusic/480/20251010/sample.jpg");
        assertThat(target(kugou, song, "256")).isEqualTo("https://c1.kgimg.com/stdmusic/256/20251010/sample.jpg");
        var collection = cover("kugou", "https://imge.kugou.com/soft/collection/150/sample.jpg");
        assertThat(target(kugou, collection, "1024")).isEqualTo("https://imge.kugou.com/soft/collection/1024/sample.jpg");
    }

    @Test
    void neteaseChangesOnlyTheResizeParameterForAnAuthorizedCover() {
        var netease = new NeteaseProvider(NO_HTTP, CLOCK);
        var album = cover("netease", "https://p2.music.126.net/hash/123.jpg?param=300y300&imageKey=fixture%2Btest");
        assertThat(target(netease, album, "256")).isEqualTo("https://p2.music.126.net/hash/123.jpg?imageKey=fixture%2Btest&param=256y256");
        assertThat(target(netease, album, "original")).isEqualTo("https://p2.music.126.net/hash/123.jpg?imageKey=fixture%2Btest");
    }

    private static String target(MusicProvider.MediaProxyCapability provider, ResourceRef ref, String size) {
        var request = provider.buildMediaRequest(GUEST, ref, null, null, size).block();
        assertThat(request.expectImage()).isTrue();
        return request.url();
    }

    private static ResourceRef cover(String provider, String url) {
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(url.getBytes(StandardCharsets.UTF_8));
        return new ResourceRef(provider, null, ResourceKind.COVER, "u:" + encoded);
    }
}
