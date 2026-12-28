package cn.sky.music.core.pool;

import java.util.Objects;
import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.security.AudiencePolicy;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;

/**
 * 每音源单对象线性化状态池（{@code music.5ee.net/v1alpha1 · ProviderAccountPool}）。
 * <p>
 * 将绑定策略、禁绑黑名单、NAS 服务器信任状态、Showcase 占用、预留、绑定、保留设备、
 * 一次性风控令牌、操作回执与待删 Secret 队列全部纳入同一 Extension，
 * 通过 Halo {@code metadata.version} 单次乐观锁 CAS 消除全部跨对象竞态。
 * <p>
 * 真实凭据/Cookie/Token/设备密钥绝不写入本对象，仅存独立加密 Halo {@code Secret} 引用名。
 */
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "ProviderAccountPool",
    plural = "provideraccountpools",
    singular = "provideraccountpool"
)
public class ProviderAccountPool extends AbstractExtension {

    public static final String GROUP = "music.5ee.net";
    public static final String VERSION = "v1alpha1";

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String poolName(String providerId) {
        return "music-v1-pool-" + providerId;
    }

    public static ProviderAccountPool createInitial(String providerId, String policyInstanceId) {
        ProviderAccountPool pool = new ProviderAccountPool();
        Metadata md = new Metadata();
        md.setName(poolName(providerId));
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME);
        labels.put(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1);
        labels.put(GenerationLabels.LABEL_PROVIDER, providerId);
        labels.put(GenerationLabels.LABEL_PURPOSE, "account-pool");
        md.setLabels(labels);
        pool.setMetadata(md);

        Spec spec = new Spec();
        spec.setProviderId(providerId);
        spec.setPolicyInstanceId(policyInstanceId);
        spec.setEffectiveMaxBindings(1);
        spec.setEnabled(true);
        spec.setPublicReadMode(AudiencePolicy.Mode.ALL);
        spec.setBindMode(AudiencePolicy.Mode.ADMIN_ONLY);
        spec.setLibraryWriteMode(LibraryWriteMode.INHERIT_BIND);
        pool.setSpec(spec);
        return pool;
    }

    public enum LibraryWriteMode {
        INHERIT_BIND,
        ADMIN_ONLY,
        DISABLED
    }

    public enum ServerStatus {
        ACTIVE,
        RETIRED
    }

    public enum ReservationKind {
        NEW,
        REBIND
    }

    public enum BindingStatus {
        ACTIVE,
        PENDING_RECOVERY,
        REBIND_REQUIRED
    }

    public enum DispatchState {
        CLAIMED,
        DISPATCHED
    }

    public enum TerminalState {
        COMMITTED,
        CANCELED,
        EXPIRED,
        REVOKED
    }

    public enum SecretKind {
        SESSION,
        CRED,
        DEVICE,
        SHOWCASE
    }

    public static class Spec {
        private String providerId;
        private String policyInstanceId;
        private boolean enabled = true;
        // 旧记录未设置此字段时保持原有的云盘播放行为。
        private boolean cloudPlaybackEnabled = true;
        private int effectiveMaxBindings = 1;
        private AudiencePolicy.Mode publicReadMode = AudiencePolicy.Mode.ALL;
        private Set<String> publicReadRoles = new LinkedHashSet<>();
        private AudiencePolicy.Mode bindMode = AudiencePolicy.Mode.ADMIN_ONLY;
        private Set<String> bindRoles = new LinkedHashSet<>();
        private LibraryWriteMode libraryWriteMode = LibraryWriteMode.INHERIT_BIND;
        private long policyVersion = 1L;
        private long authzEpoch = 1L;
        /** 5 步密钥轮换：已退役拒绝接收新候选密文的 keyId 集合。 */
        private Set<String> rejectedWriteKeyIds = new LinkedHashSet<>();

        private Map<String, ServerEntry> servers = new LinkedHashMap<>();
        private Map<String, ShowcaseEntry> showcaseBindings = new LinkedHashMap<>();
        private Map<String, DeniedOwner> deniedOwners = new LinkedHashMap<>();
        private Map<String, RetainedDevice> retainedDevices = new LinkedHashMap<>();
        private Map<String, Reservation> reservations = new LinkedHashMap<>();
        private Map<String, Binding> bindings = new LinkedHashMap<>();
        private Map<String, ClaimedRiskToken> claimedRiskTokens = new LinkedHashMap<>();
        private Map<String, TerminalOp> terminalOps = new LinkedHashMap<>();
        private Map<String, PendingSecretDelete> pendingSecretDeletes = new LinkedHashMap<>();

        public AudiencePolicy.AudienceRule toBindRule() {
            if (!enabled) {
                return AudiencePolicy.AudienceRule.disabled();
            }
            return new AudiencePolicy.AudienceRule(bindMode, bindRoles);
        }

        public AudiencePolicy.AudienceRule toPublicReadRule() {
            if (!enabled) {
                return AudiencePolicy.AudienceRule.disabled();
            }
            return new AudiencePolicy.AudienceRule(publicReadMode, publicReadRoles);
        }

        public String getProviderId() {
            return this.providerId;
        }

        public void setProviderId(String providerId) {
            this.providerId = providerId;
        }

        public String getPolicyInstanceId() {
            return this.policyInstanceId;
        }

        public void setPolicyInstanceId(String policyInstanceId) {
            this.policyInstanceId = policyInstanceId;
        }

        public boolean isEnabled() {
            return this.enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isCloudPlaybackEnabled() {
            return this.cloudPlaybackEnabled;
        }

        public void setCloudPlaybackEnabled(boolean cloudPlaybackEnabled) {
            this.cloudPlaybackEnabled = cloudPlaybackEnabled;
        }

        public int getEffectiveMaxBindings() {
            return this.effectiveMaxBindings;
        }

        public void setEffectiveMaxBindings(int effectiveMaxBindings) {
            this.effectiveMaxBindings = effectiveMaxBindings;
        }

        public AudiencePolicy.Mode getPublicReadMode() {
            return this.publicReadMode;
        }

        public void setPublicReadMode(AudiencePolicy.Mode publicReadMode) {
            this.publicReadMode = publicReadMode;
        }

        public Set<String> getPublicReadRoles() {
            return this.publicReadRoles;
        }

        public void setPublicReadRoles(Set<String> publicReadRoles) {
            this.publicReadRoles = publicReadRoles;
        }

        public AudiencePolicy.Mode getBindMode() {
            return this.bindMode;
        }

        public void setBindMode(AudiencePolicy.Mode bindMode) {
            this.bindMode = bindMode;
        }

        public Set<String> getBindRoles() {
            return this.bindRoles;
        }

        public void setBindRoles(Set<String> bindRoles) {
            this.bindRoles = bindRoles;
        }

        public LibraryWriteMode getLibraryWriteMode() {
            return this.libraryWriteMode;
        }

        public void setLibraryWriteMode(LibraryWriteMode libraryWriteMode) {
            this.libraryWriteMode = libraryWriteMode;
        }

        public long getPolicyVersion() {
            return this.policyVersion;
        }

        public void setPolicyVersion(long policyVersion) {
            this.policyVersion = policyVersion;
        }

        public long getAuthzEpoch() {
            return this.authzEpoch;
        }

        public void setAuthzEpoch(long authzEpoch) {
            this.authzEpoch = authzEpoch;
        }

        public Set<String> getRejectedWriteKeyIds() {
            return this.rejectedWriteKeyIds;
        }

        public void setRejectedWriteKeyIds(Set<String> rejectedWriteKeyIds) {
            this.rejectedWriteKeyIds = rejectedWriteKeyIds;
        }

        public Map<String, ServerEntry> getServers() {
            return this.servers;
        }

        public void setServers(Map<String, ServerEntry> servers) {
            this.servers = servers;
        }

        public Map<String, ShowcaseEntry> getShowcaseBindings() {
            return this.showcaseBindings;
        }

        public void setShowcaseBindings(Map<String, ShowcaseEntry> showcaseBindings) {
            this.showcaseBindings = showcaseBindings;
        }

        public Map<String, DeniedOwner> getDeniedOwners() {
            return this.deniedOwners;
        }

        public void setDeniedOwners(Map<String, DeniedOwner> deniedOwners) {
            this.deniedOwners = deniedOwners;
        }

        public Map<String, RetainedDevice> getRetainedDevices() {
            return this.retainedDevices;
        }

        public void setRetainedDevices(Map<String, RetainedDevice> retainedDevices) {
            this.retainedDevices = retainedDevices;
        }

        public Map<String, Reservation> getReservations() {
            return this.reservations;
        }

        public void setReservations(Map<String, Reservation> reservations) {
            this.reservations = reservations;
        }

        public Map<String, Binding> getBindings() {
            return this.bindings;
        }

        public void setBindings(Map<String, Binding> bindings) {
            this.bindings = bindings;
        }

        public Map<String, ClaimedRiskToken> getClaimedRiskTokens() {
            return this.claimedRiskTokens;
        }

        public void setClaimedRiskTokens(Map<String, ClaimedRiskToken> claimedRiskTokens) {
            this.claimedRiskTokens = claimedRiskTokens;
        }

        public Map<String, TerminalOp> getTerminalOps() {
            return this.terminalOps;
        }

        public void setTerminalOps(Map<String, TerminalOp> terminalOps) {
            this.terminalOps = terminalOps;
        }

        public Map<String, PendingSecretDelete> getPendingSecretDeletes() {
            return this.pendingSecretDeletes;
        }

        public void setPendingSecretDeletes(Map<String, PendingSecretDelete> pendingSecretDeletes) {
            this.pendingSecretDeletes = pendingSecretDeletes;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec that)) return false;
            return Objects.equals(this.providerId, that.providerId)
                && Objects.equals(this.policyInstanceId, that.policyInstanceId)
                && this.enabled == that.enabled
                && this.cloudPlaybackEnabled == that.cloudPlaybackEnabled
                && this.effectiveMaxBindings == that.effectiveMaxBindings
                && Objects.equals(this.publicReadMode, that.publicReadMode)
                && Objects.equals(this.publicReadRoles, that.publicReadRoles)
                && Objects.equals(this.bindMode, that.bindMode)
                && Objects.equals(this.bindRoles, that.bindRoles)
                && Objects.equals(this.libraryWriteMode, that.libraryWriteMode)
                && this.policyVersion == that.policyVersion
                && this.authzEpoch == that.authzEpoch
                && Objects.equals(this.rejectedWriteKeyIds, that.rejectedWriteKeyIds)
                && Objects.equals(this.servers, that.servers)
                && Objects.equals(this.showcaseBindings, that.showcaseBindings)
                && Objects.equals(this.deniedOwners, that.deniedOwners)
                && Objects.equals(this.retainedDevices, that.retainedDevices)
                && Objects.equals(this.reservations, that.reservations)
                && Objects.equals(this.bindings, that.bindings)
                && Objects.equals(this.claimedRiskTokens, that.claimedRiskTokens)
                && Objects.equals(this.terminalOps, that.terminalOps)
                && Objects.equals(this.pendingSecretDeletes, that.pendingSecretDeletes);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.providerId, this.policyInstanceId, this.enabled, this.cloudPlaybackEnabled, this.effectiveMaxBindings, this.publicReadMode, this.publicReadRoles, this.bindMode, this.bindRoles, this.libraryWriteMode, this.policyVersion, this.authzEpoch, this.rejectedWriteKeyIds, this.servers, this.showcaseBindings, this.deniedOwners, this.retainedDevices, this.reservations, this.bindings, this.claimedRiskTokens, this.terminalOps, this.pendingSecretDeletes);
        }

        @Override
        public String toString() {
            return "Spec(" + "providerId=" + this.providerId + ", policyInstanceId=" + this.policyInstanceId + ", enabled=" + this.enabled + ", cloudPlaybackEnabled=" + this.cloudPlaybackEnabled + ", effectiveMaxBindings=" + this.effectiveMaxBindings + ", publicReadMode=" + this.publicReadMode + ", publicReadRoles=" + this.publicReadRoles + ", bindMode=" + this.bindMode + ", bindRoles=" + this.bindRoles + ", libraryWriteMode=" + this.libraryWriteMode + ", policyVersion=" + this.policyVersion + ", authzEpoch=" + this.authzEpoch + ", rejectedWriteKeyIds=" + this.rejectedWriteKeyIds + ", servers=" + this.servers + ", showcaseBindings=" + this.showcaseBindings + ", deniedOwners=" + this.deniedOwners + ", retainedDevices=" + this.retainedDevices + ", reservations=" + this.reservations + ", bindings=" + this.bindings + ", claimedRiskTokens=" + this.claimedRiskTokens + ", terminalOps=" + this.terminalOps + ", pendingSecretDeletes=" + this.pendingSecretDeletes + ")";
        }
    }

    public static class ServerEntry {
        private ServerStatus status = ServerStatus.ACTIVE;
        private Instant createdAt;
        private Instant retiredAt;

        public ServerStatus getStatus() {
            return this.status;
        }

        public void setStatus(ServerStatus status) {
            this.status = status;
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
            if (!(o instanceof ServerEntry that)) return false;
            return Objects.equals(this.status, that.status)
                && Objects.equals(this.createdAt, that.createdAt)
                && Objects.equals(this.retiredAt, that.retiredAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.status, this.createdAt, this.retiredAt);
        }

        @Override
        public String toString() {
            return "ServerEntry(" + "status=" + this.status + ", createdAt=" + this.createdAt + ", retiredAt=" + this.retiredAt + ")";
        }
    }

    public static class ShowcaseEntry {
        private String showcaseId;
        private String upstreamSubject;
        private String secretName;
        private String pendingSecretName;
        private String pendingOpId;
        private String pendingWriteKeyId;
        private long showcaseEpoch = 1L;
        private boolean active;
        private Instant updatedAt;

        public String getShowcaseId() {
            return this.showcaseId;
        }

        public void setShowcaseId(String showcaseId) {
            this.showcaseId = showcaseId;
        }

        public String getUpstreamSubject() {
            return this.upstreamSubject;
        }

        public void setUpstreamSubject(String upstreamSubject) {
            this.upstreamSubject = upstreamSubject;
        }

        public String getSecretName() {
            return this.secretName;
        }

        public void setSecretName(String secretName) {
            this.secretName = secretName;
        }

        public String getPendingSecretName() {
            return this.pendingSecretName;
        }

        public void setPendingSecretName(String pendingSecretName) {
            this.pendingSecretName = pendingSecretName;
        }

        public String getPendingOpId() {
            return this.pendingOpId;
        }

        public void setPendingOpId(String pendingOpId) {
            this.pendingOpId = pendingOpId;
        }

        public String getPendingWriteKeyId() {
            return this.pendingWriteKeyId;
        }

        public void setPendingWriteKeyId(String pendingWriteKeyId) {
            this.pendingWriteKeyId = pendingWriteKeyId;
        }

        public long getShowcaseEpoch() {
            return this.showcaseEpoch;
        }

        public void setShowcaseEpoch(long showcaseEpoch) {
            this.showcaseEpoch = showcaseEpoch;
        }

        public boolean isActive() {
            return this.active;
        }

        public void setActive(boolean active) {
            this.active = active;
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
            if (!(o instanceof ShowcaseEntry that)) return false;
            return Objects.equals(this.showcaseId, that.showcaseId)
                && Objects.equals(this.upstreamSubject, that.upstreamSubject)
                && Objects.equals(this.secretName, that.secretName)
                && Objects.equals(this.pendingSecretName, that.pendingSecretName)
                && Objects.equals(this.pendingOpId, that.pendingOpId)
                && Objects.equals(this.pendingWriteKeyId, that.pendingWriteKeyId)
                && this.showcaseEpoch == that.showcaseEpoch
                && this.active == that.active
                && Objects.equals(this.updatedAt, that.updatedAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.showcaseId, this.upstreamSubject, this.secretName, this.pendingSecretName, this.pendingOpId, this.pendingWriteKeyId, this.showcaseEpoch, this.active, this.updatedAt);
        }

        @Override
        public String toString() {
            return "ShowcaseEntry(" + "showcaseId=" + this.showcaseId + ", upstreamSubject=" + this.upstreamSubject + ", secretName=" + this.secretName + ", pendingSecretName=" + this.pendingSecretName + ", pendingOpId=" + this.pendingOpId + ", pendingWriteKeyId=" + this.pendingWriteKeyId + ", showcaseEpoch=" + this.showcaseEpoch + ", active=" + this.active + ", updatedAt=" + this.updatedAt + ")";
        }
    }

    public static class DeniedOwner {
        private Instant deniedAt;
        private String by;
        private String reason;

        public Instant getDeniedAt() {
            return this.deniedAt;
        }

        public void setDeniedAt(Instant deniedAt) {
            this.deniedAt = deniedAt;
        }

        public String getBy() {
            return this.by;
        }

        public void setBy(String by) {
            this.by = by;
        }

        public String getReason() {
            return this.reason;
        }

        public void setReason(String reason) {
            this.reason = reason;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof DeniedOwner that)) return false;
            return Objects.equals(this.deniedAt, that.deniedAt)
                && Objects.equals(this.by, that.by)
                && Objects.equals(this.reason, that.reason);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.deniedAt, this.by, this.reason);
        }

        @Override
        public String toString() {
            return "DeniedOwner(" + "deniedAt=" + this.deniedAt + ", by=" + this.by + ", reason=" + this.reason + ")";
        }
    }

    public static class RetainedDevice {
        private String secretName;
        private Instant retainedAt;
        private Instant expiresAt;

        public String getSecretName() {
            return this.secretName;
        }

        public void setSecretName(String secretName) {
            this.secretName = secretName;
        }

        public Instant getRetainedAt() {
            return this.retainedAt;
        }

        public void setRetainedAt(Instant retainedAt) {
            this.retainedAt = retainedAt;
        }

        public Instant getExpiresAt() {
            return this.expiresAt;
        }

        public void setExpiresAt(Instant expiresAt) {
            this.expiresAt = expiresAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RetainedDevice that)) return false;
            return Objects.equals(this.secretName, that.secretName)
                && Objects.equals(this.retainedAt, that.retainedAt)
                && Objects.equals(this.expiresAt, that.expiresAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.secretName, this.retainedAt, this.expiresAt);
        }

        @Override
        public String toString() {
            return "RetainedDevice(" + "secretName=" + this.secretName + ", retainedAt=" + this.retainedAt + ", expiresAt=" + this.expiresAt + ")";
        }
    }

    public static class ConfirmDispatch {
        private String attemptId;
        private String holderNodeId;
        private DispatchState state;
        private Instant dispatchedAt;
        private Instant expiresAt;

        public String getAttemptId() {
            return this.attemptId;
        }

        public void setAttemptId(String attemptId) {
            this.attemptId = attemptId;
        }

        public String getHolderNodeId() {
            return this.holderNodeId;
        }

        public void setHolderNodeId(String holderNodeId) {
            this.holderNodeId = holderNodeId;
        }

        public DispatchState getState() {
            return this.state;
        }

        public void setState(DispatchState state) {
            this.state = state;
        }

        public Instant getDispatchedAt() {
            return this.dispatchedAt;
        }

        public void setDispatchedAt(Instant dispatchedAt) {
            this.dispatchedAt = dispatchedAt;
        }

        public Instant getExpiresAt() {
            return this.expiresAt;
        }

        public void setExpiresAt(Instant expiresAt) {
            this.expiresAt = expiresAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ConfirmDispatch that)) return false;
            return Objects.equals(this.attemptId, that.attemptId)
                && Objects.equals(this.holderNodeId, that.holderNodeId)
                && Objects.equals(this.state, that.state)
                && Objects.equals(this.dispatchedAt, that.dispatchedAt)
                && Objects.equals(this.expiresAt, that.expiresAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.attemptId, this.holderNodeId, this.state, this.dispatchedAt, this.expiresAt);
        }

        @Override
        public String toString() {
            return "ConfirmDispatch(" + "attemptId=" + this.attemptId + ", holderNodeId=" + this.holderNodeId + ", state=" + this.state + ", dispatchedAt=" + this.dispatchedAt + ", expiresAt=" + this.expiresAt + ")";
        }
    }

    public static class Reservation {
        private String opId;
        private ReservationKind kind;
        private String targetBindingId;
        /** 仅更新原账号的凭据；确认时不可降级为普通换绑。 */
        private boolean credentialUpdate;
        private String flowId;
        private String serverId;
        private String ownerNodeId;
        private String sessionSecretName;
        private String candidateCredSecretName;
        private String candidateDeviceSecretName;
        private String reusedDeviceSecretName;
        private ConfirmDispatch confirmDispatch;
        private Instant slotDeadline;
        private Instant qrExpiresAt;
        private Instant createdAt;

        public Instant expiresAt() {
            return qrExpiresAt != null && (slotDeadline == null || qrExpiresAt.isBefore(slotDeadline))
                ? qrExpiresAt : slotDeadline;
        }

        public boolean activeAt(Instant now) {
            Instant deadline = expiresAt();
            return deadline != null && now.isBefore(deadline);
        }

        public String getOpId() {
            return this.opId;
        }

        public void setOpId(String opId) {
            this.opId = opId;
        }

        public ReservationKind getKind() {
            return this.kind;
        }

        public void setKind(ReservationKind kind) {
            this.kind = kind;
        }

        public String getTargetBindingId() {
            return this.targetBindingId;
        }

        public void setTargetBindingId(String targetBindingId) {
            this.targetBindingId = targetBindingId;
        }

        public boolean isCredentialUpdate() {
            return this.credentialUpdate;
        }

        public void setCredentialUpdate(boolean credentialUpdate) {
            this.credentialUpdate = credentialUpdate;
        }

        public String getFlowId() {
            return this.flowId;
        }

        public void setFlowId(String flowId) {
            this.flowId = flowId;
        }

        public String getServerId() {
            return this.serverId;
        }

        public void setServerId(String serverId) {
            this.serverId = serverId;
        }

        public String getOwnerNodeId() {
            return this.ownerNodeId;
        }

        public void setOwnerNodeId(String ownerNodeId) {
            this.ownerNodeId = ownerNodeId;
        }

        public String getSessionSecretName() {
            return this.sessionSecretName;
        }

        public void setSessionSecretName(String sessionSecretName) {
            this.sessionSecretName = sessionSecretName;
        }

        public String getCandidateCredSecretName() {
            return this.candidateCredSecretName;
        }

        public void setCandidateCredSecretName(String candidateCredSecretName) {
            this.candidateCredSecretName = candidateCredSecretName;
        }

        public String getCandidateDeviceSecretName() {
            return this.candidateDeviceSecretName;
        }

        public void setCandidateDeviceSecretName(String candidateDeviceSecretName) {
            this.candidateDeviceSecretName = candidateDeviceSecretName;
        }

        public String getReusedDeviceSecretName() {
            return this.reusedDeviceSecretName;
        }

        public void setReusedDeviceSecretName(String reusedDeviceSecretName) {
            this.reusedDeviceSecretName = reusedDeviceSecretName;
        }

        public ConfirmDispatch getConfirmDispatch() {
            return this.confirmDispatch;
        }

        public void setConfirmDispatch(ConfirmDispatch confirmDispatch) {
            this.confirmDispatch = confirmDispatch;
        }

        public Instant getSlotDeadline() {
            return this.slotDeadline;
        }

        public void setSlotDeadline(Instant slotDeadline) {
            this.slotDeadline = slotDeadline;
        }

        public Instant getQrExpiresAt() {
            return this.qrExpiresAt;
        }

        public void setQrExpiresAt(Instant qrExpiresAt) {
            this.qrExpiresAt = qrExpiresAt;
        }

        public Instant getCreatedAt() {
            return this.createdAt;
        }

        public void setCreatedAt(Instant createdAt) {
            this.createdAt = createdAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Reservation that)) return false;
            return Objects.equals(this.opId, that.opId)
                && Objects.equals(this.kind, that.kind)
                && Objects.equals(this.targetBindingId, that.targetBindingId)
                && this.credentialUpdate == that.credentialUpdate
                && Objects.equals(this.flowId, that.flowId)
                && Objects.equals(this.serverId, that.serverId)
                && Objects.equals(this.ownerNodeId, that.ownerNodeId)
                && Objects.equals(this.sessionSecretName, that.sessionSecretName)
                && Objects.equals(this.candidateCredSecretName, that.candidateCredSecretName)
                && Objects.equals(this.candidateDeviceSecretName, that.candidateDeviceSecretName)
                && Objects.equals(this.reusedDeviceSecretName, that.reusedDeviceSecretName)
                && Objects.equals(this.confirmDispatch, that.confirmDispatch)
                && Objects.equals(this.slotDeadline, that.slotDeadline)
                && Objects.equals(this.qrExpiresAt, that.qrExpiresAt)
                && Objects.equals(this.createdAt, that.createdAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.opId, this.kind, this.targetBindingId, this.credentialUpdate, this.flowId, this.serverId, this.ownerNodeId, this.sessionSecretName, this.candidateCredSecretName, this.candidateDeviceSecretName, this.reusedDeviceSecretName, this.confirmDispatch, this.slotDeadline, this.qrExpiresAt, this.createdAt);
        }

        @Override
        public String toString() {
            return "Reservation(" + "opId=" + this.opId + ", kind=" + this.kind + ", targetBindingId=" + this.targetBindingId + ", credentialUpdate=" + this.credentialUpdate + ", flowId=" + this.flowId + ", serverId=" + this.serverId + ", ownerNodeId=" + this.ownerNodeId + ", sessionSecretName=" + this.sessionSecretName + ", candidateCredSecretName=" + this.candidateCredSecretName + ", candidateDeviceSecretName=" + this.candidateDeviceSecretName + ", reusedDeviceSecretName=" + this.reusedDeviceSecretName + ", confirmDispatch=" + this.confirmDispatch + ", slotDeadline=" + this.slotDeadline + ", qrExpiresAt=" + this.qrExpiresAt + ", createdAt=" + this.createdAt + ")";
        }
    }

    public static class RefreshLease {
        private String opId;
        private String attemptId;
        private String holderNodeId;
        private long leaseEpoch;
        private DispatchState state;
        private String candidateCredSecretName;
        /** 派发时的续期语义，旧租约未记录此字段。 */
        private Boolean oneTimeRefreshToken;
        private String idempotencyKey;
        private Instant dispatchedAt;
        private Instant expiresAt;

        public String getOpId() {
            return this.opId;
        }

        public void setOpId(String opId) {
            this.opId = opId;
        }

        public String getAttemptId() {
            return this.attemptId;
        }

        public void setAttemptId(String attemptId) {
            this.attemptId = attemptId;
        }

        public String getHolderNodeId() {
            return this.holderNodeId;
        }

        public void setHolderNodeId(String holderNodeId) {
            this.holderNodeId = holderNodeId;
        }

        public long getLeaseEpoch() {
            return this.leaseEpoch;
        }

        public void setLeaseEpoch(long leaseEpoch) {
            this.leaseEpoch = leaseEpoch;
        }

        public DispatchState getState() {
            return this.state;
        }

        public void setState(DispatchState state) {
            this.state = state;
        }

        public String getCandidateCredSecretName() {
            return this.candidateCredSecretName;
        }

        public void setCandidateCredSecretName(String candidateCredSecretName) {
            this.candidateCredSecretName = candidateCredSecretName;
        }

        public Boolean getOneTimeRefreshToken() {
            return this.oneTimeRefreshToken;
        }

        public void setOneTimeRefreshToken(Boolean oneTimeRefreshToken) {
            this.oneTimeRefreshToken = oneTimeRefreshToken;
        }

        public String getIdempotencyKey() {
            return this.idempotencyKey;
        }

        public void setIdempotencyKey(String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
        }

        public Instant getDispatchedAt() {
            return this.dispatchedAt;
        }

        public void setDispatchedAt(Instant dispatchedAt) {
            this.dispatchedAt = dispatchedAt;
        }

        public Instant getExpiresAt() {
            return this.expiresAt;
        }

        public void setExpiresAt(Instant expiresAt) {
            this.expiresAt = expiresAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof RefreshLease that)) return false;
            return Objects.equals(this.opId, that.opId)
                && Objects.equals(this.attemptId, that.attemptId)
                && Objects.equals(this.holderNodeId, that.holderNodeId)
                && this.leaseEpoch == that.leaseEpoch
                && Objects.equals(this.state, that.state)
                && Objects.equals(this.candidateCredSecretName, that.candidateCredSecretName)
                && Objects.equals(this.oneTimeRefreshToken, that.oneTimeRefreshToken)
                && Objects.equals(this.idempotencyKey, that.idempotencyKey)
                && Objects.equals(this.dispatchedAt, that.dispatchedAt)
                && Objects.equals(this.expiresAt, that.expiresAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.opId, this.attemptId, this.holderNodeId, this.leaseEpoch, this.state, this.candidateCredSecretName, this.oneTimeRefreshToken, this.idempotencyKey, this.dispatchedAt, this.expiresAt);
        }

        @Override
        public String toString() {
            return "RefreshLease(" + "opId=" + this.opId + ", attemptId=" + this.attemptId + ", holderNodeId=" + this.holderNodeId + ", leaseEpoch=" + this.leaseEpoch + ", state=" + this.state + ", candidateCredSecretName=" + this.candidateCredSecretName + ", oneTimeRefreshToken=" + this.oneTimeRefreshToken + ", idempotencyKey=" + this.idempotencyKey + ", dispatchedAt=" + this.dispatchedAt + ", expiresAt=" + this.expiresAt + ")";
        }
    }

    public static class ProfileSummary {
        private String nickname;
        private String avatarUrl;

        public String getNickname() {
            return this.nickname;
        }

        public void setNickname(String nickname) {
            this.nickname = nickname;
        }

        public String getAvatarUrl() {
            return this.avatarUrl;
        }

        public void setAvatarUrl(String avatarUrl) {
            this.avatarUrl = avatarUrl;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ProfileSummary that)) return false;
            return Objects.equals(this.nickname, that.nickname)
                && Objects.equals(this.avatarUrl, that.avatarUrl);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.nickname, this.avatarUrl);
        }

        @Override
        public String toString() {
            return "ProfileSummary(" + "nickname=" + this.nickname + ", avatarUrl=" + this.avatarUrl + ")";
        }
    }

    public static class Binding {
        private String bindingId;
        private String lastCommitOpId;
        private String lastRefreshOpId;
        private String accountId;
        private String serverId;
        private String secretName;
        private String deviceSecretName;
        private long credentialVersion;
        private long authzEpoch;
        private BindingStatus status = BindingStatus.ACTIVE;
        private RefreshLease refreshLease;
        private ProfileSummary profile;
        private String authFlowId;
        private Instant boundAt;
        private Instant refreshedAt;
        private Instant verifiedAt;

        public String getBindingId() {
            return this.bindingId;
        }

        public void setBindingId(String bindingId) {
            this.bindingId = bindingId;
        }

        public String getLastCommitOpId() {
            return this.lastCommitOpId;
        }

        public void setLastCommitOpId(String lastCommitOpId) {
            this.lastCommitOpId = lastCommitOpId;
        }

        public String getLastRefreshOpId() {
            return this.lastRefreshOpId;
        }

        public void setLastRefreshOpId(String lastRefreshOpId) {
            this.lastRefreshOpId = lastRefreshOpId;
        }

        public String getAccountId() {
            return this.accountId;
        }

        public void setAccountId(String accountId) {
            this.accountId = accountId;
        }

        public String getServerId() {
            return this.serverId;
        }

        public void setServerId(String serverId) {
            this.serverId = serverId;
        }

        public String getSecretName() {
            return this.secretName;
        }

        public void setSecretName(String secretName) {
            this.secretName = secretName;
        }

        public String getDeviceSecretName() {
            return this.deviceSecretName;
        }

        public void setDeviceSecretName(String deviceSecretName) {
            this.deviceSecretName = deviceSecretName;
        }

        public long getCredentialVersion() {
            return this.credentialVersion;
        }

        public void setCredentialVersion(long credentialVersion) {
            this.credentialVersion = credentialVersion;
        }

        public long getAuthzEpoch() {
            return this.authzEpoch;
        }

        public void setAuthzEpoch(long authzEpoch) {
            this.authzEpoch = authzEpoch;
        }

        public BindingStatus getStatus() {
            return this.status;
        }

        public void setStatus(BindingStatus status) {
            this.status = status;
        }

        public RefreshLease getRefreshLease() {
            return this.refreshLease;
        }

        public void setRefreshLease(RefreshLease refreshLease) {
            this.refreshLease = refreshLease;
        }

        public ProfileSummary getProfile() {
            return this.profile;
        }

        public void setProfile(ProfileSummary profile) {
            this.profile = profile;
        }

        public String getAuthFlowId() {
            return this.authFlowId;
        }

        public void setAuthFlowId(String authFlowId) {
            this.authFlowId = authFlowId;
        }

        public Instant getBoundAt() {
            return this.boundAt;
        }

        public void setBoundAt(Instant boundAt) {
            this.boundAt = boundAt;
        }

        public Instant getRefreshedAt() {
            return this.refreshedAt;
        }

        public void setRefreshedAt(Instant refreshedAt) {
            this.refreshedAt = refreshedAt;
        }

        public Instant getVerifiedAt() {
            return this.verifiedAt;
        }

        public void setVerifiedAt(Instant verifiedAt) {
            this.verifiedAt = verifiedAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Binding that)) return false;
            return Objects.equals(this.bindingId, that.bindingId)
                && Objects.equals(this.lastCommitOpId, that.lastCommitOpId)
                && Objects.equals(this.lastRefreshOpId, that.lastRefreshOpId)
                && Objects.equals(this.accountId, that.accountId)
                && Objects.equals(this.serverId, that.serverId)
                && Objects.equals(this.secretName, that.secretName)
                && Objects.equals(this.deviceSecretName, that.deviceSecretName)
                && this.credentialVersion == that.credentialVersion
                && this.authzEpoch == that.authzEpoch
                && Objects.equals(this.status, that.status)
                && Objects.equals(this.refreshLease, that.refreshLease)
                && Objects.equals(this.profile, that.profile)
                && Objects.equals(this.authFlowId, that.authFlowId)
                && Objects.equals(this.boundAt, that.boundAt)
                && Objects.equals(this.refreshedAt, that.refreshedAt)
                && Objects.equals(this.verifiedAt, that.verifiedAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.bindingId, this.lastCommitOpId, this.lastRefreshOpId, this.accountId, this.serverId, this.secretName, this.deviceSecretName, this.credentialVersion, this.authzEpoch, this.status, this.refreshLease, this.profile, this.authFlowId, this.boundAt, this.refreshedAt, this.verifiedAt);
        }

        @Override
        public String toString() {
            return "Binding(" + "bindingId=" + this.bindingId + ", lastCommitOpId=" + this.lastCommitOpId + ", lastRefreshOpId=" + this.lastRefreshOpId + ", accountId=" + this.accountId + ", serverId=" + this.serverId + ", secretName=" + this.secretName + ", deviceSecretName=" + this.deviceSecretName + ", credentialVersion=" + this.credentialVersion + ", authzEpoch=" + this.authzEpoch + ", status=" + this.status + ", refreshLease=" + this.refreshLease + ", profile=" + this.profile + ", authFlowId=" + this.authFlowId + ", boundAt=" + this.boundAt + ", refreshedAt=" + this.refreshedAt + ", verifiedAt=" + this.verifiedAt + ")";
        }
    }

    public static class ClaimedRiskToken {
        private String opId;
        private String ownerKey;
        private Instant expiresAt;

        public String getOpId() {
            return this.opId;
        }

        public void setOpId(String opId) {
            this.opId = opId;
        }

        public String getOwnerKey() {
            return this.ownerKey;
        }

        public void setOwnerKey(String ownerKey) {
            this.ownerKey = ownerKey;
        }

        public Instant getExpiresAt() {
            return this.expiresAt;
        }

        public void setExpiresAt(Instant expiresAt) {
            this.expiresAt = expiresAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ClaimedRiskToken that)) return false;
            return Objects.equals(this.opId, that.opId)
                && Objects.equals(this.ownerKey, that.ownerKey)
                && Objects.equals(this.expiresAt, that.expiresAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.opId, this.ownerKey, this.expiresAt);
        }

        @Override
        public String toString() {
            return "ClaimedRiskToken(" + "opId=" + this.opId + ", ownerKey=" + this.ownerKey + ", expiresAt=" + this.expiresAt + ")";
        }
    }

    public static class TerminalOp {
        private String ownerKey;
        private TerminalState state;
        private String bindingId;
        private Instant expiresAt;

        public String getOwnerKey() {
            return this.ownerKey;
        }

        public void setOwnerKey(String ownerKey) {
            this.ownerKey = ownerKey;
        }

        public TerminalState getState() {
            return this.state;
        }

        public void setState(TerminalState state) {
            this.state = state;
        }

        public String getBindingId() {
            return this.bindingId;
        }

        public void setBindingId(String bindingId) {
            this.bindingId = bindingId;
        }

        public Instant getExpiresAt() {
            return this.expiresAt;
        }

        public void setExpiresAt(Instant expiresAt) {
            this.expiresAt = expiresAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TerminalOp that)) return false;
            return Objects.equals(this.ownerKey, that.ownerKey)
                && Objects.equals(this.state, that.state)
                && Objects.equals(this.bindingId, that.bindingId)
                && Objects.equals(this.expiresAt, that.expiresAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.ownerKey, this.state, this.bindingId, this.expiresAt);
        }

        @Override
        public String toString() {
            return "TerminalOp(" + "ownerKey=" + this.ownerKey + ", state=" + this.state + ", bindingId=" + this.bindingId + ", expiresAt=" + this.expiresAt + ")";
        }
    }

    public static class PendingSecretDelete {
        private SecretKind kind;
        private Instant retiredAt;
        private Instant deleteAfter;
        private int attempts;

        public SecretKind getKind() {
            return this.kind;
        }

        public void setKind(SecretKind kind) {
            this.kind = kind;
        }

        public Instant getRetiredAt() {
            return this.retiredAt;
        }

        public void setRetiredAt(Instant retiredAt) {
            this.retiredAt = retiredAt;
        }

        public Instant getDeleteAfter() {
            return this.deleteAfter;
        }

        public void setDeleteAfter(Instant deleteAfter) {
            this.deleteAfter = deleteAfter;
        }

        public int getAttempts() {
            return this.attempts;
        }

        public void setAttempts(int attempts) {
            this.attempts = attempts;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PendingSecretDelete that)) return false;
            return Objects.equals(this.kind, that.kind)
                && Objects.equals(this.retiredAt, that.retiredAt)
                && Objects.equals(this.deleteAfter, that.deleteAfter)
                && this.attempts == that.attempts;
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.kind, this.retiredAt, this.deleteAfter, this.attempts);
        }

        @Override
        public String toString() {
            return "PendingSecretDelete(" + "kind=" + this.kind + ", retiredAt=" + this.retiredAt + ", deleteAfter=" + this.deleteAfter + ", attempts=" + this.attempts + ")";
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
        if (!(o instanceof ProviderAccountPool that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "ProviderAccountPool(" + "spec=" + this.spec + ")";
    }
}
