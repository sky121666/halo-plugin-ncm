package cn.sky.music.core.featured;

import cn.sky.music.core.model.FeaturedPlaylist.PreflightSummary;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.model.MediaModels;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.Track;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 精选歌单游客可播率后台预检调度器：
 * <ul>
 *   <li>同一 {@code (featuredId, revision)} 仅创建一个后台任务（自动去重）；</li>
 *   <li>支持随时取消与续跑（取消后同版本再次启动自动复用已核验曲目），绝不由前台浏览触发；</li>
 *   <li>固定仅使用<b>游客身份</b>，优先依据批量元数据 {@link AvailabilityHint} 分类，
 *       仅对 {@code UNKNOWN} 项按受控并发探测；</li>
 *   <li>输出四类计数（{@code full / trial / unavailable / pending}）、核验时间与非完整曲目明细。</li>
 * </ul>
 */
public class PreflightJobService {

    private static final int MAX_ISSUES = 200;
    private static final int MAX_STORED_JOBS = 128;

    public enum JobState {
        RUNNING, COMPLETED, CANCELED, FAILED
    }

    public record TrackIssue(
        String itemId,
        String title,
        String artist,
        String status
    ) {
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
        String error,
        List<TrackIssue> issues
    ) {
        public JobStatus {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }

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
        final Map<String, Bucket> outcomes = new ConcurrentHashMap<>();
        final List<TrackIssue> issues = new ArrayList<>();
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
    private final Map<String, String> latestByDedupe = new ConcurrentHashMap<>();
    private final Map<String, String> latestByFeatured = new ConcurrentHashMap<>();

    public PreflightJobService(MusicProvider.MusicClock clock) {
        this.clock = clock;
    }

    /** 提交、复用或从上次已取消的同版本任务续跑游客预检任务。 */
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

        AtomicReference<ActiveJob> createdRef = new AtomicReference<>();
        AtomicReference<List<Track>> remainingRef = new AtomicReference<>(List.of());
        AtomicReference<JobStatus> reusedRef = new AtomicReference<>();

        runningByDedupe.compute(dedupeKey, (k, existingId) -> {
            if (existingId != null) {
                ActiveJob existing = byId.get(existingId);
                if (existing != null && existing.status.state() == JobState.RUNNING) {
                    reusedRef.set(existing.status);
                    return existingId;
                }
            }

            // 若同版本上一次任务为 CANCELED，则复用已分类结果实现断点续跑
            Map<String, Bucket> resumedBuckets = Map.of();
            String prevId = latestByDedupe.get(dedupeKey);
            if (prevId != null) {
                ActiveJob prev = byId.get(prevId);
                if (prev != null && prev.status.state() == JobState.CANCELED && !prev.outcomes.isEmpty()) {
                    resumedBuckets = new LinkedHashMap<>(prev.outcomes);
                }
            }

            String jobId = UUID.randomUUID().toString();
            Instant now = clock.now();
            int total = tracks.size();
            int initFull = 0;
            int initTrial = 0;
            int initUnavail = 0;
            List<Track> remaining = new ArrayList<>(tracks.size());
            List<TrackIssue> initIssues = new ArrayList<>();
            for (Track track : tracks) {
                String itemId = track.ref().itemId();
                Bucket cached = resumedBuckets.get(itemId);
                if (cached != null) {
                    if (cached == Bucket.FULL) initFull++;
                    else if (cached == Bucket.TRIAL) initTrial++;
                    else if (cached == Bucket.UNAVAILABLE) initUnavail++;
                    if (cached != Bucket.FULL && initIssues.size() < MAX_ISSUES) {
                        initIssues.add(toIssue(track, cached));
                    }
                } else {
                    remaining.add(track);
                }
            }
            int initPending = Math.max(0, total - initFull - initTrial - initUnavail);
            JobStatus init = new JobStatus(jobId, featuredId, rev, JobState.RUNNING,
                total, initFull, initTrial, initUnavail, initPending, now, now, null, initIssues);
            ActiveJob job = new ActiveJob(jobId, dedupeKey, init);
            job.outcomes.putAll(resumedBuckets);
            job.issues.addAll(initIssues);

            byId.put(jobId, job);
            latestByDedupe.put(dedupeKey, jobId);
            latestByFeatured.put(featuredId, jobId);
            createdRef.set(job);
            remainingRef.set(remaining);
            return jobId;
        });

        JobStatus reused = reusedRef.get();
        if (reused != null) {
            return reused;
        }

        evictOldIfNeeded();

        ActiveJob job = createdRef.get();
        String jobId = job.jobId;
        List<Track> remaining = remainingRef.get();
        if (job.canceled.get()) {
            return job.status;
        }

        int parallel = Math.max(1, Math.min(concurrency, 4));
        Disposable sub = Flux.fromIterable(remaining)
            .takeWhile(t -> !job.canceled.get())
            .flatMap(track -> classify(track, guestProbe).map(b -> new ClassifiedTrack(track, b)), parallel)
            .doOnNext(ct -> advanceCount(job, ct.track(), ct.bucket()))
            .then(Mono.defer(() -> {
                JobStatus snapshot;
                synchronized (job) {
                    JobStatus cur = job.status;
                    JobState endState = job.canceled.get() ? JobState.CANCELED : JobState.COMPLETED;
                    snapshot = new JobStatus(cur.jobId(), cur.featuredId(), cur.revision(),
                        endState, cur.total(), cur.full(), cur.trial(), cur.unavailable(), cur.pending(),
                        cur.startedAt(), clock.now(), null, job.issues);
                }
                Mono<Void> finishHook = onFinish != null ? onFinish.apply(snapshot.toSummary()) : Mono.empty();
                return finishHook.then(Mono.fromRunnable(() -> {
                    synchronized (job) {
                        JobStatus cur = job.status;
                        if (cur.state() == JobState.RUNNING) {
                            JobState finalState = job.canceled.get() ? JobState.CANCELED : snapshot.state();
                            job.status = new JobStatus(cur.jobId(), cur.featuredId(), cur.revision(),
                                finalState, cur.total(), cur.full(), cur.trial(), cur.unavailable(), cur.pending(),
                                cur.startedAt(), snapshot.updatedAt(), null, job.issues);
                        }
                    }
                    runningByDedupe.remove(dedupeKey, jobId);
                }));
            }))
            .onErrorResume(err -> {
                synchronized (job) {
                    JobStatus cur = job.status;
                    if (cur.state() == JobState.RUNNING) {
                        job.status = new JobStatus(cur.jobId(), cur.featuredId(), cur.revision(),
                            JobState.FAILED, cur.total(), cur.full(), cur.trial(), cur.unavailable(), cur.pending(),
                            cur.startedAt(), clock.now(), err.getMessage(), job.issues);
                    }
                }
                runningByDedupe.remove(dedupeKey, jobId);
                return Mono.empty();
            })
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe();
        job.disposable = sub;
        if (job.canceled.get()) {
            sub.dispose();
        }

        return job.status;
    }

    public Optional<JobStatus> get(String jobId) {
        ActiveJob job = byId.get(jobId);
        return job == null ? Optional.empty() : Optional.of(job.status);
    }

    /** 返回每个精选歌单最近一次（含正在运行）的预检任务状态，供后台刷新页面后恢复进度与明细。 */
    public List<JobStatus> listLatestByFeatured() {
        List<JobStatus> out = new ArrayList<>();
        for (String jobId : latestByFeatured.values()) {
            ActiveJob job = byId.get(jobId);
            if (job != null) {
                out.add(job.status);
            }
        }
        out.sort(Comparator.comparing(JobStatus::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    public boolean cancel(String jobId) {
        ActiveJob job = byId.get(jobId);
        if (job == null) return false;
        job.canceled.set(true);
        if (job.disposable != null) {
            job.disposable.dispose();
        }
        synchronized (job) {
            JobStatus cur = job.status;
            if (cur.state() == JobState.RUNNING) {
                job.status = new JobStatus(cur.jobId(), cur.featuredId(), cur.revision(),
                    JobState.CANCELED, cur.total(), cur.full(), cur.trial(), cur.unavailable(), cur.pending(),
                    cur.startedAt(), clock.now(), null, job.issues);
            }
        }
        runningByDedupe.remove(job.dedupeKey, jobId);
        return true;
    }

    @PreDestroy
    public void shutdown() {
        for (ActiveJob job : byId.values()) {
            if (job.status.state() == JobState.RUNNING || job.disposable != null) {
                cancel(job.jobId);
            }
        }
    }

    private void evictOldIfNeeded() {
        if (byId.size() < MAX_STORED_JOBS) return;
        byId.values().stream()
            .filter(j -> j.status.state() != JobState.RUNNING)
            .filter(j -> !j.jobId.equals(latestByFeatured.get(j.status.featuredId())))
            .sorted(Comparator.comparing(j -> j.status.updatedAt(), Comparator.nullsFirst(Comparator.naturalOrder())))
            .limit(Math.max(1, byId.size() - MAX_STORED_JOBS + 16))
            .forEach(j -> {
                if (byId.remove(j.jobId, j)) {
                    runningByDedupe.remove(j.dedupeKey, j.jobId);
                    latestByDedupe.remove(j.dedupeKey, j.jobId);
                    latestByFeatured.remove(j.status.featuredId(), j.jobId);
                }
            });
    }

    private enum Bucket { FULL, TRIAL, UNAVAILABLE, PENDING }

    private record ClassifiedTrack(Track track, Bucket bucket) {
    }

    private static TrackIssue toIssue(Track track, Bucket bucket) {
        String artist = String.join(" / ",
            track.artists().stream().map(a -> a.name() == null ? "" : a.name()).filter(s -> !s.isBlank()).toList());
        return new TrackIssue(
            track.ref().itemId(),
            track.title() == null ? track.ref().itemId() : track.title(),
            artist,
            bucket.name());
    }

    private static Mono<Bucket> classify(Track track, Function<String, Mono<MediaModels.PlayStatus>> guestProbe) {
        // 优先使用批量元数据可信提示，避免千首歌单风暴探测
        AvailabilityHint hint = track.availabilityHint();
        if (hint == AvailabilityHint.FREE_FULL) return Mono.just(Bucket.FULL);
        if (hint == AvailabilityHint.TRIAL_ONLY || hint == AvailabilityHint.VIP_OR_PAID) return Mono.just(Bucket.TRIAL);
        if (hint == AvailabilityHint.UNAVAILABLE || hint == AvailabilityHint.TAKEN_DOWN) {
            return Mono.just(Bucket.UNAVAILABLE);
        }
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

    private void advanceCount(ActiveJob job, Track track, Bucket b) {
        synchronized (job) {
            if (b != Bucket.PENDING) {
                job.outcomes.put(track.ref().itemId(), b);
            }
            if (b != Bucket.FULL && job.issues.size() < MAX_ISSUES) {
                job.issues.add(toIssue(track, b));
            }
            JobStatus c = job.status;
            int full = c.full() + (b == Bucket.FULL ? 1 : 0);
            int trial = c.trial() + (b == Bucket.TRIAL ? 1 : 0);
            int unavail = c.unavailable() + (b == Bucket.UNAVAILABLE ? 1 : 0);
            int pending = Math.max(0, c.total() - full - trial - unavail);
            job.status = new JobStatus(c.jobId(), c.featuredId(), c.revision(),
                c.state(), c.total(), full, trial, unavail, pending,
                c.startedAt(), clock.now(), c.error(), job.issues);
        }
    }
}
