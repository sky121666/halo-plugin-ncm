package cn.sky.ncm.setting;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class SettingSchemaTest {

    @Test
    void haloInitializesTheExistingConfigMapWithoutAnUnversionedForm() throws IOException {
        try (var input = getClass().getResourceAsStream("/extensions/settings.yaml")) {
            assertThat(input).isNotNull();
            Map<?, ?> root = new Yaml().load(input);
            assertThat(((Map<?, ?>) root.get("metadata")).get("name")).isEqualTo("plugin-ncm-settings");
            assertThat(((Map<?, ?>) root.get("spec")).get("forms")).isEqualTo(java.util.List.of());
        }
    }
}
