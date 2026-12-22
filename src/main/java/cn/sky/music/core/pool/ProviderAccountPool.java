package cn.sky.music.core.pool;

import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.security.AudiencePolicy;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import lombok.Data;
import lombok.EqualsAndHashCode;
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
@Data
@EqualsAndHashCode(callSuper = true)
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

    @Data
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
    }

    @Data
    public static class ServerEntry {
        private ServerStatus status = ServerStatus.ACTIVE;
        private Instant createdAt;
        private Instant retiredAt;
    }

    @Data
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
    }

    @Data
    public static class DeniedOwner {
        private Instant deniedAt;
        private String by;
        private String reason;
    }

    @Data
    public static class RetainedDevice {
        private String secretName;
        private Instant retainedAt;
        private Instant expiresAt;
    }

    @Data
    public static class ConfirmDispatch {
        private String attemptId;
        private String holderNodeId;
        private DispatchState state;
        private Instant dispatchedAt;
        private Instant expiresAt;
    }

    @Data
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
    }

    @Data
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
    }

    @Data
    public static class ProfileSummary {
        private String nickname;
        private String avatarUrl;
    }

    @Data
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
    }

    @Data
    public static class ClaimedRiskToken {
        private String opId;
        private String ownerKey;
        private Instant expiresAt;
    }

    @Data
    public static class TerminalOp {
        private String ownerKey;
        private TerminalState state;
        private String bindingId;
        private Instant expiresAt;
    }

    @Data
    public static class PendingSecretDelete {
        private SecretKind kind;
        private Instant retiredAt;
        private Instant deleteAfter;
        private int attempts;
    }
}
