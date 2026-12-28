package cn.sky.music.app;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.ProviderAccountPool.Binding;
import cn.sky.music.core.pool.ProviderAccountPool.BindingStatus;
import cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary;
import cn.sky.music.core.pool.ProviderAccountPool.ServerStatus;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.AuthCapability;
import cn.sky.music.spi.MusicProvider.LibraryReadCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.model.CallerContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 周期性后台维护调度器：
 * <ul>
 *   <li>清理各音源本节点过期实时登录会话（如 QQ MQTT-over-WS 扫码句柄）；</li>
 *   <li>推进已退役 NAS 服务器的分批撤销清理，直至无残余绑定/预留；</li>
 *   <li>扫描并回收超期孤立临时 Secret（{@code sweepStaleEphemeralSecrets}）；</li>
 *   <li>推进各音源 {@code pendingSecretDeletes} 软删确认销账，防止待删槽位堆积；</li>
 *   <li>低频巡检不支持续期的活跃账号绑定（默认关闭，仅在插件设置显式开启后按 12h/24h 加随机抖动探测，发现失效标记 {@code REBIND_REQUIRED} 并触发 Halo 通知）；</li>
 *   <li>回收已删除或重建同名代次 Halo {@link run.halo.app.core.extension.User} 遗留的个人偏好配置与个人资料库分片 Extension。</li>
 * </ul>
 *
 * <p>孤立用户清扫由 {@link UserMaintenanceSweep} 按表分页增量推进：每轮有界，跨轮最终覆盖，
 * 不再整表 {@code listAll + collectList}。
 */
@Component
public class MusicMaintenanceScheduler {

    private static final Logger log = LoggerFactory.getLogger(MusicMaintenanceScheduler.class);

    private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(60);
    private static final int RETIRE_BATCH_SIZE = 50;
    private static final int MAX_JITTER_MINUTES = 90;
    private static final Duration TRANSIENT_PROBE_BACKOFF = Duration.ofMinutes(30);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_PROBES_PER_PROVIDER_PER_SWEEP = 2;

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final ReactiveExtensionClient client;
    private final V1SecretStore secretStore;
    private final MusicProvider.MusicClock clock;
    private final BindingNotificationService notifications;
    private final MusicSettings settings;
    private final UserMaintenanceSweep orphanSweep;
    private final Map<String, Instant> probeBackoff = new ConcurrentHashMap<>();
    private Disposable task;

    public MusicMaintenanceScheduler(ProviderRegistry registry, AccountPoolService poolService) {
        this(registry, poolService, (ReactiveExtensionClient) null, null, null, null, null);
    }

    public MusicMaintenanceScheduler(
        ProviderRegistry registry,
        AccountPoolService poolService,
        ReactiveExtensionClient client
    ) {
        this(registry, poolService, client, null, null, null, null);
    }

    MusicMaintenanceScheduler(
        ProviderRegistry registry,
        AccountPoolService poolService,
        ReactiveExtensionClient client,
        V1SecretStore secretStore,
        MusicProvider.MusicClock clock,
        BindingNotificationService notifications
    ) {
        this(registry, poolService, client, secretStore, clock, notifications, new MusicSettings(null));
    }

    @Autowired
    public MusicMaintenanceScheduler(
        ProviderRegistry registry,
        AccountPoolService poolService,
        ObjectProvider<ReactiveExtensionClient> clientProvider,
        ObjectProvider<V1SecretStore> secretStoreProvider,
        ObjectProvider<MusicProvider.MusicClock> clockProvider,
        ObjectProvider<BindingNotificationService> notificationServiceProvider,
        ObjectProvider<MusicSettings> settingsProvider
    ) {
        this(
            registry,
            poolService,
            clientProvider == null ? null : clientProvider.getIfAvailable(),
            secretStoreProvider == null ? null : secretStoreProvider.getIfAvailable(),
            clockProvider == null ? null : clockProvider.getIfAvailable(),
            notificationServiceProvider == null ? null : notificationServiceProvider.getIfAvailable(),
            settingsProvider == null ? null : settingsProvider.getIfAvailable()
        );
    }

    MusicMaintenanceScheduler(
        ProviderRegistry registry,
        AccountPoolService poolService,
        ReactiveExtensionClient client,
        V1SecretStore secretStore,
        MusicProvider.MusicClock clock,
        BindingNotificationService notifications,
        MusicSettings settings
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.client = client;
        this.secretStore = secretStore;
        this.clock = clock;
        this.notifications = notifications;
        this.settings = settings == null ? new MusicSettings(null) : settings;
        this.orphanSweep = client == null ? null : new UserMaintenanceSweep(client);
    }

    @PostConstruct
    void start() {
        // 每轮结束后再计时，慢任务不会积压定时信号或因背压溢出停止调度。
        task = Flux.defer(this::runOnce)
            .onErrorResume(err -> {
                log.warn("[music-v1] Maintenance sweep error ({})", err.getClass().getSimpleName());
                return Flux.empty();
            })
            .delaySubscription(SWEEP_INTERVAL)
            .repeat()
            .subscribe();
    }

    @PreDestroy
    void stop() {
        if (task != null && !task.isDisposed()) {
            task.dispose();
        }
    }

    Flux<Integer> runOnce() {
        Flux<Integer> providerSweeps = Flux.fromIterable(registry.all())
            .concatMap(provider -> {
                String providerId = provider.descriptor().id();
                var auth = provider.capability(MusicProvider.AuthCapability.class).orElse(null);
                Set<String> roundsToCheck;
                if (auth == null) {
                    roundsToCheck = Set.of();
                } else {
                    int purged = auth.purgeExpiredSessions();
                    if (purged > 0) {
                        log.debug("[music-v1] Purged {} expired auth sessions for {}", purged, providerId);
                    }
                    roundsToCheck = auth.localAuthReservationIds();
                }
                // 先取本地快照再读共享池，避免把读池期间刚发起的轮次误当成远端取消。
                Mono<Integer> drainRetired = poolService.getOrCreatePool(providerId)
                    .flatMapMany(pool -> {
                        if (!roundsToCheck.isEmpty()) {
                            var activeRounds = pool.getSpec().getReservations().values().stream()
                                .map(reservation -> reservation.getOpId()).collect(Collectors.toSet());
                            roundsToCheck.stream().filter(opId -> !activeRounds.contains(opId))
                                .forEach(opId -> AccountPoolService.closeLocalAuthSession(auth, opId));
                        }
                        List<String> retired = pool.getSpec().getServers().entrySet().stream()
                            .filter(e -> e.getValue() != null && e.getValue().getStatus() == ServerStatus.RETIRED)
                            .map(java.util.Map.Entry::getKey)
                            .toList();
                        return Flux.fromIterable(retired);
                    })
                    .concatMap(srvId -> drainServerUntilEmpty(providerId, srvId, 10))
                    .reduce(0, Integer::sum)
                    .onErrorReturn(0);
                Mono<Integer> sweepEphemeral = poolService.sweepStaleEphemeralSecrets(providerId)
                    .onErrorReturn(0);
                Mono<Integer> drainDeletes = poolService.drainPendingSecretDeletes(providerId)
                    .onErrorReturn(0);
                Mono<Integer> probeBindings = probeStaleNonRefreshableBindings(provider)
                    .onErrorReturn(0);
                return Mono.zip(drainRetired, sweepEphemeral, drainDeletes, probeBindings)
                    .map(t -> t.getT1() + t.getT2() + t.getT3() + t.getT4())
                    .doOnNext(total -> {
                        if (total > 0) {
                            log.debug("[music-v1] Maintenance swept {} items for {}", total, providerId);
                        }
                    });
            });
        Mono<Integer> orphanSweep = sweepOrphanUserExtensions().onErrorReturn(0);
        return Flux.concat(providerSweeps, orphanSweep);
    }

    /**
     * 按配置低频巡检不支持续期的活跃账号绑定（默认关闭，仅显式开启后执行）。
     * 每轮每音源最多探测 {@value #MAX_PROBES_PER_PROVIDER_PER_SWEEP} 条，带随机抖动避开整点齐发，
     * 遇瞬时故障退避 30 分钟且不误标失效。
     */
    Mono<Integer> probeStaleNonRefreshableBindings(MusicProvider provider) {
        if (provider == null || client == null || secretStore == null || clock == null) {
            return Mono.just(0);
        }
        if (!Operation.PROFILE.supportedBy(provider)) {
            return Mono.just(0);
        }
        var library = provider.capability(LibraryReadCapability.class).orElse(null);
        var auth = provider.capability(AuthCapability.class).orElse(null);
        if (library == null || auth == null || auth.supportsCredentialRefresh()) {
            return Mono.just(0);
        }
        return settings.notifications().flatMap(cfg -> {
            int intervalHours = cfg.backgroundProbeIntervalHours();
            if (intervalHours <= 0) {
                return Mono.just(0);
            }
            Duration baseInterval = Duration.ofHours(intervalHours);
            String providerId = provider.descriptor().id();
            Instant now = clock.now();
            probeBackoff.entrySet().removeIf(entry -> !now.isBefore(entry.getValue()));
            return poolService.getOrCreatePool(providerId)
                .flatMapMany(pool -> {
                    var spec = pool.getSpec();
                    if (!spec.isEnabled()) {
                        return Flux.empty();
                    }
                    return Flux.fromIterable(spec.getBindings().entrySet())
                        .filter(entry -> isProbeCandidate(providerId, entry.getKey(), entry.getValue(), now, baseInterval))
                        .take(MAX_PROBES_PER_PROVIDER_PER_SWEEP)
                        .concatMap(entry -> probeSingleBinding(provider, library, entry.getKey(), entry.getValue()));
                })
                .reduce(0, Integer::sum);
        });
    }

    private boolean isProbeCandidate(
        String providerId,
        String ownerKey,
        Binding binding,
        Instant now,
        Duration baseInterval
    ) {
        if (ownerKey == null || binding == null || binding.getStatus() != BindingStatus.ACTIVE) {
            return false;
        }
        Instant lastVerified = firstNonNull(binding.getVerifiedAt(), binding.getRefreshedAt(), binding.getBoundAt());
        Duration effectiveInterval = baseInterval.plusMinutes(jitterMinutes(binding.getBindingId()));
        if (lastVerified == null || now.isBefore(lastVerified.plus(effectiveInterval))) {
            return false;
        }
        Instant blockedUntil = probeBackoff.get(backoffKey(providerId, ownerKey, binding.getBindingId()));
        return blockedUntil == null || !now.isBefore(blockedUntil);
    }

    static int jitterMinutes(String bindingId) {
        return bindingId == null ? 0 : Math.floorMod(bindingId.hashCode(), MAX_JITTER_MINUTES);
    }

    private Mono<Integer> probeSingleBinding(
        MusicProvider provider,
        LibraryReadCapability library,
        String ownerKey,
        Binding binding
    ) {
        String providerId = provider.descriptor().id();
        String key = backoffKey(providerId, ownerKey, binding.getBindingId());
        String username = BindingNotificationService.usernameFromOwnerKey(ownerKey);
        if (username == null || username.isBlank()) {
            return Mono.just(0);
        }
        return client.fetch(User.class, username)
            .filter(user -> isMatchingActiveUser(user, ownerKey))
            .flatMap(user -> resolveProbeServerBaseUrl(providerId, binding.getServerId())
                .flatMap(baseUrl -> secretStore.read(binding.getSecretName(), providerId, "cred", ownerKey)
                    .map(V1SecretStore.DecryptedSecret::fields)
                    .flatMap(credFields -> {
                        Mono<Map<String, String>> devMono = (binding.getDeviceSecretName() == null
                            || binding.getDeviceSecretName().isBlank())
                            ? Mono.just(Map.of())
                            : secretStore.read(binding.getDeviceSecretName(), providerId, "device", ownerKey)
                                .map(V1SecretStore.DecryptedSecret::fields)
                                .defaultIfEmpty(Map.of());
                        String resolvedUrl = baseUrl.isEmpty() ? null : baseUrl;
                        return devMono.flatMap(devFields -> {
                            var ctx = CallerContext.user(ownerKey, binding.getBindingId(), binding.getServerId(),
                                resolvedUrl, null, credFields, devFields);
                            return library.getProfile(ctx).timeout(PROBE_TIMEOUT);
                        });
                    })
                    .switchIfEmpty(Mono.defer(() -> markExpiredAndNotify(provider, ownerKey, binding)
                        .then(Mono.empty())))
                    .flatMap(profile -> {
                        String expected = binding.getAccountId();
                        if (profile == null || profile.accountId() == null || profile.accountId().isBlank()
                            || expected != null && !expected.isBlank() && !expected.equals(profile.accountId())) {
                            probeBackoff.put(key, clock.now().plus(TRANSIENT_PROBE_BACKOFF));
                            return Mono.just(0);
                        }
                        ProfileSummary summary = new ProfileSummary();
                        summary.setNickname(profile.nickname());
                        summary.setAvatarUrl(profile.avatarUrl());
                        probeBackoff.remove(key);
                        return poolService.recordBindingVerified(
                            providerId, ownerKey, binding.getBindingId(), summary, Duration.ZERO)
                            .thenReturn(1);
                    })
                    .onErrorResume(error -> {
                        if (error instanceof MusicException musicError
                            && musicError.errorCode() == MusicErrorCode.REBIND_REQUIRED) {
                            probeBackoff.remove(key);
                            return markExpiredAndNotify(provider, ownerKey, binding).thenReturn(1);
                        }
                        probeBackoff.put(key, clock.now().plus(TRANSIENT_PROBE_BACKOFF));
                        return Mono.just(0);
                    })))
            .defaultIfEmpty(0);
    }

    private Mono<String> resolveProbeServerBaseUrl(String providerId, String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return Mono.just("");
        }
        return client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
            .filter(def -> def.getSpec() != null && !def.getSpec().isRetired()
                && providerId.equals(def.getSpec().getProviderId())
                && def.getSpec().getBaseUrl() != null && !def.getSpec().getBaseUrl().isBlank())
            .map(def -> def.getSpec().getBaseUrl());
    }

    private Mono<Void> markExpiredAndNotify(MusicProvider provider, String ownerKey, Binding binding) {
        return poolService.requireRebindIfCurrent(provider.descriptor().id(), ownerKey, binding)
            .flatMap(transitioned -> transitioned && notifications != null
                ? notifications.notifyBindingExpired(provider, ownerKey, binding)
                : Mono.empty());
    }

    private static boolean isMatchingActiveUser(User user, String ownerKey) {
        if (user == null || user.getMetadata() == null || user.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        if (user.getSpec() != null && Boolean.TRUE.equals(user.getSpec().getDisabled())) {
            return false;
        }
        try {
            return AccountPoolService.deriveOwnerKey(user).equals(ownerKey);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static Instant firstNonNull(Instant a, Instant b, Instant c) {
        if (a != null) return a;
        if (b != null) return b;
        return c;
    }

    private static String backoffKey(String providerId, String ownerKey, String bindingId) {
        return providerId + "|" + ownerKey + "|" + bindingId;
    }

    /**
     * 回收孤立用户 Extension：当对应 Halo {@link run.halo.app.core.extension.User} 已不存在、已标记 {@code deletionTimestamp}，
     * 或 {@code creationTimestamp} 与 {@code ownerKey}（{@code username#creationTimestamp}）不一致时，
     * 删除其 {@code ClientConfigExtension}（仅 {@code purpose=config-user}）及 4 类个人资料库分片。
     *
     * <p>每轮对各类数据推进一页。失败的分片保留至后续扫描，清理完后再移除对应清单。
     */
    public Mono<Integer> sweepOrphanUserExtensions() {
        if (orphanSweep == null) {
            return Mono.just(0);
        }
        return orphanSweep.run();
    }

    private Mono<Integer> drainServerUntilEmpty(String providerId, String serverId, int maxRounds) {
        if (maxRounds <= 0) return Mono.just(0);
        return poolService.drainRetiredServerBatch(providerId, serverId, RETIRE_BATCH_SIZE)
            .flatMap(n -> n < RETIRE_BATCH_SIZE
                ? Mono.just(n)
                : drainServerUntilEmpty(providerId, serverId, maxRounds - 1).map(rest -> n + rest));
    }
}
