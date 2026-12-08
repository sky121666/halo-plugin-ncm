package cn.sky.music.app;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.spi.MusicProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/**
 * 周期性后台维护调度器：
 * <ul>
 *   <li>每 60 秒推进各音源 {@code pendingSecretDeletes} 软删确认销账，防止待删槽位长期堆积；</li>
 *   <li>清理各音源本节点过期实时登录会话（如 QQ MQTT-over-WS 扫码句柄）。</li>
 * </ul>
 */
@Slf4j
@Component
public class MusicMaintenanceScheduler {

    private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(60);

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
            .flatMap(tick -> runOnce())
            .subscribe(
                null,
                err -> log.warn("[music-v1] Maintenance sweep loop terminated unexpectedly: {}", err.getMessage()));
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
                provider.capability(MusicProvider.AuthCapability.class)
                    .ifPresent(auth -> {
                        int purged = auth.purgeExpiredSessions();
                        if (purged > 0) {
                            log.debug("[music-v1] Purged {} expired auth sessions for {}", purged, provider.descriptor().id());
                        }
                    });
                return poolService.drainPendingSecretDeletes(provider.descriptor().id())
                    .doOnNext(drained -> {
                        if (drained > 0) {
                            log.debug("[music-v1] Drained {} deleted v1 secrets for {}", drained, provider.descriptor().id());
                        }
                    })
                    .onErrorReturn(0);
            });
    }
}
