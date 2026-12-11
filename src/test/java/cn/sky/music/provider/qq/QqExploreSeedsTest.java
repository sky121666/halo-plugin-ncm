package cn.sky.music.provider.qq;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class QqExploreSeedsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String UIN = "238764321";
    private static final CallerContext ALICE = CallerContext.user("alice", "alice-bind", null, null, null,
        Map.of("uin", UIN, "musickey", "fixture"), Map.of());
    private static final CallerContext BOB = CallerContext.user("bob", "bob-bind", null, null, null,
        Map.of("uin", "238764322", "musickey", "fixture-b"), Map.of());
    private static final CallerContext GUEST = CallerContext.guest(Map.of());

    @Test
    void qqResolvesListenedMidsPubliclyAndUsesNumericSeedsWithTheBoundSession() {
        var fixture = new Fixture();
        var a = fixture.provider.startExploreFeed(ALICE, List.of(ref("qq", ResourceKind.TRACK, "QqFixture101"),
            ref("netease", ResourceKind.TRACK, "50"), ref("qq", ResourceKind.CLOUD_TRACK, "QqCloud101"))).block();
        var b = fixture.provider.startExploreFeed(ALICE, List.of(ref("qq", ResourceKind.TRACK, "QqFixture202"))).block();
        assertThat(a.sections()).extracting(ExploreSection::title).containsExactly("雷达推荐");
        assertThat(fixture.similarRequests).isEmpty();
        String earlyShelf = a.sections().getFirst().moreCursor();
        invalid(() -> fixture.provider.getExploreSectionItems(ALICE, a.nextCursor()).block());
        invalid(() -> fixture.provider.getExploreFeed(ALICE, earlyShelf).block());
        invalid(() -> fixture.provider.getExploreFeed(BOB, a.nextCursor()).block());
        invalid(() -> fixture.provider.getExploreSectionItems(GUEST, earlyShelf).block());

        var pageA = fixture.provider.getExploreFeed(ALICE, a.nextCursor()).block();
        var pageB = fixture.provider.getExploreFeed(ALICE, b.nextCursor()).block();
        var similarA = pageA.sections().getFirst();
        var similarB = pageB.sections().getFirst();
        assertThat(similarA.title()).isEqualTo("相似歌曲 · 歌曲101");
        assertThat(similarB.title()).isEqualTo("相似歌曲 · 歌曲202");
        assertThat(similarA.changesWithRead()).isTrue();
        assertThat(similarA.items()).hasSize(10).allSatisfy(item -> assertThat(item.song().ref().itemId()).startsWith("QqFixture1"));
        assertThat(similarB.items()).hasSize(10).allSatisfy(item -> assertThat(item.song().ref().itemId()).startsWith("QqFixture2"));
        assertThat(fixture.provider.getExploreSectionItems(ALICE, similarA.moreCursor()).block().items())
            .extracting(item -> item.song().ref().itemId()).containsExactly("QqFixture112", "QqFixture113");
        assertThat(fixture.provider.getExploreSectionItems(ALICE, earlyShelf).block().items())
            .singleElement().satisfies(item -> assertThat(item.song().ref().itemId()).isEqualTo("QqFixture702"));

        var guest = fixture.provider.startExploreFeed(GUEST, List.of(ref("qq", ResourceKind.TRACK, "QqFixture101"))).block();
        assertThat(fixture.provider.getExploreFeed(GUEST, guest.nextCursor()).block().sections()).isEmpty();
        assertThat(fixture.catalogRequests).containsExactly("QqFixture101", "QqFixture202");
        assertThat(fixture.similarRequests).containsExactly(101, 202);

        fixture.now.updateAndGet(now -> now.plusSeconds(1201));
        invalid(() -> fixture.provider.getExploreFeed(ALICE, b.nextCursor()).block());
        invalid(() -> fixture.provider.getExploreSectionItems(ALICE, similarA.moreCursor()).block());
        fixture.provider.shutdown();
    }

    private static void invalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable read) {
        assertThatThrownBy(read).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));
    }

    private static ResourceRef ref(String provider, ResourceKind kind, String id) {
        return new ResourceRef(provider, null, kind, id);
    }

    private static final class Fixture {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-10T00:00:00Z"));
        final List<String> catalogRequests = new ArrayList<>();
        final List<Integer> similarRequests = new ArrayList<>();
        final QqProvider provider = new QqProvider(this::execute, now::get);

        Mono<SafeHttpClient.Response> execute(SafeHttpClient.Request request) {
            assertThat(request.method()).isEqualTo("POST");
            Map.Entry<String, JsonNode> call = payload(request).properties().stream()
                .filter(entry -> entry.getValue().has("method")).findFirst().orElseThrow();
            JsonNode rpc = call.getValue();
            JsonNode params = rpc.path("param");
            String data = switch (rpc.path("method").asText()) {
                case "GetRadarSong" -> "{\"HasMore\":true,\"VecSongs\":[{\"Track\":" + song(700 + params.path("Page").asInt()) + "}]}";
                case "uniform_get_Dissinfo" -> "{\"songlist\":[]}";
                case "get_recommend_feed" -> "{\"retcode\":0,\"v_shelf\":[]}";
                case "GetRecommendFeed" -> "{\"List\":[]}";
                case "GetAll" -> "{\"group\":[]}";
                case "get_new_song_info" -> "{\"songlist\":[]}";
                case "get_new_album_info" -> "{\"albums\":[],\"total\":0}";
                case "get_hot_category" -> "{\"category\":[]}";
                case "get_song_detail_yqq" -> {
                    assertThat(request.headers()).doesNotContainKey("Cookie");
                    String mid = params.path("song_mid").asText();
                    assertThat(mid).isIn("QqFixture101", "QqFixture202");
                    catalogRequests.add(mid);
                    yield "{\"track_info\":" + song(mid.endsWith("101") ? 101 : 202) + "}";
                }
                case "GetSimilarSongs" -> {
                    assertThat(request.headers().get("Cookie").getFirst()).contains("uin=" + UIN + ";");
                    assertThat(rpc.path("module").asText()).isEqualTo("music.recommend.TrackRelationServer");
                    assertThat(params.path("songid").isIntegralNumber()).isTrue();
                    int seed = params.path("songid").intValue();
                    assertThat(seed).isIn(101, 202);
                    similarRequests.add(seed);
                    String rows = IntStream.rangeClosed(seed, seed + 12).mapToObj(id -> "{\"track\":" + song(id) + "}")
                        .collect(Collectors.joining(","));
                    yield "{\"vecSongNew\":[{\"songs\":[" + rows + "]}]}";
                }
                default -> throw new AssertionError("Unexpected QQ request " + rpc.path("method").asText());
            };
            String body = "{\"code\":0,\"" + call.getKey() + "\":{\"code\":0,\"data\":" + data + "}}";
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(UTF_8)));
        }

        private static JsonNode payload(SafeHttpClient.Request request) {
            try {
                return JSON.readTree(request.body());
            } catch (IOException e) {
                throw new AssertionError("Invalid musicu fixture request", e);
            }
        }

        private static String song(int id) {
            return "{\"mid\":\"QqFixture%1$d\",\"id\":%1$d,\"title\":\"歌曲%1$d\"}".formatted(id);
        }
    }
}
