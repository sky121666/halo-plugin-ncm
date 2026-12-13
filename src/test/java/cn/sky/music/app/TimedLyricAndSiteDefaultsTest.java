package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.config.ClientConfigPolicy;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TimedLyricAndSiteDefaultsTest {

    @Test
    @SuppressWarnings("unchecked")
    void convertsMultiTrackLyricDocumentToThemeCapsuleTimedPayload() {
        var doc = new LyricDocument(
            new ResourceRef("netease", null, ResourceKind.TRACK, "12345"),
            false,
            false,
            List.of(
                new LyricTrack("orig", "main", "yrc", "1", "ms", "[1000,2000](1000,500,0)Hello", "Hello"),
                new LyricTrack("orig", "main", "lrc", "1", "ms",
                    "[00:12.50][00:01.2]Repeated line\n[00:05.125]Second line\n[ti:Meta]\n[00:08.00]   \n",
                    ""),
                new LyricTrack("zh-CN", "translation", "lrc", "1", "ms", "[00:05.125]第二行", "")
            )
        );
        Map<String, Object> payload = MusicFrontstageRouter.toTimedLyricPayload(doc);
        assertThat(payload.get("instrumental")).isEqualTo(false);
        Map<String, String> formats = (Map<String, String>) payload.get("formats");
        assertThat(formats).containsKeys("yrc", "lrc");
        List<Map<String, Object>> lines = (List<Map<String, Object>>) payload.get("lines");
        assertThat(lines).hasSize(3);
        assertThat(lines.get(0)).containsEntry("t", 1200L).containsEntry("text", "Repeated line");
        assertThat(lines.get(1)).containsEntry("t", 5125L).containsEntry("text", "Second line");
        assertThat(lines.get(2)).containsEntry("t", 12500L).containsEntry("text", "Repeated line");
    }

    @ParameterizedTest
    @ValueSource(strings = {"qrc", "krc", "yrc"})
    void retainsWordTimedFormatsAndProvidesLineTimesWithoutLrc(String format) {
        String lyric = switch (format) {
            case "qrc" -> "<LyricInfo LyricContent=\"[1000,1200]木(1000,600)兰(1600,600)\"/>";
            case "yrc" -> "[1000,1200](1000,600,0)木(1600,600,0)兰";
            default -> "[1000,1200]<0,600,0>木<600,600,0>兰";
        };
        var doc = new LyricDocument(new ResourceRef("qq", null, ResourceKind.TRACK, "12345"), false, false,
            List.of(new LyricTrack("orig", "main", format, "1", "ms", lyric, "木兰")));

        Map<String, Object> payload = MusicFrontstageRouter.toTimedLyricPayload(doc);

        assertThat(payload.get("formats")).isEqualTo(Map.of(format, lyric));
        assertThat(payload.get("lines")).isEqualTo(List.of(Map.of("t", 1000L, "text", "木兰")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[00:01.00]<00:01.00>木<00:01.60>兰", "[00:01.00]木[00:01.60]兰[00:02.20]"})
    void enhancedLrcUsesOnlyTheLineStartAndKeepsTheOriginalFormat(String raw) {
        var doc = new LyricDocument(new ResourceRef("netease", null, ResourceKind.TRACK, "12345"), false, false,
            List.of(new LyricTrack("orig", "main", "enhanced-lrc", "1", "ms", raw, "木兰")));

        Map<String, Object> payload = MusicFrontstageRouter.toTimedLyricPayload(doc);

        assertThat(payload.get("formats")).isEqualTo(Map.of("enhanced-lrc", raw));
        assertThat(payload.get("lines")).isEqualTo(List.of(Map.of("t", 1000L, "text", "木兰")));
    }

    @Test
    void bundledFoliaConfigPolicyAllowsSiteThemeAndStripsPersonalOnlyDefaults() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/config-clients/folia.json")) {
            assertThat(in).as("config-clients/folia.json must be bundled").isNotNull();
            ClientConfigPolicy policy = ClientConfigPolicy.load(in);
            var site = policy.validateAndFilter(
                "{\"theme\":\"site\",\"useCoverColorBg\":true,\"visualizerMode\":\"classic\",\"futureKey\":1}",
                true);
            assertThat(site.accepted().get("theme").asText()).isEqualTo("site");
            assertThat(site.accepted().get("useCoverColorBg").asBoolean()).isTrue();
            assertThat(site.accepted().get("visualizerMode").asText()).isEqualTo("classic");
            assertThat(site.ignoredUnknownKeys()).contains("futureKey");

            assertThatThrownBy(() -> policy.validateAndFilter("{\"volume\":0.3}", true))
                .isInstanceOf(MusicException.class)
                .hasMessageContaining("Personal-only");

            var personal = policy.validateAndFilter(
                "{\"theme\":\"site\",\"volume\":0.3,\"loopMode\":\"one\"}",
                false);
            assertThat(personal.accepted().get("volume").asDouble()).isEqualTo(0.3);
            assertThat(personal.accepted().get("loopMode").asText()).isEqualTo("one");
        }
    }
}
