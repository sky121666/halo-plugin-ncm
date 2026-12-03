package cn.sky.ncm.setting;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import run.halo.app.extension.ConfigMap;
import tools.jackson.databind.json.JsonMapper;

/** Halo 会异步更新配置快照的元数据。只有配置内容变化才应使表单版本失效。 */
final class SettingsRevision {
    private static final String EDIT_VERSION = "ncm.halo.run/settings-edit-version";
    private static final String EDIT_DIGEST = "ncm.halo.run/settings-edit-digest";

    private SettingsRevision() {}

    static Long current(ConfigMap config) {
        var metadata = config.getMetadata();
        var annotations = metadata.getAnnotations();
        if (annotations != null && digest(config).equals(annotations.get(EDIT_DIGEST))) {
            try {
                long version = Long.parseLong(annotations.get(EDIT_VERSION));
                if (version >= 0 && version <= metadata.getVersion()) return version;
            } catch (NumberFormatException ignored) {
                // 忽略旧的或不完整的标记，沿用 Halo 资源版本。
            }
        }
        return metadata.getVersion();
    }

    static void markEdited(ConfigMap config) {
        var metadata = config.getMetadata();
        var annotations = new LinkedHashMap<>(Objects.requireNonNullElse(metadata.getAnnotations(), Map.of()));
        annotations.put(EDIT_VERSION, Long.toString(metadata.getVersion() + 1));
        annotations.put(EDIT_DIGEST, digest(config));
        metadata.setAnnotations(annotations);
    }

    private static String digest(ConfigMap config) {
        var data = new TreeMap<>(Objects.requireNonNullElse(config.getData(), Map.<String, String>of()));
        try {
            var bytes = JsonMapper.shared().writeValueAsBytes(data);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
