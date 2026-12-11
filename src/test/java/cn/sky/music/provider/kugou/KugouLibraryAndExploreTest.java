package cn.sky.music.provider.kugou;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

class KugouLibraryAndExploreTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HASH = "ABCDEF0123456789ABCDEF0123456789";
    private static final String OTHER_HASH = "000000000000000000000000000000FA";
    private static final String LIKED_PLAYLIST = "collection_liked_fixture";
    private static final String CLOUD_LIST = "/v7/get_all_list";
    private static final String PLAYLIST_TRACKS = "/pubsongs/v2/get_other_list_file_nofilt";
    private static final String RECOMMENDATION_CARD = "/youth/v1/song/single_card_recommend";
    private static final String CHARTS = "/ocean/v6/rank/list";
    private static final String OWN_LIKED_PLAYLIST = """
        {"status":1,"data":{"info":[
          {"type":0,"listid":2,"global_collection_id":"collection_liked_fixture"}]}}
        """;
    private static final String TRACK_DETAIL = "/v1/audio/audio";
    private static final CallerContext USER = CallerContext.user("owner", "binding", null, null, null,
        Map.of("userid", "101", "token", "fixture-token"), Map.of("mid", "fixture-device"));
    private static final CallerContext GUEST = CallerContext.guest(Map.of());

    @Test
    void readsAllTracksFromTheCallersBuiltInLikedPlaylist() {
        var offsets = new ArrayList<String>();
        var provider = new KugouProvider(req -> {
            if (path(req).equals(CLOUD_LIST)) {
                assertThat(req.headers()).containsEntry("x-router", List.of("cloudlist.service.kugou.com"));
                return ok("""
                    {"status":1,"data":{"info":[
                      {"type":1,"source":1,"listid":2,"name":"我喜欢","global_collection_id":"another_likes"},
                      {"type":0,"source":1,"listid":8,"name":"我喜欢","global_collection_id":"custom_playlist"},
                      {"type":0,"source":1,"listid":"2","name":"已重命名","list_create_userid":101,
                       "global_collection_id":"collection_liked_fixture"}]}}
                    """);
            }
            assertThat(path(req)).isEqualTo(PLAYLIST_TRACKS);
            assertThat(param(req, "userid")).isEqualTo("101");
            assertThat(param(req, "global_collection_id")).isEqualTo(LIKED_PLAYLIST);
            String offset = param(req, "begin_idx");
            offsets.add(offset);
            if (offset.equals("0")) {
                return fullLikedTrackPage(100);
            }
            return ok("""
                {"status":1,"data":{"begin_idx":100,"total":102,"songs":[
                  {"hash":"abcdef0123456789abcdef0123456789","mixsongid":321}, {"shield":1}]}}
                """);
        }, Instant::now);

        var ids = provider.getLikedTrackIds(USER).block();

        assertThat(ids).hasSize(101).contains(HASH, "0000000000000000000000000000000A");
        assertThat(offsets).containsExactly("0", "100");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"status\":0,\"error_code\":9,\"data\":{\"songs\":[]}}",
        "{\"status\":1,\"data\":{\"count\":0}}",
        "{\"status\":1,\"data\":{\"songs\":[{\"mixsongid\":321}]}}",
        "{\"status\":1,\"data\":{\"total\":7,\"songs\":[]}}",
        "{\"status\":1,\"data\":{\"total\":7,\"has_more\":false,\"songs\":[]}}"
    })
    void rejectsMalformedLikedTrackPages(String payload) {
        var provider = new KugouProvider(req -> path(req).equals(CLOUD_LIST) ? ok(OWN_LIKED_PLAYLIST) : ok(payload), Instant::now);

        assertThatThrownBy(() -> provider.getLikedTrackIds(USER).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 503})
    void aFailedLaterPageNeverReturnsThePartialLikedTrackSet(int status) {
        var provider = new KugouProvider(req -> {
            if (path(req).equals(CLOUD_LIST)) return ok(OWN_LIKED_PLAYLIST);
            if ("0".equals(param(req, "begin_idx"))) return fullLikedTrackPage(101);
            return status == 0 ? Mono.empty() : Mono.just(new SafeHttpClient.Response(status, Map.of(), new byte[0]));
        }, Instant::now);

        assertThatThrownBy(() -> provider.getLikedTrackIds(USER).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(status == 0 ? MusicErrorCode.PROTOCOL_ERROR : MusicErrorCode.UPSTREAM_UNAVAILABLE));
    }

    @Test
    void requiresAnActualLikedPlaylistButAcceptsItsExplicitlyEmptyTrackPage() {
        var missing = new KugouProvider(req -> ok("""
            {"status":1,"data":{"info":[
              {"type":1,"listid":2,"name":"我喜欢","global_collection_id":"subscribed"}]}}
            """), Instant::now);
        var empty = new KugouProvider(req -> path(req).equals(CLOUD_LIST) ? ok(OWN_LIKED_PLAYLIST)
            : ok("{\"status\":1,\"data\":{\"count\":0,\"songs\":[]}}"), Instant::now);

        assertThatThrownBy(() -> missing.getLikedTrackIds(USER).block()).isInstanceOf(MusicException.class);
        assertThat(empty.getLikedTrackIds(USER).block()).isEmpty();
    }

    @Test
    void unlikeRemovesEveryMatchingRowOfTheBoundAccountsLikedListAndCanBeRepeated() {
        var removed = new AtomicBoolean();
        var removedFileIds = new ArrayList<Long>();
        String firstPage = IntStream.rangeClosed(1, 99)
            .mapToObj(index -> "{\"hash\":\"%032x\",\"fileid\":%d}".formatted(index, index))
            .collect(Collectors.joining(","));
        var provider = new KugouProvider(req -> {
            assertThat(param(req, "userid")).isEqualTo("101");
            switch (path(req)) {
                case CLOUD_LIST -> {
                    if (new String(req.body(), StandardCharsets.UTF_8).contains("\"page\":1")) {
                        return ok("""
                            {"status":1,"data":{"has_more":1,"info":[
                              {"type":1,"listid":2,"name":"我喜欢","global_collection_id":"other-account"}]}}
                            """);
                    }
                    return ok(OWN_LIKED_PLAYLIST);
                }
                case PLAYLIST_TRACKS -> {
                    assertThat(param(req, "global_collection_id")).isEqualTo(LIKED_PLAYLIST);
                    if (removed.get()) return ok("""
                        {"status":1,"data":{"total":100,"songs":[%s,{"fileid":806,"hash":"%s"}]}}
                        """.formatted(firstPage, OTHER_HASH));
                    if ("0".equals(param(req, "begin_idx"))) return ok("""
                        {"status":1,"data":{"total":102,"songs":[%s,{"FileHash":"%s","FileID":701}]}}
                        """.formatted(firstPage, HASH));
                    assertThat(param(req, "begin_idx")).isEqualTo("100");
                    return ok("""
                        {"status":1,"data":{"total":102,"songs":[
                          {"fileid":"805","hash":"%s"},{"fileid":806,"hash":"%s"}]}}
                        """.formatted(HASH.toLowerCase(Locale.ROOT), OTHER_HASH));
                }
                case "/v4/delete_songs" -> {
                    return Mono.fromCallable(() -> {
                        var body = JSON.readTree(req.body());
                        assertThat(body.path("listid").asLong()).isEqualTo(2);
                        assertThat(body.path("token").asText()).isEqualTo("fixture-token");
                        body.path("data").forEach(row -> removedFileIds.add(row.path("fileid").asLong(-1)));
                        assertThat(removedFileIds).containsExactly(701L, 805L);
                        assertThat(removed.compareAndSet(false, true)).isTrue();
                        return new SafeHttpClient.Response(200, Map.of(), "{\"status\":1,\"error_code\":0}"
                            .getBytes(StandardCharsets.UTF_8));
                    });
                }
                default -> throw new AssertionError(path(req));
            }
        }, Instant::now);

        assertThat(provider.getLikedTrackIds(USER).block()).contains(HASH);
        provider.setTrackLiked(USER, HASH.toLowerCase(Locale.ROOT), false).block();
        provider.setTrackLiked(USER, HASH, false).block();
        assertThat(provider.getLikedTrackIds(USER).block()).doesNotContain(HASH);
        assertThat(removedFileIds).containsExactly(701L, 805L);
    }

    @Test
    void unlikeFailsBeforeWritingIfARealMatchingRowHasNoFileId() {
        var provider = new KugouProvider(req -> switch (path(req)) {
            case CLOUD_LIST -> ok(OWN_LIKED_PLAYLIST);
            case PLAYLIST_TRACKS -> ok("""
                {"status":1,"data":{"songs":[{"hash":"%s"}]}}
                """.formatted(HASH));
            default -> throw new AssertionError("Unexpected write " + path(req));
        }, Instant::now);

        assertThatThrownBy(() -> provider.setTrackLiked(USER, HASH, false).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void unlikeRejectsAnAmbiguousFileIdAcrossTracks() {
        var provider = new KugouProvider(req -> switch (path(req)) {
            case CLOUD_LIST -> ok(OWN_LIKED_PLAYLIST);
            case PLAYLIST_TRACKS -> ok("""
                {"status":1,"data":{"songs":[{"hash":"%s","fileid":805},{"hash":"%s","fileid":805}]}}
                """.formatted(HASH, OTHER_HASH));
            default -> throw new AssertionError("Unexpected write " + path(req));
        }, Instant::now);

        assertThatThrownBy(() -> provider.setTrackLiked(USER, HASH, false).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void likeAddsToTheResolvedListOnlyWhenTheSongIsAbsent() {
        var liked = new AtomicBoolean();
        var provider = new KugouProvider(req -> switch (path(req)) {
            case CLOUD_LIST -> ok("""
                {"status":1,"data":{"info":[
                  {"type":0,"listid":12,"name":"我喜欢","global_collection_id":"collection_liked_fixture"}]}}
                """);
            case PLAYLIST_TRACKS -> liked.get()
                ? ok("{\"status\":1,\"data\":{\"songs\":[{\"hash\":\"" + HASH + "\",\"fileid\":805}]}}")
                : ok("{\"status\":1,\"data\":{\"songs\":[]}}");
            case "/cloudlist.service/v6/add_song" -> Mono.fromCallable(() -> {
                var body = JSON.readTree(req.body());
                assertThat(body.path("listid").asLong()).isEqualTo(12);
                assertThat(body.path("data").path(0).path("hash").asText()).isEqualTo(HASH);
                assertThat(liked.compareAndSet(false, true)).isTrue();
                return new SafeHttpClient.Response(200, Map.of(), "{\"status\":1}".getBytes(StandardCharsets.UTF_8));
            });
            default -> throw new AssertionError(path(req));
        }, Instant::now);

        provider.setTrackLiked(USER, HASH, true).block();
        provider.setTrackLiked(USER, HASH.toLowerCase(Locale.ROOT), true).block();
        assertThat(provider.getLikedTrackIds(USER).block()).containsExactly(HASH);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"status\":0,\"error_code\":9}",
        "{\"status\":1,\"errcode\":9,\"error_code\":0}",
        "{\"status\":1,\"data\":{\"status\":0,\"error_code\":9}}",
        "{}"
    })
    void unlikeReportsAnUnacknowledgedOrRejectedWrite(String reply) {
        var provider = new KugouProvider(req -> switch (path(req)) {
            case CLOUD_LIST -> ok(OWN_LIKED_PLAYLIST);
            case PLAYLIST_TRACKS -> ok("""
                {"status":1,"data":{"songs":[{"hash":"%s","fileid":805}]}}
                """.formatted(HASH));
            case "/v4/delete_songs" -> ok(reply);
            default -> throw new AssertionError(path(req));
        }, Instant::now);

        assertThatThrownBy(() -> provider.setTrackLiked(USER, HASH, false).block())
            .isInstanceOf(MusicException.class);
        assertThat(provider.getLikedTrackIds(USER).block()).contains(HASH);
    }

    @Test
    void artistDetailUsesTheWebRegistrationsPostRoute() {
        var provider = new KugouProvider(req -> {
            assertThat(path(req)).isEqualTo("/kmr/v3/author");
            if (!"POST".equals(req.method())) {
                return Mono.just(new SafeHttpClient.Response(503, Map.of(), new byte[0]));
            }
            assertThat(req.headers()).containsEntry("kg-tid", List.of("36"))
                .containsEntry("x-router", List.of("openapi.kugou.com"));
            assertThat(new String(req.body(), StandardCharsets.UTF_8)).isEqualTo("{\"author_id\":\"1592\"}");
            return ok("""
                {"status":1,"error_code":0,"data":{"author_id":1592,"author_name":"陈奕迅","intro":"简介",
                  "sizable_avatar":"http://singerimg.kugou.com/uploadpic/softhead/{size}/fixture.jpg"}}
                """);
        }, Instant::now);

        var detail = provider.getArtist(GUEST, "1592").block();

        assertThat(detail.summary().name()).isEqualTo("陈奕迅");
        assertThat(detail.summary().avatarUrl())
            .isEqualTo("https://singerimg.kugou.com/uploadpic/softhead/480/fixture.jpg");
        assertThat(detail.bio()).isEqualTo("简介");
    }

    @Test
    void savedAlbumsAdvanceAcrossAShortPageContainingOnlyPlaylists() {
        var provider = new KugouProvider(req -> {
            assertThat(path(req)).isEqualTo(CLOUD_LIST);
            boolean firstPage = new String(req.body(), StandardCharsets.UTF_8).contains("\"page\":1");
            return firstPage ? ok("""
                {"status":1,"data":{"list_count":4,"info":[
                  {"source":1,"musiclib_id":0,"name":"Playlist one"}]}}
                """) : ok("""
                {"status":1,"data":{"list_count":4,"album_count":2,"info":[
                  {"source":2,"musiclib_id":302,"list_create_listid":44,"name":"Saved album",
                   "pic":"http://imge.kugou.com/stdmusic/{size}/fixture.jpg"},
                  {"musiclib_id":"303","name":"Another album"}]}}
                """);
        }, Instant::now);

        var first = provider.getSavedAlbumPage(USER, 0, 2).block();
        assertThat(first.items()).isEmpty();
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(2);
        assertThat(first.total()).isEqualTo(-1);

        var second = provider.getSavedAlbumPage(USER, first.nextOffset(), 2).block();
        assertThat(second.items()).extracting(album -> album.ref().itemId()).containsExactly("302", "303");
        assertThat(second.items().getFirst().coverUrl()).isEqualTo("https://imge.kugou.com/stdmusic/480/fixture.jpg");
        assertThat(second.items().getFirst().coverProxyRef().kind()).isEqualTo(ResourceKind.COVER);
        assertThat(second.hasMore()).isFalse();
        assertThat(second.nextOffset()).isEqualTo(4);
        assertThat(second.total()).isEqualTo(2);

        var tail = provider.getSavedAlbumPage(USER, 3, 2).block();
        assertThat(tail.items()).extracting(album -> album.ref().itemId()).containsExactly("303");
        assertThat(tail.nextOffset()).isEqualTo(4);
    }

    @Test
    void catalogLyricsUseMatchedDetailsOnColdStartAndKeepTheBindingSeparate() {
        var requests = new ArrayList<String>();
        var secondUser = CallerContext.user("other-owner", "other-binding", null, null, null,
            Map.of("userid", "102", "token", "other-token"), Map.of("mid", "other-device"));
        var provider = new KugouProvider(req -> {
            if (path(req).equals(TRACK_DETAIL)) {
                try {
                    var detail = JSON.readTree(req.body());
                    assertThat(detail.path("data").path(0).path("hash").asText()).isEqualTo(HASH);
                    String userId = detail.path("userid").asText();
                    CallerContext caller = userId.equals("101") ? USER : secondUser;
                    assertThat(detail.path("token").asText()).isEqualTo(caller.credentials().get("token"));
                    assertThat(req.headers()).containsEntry("mid", List.of(caller.deviceCredentials().get("mid")));
                    requests.add("detail:" + userId);
                    return ok("""
                        {"status":1,"data":[{"FileHash":"%s","Duration":90,"album_audio_id":"8840"},
                            {"FileHash":"%s","Duration":%d,"album_audio_id":"%d"}]}
                        """.formatted(OTHER_HASH, HASH, userId.equals("101") ? 181 : 182,
                        userId.equals("101") ? 8841 : 8842));
                } catch (java.io.IOException error) {
                    return Mono.error(error);
                }
            }
            assertThat(path(req)).isEqualTo("/v1/search");
            assertThat(URI.create(req.url()).getHost()).isEqualTo("lyrics.kugou.com");
            assertThat(req.url()).doesNotContain("token=", "userid=");
            for (var caller : List.of(USER, secondUser)) {
                assertThat(req.headers().toString()).doesNotContain(caller.credentials().get("token"), caller.deviceCredentials().get("mid"));
            }
            assertThat(param(req, "hash")).isEqualTo(HASH);
            requests.add(param(req, "album_audio_id") + ":" + param(req, "duration"));
            return ok("{\"status\":200,\"candidates\":[]}");
        }, Instant::now);

        assertThat(provider.getLyrics(USER, HASH).block().tracks()).isEmpty();
        assertThat(provider.getLyrics(USER, HASH).block().tracks()).isEmpty();
        assertThat(provider.getLyrics(secondUser, HASH).block().tracks()).isEmpty();
        assertThat(requests).containsExactly("detail:101", "8841:181000", "8841:181000", "detail:102", "8842:182000");
    }

    @Test
    void returnsDecodedKrcWithWordTimingsAndPlainFallback() {
        var formats = new ArrayList<String>();
        var provider = new KugouProvider(req -> {
            if (path(req).equals(TRACK_DETAIL)) return Mono.just(new SafeHttpClient.Response(503, Map.of(), new byte[0]));
            assertThat(URI.create(req.url()).getHost()).isEqualTo("lyrics.kugou.com");
            if (path(req).equals("/v1/search")) {
                assertThat(param(req, "duration")).isEqualTo("0");
                assertThat(param(req, "album_audio_id")).isEqualTo("0");
                return lyricCandidate();
            }
            assertThat(path(req)).isEqualTo("/download");
            formats.add(param(req, "fmt"));
            return ok("{\"status\":200,\"contenttype\":0,\"content\":\"a3JjMTjbGsglTQAO9+PCCHVMgoLOoutBagJEl+AGAqV7475YcXWxRu5JQjr0O7lIrNCMVB2QqGIzNiYjPTdnKWpSrCa2aRnNKh1jR8F+KvE=\"}");
        }, Instant::now);

        var lyrics = provider.getLyrics(GUEST, HASH).block();

        assertThat(formats).containsExactly("krc");
        assertThat(lyrics.tracks()).singleElement().satisfies(track -> {
            assertThat(track.format()).isEqualTo("krc");
            assertThat(track.content()).contains("[1000,860]<0,420,0>早<420,440,0>安", "[2000,380]<0,380,0>你好");
            assertThat(track.fallbackText()).isEqualTo("早安\n你好");
        });
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 403, 429})
    void downloadsLrcWhenTheKrcRequestFails(int krcStatus) {
        var formats = new ArrayList<String>();
        var provider = new KugouProvider(req -> {
            if (path(req).equals(TRACK_DETAIL)) return missingLyricTrackDetail();
            if (path(req).equals("/v1/search")) return lyricCandidate();
            String format = param(req, "fmt");
            formats.add(format);
            return format.equals("krc") ? Mono.just(new SafeHttpClient.Response(krcStatus, Map.of(),
                "{\"status\":200,\"contenttype\":0,\"content\":\"a3JjMQA=\"}".getBytes(StandardCharsets.UTF_8)))
                : ok("{\"status\":200,\"contenttype\":1,\"content\":\""
                    + Base64.getEncoder().encodeToString("[00:02.30]备用歌词".getBytes(StandardCharsets.UTF_8)) + "\"}");
        }, Instant::now);

        var lyrics = provider.getLyrics(GUEST, HASH).block();

        assertThat(formats).containsExactly("krc", "lrc");
        assertThat(lyrics.tracks()).singleElement().satisfies(track -> {
            assertThat(track.format()).isEqualTo("lrc");
            assertThat(track.fallbackText()).isEqualTo("备用歌词");
        });
    }

    @ParameterizedTest
    @CsvSource({"200, PROTOCOL_ERROR", "403, FORBIDDEN", "429, RATE_LIMITED"})
    void keepsTheKrcFailureWhenTheLrcFormatIsMissing(int krcStatus, MusicErrorCode expected) {
        var formats = new ArrayList<String>();
        var provider = new KugouProvider(req -> {
            if (path(req).equals(TRACK_DETAIL)) return missingLyricTrackDetail();
            if (path(req).equals("/v1/search")) return lyricCandidate();
            String format = param(req, "fmt");
            formats.add(format);
            if (format.equals("lrc")) return ok("{\"status\":200,\"content\":\"\"}");
            return Mono.just(new SafeHttpClient.Response(krcStatus, Map.of(),
                "{\"status\":200,\"contenttype\":0,\"content\":\"a3JjMQA=\"}".getBytes(StandardCharsets.UTF_8)));
        }, Instant::now);

        assertThatThrownBy(() -> provider.getLyrics(GUEST, HASH).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected));
        assertThat(formats).containsExactly("krc", "lrc");
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 404})
    void confirmedMissingLyricCandidatesReturnAnEmptyDocument(int status) {
        var provider = new KugouProvider(req -> {
            if (path(req).equals(TRACK_DETAIL)) return missingLyricTrackDetail();
            assertThat(path(req)).isEqualTo("/v1/search");
            return ok("""
                {"status":%d,"errcode":%d,"candidates":[]}
                """.formatted(status, status));
        }, Instant::now);

        assertThat(provider.getLyrics(GUEST, HASH).block().tracks()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"400, PROTOCOL_ERROR", "403, FORBIDDEN", "429, RATE_LIMITED"})
    void failedLyricSearchIsAnErrorEvenWhenItsCandidateListIsEmpty(int status, MusicErrorCode expected) {
        var provider = new KugouProvider(req -> {
            if (path(req).equals(TRACK_DETAIL)) return missingLyricTrackDetail();
            assertThat(path(req)).isEqualTo("/v1/search");
            return ok("""
                {"status":%d,"errcode":%d,"candidates":[]}
                """.formatted(status, status));
        }, Instant::now);

        assertThatThrownBy(() -> provider.getLyrics(GUEST, HASH).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected));
    }

    @Test
    void anUnreadableLyricCandidateIsAProtocolError() {
        var provider = new KugouProvider(req -> {
            if (path(req).equals(TRACK_DETAIL)) return missingLyricTrackDetail();
            assertThat(path(req)).isEqualTo("/v1/search");
            return ok("{\"status\":200,\"candidates\":[{\"id\":81}]}");
        }, Instant::now);

        assertThatThrownBy(() -> provider.getLyrics(GUEST, HASH).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    private static Mono<SafeHttpClient.Response> missingLyricTrackDetail() {
        return ok("{\"status\":1,\"data\":[{}]}");
    }

    @Test
    void exposesAnonymousRecommendationCardsAndOpensTheirStableCatalogPages() {
        var requested = new ArrayList<String>();
        var provider = new KugouProvider(req -> {
            if (path(req).equals(CHARTS)) return charts();
            assertThat(path(req)).isEqualTo(RECOMMENDATION_CARD);
            String cardId = param(req, "card_id");
            requested.add(cardId);
            assertThat(req.method()).isEqualTo("POST");
            assertThat(param(req, "clientver")).isEqualTo("11490");
            assertThat(param(req, "platform")).isEqualTo("ios");
            assertThat(param(req, "token")).isNull();
            assertThat(param(req, "userid")).isNull();
            if (!"3004".equals(cardId)) return ok("{\"status\":1,\"data\":{\"song_list\":[]}}");
            return ok("""
                {"status":1,"error_code":0,"data":{"result":{"card_info":{"card_title":"卡片标题"},
                 "song_list":[
                  {"hash":"abcdef0123456789abcdef0123456789","ori_audio_name":"示例歌曲","album_audio_id":"321",
                   "user_pic":"https://imge.kugou.com/kugouicon/480/fixture.jpg",
                   "album_info":{"album_id":"304","album_name":"示例专辑",
                     "sizable_cover":"https://imge.kugou.com/stdmusic/{size}/fixture.jpg"},
                   "audio_info":{"timelength_128":"182500","privilege_128":"10"}},
                  {"audio_info":{"hash_128":"000000000000000000000000000000fa"},"ori_audio_name":"下一首"}
                ]}}}
                """);
        }, Instant::now);

        var blocks = provider.homeBlocks(USER, 6).block();
        var recommendation = blocks.stream().filter(block -> block.kind().equals("playlists")).findFirst().orElseThrow();
        assertThat(recommendation.playlists()).extracting(PlaylistSummary::title).containsExactly("卡片标题");
        var card = recommendation.playlists().getFirst();
        assertThat(card.ref().itemId()).isEqualTo("kugou-card-3004");
        assertThat(card.coverUrl()).isEqualTo("https://imge.kugou.com/stdmusic/480/fixture.jpg");
        assertThat(card.coverProxyRef().kind()).isEqualTo(ResourceKind.COVER);

        var first = provider.getPlaylist(USER, card.ref().itemId(), 0, 1).block();
        var track = first.tracks().getFirst();
        assertThat(track.ref().itemId()).isEqualTo(HASH);
        assertThat(track.opaqueIds()).containsEntry("hash", HASH.toLowerCase(Locale.ROOT))
            .containsEntry("albumAudioId", "321");
        assertThat(track.title()).isEqualTo("示例歌曲");
        assertThat(track.album().ref().itemId()).isEqualTo("304");
        assertThat(track.durationMs()).isEqualTo(182500);
        assertThat(track.availabilityHint()).isEqualTo(AvailabilityHint.VIP_OR_PAID);
        assertThat(first.nextOffset()).isEqualTo(1);
        assertThat(first.hasMore()).isTrue();

        var second = provider.getPlaylist(USER, card.ref().itemId(), first.nextOffset(), 1).block();
        assertThat(second.tracks()).extracting(item -> item.ref().itemId()).containsExactly(OTHER_HASH);
        assertThat(second.hasMore()).isFalse();
        assertThat(second.total()).isEqualTo(2);
        assertThat(requested).containsExactlyInAnyOrder("3006", "3001", "3004", "3014", "3101", "3005");
    }

    @Test
    void emptyAndUnavailableRecommendationCardsLeaveTheChartsBrowsable() {
        var provider = new KugouProvider(req -> switch (path(req)) {
            case CHARTS -> charts();
            case RECOMMENDATION_CARD -> "3001".equals(param(req, "card_id")) ? ok("{\"status\":1,\"data\":{\"song_list\":[]}}")
                : Mono.just(new SafeHttpClient.Response(503, Map.of(), new byte[0]));
            default -> Mono.error(new AssertionError("Unexpected KuGou API path"));
        }, Instant::now);

        var blocks = provider.homeBlocks(GUEST, 4).block();

        assertThat(blocks).extracting(ExploreBlock::kind).containsExactly("charts");
        assertThat(blocks.getFirst().playlists()).extracting(playlist -> playlist.ref().itemId()).containsExactly("rank:4");
    }

    private static Mono<SafeHttpClient.Response> charts() {
        return ok("{\"status\":1,\"data\":{\"info\":[{\"rankid\":4,\"rankname\":\"示例榜单\"}]}}");
    }

    private static Mono<SafeHttpClient.Response> fullLikedTrackPage(int count) {
        String rows = IntStream.range(1, 101).mapToObj(index -> "{\"hash\":\"%032x\"}".formatted(index))
            .collect(Collectors.joining(","));
        return ok("{\"status\":1,\"data\":{\"count\":" + count + ",\"songs\":[" + rows + "]}}");
    }

    private static Mono<SafeHttpClient.Response> lyricCandidate() {
        return ok("{\"status\":200,\"error_code\":200,\"candidates\":[{\"id\":3,\"accesskey\":\"fixture-access\"}]}");
    }

    private static Mono<SafeHttpClient.Response> ok(String json) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
    }

    private static String path(SafeHttpClient.Request request) {
        return URI.create(request.url()).getPath();
    }

    private static String param(SafeHttpClient.Request request, String name) {
        for (String part : URI.create(request.url()).getQuery().split("&")) {
            if (part.startsWith(name + "=")) return part.substring(name.length() + 1);
        }
        return null;
    }
}
