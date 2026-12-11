package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class NeteasePlaylistReadCostTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final int TOTAL = 3000;
    private static final int BASE_ID = 10000;
    private static final int UPSTREAM_BATCH = 50;

    private static CallerContext user(String cookie) {
        return CallerContext.user("audit", "fixture", null, null, null,
            Map.of("cookie", "MUSIC_U=" + cookie), Map.of("deviceId", "device"));
    }

    @Test
    void fullPlaylistIndexIsFetchedOnceWhileEveryPageKeepsItsOwnTrackWindow() {
        var allIds = IntStream.range(0, TOTAL)
            .mapToObj(i -> "{\"id\":" + (BASE_ID + i) + "}")
            .collect(Collectors.joining(","));
        var fullIndex = playlistJson("123", TOTAL, allIds, "");
        var detailCalls = new AtomicInteger();
        var songCalls = new AtomicInteger();
        var nextSong = new AtomicInteger();
        var pageEnd = new AtomicInteger();
        var pageCosts = new ArrayList<Integer>();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith("/weapi/v6/playlist/detail")) {
                detailCalls.incrementAndGet();
                return json(fullIndex);
            }
            if (request.url().endsWith("/weapi/v3/song/detail")) {
                songCalls.incrementAndGet();
                int start = nextSong.get();
                int end = Math.min(pageEnd.get(), start + UPSTREAM_BATCH);
                nextSong.set(end);
                return json(songDetails(IntStream.range(start, end)
                    .mapToObj(i -> String.valueOf(BASE_ID + i)).toList()));
            }
            return Mono.error(new AssertionError("Unexpected upstream method in isolated fixture"));
        }, () -> NOW);

        var caller = user("fixture");
        int[] offsets = {0, 0, 150, 650, 1150, 1650, 2150, 2650};
        int[] limits = {1, 150, 500, 500, 500, 500, 500, 500};
        for (int pageIndex = 0; pageIndex < offsets.length; pageIndex++) {
            int offset = offsets[pageIndex];
            int end = Math.min(offset + limits[pageIndex], TOTAL);
            nextSong.set(offset);
            pageEnd.set(end);
            int before = songCalls.get();
            var page = provider.getPlaylist(caller, "123", offset, limits[pageIndex]).block(Duration.ofSeconds(4));
            assertThat(page.tracks()).hasSize(end - offset);
            assertThat(page.nextOffset()).isEqualTo(end);
            assertThat(page.total()).isEqualTo(TOTAL);
            pageCosts.add(songCalls.get() - before);
        }

        // Before this fix the isolated audit counted 8 full playlist/detail reads (24,000 index rows).
        assertThat(detailCalls).hasValue(1);
        // Track details stay per distinct page window, preserving NCM's 50-item batch limit.
        assertThat(songCalls).hasValue(61);
        assertThat(pageCosts).containsExactly(1, 3, 10, 10, 10, 10, 10, 7);
        System.out.println("AFTER: playlist detail requests=" + detailCalls.get()
            + ", index rows returned=" + TOTAL
            + ", song detail batches=" + songCalls.get()
            + ", batches per page=" + pageCosts);
    }

    @Test
    void duplicateTrackRowsAndOriginalOffsetsArePreserved() {
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith("/weapi/v6/playlist/detail")) {
                return json(playlistJson("123", 3, "{\"id\":101},{\"id\":101},{\"id\":102}", ""));
            }
            if (request.url().endsWith("/weapi/v3/song/detail")) {
                return json(songDetails(List.of("101", "102")));
            }
            return Mono.error(new AssertionError("Unexpected upstream method in isolated fixture"));
        }, () -> NOW);
        var caller = user("fixture");

        var full = provider.getPlaylist(caller, "123", 0, 10).block(Duration.ofSeconds(4));
        assertThat(full.tracks()).extracting(track -> track.ref().itemId())
            .containsExactly("101", "101", "102");
        assertThat(full.total()).isEqualTo(3);
        assertThat(full.nextOffset()).isEqualTo(3);

        var second = provider.getPlaylist(caller, "123", 1, 1).block(Duration.ofSeconds(4));
        assertThat(second.tracks()).extracting(track -> track.ref().itemId()).containsExactly("101");
        assertThat(second.nextOffset()).isEqualTo(2);
        assertThat(second.total()).isEqualTo(3);
    }

    @Test
    void emptyPlaylistPagesKeepEmptySemanticsAndAreCached() {
        var detailCalls = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith("/weapi/v6/playlist/detail")) {
                detailCalls.incrementAndGet();
                return json(playlistJson("123", 0, "", ""));
            }
            return Mono.error(new AssertionError("Unexpected upstream method in isolated fixture"));
        }, () -> NOW);
        var caller = user("fixture");

        var first = provider.getPlaylist(caller, "123", 0, 50).block(Duration.ofSeconds(4));
        var second = provider.getPlaylist(caller, "123", 0, 50).block(Duration.ofSeconds(4));
        assertThat(first.tracks()).isEmpty();
        assertThat(first.total()).isZero();
        assertThat(first.hasMore()).isFalse();
        assertThat(first.nextOffset()).isZero();
        assertThat(second.tracks()).isEmpty();
        assertThat(detailCalls).hasValue(1);
    }

    @Test
    void playlistReadFailuresAreNotCached() {
        var detailCalls = new AtomicInteger();
        var fail = new AtomicBoolean(true);
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith("/weapi/v6/playlist/detail")) {
                detailCalls.incrementAndGet();
                if (fail.getAndSet(false)) {
                    return Mono.just(new SafeHttpClient.Response(500, Map.of(), "gateway failed".getBytes(StandardCharsets.UTF_8)));
                }
                return json(playlistJson("123", 1, "{\"id\":101}", ""));
            }
            if (request.url().endsWith("/weapi/v3/song/detail")) {
                return json(songDetails(List.of("101")));
            }
            return Mono.error(new AssertionError("Unexpected upstream method in isolated fixture"));
        }, () -> NOW);
        var caller = user("fixture");

        assertThatThrownBy(() -> provider.getPlaylist(caller, "123", 0, 1).block(Duration.ofSeconds(4)))
            .isInstanceOf(MusicException.class);
        var recovered = provider.getPlaylist(caller, "123", 0, 1).block(Duration.ofSeconds(4));
        assertThat(recovered.tracks()).hasSize(1);
        assertThat(detailCalls).hasValue(2);
    }

    @Test
    void identityAndCredentialChangesNeverSharePlaylistSnapshots() {
        var detailCalls = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith("/weapi/v6/playlist/detail")) {
                detailCalls.incrementAndGet();
                return json(playlistJson("123", 1, "{\"id\":101}", ""));
            }
            if (request.url().endsWith("/weapi/v3/song/detail")) {
                return json(songDetails(List.of("101")));
            }
            return Mono.error(new AssertionError("Unexpected upstream method in isolated fixture"));
        }, () -> NOW);

        provider.getPlaylist(user("a"), "123", 0, 1).block(Duration.ofSeconds(4));
        provider.getPlaylist(user("b"), "123", 0, 1).block(Duration.ofSeconds(4));
        // Same owner and binding, rotated cookie: a new credential scope must not reuse the old index.
        var rotated = CallerContext.user("audit", "fixture", null, null, null,
            Map.of("cookie", "MUSIC_U=rotated"), Map.of("deviceId", "device"));
        provider.getPlaylist(rotated, "123", 0, 1).block(Duration.ofSeconds(4));
        // Same owner and cookie, different binding: the binding scope must not reuse either.
        var rebound = CallerContext.user("audit", "other-binding", null, null, null,
            Map.of("cookie", "MUSIC_U=a"), Map.of("deviceId", "device"));
        provider.getPlaylist(rebound, "123", 0, 1).block(Duration.ofSeconds(4));
        assertThat(detailCalls).hasValue(4);

        provider.getPlaylist(user("a"), "123", 0, 1).block(Duration.ofSeconds(4));
        assertThat(detailCalls).hasValue(4);
    }

    @Test
    void successfulPlaylistWritesInvalidateTheSnapshot() {
        var detailCalls = new AtomicInteger();
        var songCalls = new AtomicInteger();
        var accountCalls = new AtomicInteger();
        var writeCalls = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith("/weapi/v6/playlist/detail")) {
                detailCalls.incrementAndGet();
                return json(playlistJson("123", 1, "{\"id\":101}", ""));
            }
            if (request.url().endsWith("/weapi/v3/song/detail")) {
                songCalls.incrementAndGet();
                return json(songDetails(List.of("101")));
            }
            if (request.url().endsWith("/weapi/w/nuser/account/get")) {
                accountCalls.incrementAndGet();
                return json("""
                    {"code":200,"account":{"id":17,"vipType":11},"profile":{"userId":17,"nickname":"本人"}}
                    """);
            }
            if (request.url().endsWith("/weapi/playlist/manipulate/tracks")) {
                writeCalls.incrementAndGet();
                return json("{\"code\":200}");
            }
            return Mono.error(new AssertionError("Unexpected upstream method in isolated fixture"));
        }, () -> NOW);
        var caller = user("fixture");

        provider.getPlaylist(caller, "123", 0, 1).block(Duration.ofSeconds(4));
        provider.addTracksToPlaylist(caller, "123", List.of("999")).block(Duration.ofSeconds(4));
        provider.getPlaylist(caller, "123", 0, 1).block(Duration.ofSeconds(4));

        assertThat(detailCalls).hasValue(2);
        assertThat(songCalls).hasValue(2);
        assertThat(accountCalls).hasValue(1);
        assertThat(writeCalls).hasValue(1);
    }

    private static String playlistJson(String id, int total, String trackIds, String inlineTracks) {
        return """
            {"code":200,"playlist":{"id":"%s","name":"Fixture","privacy":0,"trackCount":%d,
             "creator":{"userId":17,"nickname":"本人"},
             "trackIds":[%s],"tracks":[%s]}}
            """.formatted(id, total, trackIds, inlineTracks);
    }

    private static String songDetails(List<String> ids) {
        var songs = ids.stream()
            .map(id -> "{\"id\":" + id + ",\"name\":\"Fixture " + id
                + "\",\"dt\":180000,\"ar\":[],\"al\":{\"id\":1,\"name\":\"Fixture album\"}}")
            .collect(Collectors.joining(","));
        return "{\"code\":200,\"songs\":[" + songs + "],\"privileges\":[]}";
    }

    private static Mono<SafeHttpClient.Response> json(String body) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }
}
