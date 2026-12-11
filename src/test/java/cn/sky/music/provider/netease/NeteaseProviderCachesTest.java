package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class NeteaseProviderCachesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext USER = CallerContext.user(
        "owner", "binding", null, null, null, Map.of("cookie", "MUSIC_U=fixture"), Map.of("deviceId", "device"));

    @Test
    void playlistSnapshotsMergeConcurrentReadsAndExpireAfterTheShortTtl() throws Exception {
        var clock = new MutableClock();
        var cache = new NeteaseProviderCaches.PlaylistSnapshots(clock, Duration.ofSeconds(30), 8);
        var key = new NeteaseProviderCaches.PlaylistSnapshots.Key(USER.upstreamFingerprint(), "123");
        var loads = new AtomicInteger();
        var gate = Sinks.<JsonNode>one();
        Mono<JsonNode> first = cache.get(key, () -> {
            loads.incrementAndGet();
            return gate.asMono();
        });
        Mono<JsonNode> second = cache.get(key, () -> {
            loads.incrementAndGet();
            return gate.asMono();
        });
        CompletableFuture<JsonNode> firstResult = first.toFuture();
        CompletableFuture<JsonNode> secondResult = second.toFuture();
        JsonNode snapshot = JSON.valueToTree(Map.of("playlist", Map.of("id", "123")));
        gate.tryEmitValue(snapshot);
        assertThat(firstResult.get(2, TimeUnit.SECONDS)).isSameAs(snapshot);
        assertThat(secondResult.get(2, TimeUnit.SECONDS)).isSameAs(snapshot);
        assertThat(loads).hasValue(1);

        assertThat(cache.get(key, () -> {
            loads.incrementAndGet();
            return Mono.just(snapshot);
        }).block()).isSameAs(snapshot);
        assertThat(loads).hasValue(1);

        clock.advance(Duration.ofSeconds(31));
        assertThat(cache.get(key, () -> {
            loads.incrementAndGet();
            return Mono.just(snapshot);
        }).block()).isSameAs(snapshot);
        assertThat(loads).hasValue(2);
    }

    @Test
    void playlistSnapshotsHaveABoundedCapacity() {
        var clock = new MutableClock();
        var cache = new NeteaseProviderCaches.PlaylistSnapshots(clock, Duration.ofMinutes(1), 2);
        var loads = new AtomicInteger();
        Function<Integer, NeteaseProviderCaches.PlaylistSnapshots.Key> key =
            id -> new NeteaseProviderCaches.PlaylistSnapshots.Key("scope", String.valueOf(id));
        for (int id = 1; id <= 2; id++) {
            int playlistId = id;
            assertThat(cache.get(key.apply(id), () -> {
                loads.incrementAndGet();
                return Mono.just(JSON.valueToTree(Map.of("id", playlistId)));
            }).block()).isNotNull();
        }
        assertThat(cache.get(key.apply(3), () -> {
            loads.incrementAndGet();
            return Mono.just(JSON.valueToTree(Map.of("id", 3)));
        }).block()).isNotNull();
        assertThat(cache.get(key.apply(1), () -> {
            loads.incrementAndGet();
            return Mono.just(JSON.valueToTree(Map.of("id", 1)));
        }).block()).isNotNull();
        assertThat(loads).hasValue(4);
    }

    @Test
    void playlistWriteInvalidationDropsEntriesAndInflightLoads() throws Exception {
        var clock = new MutableClock();
        var cache = new NeteaseProviderCaches.PlaylistSnapshots(clock);
        var key = new NeteaseProviderCaches.PlaylistSnapshots.Key("scope", "123");
        var loads = new AtomicInteger();
        var gate = Sinks.<JsonNode>one();
        CompletableFuture<JsonNode> oldRead = cache.get(key, () -> {
            loads.incrementAndGet();
            return gate.asMono();
        }).toFuture();
        cache.invalidateAll();
        JsonNode stale = JSON.valueToTree(Map.of("version", "stale"));
        gate.tryEmitValue(stale);
        assertThat(oldRead.get(2, TimeUnit.SECONDS)).isSameAs(stale);
        assertThat(loads).hasValue(1);

        JsonNode fresh = JSON.valueToTree(Map.of("version", "fresh"));
        assertThat(cache.get(key, () -> {
            loads.incrementAndGet();
            return Mono.just(fresh);
        }).block()).isSameAs(fresh);
        assertThat(loads).hasValue(2);
        assertThat(cache.get(key, () -> {
            loads.incrementAndGet();
            return Mono.just(stale);
        }).block()).isSameAs(fresh);
        assertThat(loads).hasValue(2);
    }

    @Test
    void cloudResolutionMergeConcurrentReadsAndUsesShortFallbackWithoutUpstreamExpiry() throws Exception {
        var clock = new MutableClock();
        var cache = new NeteaseProviderCaches.CloudMediaCache(clock, Duration.ofMinutes(2), 8);
        var key = new NeteaseProviderCaches.CloudMediaCache.Key("scope", "222", "lossless");
        var loads = new AtomicInteger();
        var gate = Sinks.<PlayResolution>one();
        var resolution = resolution("https://m701.music.126.net/a.flac", clock.now().plusSeconds(1200));
        Mono<PlayResolution> first = cache.get(key, false, () -> {
            loads.incrementAndGet();
            return gate.asMono();
        });
        Mono<PlayResolution> second = cache.get(key, false, () -> {
            loads.incrementAndGet();
            return gate.asMono();
        });
        CompletableFuture<PlayResolution> firstResult = first.toFuture();
        CompletableFuture<PlayResolution> secondResult = second.toFuture();
        gate.tryEmitValue(resolution);
        assertThat(firstResult.get(2, TimeUnit.SECONDS)).isSameAs(resolution);
        assertThat(secondResult.get(2, TimeUnit.SECONDS)).isSameAs(resolution);
        assertThat(loads).hasValue(1);

        assertThat(NeteaseProviderCaches.CloudMediaCache.expiryFor(
            resolution(null, null), clock.now(), Duration.ofMinutes(2)))
            .isEqualTo(clock.now().plus(NeteaseProviderCaches.CloudMediaCache.FALLBACK_TTL));
    }

    @Test
    void cloudResolutionDoesNotCacheUnavailableOrUnusableResults() {
        var now = Instant.parse("2026-12-10T00:00:00Z");
        assertThat(NeteaseProviderCaches.CloudMediaCache.isReusable(
            PlayResolution.unavailable("lossless", IdentityKind.USER, "no url"))).isFalse();
        assertThat(NeteaseProviderCaches.CloudMediaCache.isReusable(
            resolution(null, now.plusSeconds(600)))).isFalse();
        assertThat(NeteaseProviderCaches.CloudMediaCache.isReusable(
            resolution("https://m701.music.126.net/a.flac", now.plusSeconds(600)))).isTrue();
        assertThat(NeteaseProviderCaches.CloudMediaCache.expiryFor(
            resolution("https://m701.music.126.net/a.flac", now.plusSeconds(45)),
            now, Duration.ofMinutes(2)))
            .isEqualTo(now.plusSeconds(45));
    }

    @Test
    void cloudResolutionHasABoundedCapacity() {
        var clock = new MutableClock();
        var cache = new NeteaseProviderCaches.CloudMediaCache(clock, Duration.ofMinutes(2), 2);
        var loads = new AtomicInteger();
        for (int id = 1; id <= 3; id++) {
            String trackId = String.valueOf(200 + id);
            var key = new NeteaseProviderCaches.CloudMediaCache.Key("scope", trackId, "lossless");
            assertThat(cache.get(key, false, () -> {
                loads.incrementAndGet();
                return Mono.just(resolution("https://m701.music.126.net/" + trackId + ".flac",
                    clock.now().plusSeconds(600)));
            }).block()).isNotNull();
        }
        var evicted = new NeteaseProviderCaches.CloudMediaCache.Key("scope", "201", "lossless");
        assertThat(cache.get(evicted, false, () -> {
            loads.incrementAndGet();
            return Mono.just(resolution("https://m701.music.126.net/201.flac", clock.now().plusSeconds(600)));
        }).block()).isNotNull();
        assertThat(loads).hasValue(4);
    }

    private static PlayResolution resolution(String url, Instant expiresAt) {
        return new PlayResolution(PlayStatus.FULL,
            url == null ? null : new DirectHttpsUrl(url, true), null,
            "lossless", "lossless", "flac", "flac", 768000L, null,
            expiresAt, IdentityKind.USER, null);
    }

    private static final class MutableClock implements MusicClock {
        private Instant now = Instant.parse("2026-12-10T00:00:00Z");

        @Override
        public Instant now() {
            return now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }
    }
}
