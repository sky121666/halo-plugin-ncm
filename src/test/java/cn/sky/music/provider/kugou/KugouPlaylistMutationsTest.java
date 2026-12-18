package cn.sky.music.provider.kugou;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;

class KugouPlaylistMutationsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HASH = "ABCDEF0123456789ABCDEF0123456789";
    private static final String OTHER_HASH = "000000000000000000000000000000FA";
    private static final String FIXTURE_KEY = "test19";
    private static final CallerContext USER = CallerContext.user("owner", "binding", null, null, null,
        Map.of("userid", "101", "token", "fixture-token"), Map.of("mid", "fixture-device"));

    @Test
    void subscribesWithCreatorIdsAndUnsubscribesWithTheAccountsOwnSubscriptionRow() {
        var saved = new AtomicBoolean();
        try (var crypto = mockStatic(KugouCrypto.class, invocation -> {
            if (invocation.getMethod().getName().equals("playlistAesEncrypt") && invocation.getArgument(1) == null) {
                return KugouCrypto.playlistAesEncrypt(invocation.getArgument(0), FIXTURE_KEY);
            }
            return invocation.callRealMethod();
        })) {
            var provider = new KugouProvider(req -> switch (path(req)) {
                case "/v7/get_all_list" -> saved.get() ? ok("""
                    {"status":1,"data":{"info":[
                      {"type":1,"source":1,"listid":17,"list_create_listid":44,"list_create_userid":202,
                       "name":"示例歌单","global_collection_id":"saved_gid","list_create_gid":"creator_gid"}]}}
                    """) : ok("{\"status\":1,\"data\":{\"info\":[]}}");
                case "/v3/get_list_info" -> ok("""
                    {"status":1,"data":{"info":[
                      {"name":"示例歌单","global_collection_id":"creator_gid","list_create_userid":202,
                       "list_create_listid":44,"list_create_gid":"creator_gid"}]}}
                    """);
                case "/cloudlist.service/v5/add_list" -> Mono.fromCallable(() -> {
                    var payload = JSON.readTree(req.body());
                    assertThat(payload.path("userid").asLong()).isEqualTo(101);
                    assertThat(payload.path("name").asText()).isEqualTo("示例歌单");
                    assertThat(payload.path("type").asInt()).isEqualTo(1);
                    assertThat(payload.path("source").asInt()).isEqualTo(1);
                    assertThat(payload.path("list_create_userid").asLong()).isEqualTo(202);
                    assertThat(payload.path("list_create_listid").asLong()).isEqualTo(44);
                    assertThat(payload.path("list_create_gid").asText()).isEqualTo("creator_gid");
                    assertThat(saved.compareAndSet(false, true)).isTrue();
                    return response("{\"status\":1,\"error_code\":0}");
                });
                case "/v2/delete_list" -> Mono.fromCallable(() -> {
                    var payload = JSON.readTree(KugouCrypto.playlistAesDecryptBytes(
                        Base64.getDecoder().decode(req.body()), FIXTURE_KEY));
                    assertThat(payload.path("listid").asLong()).isEqualTo(17);
                    assertThat(payload.path("type").asInt()).isEqualTo(1);
                    assertThat(req.headers()).containsEntry("x-router", List.of("cloudlist.service.kugou.com"));
                    assertThat(saved.compareAndSet(true, false)).isTrue();
                    return new SafeHttpClient.Response(200, Map.of(), Base64.getDecoder().decode(
                        KugouCrypto.playlistAesEncrypt("{\"status\":1,\"error_code\":0}", FIXTURE_KEY).cipherHex()));
                });
                default -> throw new AssertionError(path(req));
            }, Instant::now);

            provider.setPlaylistSubscribed(USER, "creator_gid", true).block();
            provider.setPlaylistSubscribed(USER, "creator_gid", true).block();
            assertThat(provider.getUserPlaylists(USER).block()).singleElement()
                .satisfies(item -> assertThat(item.ref().itemId()).isEqualTo("saved_gid"));
            provider.setPlaylistSubscribed(USER, "creator_gid", false).block();
            provider.setPlaylistSubscribed(USER, "creator_gid", false).block();
            assertThat(provider.getUserPlaylists(USER).block()).isEmpty();
        }
    }

    @Test
    void usesTheOwnedPlaylistAndVerifiesTheSelectedDuplicateRowBeforeDeleting() {
        var removedIds = new ArrayList<Long>();
        var provider = new KugouProvider(req -> switch (path(req)) {
            case "/v7/get_all_list" -> ok("""
                {"status":1,"data":{"info":[
                  {"type":0,"listid":7,"name":"示例歌单","global_collection_id":"owned_gid","list_create_userid":101},
                  {"type":1,"listid":8,"name":"其他歌单","global_collection_id":"saved_gid","list_create_userid":202}]}}
                """);
            case "/pubsongs/v2/get_other_list_file_nofilt" -> {
                assertThat(req.url()).contains("global_collection_id=owned_gid");
                yield ok("""
                    {"status":1,"data":{"list_info":{"name":"示例歌单","list_create_userid":101},"songs":[
                      {"hash":"%s","fileid":73},{"hash":"%s","fileid":74},{"hash":"%s","fileid":75}]}}
                    """.formatted(HASH, OTHER_HASH, HASH));
            }
            case "/v4/delete_songs" -> Mono.fromCallable(() -> {
                var payload = JSON.readTree(req.body());
                assertThat(payload.path("listid").asInt()).isEqualTo(7);
                payload.path("data").forEach(row -> removedIds.add(row.path("fileid").asLong(-1)));
                return response("{\"status\":1,\"error_code\":0}");
            });
            default -> throw new AssertionError(path(req));
        }, Instant::now);

        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(USER, "owned_gid", List.of(HASH), List.of(1)).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.CONFLICT));
        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(USER, "saved_gid", List.of(HASH), List.of(0)).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(USER, "owned_gid", List.of(HASH), List.of()).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.CONFLICT));
        assertThatThrownBy(() -> provider.removeTracksFromPlaylist(USER, "owned_gid", List.of(HASH), List.of(2)).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.CONFLICT));
        assertThat(removedIds).isEmpty();
        var selected = provider.getPlaylist(USER, "owned_gid", 0, 3).block().tracks().get(2);
        assertThat(selected.ref().itemId()).isEqualTo(HASH);
        assertThat(selected.opaqueIds()).containsEntry("playlistRowIndex", "2");
        provider.removeTracksFromPlaylist(USER, "owned_gid", List.of(HASH), List.of(2), null,
            List.of(selected.opaqueIds().get("playlistRowId"))).block();
        provider.removeTracksFromPlaylist(USER, "owned_gid", List.of(OTHER_HASH), List.of()).block();
        assertThat(removedIds).containsExactly(75L, 74L);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"status\":0,\"error_code\":45059}|PROTOCOL_ERROR",
        "{\"error_code\":0}|PROTOCOL_ERROR",
        "{\"status\":1,\"data\":{\"status\":0}}|PROTOCOL_ERROR",
        "{\"status\":1,\"error_code\":9,\"data\":{\"errcode\":20017}}|REBIND_REQUIRED",
        "{\"status\":1,\"error_code\":9,\"errcode\":34139}|RATE_LIMITED"
    })
    void addingTracksUsesTheCurrentAccountsPlaylistAndRejectsAnUpstreamFailure(String reply, MusicErrorCode expected) {
        var writes = new ArrayList<String>();
        var provider = new KugouProvider(req -> switch (path(req)) {
            case "/v7/get_all_list" -> ok("""
                {"status":1,"data":{"info":[
                  {"type":0,"listid":7,"name":"示例歌单","global_collection_id":"owned_gid","list_create_userid":101}]}}
                """);
            case "/cloudlist.service/v6/add_song" -> Mono.fromCallable(() -> {
                var payload = JSON.readTree(req.body());
                assertThat(payload.path("listid").asInt()).isEqualTo(7);
                assertThat(payload.path("userid").asLong()).isEqualTo(101);
                assertThat(payload.path("data").path(0).path("hash").asText()).isEqualTo(HASH);
                writes.add(path(req));
                return response(reply);
            });
            default -> throw new AssertionError(path(req));
        }, Instant::now);

        assertThatThrownBy(() -> provider.addTracksToPlaylist(USER, "owned_gid", List.of(HASH)).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(expected));
        assertThat(writes).containsExactly("/cloudlist.service/v6/add_song");
    }

    private static Mono<SafeHttpClient.Response> ok(String json) {
        return Mono.just(response(json));
    }

    private static SafeHttpClient.Response response(String json) {
        return new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8));
    }

    private static String path(SafeHttpClient.Request request) {
        return URI.create(request.url()).getPath();
    }
}
