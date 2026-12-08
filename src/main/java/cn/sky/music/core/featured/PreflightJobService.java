package cn.sky.music.core.featured;

import cn.sky.music.core.model.FeaturedPlaylist.PreflightSummary;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.model.MediaModels;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.Track;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 精选歌单游客可播率后台预检调度器：
 * <ul>
 *   <li>同一 {@code (featuredId, revision)} 仅创建一个后台任务（自动去重）；</li>
 *   <li>支持随时取消与续跑，绝不由前台浏览触发；</li>
 *   <li>固定仅使用<b>游客身份</b>，优先依据批量元数据 {@link AvailabilityHint} 分类，
 *       仅对 {@code UNKNOWN} 项按受控并发探测；</li>
 *   <li>输出四类计数：{@code full / trial / unavailable / pending} 与核验时间。</li>
 * </ul>
 */
public class PreflightJobService {

    public enum JobState {
        RUNNING, COMPLETED, CANCELED, FAILED
    }

    public record JobStatus(
        String jobId,
        String featuredId,
        String revision,
        JobState state,
        int total,
        int full,
        int trial,
        int unavailable,
        int pending,
        Instant startedAt,
        Instant updatedAt,
        String error
    ) {
        public PreflightSummary toSummary() {
            PreflightSummary s = new PreflightSummary();
            s.setPlaylistRevision(revision);
            s.setTotalTracks(total);
            s.setFullCount(full);
            s.setTrialCount(trial);
            s.setUnavailableCount(unavailable);
            s.setPendingCount(pending);
            s.setVerifiedAt(updatedAt);
            return s;
        }
    }

    private static final class ActiveJob {
        final String jobId;
        final String dedupeKey;
        final AtomicBoolean canceled = new AtomicBoolean(false);
        volatile JobStatus status;
        volatile Disposable disposable;

        ActiveJob(String jobId, String dedupeKey, JobStatus initial) {
            this.jobId = jobId;
            this.dedupeKey = dedupeKey;
            this.status = initial;
        }
    }

    private final MusicProvider.MusicClock clock;
    private final Map<String, ActiveJob> byId = new ConcurrentHashMap<>();
    private final Map<String, String> runningByDedupe = new ConcurrentHashMap<>();

    public PreflightJobService(MusicProvider.MusicClock clock) {
        this.clock = clock;
    }

    /** 提交或复用同一 {@code (featuredId, revision)} 的游客预检任务。 */
    public JobStatus startOrReuse(
        String featuredId,
        String revision,
        List<Track> tracks,
        int concurrency,
        Function<String, Mono<MediaModels.PlayStatus>> guestProbe,
        Function<PreflightSummary, Mono<Void>> onFinish
    ) {
        String rev = revision == null ? "" : revision;
        String dedupeKey = featuredId + "@" + rev;
        String existingId = runningByDedupe.get(dedupeKey);
        if (existingId != null) {
            ActiveJob existing = byId.get(existingId);
            if (existing != null && existing.status.state() == JobState.RUNNING) {
                return existing.status;
            }
        }
        String jobId = UUID.randomUUID().toString();
        Instant now = clock.now();
        int total = tracks.size();
        JobStatus init = new JobStatus(jobId, featuredId, rev, JobState.RUNNING,
            total, 0, 0, 0, total, now, now, null);
        ActiveJob job = new ActiveJob(jobId, dedupeKey, init);
        byId.put(jobId, job);
        runningByDedupe.put(dedupeKey, jobId);

        int parallel = Math.max(1, Math.min(concurrency, 4));
        job.disposable = Flux.fromIterable(tracks)
            .takeWhile(t -> !job.canceled.get())
            .flatMap(track -> classify(track, guestProbe), parallel)
            .doOnNext(bucket -> advanceCount(job, bucket))
            .then(Mono.defer(() -> {
                JobStatus cur = job.status;
                JobState endState = job.canceled.get() ? JobState.CANCELED : JobState.COMPLETED;
                JobStatus done = new JobStatus(cur.jobId(), cur.featuredId(), cur.revision(),
                    endState, cur.total(), cur.full(), cur.trial(), cur.unavailable(), cur.pending(),
                    cur.startedAt(), clock.now(), null);
                job.status = done;
                runningByDedupe.remove(dedupeKey, jobId);
                return onFinish != null ? onFinish.apply(done.toSummary()) : Mono.empty();
            }))
            .onErrorResume(err -> {
                JobStatus cur = job.status;
                job.status = new JobStatus(cur.jobId(), cur.featuredId(), cur.revision(),
                    JobState.FAILED, cur.total(), cur.full(), cur.trial(), cur.unavailable(), cur.pending(),
                    cur.startedAt(), clock.now(), err.getMessage());
                runningByDedupe.remove(dedupeKey, jobId);
                return Mono.empty();
            })
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe();

        return job.status;
    }

    public Optional<JobStatus> get(String jobId) {
        ActiveJob job = byId.get(jobId);
        return job == null ? Optional.empty() : Optional.of(job.status);
    }

    public boolean cancel(String jobId) {
        ActiveJob job = byId.get(jobId);
        if (job == null) return false;
        job.canceled.set(true);
        if (job.disposable != null) {
            job.disposable.dispose();
        }
        JobStatus cur = job.status;
        if (cur.state() == JobState.RUNNING) {
            job.status = new JobStatus(cur.jobId(), cur.featuredId(), cur.revision(),
                JobState.CANCELED, cur.total(), cur.full(), cur.trial(), cur.unavailable(), cur.pending(),
                cur.startedAt(), clock.now(), null);
        }
        runningByDedupe.remove(job.dedupeKey, jobId);
        return true;
    }

    private enum Bucket { FULL, TRIAL, UNAVAILABLE, PENDING }

    private static Mono<Bucket> classify(Track track, Function<String, Mono<MediaModels.PlayStatus>> guestProbe) {
        // 优先使用批量元数据可信提示，避免千首歌单风暴探测
        AvailabilityHint hint = track.availabilityHint();
        if (hint == AvailabilityHint.FREE_FULL) return Mono.just(Bucket.FULL);
        if (hint == AvailabilityHint.TRIAL_ONLY || hint == AvailabilityHint.VIP_OR_PAID) return Mono.just(Bucket.TRIAL);
        if (hint == AvailabilityHint.UNAVAILABLE) return Mono.just(Bucket.UNAVAILABLE);
        if (guestProbe == null) return Mono.just(Bucket.PENDING);
        return guestProbe.apply(track.ref().itemId())
            .map(s -> switch (s) {
                case FULL -> Bucket.FULL;
                case TRIAL -> Bucket.TRIAL;
                case UNAVAILABLE -> Bucket.UNAVAILABLE;
                default -> Bucket.PENDING;
            })
            .onErrorReturn(Bucket.PENDING);
    }

    private void advanceCount(ActiveJob job, Bucket b) {
        synchronized (job) {
            JobStatus c = job.status;
            int full = c.full() + (b == Bucket.FULL ? 1 : 0);
            int trial = c.trial() + (b == Bucket.TRIAL ? 1 : 0);
            int unavail = c.unavailable() + (b == Bucket.UNAVAILABLE ? 1 : 0);
            int pending = Math.max(0, c.total() - full - trial - unavail);
            job.status = new JobStatus(c.jobId(), c.featuredId(), c.revision(),
                c.state(), c.total(), full, trial, unavail, pending,
                c.startedAt(), clock.now(), c.error());
        }
    }
}
