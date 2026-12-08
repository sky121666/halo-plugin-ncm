package cn.sky.music.core.model;

import cn.sky.music.core.GenerationLabels;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;

/**
 * 管理员登记的私有 NAS 服务端定义（{@code music.5ee.net/v1alpha1 · ServerDefinition}）。
 * <p>
 * 目标 {@code baseUrl}（协议/主机/端口/基础路径）创建后<b>不可变</b>：更换目标必须永久退役旧 {@code serverId}
 * 并签发全新 UUIDv4，防止外部已保存的 {@code ResourceRef} 错指新库同 ID 资源。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "ServerDefinition",
    plural = "serverdefinitions",
    singular = "serverdefinition"
)
public class ServerDefinition extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String extensionName(String serverId) {
        return "music-v1-srv-" + serverId;
    }

    public static ServerDefinition create(String providerId, String serverId, Spec spec) {
        ServerDefinition def = new ServerDefinition();
        Metadata md = new Metadata();
        md.setName(extensionName(serverId));
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME);
        labels.put(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1);
        labels.put(GenerationLabels.LABEL_PROVIDER, providerId);
        labels.put(GenerationLabels.LABEL_PURPOSE, "nas-server");
        md.setLabels(labels);
        def.setMetadata(md);
        spec.setProviderId(providerId);
        spec.setServerId(serverId);
        def.setSpec(spec);
        return def;
    }

    @Data
    public static class Spec {
        private String providerId;
        private String serverId;
        private String displayName;
        /** 不可变目标基础 URL（不含 userinfo）。 */
        private String baseUrl;
        private boolean allowLan;
        private List<String> allowedLanCidrs = List.of();
        /** SHA-256 SPKI 双 pin（如 sha256/xxx...），支持预置下一把公钥平滑轮换。 */
        private Set<String> spkiSha256Pins = new LinkedHashSet<>();
        private int maxConcurrentStreams = 8;
        private long maxBytesPerMinute = 0L; // 0 = follow global default
        private boolean retired;
        private Instant createdAt;
        private Instant retiredAt;
    }
}
