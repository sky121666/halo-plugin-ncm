package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.model.CallerContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class NeteaseUserPlaylistPaginationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext USER = CallerContext.user(
        "tester", "fixture", null, null, null, Map.of("cookie", "MUSIC_U=fixture"), Map.of());

    @Test
    void oversizedUpstreamListIsSplitWithoutSkippingOrRepeatingPlaylists() {
        var provider = fixture(offset -> switch (offset) {
            case 0 -> """
                {"code":200,"more":false,"count":4,"playlist":[{"id":101},{"id":102},{"id":103},{"id":104}]}
                """;
            case 2 -> """
                {"code":200,"more":false,"playlist":[{"id":102}]}
                """;
            case 4 -> """
                {"code":200,"more":false,"playlist":[]}
                """;
            default -> throw new AssertionError("Unexpected upstream offset " + offset);
        });

        var first = provider.getUserPlaylistPage(USER, 0, 2).block();
        assertThat(first.items()).extracting(row -> row.ref().itemId()).containsExactly("101", "102");
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(2);

        var second = provider.getUserPlaylistPage(USER, first.nextOffset(), 2).block();
        assertThat(second.items()).extracting(row -> row.ref().itemId()).containsExactly("103", "104");
        assertThat(second.hasMore()).isFalse();
        assertThat(second.nextOffset()).isEqualTo(4);
        var end = provider.getUserPlaylistPage(USER, second.nextOffset(), 2).block();
        assertThat(end.items()).isEmpty();
        assertThat(end.hasMore()).isFalse();
        assertThat(end.nextOffset()).isEqualTo(4);
    }

    @Test
    void filteredEmptyWindowStillAdvancesToVisiblePlaylists() {
        var provider = fixture(offset -> """
            {"code":200,"more":false,"playlist":[null,{"id":101,"privacy":10,"userId":18},
                {"id":102,"privacy":10,"userId":17},{"id":103,"privacy":10,"userId":18,"sharedUsers":[17]}]}
            """);

        var first = provider.getUserPlaylistPage(USER, 0, 2).block();
        assertThat(first.items()).isEmpty();
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(2);

        var second = provider.getUserPlaylistPage(USER, first.nextOffset(), 2).block();
        assertThat(second.items()).extracting(row -> row.ref().itemId()).containsExactly("102", "103");
        assertThat(second.hasMore()).isFalse();
        assertThat(second.nextOffset()).isEqualTo(4);
        assertThat(provider.getUserPlaylists(USER).block()).isEqualTo(second.items());
    }

    @Test
    void paginationAndLegacyListContinueFromTheRawEndOfAShortUpstreamBatch() {
        var provider = fixture(offset -> switch (offset) {
            case 0 -> """
                {"code":200,"more":true,"playlist":[{"id":101},null,{"id":102}]}
                """;
            case 3 -> """
                {"code":200,"more":false,"playlist":[{"id":103},{"id":104}]}
                """;
            default -> throw new AssertionError("Unexpected upstream offset " + offset);
        });

        var first = provider.getUserPlaylistPage(USER, 0, 2).block();
        assertThat(first.items()).extracting(row -> row.ref().itemId()).containsExactly("101");
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(2);

        var second = provider.getUserPlaylistPage(USER, first.nextOffset(), 2).block();
        assertThat(second.items()).extracting(row -> row.ref().itemId()).containsExactly("102", "103");
        assertThat(second.hasMore()).isTrue();
        assertThat(second.nextOffset()).isEqualTo(4);

        var last = provider.getUserPlaylistPage(USER, second.nextOffset(), 2).block();
        assertThat(last.items()).extracting(row -> row.ref().itemId()).containsExactly("104");
        assertThat(last.hasMore()).isFalse();
        assertThat(last.nextOffset()).isEqualTo(5);
        assertThat(provider.getUserPlaylists(USER).block()).extracting(row -> row.ref().itemId())
            .containsExactly("101", "102", "103", "104");
    }

    @Test
    void repeatedUpstreamBatchCannotBeReturnedAsAContinuation() {
        var provider = fixture(offset -> """
            {"code":200,"more":true,"playlist":[{"id":101},{"id":102}]}
            """);

        var first = provider.getUserPlaylistPage(USER, 0, 2).block();
        assertThat(first.hasMore()).isTrue();
        assertThatThrownBy(() -> provider.getUserPlaylistPage(USER, first.nextOffset(), 2).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    private static NeteaseProvider fixture(IntFunction<String> playlists) {
        return new NeteaseProvider(request -> Mono.error(new AssertionError("Unexpected HTTP request")), Instant::now) {
            @Override
            Mono<JsonNode> weapi(CallerContext ctx, String path, Map<String, Object> body, int... additionalCodes) {
                assertThat(ctx).isEqualTo(USER);
                return Mono.fromCallable(() -> JSON.readTree(switch (path) {
                    case "/weapi/w/nuser/account/get" -> """
                        {"code":200,"account":{"id":17},"profile":{"userId":17}}
                        """;
                    case "/weapi/user/playlist" -> {
                        assertThat(body).containsEntry("uid", "17").containsEntry("includeVideo", true);
                        yield playlists.apply((int) body.get("offset"));
                    }
                    default -> throw new AssertionError("Unexpected upstream path " + path);
                }));
            }
        };
    }
}
