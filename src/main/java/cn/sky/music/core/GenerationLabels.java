package cn.sky.music.core;

import java.util.Map;

/**
 * v1.0.0 对象归属与代际隔离标签。
 * <p>
 * 沿用 {@code plugin-ncm} 插件 ID 升级时，所有 v1 Extension 与 Secret 均带 {@code music.5ee.net/generation=v1}；
 * 后台清理器与读取器严格只接管本代对象，绝不触碰旧 {@code v0.1.1} 遗留资源。
 */
public final class GenerationLabels {

    public static final String LABEL_PLUGIN = "plugin.halo.run/plugin-name";
    public static final String PLUGIN_NAME = "plugin-ncm";
    public static final String LABEL_GENERATION = "music.5ee.net/generation";
    public static final String GENERATION_V1 = "v1";
    public static final String LABEL_PURPOSE = "music.5ee.net/purpose";
    public static final String LABEL_PROVIDER = "music.5ee.net/provider";
    public static final String LABEL_OWNER_HASH = "music.5ee.net/owner-hash";
    public static final String LABEL_EPHEMERAL = "music.5ee.net/ephemeral";

    public static final String ANNOTATION_OP_ID = "music.5ee.net/op-id";
    public static final String ANNOTATION_HARD_DEADLINE = "music.5ee.net/hard-deadline";
    public static final String ANNOTATION_DESCRIPTION = "secret.halo.run/description";

    private GenerationLabels() {
    }

    public static boolean isOwnedV1(Map<String, String> labels) {
        return labels != null
            && PLUGIN_NAME.equals(labels.get(LABEL_PLUGIN))
            && GENERATION_V1.equals(labels.get(LABEL_GENERATION));
    }
}
