package cn.sky.music.provider.kugou;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * 酷狗 5 类签名向量（与 Node {@code node:crypto} 及 {@code KuGouMusicApi@v1.6.3} {@code util/helper.js} 对拍）
 * 及每用户独立 {@code dfid/mid}、大小写敏感 {@code opaqueIds}、独立歌词域名回归测试。
 */
class KugouCryptoAndProviderTest {

    @Test
    void matchesDeterministicNodeCryptoVectors() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("clienttime", "1700000000");
        params.put("appid", "1005");
        params.put("keyword", "周杰伦");
        params.put("page", "1");
        String body = "{\"hash\":\"ABCDEF0123456789\"}";

        assertThat(KugouCrypto.signatureWebParams(params, body))
            .isEqualTo("5c00abfbfe490697fd9329fe3bdff4d5");
        assertThat(KugouCrypto.signatureAndroidParams(params, body, false))
            .isEqualTo("6b98ed87b3e5d15b99562a1710c72aa7");
        assertThat(KugouCrypto.signatureAndroidParams(params, body, true))
            .isEqualTo("9e5434aa200da81a6e14df2e79044ebd");
        assertThat(KugouCrypto.signatureRegisterParams(params))
            .isEqualTo("ad0bcb628f83d189170e9f422c4b22f0");
        assertThat(KugouCrypto.signParams(params, body))
            .isEqualTo("6de3d38e58d703bec5d43a52ef73e530");
    }

    @Test
    void preservesCaseSensitiveOpaqueIdsPerUserDeviceFieldsAndLyricsHost() {
        List<SafeHttpClient.Request> seen = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            seen.add(req);
            if (req.url().contains("/v3/album_audio/audio")) {
                String json = """
                    {"errcode":0,"data":[[{
                      "FileHash":"AbCdEf0123456789aBcDeF0123456789",
                      "MixSongID":"987654321",
                      "EMixSongID":"eMixCaseSensitive9X",
                      "SongName":"七里香",
                      "SingerName":"周杰伦",
                      "Image":"http://imge.kugou.com/stdmusic/{size}/cover.jpg",
                      "Duration":299,
                      "Privilege":8
                    }]]}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://lyrics.kugou.com/v1/search")) {
                String json = """
                    {"errcode":0,"candidates":[{"id":"111","accesskey":"KEY999"}]}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://lyrics.kugou.com/download")) {
                String lrc = Base64.getEncoder().encodeToString("[00:01.00]窗外的麻雀".getBytes(StandardCharsets.UTF_8));
                String json = "{\"errcode\":0,\"content\":\"" + lrc + "\"}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        KugouProvider provider = new KugouProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"));
        CallerContext userA = CallerContext.user(
            "alice", "bind-a", null, null, null,
            Map.of("userid", "u100", "token", "tok-a"),
            Map.of("mid", "mid-alice-001", "dfid", "dfid-alice-999"));

        var tracks = provider.getTracks(userA, List.of("AbCdEf0123456789aBcDeF0123456789")).block();
        assertThat(tracks).hasSize(1);
        assertThat(tracks.get(0).ref().itemId()).isEqualTo("AbCdEf0123456789aBcDeF0123456789");
        assertThat(tracks.get(0).opaqueIds())
            .containsEntry("hash", "AbCdEf0123456789aBcDeF0123456789")
            .containsEntry("mixSongId", "987654321")
            .containsEntry("emixsongid", "eMixCaseSensitive9X");
        assertThat(tracks.get(0).coverUrl()).isEqualTo("https://imge.kugou.com/stdmusic/480/cover.jpg");
        assertThat(seen.get(0).headers()).containsEntry("mid", List.of("mid-alice-001"));
        assertThat(seen.get(0).headers()).containsEntry("dfid", List.of("dfid-alice-999"));
        assertThat(seen.get(0).url()).contains("signature=");

        var lyric = provider.getLyrics(userA, "AbCdEf0123456789aBcDeF0123456789").block();
        assertThat(lyric).isNotNull();
        assertThat(lyric.tracks()).hasSize(1);
        assertThat(lyric.tracks().get(0).fallbackText()).isEqualTo("窗外的麻雀");
    }
}
