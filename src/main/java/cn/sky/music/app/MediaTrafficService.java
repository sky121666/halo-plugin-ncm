package cn.sky.music.app;

import cn.sky.music.app.dto.MusicApiDtos.TrafficRow;
import cn.sky.music.app.dto.MusicApiDtos.TrafficSummary;
import cn.sky.music.core.GenerationLabels;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceRef;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/** 秒级曲线只在本节点维护。共享存储仅保留按音源、类型汇总的自然日/月字节数。 */
@Component
public class MediaTrafficService {

    private static final Logger LOG = LoggerFactory.getLogger(MediaTrafficService.class);
    private static final String NAME = "music-v1-media-traffic";
    private static final String PURPOSE = "media-traffic";
    private static final int RECENT_SECONDS = 60;
    private static final int RATE_SECONDS = 5;
    private static final int MAX_ROWS = 96;
    private static final int MAX_WRITERS = 1024;
    private static final Set<String> KINDS = Set.of("AUDIO", "CLOUD", "COVER");
    private static final Duration FLUSH_INTERVAL = Duration.ofSeconds(45);
    private static final Duration CACHE_TTL = Duration.ofSeconds(15);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(4);
    private static final Duration TAIL_DELAY = Duration.ofMillis(250);

    private enum Phase { RUNNING, STOPPING, STOPPED }

    private final MusicProvider.MusicClock clock;
    private final ReactiveExtensionClient client;
    private final ZoneId zone = ZoneId.systemDefault();
    private final Map<Key, Meter> meters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Meter[]> metersByProvider = new ConcurrentHashMap<>();
    private final String writer = UUID.randomUUID() + ":";
    private Disposable timer;

    // 独立于共享存储同步锁。旧响应只登记补写请求，不在媒体线程执行存储操作。
    private volatile Phase phase = Phase.RUNNING;
    private final Object tailLock = new Object();
    private volatile Mono<Void> draining;
    private boolean requested;
    private Disposable lateTimer;

    // 同一时刻至多一次共享读/写。发布历史和扣除已确认增量须对 snapshot 原子可见。
    private Mono<Void> active;
    private Instant refreshed;
    private Instant lastWarning;
    private Map<Key, Amount> history;
    private Batch pending;
    private long sequence;

    public MediaTrafficService(MusicProvider.MusicClock clock, ReactiveExtensionClient client) {
        this.clock = clock;
        this.client = client;
    }

    @PostConstruct
    void start() {
        timer = Mono.delay(FLUSH_INTERVAL).then(flush()).repeat().subscribe();
    }

    @PreDestroy
    void stop() {
        phase = Phase.STOPPING;
        if (timer != null) timer.dispose();
        try {
            drain().block(SHUTDOWN_TIMEOUT);
        } catch (RuntimeException e) {
            LOG.warn("[music-v1] Traffic shutdown flush failed ({})", e.getClass().getSimpleName());
        } finally {
            phase = Phase.STOPPED;
        }
    }

    private static int kindIndex(String kind) {
        if (kind.length() == 5) {
            char c0 = kind.charAt(0);
            if (c0 == 'A' && "AUDIO".equals(kind)) return 0;
            if (c0 == 'C') {
                if ("CLOUD".equals(kind)) return 1;
                if ("COVER".equals(kind)) return 2;
            }
        }
        return -1;
    }

    public void record(String provider, String kind, int bytes) {
        if (bytes <= 0 || provider == null || kind == null) return;
        int kindIdx = kindIndex(kind);
        if (kindIdx < 0) return;
        Meter[] slots = metersByProvider.get(provider);
        Meter meter = slots != null ? slots[kindIdx] : null;
        if (meter == null) {
            var key = new Key(provider, kind);
            if (!key.valid()) return;
            synchronized (meters) {
                if (meters.size() >= MAX_ROWS && !meters.containsKey(key)) return;
                meter = meters.computeIfAbsent(key, ignored -> new Meter());
                Meter[] row = metersByProvider.computeIfAbsent(provider, ignored -> new Meter[3]);
                row[kindIdx] = meter;
            }
        }
        meter.add(bytes);
        if (phase != Phase.RUNNING) {
            // 封面是单块响应。跨重载的长音频仍按原周期合并，结束时提前补写。
            if (kindIdx == 2) streamFinished();
            else scheduleLateFlush();
        }
    }

    private void scheduleLateFlush() {
        synchronized (tailLock) {
            if (lateTimer == null) {
                lateTimer = Mono.delay(FLUSH_INTERVAL).subscribe(ignored -> streamFinished());
            }
        }
    }

    void streamFinished() {
        if (phase != Phase.RUNNING) drain();
    }

    // 关闭线程与旧响应共用一次补写，慢写期间的结束信号合并为一次请求。
    private Mono<Void> drain() {
        Mono<Void> task;
        synchronized (tailLock) {
            cancelLateTimer();
            if (draining != null) {
                requested = true;
                return draining;
            }
            task = flush()
                .then(Mono.defer(() -> dirty()
                    ? flush().delaySubscription(TAIL_DELAY).repeat(this::continueShutdown).then()
                    : Mono.empty()))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnTerminate(this::drained)
                .cache();
            draining = task;
        }
        task.subscribe();
        return task;
    }

    // 首次补写也可重试未确认的批次。之后仅在关闭期限内、上次成功且又收到字节时继续。
    private synchronized boolean continueShutdown() {
        return phase == Phase.STOPPING && history != null && pending == null && dirty();
    }

    private void cancelLateTimer() {
        if (lateTimer != null) {
            lateTimer.dispose();
            lateTimer = null;
        }
    }

    private void drained() {
        boolean again;
        synchronized (tailLock) {
            draining = null;
            boolean remaining = dirty();
            if (!remaining) cancelLateTimer();
            again = requested && remaining;
            requested = false;
        }
        if (again) streamFinished();
    }

    public Mono<TrafficSummary> snapshot() {
        return Mono.defer(() -> {
            // 已停止的实例在读最终累计值前等待已发起的补写，正常查询仍优先使用缓存。
            var tail = phase == Phase.STOPPED ? draining : null;
            return tail == null ? sync(false) : tail.then(Mono.defer(() -> sync(false)));
        }).then(Mono.fromSupplier(this::summary));
    }

    private synchronized TrafficSummary summary() {
        if (history == null) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Traffic history unavailable");
        }
        Instant now = clock.now();
        LocalDate date = LocalDate.ofInstant(now, zone);
        var rows = new ArrayList<TrafficRow>();
        history.forEach((key, value) -> {
            Meter meter = meters.get(key);
            if (meter != null) {
                meter.append(rows, key, now.getEpochSecond(), date, value);
            } else if (value.month(date) > 0) {
                rows.add(new TrafficRow(key.provider, key.kind, 0, value.day(date), value.month(date),
                    java.util.Collections.nCopies(RECENT_SECONDS, 0L)));
            }
        });
        meters.forEach((key, meter) -> {
            if (!history.containsKey(key)) meter.append(rows, key, now.getEpochSecond(), date, null);
        });
        rows.sort(Comparator.comparing(TrafficRow::provider).thenComparing(TrafficRow::kind));
        return new TrafficSummary(zone.getId(), RATE_SECONDS, List.copyOf(rows));
    }

    Mono<Void> flush() {
        return Mono.defer(() -> sync(true));
    }

    private synchronized Mono<Void> sync(boolean write) {
        Instant now = clock.now();
        if (!write && refreshed != null && !now.isBefore(refreshed) && now.isBefore(refreshed.plus(CACHE_TTL))) {
            return Mono.empty();
        }
        if (active != null) return write ? active.then(flush()) : active;
        if (write && pending == null && !dirty()) return Mono.empty();

        // 上一批结果不确定时先确认该批，再保存失败期间的新流量。
        Mono<Void> work = exchange(write);
        if (write && pending != null) {
            work = work.then(Mono.defer(() -> dirty() ? exchange(true) : Mono.empty()));
        }
        active = work.timeout(Duration.ofSeconds(3))
            .onErrorResume(this::failed)
            .doOnTerminate(this::finished)
            .cache();
        return active;
    }

    private boolean dirty() {
        return meters.values().stream().anyMatch(Meter::dirty);
    }

    private synchronized Mono<Void> failed(Throwable error) {
        // 读失败也缓存 15 秒，但不能把不可用的历史当作零。单纯写失败仍可展示本地增量。
        if (refreshed == null) history = null;
        Instant now = clock.now();
        if (lastWarning == null || !now.isBefore(lastWarning.plusSeconds(300))) {
            LOG.warn("[music-v1] Traffic sync failed ({})", error.getClass().getSimpleName());
            lastWarning = now;
        }
        return Mono.empty();
    }

    private synchronized void finished() {
        active = null;
        refreshed = clock.now();
    }

    private Mono<Void> exchange(boolean write) {
        return Mono.defer(() -> {
            synchronized (this) {
                refreshed = null;
            }
            return client.fetch(ConfigMap.class, NAME)
                .switchIfEmpty(Mono.fromSupplier(MediaTrafficService::emptyConfig))
                .flatMap(config -> merge(config, write));
        }).retryWhen(Retry.backoff(6, Duration.ofMillis(10)).filter(UserLibraryService::isConcurrencyConflict));
    }

    private Mono<Void> merge(ConfigMap config, boolean write) {
        var metadata = config.getMetadata();
        if (!GenerationLabels.isOwnedV1(metadata.getLabels())
            || !PURPOSE.equals(metadata.getLabels().get(GenerationLabels.LABEL_PURPOSE))
            || metadata.getDeletionTimestamp() != null) {
            return Mono.error(new IllegalStateException("Unexpected traffic ConfigMap"));
        }
        var totals = new HashMap<Key, Amount>();
        var receipts = new ArrayList<String>();
        Map<String, String> existingData = config.getData();
        if (existingData != null) {
            existingData.forEach((name, value) -> {
                if ("receipts".equals(name)) {
                    receipts.addAll(Arrays.asList(value.split(",", MAX_WRITERS + 1)));
                    if (receipts.size() > MAX_WRITERS) throw new IllegalArgumentException("Invalid receipt count");
                    return;
                }
                String[] parts = name.split("\\.", 2);
                if (parts.length != 2) throw new IllegalArgumentException("Invalid traffic key");
                Key key = new Key(parts[0], parts[1]);
                if (!key.valid() || totals.size() >= MAX_ROWS) throw new IllegalArgumentException("Invalid traffic key");
                String[] fields = value.split(",", 3);
                if (fields.length != 3) throw new IllegalArgumentException("Invalid traffic totals");
                totals.put(key, new Amount(LocalDate.parse(fields[0]),
                    Long.parseLong(fields[1]), Long.parseLong(fields[2])));
            });
        }
        Batch batch = reconcile(totals, receipts, write);
        if (batch == null) return Mono.empty();

        LocalDate date = LocalDate.ofInstant(clock.now(), zone);
        var merged = new HashMap<>(totals);
        batch.deltas.forEach((key, delta) -> merged.merge(key, delta, Amount::plus));
        merged.values().removeIf(value -> value.date.isBefore(date.withDayOfMonth(1)));
        if (merged.size() > MAX_ROWS) return Mono.error(new IllegalStateException("Traffic rows exceeded"));

        var data = new HashMap<String, String>();
        merged.forEach((key, value) -> data.put(key.provider + "." + key.kind,
            value.date + "," + value.today + "," + value.month));
        // 同一进程只留最新回执。即使写成功后连接断开，重新读取也能识别已提交批次。
        receipts.removeIf(token -> token.startsWith(writer));
        receipts.addFirst(batch.token);
        data.put("receipts", String.join(",", receipts.subList(0, Math.min(MAX_WRITERS, receipts.size()))));
        config.setData(data);
        return (metadata.getVersion() == null ? client.create(config) : client.update(config))
            .switchIfEmpty(Mono.error(new IllegalStateException("Missing traffic write result")))
            .doOnNext(saved -> reconcile(merged, receipts, false))
            .then();
    }

    private synchronized Batch reconcile(Map<Key, Amount> totals, List<String> receipts, boolean write) {
        history = totals;
        refreshed = clock.now();
        if (pending != null && receipts.contains(pending.token)) {
            pending.deltas.forEach((key, delta) -> meters.get(key).acknowledge(delta));
            pending = null;
        }
        if (!write) return null;
        if (pending == null) {
            var deltas = new HashMap<Key, Amount>();
            meters.forEach((key, meter) -> {
                Amount amount = meter.amount();
                if (amount.month > 0) deltas.put(key, amount);
            });
            if (!deltas.isEmpty()) pending = new Batch(writer + ++sequence, deltas);
        }
        return pending;
    }

    private static ConfigMap emptyConfig() {
        var config = new ConfigMap();
        var metadata = new Metadata();
        metadata.setName(NAME);
        metadata.setLabels(Map.of(
            GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME,
            GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1,
            GenerationLabels.LABEL_PURPOSE, PURPOSE));
        config.setMetadata(metadata);
        config.setData(Map.of());
        return config;
    }

    private record Key(String provider, String kind) {
        boolean valid() {
            return KINDS.contains(kind) && ResourceRef.PROVIDER_ID_PATTERN.matcher(provider).matches()
                && !ResourceRef.RESERVED_PROVIDER_IDS.contains(provider);
        }
    }

    private record Batch(String token, Map<Key, Amount> deltas) {
    }

    private record Amount(LocalDate date, long today, long month) {
        Amount {
            if (today < 0 || month < today) throw new IllegalArgumentException("Invalid traffic totals");
        }

        long day(LocalDate on) {
            return date.equals(on) ? today : 0;
        }

        long month(LocalDate on) {
            return date.getYear() == on.getYear() && date.getMonthValue() == on.getMonthValue() ? month : 0;
        }

        Amount plus(Amount other) {
            LocalDate on = date.isAfter(other.date) ? date : other.date;
            return new Amount(on, day(on) + other.day(on), month(on) + other.month(on));
        }
    }

    private static final class Slot {
        final long second;
        final LocalDate date;
        final LongAdder bytes = new LongAdder();

        Slot(long second, LocalDate date) {
            this.second = second;
            this.date = date;
        }
    }

    private static boolean sameYearMonth(LocalDate a, LocalDate b) {
        return a.getYear() == b.getYear() && a.getMonthValue() == b.getMonthValue();
    }

    /** 热路径单 LongAdder 无锁计数，冷路径从同一快照计算 today/month/recent，保证并发读写严格一致。 */
    private final class Meter {
        private final Slot[] slots = new Slot[RECENT_SECONDS];
        private LocalDate date = LocalDate.MIN;
        private long closedToday;
        private long closedMonth;
        private volatile Slot active;

        void add(int count) {
            long second = clock.now().getEpochSecond();
            Slot cur = active;
            if (cur != null && cur.second == second) {
                cur.bytes.add(count);
                return;
            }
            addSlow(count);
        }

        private synchronized void addSlow(int count) {
            Instant now = clock.now();
            long second = now.getEpochSecond();
            Slot cur = active;
            if (cur != null && cur.second == second) {
                cur.bytes.add(count);
                return;
            }
            int index = Math.floorMod(second, RECENT_SECONDS);
            Slot existing = slots[index];
            if (existing == null || existing.second != second) {
                LocalDate on = LocalDate.ofInstant(now, zone);
                if (!date.equals(on)) {
                    if (!sameYearMonth(date, on)) {
                        closedMonth = 0;
                    }
                    closedToday = 0;
                    date = on;
                }
                if (existing != null) {
                    long oldVal = existing.bytes.sum();
                    if (existing.date.equals(date)) {
                        closedToday += oldVal;
                        closedMonth += oldVal;
                    } else if (sameYearMonth(existing.date, date)) {
                        closedMonth += oldVal;
                    }
                }
                existing = new Slot(second, date);
                slots[index] = existing;
            }
            active = existing;
            existing.bytes.add(count);
        }

        synchronized boolean dirty() {
            return amount().month > 0;
        }

        synchronized Amount amount() {
            long liveToday = 0;
            long liveMonth = 0;
            for (Slot slot : slots) {
                if (slot == null) continue;
                if (slot.date.equals(date)) {
                    long v = slot.bytes.sum();
                    liveToday += v;
                    liveMonth += v;
                } else if (sameYearMonth(slot.date, date)) {
                    liveMonth += slot.bytes.sum();
                }
            }
            return new Amount(date, closedToday + liveToday, closedMonth + liveMonth);
        }

        synchronized void acknowledge(Amount saved) {
            closedToday -= saved.day(date);
            closedMonth -= saved.month(date);
        }

        synchronized void append(List<TrafficRow> rows, Key key, long second, LocalDate on, Amount saved) {
            long[] values = new long[RECENT_SECONDS];
            long liveToday = 0;
            long liveMonth = 0;
            for (int i = 0; i < RECENT_SECONDS; i++) {
                Slot slot = slots[i];
                if (slot == null) continue;
                long v = slot.bytes.sum();
                values[i] = v;
                if (slot.date.equals(date)) {
                    liveToday += v;
                    liveMonth += v;
                } else if (sameYearMonth(slot.date, date)) {
                    liveMonth += v;
                }
            }
            Amount local = new Amount(date, closedToday + liveToday, closedMonth + liveMonth);
            Amount total = saved == null ? local : local.plus(saved);
            long rate = 0;
            var recent = new ArrayList<Long>(RECENT_SECONDS);
            boolean live = false;
            for (int age = RECENT_SECONDS - 1; age >= 0; age--) {
                int index = Math.floorMod(second - age, RECENT_SECONDS);
                Slot slot = slots[index];
                long value = (slot != null && slot.second == second - age) ? values[index] : 0;
                recent.add(value);
                if (value > 0) live = true;
                if (age < RATE_SECONDS) rate += value;
            }
            if (live || total.month(on) > 0) {
                rows.add(new TrafficRow(key.provider, key.kind, rate / RATE_SECONDS,
                    total.day(on), total.month(on), recent));
            }
        }
    }
}
