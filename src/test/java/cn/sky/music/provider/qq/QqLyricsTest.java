package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class QqLyricsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext GUEST = CallerContext.guest(Map.of());
    private static final String MID = "001TestTrack01";
    private static final int SONG_ID = 97773;
    // Synthetic lyrics encrypted using the unmodified round functions from the pinned Folia qrcDecrypt.ts.
    private static final String QRC =
        "0c8d67dd3e549974b64ed2680459f13881aa15d10db4cc8324b86311d0d741bd6af5d8724f2b7571b2b2bf976be395e454"
            + "a23ccb367e464b537e1be65e411da3f6e6b01aadcc5e634b317c352096ebba0100e61185ac0c74cd8d79abe71b6b223bf884"
            + "beefa7a07eef753ee3e7f06e342ba8f6f721d880fbf8538582ad1fc8c4e467aa896ca37eb5779b511d328b07fdac832a0d35d76a83";
    private static final String TRANSLATION = "32dabb4c5e9846fa8350bb07d4e8be67b99b166f83ea4e241e9bb7bb296d0076";
    private static final String ROMANIZATION = "32dabb4c5e9846fa03014c6026a00d972877b0e53b9507d18277543c519e51dd";

    @Test
    void numericTrackIdGetsWordTimingAndAllLyricRolesInOneRequest() {
        var provider = provider(request -> {
            JsonNode payload = json(request.body());
            assertThat(request.headers()).doesNotContainKey("Cookie");
            JsonNode params = payload.path("request").path("param");
            assertThat(params.path("songID").isIntegralNumber()).isTrue();
            assertThat(params.path("songID").intValue()).isEqualTo(SONG_ID);
            assertThat(params.path("qrc").intValue()).isEqualTo(1);
            assertThat(params.path("crypt").intValue()).isEqualTo(1);
            return timedReply(QRC, TRANSLATION, ROMANIZATION);
        });

        var lyrics = provider.getLyrics(GUEST, Integer.toString(SONG_ID)).block();

        assertThat(lyrics.trackRef().itemId()).isEqualTo(Integer.toString(SONG_ID));
        assertThat(lyrics.tracks()).extracting(LyricTrack::format).containsExactly("qrc", "lrc", "lrc", "lrc");
        assertThat(lyrics.tracks().getFirst().content()).contains("[1200,600]星(1200,200)光(1400,400)");
        assertThat(lyrics.tracks().getFirst().fallbackText()).isEqualTo("星光");
        assertThat(lyrics.tracks().get(1).content()).isEqualTo("[00:01.200]星光");
        assertThat(lyrics.tracks().get(2).role()).isEqualTo("translation");
        assertThat(lyrics.tracks().get(2).content()).isEqualTo("[00:01.20]Starlight");
        assertThat(lyrics.tracks().get(3).role()).isEqualTo("romanization");
        assertThat(lyrics.tracks().get(3).content()).isEqualTo("[00:01.20]xing guang");
    }

    @Test
    void tracksFromWebSearchReuseTheNumericIdWhileKeepingTheirMid() {
        AtomicInteger lyricRequests = new AtomicInteger();
        var provider = provider(request -> {
            JsonNode payload = json(request.body());
            String method = payload.path("request").path("method").asText();
            return switch (method) {
                case "DoSearchForQQMusicLite" -> reply("""
                    {"code":0,"request":{"code":0,"data":{"meta":{"sum":1},"body":{"item_song":[
                      {"mid":"%s","songId":%d,"title":"Fixture"}]}}}}
                    """.formatted(MID, SONG_ID));
                case "GetPlayLyricInfo" -> {
                    lyricRequests.incrementAndGet();
                    assertThat(payload.path("request").path("param").path("songID").intValue()).isEqualTo(SONG_ID);
                    yield timedReply(QRC, "", "");
                }
                default -> throw new AssertionError("Unexpected QQ RPC for a known song number");
            };
        });

        var track = provider.search(GUEST, "fixture", SearchScope.TRACK, 0, 20).block().tracks().items().getFirst();
        assertThat(track.ref().itemId()).isEqualTo(MID);
        assertThat(track.opaqueIds().get("songid")).isEqualTo(Integer.toString(SONG_ID));
        assertThat(provider.getLyrics(GUEST, track.ref().itemId()).block().tracks()).isNotEmpty();
        assertThat(provider.getLyrics(GUEST, track.ref().itemId()).block().tracks()).isNotEmpty();
        assertThat(lyricRequests).hasValue(2);
    }

    @Test
    void publicCatalogAcceptsAnExactNumericIdAndKeepsTheCanonicalMid() {
        var provider = provider(request -> {
            JsonNode param = json(request.body()).path("q0").path("param");
            assertThat(param.path("song_id").isIntegralNumber()).isTrue();
            assertThat(param.path("song_id").intValue()).isEqualTo(SONG_ID);
            assertThat(param.has("song_mid")).isFalse();
            return reply("""
                {"code":0,"q0":{"code":0,"data":{"track_info":{"mid":"%s","id":%d,"name":"Fixture"}}}}
                """.formatted(MID, SONG_ID));
        });

        assertThat(provider.getTracks(GUEST, List.of(Integer.toString(SONG_ID))).block())
            .singleElement().satisfies(track -> assertThat(track.ref().itemId()).isEqualTo(MID));
    }

    @Test
    void decryptedLineLyricsStayLrcEvenWithTheQrcFlag() {
        var provider = provider(request -> {
            assertThat(json(request.body()).has("request")).isTrue();
            return timedReply(TRANSLATION, "", "");
        });

        var tracks = provider.getLyrics(GUEST, Integer.toString(SONG_ID)).block().tracks();
        assertThat(tracks).singleElement().satisfies(track -> {
            assertThat(track.role()).isEqualTo("main");
            assertThat(track.format()).isEqualTo("lrc");
            assertThat(track.content()).isEqualTo("[00:01.20]Starlight");
        });
    }

    @Test
    void badCiphertextKeepsTheLegacyLrcAndValidAuxiliaryTracks() {
        AtomicInteger lookups = new AtomicInteger();
        var provider = provider(request -> {
            JsonNode payload = json(request.body());
            if (payload.has("request")) {
                return timedReply("0123456789ABCDEF", TRANSLATION, "FEDCBA9876543210");
            }
            JsonNode core = payload.path("req");
            if (core.path("method").asText().equals("get_song_detail_yqq")) {
                lookups.incrementAndGet();
                return reply("""
                    {"code":0,"req":{"code":0,"data":{"track_info":{"mid":"%s","id":%d}}}}
                    """.formatted(MID, SONG_ID));
            }
            assertThat(core.path("param").path("songMID").asText()).isEqualTo(MID);
            assertThat(core.path("param").path("crypt").intValue()).isZero();
            return reply("""
                {"code":0,"req":{"code":0,"data":{"lyric":"%s","trans":"0123423443214321","roma":"[00:01.20]xing guang"}}}
                """.formatted(base64("[00:01.20]星光")));
        });

        var tracks = provider.getLyrics(GUEST, MID).block().tracks();

        assertThat(tracks).extracting(LyricTrack::role).containsExactly("main", "translation", "romanization");
        assertThat(tracks).extracting(LyricTrack::format).containsOnly("lrc");
        assertThat(tracks).extracting(LyricTrack::content)
            .containsExactly("[00:01.20]星光", "[00:01.20]Starlight", "[00:01.20]xing guang");
        assertThat(provider.getLyrics(GUEST, MID).block().tracks()).isEqualTo(tracks);
        assertThat(lookups).hasValue(1);
    }

    private static String base64(String content) {
        return Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
    }

    private static QqProvider provider(SafeHttpClient upstream) {
        return new QqProvider(upstream, Instant::now, null);
    }

    private static Mono<SafeHttpClient.Response> timedReply(String lyric, String trans, String roma) {
        return reply("""
            {"code":0,"request":{"code":0,"data":{"crypt":1,"qrc":1,"lyric":"%s","trans":"%s","roma":"%s"}}}
            """.formatted(lyric, trans, roma));
    }

    private static Mono<SafeHttpClient.Response> reply(String body) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private static JsonNode json(byte[] bytes) {
        try {
            return JSON.readTree(bytes);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
