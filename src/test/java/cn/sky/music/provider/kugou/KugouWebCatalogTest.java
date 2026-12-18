package cn.sky.music.provider.kugou;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.Track;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;

class KugouWebCatalogTest {

    private static final String HASH = "ABCDEF0123456789ABCDEF0123456789";
    private static final String ALIAS = "000000000000000000000000000000A1";
    private static final String OTHER_HASH = "000000000000000000000000000000B2";
    private static final String MISSING_HASH = "000000000000000000000000000000C3";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext GUEST = CallerContext.guest(Map.of("mid", "fixture-mid"));

    @Test
    void artistTracksReadTheRequestedPageFromTheDirectOpenApiHost() {
        var provider = new KugouProvider(req -> Mono.fromCallable(() -> {
            assertThat(URI.create(req.url()).getHost()).isEqualTo("openapi.kugou.com");
            assertThat(path(req)).isEqualTo("/kmr/v1/audio_group/author");
            assertThat(req.headers()).containsEntry("kg-tid", List.of("220"));
            var body = JSON.readTree(req.body());
            assertThat(body.path("author_id").asLong()).isEqualTo(420);
            assertThat(body.path("page").asInt()).isEqualTo(2);
            assertThat(body.path("mid").asText()).isEqualTo("fixture-mid");
            assertThat(body.path("key").asText()).matches("[0-9a-f]{32}");
            return response("""
                {"status":1,"error_code":0,"total":8,"data":[
                  {"hash":"%s","audio_name":"曲目","author_name":"歌手","album_name":"专辑",
                   "album_id":75,"timelength_128":183420}]}
                """.formatted(HASH));
        }), () -> Instant.ofEpochSecond(1_700_000_000));

        var page = provider.getArtistTracks(GUEST, "420", 3, 3).block();
        assertThat(page.nextOffset()).isEqualTo(6);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.items()).singleElement().satisfies(track -> {
            assertThat(track.ref().itemId()).isEqualTo(HASH);
            assertThat(track.durationMs()).isEqualTo(183420);
            assertThat(track.album().title()).isEqualTo("专辑");
        });
    }

    @Test
    void artistAlbumsAdvanceWhenAFilteredPageHasNoUsableAlbumId() {
        var provider = new KugouProvider(req -> Mono.fromCallable(() -> {
            assertThat(path(req)).isEqualTo("/kmr/v1/author/albums");
            assertThat(req.headers()).containsEntry("kg-tid", List.of("36"));
            var body = JSON.readTree(req.body());
            assertThat(body.path("sort").asInt()).isEqualTo(1);
            if (body.path("page").asInt() == 1) {
                return response("{\"status\":1,\"total\":2,\"data\":[{\"album_name\":\"missing id\"}]}");
            }
            return response("""
                {"status":1,"total":2,"data":[
                  {"album_id":75,"album_name":"专辑","publish_date":"2025-01-03","publish_company":"厂牌"}]}
                """);
        }), Instant::now);

        var first = provider.getArtistAlbums(GUEST, "420", 0, 1).block();
        assertThat(first.items()).isEmpty();
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(1);

        var second = provider.getArtistAlbums(GUEST, "420", first.nextOffset(), 1).block();
        assertThat(second.hasMore()).isFalse();
        assertThat(second.items()).singleElement().satisfies(album -> {
            assertThat(album.ref().itemId()).isEqualTo("75");
            assertThat(album.publishTimeMs()).isEqualTo(Instant.parse("2025-01-02T16:00:00Z").toEpochMilli());
            assertThat(album.metadata().publisher()).isEqualTo("厂牌");
        });
    }

    @Test
    void albumDetailUsesMetadataAndItsTracksUseTheirIndependentPage() {
        var provider = new KugouProvider(req -> Mono.fromCallable(() -> {
            var body = JSON.readTree(req.body());
            if (path(req).equals("/kmr/v2/albums")) {
                assertThat(body.path("data").path(0).path("album_id").asLong()).isEqualTo(75);
                return response("""
                    {"status":1,"data":[{"album_id":75,"album_name":"专辑","intro":"简介",
                      "authors":[{"base":{"author_id":420,"author_name":"歌手"}}]}]}
                    """);
            }
            assertThat(path(req)).isEqualTo("/v1/album_audio/lite");
            assertThat(body.path("pagesize").asInt()).isEqualTo(30);
            int page = body.path("page").asInt();
            return response("""
                {"status":1,"data":{"total":31,"songs":[
                  {"base":{"audio_name":"曲目 %d","album_id":75,"album_name":"专辑"},
                   "audio_info":{"hash_128":"%s","duration_128":222777}}]}}
                """.formatted(page, HASH));
        }), Instant::now);

        var detail = provider.getAlbum(GUEST, "75").block();
        assertThat(detail.summary().title()).isEqualTo("专辑");
        assertThat(detail.description()).isEqualTo("简介");
        assertThat(detail.artists()).singleElement().satisfies(artist -> assertThat(artist.ref().itemId()).isEqualTo("420"));
        assertThat(detail.tracks()).singleElement().satisfies(track -> assertThat(track.title()).isEqualTo("曲目 1"));
        var second = provider.getAlbumTracks(GUEST, "75", 30, 50).block();
        assertThat(second.items()).singleElement().satisfies(track -> assertThat(track.title()).isEqualTo("曲目 2"));
        assertThat(second.nextOffset()).isEqualTo(31);
        assertThat(second.hasMore()).isFalse();
    }

    @Test
    void rejectedArtistPageIsNotReportedAsAnEmptyPage() {
        var provider = new KugouProvider(req -> Mono.just(response(
            "{\"status\":0,\"error_code\":34201,\"data\":[]}")), Instant::now);

        assertThatThrownBy(() -> provider.getArtistTracks(GUEST, "420", 0, 5).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void doesNotReturnAnUnrequestedSongFromTheSingleTrackEndpoint() {
        var provider = new KugouProvider(req -> Mono.just(response("""
            {"status":1,"data":{"hash":"%s","FileName":"Other song","unrelated_hash":"%s"}}
            """.formatted(OTHER_HASH, HASH))), Instant::now);

        assertThat(provider.getTracks(GUEST, List.of(HASH)).block()).isEmpty();
        assertThat(provider.getTrackDetails(GUEST, List.of(HASH)).block()).containsExactly((Track) null);
    }

    @Test
    void resolvesUpstreamQualityHashesAndKeepsBatchSlotsInRequestOrder() {
        var provider = new KugouProvider(req -> {
            assertThat(path(req)).isEqualTo("/v1/audio/audio");
            return Mono.just(response("""
                {"status":1,"data":[{"hash":"%s","hash_128":"%s","hash_320":"%s",
                    "songname":"Displayed title","OriSongName":"Catalog alias"},
                    {},[{"FileHash":"%s","FileName":"Other song"}]]}
                """.formatted(HASH, HASH, ALIAS, OTHER_HASH)));
        }, Instant::now);
        String lowerAlias = ALIAS.toLowerCase(Locale.ROOT);

        assertThat(provider.getTracks(GUEST, List.of(lowerAlias)).block()).singleElement()
            .satisfies(track -> assertThat(track.ref().itemId()).isEqualTo(HASH));
        assertThat(provider.getTrackDetails(GUEST, List.of(OTHER_HASH, MISSING_HASH, lowerAlias, HASH, ALIAS)).block())
            .extracting(track -> track == null ? null : track.ref().itemId())
            .containsExactly(OTHER_HASH, null, HASH, HASH, HASH);
        assertThat(provider.getLyricSearchAlias(GUEST, ALIAS).block().title()).isEqualTo("Catalog alias");
    }

    @ParameterizedTest
    @CsvSource({"403, FORBIDDEN", "429, RATE_LIMITED", "200, PROTOCOL_ERROR"})
    void trackDetailFailureIsConsistentAcrossSingleAndBatch(int status, MusicErrorCode expected) {
        var provider = new KugouProvider(req -> Mono.just(new SafeHttpClient.Response(status, Map.of(),
            "{\"status\":0,\"error_code\":34201,\"data\":[]}".getBytes(StandardCharsets.UTF_8))), Instant::now);

        assertThatThrownBy(() -> provider.getTracks(GUEST, List.of(HASH)).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected));
        assertThatThrownBy(() -> provider.getTrackDetails(GUEST, List.of(HASH, OTHER_HASH)).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected));
    }

    @Test
    void catalogEnrichmentIgnoresMetadataForAnotherHash() {
        var provider = new KugouProvider(req -> Mono.just(response(switch (path(req)) {
            case "/v1/audio/audio" -> """
                {"status":1,"data":[[{"hash":"%s","songname":"曲目","album_audio_id":81}]]}
                """.formatted(HASH);
            case "/kmr/v2/audio" -> """
                {"status":1,"data":[{"audio_info":{"hash_128":"000000000000000000000000000000FA"},
                  "album_info":{"album_id":75,"album_name":"其他专辑"},
                  "authors":[{"base":{"author_id":420,"author_name":"其他歌手"}}]}]}
                """;
            default -> throw new AssertionError(path(req));
        })), Instant::now);

        var song = provider.resolveTrackCatalogRefs(GUEST, HASH).block();
        assertThat(song.title()).isEqualTo("曲目");
        assertThat(song.album()).isNull();
        assertThat(song.artists()).isEmpty();
    }

    @Test
    void searchThatSuccessfullyFallsBackToPublicResultsContinuesWithTheSameScope() {
        var account = CallerContext.user("owner", "binding", null, null, null,
            Map.of("userid", "101", "token", "fixture-token"), Map.of("mid", "fixture-mid"));
        var provider = new KugouProvider(req -> {
            assertThat(path(req)).isEqualTo("/v3/search/song");
            if (req.url().contains("token=")) {
                assertThat(req.url()).contains("page=1", "userid=101");
                return Mono.just(response("{\"status\":1,\"data\":{\"total\":0,\"lists\":[]}}"));
            }
            assertThat(req.url()).doesNotContain("userid=", "fixture-mid");
            String title = req.url().contains("page=2") ? "第二页" : "第一页";
            return Mono.just(response("""
                {"status":1,"data":{"total":2,"lists":[{"FileHash":"%s","SongName":"%s"}]}}
                """.formatted(HASH, title)));
        }, Instant::now);

        var first = provider.search(account, "fixture", SearchScope.TRACK, 0, 1).block().tracks();
        assertThat(first.items().getFirst().title()).isEqualTo("第一页");
        assertThat(first.hasMore()).isTrue();
        var second = provider.search(account, "fixture", SearchScope.TRACK, first.nextOffset(), 1).block().tracks();
        assertThat(second.items().getFirst().title()).isEqualTo("第二页");
        assertThat(second.hasMore()).isFalse();
    }

    @Test
    void chorusUsesTheSharedMillisecondContract() {
        var provider = new KugouProvider(req -> {
            assertThat(URI.create(req.url()).getHost()).isEqualTo("expendablekmrcdn.kugou.com");
            assertThat(path(req)).isEqualTo("/v1/audio_climax/audio");
            assertThat(URI.create(req.url()).getQuery()).contains("\"hash\":\"" + HASH + "\"");
            return Mono.just(response("""
                {"status":1,"data":[{"start_time":61200,"end_time":89100},{"start_time":90,"end_time":20}]}
                """));
        }, Instant::now);

        assertThat(provider.getChorusRanges(GUEST, HASH).block()).singleElement().satisfies(range -> {
            assertThat(range.startTime()).isEqualTo(61200);
            assertThat(range.endTime()).isEqualTo(89100);
        });
    }

    @Test
    void searchTrackMapsPascalCaseSingersAndOmitsZeroArtistRefs() {
        var provider = new KugouProvider(req -> {
            assertThat(path(req)).isEqualTo("/v3/search/song");
            return Mono.just(response("""
                {"status":1,"data":{"total":3,"lists":[
                  {"FileHash":"%s","SongName":"稻香","Singers":[{"id":3520,"name":"周杰伦"},{"id":99,"name":"合作歌手"}]},
                  {"FileHash":"%s","SongName":"无ID回退","SingerName":"无ID歌手"},
                  {"FileHash":"11111111111111111111111111111111","SongName":"零ID歌手歌","Singers":[{"id":0,"name":"零ID歌手"}]}
                ]}}
                """.formatted(HASH, OTHER_HASH)));
        }, Instant::now);

        var tracks = provider.search(GUEST, "稻香", SearchScope.TRACK, 0, 10).block().tracks().items();
        assertThat(tracks).hasSize(3);
        assertThat(tracks.get(0).artists()).extracting(a -> a.name(), a -> a.ref() == null ? null : a.ref().itemId())
            .containsExactly(org.assertj.core.groups.Tuple.tuple("周杰伦", "3520"),
                org.assertj.core.groups.Tuple.tuple("合作歌手", "99"));
        assertThat(tracks.get(1).artists()).singleElement().satisfies(artist -> {
            assertThat(artist.name()).isEqualTo("无ID歌手");
            assertThat(artist.ref()).isNull();
        });
        assertThat(tracks.get(2).artists()).singleElement().satisfies(artist -> {
            assertThat(artist.name()).isEqualTo("零ID歌手");
            assertThat(artist.ref()).isNull();
        });
    }

    private static SafeHttpClient.Response response(String json) {
        return new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8));
    }

    private static String path(SafeHttpClient.Request request) {
        return URI.create(request.url()).getPath();
    }
}
