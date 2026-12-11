package cn.sky.music.provider.netease;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLDecoder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class NeteaseExploreSeedsTest {

    private static final String FIXTURE_KEY = "0123456789abcdef";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext GUEST = CallerContext.guest(Map.of());
    private static final CallerContext ALICE = member("alice");
    private static final CallerContext BOB = member("bob");

    @Test
    void publicListenedTracksDriveDistinctSimilarityRequestsAfterEmptyAndRepeatingHomePages() {
        try (var crypto = mockStatic(NeteaseCrypto.class, CALLS_REAL_METHODS)) {
            crypto.when(NeteaseCrypto::randomSecretKey).thenReturn(FIXTURE_KEY);
            var fixture = new Fixture();
            var a = fixture.provider.startExploreFeed(ALICE, List.of(track("101"), track("303"),
                new ResourceRef("netease", null, ResourceKind.CLOUD_TRACK, "909"),
                new ResourceRef("qq", null, ResourceKind.TRACK, "919"))).block();
            var b = fixture.provider.startExploreFeed(BOB, List.of(track("202"))).block();
            assertThat(a.sections()).extracting(ExploreSection::title).containsExactly("首页推荐", "排行榜");
            assertThat(a.sections().getFirst().items()).hasSize(12);
            String shelf = a.sections().getFirst().moreCursor();
            invalid(() -> fixture.provider.getExploreSectionItems(ALICE, a.nextCursor()).block());
            invalid(() -> fixture.provider.getExploreFeed(ALICE, shelf).block());
            invalid(() -> fixture.provider.getExploreFeed(BOB, a.nextCursor()).block());
            invalid(() -> fixture.provider.getExploreSectionItems(GUEST, shelf).block());
            assertThat(fixture.provider.getExploreSectionItems(ALICE, shelf).block().items())
                .singleElement().satisfies(item -> assertThat(item.song().ref().itemId()).isEqualTo("713"));

            var moreA = fixture.provider.getExploreFeed(ALICE, a.nextCursor()).block();
            var moreB = fixture.provider.getExploreFeed(BOB, b.nextCursor()).block();
            assertThat(moreA.sections()).singleElement().satisfies(section -> {
                assertThat(section.title()).isEqualTo("与「公开曲目101」相似");
                assertThat(section.items()).extracting(item -> item.song().ref().itemId()).containsExactly("111", "112", "113");
            });
            assertThat(moreB.sections()).singleElement().satisfies(section -> {
                assertThat(section.title()).isEqualTo("与「公开曲目202」相似");
                assertThat(section.items()).extracting(item -> item.song().ref().itemId()).containsExactly("212", "213", "214");
            });

            var guest = fixture.provider.startExploreFeed(GUEST, List.of(track("202"))).block();
            assertThat(fixture.provider.getExploreFeed(GUEST, guest.nextCursor()).block().sections())
                .extracting(ExploreSection::title).containsExactly("与「公开曲目202」相似");
            assertThat(fixture.detailBodies).containsExactly("[{\"id\":101},{\"id\":303}]", "[{\"id\":202}]", "[{\"id\":202}]");
            assertThat(fixture.similarRequests).containsExactly("101:alice", "202:bob", "202:guest");
            assertThat(fixture.homeCursors).containsExactly("p1", "p2", "p1", "p2", "p1", "p2");

            fixture.now.updateAndGet(now -> now.plusSeconds(901));
            invalid(() -> fixture.provider.getExploreFeed(ALICE, a.nextCursor()).block());
            invalid(() -> fixture.provider.getExploreSectionItems(ALICE, shelf).block());
        }
    }

    @Test
    void aFailedHomeBranchLeavesChartsAndContinuesToTheListenedSeed() {
        try (var crypto = mockStatic(NeteaseCrypto.class, CALLS_REAL_METHODS)) {
            crypto.when(NeteaseCrypto::randomSecretKey).thenReturn(FIXTURE_KEY);
            var fixture = new Fixture();
            fixture.failHome = true;
            var first = fixture.provider.startExploreFeed(ALICE, List.of(track("202"))).block();
            assertThat(first.sections()).extracting(ExploreSection::title).containsExactly("排行榜");
            assertThat(fixture.provider.getExploreFeed(ALICE, first.nextCursor()).block().sections())
                .extracting(ExploreSection::title).containsExactly("与「公开曲目202」相似");
        }
    }

    private static CallerContext member(String id) {
        return CallerContext.user(id, id + "-binding", null, null, null, Map.of("cookie", "MUSIC_U=" + id), Map.of());
    }

    private static ResourceRef track(String id) {
        return new ResourceRef("netease", null, ResourceKind.TRACK, id);
    }

    private static void invalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable read) {
        assertThatThrownBy(read).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));
    }

    private static final class Fixture {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-10T00:00:00Z"));
        final List<String> detailBodies = new ArrayList<>();
        final List<String> similarRequests = new ArrayList<>();
        final List<String> homeCursors = new ArrayList<>();
        final NeteaseProvider provider = new NeteaseProvider(this::execute, now::get);
        boolean failHome;

        Mono<SafeHttpClient.Response> execute(SafeHttpClient.Request request) {
            assertThat(request.method()).isEqualTo("POST");
            var body = decrypt(request.body());
            String cookie = request.headers().get("Cookie").getFirst();
            String path = URI.create(request.url()).getPath();
            return switch (path) {
                case "/weapi/register/anonimous" -> reply(200, "{\"code\":200,\"musicA\":\"guest-fixture\"}");
                case "/weapi/homepage/block/page" -> home(body);
                case "/weapi/toplist" -> reply(200, "{\"code\":200,\"list\":[{\"id\":55,\"name\":\"榜单\"}]}");
                case "/weapi/v3/discovery/recommend/songs" -> reply(200, "{\"code\":200,\"data\":{\"dailySongs\":[]}}");
                case "/weapi/v1/discovery/recommend/resource" -> reply(200, "{\"code\":200,\"recommend\":[]}");
                case "/weapi/v3/song/detail" -> {
                    assertThat(cookie).contains("MUSIC_A=guest-fixture").doesNotContain("MUSIC_U=");
                    String ids = body.path("c").asText();
                    detailBodies.add(ids);
                    int seed = ids.contains("101") ? 101 : 202;
                    yield reply(200, """
                        {"code":200,"songs":[{"id":%1$d,"name":"公开曲目%1$d","t":0},{"id":303,"name":"云盘","t":2}]}
                        """.formatted(seed));
                }
                case "/weapi/v1/discovery/simiSong" -> {
                    int id = body.path("songid").asInt();
                    assertThat(id).isIn(101, 202);
                    similarRequests.add(id + ":" + (cookie.contains("MUSIC_U=alice") ? "alice" : cookie.contains("MUSIC_U=bob") ? "bob" : "guest"));
                    assertThat(body.path("limit").asInt()).isEqualTo(5);
                    assertThat(body.path("offset").asInt()).isZero();
                    String similar = IntStream.of(id, id + 10, id + 11, id + 12)
                        .mapToObj(track -> "{\"id\":%d,\"name\":\"歌曲%d\"}".formatted(track, track)).collect(Collectors.joining(","));
                    yield reply(200, "{\"code\":200,\"songs\":[" + similar + "]}");
                }
                default -> throw new AssertionError("Unexpected NetEase endpoint " + path);
            };
        }

        private Mono<SafeHttpClient.Response> home(JsonNode body) {
            if (failHome) return reply(503, "{\"code\":503}");
            if (body.path("refresh").asBoolean()) {
                String resources = IntStream.rangeClosed(701, 713).mapToObj(id -> """
                    {"resourceType":"song","resourceId":%1$d,"resourceExtInfo":{"songData":{"id":%1$d,"name":"歌曲%1$d"}}}
                    """.formatted(id)).collect(Collectors.joining(","));
                return reply(200, """
                    {"code":200,"data":{"hasMore":true,"cursor":"p1","blocks":[
                     {"blockCode":"HOMEPAGE_BLOCK_RECOMMENDED","uiElement":{"mainTitle":{"title":"首页推荐"}},
                      "creatives":[{"resources":[%s]}]}]}}
                    """.formatted(resources));
            }
            assertThat(body.path("cursor").asText()).isIn("p1", "p2");
            homeCursors.add(body.path("cursor").asText());
            return reply(200, "{\"code\":200,\"data\":{\"hasMore\":true,\"cursor\":\"p2\",\"blocks\":[]}}");
        }
    }

    private static JsonNode decrypt(byte[] body) {
        try {
            String form = new String(body, UTF_8);
            assertThat(form).startsWith("params=").contains("&encSecKey=");
            String encoded = URLDecoder.decode(form.substring(7, form.indexOf('&')), UTF_8);
            return JSON.readTree(decryptLayer(decryptLayer(encoded, FIXTURE_KEY), "0CoJUm6Qyw8W8jud"));
        } catch (Exception e) {
            throw new AssertionError("Invalid WEAPI fixture request", e);
        }
    }

    private static String decryptLayer(String encoded, String key) throws Exception {
        var cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key.getBytes(UTF_8), "AES"),
            new IvParameterSpec("0102030405060708".getBytes(UTF_8)));
        return new String(cipher.doFinal(Base64.getDecoder().decode(encoded)), UTF_8);
    }

    private static Mono<SafeHttpClient.Response> reply(int status, String body) {
        return Mono.just(new SafeHttpClient.Response(status, Map.of(), body.getBytes(UTF_8)));
    }
}
