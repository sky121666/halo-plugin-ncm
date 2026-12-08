package cn.sky.music.core.security;

import cn.sky.music.spi.MusicProvider;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 轻量有界固定窗口滑动令牌桶限流器（支持按 IP / 用户 / 音源维度限流）。
 */
public class RateLimiter {

    private record Bucket(double tokens, long lastRefillMillis) {
    }

    private final int maxKeys;
    private final MusicProvider.MusicClock clock;
    private final Map<String, Bucket> buckets;

    public RateLimiter(int maxKeys, MusicProvider.MusicClock clock) {
        this.maxKeys = Math.max(64, maxKeys);
        this.clock = Objects.requireNonNull(clock);
        this.buckets = new LinkedHashMap<>(Math.min(this.maxKeys, 512), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
                return size() > RateLimiter.this.maxKeys;
            }
        };
    }

    /** 每分钟允许 {@code limitPerMinute} 次；{@code <= 0} 表示拒绝所有。 */
    public synchronized boolean tryAcquire(String key, int limitPerMinute) {
        if (limitPerMinute <= 0) {
            return false;
        }
        long nowMs = clock.now().toEpochMilli();
        Bucket prev = buckets.get(key);
        double capacity = limitPerMinute;
        double ratePerMs = capacity / 60_000.0;
        double current = prev == null
            ? capacity
            : Math.min(capacity, prev.tokens() + Math.max(0L, nowMs - prev.lastRefillMillis()) * ratePerMs);
        if (current < 1.0) {
            buckets.put(key, new Bucket(current, nowMs));
            return false;
        }
        buckets.put(key, new Bucket(current - 1.0, nowMs));
        return true;
    }
}
