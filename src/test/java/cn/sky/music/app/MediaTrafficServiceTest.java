package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.app.dto.MusicApiDtos.TrafficRow;
import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;

class MediaTrafficServiceTest {

    private final ReactiveExtensionClient store = new FakeExtensionClient().client();
    private volatile Instant now = local("2026-01-30T12:00:00");

    private static Instant local(String date) {
        return LocalDateTime.parse(date).atZone(ZoneId.systemDefault()).toInstant();
    }

    private MediaTrafficService node() {
        return new MediaTrafficService(() -> now, store);
    }

    @SuppressWarnings("unchecked")
    private MediaTrafficService node(BiFunction<String, Mono<ConfigMap>, Mono<ConfigMap>> intercept) {
        var client = (ReactiveExtensionClient) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class},
            (proxy, method, args) -> intercept.apply(method.getName(), (Mono<ConfigMap>) method.invoke(store, args)));
        return new MediaTrafficService(() -> now, client);
    }

    private static TrafficRow row(MediaTrafficService node) {
        var rows = node.snapshot().block().items();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    @Test
    void usesFiveSecondRateAndSixtyOrderedBucketsWithoutReadingOnEveryPoll() {
        var reads = new AtomicInteger();
        var node = node((method, op) -> {
            assertThat(method).isEqualTo("fetch");
            reads.incrementAndGet();
            return op;
        });
        node.record("qq", "AUDIO", 15);
        node.record("qq", "AUDIO", 5);
        assertThat(reads).hasValue(0);
        var summary = node.snapshot().block();
        assertThat(summary.windowSeconds()).isEqualTo(5);
        assertThat(summary.zoneId()).isEqualTo(ZoneId.systemDefault().getId());
        assertThat(row(node).bytesPerSecond()).isEqualTo(4);
        now = now.plusSeconds(4);
        node.record("qq", "AUDIO", 30);
        assertThat(row(node).recentBytes()).hasSize(60).endsWith(20L, 0L, 0L, 0L, 30L);
        assertThat(row(node).bytesPerSecond()).isEqualTo(10);
        now = now.plusSeconds(1);
        assertThat(row(node).bytesPerSecond()).isEqualTo(6);
        assertThat(reads).hasValue(1);
        now = now.plusSeconds(54);
        assertThat(row(node).recentBytes().getFirst()).isEqualTo(20);
        assertThat(row(node).bytesPerSecond()).isZero();
        now = now.plusSeconds(1);
        node.record("qq", "AUDIO", 100);
        assertThat(row(node).recentBytes()).startsWith(0L, 0L, 0L, 30L).endsWith(100L);
        now = now.plusSeconds(60);
        assertThat(row(node).recentBytes()).containsOnly(0L);
        assertThat(row(node).todayBytes()).isEqualTo(150);
    }

    @Test
    void separatesProvidersAndKindsAndLimitsDimensions() {
        var node = node();
        node.record("netease", "AUDIO", Integer.MAX_VALUE);
        node.record("netease", "AUDIO", 10);
        node.record("netease", "CLOUD", 20);
        node.record("netease", "COVER", 30);
        node.record("subsonic", "AUDIO", 40);
        node.record("https://invalid", "AUDIO", 50);
        node.record("127.0.0.1", "COVER", 50);
        node.record("qq", "TRACK", 10);
        node.record("qq", "COVER", -1);
        node.record("qq", "AUDIO", 0);
        node.flush().block();
        var restored = node().snapshot().block().items();
        assertThat(restored).extracting(TrafficRow::kind).containsExactly("AUDIO", "CLOUD", "COVER", "AUDIO");
        assertThat(restored).extracting(TrafficRow::todayBytes)
            .containsExactly(Integer.MAX_VALUE + 10L, 20L, 30L, 40L);
        for (int i = 0; i < 500; i++) node.record("source-" + i, "AUDIO", 1);
        assertThat(node.snapshot().block().items()).hasSize(96);
    }

    @Test
    void rolloverWhileSavingKeepsMonthlyBytesAndNeverReplaysPreviousMonth() {
        now = local("2026-01-30T23:59:59");
        var gate = Sinks.empty();
        var node = node((method, op) -> "create".equals(method) ? gate.asMono().then(op) : op);
        node.record("qq", "AUDIO", 11);
        var writing = node.flush().toFuture();
        assertThat(writing).isNotDone();
        now = now.plusSeconds(1);
        node.record("qq", "AUDIO", 13);
        assertThat(row(node).todayBytes()).isEqualTo(13);
        assertThat(row(node).monthBytes()).isEqualTo(24);
        gate.tryEmitEmpty();
        writing.join();
        assertThat(row(node).monthBytes()).isEqualTo(24);
        node.flush().block();
        var restarted = node();
        assertThat(row(restarted).todayBytes()).isEqualTo(13);
        assertThat(row(restarted).monthBytes()).isEqualTo(24);
        assertThat(row(restarted).recentBytes()).hasSize(60).containsOnly(0L);
        now = local("2026-01-31T23:59:59");
        node.record("qq", "AUDIO", 5);
        now = now.plusSeconds(1);
        assertThat(row(node).monthBytes()).isZero();
        assertThat(row(node).recentBytes()).endsWith(5L, 0L);
        node.record("qq", "AUDIO", 7);
        node.stop();
        assertThat(row(node()).monthBytes()).isEqualTo(7);
        now = local("2027-02-01T00:00:01");
        assertThat(node.snapshot().block().items()).isEmpty();
    }

    @Test
    void retriesCreateAndUpdateConflictsWithoutLosingConcurrentRecords() {
        var other = node();
        for (String operation : new String[] {"create", "update"}) {
            var gate = Sinks.empty();
            var slow = node((method, op) -> operation.equals(method) ? gate.asMono().then(op) : op);
            slow.record("qq", "AUDIO", 10);
            var first = slow.flush().toFuture();
            assertThat(first).isNotDone();
            other.record("qq", "AUDIO", 20);
            other.flush().block();
            slow.record("qq", "AUDIO", 5);
            var second = slow.flush().toFuture();
            gate.tryEmitEmpty();
            first.join();
            second.join();
            assertThat(row(slow).recentBytes()).endsWith(15L);
        }
        assertThat(row(node()).todayBytes()).isEqualTo(70);
        now = now.plusSeconds(15);
        assertThat(row(other).monthBytes()).isEqualTo(70);
        assertThat(row(other).recentBytes()).contains(40L);
    }

    @Test
    void failedReadIsUnavailableForEntireCachePeriodAndWritesStillRetry() {
        var primary = node();
        primary.record("qq", "AUDIO", 100);
        primary.flush().block();
        var down = new AtomicBoolean(true);
        var reads = new AtomicInteger();
        var secondary = node((method, op) -> {
            if ("fetch".equals(method)) {
                reads.incrementAndGet();
                if (down.get()) return Mono.error(new IllegalStateException("offline"));
            }
            return op;
        });
        now = local("2026-01-31T12:00:00");
        for (int second = 0; second < 15; second++) {
            assertUnavailable(secondary);
            secondary.record("qq", "AUDIO", 1);
            now = now.plusSeconds(1);
        }
        assertThat(reads).hasValue(1);
        down.set(false);
        assertThat(row(secondary).monthBytes()).isEqualTo(115);
        down.set(true);
        now = now.plusSeconds(15);
        assertUnavailable(secondary);
        secondary.flush().block();
        secondary.record("qq", "AUDIO", 2);
        assertUnavailable(secondary);
        down.set(false);
        secondary.flush().block();
        assertThat(row(secondary).monthBytes()).isEqualTo(117);
        assertThat(row(node()).todayBytes()).isEqualTo(17);
    }

    private static void assertUnavailable(MediaTrafficService node) {
        assertThatThrownBy(() -> node.snapshot().block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.UPSTREAM_UNAVAILABLE));
    }

    @Test
    void failedAndUnacknowledgedWritesRetainOnlyOutstandingBytes() {
        var writes = new AtomicInteger();
        var service = node((method, op) -> {
            if ("fetch".equals(method)) return op;
            return switch (writes.incrementAndGet()) {
                case 1 -> Mono.error(new IllegalStateException("offline"));
                case 2 -> op.then(Mono.error(new IllegalStateException("lost acknowledgement")));
                default -> op;
            };
        });
        service.record("qq", "AUDIO", 20);
        service.flush().block();
        assertThat(row(service).todayBytes()).isEqualTo(20);
        assertThat(node().snapshot().block().items()).isEmpty();
        service.record("qq", "AUDIO", 10);
        service.flush().block();
        assertThat(row(node()).todayBytes()).isEqualTo(20);
        assertThat(row(service).todayBytes()).isEqualTo(30);
        now = now.plusSeconds(16);
        assertThat(row(service).todayBytes()).isEqualTo(30);
        service.flush().block();
        service.flush().block();
        assertThat(writes).hasValue(3);
        assertThat(row(node()).todayBytes()).isEqualTo(30);
    }

    @Test
    void timeoutAndCancelledReaderCannotStrandRefreshOrDiscardDeltas() {
        var calls = new AtomicInteger();
        var node = node((method, op) -> calls.incrementAndGet() == 1 ? Mono.never() : op);
        StepVerifier.withVirtualTime(() -> {
            node.snapshot().subscribe().dispose();
            return node.snapshot();
        }).thenAwait(Duration.ofSeconds(4)).expectErrorSatisfies(error ->
            assertThat(error).isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.UPSTREAM_UNAVAILABLE)))
            .verify(Duration.ofSeconds(2));
        assertUnavailable(node);
        assertThat(calls).hasValue(1);
        node.record("qq", "AUDIO", 9);
        node.stop();
        assertThat(row(node()).todayBytes()).isEqualTo(9);
    }

    @Test
    void periodicFlushOnlyTouchesStorageWhenDirtyAndShutdownDrainsTheTail() {
        var calls = new AtomicInteger();
        var service = node((method, op) -> {
            calls.incrementAndGet();
            return op;
        });
        try {
            StepVerifier.withVirtualTime(() -> {
                service.start();
                return Mono.never();
            }).thenAwait(Duration.ofSeconds(45))
                .then(() -> {
                    assertThat(calls).hasValue(0);
                    service.record("qq", "AUDIO", 17);
                })
                .thenAwait(Duration.ofSeconds(44))
                .then(() -> assertThat(calls).hasValue(0))
                .thenAwait(Duration.ofSeconds(46))
                .then(() -> {
                    assertThat(calls).hasValue(2);
                    service.record("qq", "AUDIO", 11);
                })
                .thenCancel().verify(Duration.ofSeconds(2));
        } finally {
            service.stop();
        }
        assertThat(calls).hasValue(4);
        assertThat(row(node()).todayBytes()).isEqualTo(28);
    }

    @Test
    void shutdownJoinsAnExistingFlushAndChecksForNewBytesAfterALostReply() throws Exception {
        var create = Sinks.<Void>empty();
        var update = Sinks.<Void>empty();
        var updating = new CountDownLatch(1);
        var writes = new AtomicInteger();
        var service = node((method, op) -> {
            if ("fetch".equals(method)) return op;
            return switch (writes.incrementAndGet()) {
                case 1 -> create.asMono().then(op);
                case 2 -> op.flatMap(saved -> {
                    updating.countDown();
                    return update.asMono().then(Mono.error(new IllegalStateException("lost reply")));
                });
                default -> op;
            };
        });
        service.record("qq", "CLOUD", 3);
        var active = service.flush().toFuture();
        assertThat(active).isNotDone();
        service.record("qq", "CLOUD", 2);
        var stopped = CompletableFuture.runAsync(service::stop);
        try {
            create.tryEmitEmpty();
            assertThat(updating.await(2, TimeUnit.SECONDS)).isTrue();
            service.record("qq", "CLOUD", 3);
        } finally {
            update.tryEmitEmpty();
            stopped.get(2, TimeUnit.SECONDS);
        }
        assertThat(active).isCompleted();
        assertThat(row(node()).todayBytes()).isEqualTo(8);
        assertThat(row(service).monthBytes()).isEqualTo(8);
        assertThat(writes).hasValue(3);
    }

    @Test
    void shutdownRechecksBytesDeliveredDuringTheFollowUpWrite() {
        var current = new AtomicReference<MediaTrafficService>();
        var writes = new AtomicInteger();
        var service = node((method, op) -> {
            if ("fetch".equals(method)) return op;
            return op.doOnNext(ignored -> {
                int write = writes.incrementAndGet();
                if (write <= 2) current.get().record("qq", "AUDIO", write + 1);
            });
        });
        current.set(service);
        service.record("qq", "AUDIO", 3);
        service.stop();
        assertThat(row(node()).todayBytes()).isEqualTo(8);
        assertThat(writes).hasValue(3);
    }

    @Test
    void aLateCoverRetriesAnOfflineShutdownWithoutAnEndlessRetryLoop() throws Exception {
        var offline = new AtomicBoolean(true);
        var attempts = new AtomicInteger();
        var saved = new CountDownLatch(1);
        var service = node((method, op) -> {
            if ("fetch".equals(method)) return op;
            attempts.incrementAndGet();
            if (offline.get()) return Mono.error(new IllegalStateException("offline"));
            return op.doOnNext(config -> {
                if (config.getData().get("qq.COVER").endsWith(",8,8")) saved.countDown();
            });
        });
        service.record("qq", "COVER", 3);
        service.stop();
        assertThat(attempts.get()).isBetween(1, 2);
        offline.set(false);
        service.record("qq", "COVER", 5);
        assertThat(saved.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(row(node()).todayBytes()).isEqualTo(8);
    }

    @Test
    void aLongStreamAfterShutdownBatchesByTimeAndFlushesTheLastBytesOnCompletion() {
        var calls = new AtomicInteger();
        var service = node((method, op) -> {
            calls.incrementAndGet();
            return op;
        });
        service.stop();
        StepVerifier.withVirtualTime(() -> {
            for (int i = 0; i < 1_000; i++) service.record("qq", "AUDIO", 3);
            return Mono.never();
        }).thenAwait(Duration.ofSeconds(44))
            .then(() -> assertThat(calls).hasValue(0))
            .thenAwait(Duration.ofSeconds(1))
            .then(() -> {
                assertThat(calls).hasValue(2);
                service.record("qq", "AUDIO", 5);
                service.streamFinished();
            })
            .thenAwait(Duration.ofSeconds(1))
            .then(() -> assertThat(calls).hasValue(4))
            .thenAwait(Duration.ofMinutes(2))
            .thenCancel().verify(Duration.ofSeconds(2));
        assertThat(calls).hasValue(4);
        assertThat(row(node()).todayBytes()).isEqualTo(3_005);
    }

    @Test
    void lateStreamCompletionNeverWaitsForStorageOrQueuesOneWritePerStream() throws Exception {
        var creating = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new CountDownLatch(1);
        var writes = new AtomicInteger();
        var service = node((method, op) -> {
            if ("fetch".equals(method)) return op;
            if (writes.incrementAndGet() == 1) {
                return Mono.fromCallable(() -> {
                    creating.countDown();
                    return release.await(3, TimeUnit.SECONDS);
                }).then(op);
            }
            return op.doOnNext(ignored -> saved.countDown());
        });
        service.stop();
        service.record("qq", "AUDIO", 3);
        var finished = CompletableFuture.runAsync(service::streamFinished);
        try {
            assertThat(creating.await(2, TimeUnit.SECONDS)).isTrue();
            finished.get(1, TimeUnit.SECONDS);
            for (int i = 0; i < 100; i++) {
                service.record("qq", "AUDIO", 5);
                service.streamFinished();
            }
            assertThat(writes).hasValue(1);
        } finally {
            release.countDown();
        }
        assertThat(saved.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(row(node()).todayBytes()).isEqualTo(503);
        assertThat(writes).hasValue(2);
    }

    @Test
    void corruptedOrForeignMapIsNeverOverwrittenOrReportedAsZero() {
        var initial = node();
        initial.record("qq", "AUDIO", 7);
        initial.flush().block();
        var map = store.fetch(ConfigMap.class, "music-v1-media-traffic").block();
        map.getData().put("qq.AUDIO", "2026-01-30,7,0");
        var broken = store.update(map).block();
        var secondary = node();
        secondary.record("qq", "AUDIO", 13);
        secondary.flush().block();
        assertUnavailable(secondary);
        broken.getData().put("qq.AUDIO", "2026-01-30,7,7");
        broken.getMetadata().setLabels(java.util.Map.of());
        var foreign = store.update(broken).block();
        secondary.flush().block();
        assertUnavailable(secondary);
        assertThat(store.fetch(ConfigMap.class, "music-v1-media-traffic").block()).isEqualTo(foreign);
    }

    @Test
    void concurrentPlaybackAndFlushAgreeWithRestoredTotals() throws Exception {
        var node = node();
        try (var workers = Executors.newFixedThreadPool(9)) {
            var tasks = new ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) {
                tasks.add(workers.submit(() -> {
                    for (int j = 0; j < 10_000; j++) node.record("qq", "AUDIO", 7);
                }));
            }
            tasks.add(workers.submit(() -> {
                for (int i = 0; i < 12; i++) {
                    node.flush().block();
                    for (TrafficRow row : node.snapshot().block().items()) {
                        assertThat(row.todayBytes()).isEqualTo(row.recentBytes().getLast());
                    }
                }
            }));
            for (var future : tasks) future.get();
        }
        node.stop();
        assertThat(row(node).todayBytes()).isEqualTo(560_000);
        assertThat(row(node()).todayBytes()).isEqualTo(560_000);
    }
}
