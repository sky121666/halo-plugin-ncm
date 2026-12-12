package cn.sky.music.core.model;

import cn.sky.music.core.GenerationLabels;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;

/**
 * 按客户端与真实用户代次隔离的前端偏好配置（受 {@code ClientConfigPolicy} 强类型白名单与 64 KiB 约束）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "MusicClientConfig",
    plural = "musicclientconfigs",
    singular = "musicclientconfig"
)
public class ClientConfigExtension extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String siteDefaultsName(String client) {
        return "music-v1-cfg-default-" + client;
    }

    public static String userConfigName(String client, String ownerHash) {
        return "music-v1-cfg-user-" + client + "-" + ownerHash;
    }

    public static ClientConfigExtension create(String name, String client, String ownerKey) {
        ClientConfigExtension ext = new ClientConfigExtension();
        Metadata md = new Metadata();
        md.setName(name);
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME);
        labels.put(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1);
        labels.put(GenerationLabels.LABEL_PURPOSE, ownerKey == null ? "config-defaults" : "config-user");
        md.setLabels(labels);
        ext.setMetadata(md);
        Spec s = new Spec();
        s.setClient(client);
        s.setOwnerKey(ownerKey);
        s.setSchemaVersion(1);
        s.setRevision(1L);
        s.setPayloadJson("{}");
        s.setUpdatedAt(Instant.now());
        ext.setSpec(s);
        return ext;
    }

    @Data
    public static class Spec {
        private String client;
        private String ownerKey; // null for site defaults
        private int schemaVersion = 1;
        private long revision = 1L;
        private boolean cleared; // Keep the revision floor after erasing the payload.
        private String payloadJson = "{}";
        private String previousPayloadJson;
        private Instant updatedAt;
    }
}
