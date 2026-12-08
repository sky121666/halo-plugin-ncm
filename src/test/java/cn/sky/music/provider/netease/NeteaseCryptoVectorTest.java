package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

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
}
