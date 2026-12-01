package cn.sky.ncm.gateway;

import cn.sky.ncm.client.NcmResponse;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** 公开数据缓存，同一冷请求共享一次加载。 */
@Component
public class ResponseCache {

    private static final int MAX_ENTRIES = 5000;
    private static final int MAX_KEY_BYTES = 8 * 1024;
    private final long maxBytes;
    private final long maxEntryBytes;
    private long usedBytes;

    public ResponseCache() {
        this(16 * 1024 * 1024, 512 * 1024);
    }

    ResponseCache(long maxBytes, long maxEntryBytes) {
        this.maxBytes = maxBytes;
        this.maxEntryBytes = Math.min(maxEntryBytes, maxBytes);
    }

    public record Key(String scope, String api, Map<String, String> query) {
        public Key {
            query = Collections.unmodifiableMap(new HashMap<>(query));
        }

        long estimatedBytes() {
            long bytes = 128L + 2L * (scope.length() + api.length());
            for (var entry : query.entrySet()) {
                String value = entry.getValue();
                bytes += 96L + 2L * entry.getKey().length() + (value == null ? 0 : 2L * value.length());
            }
            return bytes;
        }
    }

    private record Entry(NcmResponse value, long expireAt, long bytes) {
    }

    private final Map<Key, Entry> map = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Key, Mono<NcmResponse>> inflight = new ConcurrentHashMap<>();

    public synchronized NcmResponse get(Key key) {
        Entry e = map.get(key);
        if (e == null) {
            return null;
        }
        if (e.expireAt() <= System.currentTimeMillis()) {
            map.remove(key);
            usedBytes -= e.bytes();
            return null;
        }
        return e.value();
    }

    public Mono<NcmResponse> getOrLoad(Key key, int ttlSeconds, Supplier<Mono<NcmResponse>> load) {
        long keyBytes = key.estimatedBytes();
        if (keyBytes > MAX_KEY_BYTES || keyBytes >= maxEntryBytes) {
            return Mono.defer(load);
        }
        return Mono.defer(() -> {
            var hit = ttlSeconds > 0 ? get(key) : null;
            if (hit != null) {
                return Mono.just(hit);
            }
            return inflight.computeIfAbsent(key, k -> Mono.defer(() -> {
                // 另一轮加载可能刚好在取得共享请求之前完成。
                var cached = ttlSeconds > 0 ? get(k) : null;
                return cached != null ? Mono.just(cached) : load.get().doOnNext(r -> put(k, keyBytes, r, ttlSeconds));
            }).doOnTerminate(() -> inflight.remove(k)).cache());
        });
    }

    private void put(Key key, long keyBytes, NcmResponse value, int ttlSeconds) {
        if (ttlSeconds <= 0 || !value.successful()) {
            return;
        }
        long bytes = keyBytes + value.estimatedBytes(maxEntryBytes - keyBytes);
        if (bytes <= maxEntryBytes) {
            store(key, new Entry(value, System.currentTimeMillis() + ttlSeconds * 1000L, bytes));
        }
    }

    private synchronized void store(Key key, Entry entry) {
        Entry previous = map.put(key, entry);
        usedBytes += entry.bytes() - (previous == null ? 0 : previous.bytes());
        var oldest = map.values().iterator();
        while (usedBytes > maxBytes || map.size() > MAX_ENTRIES) {
            usedBytes -= oldest.next().bytes();
            oldest.remove();
        }
    }
}
