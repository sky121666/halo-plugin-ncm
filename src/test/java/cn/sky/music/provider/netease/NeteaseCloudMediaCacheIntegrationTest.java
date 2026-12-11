package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class NeteaseCloudMediaCacheIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final String MEDIA_REF = "cloud:222:lossless";

    @Test
    void playbackAndConsecutiveRangesShareOneUpstreamResolutionUntilTtlExpiry() {
        var fixture = new CloudFixture();
        var caller = user("a");

        var playback = fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        assertThat(playback.status()).isEqualTo(PlayStatus.FULL);
        var ref = (SameOriginMediaRef) playback.delivery();
        assertThat(fixture.detailCalls).hasValue(1);
        assertThat(fixture.streamCalls).hasValue(1);

        for (String range : List.of("bytes=0-", "bytes=100-200", "bytes=200-300")) {
            var media = fixture.provider.buildMediaRequest(caller, ref.mediaRef(), range, null, null)
                .block(Duration.ofSeconds(4));
            assertThat(media.url()).isEqualTo("https://m701.music.126.net/a.flac");
            assertThat(media.headers()).containsEntry("Range", List.of(range));
        }
        assertThat(fixture.detailCalls).hasValue(1);
        assertThat(fixture.streamCalls).hasValue(1);

        fixture.advance(NeteaseProviderCaches.CloudMediaCache.DEFAULT_MAX_TTL.plusSeconds(1));
        fixture.url.set("https://m701.music.126.net/b.flac");
        var refreshed = fixture.provider.buildMediaRequest(caller, ref.mediaRef(), "bytes=300-400", null, null)
            .block(Duration.ofSeconds(4));
        assertThat(refreshed.url()).isEqualTo("https://m701.music.126.net/b.flac");
        assertThat(fixture.detailCalls).hasValue(2);
        assertThat(fixture.streamCalls).hasValue(2);
    }

    @Test
    void missingUpstreamExpiryUsesShortConservativeTtl() {
        var fixture = new CloudFixture();
        fixture.streamExpiresInSeconds = 0;
        var caller = user("a");

        var first = fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        assertThat(first.expiresAt()).isEqualTo(NOW.plusSeconds(30));
        fixture.advance(Duration.ofSeconds(31));
        fixture.url.set("https://m701.music.126.net/b.flac");
        var refreshed = fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        var ref = (SameOriginMediaRef) refreshed.delivery();
        var media = fixture.provider.buildMediaRequest(caller, ref.mediaRef(), "bytes=0-", null, null)
            .block(Duration.ofSeconds(4));
        assertThat(media.url()).isEqualTo("https://m701.music.126.net/b.flac");
        assertThat(fixture.detailCalls).hasValue(2);
        assertThat(fixture.streamCalls).hasValue(2);
    }

    @Test
    void upstreamExpiryShorterThanTheLocalCapIsHonored() {
        var fixture = new CloudFixture();
        fixture.streamExpiresInSeconds = 90;
        var caller = user("a");

        var playback = fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        fixture.advance(Duration.ofSeconds(91));
        fixture.url.set("https://m701.music.126.net/b.flac");
        var ref = (SameOriginMediaRef) playback.delivery();
        var media = fixture.provider.buildMediaRequest(caller, ref.mediaRef(), "bytes=0-", null, null)
            .block(Duration.ofSeconds(4));
        assertThat(media.url()).isEqualTo("https://m701.music.126.net/b.flac");
        assertThat(fixture.detailCalls).hasValue(2);
        assertThat(fixture.streamCalls).hasValue(2);
    }

    @Test
    void freshCloudPlayReplacesTheUpstreamUrlBeforeTheCachedUrlExpires() {
        var fixture = new CloudFixture();
        var caller = user("a");
        fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        fixture.url.set("https://m701.music.126.net/after-retry.flac");

        var refreshed = fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        var ref = (SameOriginMediaRef) refreshed.delivery();
        var media = fixture.provider.buildMediaRequest(caller, ref.mediaRef(), "bytes=0-512", null, null)
            .block(Duration.ofSeconds(4));

        assertThat(media.url()).isEqualTo("https://m701.music.126.net/after-retry.flac");
        assertThat(fixture.detailCalls).hasValue(2);
        assertThat(fixture.streamCalls).hasValue(2);
    }

    @Test
    void cloudResolutionIsIsolatedByAccountBindingAndCredential() {
        var fixture = new CloudFixture();
        var first = CallerContext.user("owner-a", "binding-a", null, null, null,
            Map.of("cookie", "MUSIC_U=a"), Map.of("deviceId", "device"));
        var second = CallerContext.user("owner-b", "binding-b", null, null, null,
            Map.of("cookie", "MUSIC_U=b"), Map.of("deviceId", "device"));
        var rotated = CallerContext.user("owner-a", "binding-a", null, null, null,
            Map.of("cookie", "MUSIC_U=rotated"), Map.of("deviceId", "device"));

        var playback = fixture.provider.resolveCloudPlay(first, "222", "lossless").block(Duration.ofSeconds(4));
        var ref = ((SameOriginMediaRef) playback.delivery()).mediaRef();
        fixture.url.set("https://m701.music.126.net/b.flac");
        var secondRequest = fixture.provider.buildMediaRequest(second, ref, "bytes=0-", null, null)
            .block(Duration.ofSeconds(4));
        assertThat(secondRequest.url()).isEqualTo("https://m701.music.126.net/b.flac");
        fixture.url.set("https://m701.music.126.net/rotated.flac");
        var rotatedRequest = fixture.provider.buildMediaRequest(rotated, ref, "bytes=0-", null, null)
            .block(Duration.ofSeconds(4));
        assertThat(rotatedRequest.url()).isEqualTo("https://m701.music.126.net/rotated.flac");
        assertThat(fixture.detailCalls).hasValue(3);
        assertThat(fixture.streamCalls).hasValue(3);

        var firstRequest = fixture.provider.buildMediaRequest(first, ref, "bytes=0-", null, null)
            .block(Duration.ofSeconds(4));
        assertThat(firstRequest.url()).isEqualTo("https://m701.music.126.net/a.flac");
        assertThat(fixture.detailCalls).hasValue(3);
        assertThat(fixture.streamCalls).hasValue(3);
    }

    @Test
    void missingCloudTrackAndMissingAudioAreNotCachedAndRetryUpstream() {
        var fixture = new CloudFixture();
        var caller = user("a");

        fixture.detailMissing = true;
        assertThatThrownBy(() -> fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4)))
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.NOT_FOUND));
        assertThat(fixture.detailCalls).hasValue(1);
        assertThat(fixture.streamCalls).hasValue(0);

        fixture.detailMissing = false;
        fixture.streamMissing = true;
        var noAudio = fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        assertThat(noAudio.status()).isEqualTo(PlayStatus.UNAVAILABLE);
        assertThat(fixture.detailCalls).hasValue(2);
        assertThat(fixture.streamCalls).hasValue(1);

        fixture.streamMissing = false;
        var recovered = fixture.provider.resolveCloudPlay(caller, "222", "lossless").block(Duration.ofSeconds(4));
        assertThat(recovered.status()).isEqualTo(PlayStatus.FULL);
        assertThat(fixture.detailCalls).hasValue(3);
        assertThat(fixture.streamCalls).hasValue(2);

        var ref = ((SameOriginMediaRef) recovered.delivery()).mediaRef();
        fixture.provider.buildMediaRequest(caller, ref, "bytes=0-", null, null).block(Duration.ofSeconds(4));
        assertThat(fixture.detailCalls).hasValue(3);
        assertThat(fixture.streamCalls).hasValue(2);
    }

    @Test
    void rangeRequestsForAnExplicitCloudRefStillValidateTheRefShape() {
        var fixture = new CloudFixture();
        var caller = user("a");
        var invalid = new ResourceRef(NeteaseProvider.ID, null, ResourceKind.MEDIA, "cloud:222:not-a-level");

        assertThatThrownBy(() -> fixture.provider.buildMediaRequest(caller, invalid, "bytes=0-", null, null).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.INVALID_REF));
        assertThat(fixture.detailCalls).hasValue(0);

        var valid = new ResourceRef(NeteaseProvider.ID, null, ResourceKind.MEDIA, MEDIA_REF);
        var media = fixture.provider.buildMediaRequest(caller, valid, "bytes=0-", null, null).block(Duration.ofSeconds(4));
        assertThat(media.url()).isEqualTo("https://m701.music.126.net/a.flac");
        assertThat(fixture.detailCalls).hasValue(1);
        assertThat(fixture.streamCalls).hasValue(1);
    }

    private static CallerContext user(String cookie) {
        return CallerContext.user("owner-a", "binding-a", null, null, null,
            Map.of("cookie", "MUSIC_U=" + cookie), Map.of("deviceId", "device"));
    }

    private static final class CloudFixture {
        private final AtomicInteger detailCalls = new AtomicInteger();
        private final AtomicInteger streamCalls = new AtomicInteger();
        private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
        private final AtomicReference<String> url = new AtomicReference<>("https://m701.music.126.net/a.flac");
        private volatile boolean detailMissing;
        private volatile boolean streamMissing;
        private volatile int streamExpiresInSeconds = 1200;
        private final NeteaseProvider provider = new NeteaseProvider(this::execute, now::get);

        private void advance(Duration duration) {
            now.set(now.get().plus(duration));
        }

        private Mono<SafeHttpClient.Response> execute(SafeHttpClient.Request request) {
            if (request.url().endsWith("/weapi/v1/cloud/get/byids")) {
                detailCalls.incrementAndGet();
                if (detailMissing) {
                    return json("{\"code\":200,\"data\":[]}");
                }
                return json("""
                    {"code":200,"data":[{"songId":222,"songName":"云盘文件","artist":"上传歌手",
                     "simpleSong":{"id":91,"name":"云盘歌曲","t":1,"dt":1234}}]}
                    """);
            }
            if (request.url().endsWith("/eapi/song/enhance/player/url/v1")
                || request.url().endsWith("/api/song/enhance/player/url/v1")) {
                streamCalls.incrementAndGet();
                String audioUrl = streamMissing ? null : url.get();
                String body = audioUrl == null
                    ? "{\"code\":200,\"data\":[{\"id\":222,\"code\":200,\"url\":null}]}"
                    : """
                        {"code":200,"data":[{"id":222,"code":200,"url":"%s","br":768000,
                         "level":"lossless","type":"flac","expi":%d}]}
                        """.formatted(audioUrl, streamExpiresInSeconds);
                return json(body);
            }
            return Mono.error(new AssertionError("Unexpected upstream method in isolated fixture: " + request.url()));
        }

        private static Mono<SafeHttpClient.Response> json(String body) {
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
