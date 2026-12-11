package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.model.CallerContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class QqLibraryReadTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ACCOUNT = "1000000000000000001";
    private static final String OTHER_ACCOUNT = "1000000000000000002";
    private static final String LIKED_MID = "001TestTrack01";
    private static final String NEXT_LIKED_MID = "001TestTrack02";

    @Test
    void likedIdsUseTheSongMidAndPageByUpstreamRows() {
        List<Integer> offsets = new ArrayList<>();
        var provider = provider(request -> {
            JsonNode payload = json(request.body());
            assertThat(payload.path("comm").path("qq").textValue()).isEqualTo(ACCOUNT);
            JsonNode rpc = payload.path("req_0");
            assertThat(rpc.path("module").asText()).isEqualTo("music.srfDissInfo.DissInfo");
            assertThat(rpc.path("method").asText()).isEqualTo("CgiGetDiss");
            JsonNode param = rpc.path("param");
            assertThat(param.path("disstid").intValue()).isZero();
            assertThat(param.path("dirid").intValue()).isEqualTo(201);
            assertThat(param.path("enc_host_uin").textValue()).isEqualTo("fixture-encoded-account");
            assertThat(param.path("song_num").intValue()).isEqualTo(100);
            int offset = param.path("song_begin").intValue();
            offsets.add(offset);
            return offset == 0 ? rpc("""
                {"songlist":[{"mid":"%s","id":123,"file":{"media_mid":"001MediaTest01"}},{"id":456}],
                 "hasmore":0,"total_song_num":3}
                """.formatted(LIKED_MID)) : rpc("""
                {"songlist":[{"songmid":"%s","songid":789}],"hasmore":0,"total_song_num":3}
                """.formatted(NEXT_LIKED_MID));
        });

        assertThat(provider.getLikedTrackIds(bound(ACCOUNT, true)).block())
            .containsExactlyInAnyOrder(LIKED_MID, NEXT_LIKED_MID);
        assertThat(offsets).containsExactly(0, 2);
    }

    @Test
    void existingBindingRecoversItsOwnEncryptedUinViaTheProfile() {
        List<String> operations = new ArrayList<>();
        var provider = provider(request -> {
            assertThat(request.headers().get("Cookie").getFirst().startsWith("uin=" + ACCOUNT + ";")).isTrue();
            if (request.method().equals("GET")) {
                operations.add("profile");
                assertThat(request.url()).contains("userid=" + ACCOUNT);
                return reply("""
                    {"code":0,"subcode":0,"data":{"creator":{"encrypt_uin":"fixture-profile-euin","ishost":1}}}
                    """);
            }
            operations.add("likes");
            JsonNode param = json(request.body()).path("req_0").path("param");
            assertThat(param.path("enc_host_uin").textValue()).isEqualTo("fixture-profile-euin");
            return rpc("""
                {"songlist":[],"total_song_num":0,"hasmore":0}
                """);
        });

        assertThat(provider.getLikedTrackIds(bound(ACCOUNT, false)).block()).isEmpty();
        assertThat(operations).containsExactly("profile", "likes");
    }

    @Test
    void authFailureOnLaterLikedPageFailsTheWholeRead() {
        var provider = provider(request -> json(request.body()).path("req_0").path("param").path("song_begin").intValue() == 0
            ? rpc("""
                {"songlist":[{"mid":"%s"}],"hasmore":1}
                """.formatted(LIKED_MID))
            : reply("""
                {"code":0,"req_0":{"code":104401,"data":{"songlist":[]}}}
                """));

        assertThatThrownBy(() -> provider.getLikedTrackIds(bound(ACCOUNT, true)).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
    }

    @Test
    void successfulLikeEnvelopeWithoutTheSongListIsAnError() {
        var provider = provider(request -> rpc("""
            {"total_song_num":0,"hasmore":0}
            """));

        assertThatThrownBy(() -> provider.getLikedTrackIds(bound(ACCOUNT, true)).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void missingLikedResponseCannotClearTheLibrary() {
        var provider = provider(request -> Mono.empty());

        assertThatThrownBy(() -> provider.getLikedTrackIds(bound(ACCOUNT, true)).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void savedAlbumsContinueThroughAFilteredPageAndUseTheBoundAccountAndCoverProxy() {
        List<String> requests = new ArrayList<>();
        var provider = provider(request -> {
            String account = request.url().contains("userid=" + ACCOUNT + "&") ? ACCOUNT : OTHER_ACCOUNT;
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.url()).startsWith("https://c.y.qq.com/fav/fcgi-bin/fcg_get_profile_order_asset.fcg?")
                .contains("userid=" + account + "&", "reqtype=2");
            assertThat(request.headers().get("Cookie").getFirst().startsWith("uin=" + account + ";")).isTrue();
            if (account.equals(ACCOUNT)) {
                assertThat(request.url()).contains("sin=4&ein=5");
                requests.add("first");
                return reply("""
                    {"code":0,"subcode":0,"data":{"albumlist":[
                      {"type":"playlist","mid":"001TestList001"},{"albumid":892,"albumname":"Missing MID"}],
                     "has_more":1}}
                    """);
            }
            assertThat(request.url()).contains("sin=6&ein=7");
            requests.add("second");
            return reply("""
                {"code":0,"subcode":0,"data":{"albumlist":[{"albummid":"001TestAlbum01","albumname":"Record",
                  "pic":"//y.gtimg.cn/music/photo_new/fixture.jpg","ordertime":1738368000}],
                  "has_more":0,"totalalbum":7}}
                """);
        });

        var filtered = provider.getSavedAlbumPage(bound(ACCOUNT, true), 4, 2).block();
        assertThat(filtered.items()).isEmpty();
        assertThat(filtered.hasMore()).isTrue();
        assertThat(filtered.nextOffset()).isEqualTo(6);
        assertThat(filtered.total()).isEqualTo(-1);

        var page = provider.getSavedAlbumPage(bound(OTHER_ACCOUNT, true), filtered.nextOffset(), 2).block();
        assertThat(page.hasMore()).isFalse();
        assertThat(page.nextOffset()).isEqualTo(7);
        assertThat(page.total()).isEqualTo(7);
        assertThat(page.items()).singleElement().satisfies(album -> {
            assertThat(album.ref().kind()).isEqualTo(ResourceKind.ALBUM);
            assertThat(album.ref().itemId()).isEqualTo("001TestAlbum01");
            assertThat(album.title()).isEqualTo("Record");
            assertThat(album.publishTimeMs()).isNull();
            assertThat(provider.buildMediaRequest(CallerContext.guest(Map.of()), album.coverProxyRef(), null, null, null)
                .block().url()).isEqualTo("https://y.gtimg.cn/music/photo_new/fixture.jpg");
        });
        assertThat(requests).containsExactly("first", "second");
    }

    @Test
    void emptySavedAlbumResponseMayOmitTheListAndCount() {
        var provider = provider(request -> reply("""
            {"code":0,"subcode":0,"data":{"has_more":0}}
            """));

        var page = provider.getSavedAlbumPage(bound(ACCOUNT, true), 0, 20).block();
        assertThat(page.items()).isEmpty();
        assertThat(page.total()).isEqualTo(-1);
        assertThat(page.nextOffset()).isZero();
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    void savedAlbumsRejectGuestAndDoNotInterpretLoginRefusalAsAnEmptyPage() {
        var provider = provider(request -> {
            assertThat(request.headers().get("Cookie").getFirst().startsWith("uin=" + ACCOUNT + ";")).isTrue();
            return reply("""
                {"code":4000,"data":{"albumlist":[]}}
                """);
        });

        assertThatThrownBy(() -> provider.getSavedAlbumPage(CallerContext.guest(Map.of()), 0, 20).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.AUTH_REQUIRED));
        assertThatThrownBy(() -> provider.getSavedAlbumPage(bound(ACCOUNT, true), 0, 20).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
    }

    private static CallerContext bound(String account, boolean hasEncryptedUin) {
        Map<String, String> fields = hasEncryptedUin
            ? Map.of("uin", account, "musickey", "fixture-key", "encryptUin", "fixture-encoded-account")
            : Map.of("uin", account, "musickey", "fixture-key");
        return CallerContext.user("fixture-user", "fixture-binding", null, null, null, fields, Map.of());
    }

    private static QqProvider provider(SafeHttpClient upstream) {
        return new QqProvider(upstream, Instant::now, null);
    }

    private static Mono<SafeHttpClient.Response> rpc(String data) {
        return reply("""
            {"code":0,"req_0":{"code":0,"data":%s}}
            """.formatted(data));
    }

    private static Mono<SafeHttpClient.Response> reply(String body) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private static JsonNode json(byte[] bytes) {
        try {
            return JSON.readTree(bytes);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
