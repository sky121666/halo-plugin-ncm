package cn.sky.music.app;

import cn.sky.music.core.GenerationLabels;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.ClientConfigExtension;
import cn.sky.music.core.model.UserLibraryManifest;
import cn.sky.music.core.model.UserLibraryNotes;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.model.UserLibraryScratchpad;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.ProviderAccountPool.ServerStatus;
import cn.sky.music.spi.MusicProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 周期性后台维护调度器：
 * <ul>
 *   <li>清理各音源本节点过期实时登录会话（如 QQ MQTT-over-WS 扫码句柄）；</li>
 *   <li>推进已退役 NAS 服务器的分批撤销清理，直至无残余绑定/预留；</li>
 *   <li>扫描并回收超期孤立临时 Secret（{@code sweepStaleEphemeralSecrets}）；</li>
 *   <li>推进各音源 {@code pendingSecretDeletes} 软删确认销账，防止待删槽位堆积；</li>
 *   <li>回收已删除或重建同名代次 Halo {@link User} 遗留的个人偏好配置与个人资料库分片 Extension。</li>
 * </ul>
 */
@Slf4j
@Component
public class MusicMaintenanceScheduler {

    private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(60);
    private static final int RETIRE_BATCH_SIZE = 50;

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final ReactiveExtensionClient client;
    private Disposable task;

    public MusicMaintenanceScheduler(ProviderRegistry registry, AccountPoolService poolService) {
        this(registry, poolService, (ReactiveExtensionClient) null);
    }

    @Autowired
    public MusicMaintenanceScheduler(
        ProviderRegistry registry,
        AccountPoolService poolService,
        ObjectProvider<ReactiveExtensionClient> clientProvider
    ) {
        this(registry, poolService, clientProvider == null ? null : clientProvider.getIfAvailable());
    }

    public MusicMaintenanceScheduler(
        ProviderRegistry registry,
        AccountPoolService poolService,
        ReactiveExtensionClient client
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.client = client;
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
                return Mono.zip(drainRetired, sweepEphemeral, drainDeletes)
                    .map(t -> t.getT1() + t.getT2() + t.getT3())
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
     * 回收孤立用户 Extension：当对应 Halo {@link User} 已不存在、已标记 {@code deletionTimestamp}，
     * 或 {@code creationTimestamp} 与 {@code ownerKey}（{@code username#creationTimestamp}）不一致时，
     * 删除其 {@code ClientConfigExtension}（仅 {@code purpose=config-user}）及 4 类个人资料库分片。
     */
    public Mono<Integer> sweepOrphanUserExtensions() {
        if (client == null) {
            return Mono.just(0);
        }
        var libraryStore = new LibraryShardStore(client);
        record OwnedExt(String ownerKey, Extension ext) {
        }

        Flux<OwnedExt> userConfigs = client
            .listAll(ClientConfigExtension.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(e -> e.getMetadata() != null
                && e.getMetadata().getDeletionTimestamp() == null
                && GenerationLabels.isOwnedV1(e.getMetadata().getLabels())
                && "config-user".equals(e.getMetadata().getLabels().get(GenerationLabels.LABEL_PURPOSE))
                && e.getSpec() != null
                && e.getSpec().getOwnerKey() != null
                && !e.getSpec().getOwnerKey().isBlank())
            .map(e -> new OwnedExt(e.getSpec().getOwnerKey(), e));

        Flux<OwnedExt> manifests = listOwned(UserLibraryManifest.class,
            e -> e.getSpec() == null ? null : e.getSpec().getOwnerKey())
            .map(e -> new OwnedExt(e.getKey(), e.getValue()));
        Flux<OwnedExt> playlists = listOwned(UserLibraryPlaylist.class,
            e -> e.getSpec() == null ? null : e.getSpec().getOwnerKey())
            .map(e -> new OwnedExt(e.getKey(), e.getValue()));
        Flux<OwnedExt> scratchpads = listOwned(UserLibraryScratchpad.class,
            e -> e.getSpec() == null ? null : e.getSpec().getOwnerKey())
            .map(e -> new OwnedExt(e.getKey(), e.getValue()));
        Flux<OwnedExt> notes = listOwned(UserLibraryNotes.class,
            e -> e.getSpec() == null ? null : e.getSpec().getOwnerKey())
            .map(e -> new OwnedExt(e.getKey(), e.getValue()));

        return Flux.concat(userConfigs, manifests, playlists, scratchpads, notes)
            .collectList()
            .flatMap(items -> {
                if (items.isEmpty()) {
                    return Mono.just(0);
                }
                Map<String, List<Extension>> byOwner = new LinkedHashMap<>();
                for (OwnedExt item : items) {
                    byOwner.computeIfAbsent(item.ownerKey(), k -> new ArrayList<>()).add(item.ext());
                }
                return Flux.fromIterable(byOwner.entrySet())
                    .concatMap(entry -> isOrphanOwnerKey(entry.getKey())
                        .flatMap(orphan -> {
                            if (!orphan) {
                                return libraryStore.sweepUnreferenced(entry.getKey(), entry.getValue(), Instant.now());
                            }
                            return Flux.fromIterable(entry.getValue())
                                .concatMap(ext -> client.delete(ext)
                                    .thenReturn(1)
                                    .onErrorReturn(0))
                                .reduce(0, Integer::sum);
                        }))
                    .reduce(0, Integer::sum)
                    .doOnNext(count -> {
                        if (count > 0) {
                            log.debug("[music-v1] Swept {} orphaned user extensions", count);
                        }
                    });
            });
    }

    private <E extends Extension> Flux<Map.Entry<String, Extension>> listOwned(
        Class<E> type,
        Function<E, String> ownerKeyExtractor
    ) {
        return client.listAll(type, ListOptions.builder().build(), Sort.unsorted())
            .filter(e -> e.getMetadata() != null
                && e.getMetadata().getDeletionTimestamp() == null
                && GenerationLabels.isOwnedV1(e.getMetadata().getLabels()))
            .mapNotNull(e -> {
                String ok = ownerKeyExtractor.apply(e);
                return (ok == null || ok.isBlank()) ? null : Map.entry(ok, (Extension) e);
            });
    }

    /** 仅当明确确认用户不存在/已软删/代次不匹配时返回 {@code true}；格式异常或瞬时查询错误 fail-safe 返回 {@code false}。 */
    private Mono<Boolean> isOrphanOwnerKey(String ownerKey) {
        int sep = ownerKey.lastIndexOf('#');
        if (sep <= 0 || sep >= ownerKey.length() - 1) {
            log.debug("[music-v1] Skipping malformed ownerKey during orphan sweep");
            return Mono.just(false);
        }
        String username = ownerKey.substring(0, sep);
        return client.fetch(User.class, username)
            .map(user -> {
                var md = user.getMetadata();
                if (md == null || md.getDeletionTimestamp() != null) {
                    return true;
                }
                if (md.getCreationTimestamp() == null) {
                    return false;
                }
                String liveOwnerKey = md.getName() + "#" + md.getCreationTimestamp().toString();
                return !ownerKey.equals(liveOwnerKey);
            })
            .defaultIfEmpty(true)
            .onErrorReturn(false);
    }

    private Mono<Integer> drainServerUntilEmpty(String providerId, String serverId, int maxRounds) {
        if (maxRounds <= 0) return Mono.just(0);
        return poolService.drainRetiredServerBatch(providerId, serverId, RETIRE_BATCH_SIZE)
            .flatMap(n -> n < RETIRE_BATCH_SIZE
                ? Mono.just(n)
                : drainServerUntilEmpty(providerId, serverId, maxRounds - 1).map(rest -> n + rest));
    }
}
