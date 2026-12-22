package cn.sky.music.app;

import cn.sky.music.app.MusicAccessService.AuthorizedContext;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.AccountPoolService.CompleteRefreshRequest;
import cn.sky.music.core.pool.AccountPoolService.RefreshLeaseResult;
import cn.sky.music.core.pool.ProviderAccountPool.Binding;
import cn.sky.music.core.pool.ProviderAccountPool.BindingStatus;
import cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.AuthCapability;
import cn.sky.music.spi.MusicProvider.LibraryReadCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import java.io.IOException;
import java.time.Duration;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;

/** 绑定摘要和实时资料共用同一条验证路径。仅在音源明确拒绝登录态后尝试一次续期。 */
final class BindingProfileService {
    private static final Duration BACKGROUND_VERIFY_INTERVAL = Duration.ofMinutes(5);

    private final AccountPoolService pools;
    private final V1SecretStore secrets;
    private final MusicAccessService access;
    private final RequestGuard guard;
    private final BindingNotificationService notifications;

    BindingProfileService(AccountPoolService pools, V1SecretStore secrets, MusicAccessService access, RequestGuard guard) {
        this(pools, secrets, access, guard, null);
    }

    BindingProfileService(
        AccountPoolService pools,
        V1SecretStore secrets,
        MusicAccessService access,
        RequestGuard guard,
        BindingNotificationService notifications
    ) {
        this.pools = pools;
        this.secrets = secrets;
        this.access = access;
        this.guard = guard;
        this.notifications = notifications;
    }

    Mono<UserProfile> read(ServerRequest req, AuthorizedContext auth) {
        return read(req, auth, false);
    }

    Mono<UserProfile> read(ServerRequest req, AuthorizedContext auth, boolean forceVerifyTimestamp) {
        return fetch(auth, forceVerifyTimestamp).onErrorResume(MusicException.class, error -> {
            if (error.errorCode() != MusicErrorCode.REBIND_REQUIRED) return Mono.error(error);
            guard.assertSameOrigin(req, "profile refresh");
            var capability = auth.provider().capability(AuthCapability.class)
                .filter(AuthCapability::supportsCredentialRefresh);
            if (capability.isEmpty()) return rejected(auth, error);
            return renew(req, auth, capability.get())
                .then(Mono.defer(() -> authorizeAgain(req, auth)))
                .flatMap(next -> fetch(next, forceVerifyTimestamp).onErrorResume(MusicException.class, retry ->
                    retry.errorCode() == MusicErrorCode.REBIND_REQUIRED ? rejected(next, retry) : Mono.error(retry)));
        }).onErrorMap(IOException.class, error ->
            new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Profile service unavailable", error));
    }

    /** 仅对不支持续期的音源记录一次明确失效，并在首次跃迁时发送 Halo 通知。 */
    Mono<Void> markRejectedIfNonRefreshable(AuthorizedContext auth) {
        if (auth == null || auth.callerContext() == null
            || auth.callerContext().identityKind() != IdentityKind.USER) {
            return Mono.empty();
        }
        boolean refreshable = auth.provider().capability(AuthCapability.class)
            .filter(AuthCapability::supportsCredentialRefresh)
            .isPresent();
        if (refreshable) {
            return Mono.empty();
        }
        var owner = auth.callerContext().ownerKey();
        if (owner == null) {
            return Mono.empty();
        }
        var binding = auth.poolSpec().getBindings().get(owner);
        if (binding == null) {
            return Mono.empty();
        }
        return transitionToRebindAndNotify(auth.provider(), owner, binding);
    }

    private Mono<UserProfile> fetch(AuthorizedContext auth, boolean forceVerifyTimestamp) {
        var ctx = auth.callerContext();
        String expected = auth.poolSpec().getBindings().get(ctx.ownerKey()).getAccountId();
        return HttpSupport.requireResponse(Mono.defer(() ->
                auth.operation(Operation.PROFILE, LibraryReadCapability.class).getProfile(ctx)))
            .flatMap(profile -> {
                if (profile.accountId() == null || profile.accountId().isBlank()
                    || expected != null && !expected.isBlank() && !expected.equals(profile.accountId())) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Unexpected account profile"));
                }
                ProfileSummary summary = new ProfileSummary();
                summary.setNickname(profile.nickname());
                summary.setAvatarUrl(profile.avatarUrl());
                Duration interval = forceVerifyTimestamp ? Duration.ZERO : BACKGROUND_VERIFY_INTERVAL;
                return pools.recordBindingVerified(auth.provider().descriptor().id(), ctx.ownerKey(), ctx.bindingId(), summary, interval)
                    .onErrorReturn(false)
                    .thenReturn(access.withAvatarUrl(auth, profile));
            });
    }

    private Mono<UserProfile> rejected(AuthorizedContext auth, MusicException error) {
        var owner = auth.callerContext().ownerKey();
        var binding = auth.poolSpec().getBindings().get(owner);
        return transitionToRebindAndNotify(auth.provider(), owner, binding)
            .then(Mono.error(error));
    }

    private Mono<Void> transitionToRebindAndNotify(
        cn.sky.music.spi.MusicProvider provider,
        String owner,
        Binding binding
    ) {
        if (binding == null) {
            return Mono.empty();
        }
        return pools.requireRebindIfCurrent(provider.descriptor().id(), owner, binding)
            .flatMap(transitioned -> transitioned && notifications != null
                ? notifications.notifyBindingExpired(provider, owner, binding)
                : Mono.empty());
    }

    private Mono<RequestGuard.ResolvedCaller> currentCaller(ServerRequest req, AuthorizedContext auth) {
        return guard.requireAuthenticated(req)
            .filter(caller -> caller.ownerKey().equals(auth.callerContext().ownerKey()))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "Session owner changed")));
    }

    private Mono<AuthorizedContext> authorizeAgain(ServerRequest req, AuthorizedContext auth) {
        var ctx = auth.callerContext();
        return currentCaller(req, auth).flatMap(caller -> access.resolvePersonal(
            auth.provider().descriptor().id(), ctx.serverId(), ctx.bindingId(), caller, false));
    }

    private Mono<Void> renew(ServerRequest req, AuthorizedContext auth, AuthCapability capability) {
        var ctx = auth.callerContext();
        var provider = auth.provider().descriptor().id();
        var binding = auth.poolSpec().getBindings().get(ctx.ownerKey());
        // Claim and finish under the same lease even if the browser leaves the page after dispatch.
        return currentCaller(req, auth)
            .flatMap(caller -> pools.claimRejectedRefresh(provider, ctx.ownerKey(), binding,
                caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS))
            .onErrorResume(MusicException.class, error -> {
                if (error.errorCode() != MusicErrorCode.CONFLICT) return Mono.error(error);
                return authorizeAgain(req, auth).flatMap(current ->
                    current.poolSpec().getBindings().get(ctx.ownerKey()).getCredentialVersion() > binding.getCredentialVersion()
                        ? Mono.empty() : Mono.error(error));
            })
            .flatMap(lease -> {
                if (lease.requiresRecoveryOrRebind()) {
                    Mono<Void> notify = (lease.idempotencyKey() == null && notifications != null && binding != null)
                        ? notifications.notifyBindingExpired(auth.provider(), ctx.ownerKey(), binding).onErrorComplete()
                        : Mono.empty();
                    return notify.then(Mono.error(needsLogin()));
                }
                if (!lease.acquired()) return awaitRenewal(provider, ctx.ownerKey(), binding, 12);
                return Mono.defer(() -> capability.refreshCredentials(ctx))
                    .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Empty refresh response")))
                    .flatMap(result -> {
                        if (result.rebindRequired()) {
                            return fail(auth, lease, BindingStatus.REBIND_REQUIRED).then(Mono.error(needsLogin()));
                        }
                        if (!result.refreshed() || result.updatedCredentialFields().isEmpty()) {
                            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Incomplete refresh response"));
                        }
                        var meta = new V1SecretStore.SecretMeta(lease.candidateCredSecretName(), provider, "cred",
                            ctx.ownerKey(), lease.opId(), lease.expiresAt(), true, "binding-refresh");
                        return secrets.createImmutable(meta, result.updatedCredentialFields())
                            .flatMap(keyId -> pools.completeRefresh(new CompleteRefreshRequest(provider, ctx.ownerKey(),
                                ctx.bindingId(), lease.opId(), lease.attemptId(), lease.leaseEpoch(),
                                lease.credentialVersion(), lease.currentSecretName(), keyId)))
                            .onErrorResume(MusicException.class, err -> {
                                if (err.errorCode() == MusicErrorCode.GONE && lease.idempotencyKey() == null
                                    && notifications != null && binding != null) {
                                    return pools.getOrCreatePool(provider)
                                        .flatMap(pool -> {
                                            var current = pool.getSpec().getBindings().get(ctx.ownerKey());
                                            if (current != null && ctx.bindingId().equals(current.getBindingId())
                                                && current.getStatus() == BindingStatus.REBIND_REQUIRED) {
                                                return notifications.notifyBindingExpired(
                                                    auth.provider(), ctx.ownerKey(), binding).onErrorComplete();
                                            }
                                            return Mono.empty();
                                        })
                                        .onErrorComplete()
                                        .then(Mono.error(err));
                                }
                                return Mono.error(err);
                            })
                            .then();
                    })
                    .onErrorResume(MusicException.class, error -> {
                        // A rate-limited request was refused. For unknown outcomes keep the one-time
                        // lease so a second node cannot replay a possibly consumed refresh.
                        if (error.errorCode() != MusicErrorCode.RATE_LIMITED) return Mono.error(error);
                        return fail(auth, lease, BindingStatus.ACTIVE).then(Mono.error(error));
                    });
            }).then().cache();
    }

    private Mono<Void> fail(AuthorizedContext auth, RefreshLeaseResult lease, BindingStatus status) {
        var ctx = auth.callerContext();
        var binding = auth.poolSpec().getBindings().get(ctx.ownerKey());
        return pools.markRefreshFailed(auth.provider().descriptor().id(), ctx.ownerKey(), ctx.bindingId(),
                lease.opId(), lease.attemptId(), lease.leaseEpoch(), status)
            .flatMap(transitioned -> transitioned && notifications != null && binding != null
                ? notifications.notifyBindingExpired(auth.provider(), ctx.ownerKey(), binding)
                : Mono.empty());
    }

    /** Another request holds the lease. Wait briefly for its result without ever dispatching a second refresh. */
    private Mono<Void> awaitRenewal(String provider, String owner, Binding previous, int attempts) {
        return Mono.delay(Duration.ofMillis(150)).then(pools.getOrCreatePool(provider)).flatMap(pool -> {
            var current = pool.getSpec().getBindings().get(owner);
            if (current == null || !previous.getBindingId().equals(current.getBindingId())) {
                return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "Account binding changed"));
            }
            if (current.getStatus() == BindingStatus.REBIND_REQUIRED) return Mono.error(needsLogin());
            if (current.getCredentialVersion() > previous.getCredentialVersion()) return Mono.empty();
            if (attempts <= 1 || current.getRefreshLease() == null) {
                return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Profile refresh unavailable"));
            }
            return awaitRenewal(provider, owner, previous, attempts - 1);
        });
    }

    private static MusicException needsLogin() {
        return new MusicException(MusicErrorCode.REBIND_REQUIRED, "Please reconnect this music account");
    }
}
