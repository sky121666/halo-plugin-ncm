package cn.sky.music.provider.netease;

import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;

/**
 * 网易云 provider 内的短生命周期缓存。
 *
 * <p>所有缓存只保存上游响应片段或已经解析出的播放地址，不保存音频字节。授权仍在
 * {@code MusicAccessService} 中逐请求执行；这些缓存只在授权通过后被查询。
 * 缓存键都包含调用身份、绑定和凭据指纹，因此换绑、换账号或凭据轮换不会命中旧条目。
 */
final class NeteaseProviderCaches {

    private NeteaseProviderCaches() {
    }

    /**
     * playlist/detail 快照缓存。用于把同一歌单在首屏与后续分页中重复下载的完整索引合并为一次。
     * 同曲重复行与原始顺序原样保存在快照中，由分页逻辑继续处理。
     */
    static final class PlaylistSnapshots {
        static final int DEFAULT_CAPACITY = 32;
        static final Duration DEFAULT_TTL = Duration.ofSeconds(30);

        record Key(String scope, String playlistId) {
            Key {
                Objects.requireNonNull(scope, "scope");
                Objects.requireNonNull(playlistId, "playlistId");
            }
        }

        private record Entry(JsonNode value, Instant expiresAt) {
        }

        private record InFlight(long id, Mono<JsonNode> mono) {
        }

        private final MusicClock clock;
        private final Duration ttl;
        private final int capacity;
        private final LinkedHashMap<Key, Entry> entries;
        private final Map<Key, InFlight> inFlight = new HashMap<>();
        private long revision;
        private long nextLoadId;

        PlaylistSnapshots(MusicClock clock) {
            this(clock, DEFAULT_TTL, DEFAULT_CAPACITY);
        }

        PlaylistSnapshots(MusicClock clock, Duration ttl, int capacity) {
            this.clock = Objects.requireNonNull(clock, "clock");
            this.ttl = Objects.requireNonNull(ttl, "ttl");
            this.capacity = Math.max(1, capacity);
            this.entries = new LinkedHashMap<>(this.capacity, 0.75f, true);
        }

        Mono<JsonNode> get(Key key, Supplier<Mono<JsonNode>> loader) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(loader, "loader");
            Instant now = clock.now();
            synchronized (this) {
                Entry cached = entries.get(key);
                if (cached != null) {
                    if (now.isBefore(cached.expiresAt())) {
                        return Mono.just(cached.value());
                    }
                    entries.remove(key);
                }
                InFlight current = inFlight.get(key);
                if (current != null) {
                    return current.mono();
                }
                long loadId = ++nextLoadId;
                long loadRevision = revision;
                Mono<JsonNode> source = Mono.defer(loader)
                    .doOnNext(value -> store(key, value, loadRevision))
                    .doFinally(signal -> clearInFlight(key, loadId));
                Mono<JsonNode> shared = source.cache();
                inFlight.put(key, new InFlight(loadId, shared));
                return shared;
            }
        }

        private void store(Key key, JsonNode value, long loadRevision) {
            if (value == null) {
                return;
            }
            synchronized (this) {
                // 写入或失效会推进 revision；此前启动的读取不得把旧列表重新放回缓存。
                if (revision != loadRevision) {
                    return;
                }
                entries.put(key, new Entry(value, clock.now().plus(ttl)));
                if (entries.size() > capacity) {
                    var iterator = entries.keySet().iterator();
                    while (entries.size() > capacity && iterator.hasNext()) {
                        iterator.next();
                        iterator.remove();
                    }
                }
            }
        }

        private void clearInFlight(Key key, long loadId) {
            synchronized (this) {
                InFlight current = inFlight.get(key);
                if (current != null && current.id() == loadId) {
                    inFlight.remove(key);
                }
            }
        }

        /** 任何歌单写入成功后调用。不能只清当前身份，否则其他身份仍可能读到旧列表。 */
        synchronized void invalidateAll() {
            revision++;
            entries.clear();
            inFlight.clear();
        }
    }

    /**
     * 云盘播放地址缓存。键包含调用范围、曲目与请求档位；值仅是对上游 {@code player/url} 的解析结果，
     * 不包含媒体字节。TTL 取上游 {@code expiresAt} 与本地上限的较小值；缺少期限时使用保守短 TTL。
     * 错误、无播放地址与不支持的状态不写入缓存。
     */
    static final class CloudMediaCache {
        static final int DEFAULT_CAPACITY = 256;
        static final Duration DEFAULT_MAX_TTL = Duration.ofMinutes(2);
        static final Duration FALLBACK_TTL = Duration.ofSeconds(30);
        static final Duration MIN_USABLE_TTL = Duration.ofSeconds(2);

        record Key(String scope, String trackId, String quality) {
            Key {
                Objects.requireNonNull(scope, "scope");
                Objects.requireNonNull(trackId, "trackId");
                Objects.requireNonNull(quality, "quality");
            }
        }

        private record Entry(PlayResolution value, Instant expiresAt) {
        }

        private record InFlight(long id, Mono<PlayResolution> mono) {
        }

        private final MusicClock clock;
        private final Duration maxTtl;
        private final int capacity;
        private final LinkedHashMap<Key, Entry> entries;
        private final Map<Key, InFlight> inFlight = new HashMap<>();
        private long nextLoadId;

        CloudMediaCache(MusicClock clock) {
            this(clock, DEFAULT_MAX_TTL, DEFAULT_CAPACITY);
        }

        CloudMediaCache(MusicClock clock, Duration maxTtl, int capacity) {
            this.clock = Objects.requireNonNull(clock, "clock");
            this.maxTtl = Objects.requireNonNull(maxTtl, "maxTtl");
            this.capacity = Math.max(1, capacity);
            this.entries = new LinkedHashMap<>(this.capacity, 0.75f, true);
        }

        Mono<PlayResolution> get(Key key, boolean refresh, Supplier<Mono<PlayResolution>> loader) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(loader, "loader");
            Instant now = clock.now();
            synchronized (this) {
                Entry cached = entries.get(key);
                if (cached != null) {
                    if (!refresh && now.isBefore(cached.expiresAt())) {
                        return Mono.just(cached.value());
                    }
                    entries.remove(key);
                }
                InFlight current = inFlight.get(key);
                if (current != null) {
                    return current.mono();
                }
                long loadId = ++nextLoadId;
                Mono<PlayResolution> source = Mono.defer(loader)
                    .doOnNext(value -> store(key, value))
                    .doFinally(signal -> clearInFlight(key, loadId));
                Mono<PlayResolution> shared = source.cache();
                inFlight.put(key, new InFlight(loadId, shared));
                return shared;
            }
        }

        private void store(Key key, PlayResolution value) {
            if (!isReusable(value)) {
                return;
            }
            Instant now = clock.now();
            Instant expiresAt = expiryFor(value, now, maxTtl);
            if (!expiresAt.isAfter(now.plus(MIN_USABLE_TTL))) {
                return;
            }
            synchronized (this) {
                entries.put(key, new Entry(value, expiresAt));
                if (entries.size() > capacity) {
                    var iterator = entries.keySet().iterator();
                    while (entries.size() > capacity && iterator.hasNext()) {
                        iterator.next();
                        iterator.remove();
                    }
                }
            }
        }

        private void clearInFlight(Key key, long loadId) {
            synchronized (this) {
                InFlight current = inFlight.get(key);
                if (current != null && current.id() == loadId) {
                    inFlight.remove(key);
                }
            }
        }

        /** 仅完整可播放或试听且带具体上游地址的结果可以复用。 */
        static boolean isReusable(PlayResolution value) {
            if (value == null || value.delivery() == null) {
                return false;
            }
            if (value.status() != PlayStatus.FULL && value.status() != PlayStatus.TRIAL) {
                return false;
            }
            if (!(value.delivery() instanceof DirectHttpsUrl direct)) {
                return false;
            }
            return direct.url() != null && !direct.url().isBlank();
        }

        static Instant expiryFor(PlayResolution value, Instant now, Duration maxTtl) {
            Instant capped = now.plus(maxTtl);
            Instant upstream = value.expiresAt();
            if (upstream == null) {
                Instant fallback = now.plus(FALLBACK_TTL);
                return fallback.isBefore(capped) ? fallback : capped;
            }
            return upstream.isBefore(capped) ? upstream : capped;
        }

    }
}
