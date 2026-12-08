package cn.sky.music.core.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ClientConfigPolicyTest {

    private static ClientConfigPolicy samplePolicy() throws Exception {
        String json = """
            {
              "client": "folia",
              "schemaVersion": 1,
              "maxBytes": 65536,
              "maxDepth": 4,
              "fields": {
                "theme": { "type": "enum", "values": ["system", "light", "dark"], "personalOnly": false },
                "volume": { "type": "number", "min": 0, "max": 1, "personalOnly": true },
                "accent": { "type": "color", "personalOnly": false },
                "font": { "type": "string", "maxLength": 32, "personalOnly": false }
              }
            }
            """;
        return ClientConfigPolicy.load(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void ignoresUnknownKeysGracefullyAndRejectsBadTypesOrPersonalInSiteDefaults() throws Exception {
        var policy = samplePolicy();
        var res = policy.validateAndFilter("""
            {"theme":"dark","volume":0.8,"futureFoliaKey":123,"__proto__":{"polluted":true}}
            """, false);
        assertThat(res.accepted().get("theme").asText()).isEqualTo("dark");
        assertThat(res.accepted().get("volume").asDouble()).isEqualTo(0.8);
        assertThat(res.ignoredUnknownKeys()).contains("futureFoliaKey", "__proto__");

        // 个人项禁止进入站点默认值
        assertThatThrownBy(() -> policy.validateAndFilter("{\"volume\":0.5}", true))
            .isInstanceOf(MusicException.class);
        // 越界数值拒绝
        assertThatThrownBy(() -> policy.validateAndFilter("{\"volume\":1.5}", false))
            .isInstanceOf(MusicException.class);
        // 外部 CSS url(...) 注入拒绝
        assertThatThrownBy(() -> policy.validateAndFilter("{\"font\":\"url(https://evil/x)\"}", false))
            .isInstanceOf(MusicException.class);
        // 超 64 KiB 拒绝
        assertThatThrownBy(() -> policy.validateAndFilter("{\"theme\":\"" + "a".repeat(66000) + "\"}", false))
            .isInstanceOf(MusicException.class);
    }

    @Test
    void sanitizeOrEmptyRecoversFromCorruptedJson() throws Exception {
        var policy = samplePolicy();
        assertThat(policy.sanitizeOrEmpty("{not-json", false).size()).isZero();
        var clean = policy.sanitizeOrEmpty("{\"theme\":\"light\",\"volume\":\"broken\",\"accent\":\"#112233\"}", false);
        assertThat(clean.get("theme").asText()).isEqualTo("light");
        assertThat(clean.get("accent").asText()).isEqualTo("#112233");
        assertThat(clean.has("volume")).isFalse();
    }
}
