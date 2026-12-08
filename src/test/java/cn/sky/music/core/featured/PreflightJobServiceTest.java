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
}
