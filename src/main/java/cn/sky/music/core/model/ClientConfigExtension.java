package cn.sky.music.core.model;

import java.util.Objects;
import cn.sky.music.core.GenerationLabels;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;

/**
 * 按客户端与真实用户代次隔离的前端偏好配置（受 {@code ClientConfigPolicy} 强类型白名单与 64 KiB 约束）。
 */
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

    public static class Spec {
        private String client;
        private String ownerKey; // null for site defaults
        private int schemaVersion = 1;
        private long revision = 1L;
        private boolean cleared; // Keep the revision floor after erasing the payload.
        private String payloadJson = "{}";
        private String previousPayloadJson;
        private Instant updatedAt;

        public String getClient() {
            return this.client;
        }

        public void setClient(String client) {
            this.client = client;
        }

        public String getOwnerKey() {
            return this.ownerKey;
        }

        public void setOwnerKey(String ownerKey) {
            this.ownerKey = ownerKey;
        }

        public int getSchemaVersion() {
            return this.schemaVersion;
        }

        public void setSchemaVersion(int schemaVersion) {
            this.schemaVersion = schemaVersion;
        }

        public long getRevision() {
            return this.revision;
        }

        public void setRevision(long revision) {
            this.revision = revision;
        }

        public boolean isCleared() {
            return this.cleared;
        }

        public void setCleared(boolean cleared) {
            this.cleared = cleared;
        }

        public String getPayloadJson() {
            return this.payloadJson;
        }

        public void setPayloadJson(String payloadJson) {
            this.payloadJson = payloadJson;
        }

        public String getPreviousPayloadJson() {
            return this.previousPayloadJson;
        }

        public void setPreviousPayloadJson(String previousPayloadJson) {
            this.previousPayloadJson = previousPayloadJson;
        }

        public Instant getUpdatedAt() {
            return this.updatedAt;
        }

        public void setUpdatedAt(Instant updatedAt) {
            this.updatedAt = updatedAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec that)) return false;
            return Objects.equals(this.client, that.client)
                && Objects.equals(this.ownerKey, that.ownerKey)
                && this.schemaVersion == that.schemaVersion
                && this.revision == that.revision
                && this.cleared == that.cleared
                && Objects.equals(this.payloadJson, that.payloadJson)
                && Objects.equals(this.previousPayloadJson, that.previousPayloadJson)
                && Objects.equals(this.updatedAt, that.updatedAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.client, this.ownerKey, this.schemaVersion, this.revision, this.cleared, this.payloadJson, this.previousPayloadJson, this.updatedAt);
        }

        @Override
        public String toString() {
            return "Spec(" + "client=" + this.client + ", ownerKey=" + this.ownerKey + ", schemaVersion=" + this.schemaVersion + ", revision=" + this.revision + ", cleared=" + this.cleared + ", payloadJson=" + this.payloadJson + ", previousPayloadJson=" + this.previousPayloadJson + ", updatedAt=" + this.updatedAt + ")";
        }
    }

    public Spec getSpec() {
        return this.spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ClientConfigExtension that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "ClientConfigExtension(" + "spec=" + this.spec + ")";
    }
}
