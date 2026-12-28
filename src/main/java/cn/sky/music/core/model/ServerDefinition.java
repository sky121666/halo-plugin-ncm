package cn.sky.music.core.model;

import java.util.Objects;
import cn.sky.music.core.GenerationLabels;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;

/**
 * 管理员登记的私有 NAS 服务端定义（{@code music.5ee.net/v1alpha1 · ServerDefinition}）。
 * <p>
 * 目标 {@code baseUrl}（协议/主机/端口/基础路径）创建后<b>不可变</b>：更换目标必须永久退役旧 {@code serverId}
 * 并签发全新 UUIDv4，防止外部已保存的 {@code ResourceRef} 错指新库同 ID 资源。
 */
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

        public String getProviderId() {
            return this.providerId;
        }

        public void setProviderId(String providerId) {
            this.providerId = providerId;
        }

        public String getServerId() {
            return this.serverId;
        }

        public void setServerId(String serverId) {
            this.serverId = serverId;
        }

        public String getDisplayName() {
            return this.displayName;
        }

        public void setDisplayName(String displayName) {
            this.displayName = displayName;
        }

        public String getBaseUrl() {
            return this.baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        public boolean isAllowLan() {
            return this.allowLan;
        }

        public void setAllowLan(boolean allowLan) {
            this.allowLan = allowLan;
        }

        public List<String> getAllowedLanCidrs() {
            return this.allowedLanCidrs;
        }

        public void setAllowedLanCidrs(List<String> allowedLanCidrs) {
            this.allowedLanCidrs = allowedLanCidrs;
        }

        public Set<String> getSpkiSha256Pins() {
            return this.spkiSha256Pins;
        }

        public void setSpkiSha256Pins(Set<String> spkiSha256Pins) {
            this.spkiSha256Pins = spkiSha256Pins;
        }

        public int getMaxConcurrentStreams() {
            return this.maxConcurrentStreams;
        }

        public void setMaxConcurrentStreams(int maxConcurrentStreams) {
            this.maxConcurrentStreams = maxConcurrentStreams;
        }

        public long getMaxBytesPerMinute() {
            return this.maxBytesPerMinute;
        }

        public void setMaxBytesPerMinute(long maxBytesPerMinute) {
            this.maxBytesPerMinute = maxBytesPerMinute;
        }

        public boolean isRetired() {
            return this.retired;
        }

        public void setRetired(boolean retired) {
            this.retired = retired;
        }

        public Instant getCreatedAt() {
            return this.createdAt;
        }

        public void setCreatedAt(Instant createdAt) {
            this.createdAt = createdAt;
        }

        public Instant getRetiredAt() {
            return this.retiredAt;
        }

        public void setRetiredAt(Instant retiredAt) {
            this.retiredAt = retiredAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec that)) return false;
            return Objects.equals(this.providerId, that.providerId)
                && Objects.equals(this.serverId, that.serverId)
                && Objects.equals(this.displayName, that.displayName)
                && Objects.equals(this.baseUrl, that.baseUrl)
                && this.allowLan == that.allowLan
                && Objects.equals(this.allowedLanCidrs, that.allowedLanCidrs)
                && Objects.equals(this.spkiSha256Pins, that.spkiSha256Pins)
                && this.maxConcurrentStreams == that.maxConcurrentStreams
                && this.maxBytesPerMinute == that.maxBytesPerMinute
                && this.retired == that.retired
                && Objects.equals(this.createdAt, that.createdAt)
                && Objects.equals(this.retiredAt, that.retiredAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.providerId, this.serverId, this.displayName, this.baseUrl, this.allowLan, this.allowedLanCidrs, this.spkiSha256Pins, this.maxConcurrentStreams, this.maxBytesPerMinute, this.retired, this.createdAt, this.retiredAt);
        }

        @Override
        public String toString() {
            return "Spec(" + "providerId=" + this.providerId + ", serverId=" + this.serverId + ", displayName=" + this.displayName + ", baseUrl=" + this.baseUrl + ", allowLan=" + this.allowLan + ", allowedLanCidrs=" + this.allowedLanCidrs + ", spkiSha256Pins=" + this.spkiSha256Pins + ", maxConcurrentStreams=" + this.maxConcurrentStreams + ", maxBytesPerMinute=" + this.maxBytesPerMinute + ", retired=" + this.retired + ", createdAt=" + this.createdAt + ", retiredAt=" + this.retiredAt + ")";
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
        if (!(o instanceof ServerDefinition that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "ServerDefinition(" + "spec=" + this.spec + ")";
    }
}
