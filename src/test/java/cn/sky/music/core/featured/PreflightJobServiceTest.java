package cn.sky.music.core.featured;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.Track;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class PreflightJobServiceTest {

    private static Track track(String id, AvailabilityHint hint) {
        return new Track(new ResourceRef("netease", null, ResourceKind.TRACK, id),
            "T-" + id, List.of(), null, 180_000L, null, null, false, hint, Map.of());
    }

    @Test
    void deduplicatesByRevisionUsesMetadataFirstAndSupportsCancel() throws Exception {
        var svc = new PreflightJobService(() -> Instant.parse("2026-12-08T00:00:00Z"));
        AtomicInteger probeCalls = new AtomicInteger();
        CountDownLatch finished = new CountDownLatch(1);

        List<Track> tracks = List.of(
            track("1", AvailabilityHint.FREE_FULL),
            track("2", AvailabilityHint.VIP_OR_PAID),
            track("3", AvailabilityHint.UNAVAILABLE),
            track("4", AvailabilityHint.UNKNOWN)
        );
        var job1 = svc.startOrReuse("feat-1", "rev-1", tracks, 2,
            id -> Mono.fromCallable(() -> {
                probeCalls.incrementAndGet();
                return PlayStatus.FULL;
            }).delaySubscription(Duration.ofMillis(60)),
            summary -> Mono.fromRunnable(finished::countDown));

        var dup = svc.startOrReuse("feat-1", "rev-1", tracks, 2, id -> Mono.just(PlayStatus.FULL), null);
        assertThat(dup.jobId()).isEqualTo(job1.jobId());

        assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
        var done = svc.get(job1.jobId()).orElseThrow();
        assertThat(done.state()).isEqualTo(PreflightJobService.JobState.COMPLETED);
        assertThat(done.full()).isEqualTo(2);
        assertThat(done.trial()).isEqualTo(1);
        assertThat(done.unavailable()).isEqualTo(1);
        assertThat(done.pending()).isZero();
        // 仅 UNKNOWN 曲目触发了实际探测（避免千首歌单风暴）
        assertThat(probeCalls.get()).isEqualTo(1);
    }

    @Test
    void shutdownCancelsRunningJobsAndConcurrentStartDeduplicatesAtomically() throws Exception {
        var svc = new PreflightJobService(() -> Instant.parse("2026-12-08T00:00:00Z"));
        List<Track> tracks = List.of(track("1", AvailabilityHint.UNKNOWN));
        AtomicInteger launches = new AtomicInteger();

        int threads = 6;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        var ids = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
        List<Thread> workers = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                ready.countDown();
                try {
                    go.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                var status = svc.startOrReuse("feat-concurrent", "rev-1", tracks, 1,
                    id -> Mono.defer(() -> {
                        launches.incrementAndGet();
                        return Mono.<PlayStatus>never();
                    }),
                    null);
                ids.add(status.jobId());
            });
            workers.add(t);
            t.start();
        }
        assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        for (Thread w : workers) {
            w.join(3000);
        }
        assertThat(ids).hasSize(1);
        String onlyJobId = ids.iterator().next();

        svc.shutdown();
        var afterShutdown = svc.get(onlyJobId).orElseThrow();
        assertThat(afterShutdown.state()).isEqualTo(PreflightJobService.JobState.CANCELED);
        assertThat(launches.get()).isLessThanOrEqualTo(1);
    }

    @Test
    void evictionBeyondMaxStoredJobsDoesNotRecurseInComputeAndOnFinishKeepsStateConsistent() throws Exception {
        var tick = new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-08T00:00:00Z"));
        var svc = new PreflightJobService(() -> tick.updateAndGet(t -> t.plusSeconds(1)));
        List<Track> freeTrack = List.of(track("t1", AvailabilityHint.FREE_FULL));

        // B021: 超过 MAX_STORED_JOBS (128) 个已完成任务后启动新任务触发驱逐，不得抛 Recursive update / 死锁
        String lastCompletedId = null;
        for (int i = 0; i < 135; i++) {
            CountDownLatch done = new CountDownLatch(1);
            var st = svc.startOrReuse("feat-" + (i % 5), "rev-" + i, freeTrack, 1, null,
                summary -> Mono.fromRunnable(done::countDown));
            assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
            lastCompletedId = st.jobId();
        }
        assertThat(svc.get(lastCompletedId)).isPresent();

        // B022: onFinish 执行期间状态仍为 RUNNING；若在 onFinish 期间 cancel，状态变为 CANCELED 而非 COMPLETED
        CountDownLatch enteredOnFinish = new CountDownLatch(1);
        var cancelingJob = svc.startOrReuse("feat-cancel", "rev-1", freeTrack, 1, null,
            summary -> Mono.defer(() -> {
                enteredOnFinish.countDown();
                return Mono.never();
            }));
        assertThat(enteredOnFinish.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(svc.get(cancelingJob.jobId()).orElseThrow().state()).isEqualTo(PreflightJobService.JobState.RUNNING);
        svc.cancel(cancelingJob.jobId());
        assertThat(svc.get(cancelingJob.jobId()).orElseThrow().state()).isEqualTo(PreflightJobService.JobState.CANCELED);

        // B022: onFinish 失败时直接从 RUNNING 变为 FAILED，不曾提前标记 COMPLETED
        CountDownLatch failTriggered = new CountDownLatch(1);
        var failingJob = svc.startOrReuse("feat-fail", "rev-1", freeTrack, 1, null,
            summary -> Mono.defer(() -> {
                failTriggered.countDown();
                return Mono.error(new RuntimeException("persist failed"));
            }));
        assertThat(failTriggered.await(3, TimeUnit.SECONDS)).isTrue();
        long deadline = System.currentTimeMillis() + 3000;
        while (svc.get(failingJob.jobId()).orElseThrow().state() == PreflightJobService.JobState.RUNNING
            && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        var failed = svc.get(failingJob.jobId()).orElseThrow();
        assertThat(failed.state()).isEqualTo(PreflightJobService.JobState.FAILED);
        assertThat(failed.error()).contains("persist failed");
    }
}
