package cn.sky.music.core.cache;

import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 三分区有界内存缓存（键内强制携带 {@link ResourceKind}，且以 {@code bindingId / authzEpoch}
 * 与 {@code credentialVersion} 解耦——常规凭据续期不失效用户的目录/封面/歌词缓存）。
 */
public class HierarchicalCache<V> {

    public static final String CACHE_CONTROL_NO_STORE = "no-store";
    public static final String CACHE_CONTROL_PRIVATE_NO_STORE = "private, no-store";

    public sealed interface CacheKey permits PublicCatalogKey, ShowcaseCatalogKey, MediaAuthKey, PersonalDerivedKey {
        boolean isRevocable();

        default String recommendedCacheControl(long publicEdgeMaxAgeSeconds) {
            if (this instanceof PublicCatalogKey && publicEdgeMaxAgeSeconds > 0) {
                return "public, max-age=0, s-maxage=" + publicEdgeMaxAgeSeconds;
            }
            if (this instanceof ShowcaseCatalogKey) {
                return CACHE_CONTROL_NO_STORE;
            }
            return CACHE_CONTROL_PRIVATE_NO_STORE;
        }
    }

    /** 公开非撤权目录缓存（仅限 guest 公开源元数据）。 */
    public record PublicCatalogKey(
        String provider,
        ResourceKind kind,
        String itemId,
        String variant
    ) implements CacheKey {
        public PublicCatalogKey {
            Objects.requireNonNull(provider);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(itemId);
            variant = variant == null ? "" : variant;
        }

        @Override
        public boolean isRevocable() {
            return false;
        }
    }

    /** 可撤权 Showcase 服务端缓存（HTTP 响应一律 {@code Cache-Control: no-store}）。 */
    public record ShowcaseCatalogKey(
        long showcaseEpoch,
        String provider,
        String serverId,
        ResourceKind kind,
        String itemId,
        String variant
    ) implements CacheKey {
        public ShowcaseCatalogKey {
            Objects.requireNonNull(provider);
            Objects.requireNonNull(serverId);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(itemId);
            variant = variant == null ? "" : variant;
        }

        @Override
        public boolean isRevocable() {
            return true;
        }
    }

    /** 媒体授权/取址缓存（强制含 {@code kind}，同库同 ID 音频与封面隔离）。 */
    public record MediaAuthKey(
        String scope,         // "guest" | "showcase" | ownerKey
        String bindingId,     // null when non-personal
        long authzEpoch,
        String provider,
        String serverId,      // null for fixed upstream
        ResourceKind kind,
        String itemId,
        String requestedQuality,
        boolean trialMode
    ) implements CacheKey {
        public MediaAuthKey {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(provider);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(itemId);
            requestedQuality = requestedQuality == null ? "" : requestedQuality;
        }

        @Override
        public boolean isRevocable() {
            return !"guest".equals(scope);
        }
    }

    /** 个人派生数据缓存（如红心 ID 集；与 {@code credentialVersion} 解耦）。 */
    public record PersonalDerivedKey(
        String ownerKey,
        String bindingId,
        long authzEpoch,
        String provider,
        String serverId,
        String subKind
    ) implements CacheKey {
        public PersonalDerivedKey {
            Objects.requireNonNull(ownerKey);
            Objects.requireNonNull(bindingId);
            Objects.requireNonNull(provider);
            Objects.requireNonNull(subKind);
        }

        @Override
        public boolean isRevocable() {
            return true;
        }
    }

    private record Entry<V>(V value, Instant expiresAt) {
    }

    private final int maxEntries;
    private final MusicProvider.MusicClock clock;
    private final Map<CacheKey, Entry<V>> store;

    public HierarchicalCache(int maxEntries, MusicProvider.MusicClock clock) {
        if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be > 0");
        this.maxEntries = maxEntries;
        this.clock = Objects.requireNonNull(clock);
        this.store = new LinkedHashMap<>(Math.min(maxEntries, 256), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CacheKey, Entry<V>> eldest) {
                return size() > HierarchicalCache.this.maxEntries;
            }
        };
    }

    public synchronized Optional<V> get(CacheKey key) {
        Entry<V> e = store.get(key);
        if (e == null) return Optional.empty();
        if (!clock.now().isBefore(e.expiresAt())) {
            store.remove(key);
            return Optional.empty();
        }
        return Optional.of(e.value());
    }

    public synchronized void put(CacheKey key, V value, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative() || value == null) return;
        store.put(key, new Entry<>(value, clock.now().plus(ttl)));
    }

    public synchronized void clear() {
        store.clear();
    }

    public synchronized int size() {
        return store.size();
    }
}
