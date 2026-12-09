package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** 强断言（绝不使用 assumeTrue 跳过）：vectors.json 缺失即直接失败。 */
class NeteaseCryptoVectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void matchesDeterministicNodeCryptoVectorsIncludingFixedX25519() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/vectors.json")) {
            assertThat(in).as("src/test/resources/vectors.json must exist (0 skipped)").isNotNull();
            JsonNode v = MAPPER.readTree(in);

            // WEAPI
            JsonNode weapi = v.path("weapi");
            var weapiOut = NeteaseCrypto.weapi(weapi.path("json").asText(), weapi.path("secretKey").asText());
            assertThat(weapiOut.get("params")).isEqualTo(weapi.path("params").asText());
            assertThat(weapiOut.get("encSecKey")).isEqualTo(weapi.path("encSecKey").asText());

            // EAPI
            JsonNode eapi = v.path("eapi");
            var eapiOut = NeteaseCrypto.eapi(eapi.path("url").asText(), eapi.path("text").asText());
            assertThat(eapiOut.get("params")).isEqualTo(eapi.path("params").asText());
            assertThat(NeteaseCrypto.eapiReqDecrypt(eapiOut.get("params"))).contains(eapi.path("text").asText());

            // LinuxAPI
            JsonNode linux = v.path("linuxapi");
            assertThat(NeteaseCrypto.linuxapi(linux.path("json").asText()).get("eparams"))
                .isEqualTo(linux.path("eparams").asText());

            // Anonymous XOR username
            JsonNode anon = v.path("anonymous");
            assertThat(NeteaseCrypto.encodeAnonymousUsername(anon.path("deviceId").asText()))
                .isEqualTo(anon.path("username").asText());

            // Fixed both-sides X25519 + HKDF-SHA256 + AES-128-GCM envelope (S)
            JsonNode x = v.path("x25519");
            byte[] envelope = NeteaseCrypto.sealX25519Envelope(
                HEX.parseHex(x.path("clientPrivHex").asText()),
                HEX.parseHex(x.path("clientPubHex").asText()),
                HEX.parseHex(x.path("serverPubHex").asText()),
                HEX.parseHex(x.path("ivHex").asText()),
                x.path("info").asText().getBytes(StandardCharsets.UTF_8),
                x.path("plaintext").asText().getBytes(StandardCharsets.UTF_8));
            assertThat(HEX.formatHex(envelope)).isEqualTo(x.path("envelopeHex").asText());
        }
    }

    @Test
    void upgradesOnlyKnownNeteaseCdnHostsToHttps() {
        assertThat(NeteaseCrypto.upgradeKnownCdnToHttps("http://m801.music.126.net/a.mp3"))
            .isEqualTo("https://m801.music.126.net/a.mp3");
        assertThat(NeteaseCrypto.upgradeKnownCdnToHttps("http://p1.music.163.com/cover.jpg"))
            .isEqualTo("https://p1.music.163.com/cover.jpg");
        assertThat(NeteaseCrypto.upgradeKnownCdnToHttps("http://evil.example.com/a.mp3"))
            .isEqualTo("http://evil.example.com/a.mp3");
    }

    @Test
    void qrAuthUsesEapiWithType3AndPreservesSetCookie() {
        SafeHttpClient stubHttp = req -> {
            String form = new String(req.body(), StandardCharsets.UTF_8);
            assertThat(form).startsWith("params=");
            String paramsHex = URLDecoder.decode(form.substring("params=".length()), StandardCharsets.UTF_8);
            String plain = NeteaseCrypto.eapiReqDecrypt(paramsHex);
            if (req.url().equals("https://interfacepc.music.163.com/eapi/login/qrcode/unikey")) {
                assertThat(plain).contains("/api/login/qrcode/unikey", "\"type\":3", "\"e_r\":false", "\"deviceId\":\"dev-1\"");
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":200,\"unikey\":\"uk-99\"}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://interfacepc.music.163.com/eapi/login/qrcode/client/login")) {
                assertThat(plain).contains("/api/login/qrcode/client/login", "\"key\":\"uk-99\"", "\"type\":3", "\"e_r\":false");
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("MUSIC_U=tok123; Path=/; HttpOnly", "__csrf=abc; Path=/")),
                    "{\"code\":803,\"message\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
            }
            throw new AssertionError("Unexpected URL: " + req.url());
        };
        var provider = new NeteaseProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"));
        var started = provider.startAuth("qr", null, null, Map.of(), Map.of("deviceId", "dev-1")).block();
        assertThat(started).isNotNull();
        assertThat(started.qrKey()).isEqualTo("uk-99");
        assertThat(started.qrUrl()).isEqualTo("https://music.163.com/login?codekey=uk-99");

        var polled = provider.pollAuth("qr", null, null, started.sessionState(), Map.of()).block();
        assertThat(polled).isNotNull();
        assertThat(polled.state()).isEqualTo(PollState.CONFIRMED);
        assertThat(polled.credentialFields().get("cookie")).isEqualTo("MUSIC_U=tok123; __csrf=abc");
    }
}
