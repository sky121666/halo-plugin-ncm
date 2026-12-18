package cn.sky.music.provider.subsonic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;

class SubsonicProviderTest {

    @Test
    void obtainsTheApiKeyOwnersCanonicalUsernameBeforeRequestingTheirProfile() {
        String serverId = UUID.randomUUID().toString();
        var provider = new SubsonicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(serverId);
            assertThat(req.url()).startsWith("https://nas-a.example/library/rest/");
            assertThat(req.url()).contains("apiKey=" + "fixture-key").doesNotContain("&u=", "&t=", "&s=");
            if (req.url().contains("/ping.view?")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","version":"1.16.1"}}
                    """);
            }
            if (req.url().contains("/tokenInfo.view?")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","tokenInfo":{"username":"alice + 中文"}}}
                    """);
            }
            if (req.url().contains("/getUser.view?")) {
                assertThat(req.url()).endsWith("&username=alice+%2B+%E4%B8%AD%E6%96%87");
                return response(200, """
                    {"subsonic-response":{"status":"ok","user":{"username":"alice + 中文","adminRole":false}}}
                    """);
            }
            return Mono.error(new AssertionError("Unexpected endpoint"));
        }, Instant::now);

        var confirmed = provider.confirmAuth("apikey", serverId, "https://nas-a.example/library",
            Map.of("apiKey", "fixture-key"), Map.of(), Map.of()).block();
        assertThat(confirmed.accountId()).isEqualTo("alice + 中文");
        assertThat(confirmed.credentialFields()).containsEntry("username", "alice + 中文");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejectedRemovals")
    void rejectsInvalidSelectionsBeforeWriting(
        String scenario, List<String> ids, List<Integer> indices, MusicErrorCode code, String reason
    ) {
        CallerContext ctx = personalContext();
        List<String> mutations = new ArrayList<>();
        var provider = playlistFixture(ctx, new AtomicReference<>(DUPLICATE_ENTRIES), 4, mutations);

        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(ctx, "pl+1", ids, indices).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(code))
            .hasMessageContaining(reason);
        assertThat(mutations).isEmpty();
    }

    private static Stream<Arguments> rejectedRemovals() {
        return Stream.of(
            Arguments.of("ambiguous ID-only", List.of("same/id"), List.of(), MusicErrorCode.CONFLICT, "multiple"),
            Arguments.of("absent ID in multi-select", List.of("other-a", "missing"), List.of(), MusicErrorCode.NOT_FOUND, "missing"),
            Arguments.of("duplicate requested IDs without positions", List.of("other-a", "other-a"), List.of(),
                MusicErrorCode.INVALID_ARGUMENT, "Duplicate"),
            Arguments.of("swapped positions in multi-select", List.of("other-a", "other-b"), List.of(2, 0),
                MusicErrorCode.CONFLICT, "entries changed"),
            Arguments.of("one ID can't authorize two copies", List.of("same/id"), List.of(1, 3),
                MusicErrorCode.INVALID_ARGUMENT, "same number"),
            Arguments.of("position now holds another song", List.of("same/id"), List.of(2),
                MusicErrorCode.CONFLICT, "entries changed"),
            Arguments.of("position outside the current list", List.of("same/id"), List.of(4),
                MusicErrorCode.CONFLICT, "positions changed"),
            Arguments.of("repeat of a raw position", List.of("same/id", "same/id"), List.of(1, 1),
                MusicErrorCode.INVALID_ARGUMENT, "index"),
            Arguments.of("negative raw position", List.of(), List.of(-1), MusicErrorCode.INVALID_ARGUMENT, "index")
        );
    }

    @Test
    void sendsOnlyTheExplicitDuplicateOccurrence() {
        CallerContext ctx = personalContext();
        List<String> mutations = new ArrayList<>();
        var provider = playlistFixture(ctx, new AtomicReference<>(DUPLICATE_ENTRIES), 4, mutations);

        provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("same/id"), List.of(3)).block();
        assertThat(mutations).singleElement().asString().endsWith("&playlistId=pl%2B1&songIndexToRemove=3");
    }

    @Test
    void keepsPositionsOnlyAndUnambiguousIdRemovalWorking() {
        CallerContext ctx = personalContext();
        List<String> mutations = new ArrayList<>();
        var provider = playlistFixture(ctx, new AtomicReference<>(DUPLICATE_ENTRIES), 4, mutations);

        provider.removeTracksFromPlaylist(ctx, "pl+1", List.of(), List.of(3)).block();
        provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("other-b", "other-a"), List.of()).block();
        provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("same/id", "same/id"), List.of(1, 3)).block();
        assertThat(mutations).hasSize(3);
        assertThat(mutations.get(0)).endsWith("&playlistId=pl%2B1&songIndexToRemove=3");
        assertThat(mutations.get(1)).endsWith("&playlistId=pl%2B1&songIndexToRemove=0&songIndexToRemove=2");
        assertThat(mutations.get(2)).endsWith("&playlistId=pl%2B1&songIndexToRemove=1&songIndexToRemove=3");
    }

    @Test
    void refusesToMutateFromAPartialPlaylistResponse() {
        CallerContext ctx = personalContext();
        List<String> mutations = new ArrayList<>();
        var provider = playlistFixture(ctx, new AtomicReference<>(DUPLICATE_ENTRIES), 5, mutations);

        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(ctx, "pl+1", List.of("other-a"), List.of(0)).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR))
            .hasMessageContaining("incomplete");
        assertThat(mutations).isEmpty();
    }

    @Test
    void requiresAnExplicitAcknowledgmentOfPlaylistRemoval() {
        CallerContext ctx = personalContext();
        var provider = new SubsonicProvider(req -> {
            if (req.url().contains("/getOpenSubsonicExtensions.view?")) return response(404, "");
            if (req.url().contains("/getPlaylist.view?")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","playlist":{"id":"mine","entry":[{"id":"track"}]}}}
                    """);
            }
            if (req.url().contains("/updatePlaylist.view?")) return Mono.empty();
            return Mono.error(new AssertionError("Unexpected playlist endpoint"));
        }, Instant::now);

        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(ctx, "mine", List.of("track"), List.of(0)).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR))
            .hasMessageContaining("missing");
    }

    @Test
    void attachesDistinctRawRowsAndAVersionSpanningAllPages() {
        CallerContext ctx = personalContext();
        AtomicReference<String> entries = new AtomicReference<>(DUPLICATE_ENTRIES);
        var provider = playlistFixture(ctx, entries, 4, new ArrayList<>());

        var firstCopy = provider.getPlaylist(ctx, "pl+1", 1, 1).block().tracks().getFirst();
        var secondCopy = provider.getPlaylist(ctx, "pl+1", 3, 1).block().tracks().getFirst();
        assertThat(firstCopy.ref()).isEqualTo(secondCopy.ref());
        assertThat(firstCopy.opaqueIds()).containsEntry("playlistRowIndex", "1");
        assertThat(secondCopy.opaqueIds()).containsEntry("playlistRowIndex", "3");
        assertThat(ResourceRefCodec.decode(secondCopy.opaqueIds().get("playlistRowRef")))
            .isEqualTo(new ResourceRef(SubsonicProvider.ID, ctx.serverId(), ResourceKind.PLAYLIST, "pl+1"));
        String version = secondCopy.opaqueIds().get("playlistRowRevision");
        assertThat(version).matches("[0-9a-f]{64}").isEqualTo(firstCopy.opaqueIds().get("playlistRowRevision"));

        entries.set(DUPLICATE_ENTRIES.replace("other-a", "new-first-track"));
        var updated = provider.getPlaylist(ctx, "pl+1", 3, 1).block().tracks().getFirst();
        assertThat(updated.ref()).isEqualTo(secondCopy.ref());
        assertThat(updated.opaqueIds()).containsEntry("playlistRowIndex", "3");
        assertThat(updated.opaqueIds().get("playlistRowRevision")).isNotEqualTo(version);
    }

    private static final String DUPLICATE_ENTRIES = """
        [{"id":"other-a"},{"id":"same/id"},{"id":"other-b"},{"id":"same/id"}]
        """;

    private static SubsonicProvider playlistFixture(
        CallerContext ctx, AtomicReference<String> entries, int songCount, List<String> mutations
    ) {
        return new SubsonicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            assertThat(req.url()).startsWith(ctx.serverBaseUrl() + "/rest/");
            if (req.url().contains("/getPlaylist.view?") && req.url().endsWith("&id=pl%2B1")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","playlist":{
                      "id":"pl+1","name":"Mine","owner":"alice","songCount":%d,"entry":%s}}}
                    """.formatted(songCount, entries.get()));
            }
            if (req.url().contains("/getOpenSubsonicExtensions.view")) {
                assertThat(req.url()).doesNotContain("apiKey=", "&u=", "&t=");
                return response(404, "");
            }
            if (req.url().contains("/updatePlaylist.view")) {
                assertThat(req.method()).isEqualTo("GET");
                mutations.add(req.url());
                return response(200, """
                    {"subsonic-response":{"status":"ok"}}
                    """);
            }
            return Mono.error(new AssertionError("Unexpected endpoint"));
        }, Instant::now);
    }

    @Test
    void showcaseCannotUseSearchToReadTheUnpublishedLibrary() {
        CallerContext ctx = CallerContext.showcase(UUID.randomUUID().toString(), "https://showcase.example",
            Map.of("authType", "apiKey", "apiKey", "fixture-key"));
        var provider = new SubsonicProvider(req -> Mono.error(new AssertionError("Unexpected search request")), Instant::now);

        assertThatThrownBy(() -> provider.search(ctx, "anything", SearchScope.TRACK, 0, 10).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
    }

    @Test
    void blocksShowcaseWritesAndKeepsSameOriginMediaScopedToTheSelectedNas() {
        String serverId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.showcase(serverId, "https://showcase.example",
            Map.of("authType", "apiKey", "apiKey", "fixture-key"));
        var provider = new SubsonicProvider(req -> Mono.error(new AssertionError("Unexpected request")), Instant::now);
        ResourceRef media = new ResourceRef(SubsonicProvider.ID, serverId, ResourceKind.MEDIA, "song-1");

        var request = provider.buildMediaRequest(ctx, media, "bytes=50-", "\"test-tag\"", null).block();
        assertThat(request.url()).startsWith(ctx.serverBaseUrl() + "/rest/stream.view?").endsWith("&id=song-1&format=raw");
        assertThat(request.headers()).containsEntry("Range", List.of("bytes=50-"))
            .containsEntry("If-Range", List.of("\"test-tag\""));
        assertThatThrownBy(() -> provider.setTrackLiked(ctx, "song-1", true).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));

        String otherServerId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> provider.buildMediaRequest(ctx,
            new ResourceRef(SubsonicProvider.ID, otherServerId, ResourceKind.MEDIA, media.itemId()),
            "bytes=50-", null, null).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.INVALID_REF));
    }

    @Test
    void acceptsAMutationOnlyAfterAnExplicitSubsonicSuccess() {
        CallerContext ctx = personalContext();
        var invalidEnvelope = new SubsonicProvider(req -> response(200, """
            {"subsonic-response":{}}
            """), Instant::now);
        var rejected = new SubsonicProvider(req -> response(200, """
            {"subsonic-response":{"status":"failed","error":{"code":50,"message":"read only"}}}
            """), Instant::now);

        assertThatThrownBy(() -> invalidEnvelope.setTrackLiked(ctx, "song-1", false).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
        assertThatThrownBy(() -> rejected.setTrackLiked(ctx, "song-1", false).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
    }

    @Test
    void pagesArtistsByTheirLibraryIdsAndKeepsSameNamedPerformersDistinct() {
        CallerContext ctx = personalContext();
        List<String> fetchedAlbums = new ArrayList<>();
        var provider = new SubsonicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            if (req.url().contains("/getArtist.view?") && req.url().endsWith("&id=artist%2F42")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","artist":{
                      "id":"artist/42","name":"Same Name","album":[
                        {"id":"a","name":"One"},{"id":"b","name":"Two"},{"id":"c","name":"Three"}]}}}
                    """);
            }
            if (req.url().contains("/getAlbum.view?") && req.url().endsWith("&id=a")) {
                fetchedAlbums.add("a");
                return response(200, """
                    {"subsonic-response":{"status":"ok","album":{"id":"a","song":[
                      {"id":"t1","title":"One","artistId":"artist/42"},
                      {"id":"collision","title":"Wrong","artistId":"other","artist":"Same Name"}]}}}
                    """);
            }
            if (req.url().contains("/getAlbum.view?") && req.url().endsWith("&id=b")) {
                fetchedAlbums.add("b");
                return response(200, """
                    {"subsonic-response":{"status":"ok","album":{"id":"b","song":[
                      {"id":"t2","title":"Two","artistId":"guest","artists":[{"id":"artist/42","name":"Same Name"}]},
                      {"id":"t3","title":"Three","artistId":"artist/42"}]}}}
                    """);
            }
            if (req.url().contains("/getAlbum.view?") && req.url().endsWith("&id=c")) {
                fetchedAlbums.add("c");
                return response(200, "{\"subsonic-response\":{\"status\":\"ok\",\"album\":{\"id\":\"c\"}}}");
            }
            return Mono.error(new AssertionError("Unexpected artist catalog endpoint"));
        }, Instant::now);

        var first = provider.getArtistTracks(ctx, "artist/42", 0, 1).block();
        assertThat(first.items()).extracting(track -> track.ref().itemId()).containsExactly("t1");
        assertThat(first.hasMore()).isTrue();
        assertThat(fetchedAlbums).containsExactly("a", "b");
        fetchedAlbums.clear();
        var second = provider.getArtistTracks(ctx, "artist/42", first.nextOffset(), 2).block();
        assertThat(second.items()).extracting(track -> track.ref().itemId()).containsExactly("t2", "t3");
        assertThat(second.hasMore()).isFalse();
        assertThat(fetchedAlbums).containsExactly("a", "b", "c");
        assertThat(provider.getArtistAlbums(ctx, "artist/42", 1, 1).block().items())
            .singleElement().satisfies(album -> {
                assertThat(album.ref()).isEqualTo(new ResourceRef(SubsonicProvider.ID, ctx.serverId(), ResourceKind.ALBUM, "b"));
                assertThat(album.title()).isEqualTo("Two");
            });
        assertThat(provider.getAlbumTracks(ctx, "a", 1, 1).block().items())
            .extracting(track -> track.ref().itemId()).containsExactly("collision");
    }

    @Test
    void readsAndChangesAlbumStarsUsingTheAuthenticatedNasAndAlbumParameter() {
        CallerContext ctx = CallerContext.user("halo-alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas-a.example/library", "folder+2",
            Map.of("authType", "apiKey", "username", "alice", "apiKey", "fixture-key"), Map.of());
        List<String> changes = new ArrayList<>();
        var provider = new SubsonicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            if (req.url().contains("/getAlbumList2.view?")) {
                assertThat(req.url()).endsWith("&type=starred&size=2&offset=2&musicFolderId=folder%2B2");
                return response(200, """
                    {"subsonic-response":{"status":"ok","albumList2":{"album":[{"id":"a/3","name":"Three"},{"id":"a/4","name":"Four"}]}}}
                    """);
            }
            if (req.url().contains("/getAlbum.view?") && req.url().endsWith("&id=a%2F3")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","album":{"id":"a/3","starred":"2026-01-01T10:00:00Z"}}}
                    """);
            }
            if (req.url().contains("/getStarred2.view?")) {
                assertThat(req.url()).endsWith("&musicFolderId=folder%2B2");
                return response(200, """
                    {"subsonic-response":{"status":"ok","starred2":{"song":[{"id":"t1"}],"album":[{"id":"a/3"}]}}}
                    """);
            }
            if (req.url().contains("/unstar.view?")) {
                changes.add(req.url());
                return response(200, """
                    {"subsonic-response":{"status":"ok"}}
                    """);
            }
            return Mono.error(new AssertionError("Unexpected favorite endpoint"));
        }, Instant::now);

        var page = provider.getSavedAlbumPage(ctx, 2, 1).block();
        assertThat(page.items()).extracting(album -> album.ref().itemId()).containsExactly("a/3");
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextOffset()).isEqualTo(3);
        assertThat(page.total()).isEqualTo(-1);
        assertThat(provider.getSubscriptionStatus(ctx, ResourceKind.ALBUM, "a/3").block()).isTrue();
        assertThat(provider.areTracksLiked(ctx, List.of("t1", "a/3")).block())
            .containsExactlyInAnyOrderEntriesOf(Map.of("t1", true, "a/3", false));
        provider.setAlbumSubscribed(ctx, "a/3", false).block();
        assertThat(changes).singleElement().asString().endsWith("&albumId=a%2F3").doesNotContain("&id=");
        assertThat(Operation.ALBUM_SUBSCRIBE.supportedBy(provider)).isTrue();
        assertThat(Operation.PLAYLIST_SUBSCRIBE.supportedBy(provider)).isFalse();
    }

    @Test
    void pagesAllowedPlaylistsWithoutGrantingEditsToSharedOrReadOnlyPlaylists() {
        CallerContext ctx = personalContext();
        var provider = new SubsonicProvider(req -> {
            assertThat(req.serverId()).isEqualTo(ctx.serverId());
            if (req.url().contains("/getPlaylists.view?")) {
                assertThat(req.url()).doesNotContain("&username=");
                return response(200, """
                    {"subsonic-response":{"status":"ok","playlists":{"playlist":[
                      {"id":"mine","owner":"alice"},{"id":"shared","owner":"bob","public":true},
                      {"id":"smart","owner":"alice","readonly":true}]}}}
                    """);
            }
            if (req.url().contains("/getPlaylist.view?") && req.url().endsWith("&id=smart")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","playlist":{
                      "id":"smart","owner":"alice","readonly":true,"entry":[{"id":"t1"}]}}}
                    """);
            }
            if (req.url().contains("/getOpenSubsonicExtensions.view?")) return response(404, "");
            return Mono.error(new AssertionError("Read-only playlist must never reach an update"));
        }, Instant::now);

        assertThat(provider.getUserPlaylists(ctx).block()).extracting(p -> p.ownedByCaller())
            .containsExactly(true, false, false);
        var page = provider.getUserPlaylistPage(ctx, 1, 2).block();
        assertThat(page.items()).extracting(p -> p.ref().itemId()).containsExactly("shared", "smart");
        assertThat(page.total()).isEqualTo(3);
        assertThat(page.hasMore()).isFalse();
        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(ctx, "smart", List.of("t1"), List.of()).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> provider.addTracksToPlaylist(ctx, "smart", List.of("t2")).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> provider.deletePlaylist(ctx, "smart").block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN));
    }

    @Test
    void rejectsUnsupportedPlaylistSearchBeforeContactingANas() {
        var provider = new SubsonicProvider(req -> Mono.error(new AssertionError("Unexpected request")), Instant::now);
        assertThat(Operation.SEARCH_PLAYLISTS.supportedBy(provider)).isFalse();
        assertThatThrownBy(() -> provider.search(personalContext(), "list", SearchScope.PLAYLIST, 0, 5).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.UNSUPPORTED_OPERATION));
    }

    @Test
    void resolvesAlbumSearchPagesInTheRequestedLibraryForSameNameAccounts() {
        CallerContext first = CallerContext.user("halo-alice", "bind-a", UUID.randomUUID().toString(),
            "https://nas.example/a", "folder-a", Map.of("authType", "apiKey", "username", "alice", "apiKey", "fixture-a"), Map.of());
        CallerContext second = CallerContext.user("halo-alice", "bind-b", UUID.randomUUID().toString(),
            "https://nas.example/b", "folder-b", Map.of("authType", "apiKey", "username", "alice", "apiKey", "fixture-b"), Map.of());
        var provider = new SubsonicProvider(req -> {
            CallerContext expected = req.url().startsWith(first.serverBaseUrl() + "/") ? first : second;
            assertThat(req.url()).startsWith(expected.serverBaseUrl() + "/rest/search3.view?")
                .contains("apiKey=" + expected.credentials().get("apiKey"))
                .contains("&query=A%2BB&songCount=0&songOffset=1&albumCount=2&albumOffset=1&artistCount=0&artistOffset=1")
                .endsWith("&musicFolderId=" + expected.musicFolderId());
            assertThat(req.serverId()).isEqualTo(expected.serverId());
            String title = expected == first ? "On A" : "On B";
            return response(200, """
                {"subsonic-response":{"status":"ok","searchResult3":{"album":[{"id":"same-id","name":"%s"}]}}}
                """.formatted(title));
        }, Instant::now);

        var a = provider.search(first, "A+B", SearchScope.ALBUM, 1, 1).block().albums();
        var b = provider.search(second, "A+B", SearchScope.ALBUM, 1, 1).block().albums();
        assertThat(a.items()).singleElement().satisfies(album -> {
            assertThat(album.ref()).isEqualTo(new ResourceRef(SubsonicProvider.ID, first.serverId(), ResourceKind.ALBUM, "same-id"));
            assertThat(album.title()).isEqualTo("On A");
        });
        assertThat(b.items()).singleElement().satisfies(album -> {
            assertThat(album.ref()).isEqualTo(new ResourceRef(SubsonicProvider.ID, second.serverId(), ResourceKind.ALBUM, "same-id"));
            assertThat(album.title()).isEqualTo("On B");
        });
        assertThat(a.hasMore()).isFalse();
        assertThat(b.nextOffset()).isEqualTo(2);
    }

    private static CallerContext personalContext() {
        return CallerContext.user("halo-alice", "bind-a", UUID.randomUUID().toString(), "https://nas-a.example/library",
            null, Map.of("authType", "apiKey", "apiKey", "fixture-key", "username", "alice"), Map.of());
    }

    private static Mono<SafeHttpClient.Response> response(int status, String body) {
        return Mono.just(new SafeHttpClient.Response(status, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void preservesRepeatableParamsOmitsSelfUsernameAndProxiesMedia() {
        List<SafeHttpClient.Request> captured = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            captured.add(req);
            if (req.url().contains("getPlaylists")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\",\"playlists\":{\"playlist\":[]}}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("getPlaylist.view")) {
                return response(200, """
                    {"subsonic-response":{"status":"ok","playlist":{"id":"pl-1","name":"Mine"}}}
                    """);
            }
            if (req.url().contains("getOpenSubsonicExtensions")) {
                assertThat(req.url()).doesNotContain("apiKey=", "&u=", "&t=");
                return response(200, """
                    {"subsonic-response":{"status":"ok","openSubsonicExtensions":[{"name":"formPost","versions":[1]}]}}
                    """);
            }
            if (req.url().contains("updatePlaylist")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\"}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("getSong")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"subsonic-response\":{\"status\":\"ok\",\"song\":{\"id\":\"tr/1\",\"suffix\":\"flac\",\"contentType\":\"audio/flac\",\"bitRate\":900}}}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.just(new SafeHttpClient.Response(410, Map.of(), new byte[0]));
        };

        var provider = new SubsonicProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "https://nas.example.com", "folder-2",
            Map.of("authType", "apiKey", "apiKey", "secret-key"), Map.of());

        // 1. getPlaylists 查询本人必须省略 username 参数
        provider.getUserPlaylists(ctx).block();
        assertThat(captured.get(0).url()).contains("apiKey=secret-key").doesNotContain("username=");

        // 2. updatePlaylist 必须保留重复 songIdToAdd 与顺序（formPost）
        provider.addTracksToPlaylist(ctx, "pl-1", List.of("song-A", "song-B", "song-C")).block();
        var update = captured.stream().filter(req -> req.url().contains("/updatePlaylist.view")).findFirst().orElseThrow();
        String formBody = new String(update.body(), StandardCharsets.UTF_8);
        assertThat(update.method()).isEqualTo("POST");
        assertThat(formBody).contains("playlistId=pl-1&songIdToAdd=song-A&songIdToAdd=song-B&songIdToAdd=song-C");

        // 3. resolvePlay 必须返回 SameOriginMediaRef（绝不暴露 apiKey）
        var play = provider.resolvePlay(ctx, "tr/1", "lossless").block();
        assertThat(play.delivery()).isInstanceOf(SameOriginMediaRef.class);
        SameOriginMediaRef proxy = (SameOriginMediaRef) play.delivery();
        assertThat(proxy.revocable()).isTrue();
        assertThat(proxy.mediaRef().serverId()).isEqualTo(srvId);
        assertThat(proxy.mediaRef().itemId()).isEqualTo("tr/1");

        // 4. Navidrome 410 Gone 映射为 MusicErrorCode.GONE
        assertThatThrownBy(() -> provider.getAlbum(ctx, "x").block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.GONE);
    }

    @Test
    void appliesLyricOffsetsAndRoles() {
        var provider = new SubsonicProvider(req -> response(200, """
            {"subsonic-response":{"status":"ok","lyricsList":{"structuredLyrics":[
              {"kind":"other","synced":true,"offset":300,"line":[{"start":100,"value":"a"},{"start":900,"value":"b"}]},
              {"kind":"translation","synced":true,"offset":-200,"line":[{"start":900,"value":"c"}]},
              {"kind":"pronunciation","line":[{"value":"d"}]}]}}}
            """), Instant::now);
        var tracks = provider.getLyrics(personalContext(), "song").block().tracks();
        assertThat(tracks).extracting(track -> track.role()).containsExactly("main", "translation", "romanization");
        assertThat(tracks).extracting(track -> track.content())
            .containsExactly("[00:00.000]a\n[00:00.600]b\n", "[00:01.100]c\n", "d\n");
    }

    @Test
    void reportsUnsupportedAuthenticationMethods() {
        for (int code : List.of(41, 42)) {
            var provider = new SubsonicProvider(req -> response(200, """
                {"subsonic-response":{"status":"failed","error":{"code":%d}}}
                """.formatted(code)), Instant::now);
            assertThatThrownBy(() -> provider.confirmAuth("password", "nas", "https://nas.example",
                Map.of("username", "u", "password", "p"), Map.of(), Map.of()).block())
                .isInstanceOfSatisfying(MusicException.class, error -> {
                    assertThat(error.errorCode()).isEqualTo(MusicErrorCode.UNSUPPORTED_OPERATION);
                    assertThat(error.getMessage()).contains(String.valueOf(code), code == 41 ? "LDAP" : "切换");
                });
        }
    }
}
