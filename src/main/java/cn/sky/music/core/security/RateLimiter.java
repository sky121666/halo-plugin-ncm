package cn.sky.music.core.security;

import cn.sky.music.spi.MusicProvider;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 内存有界滑动令牌桶限流器。
 * <p>
 * 热路径直接无锁查询 {@link ConcurrentHashMap} 并按 key 细粒度更新桶状态，
 * 消除多核全局锁争用；仅在新增 key 触达容量上限时执行一次有界淘汰。
 */
public class RateLimiter {

    private static final long STALE_WINDOW_MS = 60_000L;

    private static final class MutableBucket extends ReentrantLock {
        double tokens;
        long lastRefillMillis;

        MutableBucket(double tokens, long lastRefillMillis) {
            this.tokens = tokens;
            this.lastRefillMillis = lastRefillMillis;
        }

        boolean tryAcquire(int limitPerMinute, long nowMs) {
            lock();
            try {
                double capacity = limitPerMinute;
                long elapsed = nowMs - lastRefillMillis;
                double current = elapsed > 0L
                    ? Math.min(capacity, tokens + elapsed * (capacity / 60_000.0))
                    : Math.min(capacity, tokens);
                lastRefillMillis = nowMs;
                if (current < 1.0) {
                    tokens = current;
                    return false;
                }
                tokens = current - 1.0;
                return true;
            } finally {
                unlock();
            }
        }
    }

    private final MusicProvider.MusicClock clock;
    private final int maxKeys;
    private final ConcurrentHashMap<String, MutableBucket> buckets;
    private final AtomicBoolean evicting = new AtomicBoolean();

    public RateLimiter(int maxKeys, MusicProvider.MusicClock clock) {
        this.maxKeys = Math.max(64, maxKeys);
        this.clock = Objects.requireNonNull(clock);
        this.buckets = new ConcurrentHashMap<>(Math.min(this.maxKeys, 256));
    }

    /** 每分钟允许 {@code limitPerMinute} 次；{@code <= 0} 表示拒绝所有。 */
    public boolean tryAcquire(String key, int limitPerMinute) {
        if (limitPerMinute <= 0 || key == null) {
            return false;
        }
        long nowMs = clock.now().toEpochMilli();
        MutableBucket bucket = buckets.get(key);
        if (bucket != null) {
            return bucket.tryAcquire(limitPerMinute, nowMs);
        }
        if (buckets.size() >= maxKeys) {
            evictIfNeeded(nowMs);
        }
        MutableBucket created = new MutableBucket(limitPerMinute, nowMs);
        MutableBucket existing = buckets.putIfAbsent(key, created);
        return (existing != null ? existing : created).tryAcquire(limitPerMinute, nowMs);
    }

    private void evictIfNeeded(long nowMs) {
        if (!evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            if (buckets.size() < maxKeys) {
                return;
            }
            long staleCutoff = nowMs - STALE_WINDOW_MS;
            Iterator<Map.Entry<String, MutableBucket>> it = buckets.entrySet().iterator();
            while (it.hasNext() && buckets.size() >= maxKeys) {
                Map.Entry<String, MutableBucket> entry = it.next();
                if (entry.getValue().lastRefillMillis <= staleCutoff) {
                    it.remove();
                }
            }
            if (buckets.size() >= maxKeys) {
                int targetDrop = Math.max(1, maxKeys / 8);
                Iterator<String> keyIt = buckets.keySet().iterator();
                while (keyIt.hasNext() && targetDrop-- > 0) {
                    keyIt.next();
                    keyIt.remove();
                }
            }
        } finally {
            evicting.set(false);
        }
    }
}
