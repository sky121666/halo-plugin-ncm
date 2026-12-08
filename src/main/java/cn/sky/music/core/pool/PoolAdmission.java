package cn.sky.music.core.pool;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 字节与槽位双维度准入控制（数学保证：即便 GC 完全停摆，也能连续强退所有已准入对象而不突破硬上限）。
 * <p>
 * 设 {@code P = pendingSecretDeletes.keySet()}，{@code U = 池内所有活跃/候选 Secret 去重集合 \ P}，
 * {@code O = (bindings ∪ reservations 的 ownerKey) \ deniedOwners}。
 * 任意撤权/解绑/取消/退役操作只把元素从 {@code U} 移入 {@code P}（绝不引入新 Secret 名），
 * 并最多为每个 {@code o ∈ O} 追加 1 条固定长度上界的 {@code DeniedOwner} 记录。
 * 因此只要准入时满足：
 * <ul>
 *   <li>{@code |P| + |U| <= hardDeleteQueueCap}</li>
 *   <li>{@code serializedBytes(spec) + |U| * PER_DELETE_BYTES + |O| * PER_DENY_BYTES + MARGIN <= maxPoolBytes}</li>
 * </ul>
 * 则连续撤完 100% 已准入对象必然全程落在 {@code hardDeleteQueueCap} 与 {@code maxPoolBytes} 以内。
 */
public record PoolAdmission(
    int maxPoolBytes,
    int hardDeleteQueueCap,
    int maxRiskTokens,
    int maxTerminalOps
) {
    public static final int DEFAULT_MAX_POOL_BYTES = 1024 * 1024; // 1 MiB
    public static final int DEFAULT_HARD_DELETE_QUEUE_CAP = 2048;
    public static final int DEFAULT_MAX_RISK_TOKENS = 2000;
    public static final int DEFAULT_MAX_TERMINAL_OPS = 1000;

    /** 单条 PendingSecretDelete JSON 最坏序列化字节上界（实测 ~175B，留足余量）。 */
    public static final int PER_DELETE_ENTRY_BYTES = 240;
    /** 单条 DeniedOwner JSON 最坏序列化字节上界（reason ≤ 80B, by ≤ 64B）。 */
    public static final int PER_DENY_ENTRY_BYTES = 320;
    /** 服务器退役标记与顶层元数据固定余量。 */
    public static final int FIXED_METADATA_MARGIN_BYTES = 4096;

    public static final int MAX_DENY_BY_BYTES = 64;
    public static final int MAX_DENY_REASON_BYTES = 80;

    public static PoolAdmission defaults() {
        return new PoolAdmission(
            DEFAULT_MAX_POOL_BYTES,
            DEFAULT_HARD_DELETE_QUEUE_CAP,
            DEFAULT_MAX_RISK_TOKENS,
            DEFAULT_MAX_TERMINAL_OPS);
    }

    public record Snapshot(
        int serializedBytes,
        int pendingDeletes,
        int activeUniqueSecrets,
        int totalWorstCaseDeleteSlots,
        int reservedRevokeBytes
    ) {
    }

    /** 收集池内全部活跃与候选 Secret 引用（不含 {@code pendingSecretDeletes}）。 */
    public static Set<String> collectAllReferencedSecrets(ProviderAccountPool.Spec spec) {
        Set<String> refs = new LinkedHashSet<>();
        for (var b : spec.getBindings().values()) {
            addNonBlank(refs, b.getSecretName());
            addNonBlank(refs, b.getDeviceSecretName());
            if (b.getRefreshLease() != null) {
                addNonBlank(refs, b.getRefreshLease().getCandidateCredSecretName());
            }
        }
        for (var r : spec.getReservations().values()) {
            addNonBlank(refs, r.getSessionSecretName());
            addNonBlank(refs, r.getCandidateCredSecretName());
            addNonBlank(refs, r.getCandidateDeviceSecretName());
            addNonBlank(refs, r.getReusedDeviceSecretName());
        }
        for (var d : spec.getRetainedDevices().values()) {
            addNonBlank(refs, d.getSecretName());
        }
        for (var s : spec.getShowcaseBindings().values()) {
            addNonBlank(refs, s.getSecretName());
            addNonBlank(refs, s.getPendingSecretName());
        }
        return refs;
    }

    /** 检查某 {@code secretName} 是否仍被池内任意活跃/意图/保留设备/展示项引用。 */
    public static boolean isStillReferenced(ProviderAccountPool.Spec spec, String secretName) {
        if (secretName == null || secretName.isEmpty()) {
            return false;
        }
        return collectAllReferencedSecrets(spec).contains(secretName);
    }

    public Snapshot measure(ProviderAccountPool.Spec spec) {
        Set<String> pending = spec.getPendingSecretDeletes().keySet();
        Set<String> unqueued = collectAllReferencedSecrets(spec);
        unqueued.removeAll(pending);

        Set<String> undeniedOwners = new LinkedHashSet<>();
        undeniedOwners.addAll(spec.getBindings().keySet());
        undeniedOwners.addAll(spec.getReservations().keySet());
        undeniedOwners.removeAll(spec.getDeniedOwners().keySet());

        int bytes = serializedSizeBytes(spec);
        int reservedBytes = unqueued.size() * PER_DELETE_ENTRY_BYTES
            + undeniedOwners.size() * PER_DENY_ENTRY_BYTES
            + FIXED_METADATA_MARGIN_BYTES;
        return new Snapshot(bytes, pending.size(), unqueued.size(), pending.size() + unqueued.size(), reservedBytes);
    }

    /**
     * 对所有增加积压、引用或体积的操作（{@code Reserve}、{@code Refresh}、{@code risk-ack}、
     * {@code reset-device}、{@code Showcase}）执行严格双维准入校验。
     * <p>
     * 撤权类操作（{@code Unbind} / {@code Force-Revoke} / {@code Cancel} / 策略收紧 / 服务器退役 /
     * 关闭 Showcase / GC 销账）<b>豁免</b>此检查。
     */
    public void assertAdmissible(ProviderAccountPool.Spec candidateSpec) {
        trimTerminalOpsToCap(candidateSpec);
        if (candidateSpec.getClaimedRiskTokens().size() > maxRiskTokens) {
            throw new MusicException(MusicErrorCode.POOL_GC_BACKLOG,
                "Claimed risk token table reached hard limit (" + maxRiskTokens + ")");
        }
        Snapshot snap = measure(candidateSpec);
        if (snap.totalWorstCaseDeleteSlots() > hardDeleteQueueCap) {
            throw new MusicException(MusicErrorCode.POOL_GC_BACKLOG,
                "Delete queue capacity exhausted including worst-case revoke reservation ("
                    + snap.totalWorstCaseDeleteSlots() + " > " + hardDeleteQueueCap + ")");
        }
        if (snap.serializedBytes() + snap.reservedRevokeBytes() > maxPoolBytes) {
            throw new MusicException(MusicErrorCode.POOL_GC_BACKLOG,
                "Pool byte ceiling reached including revoke headroom ("
                    + (snap.serializedBytes() + snap.reservedRevokeBytes()) + " > " + maxPoolBytes + ")");
        }
    }

    /** 仅淘汰最老的只读 {@code terminalOps} 回执（绝不提前淘汰未过期的 {@code claimedRiskTokens}）。 */
    public void trimTerminalOpsToCap(ProviderAccountPool.Spec spec) {
        Map<String, ProviderAccountPool.TerminalOp> ops = spec.getTerminalOps();
        while (ops.size() > maxTerminalOps) {
            Iterator<String> it = ops.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
    }

    /** 撤权时若接近物理字节上限，优先回收可丢弃的只读 {@code terminalOps} 回执腾出空间。 */
    public void reclaimTerminalOpsIfTight(ProviderAccountPool.Spec spec) {
        Map<String, ProviderAccountPool.TerminalOp> ops = spec.getTerminalOps();
        while (!ops.isEmpty() && serializedSizeBytes(spec) > maxPoolBytes) {
            Iterator<String> it = ops.keySet().iterator();
            it.next();
            it.remove();
        }
    }

    private static final ObjectMapper MAPPER = JsonMapper.builder()
        .findAndAddModules()
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .build();

    public static int serializedSizeBytes(ProviderAccountPool.Spec spec) {
        try {
            return MAPPER.writeValueAsBytes(spec).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize ProviderAccountPool.Spec", e);
        }
    }

    public static String truncateUtf8(String value, int maxBytes) {
        if (value == null) return null;
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return value;
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    private static void addNonBlank(Set<String> target, String value) {
        if (value != null && !value.isEmpty()) {
            target.add(value);
        }
    }
}
