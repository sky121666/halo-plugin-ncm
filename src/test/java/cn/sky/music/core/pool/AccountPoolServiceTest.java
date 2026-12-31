package cn.sky.music.core.pool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.pool.AccountPoolService.ClaimConfirmRequest;
import cn.sky.music.core.pool.AccountPoolService.CommitRequest;
import cn.sky.music.core.pool.AccountPoolService.CompleteRefreshRequest;
import cn.sky.music.core.pool.AccountPoolService.PolicyUpdate;
import cn.sky.music.core.pool.AccountPoolService.RecoveryOutcome;
import cn.sky.music.core.pool.AccountPoolService.RefreshLeaseResult;
import cn.sky.music.core.pool.AccountPoolService.ReserveRequest;
import cn.sky.music.core.pool.ProviderAccountPool.Binding;
import cn.sky.music.core.pool.ProviderAccountPool.BindingStatus;
import cn.sky.music.core.pool.ProviderAccountPool.DispatchState;
import cn.sky.music.core.pool.ProviderAccountPool.LibraryWriteMode;
import cn.sky.music.core.pool.ProviderAccountPool.RefreshLease;
import cn.sky.music.core.pool.ProviderAccountPool.TerminalState;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.AudiencePolicy.CallerRoles;
import cn.sky.music.core.security.AudiencePolicy.Mode;
import cn.sky.music.core.security.AudiencePolicy.RoleContains;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.Secret;

/**
 * 覆盖 GPT 三轮评审全部并发/安全/GC/容量反例的确定性状态机测试。
 */
class AccountPoolServiceTest {

    private static final RoleContains ROLES = (g, r) -> g.containsAll(r);
    private static final CallerRoles ADMIN = CallerRoles.session(Set.of(AudiencePolicy.ROLE_SUPER));
    private static final CallerRoles USER = CallerRoles.session(Set.of());

    private FakeExtensionClient fake;
    private AtomicReference<Instant> clockRef;
    private SecretBox secretBox;
    private V1SecretStore secretStore;
    private AccountPoolService nodeA;
    private AccountPoolService nodeB;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        clockRef = new AtomicReference<>(Instant.parse("2026-12-08T10:00:00Z"));
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secretBox = SecretBox.fromMasterKeys("k1", Map.of("k1", key));
        secretStore = new V1SecretStore(fake.client(), secretBox);
        nodeA = new AccountPoolService(fake.client(), secretStore, clockRef::get, PoolAdmission.defaults(), "node-a");
        nodeB = new AccountPoolService(fake.client(), secretStore, clockRef::get, PoolAdmission.defaults(), "node-b");
    }

    private Binding bindUser(AccountPoolService svc, String provider, String ownerKey, CallerRoles caller, String serverId, String accountId) {
        var r = svc.reserve(new ReserveRequest(provider, ownerKey, caller, ROLES, "qr", serverId, Duration.ofMinutes(5))).block();
        assertThat(r).isNotNull();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            r.sessionSecretName(), provider, "session", ownerKey, r.opId(), r.slotDeadline(), true, "sess"),
            Map.of("qrKey", "k-" + r.opId())).block();
        String attempt = svc.claimConfirmDispatch(new ClaimConfirmRequest(
            provider, ownerKey, r.opId(), caller, ROLES, null, null, null, Duration.ofSeconds(30))).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            r.candidateCredSecretName(), provider, "cred", ownerKey, r.opId(), r.slotDeadline(), true, "cred"),
            Map.of("cookie", "c-" + accountId)).block();
        if (r.candidateDeviceSecretName() != null) {
            secretStore.createImmutable(new V1SecretStore.SecretMeta(
                r.candidateDeviceSecretName(), provider, "device", ownerKey, r.opId(), r.slotDeadline(), true, "dev"),
                Map.of("deviceId", "d-" + ownerKey)).block();
        }
        return svc.commit(new CommitRequest(provider, ownerKey, r.opId(), attempt, "k1", caller, ROLES, accountId, null)).block();
    }

    @Test
    void blocksRefreshAbaOverwriteAfterUnbindAndRebindToNewAccount() {
        Binding x = bindUser(nodeA, "netease", "alice#t1", ADMIN, null, "acc-X");
        var lease = nodeA.claimAndDispatchRefresh("netease", "alice#t1", x.getBindingId(),
            Duration.ofSeconds(60), false, false).block();
        assertThat(lease).isNotNull();
        assertThat(lease.acquired()).isTrue();

        // B 解绑 X 并重绑 Y（新绑定 credentialVersion 仍从 1 开始，但 bindingId 不同）
        assertThat(nodeB.unbindSelf("netease", "alice#t1", x.getBindingId(), false).block()).isTrue();
        Binding y = bindUser(nodeB, "netease", "alice#t1", ADMIN, null, "acc-Y");
        assertThat(y.getCredentialVersion()).isEqualTo(1L);
        assertThat(y.getBindingId()).isNotEqualTo(x.getBindingId());

        // A 迟到写回 X 的续期结果必须被拒绝
        assertThatThrownBy(() -> nodeA.completeRefresh(new CompleteRefreshRequest(
            "netease", "alice#t1", x.getBindingId(), lease.opId(), lease.attemptId(),
            lease.leaseEpoch(), 1L, x.getSecretName(), "k1")).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.CONFLICT);

        var pool = nodeA.getOrCreatePool("netease").block();
        assertThat(pool.getSpec().getBindings().get("alice#t1").getAccountId()).isEqualTo("acc-Y");
    }

    @Test
    void preventsDuplicateOneTimeRefreshDispatchAcrossNodesAfterCrash() {
        Binding b = bindUser(nodeA, "qq", "alice#t1", ADMIN, null, "qq-1");
        var leaseA = nodeA.claimAndDispatchRefresh("qq", "alice#t1", b.getBindingId(),
            Duration.ofSeconds(30), true, false).block();
        assertThat(leaseA.acquired()).isTrue();

        // 租约未过期时，节点 B 不得重复派发
        var leaseB1 = nodeB.claimAndDispatchRefresh("qq", "alice#t1", b.getBindingId(),
            Duration.ofSeconds(30), true, false).block();
        assertThat(leaseB1.acquired()).isFalse();
        assertThat(leaseB1.requiresRecoveryOrRebind()).isFalse();

        // 节点 A 崩溃，租约过期后节点 B 接管：因原租约已 DISPATCHED 且为一次性令牌，严禁二次派发！
        clockRef.set(clockRef.get().plusSeconds(31));
        var leaseB2 = nodeB.claimAndDispatchRefresh("qq", "alice#t1", b.getBindingId(),
            Duration.ofSeconds(30), true, false).block();
        assertThat(leaseB2.acquired()).isFalse();
        assertThat(leaseB2.requiresRecoveryOrRebind()).isTrue();

        var pool = nodeB.getOrCreatePool("qq").block();
        assertThat(pool.getSpec().getBindings().get("alice#t1").getStatus()).isEqualTo(BindingStatus.REBIND_REQUIRED);
        assertThat(pool.getSpec().getPendingSecretDeletes()).containsKey(leaseA.candidateCredSecretName());
    }

    private CompleteRefreshRequest completion(String provider, String owner, Binding b, RefreshLeaseResult lease) {
        return new CompleteRefreshRequest(provider, owner, b.getBindingId(), lease.opId(), lease.attemptId(),
            lease.leaseEpoch(), lease.credentialVersion(), lease.currentSecretName(), "k1");
    }

    @Test
    void lateRejectedRefreshRequiresRebindBeforeAnotherNodeCanClaimIt() {
        Binding b = bindUser(nodeA, "qq", "owner", ADMIN, null, "qq-1");
        var lease = nodeA.claimRejectedRefresh("qq", "owner", b, ADMIN, ROLES).block();
        clockRef.set(lease.expiresAt().plusSeconds(1));

        assertThatThrownBy(() -> nodeA.completeRefresh(completion("qq", "owner", b, lease)).block())
            .isInstanceOfSatisfying(MusicException.class, e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.GONE));

        var spec = nodeB.getOrCreatePool("qq").block().getSpec();
        var current = spec.getBindings().get("owner");
        assertThat(current.getStatus()).isEqualTo(BindingStatus.REBIND_REQUIRED);
        assertThat(current.getRefreshLease()).isNull();
        assertThat(current.getCredentialVersion()).isEqualTo(b.getCredentialVersion());
        assertThat(current.getSecretName()).isEqualTo(b.getSecretName());
        assertThat(current.getLastRefreshOpId()).isNull();
        assertThat(spec.getTerminalOps().get(lease.opId()).getState()).isEqualTo(TerminalState.EXPIRED);
        assertThat(spec.getPendingSecretDeletes()).doesNotContainKey(b.getSecretName());
        assertThat(spec.getPendingSecretDeletes().get(lease.candidateCredSecretName()).getDeleteAfter())
            .isEqualTo(clockRef.get().plus(AccountPoolService.DEFAULT_DELETE_GRACE));
        assertThatThrownBy(() -> nodeB.claimRejectedRefresh("qq", "owner", current, ADMIN, ROLES).block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recoverableDispatchStaysPendingWhetherCompletionOrTakeoverObservesExpiryFirst(boolean completionFirst) {
        Binding b = bindUser(nodeA, "test", "owner", ADMIN, null, "account");
        var lease = nodeA.claimAndDispatchRefresh("test", "owner", b.getBindingId(), null, true, true).block();
        clockRef.set(lease.expiresAt());
        if (completionFirst) {
            assertThatThrownBy(() -> nodeA.completeRefresh(completion("test", "owner", b, lease)).block())
                .isInstanceOfSatisfying(MusicException.class, e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.GONE));
        } else {
            var takeover = nodeB.claimAndDispatchRefresh("test", "owner", b.getBindingId(), null, false, false).block();
            assertThat(takeover.acquired()).isFalse();
            assertThat(takeover.requiresRecoveryOrRebind()).isTrue();
            assertThat(takeover.idempotencyKey()).isEqualTo(lease.idempotencyKey());
        }
        var current = nodeB.getOrCreatePool("test").block().getSpec().getBindings().get("owner");
        assertThat(current.getStatus()).isEqualTo(BindingStatus.PENDING_RECOVERY);
        assertThat(current.getRefreshLease()).isNull();
        assertThatThrownBy(() -> nodeB.claimAndDispatchRefresh("test", "owner", b.getBindingId(), null, true, true).block())
            .isInstanceOfSatisfying(MusicException.class, e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.CONFLICT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateReusableRefreshAllowsRetryAndCannotRetireItsReplacement(boolean supportsRecovery) {
        Binding b = bindUser(nodeA, "qq", "owner", ADMIN, null, "qq-1");
        var lease = nodeA.claimAndDispatchRefresh("qq", "owner", b.getBindingId(), null, false, supportsRecovery).block();
        clockRef.set(lease.expiresAt());
        var late = completion("qq", "owner", b, lease);
        assertThatThrownBy(() -> nodeA.completeRefresh(late).block())
            .isInstanceOfSatisfying(MusicException.class, e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.GONE));
        var current = nodeB.getOrCreatePool("qq").block().getSpec().getBindings().get("owner");
        assertThat(current.getStatus()).isEqualTo(BindingStatus.ACTIVE);
        assertThat(current.getRefreshLease()).isNull();

        var next = nodeB.claimRejectedRefresh("qq", "owner", current, ADMIN, ROLES).block();
        assertThat(next.acquired()).isTrue();
        clockRef.set(next.expiresAt());
        assertThatThrownBy(() -> nodeA.completeRefresh(late).block())
            .isInstanceOfSatisfying(MusicException.class, e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.CONFLICT));
        var spec = nodeB.getOrCreatePool("qq").block().getSpec();
        assertThat(spec.getBindings().get("owner").getStatus()).isEqualTo(BindingStatus.ACTIVE);
        assertThat(spec.getBindings().get("owner").getRefreshLease().getOpId()).isEqualTo(next.opId());
        assertThat(spec.getPendingSecretDeletes()).doesNotContainKey(next.candidateCredSecretName());
    }

    @ParameterizedTest
    @CsvSource({
        "qq, DISPATCHED, REBIND_REQUIRED",
        "qq, CLAIMED, ACTIVE",
        "netease, DISPATCHED, ACTIVE"
    })
    void legacyLeaseWithoutTokenModeOnlyBlocksDispatchedQqRefresh(
        String provider, DispatchState state, BindingStatus expected
    ) {
        Binding b = bindUser(nodeA, provider, "owner", ADMIN, null, "account");
        var pool = nodeA.getOrCreatePool(provider).block();
        var legacy = new RefreshLease();
        legacy.setOpId("old-op");
        legacy.setAttemptId("old-attempt");
        legacy.setLeaseEpoch(1);
        legacy.setState(state);
        legacy.setCandidateCredSecretName("old-candidate");
        legacy.setExpiresAt(clockRef.get());
        pool.getSpec().getBindings().get("owner").setRefreshLease(legacy);
        fake.client().update(pool).block();

        var late = new CompleteRefreshRequest(provider, "owner", b.getBindingId(), "old-op", "old-attempt",
            1, b.getCredentialVersion(), b.getSecretName(), "k1");
        assertThatThrownBy(() -> nodeA.completeRefresh(late).block())
            .isInstanceOfSatisfying(MusicException.class, e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.GONE));
        var current = nodeB.getOrCreatePool(provider).block().getSpec().getBindings().get("owner");
        assertThat(current.getStatus()).isEqualTo(expected);
    }

    @Test
    void legacyDispatchedQqLeaseCannotBeRetriedByAReusableClaimant() {
        Binding b = bindUser(nodeA, "qq", "owner", ADMIN, null, "qq-1");
        var first = nodeA.claimRejectedRefresh("qq", "owner", b, ADMIN, ROLES).block();
        var pool = nodeA.getOrCreatePool("qq").block();
        pool.getSpec().getBindings().get("owner").getRefreshLease().setOneTimeRefreshToken(null);
        fake.client().update(pool).block();
        clockRef.set(first.expiresAt());

        var takeover = nodeB.claimAndDispatchRefresh("qq", "owner", b.getBindingId(), null, false, false).block();
        assertThat(takeover.acquired()).isFalse();
        assertThat(takeover.requiresRecoveryOrRebind()).isTrue();
        var spec = nodeA.getOrCreatePool("qq").block().getSpec();
        assertThat(spec.getBindings().get("owner").getStatus()).isEqualTo(BindingStatus.REBIND_REQUIRED);
        assertThat(spec.getTerminalOps().get(first.opId()).getState()).isEqualTo(TerminalState.EXPIRED);
    }

    @Test
    void recognizesCommittedRefreshAfterTerminalOpsEvictionAndKeyRotationReseal() {
        Binding b = bindUser(nodeA, "netease", "alice#t1", ADMIN, null, "acc-1");
        var lease = nodeA.claimAndDispatchRefresh("netease", "alice#t1", b.getBindingId(),
            Duration.ofSeconds(60), false, false).block();
        Binding refreshed = nodeA.completeRefresh(new CompleteRefreshRequest(
            "netease", "alice#t1", b.getBindingId(), lease.opId(), lease.attemptId(),
            lease.leaseEpoch(), b.getCredentialVersion(), b.getSecretName(), "k1")).block();
        assertThat(refreshed.getLastRefreshOpId()).isEqualTo(lease.opId());

        // 密钥轮换重封到全新 Secret 名，保留 lastRefreshOpId
        String resealed = AccountPoolService.newSecretName("cred", "netease");
        nodeB.resealBindingSecret("netease", "alice#t1", b.getBindingId(),
            refreshed.getSecretName(), resealed, "k2").block();

        // 模拟 terminalOps 满载淘汰
        var pool = nodeA.getOrCreatePool("netease").block();
        pool.getSpec().getTerminalOps().clear();
        fake.client().update(pool).block();

        // 超时回读仍准确判定 ALREADY_COMMITTED（而非 409）
        assertThat(nodeA.inspectRefreshOutcome("netease", "alice#t1", b.getBindingId(), lease.opId()).block())
            .isEqualTo(RecoveryOutcome.ALREADY_COMMITTED);
    }

    @Test
    void rejectsLateRefreshWritebackAfterNasServerRetiredAndEnqueuesCandidateForDeletion() {
        String srvId = UUID.randomUUID().toString();
        nodeA.registerServer("fnmusic", srvId).block();
        Binding b = bindUser(nodeA, "fnmusic", "alice#t1", ADMIN, srvId, "fn-u1");
        var lease = nodeA.claimAndDispatchRefresh("fnmusic", "alice#t1", b.getBindingId(),
            Duration.ofSeconds(60), false, false).block();

        // 管理员退役该服务器（分批清理尚未移除该绑定）
        nodeB.retireServer("fnmusic", srvId).block();

        // 迟到的续期写回必须拒绝，且候选 Secret 已持久化进入 pendingSecretDeletes
        assertThatThrownBy(() -> nodeA.completeRefresh(new CompleteRefreshRequest(
            "fnmusic", "alice#t1", b.getBindingId(), lease.opId(), lease.attemptId(),
            lease.leaseEpoch(), b.getCredentialVersion(), b.getSecretName(), "k1")).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.GONE);

        var pool = nodeA.getOrCreatePool("fnmusic").block();
        assertThat(pool.getSpec().getBindings().get("alice#t1").getSecretName()).isEqualTo(b.getSecretName());
        assertThat(pool.getSpec().getPendingSecretDeletes()).containsKey(lease.candidateCredSecretName());
    }

    @Test
    void preventsLateCancelOfR1FromCancelingR2AndClearsInFlightRebindOnForceRevoke() {
        var r1 = nodeA.reserve(new ReserveRequest("netease", "alice#t1", ADMIN, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        clockRef.set(clockRef.get().plusSeconds(60));
        // 名额 = 1 时本人重开 R2：净增量 0 放行，且继承 R1 原截止时间（禁止无限续占）
        var r2 = nodeA.reserve(new ReserveRequest("netease", "alice#t1", ADMIN, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        assertThat(r2.slotDeadline()).isEqualTo(r1.slotDeadline());

        // 迟到的 Cancel(R1) 不得取消 R2
        assertThat(nodeB.cancelReservation("netease", "alice#t1", r1.opId()).block()).isFalse();
        assertThat(nodeA.getOrCreatePool("netease").block().getSpec().getReservations().get("alice#t1").getOpId())
            .isEqualTo(r2.opId());

        // 完成 R2 绑定，发起 REBIND，期间管理员强退 + ?deny=1
        Binding b = nodeA.commit(new CommitRequest("netease", "alice#t1", r2.opId(), null, "k1", ADMIN, ROLES, "u1", null)).block();
        var rebind = nodeA.reserve(new ReserveRequest("netease", "alice#t1", ADMIN, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        assertThat(rebind.targetBindingId()).isEqualTo(b.getBindingId());

        assertThat(nodeB.forceRevokeBinding("netease", b.getBindingId(), true, "root", "abuse").block()).isTrue();
        var pool = nodeB.getOrCreatePool("netease").block();
        assertThat(pool.getSpec().getBindings()).isEmpty();
        assertThat(pool.getSpec().getReservations()).isEmpty();
        assertThat(pool.getSpec().getDeniedOwners()).containsKey("alice#t1");

        // 在途 REBIND 确认必须失败
        assertThatThrownBy(() -> nodeA.commit(new CommitRequest("netease", "alice#t1", rebind.opId(), null, "k1", ADMIN, ROLES, "u2", null)).block())
            .isInstanceOf(MusicException.class);

        // 解除黑名单后才可重新预留
        assertThat(nodeB.removeDenylist("netease", "alice#t1").block()).isTrue();
        assertThat(nodeA.reserve(new ReserveRequest("netease", "alice#t1", ADMIN, ROLES, "qr", null, Duration.ofMinutes(5))).block())
            .isNotNull();
    }

    @Test
    void blocksShowcaseAndPersonalSameUpstreamSubjectConflictAndPolicyTightenRace() {
        String srvId = UUID.randomUUID().toString();
        nodeA.registerServer("subsonic", srvId).block();
        nodeA.updatePolicy("subsonic", new PolicyUpdate(true, Mode.ALL, Set.of(), Mode.AUTHENTICATED, Set.of(), LibraryWriteMode.INHERIT_BIND, null)).block();
        var q = nodeA.readQuota("subsonic").block();
        nodeA.updateQuota("subsonic", 5, q.poolVersion()).block();

        // 策略收紧竞态：普通用户先拿到预留，管理员随后收紧为 ADMIN_ONLY，提交必须失败
        var res = nodeA.reserve(new ReserveRequest("subsonic", "bob#t1", USER, ROLES, "form", srvId, Duration.ofMinutes(5))).block();
        nodeB.updatePolicy("subsonic", new PolicyUpdate(true, Mode.ALL, Set.of(), Mode.ADMIN_ONLY, Set.of(), LibraryWriteMode.INHERIT_BIND, null)).block();
        assertThatThrownBy(() -> nodeA.commit(new CommitRequest("subsonic", "bob#t1", res.opId(), null, "k1", USER, ROLES, "sub-bob", null)).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.FORBIDDEN);

        // 管理员绑定 sub-admin，再尝试把同一 sub-admin 设为 Showcase 必须被同池互斥拒绝
        bindUser(nodeA, "subsonic", "admin#t1", ADMIN, srvId, "sub-admin");
        String op = UUID.randomUUID().toString();
        nodeA.prepareShowcaseSecret("subsonic", srvId, op).block();
        assertThatThrownBy(() -> nodeA.commitShowcase("subsonic", srvId, op, "sub-admin", "k1").block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.CONFLICT);

        // 换用独立只读子账号 sub-readonly 启用成功
        var sc = nodeA.commitShowcase("subsonic", srvId, op, "sub-readonly", "k1").block();
        assertThat(sc.isActive()).isTrue();
    }

    @Test
    void whenGcHaltedAtAdmissionCapRejectsNewReserveAndRefreshYetRevokesAllAdmittedBindingsWithinHardCaps() {
        // 故意设极小硬上限（12 槽）测试 GPT 反例（511 -> 512 -> 513）
        PoolAdmission tight = new PoolAdmission(64 * 1024, 12, 100, 100);
        var svc = new AccountPoolService(fake.client(), secretStore, clockRef::get, tight, "node-a");
        svc.updatePolicy("kugou", new PolicyUpdate(true, Mode.ALL, Set.of(), Mode.AUTHENTICATED, Set.of(), LibraryWriteMode.INHERIT_BIND, null)).block();
        svc.updateQuota("kugou", svc.maxAllowedBindings(), svc.readQuota("kugou").block().poolVersion()).block();

        // 模拟 GC 完全停摆
        fake.setFailSecretDelete(true);

        List<Binding> admitted = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            try {
                admitted.add(bindUser(svc, "kugou", "u" + i + "#t1", USER, null, "acc-" + i));
            } catch (MusicException e) {
                assertThat(e.errorCode()).isEqualTo(MusicErrorCode.POOL_GC_BACKLOG);
                break;
            }
        }
        assertThat(admitted).isNotEmpty();

        // 填满剩余槽位直到连 Refresh 也被准入拒绝
        int safety = 0;
        boolean refreshRejected = false;
        while (safety++ < 20) {
            try {
                Binding first = admitted.get(0);
                var l = svc.claimAndDispatchRefresh("kugou", "u0#t1", first.getBindingId(),
                    Duration.ofSeconds(30), false, false).block();
                if (l.acquired()) {
                    admitted.set(0, svc.completeRefresh(new CompleteRefreshRequest(
                        "kugou", "u0#t1", first.getBindingId(), l.opId(), l.attemptId(),
                        l.leaseEpoch(), first.getCredentialVersion(), first.getSecretName(), "k1")).block());
                }
            } catch (MusicException e) {
                assertThat(e.errorCode()).isEqualTo(MusicErrorCode.POOL_GC_BACKLOG);
                refreshRejected = true;
                break;
            }
        }
        assertThat(refreshRejected).isTrue();

        // GC 依然停摆，连续带 ?deny=1 强退全部已准入绑定：100% 成功且绝不突破硬上限！
        for (Binding b : admitted) {
            assertThat(svc.forceRevokeBinding("kugou", b.getBindingId(), true, "root", "emergency").block()).isTrue();
            var pool = svc.getOrCreatePool("kugou").block();
            assertThat(pool.getSpec().getPendingSecretDeletes().size()).isLessThanOrEqualTo(tight.hardDeleteQueueCap());
            assertThat(PoolAdmission.serializedSizeBytes(pool.getSpec())).isLessThanOrEqualTo(tight.maxPoolBytes());
        }
        assertThat(svc.getOrCreatePool("kugou").block().getSpec().getBindings()).isEmpty();
    }

    @Test
    void respectsHaloSoftDeleteFinalizerRetainedDeviceLastRefAndEnumerateThenFetchSweep() {
        fake.setSoftDeleteMode(true);
        Binding b = bindUser(nodeA, "netease", "alice#t1", ADMIN, null, "acc-1");
        String devSecret = b.getDeviceSecretName();
        String credSecret = b.getSecretName();

        // 带 retainDevice=true 解绑：deviceSecret 移交 retainedDevices，绝不进入待删队列
        assertThat(nodeA.unbindSelf("netease", "alice#t1", b.getBindingId(), true).block()).isTrue();
        var pool = nodeA.getOrCreatePool("netease").block();
        assertThat(pool.getSpec().getRetainedDevices().get("alice#t1").getSecretName()).isEqualTo(devSecret);
        assertThat(pool.getSpec().getPendingSecretDeletes()).doesNotContainKey(devSecret);
        assertThat(pool.getSpec().getPendingSecretDeletes()).containsKey(credSecret);

        // 过宽限期后跑常规 GC：Halo 软删除仅写 deletionTimestamp，尚未真正消失 -> 不得销账！
        clockRef.set(clockRef.get().plus(Duration.ofMinutes(12)));
        assertThat(nodeA.drainPendingSecretDeletes("netease").block()).isZero();
        assertThat(nodeA.getOrCreatePool("netease").block().getSpec().getPendingSecretDeletes()).containsKey(credSecret);

        // 模拟 Halo finalizer 完成删除后，GC 确认 fetch 为空才销账
        fake.finalizeSoftDeleted(Secret.class, credSecret);
        assertThat(nodeA.drainPendingSecretDeletes("netease").block()).isGreaterThanOrEqualTo(1);
        assertThat(nodeA.getOrCreatePool("netease").block().getSpec().getPendingSecretDeletes()).doesNotContainKey(credSecret);

        // 模拟迟到创建的孤儿 ephemeral Secret（已过 hardDeadline + 15m 且不在 Pool 任何引用中）
        fake.setSoftDeleteMode(false);
        String lateOrphan = AccountPoolService.newSecretName("cred", "netease");
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            lateOrphan, "netease", "cred", "alice#t1", "old-op",
            clockRef.get().minus(Duration.ofMinutes(20)), true, "late"), Map.of("k", "v")).block();
        assertThat(fake.existsRaw(Secret.class, lateOrphan)).isTrue();
        assertThat(nodeA.sweepStaleEphemeralSecrets("netease").block()).isEqualTo(1);
        assertThat(fake.existsRaw(Secret.class, lateOrphan)).isFalse();
        // 仍在 retainedDevices 的 devSecret 绝对受保护
        assertThat(fake.existsRaw(Secret.class, devSecret)).isTrue();
    }

    @Test
    void rejectsDeletedAndRecreatedSameUsernameAndRetiredWriteKeyId() {
        User u1 = new User();
        Metadata m1 = new Metadata();
        m1.setName("alice");
        m1.setCreationTimestamp(Instant.parse("2026-01-01T00:00:00Z"));
        u1.setMetadata(m1);

        User u2 = new User();
        Metadata m2 = new Metadata();
        m2.setName("alice");
        m2.setCreationTimestamp(Instant.parse("2026-06-01T00:00:00Z"));
        u2.setMetadata(m2);

        assertThat(AccountPoolService.deriveOwnerKey(u1)).isNotEqualTo(AccountPoolService.deriveOwnerKey(u2));
        m2.setDeletionTimestamp(Instant.now());
        assertThatThrownBy(() -> AccountPoolService.deriveOwnerKey(u2)).isInstanceOf(MusicException.class);

        // 5 步密钥轮换：已退役 keyId 加密的候选密文在发布 CAS 被拦截
        var res = nodeA.reserve(new ReserveRequest("netease", "alice#t1", ADMIN, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        nodeB.addRejectedWriteKeyId("netease", "k1").block();
        assertThatThrownBy(() -> nodeA.commit(new CommitRequest(
            "netease", "alice#t1", res.opId(), null, "k1", ADMIN, ROLES, "acc-1", null)).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.SECRET_KEY_UNAVAILABLE);
    }

    @Test
    void quotaShrinkAllowsExistingActiveNewReservationsToCommit() {
        nodeA.updatePolicy("netease", new PolicyUpdate(true, Mode.ALL, Set.of(), Mode.AUTHENTICATED, Set.of(), LibraryWriteMode.INHERIT_BIND, null)).block();
        nodeA.updateQuota("netease", 2, nodeA.readQuota("netease").block().poolVersion()).block();

        var r1 = nodeA.reserve(new ReserveRequest("netease", "u1#t1", USER, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        var r2 = nodeA.reserve(new ReserveRequest("netease", "u2#t1", USER, ROLES, "qr", null, Duration.ofMinutes(5))).block();

        // 降额 2 -> 1：两个已拿到的有效 NEW 预留均可提交，但 u3 新预留被拒
        nodeB.updateQuota("netease", 1, nodeB.readQuota("netease").block().poolVersion()).block();
        assertThatThrownBy(() -> nodeA.reserve(new ReserveRequest("netease", "u3#t1", USER, ROLES, "qr", null, Duration.ofMinutes(5))).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.QUOTA_EXCEEDED);

        assertThat(nodeA.commit(new CommitRequest("netease", "u1#t1", r1.opId(), null, "k1", USER, ROLES, "a1", null)).block()).isNotNull();
        assertThat(nodeA.commit(new CommitRequest("netease", "u2#t1", r2.opId(), null, "k1", USER, ROLES, "a2", null)).block()).isNotNull();
    }

    @Test
    void syncBindingProfileUpdatesChangedFieldsAndIgnoresProxyUrls() {
        nodeA.updatePolicy("qq", new PolicyUpdate(true, Mode.ALL, Set.of(), Mode.AUTHENTICATED, Set.of(), LibraryWriteMode.INHERIT_BIND, null)).block();
        var res = nodeA.reserve(new ReserveRequest("qq", "u1#t1", USER, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        var staleProfile = new cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary();
        staleProfile.setNickname("QQ-121303867");
        staleProfile.setAvatarUrl("");
        var binding = nodeA.commit(new CommitRequest("qq", "u1#t1", res.opId(), null, "k1", USER, ROLES, "121303867", staleProfile)).block();
        assertThat(binding).isNotNull();

        // Update with real nickname and upstream CDN avatar succeeds
        var liveProfile = new cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary();
        liveProfile.setNickname("sky");
        liveProfile.setAvatarUrl("https://thirdqq.qlogo.cn/g?b=qq&k=abc&s=140");
        assertThat(nodeA.syncBindingProfile("qq", "u1#t1", binding.getBindingId(), liveProfile).block()).isTrue();

        var stored = nodeA.getOrCreatePool("qq").block().getSpec().getBindings().get("u1#t1").getProfile();
        assertThat(stored.getNickname()).isEqualTo("sky");
        assertThat(stored.getAvatarUrl()).isEqualTo("https://thirdqq.qlogo.cn/g?b=qq&k=abc&s=140");

        // Re-sync with fallback nick + /music/v1/media/ proxy URL must NOT overwrite stored profile
        var downgradeAttempt = new cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary();
        downgradeAttempt.setNickname("QQ-121303867");
        downgradeAttempt.setAvatarUrl("/music/v1/media/abc?ticket=temp");
        assertThat(nodeA.syncBindingProfile("qq", "u1#t1", binding.getBindingId(), downgradeAttempt).block()).isFalse();

        var preserved = nodeA.getOrCreatePool("qq").block().getSpec().getBindings().get("u1#t1").getProfile();
        assertThat(preserved.getNickname()).isEqualTo("sky");
        assertThat(preserved.getAvatarUrl()).isEqualTo("https://thirdqq.qlogo.cn/g?b=qq&k=abc&s=140");
    }

    @Test
    void zeroQuotaBlocksNewReservations() {
        nodeA.updatePolicy("netease", new PolicyUpdate(true, Mode.ALL, Set.of(), Mode.AUTHENTICATED, Set.of(), LibraryWriteMode.INHERIT_BIND, null)).block();
        nodeA.updateQuota("netease", 0, nodeA.readQuota("netease").block().poolVersion()).block();

        assertThatThrownBy(() -> nodeA.reserve(new ReserveRequest("netease", "u1#t1", USER, ROLES, "qr", null, Duration.ofMinutes(5))).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.QUOTA_EXCEEDED);
    }

    @Test
    void rebindCommitTargetMismatchPersistsReservationRetirementAndSecretDelete() {
        nodeA.updatePolicy("netease", new PolicyUpdate(true, Mode.ALL, Set.of(), Mode.AUTHENTICATED, Set.of(), LibraryWriteMode.INHERIT_BIND, null)).block();
        var initialRes = nodeA.reserve(new ReserveRequest("netease", "u1#t1", USER, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        var initialBinding = nodeA.commit(new CommitRequest("netease", "u1#t1", initialRes.opId(), null, "k1", USER, ROLES, "acc-1", null)).block();
        assertThat(initialBinding).isNotNull();

        // 发起 REBIND 预留（锁定 targetBindingId = initialBinding.bindingId）
        var rebindRes = nodeA.reserve(new ReserveRequest("netease", "u1#t1", USER, ROLES, "qr", null, Duration.ofMinutes(5))).block();
        assertThat(rebindRes.kind()).isEqualTo(cn.sky.music.core.pool.ProviderAccountPool.ReservationKind.REBIND);

        // 模拟当前绑定已被替换为其他 bindingId，而 REBIND 预留仍指向旧 targetBindingId
        var pool = nodeB.getOrCreatePool("netease").block();
        pool.getSpec().getBindings().get("u1#t1").setBindingId("other-binding-id");
        fake.client().update(pool).block();

        // REBIND 提交检测到目标绑定不再匹配 -> 抛 CONFLICT，且必须持久化退役预留并入队删 Secret
        assertThatThrownBy(() -> nodeA.commit(new CommitRequest(
            "netease", "u1#t1", rebindRes.opId(), null, "k1", USER, ROLES, "acc-2", null)).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.CONFLICT);

        var spec = nodeA.getOrCreatePool("netease").block().getSpec();
        assertThat(spec.getReservations()).doesNotContainKey("u1#t1");
        assertThat(spec.getTerminalOps().get(rebindRes.opId())).isNotNull();
        assertThat(spec.getTerminalOps().get(rebindRes.opId()).getState())
            .isEqualTo(cn.sky.music.core.pool.ProviderAccountPool.TerminalState.REVOKED);
        assertThat(spec.getPendingSecretDeletes().keySet())
            .contains(rebindRes.sessionSecretName(), rebindRes.candidateCredSecretName());
    }
}
