package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.PlaylistKind;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

class QqPlaylistParityTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext OWNER = bound("1000000000000000001", "enc-owner");
    private static final CallerContext OTHER = bound("1000000000000000002", "enc-other");
    private static final String TID = "9777066643";
    private static final String OWNED = """
        {"v_playlist":[{"tid":"9777066643","dirId":42,"dirShow":2,"dirName":"Private list","songNum":2}]}
        """;

    @Test
    void boundPrivatePlaylistUsesDirectoryAndEncryptedOwnerAndDistinguishesEmptyFromMissing() {
        List<Integer> starts = new ArrayList<>();
        var provider = provider(request -> {
            var rpc = call(request);
            if (rpc.method().equals("GetPlaylistByUin")) return rpc.ok(OWNED);
            assertThat(rpc.method()).isEqualTo("CgiGetDiss");
            assertThat(rpc.param().path("disstid").longValue()).isEqualTo(9777066643L);
            assertThat(rpc.param().path("dirid").intValue()).isEqualTo(42);
            assertThat(rpc.param().path("enc_host_uin").asText()).isEqualTo("enc-owner");
            int start = rpc.param().path("song_begin").intValue();
            starts.add(start);
            return switch (start) {
                case 0 -> rpc.ok("""
                    {"songlist":[{"id":624,"mid":"001TestTrack01","name":"Song"}],"total_song_num":2,"hasmore":1}
                    """);
                case 2 -> rpc.ok("""
                    {"songlist":[],"total_song_num":2,"hasmore":0}
                    """);
                default -> rpc.ok("""
                    {"total_song_num":2,"hasmore":0}
                    """);
            };
        });

        var first = provider.getPlaylist(OWNER, TID, 0, 1).block();
        assertThat(first.summary().ref().itemId()).isEqualTo(TID);
        assertThat(first.summary().ownedByCaller()).isTrue();
        assertThat(first.summary().playlistKind()).isEqualTo(PlaylistKind.OWNED_ORDINARY);
        assertThat(first.summary().isPrivate()).isTrue();
        assertThat(first.tracks()).singleElement().satisfies(item -> assertThat(item.title()).isEqualTo("Song"));
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(1);
        var end = provider.getPlaylist(OWNER, TID, 2, 1).block();
        assertThat(end.tracks()).isEmpty();
        assertThat(end.hasMore()).isFalse();
        assertCode(MusicErrorCode.PROTOCOL_ERROR, () -> provider.getPlaylist(OWNER, TID, 1, 1).block());
        assertThat(starts).containsExactly(0, 2, 1);
    }

    @Test
    void readsAllFavoritePagesForTheBindingAndDoesNotUseTheirLocalDirectoryAsATid() {
        List<Integer> offsets = new ArrayList<>();
        var provider = provider(request -> {
            var rpc = call(request);
            if (rpc.method().equals("GetPlaylistByUin")) return rpc.ok(OWNED);
            assertThat(rpc.method()).isEqualTo("CgiGetPlaylistFavInfo");
            assertThat(rpc.param().path("uin").asText()).isEqualTo("enc-owner");
            int offset = rpc.param().path("offset").intValue();
            offsets.add(offset);
            return offset == 0 ? rpc.ok("""
                {"v_list":[{"tid":7000000001,"dirId":42,"title":"Favorite"},{"dirId":91,"title":"No tid"}],
                 "total":3,"hasmore":1}
                """) : rpc.ok("""
                {"v_list":[{"tid":"7000000003","dirId":17,"title":"Next"}],"total":3,"hasmore":0}
                """);
        });

        var lists = provider.getUserPlaylists(OWNER).block();
        assertThat(lists).extracting(list -> list.ref().itemId()).containsExactly(TID, "7000000001", "7000000003");
        assertThat(lists).extracting(list -> list.ownedByCaller()).containsExactly(true, false, false);
        assertThat(offsets).containsExactly(0, 2);
    }

    @Test
    void editingResolvesOnlyTheCurrentBindingsOwnedTidAndValidatesBusinessCodes() {
        List<String> operations = new ArrayList<>();
        var provider = provider(request -> {
            var rpc = call(request);
            operations.add(rpc.method());
            return switch (rpc.method()) {
                case "GetPlaylistByUin" -> rpc.ok(rpc.param().path("uin").asText().endsWith("1") ? OWNED : "{\"v_playlist\":[]}");
                case "get_song_detail_yqq" -> rpc.ok("""
                    {"track_info":{"mid":"001TestTrack01","id":624}}
                    """);
                case "AddSonglist" -> {
                    assertThat(rpc.param().path("dirId").intValue()).isEqualTo(42);
                    assertThat(rpc.param().path("v_songInfo").path(0).path("songId").intValue()).isEqualTo(624);
                    assertThat(rpc.param().path("v_songInfo").path(0).path("songType").intValue()).isZero();
                    yield rpc.ok("""
                        {"retCode":70001,"result":{"dirId":42,"tid":"9777066643"}}
                        """);
                }
                default -> throw new AssertionError(rpc.method());
            };
        });

        assertCode(MusicErrorCode.FORBIDDEN, () -> provider.addTracksToPlaylist(OTHER, TID, List.of("001TestTrack01")).block());
        assertThat(operations).containsExactly("GetPlaylistByUin");
        operations.clear();
        assertCode(MusicErrorCode.PROTOCOL_ERROR,
            () -> provider.addTracksToPlaylist(OWNER, TID, List.of("001TestTrack01")).block());
        assertThat(operations).containsExactly("GetPlaylistByUin", "get_song_detail_yqq", "AddSonglist");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"tid\":\"9777066643\",\"dirId\":42,\"dirName\":\"Wrong owner\",\"uin\":\"1000000000000000002\"}",
        "{\"tid\":\"9777066643\",\"dirId\":42,\"dirType\":3,\"dirName\":\"Algorithmic\"}",
        "{\"tid\":\"9777066643\",\"dirId\":42,\"dirName\":\"One\"},{\"tid\":7000000001,\"dirId\":42,\"dirName\":\"Two\"}"
    })
    void writeRequiresUnambiguousOwnershipOfAnOrdinaryDirectory(String ownedRows) {
        var provider = provider(request -> {
            var rpc = call(request);
            assertThat(rpc.method()).isEqualTo("GetPlaylistByUin");
            return rpc.ok("{\"v_playlist\":[" + ownedRows + "]}");
        });

        assertCode(MusicErrorCode.FORBIDDEN, () -> provider.addTracksToPlaylist(OWNER, TID, List.of("624")).block());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void bothAlgorithmicFavoriteTypesUseTheBindingsCollectionAndAuthenticatedDetail(int type) {
        List<String> operations = new ArrayList<>();
        var provider = provider(request -> {
            assertThat(request.headers()).containsKey("Cookie");
            var rpc = call(request);
            operations.add(rpc.method());
            return switch (rpc.method()) {
                case "GetPlaylistByUin" -> rpc.ok("{\"v_playlist\":[]}");
                case "CgiGetPlaylistFavInfo" -> {
                    assertThat(rpc.param().path("uin").asText()).isEqualTo("enc-owner");
                    yield rpc.ok("""
                        {"v_list":[{"tid":"%s","dirType":%d,"name":"Personal favorite"}],"total":1}
                        """.formatted(TID, type));
                }
                case "uniform_get_Dissinfo" -> rpc.ok("""
                    {"dirinfo":{"id":"%s"},"songlist":[{"mid":"001TestTrack01","id":624,"name":"Personal track"}]}
                    """.formatted(TID));
                default -> throw new AssertionError(rpc.method());
            };
        });

        var playlist = provider.getPlaylist(OWNER, TID, 0, 10).block();
        assertThat(playlist.summary().ownedByCaller()).isFalse();
        assertThat(playlist.summary().playlistKind()).isEqualTo(PlaylistKind.ALGORITHMIC);
        assertThat(playlist.tracks()).singleElement().satisfies(track -> assertThat(track.title()).isEqualTo("Personal track"));
        assertThat(operations).containsExactly("GetPlaylistByUin", "CgiGetPlaylistFavInfo", "uniform_get_Dissinfo");
    }

    @Test
    void ordinaryFavoriteUsesThePublicDetailAfterCheckingMembership() {
        List<String> operations = new ArrayList<>();
        var provider = provider(request -> {
            if (request.method().equals("GET")) {
                operations.add("public detail");
                assertThat(request.headers()).doesNotContainKey("Cookie");
                return response("""
                    {"code":0,"cdlist":[{"disstid":"%s","dissname":"Favorite","dir_show":1,"songlist":[]}]}
                    """.formatted(TID));
            }
            var rpc = call(request);
            operations.add(rpc.method());
            return switch (rpc.method()) {
                case "GetPlaylistByUin" -> rpc.ok("{\"v_playlist\":[]}");
                case "CgiGetPlaylistFavInfo" -> rpc.ok("""
                    {"v_list":[{"tid":"%s","dirType":0,"name":"Favorite"}],"total":1}
                    """.formatted(TID));
                default -> throw new AssertionError(rpc.method());
            };
        });

        assertThat(provider.getPlaylist(OWNER, TID, 0, 10).block().summary().title()).isEqualTo("Favorite");
        assertThat(operations).containsExactly("GetPlaylistByUin", "CgiGetPlaylistFavInfo", "public detail");
    }

    @Test
    void subscriptionAndCancellationSendTheGlobalTidAndRequireBusinessAcknowledgement() {
        List<String> operations = new ArrayList<>();
        AtomicBoolean failCancellation = new AtomicBoolean(true);
        var provider = provider(request -> {
            var rpc = call(request);
            operations.add(rpc.method());
            assertThat(rpc.param().path("uin").asText()).isEqualTo("1000000000000000001");
            assertThat(rpc.param().path("v_playlistId").path(0).longValue()).isEqualTo(9777066643L);
            return rpc.ok(rpc.method().equals("FavPlaylist") || !failCancellation.getAndSet(false)
                ? "{\"result\":0,\"v_failedPlaylistId\":[]}"
                : "{\"result\":0,\"v_failedPlaylistId\":[9777066643]}");
        });

        provider.setPlaylistSubscribed(OWNER, TID, true).block();
        assertCode(MusicErrorCode.PROTOCOL_ERROR, () -> provider.setPlaylistSubscribed(OWNER, TID, false).block());
        provider.setPlaylistSubscribed(OWNER, TID, false).block();
        assertThat(operations).containsExactly("FavPlaylist", "CancelFavPlaylist", "CancelFavPlaylist");
        assertCode(MusicErrorCode.AUTH_REQUIRED,
            () -> provider.setPlaylistSubscribed(CallerContext.guest(Map.of()), TID, true).block());
        assertThat(operations).hasSize(3);
    }

    @Test
    void personalPageTransitionsFromOwnedRowsToTheFavoriteOffsetForThatBinding() {
        List<String> sent = new ArrayList<>();
        var provider = provider(request -> {
            Call rpc = call(request);
            if (rpc.method().equals("GetPlaylistByUin")) {
                return rpc.ok(rpc.param().path("uin").asText().endsWith("1") ? OWNED : "{\"v_playlist\":[]}");
            }
            String account = rpc.param().path("uin").asText();
            int offset = rpc.param().path("offset").asInt();
            int size = rpc.param().path("size").asInt();
            sent.add(account + "/" + offset + "/" + size);
            if (account.equals("enc-other")) return rpc.ok("{\"v_list\":null,\"hasmore\":0,\"total\":0}");
            if (offset == 0) return rpc.ok("{\"v_list\":[{\"dirId\":77}],\"hasmore\":1,\"total\":2}");
            return rpc.ok("{\"v_list\":[{\"tid\":7000000002,\"name\":\"A favorite\"}],\"hasmore\":0,\"total\":2}");
        });
        var first = provider.getUserPlaylistPage(OWNER, 0, 2).block();
        assertThat(first.items()).extracting(playlist -> playlist.ref().itemId()).containsExactly(TID);
        assertThat(first.nextOffset()).isEqualTo(2);
        assertThat(first.hasMore()).isTrue();
        var second = provider.getUserPlaylistPage(OWNER, first.nextOffset(), 2).block();
        assertThat(second.items()).extracting(playlist -> playlist.ref().itemId()).containsExactly("7000000002");
        assertThat(second.hasMore()).isFalse();
        assertThat(provider.getUserPlaylistPage(OTHER, 0, 2).block().items()).isEmpty();
        assertThat(sent).containsExactly("enc-owner/0/1", "enc-owner/1/2", "enc-other/0/2");
    }

    @Test
    void neverReadsAnotherBindingsPrivateDirectoryAndKeepsAReadablePublicEmptyPlaylist() {
        List<String> requests = new ArrayList<>();
        var provider = provider(request -> {
            if (request.method().equals("GET")) {
                assertThat(request.headers()).doesNotContainKey("Cookie");
                if (request.url().endsWith("&disstid=" + TID)) {
                    requests.add("private-shell");
                    return response("{\"code\":0,\"cdlist\":[{\"disstid\":9777066643,\"songlist\":[]}]}");
                }
                requests.add("public-empty");
                return response("""
                    {"code":0,"cdlist":[{"disstid":"7000000001","dissname":"Empty public","songnum":0,"songlist":[]}]}
                    """);
            }
            Call rpc = call(request);
            requests.add(rpc.method());
            return switch (rpc.method()) {
                case "GetPlaylistByUin" -> rpc.ok("{\"v_playlist\":[]}");
                case "CgiGetPlaylistFavInfo" -> {
                    assertThat(rpc.param().path("uin").asText()).isEqualTo("enc-other");
                    yield rpc.ok("{\"v_list\":[],\"hasmore\":0,\"total\":0}");
                }
                default -> throw new AssertionError(rpc.method());
            };
        });
        var guest = CallerContext.guest(Map.of());
        assertCode(MusicErrorCode.NOT_FOUND, () -> provider.getPlaylist(OTHER, TID, 0, 10).block());
        assertCode(MusicErrorCode.NOT_FOUND, () -> provider.getPlaylist(guest, TID, 0, 10).block());
        var empty = provider.getPlaylist(guest, "7000000001", 0, 10).block();
        assertThat(empty.summary().title()).isEqualTo("Empty public");
        assertThat(empty.tracks()).isEmpty();
        assertThat(empty.hasMore()).isFalse();
        assertThat(requests).containsExactly("GetPlaylistByUin", "CgiGetPlaylistFavInfo", "private-shell", "public-empty");
    }

    @Test
    void createdAndDeletedPlaylistsAreVerifiedByGlobalTidAndDirectoryAfterWrites() {
        List<String> methods = new ArrayList<>();
        AtomicBoolean exists = new AtomicBoolean(false);
        var provider = provider(request -> {
            Call rpc = call(request);
            methods.add(rpc.method());
            return switch (rpc.method()) {
                case "AddPlaylist" -> {
                    assertThat(rpc.param().path("dirName").asText()).isEqualTo("Original name");
                    exists.set(true);
                    yield rpc.ok("{\"retCode\":0,\"result\":{\"dirId\":42,\"tid\":\"9777066643\"}}");
                }
                case "DelPlaylist" -> {
                    assertThat(rpc.param().path("dirId").intValue()).isEqualTo(42);
                    exists.set(false);
                    yield rpc.ok("{\"retCode\":0,\"result\":{\"dirId\":42,\"tid\":\"9777066643\",\"updateTime\":0}}");
                }
                case "GetPlaylistByUin" -> rpc.ok(exists.get() ? OWNED : "{\"v_playlist\":[]}");
                default -> throw new AssertionError(rpc.method());
            };
        });
        assertCode(MusicErrorCode.FORBIDDEN, () -> provider.createPlaylist(OWNER, "Must be private", true).block());
        var created = provider.createPlaylist(OWNER, "Original name", false).block();
        assertThat(created.ref().itemId()).isEqualTo(TID);
        assertThat(created.title()).isEqualTo("Private list");
        assertThat(created.isPrivate()).isTrue();
        provider.deletePlaylist(OWNER, created.ref().itemId()).block();
        assertThat(methods).containsExactly("AddPlaylist", "GetPlaylistByUin", "GetPlaylistByUin", "DelPlaylist", "GetPlaylistByUin");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"code\":99,\"songlist\":[{\"mid\":\"001TestTrack01\"}]",
        "\"subcode\":99,\"songlist\":[{\"mid\":\"001TestTrack01\"}]",
        "\"total_song_num\":4,\"songlist\":[]",
        "\"total_song_num\":4,\"songlist\":[{\"mid\":\"001TestTrack01\"}]",
        "\"total_song_num\":3,\"songlist\":[{},{}]",
        "\"total_song_num\":-1,\"songlist\":[]",
        "\"hasmore\":1,\"songlist\":[]"
    })
    void rejectsUnreadableOrIncompletePublicPages(String fields) {
        var provider = provider(request -> request.method().equals("GET")
            ? response("{\"code\":0,\"subcode\":4000}")
            : call(request).ok("{\"dirinfo\":{\"id\":" + TID + ",\"dir_show\":1}," + fields + "}"));
        assertCode(MusicErrorCode.PROTOCOL_ERROR,
            () -> provider.getPlaylist(CallerContext.guest(Map.of()), TID, 2, 2).block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"mid\":\"001TestTrack02\"}", "{\"songid\":624}"})
    void rejectsRepeatedPublicPageAndAcceptsCorrectedTail(String repeated) {
        var guest = CallerContext.guest(Map.of());
        var repeat = new AtomicBoolean(true);
        var provider = provider(request -> {
            if (request.method().equals("GET")) return response("{\"code\":0,\"subcode\":4000}");
            var rpc = call(request);
            int offset = rpc.param().path("song_begin").asInt();
            String rows = offset == 0 ? "{\"mid\":\"001TestTrack01\"}," + repeated
                : repeat.getAndSet(false) ? repeated : "{\"mid\":\"001TestTrack03\"}";
            return rpc.ok("""
                {"dirinfo":{"id":%s,"dir_show":1,"title":"Public"},"total_song_num":3,"hasmore":1,"songlist":[%s]}
                """.formatted(TID, rows));
        });
        assertThat(provider.getPlaylist(guest, TID, 0, 2).block().hasMore()).isTrue();
        assertCode(MusicErrorCode.PROTOCOL_ERROR, () -> provider.getPlaylist(guest, TID, 2, 2).block());
        assertThat(provider.getPlaylist(guest, TID, 2, 2).block().hasMore()).isFalse();
    }

    @Test
    void ordinaryFavoriteRetriesOnePublicPageWithBindingAfterPrivacyRejection() {
        List<Boolean> authenticated = new ArrayList<>();
        var provider = provider(request -> {
            if (request.method().equals("GET")) {
                assertThat(request.headers()).doesNotContainKey("Cookie");
                return response("{\"code\":0,\"subcode\":4000}");
            }
            var rpc = call(request);
            return switch (rpc.method()) {
                case "GetPlaylistByUin" -> rpc.ok("{\"v_playlist\":[]}");
                case "CgiGetPlaylistFavInfo" -> rpc.ok("""
                    {"v_list":[{"tid":"%s","dirType":0,"name":"Favorite"}],"total":1}
                    """.formatted(TID));
                case "uniform_get_Dissinfo" -> {
                    boolean bound = request.headers().containsKey("Cookie");
                    authenticated.add(bound);
                    assertThat(rpc.param().path("song_begin").asInt()).isEqualTo(150);
                    assertThat(rpc.param().path("song_num").asInt()).isEqualTo(150);
                    if (!bound) yield rpc.ok("{\"subcode\":4000}");
                    assertThat(request.headers().get("Cookie").getFirst()).contains("fixture-key");
                    yield rpc.ok("""
                        {"dirinfo":{"id":%s,"dir_show":1,"title":"Public"},"total_song_num":151,
                         "songlist":[{"mid":"001TestTrack01"}]}
                        """.formatted(TID));
                }
                default -> throw new AssertionError(rpc.method());
            };
        });
        assertThat(provider.getPlaylist(OWNER, TID, 150, 500).block().summary().title()).isEqualTo("Public");
        assertThat(authenticated).containsExactly(false, true);
    }

    private static void assertCode(MusicErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(code));
    }

    private static CallerContext bound(String uin, String encrypted) {
        return CallerContext.user("halo-" + uin, "binding-" + uin, null, null, null,
            Map.of("uin", uin, "musickey", "fixture-key", "encryptUin", encrypted), Map.of());
    }

    private static QqProvider provider(Function<SafeHttpClient.Request, Mono<SafeHttpClient.Response>> handler) {
        return new QqProvider(handler::apply, Instant::now, null);
    }

    private static Call call(SafeHttpClient.Request request) {
        try {
            var root = JSON.readTree(request.body());
            for (var entry : root.properties()) {
                JsonNode value = entry.getValue();
                if (value.has("method")) return new Call(entry.getKey(), value.path("method").asText(), value.path("param"));
            }
            throw new AssertionError("Expected a musicu RPC");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private record Call(String key, String method, JsonNode param) {
        Mono<SafeHttpClient.Response> ok(String data) {
            String body = "{\"code\":0,\"" + key + "\":{\"code\":0,\"data\":" + data + "}}";
            return response(body);
        }
    }

    private static Mono<SafeHttpClient.Response> response(String body) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }
}
