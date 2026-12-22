package cn.sky.music.core.pool;

import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.pool.ProviderAccountPool.Binding;
import cn.sky.music.core.pool.ProviderAccountPool.BindingStatus;
import cn.sky.music.core.pool.ProviderAccountPool.ClaimedRiskToken;
import cn.sky.music.core.pool.ProviderAccountPool.ConfirmDispatch;
import cn.sky.music.core.pool.ProviderAccountPool.DeniedOwner;
import cn.sky.music.core.pool.ProviderAccountPool.DispatchState;
import cn.sky.music.core.pool.ProviderAccountPool.PendingSecretDelete;
import cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary;
import cn.sky.music.core.pool.ProviderAccountPool.RefreshLease;
import cn.sky.music.core.pool.ProviderAccountPool.Reservation;
import cn.sky.music.core.pool.ProviderAccountPool.ReservationKind;
import cn.sky.music.core.pool.ProviderAccountPool.RetainedDevice;
import cn.sky.music.core.pool.ProviderAccountPool.SecretKind;
import cn.sky.music.core.pool.ProviderAccountPool.ServerEntry;
import cn.sky.music.core.pool.ProviderAccountPool.ServerStatus;
import cn.sky.music.core.pool.ProviderAccountPool.ShowcaseEntry;
import cn.sky.music.core.pool.ProviderAccountPool.Spec;
import cn.sky.music.core.pool.ProviderAccountPool.TerminalOp;
import cn.sky.music.core.pool.ProviderAccountPool.TerminalState;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.AuthCapability;
import cn.sky.music.spi.MusicProvider.AuthFlowKind;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.dao.OptimisticLockingFailureException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * 单对象 {@link ProviderAccountPool} 线性化 CAS 状态机（严格实现 {@code Rev.3.3} 冻结基线）。
 */
public class AccountPoolService {

    public static final Duration DEFAULT_RESERVATION_TTL = Duration.ofMinutes(5);
    public static final Duration DEFAULT_TERMINAL_OP_TTL = Duration.ofMinutes(15);
    public static final Duration DEFAULT_DELETE_GRACE = Duration.ofMinutes(5);
    public static final Duration DEFAULT_SWEEP_MARGIN = Duration.ofMinutes(15);
    public static final Duration DEFAULT_RETAINED_DEVICE_TTL = Duration.ofDays(30);
    private static final int MAX_CAS_RETRIES = 12;

    private final ReactiveExtensionClient client;
    private final V1SecretStore secretStore;
    private final MusicProvider.MusicClock clock;
    private final PoolAdmission admission;
    private final String nodeId;

    public AccountPoolService(
        ReactiveExtensionClient client,
        V1SecretStore secretStore,
        MusicProvider.MusicClock clock,
        PoolAdmission admission,
        String nodeId
    ) {
        this.client = Objects.requireNonNull(client);
        this.secretStore = Objects.requireNonNull(secretStore);
        this.clock = Objects.requireNonNull(clock);
        this.admission = Objects.requireNonNull(admission);
        this.nodeId = Objects.requireNonNull(nodeId);
    }

    /**
     * 从真实、有效、未删除的 Halo {@link User} 派生不可复用 {@code ownerKey}，
     * 防止删除用户后重建同名账号继承历史绑定。
     */
    public static String deriveOwnerKey(User user) {
        if (user == null || user.getMetadata() == null
            || user.getMetadata().getName() == null || user.getMetadata().getName().isEmpty()
            || user.getMetadata().getCreationTimestamp() == null
            || user.getMetadata().getDeletionTimestamp() != null) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "Invalid or deleted Halo user");
        }
        return user.getMetadata().getName() + "#" + user.getMetadata().getCreationTimestamp().toString();
    }

    public static String newSecretName(String kindSlug, String providerId) {
        return "music-v1-" + kindSlug + "-" + providerId + "-" + UUID.randomUUID();
    }

    public Mono<ProviderAccountPool> getOrCreatePool(String providerId) {
        String name = ProviderAccountPool.poolName(providerId);
        return client.fetch(ProviderAccountPool.class, name)
            .switchIfEmpty(Mono.defer(() -> {
                ProviderAccountPool fresh = ProviderAccountPool.createInitial(providerId, UUID.randomUUID().toString());
                return client.create(fresh)
                    .onErrorResume(OptimisticLockingFailureException.class,
                        e -> client.fetch(ProviderAccountPool.class, name))
                    .switchIfEmpty(Mono.defer(() -> client.fetch(ProviderAccountPool.class, name)));
            }));
    }

    public record QuotaSummary(
        String providerId,
        int effectiveMaxBindings,
        int maxAllowedBindings,
        int activeBindings,
        int activeReservations,
        int occupied,
        long poolVersion,
        long policyVersion,
        long authzEpoch,
        boolean enabled,
        AudiencePolicy.Mode bindMode,
        int pendingSecretDeletes,
        int totalWorstCaseDeleteSlots,
        int hardDeleteQueueCap,
        int serializedBytes,
        int reservedRevokeBytes,
        int maxPoolBytes
    ) {
    }

    /**
     * 按单对象待删 Secret 物理硬顶（每条绑定最坏预留 2 个待删槽位）推导的安全名额上界。
     */
    public int maxAllowedBindings() {
        return Math.max(1, admission.hardDeleteQueueCap() / 2);
    }

    public Mono<QuotaSummary> readQuota(String providerId) {
        return getOrCreatePool(providerId).map(pool -> {
            Spec spec = pool.getSpec();
            Instant now = clock.now();
            int activeRes = (int) spec.getReservations().values().stream()
                .filter(r -> r.activeAt(now))
                .count();
            int occupied = countOccupied(spec, now);
            PoolAdmission.Snapshot snap = admission.measure(spec);
            long version = pool.getMetadata().getVersion() == null ? 0L : pool.getMetadata().getVersion();
            return new QuotaSummary(
                providerId,
                spec.getEffectiveMaxBindings(),
                maxAllowedBindings(),
                spec.getBindings().size(),
                activeRes,
                occupied,
                version,
                spec.getPolicyVersion(),
                spec.getAuthzEpoch(),
                spec.isEnabled(),
                spec.getBindMode(),
                snap.pendingDeletes(),
                snap.totalWorstCaseDeleteSlots(),
                admission.hardDeleteQueueCap(),
                snap.serializedBytes(),
                snap.reservedRevokeBytes(),
                admission.maxPoolBytes());
        });
    }

    public record ReserveRequest(
        String providerId,
        String ownerKey,
        AudiencePolicy.CallerRoles caller,
        AudiencePolicy.RoleContains roleContains,
        String flowId,
        String serverId,
        Duration ttl,
        AuthFlowKind flowKind,
        String expectedBindingId
    ) {
        public ReserveRequest(String providerId, String ownerKey, AudiencePolicy.CallerRoles caller,
            AudiencePolicy.RoleContains roleContains, String flowId, String serverId, Duration ttl) {
            this(providerId, ownerKey, caller, roleContains, flowId, serverId, ttl, null, null);
        }
    }

    public record ReserveResult(
        String opId,
        ReservationKind kind,
        String targetBindingId,
        String sessionSecretName,
        String candidateCredSecretName,
        String candidateDeviceSecretName,
        String reusedDeviceSecretName,
        Instant slotDeadline
    ) {
    }

    private record ReservationChange(ReserveResult current, String replacedOpId) {
    }

    /**
     * Step 1（Reserve）：登记预留与全部候选 UUIDv4 Secret 名称。
     * <ul>
     *   <li>本人替换有效 {@code NEW} 预留：净增量 = {@code 0}，<b>继承原 {@code slotDeadline}</b>；</li>
     *   <li>{@code REBIND}：记录 {@code targetBindingId}，净增量 = {@code 0}；</li>
     *   <li>复用设备记录到 {@code reusedDeviceSecretName}（绝不误入待删队列）。</li>
     * </ul>
     */
    public Mono<ReserveResult> reserve(ReserveRequest req) {
        return reserve(req, null);
    }

    public Mono<ReserveResult> reserve(ReserveRequest req, AuthCapability auth) {
        String opId = UUID.randomUUID().toString();
        Duration ttl = req.ttl() == null ? DEFAULT_RESERVATION_TTL : req.ttl();
        return updatePoolWithRetry(req.providerId(), spec -> {
            Instant now = clock.now();
            pruneExpired(spec, now);
            assertBindEligible(spec, req.ownerKey(), req.caller(), req.roleContains(), req.serverId());

            Binding existingBinding = spec.getBindings().get(req.ownerKey());
            Reservation prevRes = spec.getReservations().get(req.ownerKey());
            if (req.flowKind() == AuthFlowKind.COOKIE) {
                if (req.expectedBindingId() != null) {
                    requireUpdateTarget(existingBinding, req.expectedBindingId());
                    if (prevRes != null) {
                        throw new MusicException(MusicErrorCode.CONFLICT, "Another binding is in progress");
                    }
                } else if (existingBinding != null && existingBinding.getStatus() != BindingStatus.REBIND_REQUIRED) {
                    // 未带目标的导入只适用于初次连接或已失效登录，不能抢占有效或恢复中的账号。
                    throw new MusicException(MusicErrorCode.CONFLICT, "Binding changed; refresh before updating Cookie");
                }
            }

            ReservationKind kind = existingBinding != null ? ReservationKind.REBIND : ReservationKind.NEW;
            String targetBindingId = existingBinding != null ? existingBinding.getBindingId() : null;

            // 本人替换有效 NEW 预留或 REBIND 均不增加净占用
            boolean alreadyHoldsSlot = existingBinding != null || prevRes != null;
            if (!alreadyHoldsSlot) {
                int occupied = countOccupied(spec, now);
                if (spec.getEffectiveMaxBindings() > 0 && occupied >= spec.getEffectiveMaxBindings()) {
                    throw new MusicException(MusicErrorCode.QUOTA_EXCEEDED,
                        "Provider binding quota reached (" + occupied + "/" + spec.getEffectiveMaxBindings() + ")");
                }
            }

            // 继承原 NEW 预留截止时间，禁止靠重开二维码无限续占名额
            Instant deadline = (kind == ReservationKind.NEW && prevRes != null)
                ? prevRes.getSlotDeadline()
                : now.plus(ttl);

            if (prevRes != null) {
                retireReservation(spec, req.ownerKey(), prevRes, TerminalState.CANCELED, now);
            }

            String reusedDevice = resolveReusableDevice(spec, req.ownerKey(), existingBinding);
            String candidateDevice = reusedDevice == null ? newSecretName("dev", req.providerId()) : null;

            Reservation next = new Reservation();
            next.setOpId(opId);
            next.setKind(kind);
            next.setTargetBindingId(targetBindingId);
            next.setCredentialUpdate(req.expectedBindingId() != null);
            next.setFlowId(req.flowId());
            next.setServerId(req.serverId());
            next.setOwnerNodeId(nodeId);
            next.setSessionSecretName(newSecretName("sess", req.providerId()));
            next.setCandidateCredSecretName(newSecretName("cred", req.providerId()));
            next.setCandidateDeviceSecretName(candidateDevice);
            next.setReusedDeviceSecretName(reusedDevice);
            next.setSlotDeadline(deadline);
            next.setCreatedAt(now);
            spec.getReservations().put(req.ownerKey(), next);

            admission.assertAdmissible(spec);
            var result = new ReserveResult(
                next.getOpId(),
                next.getKind(),
                next.getTargetBindingId(),
                next.getSessionSecretName(),
                next.getCandidateCredSecretName(),
                next.getCandidateDeviceSecretName(),
                next.getReusedDeviceSecretName(),
                next.getSlotDeadline());
            return new ReservationChange(result, prevRes == null ? null : prevRes.getOpId());
        }).doOnNext(change -> closeLocalAuthSession(auth, change.replacedOpId()))
            .map(ReservationChange::current);
    }

    /** 按当前轮次写入源端实际有效期，保留原占位上限供有效轮次替换时继承。 */
    public Mono<Void> publishQrExpiry(String providerId, String ownerKey, String opId, Instant deadline) {
        return updatePoolWithRetry(providerId, spec -> {
            Reservation res = spec.getReservations().get(ownerKey);
            Instant now = clock.now();
            if (res == null || !opId.equals(res.getOpId()) || !res.activeAt(now) || !now.isBefore(deadline)) {
                throw new MusicException(MusicErrorCode.GONE, "Reservation not found or expired");
            }
            if (deadline.isBefore(res.expiresAt())) {
                res.setQrExpiresAt(deadline);
                admission.assertAdmissible(spec);
            }
            return null;
        }).then();
    }

    /** 发出二维码前重新确认轮次仍有效，挡住已被取消或替换的迟到发码结果。 */
    public Mono<Void> requireActiveReservation(String providerId, String ownerKey, String opId) {
        return client.fetch(ProviderAccountPool.class, ProviderAccountPool.poolName(providerId))
            .filter(pool -> {
                Reservation res = pool.getSpec().getReservations().get(ownerKey);
                return res != null && opId.equals(res.getOpId()) && res.activeAt(clock.now());
            })
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "Reservation not found or expired")))
            .then();
    }

    public record ClaimConfirmRequest(
        String providerId,
        String ownerKey,
        String opId,
        AudiencePolicy.CallerRoles caller,
        AudiencePolicy.RoleContains roleContains,
        String riskIssuerDomain,
        String riskTokenSha256,
        Instant riskTokenExpiresAt,
        Duration dispatchTtl
    ) {
    }

    /**
     * 外调前持久记录 {@code confirmDispatch = DISPATCHED}，并在同一次 CAS 中原子认领一次性风控令牌。
     * 仅 CAS 胜者获得 {@code attemptId} 并允许向上游发送非幂等确认请求。
     */
    public Mono<String> claimConfirmDispatch(ClaimConfirmRequest req) {
        String attemptId = UUID.randomUUID().toString();
        Duration ttl = req.dispatchTtl() == null ? Duration.ofSeconds(45) : req.dispatchTtl();
        return updatePoolWithOutcome(req.providerId(), spec -> {
            Instant now = clock.now();
            pruneExpired(spec, now);
            Reservation res = spec.getReservations().get(req.ownerKey());
            if (res == null || !req.opId().equals(res.getOpId())) {
                return MutateResult.commitAndFail(new MusicException(MusicErrorCode.GONE, "Reservation not found or superseded"));
            }
            if (!res.activeAt(now)) {
                retireReservation(spec, req.ownerKey(), res, TerminalState.EXPIRED, now);
                return MutateResult.commitAndFail(new MusicException(MusicErrorCode.GONE, "Reservation expired"));
            }
            assertBindEligible(spec, req.ownerKey(), req.caller(), req.roleContains(), res.getServerId());

            if (res.isCredentialUpdate()) {
                requireUpdateTarget(spec.getBindings().get(req.ownerKey()), res.getTargetBindingId());
            }
            ConfirmDispatch existing = res.getConfirmDispatch();
            if (existing != null) {
                if (now.isBefore(existing.getExpiresAt())) {
                    throw new MusicException(MusicErrorCode.CONFLICT, "Confirm already dispatched");
                }
                // 过期 DISPATCHED 绝不盲目重发一次性确认；持久化退役后再报错
                retireReservation(spec, req.ownerKey(), res, TerminalState.EXPIRED, now);
                return MutateResult.commitAndFail(new MusicException(MusicErrorCode.CONFLICT,
                    "Previous confirm dispatch outcome unknown; start a fresh login"));
            }

            if (req.riskTokenSha256() != null && !req.riskTokenSha256().isEmpty()) {
                String domain = Objects.requireNonNull(req.riskIssuerDomain(), "riskIssuerDomain required");
                String key = domain + ":" + req.riskTokenSha256();
                if (spec.getClaimedRiskTokens().containsKey(key)) {
                    throw new MusicException(MusicErrorCode.CONFLICT, "One-time risk token already claimed");
                }
                ClaimedRiskToken claimed = new ClaimedRiskToken();
                claimed.setOpId(req.opId());
                claimed.setOwnerKey(req.ownerKey());
                claimed.setExpiresAt(req.riskTokenExpiresAt() != null ? req.riskTokenExpiresAt() : now.plus(DEFAULT_TERMINAL_OP_TTL));
                spec.getClaimedRiskTokens().put(key, claimed);
            }

            ConfirmDispatch dispatch = new ConfirmDispatch();
            dispatch.setAttemptId(attemptId);
            dispatch.setHolderNodeId(nodeId);
            dispatch.setState(DispatchState.DISPATCHED);
            dispatch.setDispatchedAt(now);
            dispatch.setExpiresAt(now.plus(ttl));
            res.setConfirmDispatch(dispatch);

            admission.assertAdmissible(spec);
            return MutateResult.ok(attemptId);
        });
    }

    private static void requireUpdateTarget(Binding current, String expectedBindingId) {
        if (current == null || current.getStatus() != BindingStatus.ACTIVE || current.getRefreshLease() != null
            || !Objects.equals(expectedBindingId, current.getBindingId())) {
            throw new MusicException(MusicErrorCode.CONFLICT, "Binding changed or refresh is in progress");
        }
    }

    /** 写入候选凭据前核对上游账号；在最终提交的每次 CAS 尝试中重新检查当前绑定。 */
    public static void checkCredentialUpdate(Reservation res, Binding current, String accountId) {
        if (!res.isCredentialUpdate()) return;
        requireUpdateTarget(current, res.getTargetBindingId());
        if (accountId == null || accountId.isBlank() || !accountId.equals(current.getAccountId())) {
            throw new MusicException(MusicErrorCode.CONFLICT, "Credential update requires the same account");
        }
    }

    public record CommitRequest(
        String providerId,
        String ownerKey,
        String opId,
        String attemptId,
        String writeKeyId,
        AudiencePolicy.CallerRoles caller,
        AudiencePolicy.RoleContains roleContains,
        String accountId,
        ProfileSummary profile
    ) {
    }

    /**
     * Step 3（Commit）：将已写入的不可变候选 Secret 提升为正式绑定。
     * 注意：调低名额后，有效 {@code NEW} 预留仍可正常转正（有效预留锁定名额）。
     */
    public Mono<Binding> commit(CommitRequest req) {
        String newBindingId = UUID.randomUUID().toString();
        return updatePoolWithRetry(req.providerId(), spec -> {
            Instant now = clock.now();
            pruneExpired(spec, now);

            // 幂等检查（优先查 bindings.lastCommitOpId，不依赖 terminalOps 未淘汰）
            Binding current = spec.getBindings().get(req.ownerKey());
            if (current != null && req.opId().equals(current.getLastCommitOpId())) {
                return current;
            }
            TerminalOp term = spec.getTerminalOps().get(req.opId());
            if (term != null && term.getState() == TerminalState.COMMITTED
                && req.ownerKey().equals(term.getOwnerKey())) {
                if (current != null && Objects.equals(term.getBindingId(), current.getBindingId())) {
                    return current;
                }
                throw new MusicException(MusicErrorCode.CONFLICT,
                    "Operation was committed previously but binding has since changed or been revoked");
            }

            Reservation res = spec.getReservations().get(req.ownerKey());
            if (res == null || !req.opId().equals(res.getOpId())) {
                throw new MusicException(MusicErrorCode.GONE, "Reservation not found or superseded");
            }
            if (!res.activeAt(now)) {
                retireReservation(spec, req.ownerKey(), res, TerminalState.EXPIRED, now);
                throw new MusicException(MusicErrorCode.GONE, "Reservation expired");
            }
            if (req.attemptId() != null) {
                ConfirmDispatch d = res.getConfirmDispatch();
                if (d == null || !req.attemptId().equals(d.getAttemptId())) {
                    throw new MusicException(MusicErrorCode.CONFLICT, "Confirm attemptId mismatch");
                }
            }
            if (req.writeKeyId() != null && spec.getRejectedWriteKeyIds().contains(req.writeKeyId())) {
                throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE,
                    "Candidate secret was encrypted with retired keyId: " + req.writeKeyId());
            }

            assertBindEligible(spec, req.ownerKey(), req.caller(), req.roleContains(), res.getServerId());

            if (res.getKind() == ReservationKind.REBIND) {
                if (current == null || !Objects.equals(res.getTargetBindingId(), current.getBindingId())) {
                    retireReservation(spec, req.ownerKey(), res, TerminalState.REVOKED, now);
                    throw new MusicException(MusicErrorCode.CONFLICT,
                        "REBIND target binding no longer matches current binding");
                }
                checkCredentialUpdate(res, current, req.accountId());
            } else if (current != null) {
                throw new MusicException(MusicErrorCode.CONFLICT, "Owner already has an active binding");
            }

            // 同池线性化检查：禁止与同一 NAS 服务器的 Showcase 展示账号共用同一上游主体
            if (res.getServerId() != null) {
                ShowcaseEntry sc = spec.getShowcaseBindings().get(res.getServerId());
                if (sc != null && sc.isActive() && Objects.equals(sc.getUpstreamSubject(), req.accountId())) {
                    throw new MusicException(MusicErrorCode.CONFLICT,
                        "Account conflicts with active Showcase read-only account on the same server");
                }
            }

            String finalDeviceSecret = res.getReusedDeviceSecretName() != null
                ? res.getReusedDeviceSecretName()
                : res.getCandidateDeviceSecretName();

            spec.getReservations().remove(req.ownerKey());
            // 若设备此前在 retainedDevices，已转由 binding 持有，可清理 retainedDevices
            RetainedDevice retained = spec.getRetainedDevices().get(req.ownerKey());
            if (retained != null && Objects.equals(retained.getSecretName(), finalDeviceSecret)) {
                spec.getRetainedDevices().remove(req.ownerKey());
            }

            long nextAuthzEpoch = spec.getAuthzEpoch() + 1;
            spec.setAuthzEpoch(nextAuthzEpoch);

            Binding created = new Binding();
            created.setBindingId(newBindingId);
            created.setLastCommitOpId(req.opId());
            created.setLastRefreshOpId(null);
            created.setAccountId(req.accountId());
            created.setServerId(res.getServerId());
            created.setSecretName(res.getCandidateCredSecretName());
            created.setDeviceSecretName(finalDeviceSecret);
            created.setCredentialVersion(1L);
            created.setAuthzEpoch(nextAuthzEpoch);
            created.setStatus(BindingStatus.ACTIVE);
            created.setProfile(req.profile());
            created.setAuthFlowId(res.getFlowId());
            created.setBoundAt(now);
            created.setRefreshedAt(now);
            created.setVerifiedAt(now);
            spec.getBindings().put(req.ownerKey(), created);

            // 退役 session Secret 与旧 binding 凭据（按最后引用计数安全处理 deviceSecret）
            Instant deleteAfter = maxInstant(now.plus(DEFAULT_DELETE_GRACE), res.getSlotDeadline().plus(DEFAULT_DELETE_GRACE));
            enqueueDeleteIfUnreferenced(spec, res.getSessionSecretName(), SecretKind.SESSION, now, deleteAfter);
            if (current != null) {
                enqueueDeleteIfUnreferenced(spec, current.getSecretName(), SecretKind.CRED, now, now.plus(DEFAULT_DELETE_GRACE));
                if (current.getRefreshLease() != null) {
                    enqueueDeleteIfUnreferenced(spec, current.getRefreshLease().getCandidateCredSecretName(),
                        SecretKind.CRED, now, maxInstant(now.plus(DEFAULT_DELETE_GRACE), current.getRefreshLease().getExpiresAt().plus(DEFAULT_DELETE_GRACE)));
                }
                enqueueDeleteIfUnreferenced(spec, current.getDeviceSecretName(), SecretKind.DEVICE, now, now.plus(DEFAULT_DELETE_GRACE));
            }
            if (res.getCandidateDeviceSecretName() != null
                && !res.getCandidateDeviceSecretName().equals(finalDeviceSecret)) {
                enqueueDeleteIfUnreferenced(spec, res.getCandidateDeviceSecretName(), SecretKind.DEVICE, now, deleteAfter);
            }

            recordTerminal(spec, req.opId(), req.ownerKey(), TerminalState.COMMITTED, newBindingId, now);
            return created;
        });
    }

    /** 若实时拉取到的昵称或原始头像较当前绑定摘要有更新，则幂等同步回 Pool 中的 {@link ProfileSummary}。 */
    public Mono<Boolean> syncBindingProfile(
        String providerId,
        String ownerKey,
        String expectedBindingId,
        ProfileSummary nextProfile
    ) {
        return updateBindingProfileAndVerify(providerId, ownerKey, expectedBindingId, nextProfile, false, null);
    }

    /** 记录一次上游验证成功，并在摘要变更或达到最小间隔时写入 {@code verifiedAt}。 */
    public Mono<Boolean> recordBindingVerified(
        String providerId,
        String ownerKey,
        String expectedBindingId,
        ProfileSummary nextProfile,
        Duration minVerifyInterval
    ) {
        return updateBindingProfileAndVerify(providerId, ownerKey, expectedBindingId, nextProfile, true, minVerifyInterval);
    }

    private Mono<Boolean> updateBindingProfileAndVerify(
        String providerId,
        String ownerKey,
        String expectedBindingId,
        ProfileSummary nextProfile,
        boolean touchVerifiedAt,
        Duration minVerifyInterval
    ) {
        if (providerId == null || ownerKey == null || expectedBindingId == null) {
            return Mono.just(false);
        }
        String rawNick = nextProfile == null || nextProfile.getNickname() == null ? "" : nextProfile.getNickname().trim();
        String rawAvatar = nextProfile == null || nextProfile.getAvatarUrl() == null ? "" : nextProfile.getAvatarUrl().trim();
        // Never persist ephemeral same-origin media tickets back into storage
        if (rawAvatar.startsWith("/music/v1/media/")) {
            rawAvatar = "";
        }
        if (!touchVerifiedAt && rawNick.isEmpty() && rawAvatar.isEmpty()) {
            return Mono.just(false);
        }
        final String candidateNick = rawNick;
        final String candidateAvatar = rawAvatar;
        return getOrCreatePool(providerId).flatMap(pool -> {
            Binding cur = pool.getSpec().getBindings().get(ownerKey);
            Instant now = clock.now();
            boolean profileDirty = needsProfileSync(cur, expectedBindingId, candidateNick, candidateAvatar);
            boolean verifyDirty = touchVerifiedAt && needsVerifiedTouch(cur, expectedBindingId, now, minVerifyInterval);
            if (!profileDirty && !verifyDirty) {
                return Mono.just(false);
            }
            return updatePoolWithRetry(providerId, spec -> {
                Binding target = spec.getBindings().get(ownerKey);
                Instant writeNow = clock.now();
                boolean changed = false;
                if (needsProfileSync(target, expectedBindingId, candidateNick, candidateAvatar)) {
                    ProfileSummary merged = target.getProfile() != null ? target.getProfile() : new ProfileSummary();
                    String prevNick = merged.getNickname() == null ? "" : merged.getNickname();
                    String prevAvatar = merged.getAvatarUrl() == null ? "" : merged.getAvatarUrl();
                    if (!candidateNick.isEmpty() && !isFallbackNickname(providerId, target.getAccountId(), candidateNick)) {
                        merged.setNickname(candidateNick);
                    } else if (prevNick.isBlank() && !candidateNick.isEmpty()) {
                        merged.setNickname(candidateNick);
                    }
                    if (!candidateAvatar.isEmpty()) {
                        merged.setAvatarUrl(candidateAvatar);
                    }
                    target.setProfile(merged);
                    changed = !Objects.equals(prevNick, merged.getNickname()) || !Objects.equals(prevAvatar, merged.getAvatarUrl());
                }
                if (touchVerifiedAt && needsVerifiedTouch(target, expectedBindingId, writeNow, minVerifyInterval)) {
                    target.setVerifiedAt(writeNow);
                    changed = true;
                }
                return changed;
            });
        });
    }

    private static boolean needsVerifiedTouch(Binding b, String expectedBindingId, Instant now, Duration minInterval) {
        if (b == null || !Objects.equals(expectedBindingId, b.getBindingId()) || b.getStatus() != BindingStatus.ACTIVE) {
            return false;
        }
        if (b.getVerifiedAt() == null || minInterval == null || minInterval.isZero() || minInterval.isNegative()) {
            return true;
        }
        return !now.isBefore(b.getVerifiedAt().plus(minInterval));
    }

    private static boolean needsProfileSync(
        Binding b,
        String expectedBindingId,
        String candidateNick,
        String candidateAvatar
    ) {
        if (b == null || !Objects.equals(expectedBindingId, b.getBindingId())) {
            return false;
        }
        ProfileSummary cur = b.getProfile();
        String curNick = cur == null || cur.getNickname() == null ? "" : cur.getNickname().trim();
        String curAvatar = cur == null || cur.getAvatarUrl() == null ? "" : cur.getAvatarUrl().trim();
        boolean nickChanged = !candidateNick.isEmpty() && !candidateNick.equals(curNick)
            && !isFallbackNickname(b.getAccountId(), candidateNick);
        boolean avatarChanged = !candidateAvatar.isEmpty() && !candidateAvatar.equals(curAvatar);
        return nickChanged || avatarChanged;
    }

    private static boolean isFallbackNickname(String providerId, String accountId, String nick) {
        return isFallbackNickname(accountId, nick);
    }

    private static boolean isFallbackNickname(String accountId, String nick) {
        if (accountId == null || accountId.isBlank() || nick == null || nick.isBlank()) return false;
        return nick.equals("QQ-" + accountId) || nick.equals("KG-" + accountId);
    }

    public enum RecoveryOutcome {
        ALREADY_COMMITTED,
        STILL_PENDING,
        TERMINAL_OTHER,
        SUPERSEDED_OR_UNKNOWN
    }

    /** Step 3 Commit 响应超时/不明时的只读回读判定（不因 {@code terminalOps} 提前淘汰误判）。 */
    public Mono<RecoveryOutcome> inspectCommitOutcome(String providerId, String ownerKey, String opId, String candidateCredSecret) {
        return getOrCreatePool(providerId).map(pool -> {
            Spec spec = pool.getSpec();
            Binding b = spec.getBindings().get(ownerKey);
            if (b != null && (opId.equals(b.getLastCommitOpId())
                || (candidateCredSecret != null && candidateCredSecret.equals(b.getSecretName())))) {
                return RecoveryOutcome.ALREADY_COMMITTED;
            }
            TerminalOp term = spec.getTerminalOps().get(opId);
            if (term != null && ownerKey.equals(term.getOwnerKey())) {
                return term.getState() == TerminalState.COMMITTED
                    ? RecoveryOutcome.ALREADY_COMMITTED
                    : RecoveryOutcome.TERMINAL_OTHER;
            }
            Reservation r = spec.getReservations().get(ownerKey);
            if (r != null && opId.equals(r.getOpId())) {
                return RecoveryOutcome.STILL_PENDING;
            }
            return RecoveryOutcome.SUPERSEDED_OR_UNKNOWN;
        });
    }

    /**
     * Step 3 Refresh 响应超时/不明时的只读回读判定：
     * 按 {@code bindingId + lastRefreshOpId} 识别，即使密钥轮换已重封新 Secret 名且 {@code terminalOps} 已淘汰仍准确命中。
     */
    public Mono<RecoveryOutcome> inspectRefreshOutcome(String providerId, String ownerKey, String expectedBindingId, String opId) {
        return getOrCreatePool(providerId).map(pool -> {
            Spec spec = pool.getSpec();
            Binding b = spec.getBindings().get(ownerKey);
            if (b != null && expectedBindingId.equals(b.getBindingId()) && opId.equals(b.getLastRefreshOpId())) {
                return RecoveryOutcome.ALREADY_COMMITTED;
            }
            TerminalOp term = spec.getTerminalOps().get(opId);
            if (term != null && ownerKey.equals(term.getOwnerKey())) {
                return term.getState() == TerminalState.COMMITTED
                    ? RecoveryOutcome.ALREADY_COMMITTED
                    : RecoveryOutcome.TERMINAL_OTHER;
            }
            if (b != null && expectedBindingId.equals(b.getBindingId())
                && b.getRefreshLease() != null && opId.equals(b.getRefreshLease().getOpId())) {
                return RecoveryOutcome.STILL_PENDING;
            }
            return RecoveryOutcome.SUPERSEDED_OR_UNKNOWN;
        });
    }

    public record RefreshLeaseResult(
        boolean acquired,
        boolean requiresRecoveryOrRebind,
        String opId,
        String attemptId,
        long leaseEpoch,
        String candidateCredSecretName,
        String currentSecretName,
        long credentialVersion,
        String idempotencyKey,
        Instant expiresAt
    ) {
    }

    /**
     * 跨节点续期 Step 1：领取 {@code refreshLease} 并直接标记 {@code DISPATCHED}（仅 CAS 胜者可发外调）。
     * <ul>
     *   <li>若遇已过期的 {@code DISPATCHED} 租约且结果未知：<b>绝不盲目重发一次性续期</b>，
     *       若 {@code supportsUpstreamRecovery == false} 则置 {@code REBIND_REQUIRED}（否则 {@code PENDING_RECOVERY}）；</li>
     *   <li>NAS 源强制核验 {@code servers[serverId].status == ACTIVE}；</li>
     *   <li>受双维准入控制（含 {@code pendingSecretDeletes} 与字节上限）。</li>
     * </ul>
     */
    public Mono<RefreshLeaseResult> claimAndDispatchRefresh(
        String providerId,
        String ownerKey,
        String expectedBindingId,
        Duration leaseTtl,
        boolean oneTimeRefreshToken,
        boolean supportsUpstreamRecovery
    ) {
        return claimAndDispatchRefresh(providerId, ownerKey, expectedBindingId, leaseTtl,
            oneTimeRefreshToken, supportsUpstreamRecovery, null, null, null);
    }

    /** 只允许续期刚被拒绝的那一版绑定，迟到的失败不得消耗新一版的续期机会。 */
    public Mono<RefreshLeaseResult> claimRejectedRefresh(
        String providerId, String ownerKey, Binding rejected,
        AudiencePolicy.CallerRoles caller, AudiencePolicy.RoleContains roleContains
    ) {
        return claimAndDispatchRefresh(providerId, ownerKey, rejected.getBindingId(), null,
            true, false, rejected, caller, roleContains);
    }

    private Mono<RefreshLeaseResult> claimAndDispatchRefresh(
        String providerId, String ownerKey, String expectedBindingId, Duration leaseTtl,
        boolean oneTimeRefreshToken, boolean supportsUpstreamRecovery, Binding rejected,
        AudiencePolicy.CallerRoles caller, AudiencePolicy.RoleContains roleContains
    ) {
        String opId = UUID.randomUUID().toString();
        String attemptId = UUID.randomUUID().toString();
        Duration ttl = leaseTtl == null ? Duration.ofSeconds(45) : leaseTtl;
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            pruneExpired(spec, now);
            Binding b = spec.getBindings().get(ownerKey);
            if (b == null || !expectedBindingId.equals(b.getBindingId())) {
                throw new MusicException(MusicErrorCode.GONE, "Binding no longer active");
            }
            assertServerActiveIfPresent(spec, b.getServerId());
            if (b.getStatus() == BindingStatus.REBIND_REQUIRED) {
                throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "Binding requires rebind");
            }
            if (rejected != null) {
                assertBindEligible(spec, ownerKey, caller, roleContains, b.getServerId());
                if (b.getStatus() != BindingStatus.ACTIVE || !sameVersion(b, rejected)) {
                    throw new MusicException(MusicErrorCode.CONFLICT, "Binding changed during profile check");
                }
            }
            if (b.getStatus() == BindingStatus.PENDING_RECOVERY) {
                throw new MusicException(MusicErrorCode.CONFLICT, "Binding awaits refresh recovery");
            }

            long nextEpoch = 1L;
            RefreshLease old = b.getRefreshLease();
            if (old != null) {
                if (now.isBefore(old.getExpiresAt())) {
                    return new RefreshLeaseResult(false, false, old.getOpId(), old.getAttemptId(),
                        old.getLeaseEpoch(), old.getCandidateCredSecretName(), b.getSecretName(),
                        b.getCredentialVersion(), old.getIdempotencyKey(), old.getExpiresAt());
                }
                nextEpoch = old.getLeaseEpoch() + 1;
                // 旧版 QQ 派发只支持一次性续期，不能由接管方降级为可重试。
                if (expireRefreshLease(spec, ownerKey, b, now, oneTimeRefreshToken || "qq".equals(providerId))) {
                    return new RefreshLeaseResult(false, true, old.getOpId(), old.getAttemptId(),
                        old.getLeaseEpoch(), null, b.getSecretName(), b.getCredentialVersion(),
                        old.getIdempotencyKey(), old.getExpiresAt());
                }
            }

            RefreshLease lease = new RefreshLease();
            lease.setOpId(opId);
            lease.setAttemptId(attemptId);
            lease.setHolderNodeId(nodeId);
            lease.setLeaseEpoch(nextEpoch);
            lease.setState(DispatchState.DISPATCHED);
            lease.setCandidateCredSecretName(newSecretName("cred", providerId));
            lease.setOneTimeRefreshToken(oneTimeRefreshToken);
            lease.setIdempotencyKey(supportsUpstreamRecovery ? opId : null);
            lease.setDispatchedAt(now);
            lease.setExpiresAt(now.plus(ttl));
            b.setRefreshLease(lease);

            admission.assertAdmissible(spec);
            return new RefreshLeaseResult(true, false, opId, attemptId, nextEpoch,
                lease.getCandidateCredSecretName(), b.getSecretName(), b.getCredentialVersion(),
                lease.getIdempotencyKey(), lease.getExpiresAt());
        });
    }

    /** 接管与迟到写回按同一份派发记录退役租约，返回是否必须阻止再次派发。 */
    private boolean expireRefreshLease(Spec spec, String ownerKey, Binding binding, Instant now, boolean legacyOneTime) {
        RefreshLease lease = binding.getRefreshLease();
        binding.setRefreshLease(null);
        enqueueDeleteIfUnreferenced(spec, lease.getCandidateCredSecretName(), SecretKind.CRED,
            now, now.plus(DEFAULT_DELETE_GRACE));

        boolean oneTime = lease.getOneTimeRefreshToken() != null ? lease.getOneTimeRefreshToken() : legacyOneTime;
        if (lease.getState() != DispatchState.DISPATCHED || !oneTime) {
            return false;
        }
        // 仅支持上游恢复的派发会登记幂等键。
        binding.setStatus(lease.getIdempotencyKey() == null ? BindingStatus.REBIND_REQUIRED : BindingStatus.PENDING_RECOVERY);
        recordTerminal(spec, lease.getOpId(), ownerKey, TerminalState.EXPIRED, binding.getBindingId(), now);
        return true;
    }

    /** 明确拒绝且无法续期时保留绑定和摘要，允许本人直接重新连接；仅在首次转为 {@code REBIND_REQUIRED} 时返回 {@code true}。 */
    public Mono<Boolean> requireRebindIfCurrent(String providerId, String ownerKey, Binding rejected) {
        return updatePoolWithRetry(providerId, spec -> {
            Binding current = spec.getBindings().get(ownerKey);
            if (current != null && sameVersion(current, rejected)
                && current.getStatus() == BindingStatus.ACTIVE && current.getRefreshLease() == null) {
                current.setStatus(BindingStatus.REBIND_REQUIRED);
                return true;
            }
            return false;
        });
    }

    private static boolean sameVersion(Binding current, Binding expected) {
        return Objects.equals(current.getBindingId(), expected.getBindingId())
            && current.getCredentialVersion() == expected.getCredentialVersion()
            && current.getAuthzEpoch() == expected.getAuthzEpoch()
            && Objects.equals(current.getSecretName(), expected.getSecretName());
    }

    public record CompleteRefreshRequest(
        String providerId,
        String ownerKey,
        String bindingId,
        String opId,
        String attemptId,
        long leaseEpoch,
        long expectedCredentialVersion,
        String expectedCurrentSecretName,
        String writeKeyId
    ) {
    }

    /**
     * 跨节点续期 Step 3：校验 {@code bindingId + opId + attemptId + leaseEpoch + credentialVersion + currentSecretName}
     * 与 NAS {@code servers[serverId].status == ACTIVE}（退役服务器迟到候选仅入待删队列，绝不写回）。
     * 同写 {@code lastRefreshOpId = opId}。
     */
    public Mono<Binding> completeRefresh(CompleteRefreshRequest req) {
        return updatePoolWithOutcome(req.providerId(), spec -> {
            Instant now = clock.now();
            pruneExpired(spec, now);
            Binding b = spec.getBindings().get(req.ownerKey());
            if (b != null && req.bindingId().equals(b.getBindingId()) && req.opId().equals(b.getLastRefreshOpId())) {
                return MutateResult.ok(b);
            }
            if (b == null || !req.bindingId().equals(b.getBindingId())) {
                throw new MusicException(MusicErrorCode.CONFLICT, "Binding changed or revoked during refresh (ABA blocked)");
            }
            RefreshLease lease = b.getRefreshLease();
            if (lease == null
                || !req.opId().equals(lease.getOpId())
                || !req.attemptId().equals(lease.getAttemptId())
                || lease.getLeaseEpoch() != req.leaseEpoch()
                || b.getCredentialVersion() != req.expectedCredentialVersion()
                || !Objects.equals(b.getSecretName(), req.expectedCurrentSecretName())) {
                throw new MusicException(MusicErrorCode.CONFLICT, "Refresh lease or credential version mismatch");
            }
            // NAS 退役复核：退役后到达的候选凭据持久化入待删队列回收，绝不提升
            if (b.getServerId() != null) {
                ServerEntry srv = spec.getServers().get(b.getServerId());
                if (srv == null || srv.getStatus() != ServerStatus.ACTIVE) {
                    String retiredCandidate = lease.getCandidateCredSecretName();
                    b.setRefreshLease(null);
                    enqueueDeleteIfUnreferenced(spec, retiredCandidate, SecretKind.CRED,
                        now, maxInstant(now.plus(DEFAULT_DELETE_GRACE), lease.getExpiresAt().plus(DEFAULT_DELETE_GRACE)));
                    recordTerminal(spec, req.opId(), req.ownerKey(), TerminalState.REVOKED, b.getBindingId(), now);
                    return MutateResult.commitAndFail(
                        new MusicException(MusicErrorCode.GONE, "NAS server retired; late refresh candidate discarded"));
                }
            }
            if (!now.isBefore(lease.getExpiresAt())) {
                // 旧版仅 QQ 实际派发一次性续期，其他音源保留原有的重试行为。
                expireRefreshLease(spec, req.ownerKey(), b, now, "qq".equals(req.providerId()));
                return MutateResult.commitAndFail(
                    new MusicException(MusicErrorCode.GONE, "Refresh lease expired"));
            }
            if (req.writeKeyId() != null && spec.getRejectedWriteKeyIds().contains(req.writeKeyId())) {
                throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE,
                    "Refresh secret encrypted with retired keyId: " + req.writeKeyId());
            }

            String oldSecret = b.getSecretName();
            String newSecret = lease.getCandidateCredSecretName();
            b.setSecretName(newSecret);
            b.setCredentialVersion(b.getCredentialVersion() + 1);
            b.setLastRefreshOpId(req.opId());
            b.setStatus(BindingStatus.ACTIVE);
            b.setRefreshedAt(now);
            b.setVerifiedAt(now);
            b.setRefreshLease(null);

            enqueueDeleteIfUnreferenced(spec, oldSecret, SecretKind.CRED, now, now.plus(DEFAULT_DELETE_GRACE));
            recordTerminal(spec, req.opId(), req.ownerKey(), TerminalState.COMMITTED, b.getBindingId(), now);
            return MutateResult.ok(b);
        });
    }

    /** 续期失败或上游超时时，按精确 {@code bindingId + opId + attemptId + leaseEpoch} 写回状态；仅首次转为 {@code REBIND_REQUIRED} 时返回 {@code true}。 */
    public Mono<Boolean> markRefreshFailed(
        String providerId,
        String ownerKey,
        String bindingId,
        String opId,
        String attemptId,
        long leaseEpoch,
        BindingStatus nextStatus
    ) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            Binding b = spec.getBindings().get(ownerKey);
            if (b == null || !bindingId.equals(b.getBindingId()) || b.getRefreshLease() == null) {
                return false;
            }
            RefreshLease lease = b.getRefreshLease();
            if (!opId.equals(lease.getOpId()) || !attemptId.equals(lease.getAttemptId())
                || lease.getLeaseEpoch() != leaseEpoch) {
                return false;
            }
            boolean transitionedToRebind = nextStatus == BindingStatus.REBIND_REQUIRED
                && b.getStatus() != BindingStatus.REBIND_REQUIRED;
            String cand = lease.getCandidateCredSecretName();
            b.setRefreshLease(null);
            b.setStatus(nextStatus);
            enqueueDeleteIfUnreferenced(spec, cand, SecretKind.CRED,
                now, maxInstant(now.plus(DEFAULT_DELETE_GRACE), lease.getExpiresAt().plus(DEFAULT_DELETE_GRACE)));
            recordTerminal(spec, opId, ownerKey, TerminalState.EXPIRED, bindingId, now);
            return transitionedToRebind;
        });
    }

    /**
     * 5 步密钥轮换：单纯重封绑定凭据 Secret，<b>严格保留 {@code lastCommitOpId} 与 {@code lastRefreshOpId} 不变</b>。
     */
    public Mono<Void> resealBindingSecret(
        String providerId,
        String ownerKey,
        String expectedBindingId,
        String expectedOldSecretName,
        String newResealedSecretName,
        String newWriteKeyId
    ) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            if (spec.getRejectedWriteKeyIds().contains(newWriteKeyId)) {
                throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE, "Target keyId is retired");
            }
            Binding b = spec.getBindings().get(ownerKey);
            if (b == null || !expectedBindingId.equals(b.getBindingId())
                || !expectedOldSecretName.equals(b.getSecretName())) {
                throw new MusicException(MusicErrorCode.CONFLICT, "Binding secret changed before reseal commit");
            }
            b.setSecretName(newResealedSecretName);
            enqueueDeleteIfUnreferenced(spec, expectedOldSecretName, SecretKind.CRED, now, now.plus(DEFAULT_DELETE_GRACE));
            return null;
        }).then();
    }

    /** 精确按 {@code ownerKey + opId} 取消活动预留（迟到的 {@code Cancel(R1)} 绝不取消 {@code R2}）。 */
    public Mono<Boolean> cancelReservation(String providerId, String ownerKey, String opId) {
        return cancelReservation(providerId, ownerKey, opId, null);
    }

    public Mono<Boolean> cancelReservation(String providerId, String ownerKey, String opId, AuthCapability auth) {
        return cancelMatchingReservation(providerId, ownerKey, opId, auth, TerminalState.CANCELED, (spec, now) -> {});
    }

    /** 普通 UC 解绑：必须携带 {@code expectedBindingId}，防止旧重试删掉后来换绑的新账号。 */
    public Mono<Boolean> unbindSelf(String providerId, String ownerKey, String expectedBindingId, boolean retainDevice) {
        Objects.requireNonNull(expectedBindingId, "expectedBindingId must not be null");
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            Binding b = spec.getBindings().get(ownerKey);
            if (b == null || !expectedBindingId.equals(b.getBindingId())) {
                return false;
            }
            revokeOwnerInternal(spec, ownerKey, b, retainDevice, false, null, null, now);
            admission.reclaimTerminalOpsIfTight(spec);
            return true;
        });
    }

    /**
     * 管理员按不可复用 {@code bindingId} 强退（<b>豁免准入控制</b>）：
     * 单次 CAS 同清 {@code binding + reservation + refreshLease}，{@code deny=true} 同次写入 {@code deniedOwners}。
     */
    public Mono<Boolean> forceRevokeBinding(
        String providerId,
        String bindingId,
        boolean deny,
        String adminActor,
        String reason
    ) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            String matchedOwner = null;
            Binding matched = null;
            for (var entry : spec.getBindings().entrySet()) {
                if (bindingId.equals(entry.getValue().getBindingId())) {
                    matchedOwner = entry.getKey();
                    matched = entry.getValue();
                    break;
                }
            }
            if (matchedOwner == null) {
                return false;
            }
            revokeOwnerInternal(spec, matchedOwner, matched, false, deny, adminActor, reason, now);
            admission.reclaimTerminalOpsIfTight(spec);
            return true;
        });
    }

    /** 管理员取消指定活动预留（可选同时拉黑 {@code ownerKey}）。 */
    public Mono<Boolean> adminCancelReservation(
        String providerId,
        String ownerKey,
        String opId,
        boolean deny,
        String adminActor,
        String reason
    ) {
        return adminCancelReservation(providerId, ownerKey, opId, deny, adminActor, reason, null);
    }

    public Mono<Boolean> adminCancelReservation(
        String providerId, String ownerKey, String opId, boolean deny, String adminActor, String reason, AuthCapability auth
    ) {
        return cancelMatchingReservation(providerId, ownerKey, opId, auth, TerminalState.REVOKED, (spec, now) -> {
            if (deny) {
                putDeniedOwner(spec, ownerKey, adminActor, reason, now);
            }
            spec.setAuthzEpoch(spec.getAuthzEpoch() + 1);
        });
    }

    private enum Cancellation {
        CANCELED, RETIRED, NO_MATCH
    }

    private Mono<Boolean> cancelMatchingReservation(
        String providerId, String ownerKey, String opId, AuthCapability auth, TerminalState state,
        BiConsumer<Spec, Instant> afterRetire
    ) {
        return Mono.defer(() -> client.fetch(ProviderAccountPool.class, ProviderAccountPool.poolName(providerId))
                .flatMap(pool -> {
                    Spec spec = pool.getSpec();
                    Instant now = clock.now();
                    Reservation res = spec.getReservations().get(ownerKey);
                    if (res == null || !opId.equals(res.getOpId())) {
                        TerminalOp terminal = spec.getTerminalOps().get(opId);
                        boolean ownedRetired = terminal != null && ownerKey.equals(terminal.getOwnerKey())
                            && terminal.getState() != TerminalState.COMMITTED && terminal.getExpiresAt() != null
                            && now.isBefore(terminal.getExpiresAt());
                        return Mono.just(ownedRetired ? Cancellation.RETIRED : Cancellation.NO_MATCH);
                    }
                    retireReservation(spec, ownerKey, res, state, now);
                    afterRetire.accept(spec, now);
                    admission.reclaimTerminalOpsIfTight(spec);
                    return client.update(pool).thenReturn(Cancellation.CANCELED);
                }))
            .retryWhen(poolRetry())
            .defaultIfEmpty(Cancellation.NO_MATCH)
            .doOnNext(result -> {
                // 已退役的同一轮次允许再次释放本地句柄（上次可能由另一副本处理）。
                if (result != Cancellation.NO_MATCH) closeLocalAuthSession(auth, opId);
            })
            .map(result -> result == Cancellation.CANCELED);
    }

    /** 轮次已经由本节点发起或由权威池授权退役。关闭失败由本地过期清理兜底。 */
    public static void closeLocalAuthSession(AuthCapability auth, String opId) {
        if (auth == null || opId == null) return;
        try {
            auth.cancelAuth(opId);
        } catch (RuntimeException ignored) {
            // 连接释放是尽力而为，已提交的池状态仍是权威结果。
        }
    }

    public Mono<Boolean> removeDenylist(String providerId, String ownerKey) {
        return updatePoolWithRetry(providerId, spec -> spec.getDeniedOwners().remove(ownerKey) != null);
    }

    /** 显式重置保留设备指纹（仅当最后一个权威引用移除后入待删队列）。 */
    public Mono<Boolean> clearRetainedDevice(String providerId, String ownerKey) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            RetainedDevice d = spec.getRetainedDevices().remove(ownerKey);
            if (d == null) return false;
            enqueueDeleteIfUnreferenced(spec, d.getSecretName(), SecretKind.DEVICE, now, now.plus(DEFAULT_DELETE_GRACE));
            return true;
        });
    }

    public record PolicyUpdate(
        boolean enabled,
        AudiencePolicy.Mode publicReadMode,
        Set<String> publicReadRoles,
        AudiencePolicy.Mode bindMode,
        Set<String> bindRoles,
        ProviderAccountPool.LibraryWriteMode libraryWriteMode,
        Boolean cloudPlaybackEnabled,
        Long expectedPoolVersion
    ) {
        public PolicyUpdate(boolean enabled, AudiencePolicy.Mode publicReadMode, Set<String> publicReadRoles,
            AudiencePolicy.Mode bindMode, Set<String> bindRoles, ProviderAccountPool.LibraryWriteMode libraryWriteMode,
            Long expectedPoolVersion) {
            this(enabled, publicReadMode, publicReadRoles, bindMode, bindRoles, libraryWriteMode, null, expectedPoolVersion);
        }
    }

    public Mono<ProviderAccountPool> updatePolicy(String providerId, PolicyUpdate req) {
        if (req.bindMode() == AudiencePolicy.Mode.ALL) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "bindMode cannot be ALL; anonymous guests cannot bind personal accounts"));
        }
        return changePolicy(providerId, req.expectedPoolVersion(), spec -> {
            spec.setEnabled(req.enabled());
            spec.setPublicReadMode(req.publicReadMode());
            spec.setPublicReadRoles(req.publicReadRoles() == null ? Set.of() : Set.copyOf(req.publicReadRoles()));
            spec.setBindMode(req.bindMode());
            spec.setBindRoles(req.bindRoles() == null ? Set.of() : Set.copyOf(req.bindRoles()));
            spec.setLibraryWriteMode(req.libraryWriteMode());
            if (req.cloudPlaybackEnabled() != null) {
                spec.setCloudPlaybackEnabled(req.cloudPlaybackEnabled());
            }
        });
    }

    public Mono<ProviderAccountPool> updateCloudPlayback(String providerId, boolean enabled, long expectedPoolVersion) {
        return changePolicy(providerId, expectedPoolVersion, spec -> spec.setCloudPlaybackEnabled(enabled));
    }

    private Mono<ProviderAccountPool> changePolicy(
        String providerId, Long expectedPoolVersion, Consumer<Spec> change
    ) {
        return updatePoolSingleCasOrRetry(providerId, expectedPoolVersion, spec -> {
            change.accept(spec);
            spec.setPolicyVersion(spec.getPolicyVersion() + 1);
            spec.setAuthzEpoch(spec.getAuthzEpoch() + 1);
            return null;
        });
    }

    public Mono<QuotaSummary> updateQuota(String providerId, int newMaxBindings, long expectedPoolVersion) {
        int cap = maxAllowedBindings();
        if (newMaxBindings < 0 || newMaxBindings > cap) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "maxBindings must be between 0 and " + cap + " (hard delete queue cap=" + admission.hardDeleteQueueCap() + ")"));
        }
        return updatePoolSingleCasOrRetry(providerId, expectedPoolVersion, spec -> {
            spec.setEffectiveMaxBindings(newMaxBindings);
            return null;
        }).then(readQuota(providerId));
    }

    public Mono<Void> addRejectedWriteKeyId(String providerId, String retiredKeyId) {
        return updatePoolWithRetry(providerId, spec -> {
            spec.getRejectedWriteKeyIds().add(retiredKeyId);
            return null;
        }).then();
    }

    public Mono<Void> registerServer(String providerId, String serverId) {
        return updatePoolWithRetry(providerId, spec -> {
            if (spec.getServers().containsKey(serverId)) {
                throw new MusicException(MusicErrorCode.CONFLICT, "Server ID already exists or was retired (immutable)");
            }
            ServerEntry entry = new ServerEntry();
            entry.setStatus(ServerStatus.ACTIVE);
            entry.setCreatedAt(clock.now());
            spec.getServers().put(serverId, entry);
            return null;
        }).then();
    }

    /**
     * NAS 退役第一步：单次 Pool CAS 标记 {@code RETIRED} 并推进 {@code authzEpoch}（瞬时阻断全量请求与在途续期）。
     * 第二步由 {@link #drainRetiredServerBatch} 分批异步清理关联绑定/预留/Showcase。
     */
    public Mono<Void> retireServer(String providerId, String serverId) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            ServerEntry entry = spec.getServers().get(serverId);
            if (entry == null) {
                throw new MusicException(MusicErrorCode.NOT_FOUND, "Unknown serverId: " + serverId);
            }
            if (entry.getStatus() != ServerStatus.RETIRED) {
                entry.setStatus(ServerStatus.RETIRED);
                entry.setRetiredAt(now);
            }
            ShowcaseEntry sc = spec.getShowcaseBindings().get(serverId);
            if (sc != null && sc.isActive()) {
                sc.setActive(false);
                sc.setShowcaseEpoch(sc.getShowcaseEpoch() + 1);
                sc.setUpdatedAt(now);
            }
            spec.setAuthzEpoch(spec.getAuthzEpoch() + 1);
            return null;
        }).then();
    }

    /** NAS 退役第二步：分批撤销已退役服务器的绑定、预留与 Showcase，返回本次清理条数。 */
    public Mono<Integer> drainRetiredServerBatch(String providerId, String serverId, int batchSize) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            ServerEntry entry = spec.getServers().get(serverId);
            if (entry == null || entry.getStatus() != ServerStatus.RETIRED) {
                return 0;
            }
            int drained = 0;
            List<String> targetOwners = new ArrayList<>();
            for (var e : spec.getBindings().entrySet()) {
                if (serverId.equals(e.getValue().getServerId())) {
                    targetOwners.add(e.getKey());
                    if (targetOwners.size() >= batchSize) break;
                }
            }
            for (String owner : targetOwners) {
                Binding b = spec.getBindings().get(owner);
                if (b != null) {
                    revokeOwnerInternal(spec, owner, b, false, false, null, null, now);
                    drained++;
                }
            }
            List<String> resOwners = new ArrayList<>();
            for (var e : spec.getReservations().entrySet()) {
                if (serverId.equals(e.getValue().getServerId())) {
                    resOwners.add(e.getKey());
                    if (drained + resOwners.size() >= batchSize) break;
                }
            }
            for (String owner : resOwners) {
                Reservation r = spec.getReservations().get(owner);
                if (r != null) {
                    retireReservation(spec, owner, r, TerminalState.REVOKED, now);
                    drained++;
                }
            }
            ShowcaseEntry sc = spec.getShowcaseBindings().get(serverId);
            if (sc != null && (sc.getSecretName() != null || sc.getPendingSecretName() != null)) {
                String old = sc.getSecretName();
                String pend = sc.getPendingSecretName();
                sc.setActive(false);
                sc.setSecretName(null);
                sc.setPendingSecretName(null);
                sc.setPendingOpId(null);
                enqueueDeleteIfUnreferenced(spec, old, SecretKind.SHOWCASE, now, now.plus(DEFAULT_DELETE_GRACE));
                enqueueDeleteIfUnreferenced(spec, pend, SecretKind.SHOWCASE, now, now.plus(DEFAULT_DELETE_GRACE));
                drained++;
            }
            admission.reclaimTerminalOpsIfTight(spec);
            return drained;
        });
    }

    /** Showcase 意图先行 Step 1：登记 {@code pendingSecretName}。 */
    public Mono<String> prepareShowcaseSecret(String providerId, String serverId, String opId) {
        String candidate = newSecretName("showcase", providerId);
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            assertServerActiveIfPresent(spec, serverId);
            ShowcaseEntry sc = spec.getShowcaseBindings().computeIfAbsent(serverId, k -> {
                ShowcaseEntry fresh = new ShowcaseEntry();
                fresh.setShowcaseId(UUID.randomUUID().toString());
                return fresh;
            });
            String prevPending = sc.getPendingSecretName();
            sc.setPendingOpId(opId);
            sc.setPendingSecretName(candidate);
            sc.setUpdatedAt(now);
            enqueueDeleteIfUnreferenced(spec, prevPending, SecretKind.SHOWCASE,
                now, now.plus(DEFAULT_DELETE_GRACE));
            admission.assertAdmissible(spec);
            return candidate;
        });
    }

    /** Showcase 意图先行 Step 3：同池互斥校验后提升展示凭据。 */
    public Mono<ShowcaseEntry> commitShowcase(
        String providerId,
        String serverId,
        String opId,
        String upstreamSubject,
        String writeKeyId
    ) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            assertServerActiveIfPresent(spec, serverId);
            if (writeKeyId != null && spec.getRejectedWriteKeyIds().contains(writeKeyId)) {
                throw new MusicException(MusicErrorCode.SECRET_KEY_UNAVAILABLE, "Showcase secret uses retired keyId");
            }
            // 同池线性化互斥：禁止与任何活跃个人绑定共用同一上游主体
            for (Binding b : spec.getBindings().values()) {
                if (serverId.equals(b.getServerId()) && Objects.equals(upstreamSubject, b.getAccountId())) {
                    throw new MusicException(MusicErrorCode.CONFLICT,
                        "Showcase account conflicts with an active personal binding on the same server");
                }
            }
            ShowcaseEntry sc = spec.getShowcaseBindings().get(serverId);
            if (sc == null || !opId.equals(sc.getPendingOpId()) || sc.getPendingSecretName() == null) {
                throw new MusicException(MusicErrorCode.CONFLICT, "Showcase prepare intent missing or superseded");
            }
            String oldSecret = sc.getSecretName();
            sc.setSecretName(sc.getPendingSecretName());
            sc.setPendingSecretName(null);
            sc.setPendingOpId(null);
            sc.setUpstreamSubject(upstreamSubject);
            sc.setActive(true);
            sc.setShowcaseEpoch(sc.getShowcaseEpoch() + 1);
            sc.setUpdatedAt(now);
            enqueueDeleteIfUnreferenced(spec, oldSecret, SecretKind.SHOWCASE, now, now.plus(DEFAULT_DELETE_GRACE));
            return sc;
        });
    }

    public Mono<Void> disableShowcase(String providerId, String serverId) {
        return updatePoolWithRetry(providerId, spec -> {
            Instant now = clock.now();
            ShowcaseEntry sc = spec.getShowcaseBindings().get(serverId);
            if (sc == null) return null;
            String old = sc.getSecretName();
            String pend = sc.getPendingSecretName();
            sc.setActive(false);
            sc.setSecretName(null);
            sc.setPendingSecretName(null);
            sc.setPendingOpId(null);
            sc.setShowcaseEpoch(sc.getShowcaseEpoch() + 1);
            sc.setUpdatedAt(now);
            enqueueDeleteIfUnreferenced(spec, old, SecretKind.SHOWCASE, now, now.plus(DEFAULT_DELETE_GRACE));
            enqueueDeleteIfUnreferenced(spec, pend, SecretKind.SHOWCASE, now, now.plus(DEFAULT_DELETE_GRACE));
            spec.setAuthzEpoch(spec.getAuthzEpoch() + 1);
            admission.reclaimTerminalOpsIfTight(spec);
            return null;
        }).then();
    }

    /**
     * 常规 GC：仅删除 {@code pendingSecretDeletes} 中到期项，适配 Halo {@code delete()} 软删除语义，
     * 仅在后续 {@code fetch()} 确认对象彻底消失后才 CAS 销账。
     */
    public Mono<Integer> drainPendingSecretDeletes(String providerId) {
        Instant now = clock.now();
        return getOrCreatePool(providerId).flatMap(pool -> {
            List<String> due = new ArrayList<>();
            for (var e : pool.getSpec().getPendingSecretDeletes().entrySet()) {
                if (e.getValue().getDeleteAfter() == null || !now.isBefore(e.getValue().getDeleteAfter())) {
                    due.add(e.getKey());
                }
            }
            if (due.isEmpty()) {
                return Mono.just(0);
            }
            return Flux.fromIterable(due)
                .concatMap(name -> secretStore.deleteAndConfirmGone(name)
                    .map(gone -> Map.entry(name, gone))
                    .onErrorReturn(Map.entry(name, false)))
                .collectList()
                .flatMap(results -> updatePoolWithRetry(providerId, spec -> {
                    int removed = 0;
                    for (var r : results) {
                        PendingSecretDelete item = spec.getPendingSecretDeletes().get(r.getKey());
                        if (item == null) continue;
                        if (r.getValue()) {
                            spec.getPendingSecretDeletes().remove(r.getKey());
                            removed++;
                        } else {
                            item.setAttempts(item.getAttempts() + 1);
                        }
                    }
                    return removed;
                }));
        });
    }

    /**
     * 低频延迟创建兜底扫描（免疫快照倒挂与时钟偏移）：
     * <b>严格先枚举 Secret 列表，再按名读取一次最新权威 Pool 单一快照</b>；
     * 若 Secret 仍在已过期操作中则先 CAS 退役进待删队列；仅对已完全不在任何引用中的过期 Secret 执行删除。
     */
    public Mono<Integer> sweepStaleEphemeralSecrets(String providerId) {
        Instant now = clock.now();
        return secretStore.listEphemeralV1(providerId)
            .filter(s -> isPastSweepThreshold(s, now))
            .map(s -> s.getMetadata().getName())
            .collectList()
            .flatMap(candidates -> {
                if (candidates.isEmpty()) {
                    return Mono.just(0);
                }
                // 先 CAS 惰性退役 Pool 中已过期的 reservation/retainedDevice，再以权威快照核对
                return updatePoolWithRetry(providerId, spec -> {
                    pruneExpired(spec, clock.now());
                    Set<String> allRefs = PoolAdmission.collectAllReferencedSecrets(spec);
                    allRefs.addAll(spec.getPendingSecretDeletes().keySet());
                    return allRefs;
                }).flatMap(referenced -> Flux.fromIterable(candidates)
                    .filter(name -> !referenced.contains(name))
                    .concatMap(name -> secretStore.deleteAndConfirmGone(name)
                        .map(gone -> gone ? 1 : 0)
                        .onErrorReturn(0))
                    .reduce(0, Integer::sum));
            });
    }

    private static boolean isPastSweepThreshold(Secret s, Instant now) {
        if (s.getMetadata() == null || s.getMetadata().getAnnotations() == null) {
            return false;
        }
        String raw = s.getMetadata().getAnnotations().get(GenerationLabels.ANNOTATION_HARD_DEADLINE);
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        try {
            Instant deadline = Instant.parse(raw);
            return now.isAfter(deadline.plus(DEFAULT_SWEEP_MARGIN));
        } catch (Exception e) {
            return false;
        }
    }

    private void revokeOwnerInternal(
        Spec spec,
        String ownerKey,
        Binding binding,
        boolean retainDevice,
        boolean deny,
        String adminActor,
        String reason,
        Instant now
    ) {
        spec.getBindings().remove(ownerKey);
        Reservation activeRes = spec.getReservations().get(ownerKey);
        if (activeRes != null) {
            retireReservation(spec, ownerKey, activeRes, TerminalState.REVOKED, now);
        }
        if (retainDevice && binding.getDeviceSecretName() != null && !binding.getDeviceSecretName().isEmpty()) {
            RetainedDevice rd = new RetainedDevice();
            rd.setSecretName(binding.getDeviceSecretName());
            rd.setRetainedAt(now);
            rd.setExpiresAt(now.plus(DEFAULT_RETAINED_DEVICE_TTL));
            RetainedDevice oldRetained = spec.getRetainedDevices().put(ownerKey, rd);
            if (oldRetained != null && !Objects.equals(oldRetained.getSecretName(), binding.getDeviceSecretName())) {
                enqueueDeleteIfUnreferenced(spec, oldRetained.getSecretName(), SecretKind.DEVICE, now, now.plus(DEFAULT_DELETE_GRACE));
            }
        } else {
            RetainedDevice oldRetained = spec.getRetainedDevices().remove(ownerKey);
            if (oldRetained != null) {
                enqueueDeleteIfUnreferenced(spec, oldRetained.getSecretName(), SecretKind.DEVICE, now, now.plus(DEFAULT_DELETE_GRACE));
            }
        }
        enqueueDeleteIfUnreferenced(spec, binding.getSecretName(), SecretKind.CRED, now, now.plus(DEFAULT_DELETE_GRACE));
        if (binding.getRefreshLease() != null) {
            RefreshLease rl = binding.getRefreshLease();
            enqueueDeleteIfUnreferenced(spec, rl.getCandidateCredSecretName(), SecretKind.CRED,
                now, maxInstant(now.plus(DEFAULT_DELETE_GRACE), rl.getExpiresAt().plus(DEFAULT_DELETE_GRACE)));
        }
        enqueueDeleteIfUnreferenced(spec, binding.getDeviceSecretName(), SecretKind.DEVICE, now, now.plus(DEFAULT_DELETE_GRACE));

        if (deny) {
            putDeniedOwner(spec, ownerKey, adminActor, reason, now);
        }
        spec.setAuthzEpoch(spec.getAuthzEpoch() + 1);
    }

    private void retireReservation(Spec spec, String ownerKey, Reservation res, TerminalState state, Instant now) {
        spec.getReservations().remove(ownerKey);
        Instant deleteAfter = maxInstant(now.plus(DEFAULT_DELETE_GRACE),
            res.getSlotDeadline() == null ? now.plus(DEFAULT_DELETE_GRACE) : res.getSlotDeadline().plus(DEFAULT_DELETE_GRACE));
        enqueueDeleteIfUnreferenced(spec, res.getSessionSecretName(), SecretKind.SESSION, now, deleteAfter);
        enqueueDeleteIfUnreferenced(spec, res.getCandidateCredSecretName(), SecretKind.CRED, now, deleteAfter);
        enqueueDeleteIfUnreferenced(spec, res.getCandidateDeviceSecretName(), SecretKind.DEVICE, now, deleteAfter);
        // reusedDeviceSecretName 仅在最后一个权威引用消失后入待删（如既不在 binding 也不在 retainedDevices）
        enqueueDeleteIfUnreferenced(spec, res.getReusedDeviceSecretName(), SecretKind.DEVICE, now, deleteAfter);
        recordTerminal(spec, res.getOpId(), ownerKey, state, null, now);
    }

    private void pruneExpired(Spec spec, Instant now) {
        List<Map.Entry<String, Reservation>> expiredRes = new ArrayList<>();
        for (var e : spec.getReservations().entrySet()) {
            if (!e.getValue().activeAt(now)) {
                expiredRes.add(e);
            }
        }
        for (var e : expiredRes) {
            retireReservation(spec, e.getKey(), e.getValue(), TerminalState.EXPIRED, now);
        }

        Iterator<Map.Entry<String, RetainedDevice>> devIt = spec.getRetainedDevices().entrySet().iterator();
        List<String> expiredDevices = new ArrayList<>();
        while (devIt.hasNext()) {
            var e = devIt.next();
            if (e.getValue().getExpiresAt() != null && !now.isBefore(e.getValue().getExpiresAt())) {
                expiredDevices.add(e.getValue().getSecretName());
                devIt.remove();
            }
        }
        for (String sec : expiredDevices) {
            enqueueDeleteIfUnreferenced(spec, sec, SecretKind.DEVICE, now, now.plus(DEFAULT_DELETE_GRACE));
        }

        spec.getClaimedRiskTokens().entrySet()
            .removeIf(e -> e.getValue().getExpiresAt() != null && !now.isBefore(e.getValue().getExpiresAt()));
        spec.getTerminalOps().entrySet()
            .removeIf(e -> e.getValue().getExpiresAt() != null && !now.isBefore(e.getValue().getExpiresAt()));
    }

    private static void enqueueDeleteIfUnreferenced(
        Spec spec,
        String secretName,
        SecretKind kind,
        Instant now,
        Instant deleteAfter
    ) {
        if (secretName == null || secretName.isEmpty()) {
            return;
        }
        if (PoolAdmission.isStillReferenced(spec, secretName)) {
            return;
        }
        spec.getPendingSecretDeletes().computeIfAbsent(secretName, k -> {
            PendingSecretDelete d = new PendingSecretDelete();
            d.setKind(kind);
            d.setRetiredAt(now);
            d.setDeleteAfter(deleteAfter);
            d.setAttempts(0);
            return d;
        });
    }

    private void recordTerminal(Spec spec, String opId, String ownerKey, TerminalState state, String bindingId, Instant now) {
        TerminalOp op = new TerminalOp();
        op.setOwnerKey(ownerKey);
        op.setState(state);
        op.setBindingId(bindingId);
        op.setExpiresAt(now.plus(DEFAULT_TERMINAL_OP_TTL));
        spec.getTerminalOps().put(opId, op);
        admission.trimTerminalOpsToCap(spec);
    }

    private static void putDeniedOwner(Spec spec, String ownerKey, String by, String reason, Instant now) {
        DeniedOwner d = new DeniedOwner();
        d.setDeniedAt(now);
        d.setBy(PoolAdmission.truncateUtf8(by == null ? "admin" : by, PoolAdmission.MAX_DENY_BY_BYTES));
        d.setReason(PoolAdmission.truncateUtf8(reason, PoolAdmission.MAX_DENY_REASON_BYTES));
        spec.getDeniedOwners().put(ownerKey, d);
    }

    private static String resolveReusableDevice(Spec spec, String ownerKey, Binding existingBinding) {
        if (existingBinding != null && existingBinding.getDeviceSecretName() != null
            && !existingBinding.getDeviceSecretName().isEmpty()) {
            return existingBinding.getDeviceSecretName();
        }
        RetainedDevice retained = spec.getRetainedDevices().get(ownerKey);
        return retained != null ? retained.getSecretName() : null;
    }

    private static void assertBindEligible(
        Spec spec,
        String ownerKey,
        AudiencePolicy.CallerRoles caller,
        AudiencePolicy.RoleContains roleContains,
        String serverId
    ) {
        if (!AudiencePolicy.matches(spec.toBindRule(), AudiencePolicy.RuleAction.BIND, caller, roleContains)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Binding not permitted by provider policy");
        }
        if (spec.getDeniedOwners().containsKey(ownerKey)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "User is denied from binding this provider");
        }
        assertServerActiveIfPresent(spec, serverId);
    }

    private static void assertServerActiveIfPresent(Spec spec, String serverId) {
        if (serverId == null) return;
        ServerEntry srv = spec.getServers().get(serverId);
        if (srv == null || srv.getStatus() != ServerStatus.ACTIVE) {
            throw new MusicException(MusicErrorCode.GONE, "NAS server is not active or has been retired");
        }
    }

    static int countOccupied(Spec spec, Instant now) {
        int count = spec.getBindings().size();
        for (var e : spec.getReservations().entrySet()) {
            if (!spec.getBindings().containsKey(e.getKey()) && e.getValue().activeAt(now)) {
                count++;
            }
        }
        return count;
    }

    private static Instant maxInstant(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private record MutateResult<T>(T value, MusicException errorAfterCommit) {
        static <T> MutateResult<T> ok(T v) {
            return new MutateResult<>(v, null);
        }

        static <T> MutateResult<T> commitAndFail(MusicException err) {
            return new MutateResult<>(null, err);
        }
    }

    private <T> Mono<T> updatePoolWithOutcome(String providerId, Function<Spec, MutateResult<T>> mutator) {
        return Mono.defer(() -> getOrCreatePool(providerId)
                .flatMap(pool -> {
                    final MutateResult<T> res = mutator.apply(pool.getSpec());
                    return client.update(pool).then(Mono.defer(() -> {
                        if (res.errorAfterCommit() != null) {
                            return Mono.error(res.errorAfterCommit());
                        }
                        return Mono.justOrEmpty(res.value());
                    }));
                }))
            .retryWhen(poolRetry());
    }

    private static Retry poolRetry() {
        return Retry.max(MAX_CAS_RETRIES)
            .filter(OptimisticLockingFailureException.class::isInstance)
            .onRetryExhaustedThrow((s, sig) ->
                new MusicException(MusicErrorCode.CONFLICT, "Concurrent pool update conflict; please retry", sig.failure()));
    }

    private <T> Mono<T> updatePoolWithRetry(String providerId, Function<Spec, T> mutator) {
        return updatePoolWithOutcome(providerId, spec -> MutateResult.ok(mutator.apply(spec)));
    }

    private Mono<ProviderAccountPool> updatePoolSingleCasOrRetry(
        String providerId,
        Long expectedPoolVersion,
        Function<Spec, Void> mutator
    ) {
        if (expectedPoolVersion == null) {
            return updatePoolWithRetry(providerId, mutator).then(getOrCreatePool(providerId));
        }
        return getOrCreatePool(providerId).flatMap(pool -> {
            long actual = pool.getMetadata().getVersion() == null ? 0L : pool.getMetadata().getVersion();
            if (actual != expectedPoolVersion) {
                return Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                    "Expected poolVersion " + expectedPoolVersion + " but was " + actual));
            }
            mutator.apply(pool.getSpec());
            return client.update(pool)
                .onErrorMap(OptimisticLockingFailureException.class, e ->
                    new MusicException(MusicErrorCode.CONFLICT, "Pool modified concurrently", e));
        });
    }
}
