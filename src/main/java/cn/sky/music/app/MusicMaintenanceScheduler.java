package cn.sky.music.app;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.ProviderAccountPool.ServerStatus;
import cn.sky.music.spi.MusicProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 周期性后台维护调度器：
 * <ul>
 *   <li>清理各音源本节点过期实时登录会话（如 QQ MQTT-over-WS 扫码句柄）；</li>
 *   <li>推进已退役 NAS 服务器的分批撤销清理，直至无残余绑定/预留；</li>
 *   <li>扫描并回收超期孤立临时 Secret（{@code sweepStaleEphemeralSecrets}）；</li>
 *   <li>推进各音源 {@code pendingSecretDeletes} 软删确认销账，防止待删槽位堆积。</li>
 * </ul>
 */
@Slf4j
@Component
public class MusicMaintenanceScheduler {

    private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(60);
    private static final int RETIRE_BATCH_SIZE = 50;

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private Disposable task;

    public MusicMaintenanceScheduler(ProviderRegistry registry, AccountPoolService poolService) {
        this.registry = registry;
        this.poolService = poolService;
    }

    @PostConstruct
    void start() {
        task = Flux.interval(SWEEP_INTERVAL, SWEEP_INTERVAL)
            .concatMap(tick -> runOnce().onErrorResume(err -> {
                log.warn("[music-v1] Maintenance sweep error ({})", err.getClass().getSimpleName());
                return Flux.empty();
            }))
            .subscribe();
    }

    @PreDestroy
    void stop() {
        if (task != null && !task.isDisposed()) {
            task.dispose();
        }
    }

    Flux<Integer> runOnce() {
        return Flux.fromIterable(registry.all())
            .concatMap(provider -> {
                String providerId = provider.descriptor().id();
                provider.capability(MusicProvider.AuthCapability.class)
                    .ifPresent(auth -> {
                        int purged = auth.purgeExpiredSessions();
                        if (purged > 0) {
                            log.debug("[music-v1] Purged {} expired auth sessions for {}", purged, providerId);
                        }
                    });
                Mono<Integer> drainRetired = poolService.getOrCreatePool(providerId)
                    .flatMapMany(pool -> {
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
    }

    private Mono<Integer> drainServerUntilEmpty(String providerId, String serverId, int maxRounds) {
        if (maxRounds <= 0) return Mono.just(0);
        return poolService.drainRetiredServerBatch(providerId, serverId, RETIRE_BATCH_SIZE)
            .flatMap(n -> n < RETIRE_BATCH_SIZE
                ? Mono.just(n)
                : drainServerUntilEmpty(providerId, serverId, maxRounds - 1).map(rest -> n + rest));
    }
}
