package cn.sky.ncm.ai;

import cn.sky.ncm.security.SecretStore;
import cn.sky.ncm.setting.ToolSettingsService;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
class MusicAiBudget {
    private static final int USER_REQUESTS_PER_MINUTE = 8;
    private static final int SITE_REQUESTS_PER_MINUTE = 30;
    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    static final String LEDGER = "plugin-ncm-music-ai-budget";
    private static final String PURPOSE = "music-ai-budget";
    private static final ZoneId DAY_ZONE = ZoneId.of("Asia/Shanghai");

    private final ReactiveExtensionClient client;
    private final ToolSettingsService settings;
    private final Clock clock;
    private final Semaphore concurrent = new Semaphore(2);
    private final Map<String, Integer> countByUser = new HashMap<>();
    private long windowStart = System.nanoTime();
    private int siteCount;

    @Autowired
    MusicAiBudget(ReactiveExtensionClient client, ToolSettingsService settings) {
        this(client, settings, Clock.system(DAY_ZONE));
    }

    MusicAiBudget(ReactiveExtensionClient client, ToolSettingsService settings, Clock clock) {
        this.client = client;
        this.settings = settings;
        this.clock = clock.withZone(DAY_ZONE);
    }

    <T> Mono<T> run(String username, Supplier<Mono<T>> request) {
        return Mono.defer(() -> {
            if (!concurrent.tryAcquire()) {
                return busy();
            }
            if (!take(username)) {
                concurrent.release();
                return busy();
            }
            return reserveDaily().then(Mono.defer(request)).doFinally(ignored -> concurrent.release());
        });
    }

    private Mono<Void> reserveDaily() {
        return Mono.defer(settings::current)
            .switchIfEmpty(Mono.error(() -> new IllegalStateException("音乐 AI 设置暂不可用")))
            .flatMap(config -> {
                var ai = config.ai();
                if (!Boolean.TRUE.equals(ai.enabled())) return Mono.error(new IllegalStateException("音乐 AI 已停用"));
                int limit = ai.dailyCallLimit();
                return limit == 0 ? Mono.<Void>empty() : reserveDaily(limit);
            })
            .timeout(Duration.ofSeconds(4))
            .onErrorMap(error -> !(error instanceof DailyLimitReached), error ->
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "音乐 AI 额度暂不可用，请稍后再试", error));
    }

    private Mono<Void> reserveDaily(int limit) {
        return Mono.defer(() -> client.fetch(ConfigMap.class, LEDGER)
                .switchIfEmpty(Mono.defer(() -> client.create(newLedger())))
                .flatMap(ledger -> increment(ledger, limit)))
            .switchIfEmpty(Mono.error(() -> new IllegalStateException("音乐 AI 额度写入未确认")))
            .retryWhen(Retry.backoff(3, Duration.ofMillis(25)).filter(MusicAiBudget::writeConflict))
            .then();
    }

    private ConfigMap newLedger() {
        var metadata = new Metadata();
        metadata.setName(LEDGER);
        metadata.setLabels(Map.of(SecretStore.LABEL_PLUGIN, SecretStore.PLUGIN_NAME,
            SecretStore.LABEL_PURPOSE, PURPOSE));
        var ledger = new ConfigMap();
        ledger.setMetadata(metadata);
        ledger.setData(Map.of("day", LocalDate.now(clock).toString(), "used", "0"));
        return ledger;
    }

    private Mono<ConfigMap> increment(ConfigMap ledger, int limit) {
        if (!SecretStore.ownedConfigMap(ledger)
            || !PURPOSE.equals(ledger.getMetadata().getLabels().get(SecretStore.LABEL_PURPOSE))
            || ledger.getMetadata().getVersion() == null || ledger.getMetadata().getDeletionTimestamp() != null) {
            throw new IllegalStateException("音乐 AI 额度资源归属或版本无效");
        }
        var data = ledger.getData();
        var day = LocalDate.parse(data.get("day"));
        int used = Integer.parseInt(data.get("used"));
        var today = LocalDate.now(clock);
        if (day.isAfter(today) || used < 0) {
            throw new IllegalStateException("音乐 AI 额度日期或计数无效");
        }
        if (day.isBefore(today)) used = 0;
        if (used >= limit) return Mono.error(new DailyLimitReached(today));
        ledger.setData(Map.of("day", today.toString(), "used", Integer.toString(used + 1)));
        return client.update(ledger);
    }

    private static boolean writeConflict(Throwable error) {
        // Halo 创建同名资源时会把 DuplicateKeyException 包在 DuplicateNameException 中。
        return error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException
            || error.getCause() instanceof DuplicateKeyException;
    }

    private static final class DailyLimitReached extends ResponseStatusException {
        DailyLimitReached(LocalDate today) {
            super(HttpStatus.TOO_MANY_REQUESTS, "本站今日音乐 AI 调用已达上限，请在北京时间次日零点后再试");
            getBody().setProperty("code", "MUSIC_AI_DAILY_LIMIT");
            getBody().setProperty("retryAt", today.plusDays(1).atStartOfDay(DAY_ZONE).toInstant().toString());
        }
    }

    private synchronized boolean take(String username) {
        long now = System.nanoTime();
        if (now - windowStart >= WINDOW) {
            windowStart = now;
            countByUser.clear();
            siteCount = 0;
        }
        int userCount = countByUser.getOrDefault(username, 0);
        if (siteCount >= SITE_REQUESTS_PER_MINUTE || userCount >= USER_REQUESTS_PER_MINUTE) {
            return false;
        }
        siteCount++;
        countByUser.put(username, userCount + 1);
        return true;
    }

    private static <T> Mono<T> busy() {
        return Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "AI 请求较多，请稍后再试"));
    }
}
