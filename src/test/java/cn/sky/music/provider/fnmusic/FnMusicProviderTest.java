package cn.sky.music.provider.fnmusic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

class FnMusicProviderTest {

    @Test
    void usesTheTrackGuidProtocolAndKeepsUnavailableMediaUnplayable() {
        String serverId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.user("alice", "bind-a", serverId, "https://fixture.fnos.net",
            null, Map.of("musicToken", "fixture-token"), Map.of());
        var provider = new FnMusicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(serverId);
            assertThat(req.url()).isEqualTo("https://fixture.fnos.net/music/api/v1/track/metadata?trackGUID=tr%2F1");
            assertThat(req.headers().get("Cookie"))
                .containsExactly("music-token=" + ctx.credentials().get("musicToken") + "; mode=relay");
            return jsonOk("""
                {"code":200,"data":{"track":{"guid":"tr/1","title":"Missing file","accessStatus":1}}}
                """);
        }, Instant::now);

        assertThat(provider.getTracks(ctx, List.of("tr/1")).block())
            .singleElement().satisfies(track -> assertThat(track.ref().serverId()).isEqualTo(serverId));
        assertThat(provider.resolvePlay(ctx, "tr/1", "original").block().status()).isEqualTo(PlayStatus.UNAVAILABLE);
    }

    @Test
    void playsAnAllTracksRowOnNasVersionsThatRequireGuidForMetadata() {
        CallerContext ctx = personalContext();
        String base = "https://nas-a.example/music/api/v1";
        List<String> queries = new ArrayList<>();
        var provider = new FnMusicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            assertThat(req.headers().get("Cookie")).containsExactly("music-token=fixture-token");
            assertThat(req.headers().get("authx")).isNotEmpty();
            assertThat(req.url()).startsWith(base);
            String query = req.url().substring(base.length());
            queries.add(query);
            return switch (query) {
                case "/track/list?page=1&size=1&sort=createdAt%2Cdesc" -> jsonOk("""
                    {"code":0,"data":{"total":1,"list":[{"guid":"song/1+mix","id":17,"title":"Track One"}]}}
                    """);
                case "/track/metadata?trackGUID=song%2F1%2Bmix" -> jsonOk("""
                    {"code":400,"msg":"invalid arguments"}
                    """);
                case "/track/metadata?guid=song%2F1%2Bmix" -> jsonOk("""
                    {"code":0,"data":{"track":{"guid":"song/1+mix","accessStatus":0},"audioSpec":{"format":"wav"}}}
                    """);
                default -> Mono.error(new AssertionError("Unexpected fnOS query: " + query));
            };
        }, Instant::now);

        var tracks = provider.getPlaylist(ctx, FnMusicProvider.VIRTUAL_ALL_TRACKS_ID, 0, 1).block().tracks();
        assertThat(tracks).singleElement().satisfies(track -> assertThat(track.ref())
            .isEqualTo(new ResourceRef(FnMusicProvider.ID, ctx.serverId(), ResourceKind.TRACK, "song/1+mix")));
        var play = provider.resolvePlay(ctx, tracks.getFirst().ref().itemId(), "original").block();
        assertThat(play.status()).isEqualTo(PlayStatus.FULL);
        assertThat(play.delivery()).isEqualTo(new SameOriginMediaRef(
            new ResourceRef(FnMusicProvider.ID, ctx.serverId(), ResourceKind.MEDIA, "song/1+mix"), "audio/wav", true));

        var request = provider.buildMediaRequest(ctx, ((SameOriginMediaRef) play.delivery()).mediaRef(),
            "bytes=12-23", "\"test-etag\"", null).block();
        assertThat(request.url()).isEqualTo(base + "/track/stream?guid=song%2F1%2Bmix");
        assertThat(request.headers()).containsEntry("Range", List.of("bytes=12-23"))
            .containsEntry("If-Range", List.of("\"test-etag\""));
        assertThat(queries).containsExactly("/track/list?page=1&size=1&sort=createdAt%2Cdesc",
            "/track/metadata?trackGUID=song%2F1%2Bmix", "/track/metadata?guid=song%2F1%2Bmix");
    }

    @ParameterizedTest
    @MethodSource("metadataRefusals")
    void propagatesMetadataRefusalsWithoutTryingAnAlternative(int code, String message, MusicErrorCode expected) {
        CallerContext ctx = personalContext();
        var provider = new FnMusicProvider(req -> {
            assertThat(req.url()).endsWith("/track/metadata?trackGUID=song-1");
            return jsonOk("""
                {"code":%d,"msg":"%s"}
                """.formatted(code, message));
        }, Instant::now);

        assertThatThrownBy(() -> provider.resolvePlay(ctx, "song-1", "original").block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected))
            .hasMessage(message);
    }

    private static Stream<Arguments> metadataRefusals() {
        return Stream.of(
            Arguments.of(120001, "invalid arguments", MusicErrorCode.REBIND_REQUIRED),
            Arguments.of(403, "invalid arguments", MusicErrorCode.FORBIDDEN),
            Arguments.of(404, "invalid arguments", MusicErrorCode.NOT_FOUND),
            Arguments.of(429, "invalid arguments", MusicErrorCode.RATE_LIMITED),
            Arguments.of(5001, "playback refused", MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void rejectsLegacyMetadataForADifferentTrack() {
        CallerContext ctx = personalContext();
        var provider = new FnMusicProvider(req -> {
            if (req.url().endsWith("/track/metadata?trackGUID=song-1")) {
                return jsonOk("""
                    {"code":400,"msg":"invalid arguments"}
                    """);
            }
            assertThat(req.url()).endsWith("/track/metadata?guid=song-1");
            return jsonOk("""
                {"code":0,"data":{"guid":"song-2"}}
                """);
        }, Instant::now);

        assertThatThrownBy(() -> provider.resolvePlay(ctx, "song-1", "original").block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR))
            .hasMessage("fnOS returned different track metadata");
    }

    @Test
    void boundsRecentHistoryAndUsesTheExplicitTrackGuidOverTheRowId() {
        CallerContext ctx = personalContext();
        var provider = new FnMusicProvider(req -> {
            assertThat(req.url()).endsWith("/play-history/list?page=1&size=2");
            return jsonOk("""
                {"code":0,"data":[
                  {"guid":"history-1","trackGUID":"actual/first","track":{"id":"row-1","title":"Newest"}},
                  {"guid":"history-2","song":{"guid":"actual/second","title":"Before"}},
                  {"guid":"history-3","trackGUID":"actual/third","title":"Outside requested page"}]}
                """);
        }, Instant::now);

        var recent = provider.getRecentTracks(ctx, 2).block();
        assertThat(recent).extracting(t -> t.ref().itemId()).containsExactly("actual/first", "actual/second");
        assertThat(recent).extracting(t -> t.ref().serverId()).containsOnly(ctx.serverId());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedRemovals")
    void verifiesTheEntireSelectionBeforeGuidRemoval(
        String scenario, List<String> ids, List<Integer> indices, String lastId, MusicErrorCode code, String reason
    ) {
        CallerContext ctx = personalContext();
        var requests = new ArrayList<SafeHttpClient.Request>();
        var provider = playlistFixture(ctx, lastId, requests);

        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(ctx, "pl+1", ids, indices).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(code))
            .hasMessageContaining(reason);
        assertThat(requests).noneMatch(req -> "POST".equals(req.method()));
    }

    private static Stream<Arguments> rejectedRemovals() {
        return Stream.of(
            Arguments.of("duplicate outside the requested page", List.of("tr-first"), List.of(0), "tr-first",
                MusicErrorCode.CONFLICT, "multiple"),
            Arguments.of("duplicate GUID without positions", List.of("tr-first"), List.of(), "tr-first",
                MusicErrorCode.CONFLICT, "multiple"),
            Arguments.of("position changed", List.of("tr-last"), List.of(0), "tr-last",
                MusicErrorCode.CONFLICT, "entries changed"),
            Arguments.of("position outside the current list", List.of("tr-last"), List.of(101), "tr-last",
                MusicErrorCode.CONFLICT, "positions changed"),
            Arguments.of("absent ID in multi-select", List.of("tr-first", "missing"), List.of(), "tr-last",
                MusicErrorCode.NOT_FOUND, "missing"),
            Arguments.of("multi-select IDs and positions disagree", List.of("tr-first", "tr-last"), List.of(100, 0), "tr-last",
                MusicErrorCode.CONFLICT, "entries changed"),
            Arguments.of("duplicate requested GUID", List.of("tr-first", "tr-first"), List.of(), "tr-last",
                MusicErrorCode.INVALID_ARGUMENT, "Duplicate"),
            Arguments.of("repeat of a raw position", List.of("tr-first", "tr-last"), List.of(0, 0), "tr-last",
                MusicErrorCode.INVALID_ARGUMENT, "index"),
            Arguments.of("selection cardinality mismatch", List.of("tr-first", "tr-last"), List.of(0), "tr-last",
                MusicErrorCode.INVALID_ARGUMENT, "same number")
        );
    }

    @Test
    void removesUnambiguousGuidsAfterReadingBothBoundPlaylistPages() {
        CallerContext ctx = personalContext();
        var requests = new ArrayList<SafeHttpClient.Request>();
        var provider = playlistFixture(ctx, "tr-last", requests);

        provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("tr-last", "tr-first"), List.of(100, 0)).block();
        assertThat(requests).extracting(SafeHttpClient.Request::method).containsExactly("GET", "GET", "GET", "GET", "POST");
        assertThat(requests.getLast().url()).endsWith("/playlist/remove-track");
        assertThat(new String(requests.getLast().body(), StandardCharsets.UTF_8))
            .contains("\"guid\":\"pl+1\"", "\"trackGUIDs\":[\"tr-last\",\"tr-first\"]");

        requests.clear();
        provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("tr-first"), List.of()).block();
        assertThat(new String(requests.getLast().body(), StandardCharsets.UTF_8)).contains("\"trackGUIDs\":[\"tr-first\"]");
    }

    @Test
    void refusesToMutateWhenRevisionChangesDuringThePagedPreflight() {
        CallerContext ctx = personalContext();
        var requests = new ArrayList<SafeHttpClient.Request>();
        var provider = playlistFixture(ctx, "tr-last", requests, 1760000001L);

        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("tr-last"), List.of(100)).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.CONFLICT))
            .hasMessageContaining("revision changed");
        assertThat(requests).noneMatch(req -> "POST".equals(req.method()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singlePageRevisions")
    void checksTheSelectedRevisionAroundASinglePageScan(
        String scenario, String selectedRevision, String initialRevision, String finalRevision, List<String> methods
    ) {
        CallerContext ctx = personalContext();
        var requests = new ArrayList<SafeHttpClient.Request>();
        var provider = new FnMusicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            assertThat(req.url()).startsWith(ctx.serverBaseUrl() + "/music/api/v1/");
            requests.add(req);
            if (req.url().endsWith("/playlist/detail?guid=pl%2B1")) {
                String revision = requests.size() == 1 ? initialRevision : finalRevision;
                String updatedAt = revision == null ? "" : ",\"updatedAt\":" + revision;
                return jsonOk("""
                    {"code":0,"data":{"guid":"pl+1","isOwner":true,"trackCount":1%s}}
                    """.formatted(updatedAt));
            }
            if (req.url().endsWith("/track/playlist-detail/list?playlistGUID=pl%2B1&page=1&size=100")) {
                return jsonOk("""
                    {"code":0,"data":{"total":1,"list":[{"guid":"row-id","trackGUID":"track/guid"}]}}
                    """);
            }
            assertThat(req.url()).endsWith("/playlist/remove-track");
            return jsonOk("{\"code\":0,\"data\":{}}");
        }, Instant::now);

        var removal = provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("track/guid"), List.of(0), selectedRevision);
        if (methods.contains("POST")) {
            removal.block();
            assertThat(new String(requests.getLast().body(), StandardCharsets.UTF_8))
                .contains("\"guid\":\"pl+1\"", "\"trackGUIDs\":[\"track/guid\"]");
        } else {
            assertThatThrownBy(removal::block).isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.CONFLICT)).hasMessageContaining("Refresh");
        }
        assertThat(requests).extracting(SafeHttpClient.Request::method).containsExactlyElementsOf(methods);
    }

    private static Stream<Arguments> singlePageRevisions() {
        return Stream.of(
            Arguments.of("the current version matches", "1760000000", "1760000000", "1760000000", List.of("GET", "GET", "GET", "POST")),
            Arguments.of("the selection was stale before the scan", "1760000000", "1760000001", "1760000001", List.of("GET")),
            Arguments.of("the revision changed during the scan", "1760000000", "1760000000", "1760000001", List.of("GET", "GET", "GET")),
            Arguments.of("the upstream stopped reporting a revision", "1760000000", "1760000000", null, List.of("GET", "GET", "GET")),
            Arguments.of("the upstream supplies no revision", null, null, null, List.of("GET", "GET", "POST"))
        );
    }

    @Test
    void rejectsMissingPreflightResponseBeforeWriting() {
        CallerContext ctx = personalContext();
        var requests = new ArrayList<SafeHttpClient.Request>();
        var provider = new FnMusicProvider(req -> {
            requests.add(req);
            if (req.url().contains("/playlist/detail?")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"mine\",\"trackCount\":1}}");
            }
            if (req.url().contains("/track/playlist-detail/list")) return Mono.empty();
            return jsonOk("{\"code\":0}");
        }, Instant::now);

        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(ctx, "mine", List.of("song"), List.of(0)).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR))
            .hasMessageContaining("missing");
        assertThat(requests).noneMatch(req -> "POST".equals(req.method()));
    }

    @Test
    void returnsAbsoluteRawPositionsForTheVersionOfAnEditablePlaylist() {
        CallerContext ctx = personalContext();
        var provider = playlistFixture(ctx, "tr-last", new ArrayList<>());

        var playlist = provider.getPlaylist(ctx, "pl+1", 100, 100).block();
        assertThat(playlist.tracks()).singleElement().satisfies(track -> {
            assertThat(track.ref().itemId()).isEqualTo("tr-last");
            assertThat(track.opaqueIds()).containsEntry("playlistRowIndex", "100")
                .containsEntry("playlistRowRevision", "1760000000");
            assertThat(ResourceRefCodec.decode(track.opaqueIds().get("playlistRowRef")))
                .isEqualTo(new ResourceRef(FnMusicProvider.ID, ctx.serverId(), ResourceKind.PLAYLIST, "pl+1"));
        });
    }

    private static FnMusicProvider playlistFixture(
        CallerContext ctx, String lastId, List<SafeHttpClient.Request> requests
    ) {
        return playlistFixture(ctx, lastId, requests, 1760000000L);
    }

    private static FnMusicProvider playlistFixture(
        CallerContext ctx, String lastId, List<SafeHttpClient.Request> requests, long finalRevision
    ) {
        String firstPage = IntStream.range(0, 100)
            .mapToObj(index -> "{\"trackGUID\":\"" + (index == 0 ? "tr-first" : "unused-" + index) + "\"}")
            .collect(Collectors.joining(","));
        return new FnMusicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            assertThat(req.url()).startsWith(ctx.serverBaseUrl() + "/music/api/v1/");
            requests.add(req);
            if (req.url().endsWith("/playlist/detail?guid=pl%2B1")) {
                long version = requests.size() == 1 ? 1760000000L : finalRevision;
                return jsonOk("""
                    {"code":0,"data":{"guid":"pl+1","name":"My playlist","isOwner":true,"trackCount":101,"updatedAt":%d}}
                    """.formatted(version));
            }
            if (req.url().endsWith("/track/playlist-detail/list?playlistGUID=pl%2B1&page=1&size=100")) {
                return jsonOk("{\"code\":0,\"data\":{\"total\":101,\"list\":[" + firstPage + "]}}");
            }
            if (req.url().endsWith("/track/playlist-detail/list?playlistGUID=pl%2B1&page=2&size=100")) {
                return jsonOk("""
                    {"code":0,"data":{"total":101,"list":[{"guid":"playlist-row","trackGUID":"%s"}]}}
                    """.formatted(lastId));
            }
            if (req.url().endsWith("/playlist/remove-track")) return jsonOk("{\"code\":0,\"data\":{}}");
            return Mono.error(new AssertionError("Unexpected playlist endpoint"));
        }, Instant::now);
    }

    private static CallerContext personalContext() {
        return CallerContext.user("alice", "bind-a", UUID.randomUUID().toString(), "https://nas-a.example",
            null, Map.of("musicToken", "fixture-token", "accountId", "alice"), Map.of());
    }

    @Test
    void rejectsMediaRefFromAnotherNasBeforeConstructingAnUpstreamRequest() {
        CallerContext ctx = CallerContext.user("alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas-a.example", null, Map.of("musicToken", "fixture-token"), Map.of());
        var provider = new FnMusicProvider(req -> Mono.error(new AssertionError("Unexpected request")), Instant::now);
        var otherRef = new ResourceRef(FnMusicProvider.ID, UUID.randomUUID().toString(), ResourceKind.MEDIA, "same-id");

        assertThatThrownBy(() -> provider.buildMediaRequest(ctx, otherRef, "bytes=10-", null, null).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.INVALID_REF));
    }

    @Test
    void readsSearchAtAnUnalignedOffsetAcrossTwoUpstreamPages() {
        CallerContext ctx = CallerContext.user("alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas-a.example", null, Map.of("musicToken", "fixture-token"), Map.of());
        var provider = new FnMusicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            if (req.url().endsWith("/search/track?q=test&page=1&size=3")) {
                return jsonOk("""
                    {"code":0,"data":{"total":6,"list":[{"guid":"0"},{"guid":"1"},{"guid":"2"}]}}
                    """);
            }
            if (req.url().endsWith("/search/track?q=test&page=2&size=3")) {
                return jsonOk("""
                    {"code":0,"data":{"total":6,"list":[{"guid":"3"},{"guid":"4"},{"guid":"5"}]}}
                    """);
            }
            return Mono.error(new AssertionError("Unexpected test request " + req.url()));
        }, Instant::now);

        var page = provider.search(ctx, "test", SearchScope.TRACK, 2, 3).block().tracks();
        assertThat(page.items()).extracting(track -> track.ref().itemId()).containsExactly("2", "3", "4");
        assertThat(page.total()).isEqualTo(6);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextOffset()).isEqualTo(5);
    }

    @Test
    void rejectsBusinessErrorsOnHttpSuccessAndResponsesWithoutStatus() {
        CallerContext ctx = CallerContext.user("alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas-a.example", null, Map.of("musicToken", "fixture-token"), Map.of());
        var businessError = new FnMusicProvider(req -> jsonOk("""
            {"code":"403","msg":"只读曲库"}
            """), Instant::now);
        var malformed = new FnMusicProvider(req -> jsonOk("""
            {"data":{}}
            """), Instant::now);

        assertThatThrownBy(() -> businessError.setTrackLiked(ctx, "tr-1", true).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> malformed.setTrackLiked(ctx, "tr-1", false).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void bindsArtistAndAlbumPagesToTheirOwnNasEvenWhenIdsAreIdentical() {
        CallerContext first = CallerContext.user("same-user", "bind-a", UUID.randomUUID().toString(),
            "https://nas.example/a", null, Map.of("musicToken", "fixture-a"), Map.of());
        CallerContext second = CallerContext.user("same-user", "bind-b", UUID.randomUUID().toString(),
            "https://nas.example/b/music", null, Map.of("musicToken", "fixture-b"), Map.of());
        var provider = new FnMusicProvider(req -> {
            if (req.url().endsWith("same%2Bid&page=1&size=2")) {
                return jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{},{}]}}
                    """);
            }
            if (req.url().endsWith("/track/artist-detail/list?artistGUID=same%2Bid&page=2&size=2")) {
                assertThat(req.url()).startsWith("https://nas.example/a/music/api/v1/");
                assertThat(req.serverId()).isEqualTo(first.serverId());
                assertThat(req.headers().get("Cookie")).containsExactly("music-token=" + first.credentials().get("musicToken"));
                return jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{"guid":"same-track","title":"NAS A","coverId":"same-cover"}]}}
                    """);
            }
            if (req.url().endsWith("/track/album-detail/list?albumGUID=same%2Bid&page=2&size=2")) {
                assertThat(req.url()).startsWith("https://nas.example/b/music/api/v1/");
                assertThat(req.serverId()).isEqualTo(second.serverId());
                assertThat(req.headers().get("Cookie")).containsExactly("music-token=" + second.credentials().get("musicToken"));
                return jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{"guid":"same-track","title":"NAS B","coverId":"same-cover"}]}}
                    """);
            }
            return Mono.error(new AssertionError("Unexpected pagination endpoint"));
        }, Instant::now);

        assertThat(provider.getArtistTracks(first, "same+id", 2, 2).block().items())
            .singleElement().satisfies(track -> {
                assertThat(track.title()).isEqualTo("NAS A");
                assertThat(track.ref().serverId()).isEqualTo(first.serverId());
                assertThat(track.coverProxyRef().serverId()).isEqualTo(first.serverId());
            });
        var albumPage = provider.getAlbumTracks(second, "same+id", 2, 2).block();
        assertThat(albumPage.hasMore()).isFalse();
        assertThat(albumPage.nextOffset()).isEqualTo(3);
        assertThat(albumPage.items()).singleElement().satisfies(track -> {
            assertThat(track.title()).isEqualTo("NAS B");
            assertThat(track.ref().serverId()).isEqualTo(second.serverId());
            assertThat(track.coverProxyRef().serverId()).isEqualTo(second.serverId());
        });
    }

    @Test
    void includesVirtualPlaylistsOnceAcrossPersonalPlaylistPages() {
        CallerContext ctx = CallerContext.user("alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas-a.example", null, Map.of("musicToken", "fixture-token"), Map.of());
        var provider = new FnMusicProvider(req -> {
            String path = req.url().substring(req.url().indexOf("/api/v1") + "/api/v1".length());
            return switch (path) {
                case "/track/list?page=1&size=1&sort=createdAt%2Cdesc", "/favorite-track/list?page=1&size=1" ->
                    jsonOk("""
                        {"code":0,"data":{"total":1,"list":[{"guid":"first-track"}]}}
                        """);
                case "/playlist/list?page=1&size=1" -> jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{"guid":"pl-1","name":"One"}]}}
                    """);
                case "/playlist/list?page=1&size=2" -> jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{"guid":"pl-1","name":"One"},{"guid":"pl-2","name":"Two"}]}}
                    """);
                case "/playlist/list?page=2&size=2" -> jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{"guid":"pl-3","name":"Three"}]}}
                    """);
                default -> Mono.error(new AssertionError("Unexpected playlist pagination " + path));
            };
        }, Instant::now);

        var page = provider.getUserPlaylistPage(ctx, 1, 2).block();
        assertThat(page.items()).extracting(playlist -> playlist.ref().itemId())
            .containsExactly(FnMusicProvider.VIRTUAL_FAVORITES_ID, "pl-1");
        assertThat(page.items()).extracting(playlist -> playlist.ownedByCaller()).containsExactly(false, true);
        assertThat(page.total()).isEqualTo(5);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextOffset()).isEqualTo(3);

        var last = provider.getUserPlaylistPage(ctx, page.nextOffset(), 2).block();
        assertThat(last.items()).extracting(playlist -> playlist.ref().itemId()).containsExactly("pl-2", "pl-3");
        assertThat(last.hasMore()).isFalse();
    }

    @Test
    void doesNotInferNegativeLikesFromAnIncompleteFavoriteList() {
        CallerContext ctx = CallerContext.user("alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas-a.example", null, Map.of("musicToken", "fixture-token"), Map.of());
        var provider = new FnMusicProvider(req -> {
            if (req.url().endsWith("/favorite-track/list?page=1&size=100")) {
                return jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{"guid":"favorite-row","trackGUID":"track/guid"}]}}
                    """);
            }
            if (req.url().endsWith("/favorite-track/list?page=2&size=100")) {
                return jsonOk("""
                    {"code":0,"data":{"total":3,"list":[]}}
                    """);
            }
            if (req.url().endsWith("/favorite-track/list?page=1&size=1")) {
                return jsonOk("""
                    {"code":0,"data":{"total":3,"list":[{"guid":"favorite-row","trackGUID":"track/guid"}]}}
                    """);
            }
            if (req.url().endsWith("/track/metadata?trackGUID=another-track")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"another-track\"}}");
            }
            return Mono.error(new AssertionError("Unexpected favorite list request"));
        }, Instant::now);

        var likes = provider.getLikedTracks(ctx).block();
        assertThat(likes.ids()).containsExactly("track/guid");
        assertThat(likes.whole()).isFalse();
        assertThat(provider.getLikedTrackCount(ctx).block()).isEqualTo(3L);
        assertThatThrownBy(() -> provider.areTracksLiked(ctx, List.of("another-track")).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void readsSingleTrackLikeStatusWithoutScanningTheFavoritesCollection() {
        CallerContext ctx = personalContext();
        var provider = new FnMusicProvider(req -> {
            if (req.url().endsWith("/track/metadata?trackGUID=starred")) {
                return jsonOk("{\"code\":0,\"data\":{\"track\":{\"guid\":\"starred\",\"isFavorite\":true}}}");
            }
            if (req.url().endsWith("/track/metadata?trackGUID=unstarred")) {
                return jsonOk("{\"code\":0,\"data\":{\"track\":{\"guid\":\"unstarred\",\"isFavorite\":false}}}");
            }
            return Mono.error(new AssertionError("Unexpected favorite list request"));
        }, Instant::now);

        assertThat(provider.areTracksLiked(ctx, List.of("starred")).block()).containsExactlyEntriesOf(Map.of("starred", true));
        assertThat(provider.areTracksLiked(ctx, List.of("unstarred")).block()).containsExactlyEntriesOf(Map.of("unstarred", false));
    }

    @Test
    void confirmsEndOfFavoritesWhenTheUpstreamOmitsTotal() {
        CallerContext ctx = CallerContext.user("alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas-a.example", null, Map.of("musicToken", "fixture-token"), Map.of());
        var provider = new FnMusicProvider(req -> {
            if (req.url().endsWith("/favorite-track/list?page=1&size=100")) {
                return jsonOk("""
                    {"code":0,"data":{"list":[{"guid":"track-1"}]}}
                    """);
            }
            if (req.url().endsWith("/favorite-track/list?page=2&size=100")) {
                return jsonOk("""
                    {"code":0,"data":{"list":[{"guid":"track-2"}]}}
                    """);
            }
            if (req.url().endsWith("/favorite-track/list?page=3&size=100")) {
                return jsonOk("""
                    {"code":0,"data":{"list":[]}}
                    """);
            }
            return Mono.error(new AssertionError("Unexpected favorite list request"));
        }, Instant::now);

        var likes = provider.getLikedTracks(ctx).block();
        assertThat(likes.ids()).containsExactlyInAnyOrder("track-1", "track-2");
        assertThat(likes.whole()).isTrue();
    }

    @Test
    void enforcesAccountOnlySha256LoginAndProxiedMedia() {
        AtomicReference<SafeHttpClient.Request> lastReq = new AtomicReference<>();
        SafeHttpClient stub = req -> {
            lastReq.set(req);
            if (req.url().endsWith("/user/password-login")) {
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("music-token=tok-xyz; HttpOnly; Path=/")),
                    "{\"code\":0,\"data\":{}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/user/me")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"guid\":\"u-99\",\"nickname\":\"Sky\"}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/track/metadata")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"audioSpec\":{\"format\":\"flac\",\"bitrate\":1024000},\"track\":{\"guid\":\"g-1\",\"title\":\"Hi\"}}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":0,\"data\":{\"list\":[{\"content\":\"[00:01.00]hello\"}]}}".getBytes(StandardCharsets.UTF_8)));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-08T00:00:00Z"));
        assertThat(fn.capability(MusicProvider.ExploreCapability.class)).isEmpty();
        assertThat(fn.requiresAccountForSearch()).isTrue();
        assertThat(fn.descriptor().allowedRelaySuffixes()).containsExactly("5ddd.com", "fnos.net");

        // 游客不可访问
        assertThatThrownBy(() -> fn.resolvePlay(CallerContext.guest(Map.of()), "g-1", "original").block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.AUTH_REQUIRED);

        String srvId = UUID.randomUUID().toString();
        String fixedDev = "0123456789abcdef0123456789abcdef";
        var confirmed = fn.confirmAuth("password", srvId, "https://nas.local:5666",
            Map.of("username", "sky", "password", "secret"), Map.of("deviceId", fixedDev), Map.of()).block();
        assertThat(confirmed.accountId()).isEqualTo("u-99");
        assertThat(confirmed.credentialFields().get("musicToken")).isEqualTo("tok-xyz");
        assertThat(FnMusicProvider.sha256Hex("secret")).hasSize(64);

        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "https://nas.local:5666", null,
            confirmed.credentialFields(), confirmed.deviceFields());
        var play = fn.resolvePlay(ctx, "g-1", "original").block();
        assertThat(play.delivery()).isInstanceOf(SameOriginMediaRef.class);
        assertThat(lastReq.get().headers().get("authx")).isNotEmpty();

        var lrc = fn.getLyrics(ctx, "g-1").block();
        assertThat(lastReq.get().url()).contains("/lyric/list?trackGUID=g-1");
        assertThat(lrc.unverifiedFormat()).isTrue();
        assertThat(lrc.tracks()).hasSize(1);
    }

    @Test
    void supportsJsonUserTokenNestedUserProfileMsgEnvelopeAndMusicBaseSuffix() {
        List<String> urls = new ArrayList<>();
        SafeHttpClient stub = req -> {
            urls.add(req.url());
            if (req.url().endsWith("/music/api/v1/user/password-login")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"msg\":\"ok\",\"data\":{\"userToken\":\"json-tok-1\"}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/music/api/v1/user/me")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"user\":{\"id\":\"uid-42\",\"name\":\"fn-alice\"}}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/track/metadata")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":5001,\"msg\":\"无效凭据\"}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-09T07:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        var confirmed = fn.confirmAuth("password", srvId, "http://10.255.255.246:5666/music/",
            Map.of("username", "alice", "password", "pw"), Map.of(), Map.of()).block();
        assertThat(confirmed).isNotNull();
        assertThat(confirmed.accountId()).isEqualTo("uid-42");
        assertThat(confirmed.profile().nickname()).isEqualTo("fn-alice");
        assertThat(confirmed.credentialFields().get("musicToken")).isEqualTo("json-tok-1");
        assertThat(urls).containsExactly(
            "http://10.255.255.246:5666/music/api/v1/user/password-login",
            "http://10.255.255.246:5666/music/api/v1/user/me");

        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "http://10.255.255.246:5666/music/", null,
            confirmed.credentialFields(), confirmed.deviceFields());
        assertThatThrownBy(() -> fn.getTracks(ctx, List.of("t1")).block())
            .isInstanceOf(MusicException.class)
            .hasMessageContaining("无效凭据");
    }

    @Test
    void computesDeterministicAuthxSignatureForGetAndPostRequests() throws Exception {
        String nonce = "123456";
        long ts = 1_700_000_000_000L;

        String getUrl = "http://10.255.255.246:5666/music/api/v1/track/list?size=50&sort=createdAt%2Cdesc&dropA=undefined&dropB=null&page=1";
        String getAuthx = FnMusicProvider.buildAuthxHeader(getUrl, null, nonce, ts);
        String canonical = "page=1&size=50&sort=createdAt,desc";
        String getDataHash = md5Hex(canonical.getBytes(StandardCharsets.UTF_8));
        String expectedGetSign = md5Hex(("NDzZTVxnRKP8Z0jXg1VAMonaG8akvh_/music/api/v1/track/list_"
            + nonce + "_" + ts + "_" + getDataHash + "_6D5602D4-A342-4799-A0F0-BB795E7167D0")
            .getBytes(StandardCharsets.UTF_8));
        assertThat(getAuthx).isEqualTo("nonce=123456&timestamp=1700000000000&sign=" + expectedGetSign);

        byte[] postBody = "{\"trackGUID\":\"t-99\"}".getBytes(StandardCharsets.UTF_8);
        String postUrl = "https://nas.local:5666/music/api/v1/favorite-track/create";
        String postAuthx = FnMusicProvider.buildAuthxHeader(postUrl, postBody, nonce, ts);
        String postDataHash = md5Hex(postBody);
        String expectedPostSign = md5Hex(("NDzZTVxnRKP8Z0jXg1VAMonaG8akvh_/music/api/v1/favorite-track/create_"
            + nonce + "_" + ts + "_" + postDataHash + "_6D5602D4-A342-4799-A0F0-BB795E7167D0")
            .getBytes(StandardCharsets.UTF_8));
        assertThat(postAuthx).isEqualTo("nonce=123456&timestamp=1700000000000&sign=" + expectedPostSign);
    }

    @Test
    void loadsVirtualAndCustomPlaylistsAlbumsArtistsAndPlaylistDetail() {
        List<String> requestedUrls = new ArrayList<>();
        SafeHttpClient stub = req -> {
            requestedUrls.add(req.url());
            if (req.url().endsWith("/playlist/list")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"pl-1\",\"name\":\"自建歌单\",\"coverId\":\"playlist_c1\",\"trackCount\":1}],\"total\":1}}");
            }
            if (req.url().contains("/track/list?page=1&size=1&")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-1\",\"title\":\"Song A\",\"coverId\":\"track_a\"}],\"total\":42}}");
            }
            if (req.url().contains("/favorite-track/list?page=1&size=1")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-fav\",\"title\":\"Fav A\",\"album\":{\"guid\":\"al-1\",\"name\":\"Alb 1\",\"coverId\":\"album_f\"}}],\"total\":5}}");
            }
            if (req.url().contains("/album/list?page=1&size=50")) {
                return jsonOk("""
                    {"code":0,"data":{"total":51,"list":[%s]}}
                    """.formatted(String.join(",", java.util.Collections.nCopies(50, "{}"))));
            }
            if (req.url().contains("/album/list?page=2&size=50")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"al-51\",\"name\":\"Page 2 Album\",\"coverId\":\"album_51\"}],\"total\":51}}");
            }
            if (req.url().contains("/track/list?page=1&size=10")) {
                return jsonOk("""
                    {"code":0,"data":{"list":[{},{},{},{},{},{},{},{},{},{}]}}
                    """);
            }
            if (req.url().contains("/track/list?page=2&size=10")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-11\",\"title\":\"Song 11\",\"artists\":[{\"guid\":\"ar-1\",\"name\":\"Singer 1\"}],\"album\":{\"guid\":\"al-2\",\"name\":\"Alb 2\",\"coverId\":\"album_2\"},\"duration\":245000,\"accessStatus\":0},{\"guid\":\"tr-12\",\"title\":\"Missing File\",\"accessStatus\":1,\"duration\":1478}],\"total\":15}}");
            }
            if (req.url().contains("/favorite-track/list?page=1&size=20")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-fav\",\"title\":\"Fav A\",\"duration\":120000}],\"total\":1}}");
            }
            if (req.url().endsWith("/playlist/detail?guid=pl-1")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"pl-1\",\"name\":\"自建歌单\",\"coverId\":\"playlist_c1\",\"trackCount\":2}}");
            }
            if (req.url().contains("/track/playlist-detail/list?playlistGUID=pl-1&page=1&size=50")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-1\",\"title\":\"Song A\",\"duration\":200000}],\"total\":2}}");
            }
            if (req.url().endsWith("/album/detail?guid=al-9")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"al-9\",\"name\":\"Album Nine\",\"coverId\":\"album_9\",\"artists\":[{\"guid\":\"ar-9\",\"name\":\"Artist Nine\",\"coverId\":\"artist_9\"}]}}");
            }
            if (req.url().contains("/track/album-detail/list?albumGUID=al-9&page=1&size=200")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-a9\",\"title\":\"Track 9\",\"duration\":210000}],\"total\":1}}");
            }
            if (req.url().endsWith("/album/detail?guid=al-fallback")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"al-fallback\",\"name\":\"Fallback Album\",\"coverID\":\"album_fb\",\"artists\":[]}}");
            }
            if (req.url().contains("/track/album-detail/list?albumGUID=al-fallback&page=1&size=200")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-fb-1\",\"title\":\"FB 1\",\"artists\":[{\"guid\":\"ar-fb\",\"name\":\"Cola Lee\"}],\"duration\":164847},{\"guid\":\"tr-fb-2\",\"title\":\"FB 2\",\"artists\":[{\"guid\":\"ar-fb\",\"name\":\"Cola Lee\"}],\"duration\":95000}],\"total\":2}}");
            }
            if (req.url().endsWith("/artist/detail?guid=ar-9")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"ar-9\",\"name\":\"Artist Nine\",\"coverId\":\"artist_9\",\"bio\":\"Bio\"}}");
            }
            if (req.url().contains("/track/artist-detail/list?artistGUID=ar-9&page=1&size=100")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-a9\",\"title\":\"Track 9\",\"duration\":210000}],\"total\":1}}");
            }
            if (req.url().contains("/album/artist-detail/list?artistGUID=ar-9&page=1&size=100")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"al-9\",\"name\":\"Album Nine\",\"coverId\":\"album_9\"}],\"total\":1}}");
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-09T08:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.user("alice", "b1", srvId, "http://10.255.255.246:5666", null,
            Map.of("musicToken", "tok-1"), Map.of("deviceId", "0123456789abcdef0123456789abcdef"));

        var playlists = fn.getUserPlaylists(ctx).block();
        assertThat(playlists).hasSize(3);
        assertThat(playlists.get(0).ref().itemId()).isEqualTo(FnMusicProvider.VIRTUAL_ALL_TRACKS_ID);
        assertThat(playlists.get(0).title()).isEqualTo("全部歌曲");
        assertThat(playlists.get(0).trackCount()).isEqualTo(42);
        assertThat(playlists.get(0).coverProxyRef().itemId()).isEqualTo("track_a");
        assertThat(playlists.get(0).ownedByCaller()).isFalse();

        assertThat(playlists.get(1).ref().itemId()).isEqualTo(FnMusicProvider.VIRTUAL_FAVORITES_ID);
        assertThat(playlists.get(1).title()).isEqualTo("我喜欢的音乐");
        assertThat(playlists.get(1).trackCount()).isEqualTo(5);
        assertThat(playlists.get(1).coverProxyRef().itemId()).isEqualTo("album_f");

        assertThat(playlists.get(2).ref().itemId()).isEqualTo("pl-1");
        assertThat(playlists.get(2).title()).isEqualTo("自建歌单");

        var albums = fn.getSavedAlbums(ctx, 50, 50).block();
        assertThat(albums).hasSize(1);
        assertThat(albums.get(0).ref().itemId()).isEqualTo("al-51");
        assertThat(albums.get(0).title()).isEqualTo("Page 2 Album");

        var allDetail = fn.getPlaylist(ctx, FnMusicProvider.VIRTUAL_ALL_TRACKS_ID, 10, 10).block();
        assertThat(allDetail.summary().title()).isEqualTo("全部歌曲");
        assertThat(allDetail.total()).isEqualTo(15);
        assertThat(allDetail.hasMore()).isTrue();
        assertThat(allDetail.tracks()).hasSize(2);
        assertThat(allDetail.tracks().get(0).artists()).extracting("name").containsExactly("Singer 1");
        assertThat(allDetail.tracks().get(0).album().title()).isEqualTo("Alb 2");
        assertThat(allDetail.tracks().get(0).coverProxyRef().itemId()).isEqualTo("album_2");
        assertThat(allDetail.tracks().get(0).availabilityHint()).isEqualTo(AvailabilityHint.FREE_FULL);
        assertThat(allDetail.tracks().get(1).availabilityHint()).isEqualTo(AvailabilityHint.UNAVAILABLE);
        assertThat(allDetail.tracks().get(1).durationMs()).isEqualTo(1478L);

        var favDetail = fn.getPlaylist(ctx, FnMusicProvider.VIRTUAL_FAVORITES_ID, 0, 20).block();
        assertThat(favDetail.tracks()).hasSize(1);
        assertThat(favDetail.hasMore()).isFalse();

        var realPlDetail = fn.getPlaylist(ctx, "pl-1", 0, 50).block();
        assertThat(realPlDetail.tracks()).hasSize(1);
        assertThat(realPlDetail.total()).isEqualTo(2);
        assertThat(realPlDetail.hasMore()).isTrue();

        var alDetail = fn.getAlbum(ctx, "al-9").block();
        assertThat(alDetail.artists()).extracting("name").containsExactly("Artist Nine");
        assertThat(alDetail.tracks()).hasSize(1);

        var alFallback = fn.getAlbum(ctx, "al-fallback").block();
        assertThat(alFallback.summary().coverProxyRef().itemId()).isEqualTo("album_fb");
        assertThat(alFallback.artists()).extracting("name").containsExactly("Cola Lee");
        assertThat(alFallback.tracks()).hasSize(2);

        var arDetail = fn.getArtist(ctx, "ar-9").block();
        assertThat(arDetail.summary().name()).isEqualTo("Artist Nine");
        assertThat(arDetail.hotTracks()).hasSize(1);
        assertThat(arDetail.albums()).hasSize(1);
        assertThat(requestedUrls).anyMatch(u -> u.contains("/track/album-detail/list?albumGUID=al-9"));
    }

    @Test
    void toleratesVirtualProbeErrorsButPropagatesRebindRequiredOnUserPlaylists() {
        SafeHttpClient nonAuthFailStub = req -> {
            if (req.url().endsWith("/playlist/list")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"pl-only\",\"name\":\"Only\"}],\"total\":1}}");
            }
            return Mono.just(new SafeHttpClient.Response(500, Map.of(), new byte[0]));
        };
        var fn1 = new FnMusicProvider(nonAuthFailStub, () -> Instant.parse("2026-12-09T08:00:00Z"));
        CallerContext ctx = CallerContext.user("alice", "b1", UUID.randomUUID().toString(),
            "http://10.255.255.246:5666", null, Map.of("musicToken", "tok-1"), Map.of());
        var res = fn1.getUserPlaylists(ctx).block();
        assertThat(res).hasSize(1);
        assertThat(res.get(0).ref().itemId()).isEqualTo("pl-only");

        SafeHttpClient authExpiredStub = req -> {
            if (req.url().endsWith("/playlist/list")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[],\"total\":0}}");
            }
            return jsonOk("{\"code\":120001,\"msg\":\"token expired\"}");
        };
        var fn2 = new FnMusicProvider(authExpiredStub, () -> Instant.parse("2026-12-09T08:00:00Z"));
        assertThatThrownBy(() -> fn2.getUserPlaylists(ctx).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.REBIND_REQUIRED);
    }

    @Test
    void carriesAnUpstreamPrivatePlaylistDenialInsteadOfReturningAnEmptySuccessfulPage() {
        CallerContext ctx = personalContext();
        var provider = new FnMusicProvider(req -> {
            if (req.url().contains("/playlist/list")) return jsonOk("{\"code\":0,\"data\":{\"total\":0}}");
            return jsonOk("{\"code\":403,\"message\":\"private library denied\"}");
        }, Instant::now);

        assertThatThrownBy(() -> provider.getUserPlaylistPage(ctx, 0, 10).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN))
            .hasMessageContaining("private library denied");
    }

    @Test
    void handlesSearchSuggestLyricsPlaybackMimesRecentAndPlaylistWrites() {
        List<SafeHttpClient.Request> requests = new ArrayList<>();
        SafeHttpClient stub = req -> {
            requests.add(req);
            if (req.url().contains("/search/track?q=hi&page=1&size=10")) {
                return jsonOk("""
                    {"code":0,"data":{"list":[{},{},{},{},{},{},{},{},{},{}]}}
                    """);
            }
            if (req.url().contains("/search/track?q=hi&page=2&size=10")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-s1\",\"title\":\"Found\",\"duration\":123000}],\"total\":25}}");
            }
            if (req.url().contains("/search/suggest?q=hi")) {
                return jsonOk("{\"code\":0,\"data\":{\"track\":[{\"guid\":\"tr-1\",\"title\":\"Hi Track\"}],\"album\":[{\"guid\":\"al-1\",\"name\":\"Hi Album\"}],\"artist\":[],\"playlist\":[]}}");
            }
            if (req.url().contains("/lyric/list?trackGUID=tr-lrc")) {
                return jsonOk("{\"code\":0,\"data\":{\"preferred\":\"lrc-2\",\"list\":[{\"guid\":\"lrc-1\",\"content\":\"[00:01.00]old\"},{\"guid\":\"lrc-2\",\"content\":\"[00:02.00]preferred line\"}]}}");
            }
            if (req.url().contains("/track/metadata?trackGUID=tr-m4a")) {
                return jsonOk("{\"code\":0,\"data\":{\"audioSpec\":{\"format\":\"m4a\",\"bitrate\":320000},\"track\":{\"guid\":\"tr-m4a\",\"title\":\"AAC Track\",\"artists\":[{\"guid\":\"ar-1\",\"name\":\"Singer\"}],\"album\":{\"guid\":\"al-1\",\"name\":\"Alb\",\"coverId\":\"al_c\"}}}}");
            }
            if (req.url().contains("/play-history/list?page=1&size=15")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"track\":{\"guid\":\"tr-r1\",\"title\":\"Recent Song\",\"duration\":90000}}],\"total\":1}}");
            }
            if (req.url().endsWith("/favorite-track/create")) {
                return jsonOk("{\"code\":0,\"data\":{}}");
            }
            if (req.url().endsWith("/playlist/create")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"pl-new\",\"name\":\"新建歌单\"}}");
            }
            if (req.url().endsWith("/playlist/detail?guid=pl-new")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"pl-new\",\"trackCount\":2}}");
            }
            if (req.url().endsWith("/track/playlist-detail/list?playlistGUID=pl-new&page=1&size=100")) {
                return jsonOk("{\"code\":0,\"data\":{\"total\":2,\"list\":[{\"guid\":\"tr-1\"},{\"guid\":\"tr-2\"}]}}");
            }
            if (req.url().endsWith("/playlist/add-track")
                || req.url().endsWith("/playlist/remove-track")
                || req.url().endsWith("/playlist/delete")) {
                return jsonOk("{\"code\":0,\"data\":{}}");
            }
            if (req.url().contains("/favorite-track/list?page=1&size=100")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"fav-1\"},{\"track\":{\"guid\":\"fav-2\"}}],\"total\":2}}");
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-09T09:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.user("alice", "b1", srvId, "https://nas.local:5666/music", null,
            Map.of("musicToken", "tok-1"), Map.of());

        var searchRes = fn.search(ctx, "hi", SearchScope.TRACK, 10, 10).block();
        assertThat(searchRes.tracks().items()).extracting("title").containsExactly("Found");
        assertThat(searchRes.tracks().hasMore()).isTrue();

        var suggestions = fn.suggest(ctx, "hi").block();
        assertThat(suggestions).hasSize(2);
        assertThat(suggestions.get(0).scope()).isEqualTo(SearchScope.TRACK);
        assertThat(suggestions.get(0).ref().kind()).isEqualTo(ResourceKind.TRACK);
        assertThat(suggestions.get(1).scope()).isEqualTo(SearchScope.ALBUM);
        assertThat(suggestions.get(1).ref().kind()).isEqualTo(ResourceKind.ALBUM);

        var lrc = fn.getLyrics(ctx, "tr-lrc").block();
        assertThat(lrc.tracks()).hasSize(1);
        assertThat(lrc.tracks().get(0).content()).isEqualTo("[00:02.00]preferred line");

        var tracks = fn.getTracks(ctx, List.of("tr-m4a")).block();
        assertThat(tracks).hasSize(1);
        assertThat(tracks.get(0).title()).isEqualTo("AAC Track");
        assertThat(tracks.get(0).coverProxyRef().itemId()).isEqualTo("al_c");

        var play = fn.resolvePlay(ctx, "tr-m4a", "original").block();
        assertThat(((SameOriginMediaRef) play.delivery()).contentTypeHint()).isEqualTo("audio/mp4");

        var recent = fn.getRecentTracks(ctx, 15).block();
        assertThat(recent).hasSize(1);
        assertThat(recent.get(0).title()).isEqualTo("Recent Song");

        var likes = fn.getLikedTrackIds(ctx).block();
        assertThat(likes).containsExactlyInAnyOrder("fav-1", "fav-2");

        fn.setTrackLiked(ctx, "tr-99", true).block();
        var created = fn.createPlaylist(ctx, "新建歌单", true).block();
        assertThat(created.ref().itemId()).isEqualTo("pl-new");
        fn.addTracksToPlaylist(ctx, "pl-new", List.of("tr-1", "tr-2")).block();
        fn.removeTracksFromPlaylist(ctx, "pl-new", List.of("tr-1"), List.of(0)).block();
        fn.deletePlaylist(ctx, "pl-new").block();

        String favCreateBody = new String(requests.stream()
            .filter(r -> r.url().endsWith("/favorite-track/create"))
            .findFirst().orElseThrow().body(), StandardCharsets.UTF_8);
        assertThat(favCreateBody).contains("\"trackGUID\":\"tr-99\"");

        String createPlBody = new String(requests.stream()
            .filter(r -> r.url().endsWith("/playlist/create"))
            .findFirst().orElseThrow().body(), StandardCharsets.UTF_8);
        assertThat(createPlBody).isEqualTo("{\"name\":\"新建歌单\"}");

        String addTrackBody = new String(requests.stream()
            .filter(r -> r.url().endsWith("/playlist/add-track"))
            .findFirst().orElseThrow().body(), StandardCharsets.UTF_8);
        assertThat(addTrackBody).contains("\"guid\":\"pl-new\"").contains("\"trackGUIDs\":[\"tr-1\",\"tr-2\"]");

        assertThatThrownBy(() -> fn.deletePlaylist(ctx, FnMusicProvider.VIRTUAL_ALL_TRACKS_ID).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.FORBIDDEN);
        assertThatThrownBy(() -> fn.addTracksToPlaylist(ctx, FnMusicProvider.VIRTUAL_FAVORITES_ID, List.of("tr-1")).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.FORBIDDEN);
    }

    private static Mono<SafeHttpClient.Response> jsonOk(String json) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
    }

    private static String md5Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
    }

    @Test
    void acceptsLyricsTextAndIgnoresMetadataOnlyObjects() {
        var provider = new FnMusicProvider(req -> jsonOk(req.url().endsWith("empty") ? """
            {"code":0,"data":{"list":[{"guid":"meta","lyrics":{"id":42}}]}}
            """ : """
            {"code":0,"data":{"list":[{"guid":"song","lyrics":"[00:01]hello"}]}}
            """), Instant::now);
        assertThat(provider.getLyrics(personalContext(), "song").block().tracks())
            .extracting(track -> track.fallbackText()).containsExactly("hello");
        assertThat(provider.getLyrics(personalContext(), "empty").block().tracks()).isEmpty();
    }

    @Test
    void followsPlaylistTotalAndRejectsRepeatedPages() {
        for (boolean repeat : List.of(false, true)) {
            var provider = new FnMusicProvider(req -> {
                if (!req.url().contains("/playlist/list")) return jsonOk("""
                    {"code":0,"data":{"total":0}}
                    """);
                String id = !repeat && req.url().endsWith("page=2&size=1") ? "b" : "a";
                return jsonOk("""
                    {"code":0,"data":{"total":2,"list":[{"guid":"%s"}]}}
                    """.formatted(id));
            }, Instant::now);
            if (repeat) {
                assertThatThrownBy(() -> provider.getUserPlaylists(personalContext()).block())
                    .isInstanceOf(MusicException.class).hasMessageContaining("重复");
            } else {
                assertThat(provider.getUserPlaylists(personalContext()).block())
                    .extracting(item -> item.ref().itemId()).endsWith("a", "b");
            }
        }
    }

    @Test
    void continuesBeyondAServerPageCap() {
        var provider = new FnMusicProvider(req -> {
            int page = Integer.parseInt(req.url().split("page=")[1].split("&")[0]);
            return jsonOk("""
                {"code":0,"data":{"total":4,"list":[{"guid":"%d"}]}}
                """.formatted(page));
        }, Instant::now);
        for (int offset = 0; offset < 4; offset++) {
            var result = provider.search(personalContext(), "x", SearchScope.TRACK, offset, 3).block().tracks();
            assertThat(result.items()).extracting(track -> track.ref().itemId()).containsExactly("" + (offset + 1));
            assertThat(result.nextOffset()).isEqualTo(offset + 1);
        }
    }

    @Test
    void mapsInvalidArgumentsResponsesAndControlCharIdsToInvalidArgument() {
        CallerContext ctx = personalContext();
        AtomicInteger httpCalls = new AtomicInteger();
        var provider = new FnMusicProvider(req -> {
            httpCalls.incrementAndGet();
            if (req.url().contains("http400")) {
                return Mono.just(new SafeHttpClient.Response(400, Map.of(), new byte[0]));
            }
            if (req.url().contains("non400code")) {
                return jsonOk("""
                    {"code":-1,"msg":"invalid arguments"}
                    """);
            }
            return jsonOk("""
                {"code":400,"msg":"invalid arguments"}
                """);
        }, Instant::now);

        assertThatThrownBy(() -> provider.getTracks(ctx, List.of("0")).block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));
        assertThatThrownBy(() -> provider.getAlbum(ctx, "not-a-guid").block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));
        assertThatThrownBy(() -> provider.getArtist(ctx, "non400code").block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));
        assertThatThrownBy(() -> provider.getPlaylist(ctx, "http400", 0, 10).block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));

        int callsBeforeLocalReject = httpCalls.get();
        assertThatThrownBy(() -> provider.getAlbum(ctx, "bad\nid").block())
            .isInstanceOfSatisfying(MusicException.class,
                e -> assertThat(e.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));
        assertThat(httpCalls.get()).isEqualTo(callsBeforeLocalReject);
    }

    @Test
    void loadsMultiPagePlaylistsWithoutTotalAndMapsUppercaseAlbumGuid() {
        CallerContext ctx = personalContext();
        var provider = new FnMusicProvider(req -> {
            if (req.url().endsWith("/playlist/list")) {
                return jsonOk("""
                    {"code":0,"data":{"list":[{"guid":"pl-1","name":"P1"},{"guid":"pl-2","name":"P2"}]}}
                    """);
            }
            if (req.url().contains("/playlist/list?page=2&size=2")) {
                return jsonOk("""
                    {"code":0,"data":{"list":[{"guid":"pl-3","name":"P3"}]}}
                    """);
            }
            if (req.url().contains("tr-1")) {
                return jsonOk("""
                    {"code":0,"data":{"guid":"tr-1","title":"OnlyUpperGuid","albumGUID":"al-upper-1"}}
                    """);
            }
            return jsonOk("{\"code\":0,\"data\":{\"total\":0}}");
        }, Instant::now);

        var playlists = provider.getUserPlaylists(ctx).block();
        assertThat(playlists).extracting(p -> p.ref().itemId()).contains("pl-1", "pl-2", "pl-3");

        var tracks = provider.getTracks(ctx, List.of("tr-1")).block();
        assertThat(tracks).singleElement().satisfies(track -> {
            assertThat(track.album()).isNotNull();
            assertThat(track.album().ref().itemId()).isEqualTo("al-upper-1");
        });
    }
}
