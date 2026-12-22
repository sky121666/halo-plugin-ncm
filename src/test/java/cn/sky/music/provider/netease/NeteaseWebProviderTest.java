package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.LikelyCause;
import cn.sky.music.spi.model.MediaModels.PlayFailureReason;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.ChorusRange;
import cn.sky.music.spi.model.MusicModels.DailyStyleSelection;
import cn.sky.music.spi.model.MusicModels.DailyStyleTag;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import cn.sky.music.spi.model.MusicModels.HistoryEntry;
import cn.sky.music.spi.model.MusicModels.ListeningRankRange;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.Track;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class NeteaseWebProviderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext USER = CallerContext.user(
        "tester", "fixture", null, null, null, Map.of("cookie", "MUSIC_U=fixture"), Map.of("deviceId", "device"));
    private static final CallerContext GUEST = CallerContext.guest(Map.of());
    private static final String ACCOUNT = """
        {"code":200,"account":{"id":17,"vipType":11},"profile":{"userId":17,"nickname":"本人"}}
        """;
    private static final String CLOUD_DETAIL = """
        {"code":200,"data":[{"songId":222,"songName":"云盘文件","artist":"上传歌手",
         "simpleSong":{"id":91,"name":"云盘歌曲","t":1,"dt":1234}}]}
        """;
    private static final String CLOUD_AUDIO = """
        {"code":200,"data":[{"id":222,"code":200,"url":"http://m701.music.126.net/clip.flac",
         "br":768000,"level":"lossless","type":"flac"}]}
        """;
    private static final String KEY_URL = "https://interface.music.163.com/api/bsr/sk/get";
    private static final String XEAPI_BASE = "https://interface3.music.163.com/xeapi/";
    private static final String KEY_CIPHERTEXT =
        "KBr9qykYB1T2TdqdzV6l4qSVGh7g8XzbK7EzjYiicwUQOIoCE7+Uhr4i2oxAlA99UwzxQaGkgFXuGEL8EuTlG+2Y"
            + "GElYpPNu5SxLeZYCfyuqB0y5q14414ne1HGHozvdRC023OmmhJW9u2whfrNWVg==";

    @Test
    void anHttp200DoesNotHideUpstreamRejectionOfAnExplicitLike() {
        var fixture = new Fixture(call("/weapi/radio/like", """
            {"code":403,"message":"insufficient permission"}
            """));

        assertError(() -> fixture.provider.setTrackLiked(USER, "42", true).block(), MusicErrorCode.FORBIDDEN);
        fixture.assertExhausted();
    }

    @Test
    void aWriteNeedsAnExplicitSuccessCode() {
        var fixture = new Fixture(call("/weapi/radio/like", "{\"message\":\"Gateway failed\"}"));
        assertError(() -> fixture.provider.setTrackLiked(USER, "42", true).block(), MusicErrorCode.PROTOCOL_ERROR);
        fixture.assertExhausted();
    }

    @Test
    void anHttpRefusalRemainsAnHttpRefusalWhenTheBodyIsNotJson() {
        var provider = new NeteaseProvider(request -> Mono.just(new SafeHttpClient.Response(
            403, Map.of(), "Forbidden".getBytes(StandardCharsets.UTF_8))), Instant::now);
        assertError(() -> provider.getSavedAlbumPage(USER, 0, 25).block(), MusicErrorCode.FORBIDDEN);
    }

    @Test
    void concurrentGuestReadsShareRegistrationAndNeverSendAnAccountCookie() throws Exception {
        var registrations = new AtomicInteger();
        var issued = Sinks.<SafeHttpClient.Response>one();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith("/weapi/register/anonimous")) {
                registrations.incrementAndGet();
                return issued.asMono();
            }
            assertThat(request.headers().get("Cookie").getFirst()).contains("MUSIC_A=guest").doesNotContain("MUSIC_U=");
            String json = request.url().endsWith("/weapi/toplist") ? "{\"code\":200,\"list\":[]}"
                : "{\"code\":200,\"result\":{\"allMatch\":[]}}";
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
        }, Instant::now);

        var requests = Mono.zip(provider.charts(GUEST), provider.suggest(GUEST, "歌曲")).toFuture();
        assertThat(registrations.get()).isEqualTo(1);
        var response = new SafeHttpClient.Response(200,
            Map.of("Set-Cookie", List.of("MUSIC_A=guest; Path=/", "MUSIC_U=unusable; Path=/")),
            "{\"code\":200}".getBytes(StandardCharsets.UTF_8));
        assertThat(issued.tryEmitValue(response)).isEqualTo(Sinks.EmitResult.OK);
        var result = requests.get(2, TimeUnit.SECONDS);
        assertThat(result.getT1()).isEmpty();
        assertThat(result.getT2()).isEmpty();
    }

    @Test
    void anUnboundCallerCannotWriteOrReadPersonalData() {
        var fixture = new Fixture();
        assertError(() -> fixture.provider.setTrackLiked(GUEST, "42", true).block(), MusicErrorCode.AUTH_REQUIRED);
        assertError(() -> fixture.provider.getLikedTrackIds(GUEST).block(), MusicErrorCode.AUTH_REQUIRED);
    }

    @Test
    void playlistTracksRequireAnOwnedPlaylistBeforeSendingAWrite() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/v6/playlist/detail", """
                {"code":200,"playlist":{"id":52,"privacy":0,"creator":{"userId":18}}}
                """));

        assertError(() -> fixture.provider.addTracksToPlaylist(USER, "52", List.of("42")).block(),
            MusicErrorCode.FORBIDDEN);
        fixture.assertExhausted();
    }

    @Test
    void anUpstreamPlaylistWriteRejectionCanBeNestedInItsBody() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/v6/playlist/detail", """
                {"code":200,"playlist":{"id":52,"privacy":0,"creator":{"userId":17}}}
                """),
            call("/weapi/playlist/manipulate/tracks", """
                {"status":200,"body":{"code":409}}
                """));

        assertError(() -> fixture.provider.removeTracksFromPlaylist(USER, "52", List.of("42"), List.of()).block(),
            MusicErrorCode.CONFLICT);
        fixture.assertExhausted();
    }

    @Test
    void aPrivatePlaylistCannotBeReadThroughAnUnrelatedBinding() {
        var fixture = new Fixture(call("/weapi/v6/playlist/detail", """
            {"code":200,"playlist":{"id":52,"name":"私有歌单","privacy":10,"userId":18,"trackIds":[{"id":42}]}}
            """), call("/weapi/w/nuser/account/get", ACCOUNT));

        assertError(() -> fixture.provider.getPlaylist(USER, "52", 0, 10).block(), MusicErrorCode.NOT_FOUND);
        fixture.assertExhausted();
    }

    @Test
    void aPrivatePlaylistCanBeReadByItsUpstreamCollaborator() {
        var fixture = new Fixture(call("/weapi/v6/playlist/detail", """
            {"code":200,"playlist":{"id":52,"name":"协作歌单","privacy":10,"userId":18,
             "sharedUsers":[{"userId":17}],"tracks":[{"id":42,"name":"共享歌曲"}]}}
            """), call("/weapi/w/nuser/account/get", ACCOUNT));

        var playlist = fixture.provider.getPlaylist(USER, "52", 0, 10).block();
        assertThat(playlist.summary().isPrivate()).isTrue();
        assertThat(playlist.summary().ownedByCaller()).isFalse();
        assertThat(playlist.tracks()).extracting(Track::title).containsExactly("共享歌曲");
        fixture.assertExhausted();
    }

    @Test
    void theLegacyListReadsBothOwnAndSubscribedPlaylistsAcrossPages() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[{"id":52,"name":"自己创建","userId":17,"privacy":10},
                    {"id":53,"name":"自己收藏","creator":{"userId":18},"privacy":0}]}
                """),
            call("/weapi/user/playlist", """
                {"code":200,"more":false,"playlist":[{"id":45,"name":"后续收藏","userId":19,"privacy":0}]}
                """));

        var items = fixture.provider.getUserPlaylists(USER).block();
        assertThat(items).extracting(PlaylistSummary::title).containsExactly("自己创建", "自己收藏", "后续收藏");
        assertThat(items).extracting(PlaylistSummary::ownedByCaller).containsExactly(true, false, false);
        fixture.assertExhausted();
    }

    @ParameterizedTest
    @CsvSource({
        "TRACK, 1, songs, songCount, tracks",
        "ALBUM, 10, albums, albumCount, albums",
        "PLAYLIST, 1000, playlists, playlistCount, playlists",
        "ARTIST, 100, artists, artistCount, artists"
    })
    void searchConsumesRawRowsAcrossFilteredPages(
        SearchScope scope, int type, String upstreamField, String countField, String responseField
    ) {
        var fixture = new Fixture(
            searchCall(type, 0, 3, """
                {"%s":6,"%s":[null,0]}
                """.formatted(countField, upstreamField)),
            searchCall(type, 2, 3, """
                {"%s":6,"%s":[{"id":42,"name":"可见结果"},null]}
                """.formatted(countField, upstreamField)),
            searchCall(type, 4, 3, """
                {"%s":6,"%s":[null,{"id":43,"name":"最后一条"}]}
                """.formatted(countField, upstreamField)));

        JsonNode first = searchPage(fixture, scope, 0, 3, responseField);
        assertThat(first.path("items").size()).isZero();
        assertThat(first.path("hasMore").booleanValue()).isTrue();
        assertThat(first.path("nextOffset").asInt(-1)).isEqualTo(2);

        JsonNode second = searchPage(fixture, scope, first.path("nextOffset").intValue(), 3, responseField);
        assertThat(second.path("items").valueStream().map(item -> item.path("ref").path("itemId").asText()))
            .containsExactly("42");
        assertThat(second.path("hasMore").booleanValue()).isTrue();
        assertThat(second.path("nextOffset").asInt(-1)).isEqualTo(4);

        JsonNode last = searchPage(fixture, scope, second.path("nextOffset").intValue(), 3, responseField);
        assertThat(last.path("items").valueStream().map(item -> item.path("ref").path("itemId").asText()))
            .containsExactly("43");
        assertThat(last.path("total").intValue()).isEqualTo(6);
        assertThat(last.path("hasMore").booleanValue()).isFalse();
        assertThat(last.path("nextOffset").asInt(-1)).isEqualTo(6);
        fixture.assertExhausted();
    }

    @Test
    void searchWithUnknownTotalKeepsPagingFullRawPages() {
        var fixture = new Fixture(searchCall(1, 0, 2, """
            {"songs":[null,{"id":42,"name":"第一首"}]}
            """), searchCall(1, 2, 2, """
                {"songs":[{"id":43,"name":"末页曲目"}]}
                """));

        var first = fixture.provider.search(USER, "分页", SearchScope.TRACK, 0, 2).block().tracks();
        assertThat(first.total()).isEqualTo(-1);
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(2);
        var last = fixture.provider.search(USER, "分页", SearchScope.TRACK, first.nextOffset(), 2).block().tracks();
        assertThat(last.total()).isEqualTo(-1);
        assertThat(last.items()).extracting(Track::title).containsExactly("末页曲目");
        assertThat(last.hasMore()).isFalse();
        assertThat(last.nextOffset()).isEqualTo(3);
        fixture.assertExhausted();
    }

    @Test
    void searchStopsWhenUpstreamReturnsZeroRowsWithAnOverreportedTotal() {
        var fixture = new Fixture(searchCall(1, 20, 10, """
            {"songCount":100,"songs":[]}
            """));

        var page = fixture.provider.search(USER, "分页", SearchScope.TRACK, 20, 10).block().tracks();
        assertThat(page.items()).isEmpty();
        assertThat(page.total()).isEqualTo(100);
        assertThat(page.hasMore()).isFalse();
        assertThat(page.nextOffset()).isEqualTo(20);
        fixture.assertExhausted();
    }

    @Test
    void legacyPlaylistListContinuesPastDistinctFilteredPagesAndDeduplicatesVisiblePlaylists() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[{"id":51,"name":"别人的私密歌单","userId":18,"privacy":10}]}
                """),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[{"id":52,"name":"另一张私密歌单","userId":19,"privacy":10}]}
                """),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[{"id":61,"name":"本人私密歌单","userId":17,"privacy":10},
                    {"id":62,"name":"公开收藏","userId":18,"privacy":0}]}
                """),
            call("/weapi/user/playlist", """
                {"code":200,"more":false,"playlist":[{"id":62,"name":"公开收藏","userId":18,"privacy":0},
                    {"id":63,"name":"协作歌单","userId":19,"privacy":10,"sharedUsers":[{"userId":17}]}]}
                """));

        assertThat(fixture.provider.getUserPlaylists(USER).block()).extracting(PlaylistSummary::title)
            .containsExactly("本人私密歌单", "公开收藏", "协作歌单");
        fixture.assertExhausted();
    }

    @Test
    void legacyPlaylistListRejectsRepeatedRawIdsDespiteMetadataChanges() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[{"id":51,"name":"别人的私密歌单","userId":18,"privacy":10}]}
                """),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[{"id":51,"name":"改名后的歌单","userId":18,"privacy":10}]}
                """));

        assertError(() -> fixture.provider.getUserPlaylists(USER).block(), MusicErrorCode.PROTOCOL_ERROR);
        fixture.assertExhausted();
    }

    @Test
    void legacyPlaylistListRejectsAnUpstreamContinuationWithoutRawRows() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[]}
                """));

        assertError(() -> fixture.provider.getUserPlaylists(USER).block(), MusicErrorCode.PROTOCOL_ERROR);
        fixture.assertExhausted();
    }

    @Test
    void personalPlaylistPageAcceptsAnExplicitlyEmptyLastPage() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/user/playlist", """
                {"code":200,"more":false,"playlist":[]}
                """));

        var page = fixture.provider.getUserPlaylistPage(USER, 20, 3).block();
        assertThat(page.items()).isEmpty();
        assertThat(page.hasMore()).isFalse();
        assertThat(page.nextOffset()).isEqualTo(20);
        assertThat(page.total()).isEqualTo(-1);
        fixture.assertExhausted();
    }

    @Test
    void bothPersonalPlaylistReadsRequireTheBoundUser() {
        var fixture = new Fixture();

        assertError(() -> fixture.provider.getUserPlaylists(GUEST).block(), MusicErrorCode.AUTH_REQUIRED);
        assertError(() -> fixture.provider.getUserPlaylistPage(GUEST, 0, 10).block(), MusicErrorCode.AUTH_REQUIRED);
    }

    @Test
    void batchTrackDetailKeepsRequestOrderWhenUpstreamOmitsTracks() {
        var fixture = new Fixture(call("/weapi/v3/song/detail", """
            {"code":200,"songs":[{"id":303,"name":"第三首"},{"id":101,"name":"第一首"},
                {"id":404,"name":"未请求"}],"privileges":[]}
            """));

        var items = fixture.provider.getTracks(USER, List.of("101", "202", "303")).block();
        assertThat(items).extracting(track -> track.ref().itemId()).containsExactly("101", "303");
        fixture.assertExhausted();
    }

    @Test
    void recentTracksReadSongRecordsInUpstreamOrder() {
        var fixture = new Fixture(call("/weapi/play-record/song/list", """
            {"code":200,"data":{"list":[
                {"resourceId":"102","data":{"id":102,"name":"最近播放","dt":1000}},
                {"resourceId":"101","data":{"id":101,"name":"之前播放","dt":2000}}]}}
            """));

        var items = fixture.provider.getRecentTracks(USER, 2).block();
        assertThat(items).extracting(Track::ref).extracting(ResourceRef::itemId).containsExactly("102", "101");
        fixture.assertExhausted();
    }

    @Test
    void playlistPageUsesRawRowsAndMarksOnlyTheCallersOwnFavorites() {
        String precedingRows = IntStream.range(100, 120).mapToObj(id -> "{\"id\":" + id + "}")
            .collect(Collectors.joining(","));
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/user/playlist", """
                {"code":200,"more":true,"playlist":[%s,{},
                    {"id":52,"name":"本人喜欢","userId":17,"privacy":10,"specialType":5},
                    {"id":53,"name":"别人的喜欢","userId":18,"privacy":0,"specialType":5}]}
                """.formatted(precedingRows)));

        var page = fixture.provider.getUserPlaylistPage(USER, 20, 3).block();
        assertThat(page.nextOffset()).isEqualTo(23);
        assertThat(page.total()).isEqualTo(-1);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.items().stream().map(playlist -> playlist.metadata().liked())).containsExactly(true, null);
        fixture.assertExhausted();
    }

    @Test
    void artistSongsAdvanceByRowsAndRetainTheArtistsWholeSongCount() {
        var fixture = new Fixture(call("https://interfacepc.music.163.com/eapi/v1/artist/songs", """
            {"code":200,"more":true,"total":42,"songs":[{},{"id":10,"name":"歌手热门曲目","dt":13511}]}
            """));

        var page = fixture.provider.getArtistTracks(USER, "73", 8, 2).block();
        assertThat(page.total()).isEqualTo(42);
        assertThat(page.nextOffset()).isEqualTo(10);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.items()).extracting(Track::title).containsExactly("歌手热门曲目");
        fixture.assertExhausted();
    }

    @Test
    void artistAlbumsHonorUpstreamMoreAndRetainPublishingMetadata() {
        var fixture = new Fixture(call("/weapi/artist/albums/73", """
            {"code":200,"more":false,"hotAlbums":[{"id":81,"name":"专辑","company":"发行公司","publishTime":1420190000000}]}
            """));

        var page = fixture.provider.getArtistAlbums(USER, "73", 9, 1).block();
        assertThat(page.hasMore()).isFalse();
        assertThat(page.items()).extracting(AlbumSummary::title).containsExactly("专辑");
        assertThat(page.items().getFirst().metadata().publisher()).isEqualTo("发行公司");
        fixture.assertExhausted();
    }

    @Test
    void artistDetailKeepsDescriptionsAndRecentCatalogCountsAlongsidePopularTracks() {
        var fixture = new Fixture(call("https://interfacepc.music.163.com/eapi/artist/head/info/get", """
            {"code":200,"data":{"artist":{"id":73,"name":"音乐人","musicSize":55,
             "albumSize":11,"briefDesc":"个人简介","transNames":["Artist"]}}}
            """), call("https://interfacepc.music.163.com/eapi/v1/artist/songs", """
                {"code":200,"more":true,"total":55,"songs":[{"id":10,"name":"热门曲目"}]}
                """));
        var artist = fixture.provider.getArtist(USER, "73").block();
        assertThat(artist.bio()).isEqualTo("个人简介");
        assertThat(artist.summary().metadata().aliases()).containsExactly("Artist");
        assertThat(artist.summary().metadata().trackCount()).isEqualTo(55);
        assertThat(artist.summary().metadata().albumCount()).isEqualTo(11);
        assertThat(artist.hotTracks()).extracting(Track::title).containsExactly("热门曲目");
        fixture.assertExhausted();
    }

    @Test
    void albumTrackPageSlicesRawRowsAndKeepsClickThroughMetadata() {
        var fixture = new Fixture(call("/weapi/v1/album/81", """
            {"code":200,"album":{"id":81,"name":"专辑"},"songs":[{"id":10,"name":"第一首"},
              {},{"id":11,"name":"第三首","alia":["副标题"],"tns":["译名"],
              "ar":[{"id":73,"name":"音乐人","alias":["Artist"]}]}],
              "privileges":[{"id":11,"st":0,"fee":4}]}
            """));
        var page = fixture.provider.getAlbumTracks(USER, "81", 1, 2).block();
        assertThat(page.total()).isEqualTo(3);
        assertThat(page.hasMore()).isFalse();
        assertThat(page.items()).singleElement().satisfies(track -> {
            assertThat(track.metadata().aliases()).containsExactly("副标题");
            assertThat(track.metadata().translatedTitles()).containsExactly("译名");
            assertThat(track.metadata().alternateArtistName()).isEqualTo("Artist");
            assertThat(track.metadata().pageUrl()).isEqualTo("https://music.163.com/#/song?id=11");
            assertThat(track.availabilityHint()).isEqualTo(AvailabilityHint.VIP_OR_PAID);
        });
        fixture.assertExhausted();
    }

    @Test
    void albumSubscriptionReturnsTheActualBooleanAndDistinguishesRejection() {
        var fixture = new Fixture(call("/weapi/album/detail/dynamic", "{\"code\":200,\"isSub\":false}"),
            call("/weapi/album/sub", "{\"code\":200}"),
            call("/weapi/album/unsub", "{\"code\":403}"));

        assertThat(fixture.provider.getSubscriptionStatus(USER, ResourceKind.ALBUM, "81").block()).isFalse();
        fixture.provider.setAlbumSubscribed(USER, "81", true).block();
        assertError(() -> fixture.provider.setAlbumSubscribed(USER, "81", false).block(), MusicErrorCode.FORBIDDEN);
        fixture.assertExhausted();
    }

    @Test
    void recommendationHistoryDateAndSongShapeHaveAWorkingRoundTrip() {
        var fixture = new Fixture(call("/weapi/discovery/recommend/songs/history/recent", """
            {"code":200,"data":{"dates":[{"date":"2026-12-10"},"2026-12-09","not-a-date"]}}
            """), call("/weapi/discovery/recommend/songs/history/detail", """
                {"code":200,"data":{"dailySongs":[{"id":745,"name":"昨日推荐"}],
                 "privileges":[{"id":745,"st":0,"fee":1}]}}
                """));

        var entries = fixture.provider.getHistoryEntries(USER).block();
        assertThat(entries).extracting(HistoryEntry::id).containsExactly("2026-12-10", "2026-12-09");
        var songs = fixture.provider.getHistoryTracks(USER, entries.getLast().id()).block();
        assertThat(songs).extracting(Track::title).containsExactly("昨日推荐");
        assertThat(songs.getFirst().availabilityHint()).isEqualTo(AvailabilityHint.VIP_OR_PAID);
        fixture.assertExhausted();
    }

    @Test
    void dailyDislikeDistinguishesAReplacementFromTheDailyQuota() {
        var fixture = new Fixture(call("/weapi/v2/discovery/recommend/dislike", "{\"code\":432}"),
            call("/weapi/v2/discovery/recommend/dislike", """
                {"code":200,"data":{"id":745,"name":"换一首","privilege":{"st":0}}}
                """));

        var quota = fixture.provider.dislikeDailyTrack(USER, "42").block();
        assertThat(quota.limitReached()).isTrue();
        assertThat(quota.replacement()).isNull();
        var changed = fixture.provider.dislikeDailyTrack(USER, "42").block();
        assertThat(changed.limitReached()).isFalse();
        assertThat(changed.replacement().title()).isEqualTo("换一首");
        assertThat(fixture.provider.operations()).doesNotContain(Operation.PLAYBACK_REPORT);
        fixture.assertExhausted();
    }

    @Test
    void fmModeCanFallBackToDefaultWithoutMaskingExpiredBindings() {
        var fixture = new Fixture(call("https://interfacepc.music.163.com/eapi/v1/radio/get", "{\"code\":200,\"data\":[]}"),
            call("/weapi/v1/radio/get", "{\"code\":200,\"data\":[{\"id\":745,\"name\":\"私人 FM\"}]}"),
            call("https://interfacepc.music.163.com/eapi/v1/radio/get", "{\"code\":301}"));
        var request = new PersonalFmRequest("SCENE_RCMD", "EXERCISE", null);

        assertThat(fixture.provider.getPersonalFm(USER, request).block()).extracting(Track::title)
            .containsExactly("私人 FM");
        assertError(() -> fixture.provider.getPersonalFm(USER, request).block(), MusicErrorCode.REBIND_REQUIRED);
        fixture.assertExhausted();
    }

    @Test
    void listeningRankUsesUpstreamOrderAndPlayCounts() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/v1/play/record", """
                {"code":200,"weekData":[
                    {"song":{"id":22,"name":"榜首"},"playCount":9},
                    {"song":{"id":21,"name":"第二名"},"playCount":0},
                    {"song":{"id":20,"name":"第三名"},"playCount":1}]}
                """));

        var page = fixture.provider.getListeningRankTracks(USER, ListeningRankRange.WEEK, 1, 1).block();
        assertThat(page.total()).isEqualTo(3);
        assertThat(page.nextOffset()).isEqualTo(2);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.items()).singleElement().satisfies(track -> {
            assertThat(track.title()).isEqualTo("第二名");
            assertThat(track.metadata().listenCount()).isZero();
        });
        fixture.assertExhausted();
    }

    @Test
    void cloudTracksKeepCloudIdsAndRefuseAnUnrelatedCatalogId() {
        var fixture = new Fixture(call("/weapi/v1/cloud/get", """
            {"code":200,"count":23,"hasMore":true,"data":[{},
                {"songId":222,"songName":"未匹配的上传","artist":"上传歌手","duration":4560}]}
            """), call("/weapi/v1/cloud/get/byids", CLOUD_DETAIL));

        var page = fixture.provider.getCloudTracks(USER, 7, 2).block();
        assertThat(page.nextOffset()).isEqualTo(9);
        assertThat(page.total()).isEqualTo(23);
        assertThat(page.items()).singleElement().satisfies(track -> {
            assertThat(track.ref().kind()).isEqualTo(ResourceKind.CLOUD_TRACK);
            assertThat(track.ref().itemId()).isEqualTo("222");
            assertThat(track.title()).isEqualTo("未匹配的上传");
            assertThat(track.artists().getFirst().name()).isEqualTo("上传歌手");
        });
        assertError(() -> fixture.provider.getCloudTrack(USER, "91").block(), MusicErrorCode.NOT_FOUND);
        fixture.assertExhausted();
    }

    @Test
    void cloudPlaybackUsesARevocableMediaRefAndChecksMembershipAgainAfterCacheExpiry() {
        var fixture = new Fixture(call("/weapi/v1/cloud/get/byids", CLOUD_DETAIL),
            call("https://interface.music.163.com/eapi/song/enhance/player/url/v1", CLOUD_AUDIO),
            call("/weapi/v1/cloud/get/byids", "{\"code\":200,\"data\":[]}"));

        var playback = fixture.provider.resolveCloudPlay(USER, "222", "lossless").block();
        assertThat(playback.status()).isEqualTo(PlayStatus.FULL);
        assertThat(playback.delivery()).isInstanceOf(SameOriginMediaRef.class);
        var ref = (SameOriginMediaRef) playback.delivery();
        assertThat(ref.revocable()).isTrue();
        var media = fixture.provider.buildMediaRequest(USER, ref.mediaRef(), "bytes=10-20", "etag", null).block();
        assertThat(media.url()).isEqualTo("https://m701.music.126.net/clip.flac");
        assertThat(media.headers()).containsEntry("Range", List.of("bytes=10-20"))
            .containsEntry("If-Range", List.of("etag")).doesNotContainKey("Cookie");
        // Continuation ranges reuse the short-lived resolution; membership is checked again once it expires.
        fixture.advance(NeteaseProviderCaches.CloudMediaCache.DEFAULT_MAX_TTL.plusSeconds(1));
        assertError(() -> fixture.provider.buildMediaRequest(USER, ref.mediaRef(), null, null, null).block(),
            MusicErrorCode.NOT_FOUND);
        fixture.assertExhausted();
    }

    @Test
    void aCloudIdCannotBeUsedAsAnOrdinaryTrackToObtainAPrivateUrl() {
        var fixture = new Fixture(call("https://interface.music.163.com/eapi/song/enhance/player/url/v1", CLOUD_AUDIO),
            call("/weapi/v3/song/detail", "{\"code\":200,\"songs\":[]}"));

        var playback = fixture.provider.resolvePlay(USER, "222", "lossless").block();
        assertThat(playback.status()).isEqualTo(PlayStatus.UNAVAILABLE);
        assertThat(playback.delivery()).isNull();
        fixture.assertExhausted();
    }

    @Test
    void preservesTrackLevelRefusalAndTemporaryFailureForCatalogAndCloudPlayback() {
        final String streamPath = "https://interface.music.163.com/eapi/song/enhance/player/url/v1";
        Map.of(403, MusicErrorCode.FORBIDDEN, 503, MusicErrorCode.UPSTREAM_UNAVAILABLE,
            401, MusicErrorCode.REBIND_REQUIRED, 429, MusicErrorCode.RATE_LIMITED).forEach((code, error) -> {
                String body = """
                    {"code":200,"data":[{"id":222,"code":%d,"url":null}]}
                    """.formatted(code);
                var fixture = new Fixture(call(streamPath, body), call("/weapi/v1/cloud/get/byids", CLOUD_DETAIL),
                    call(streamPath, body));
                assertError(() -> fixture.provider.resolvePlay(USER, "222", "standard").block(), error);
                assertError(() -> fixture.provider.resolveCloudPlay(USER, "222", "standard").block(), error);
                fixture.assertExhausted();
            });
    }

    @Test
    void distinguishesMissingAudioAndKnownEntitlementWithoutGuessingSubscription() {
        final String streamPath = "https://interface.music.163.com/eapi/song/enhance/player/url/v1";
        var fixture = new Fixture(call(streamPath, """
            {"code":200,"data":[{"id":222,"code":200,"url":null,"fee":1}]}
            """), call(streamPath, """
            {"code":200,"data":[{"id":222,"code":-110,"url":null,"fee":1}]}
            """));
        var noAudio = fixture.provider.resolvePlay(USER, "222", "standard").block();
        assertThat(noAudio.failure().reason()).isEqualTo(PlayFailureReason.NO_AUDIO);
        assertThat(noAudio.failure().likelyCause()).isNull();
        assertThat(noAudio.delivery()).isNull();
        var noRights = fixture.provider.resolvePlay(USER, "222", "standard").block();
        assertThat(noRights.failure().reason()).isEqualTo(PlayFailureReason.ENTITLEMENT_REQUIRED);
        assertThat(noRights.failure().likelyCause()).isEqualTo(LikelyCause.SUBSCRIPTION);
        assertThat(noRights.delivery()).isNull();
        fixture.assertExhausted();
    }

    @Test
    void cloudLyricsUseTheBoundUsersIdentityAndCloudTrackKind() {
        var fixture = new Fixture(call("/weapi/v1/cloud/get/byids", CLOUD_DETAIL),
            call("/weapi/w/nuser/account/get", ACCOUNT),
            call("https://interfacepc.music.163.com/eapi/cloud/lyric/get", request -> {
                var decoded = NeteaseCrypto.eapiReqDecrypt(form(request).get("params"));
                assertThat(decoded).contains("\"userId\":\"17\"", "\"songId\":\"222\"");
                return """
                    {"code":200,"data":{"lrc":"[00:02.30]云盘歌词"}}
                    """;
            }));
        var document = fixture.provider.getCloudLyrics(USER, "222").block();
        assertThat(document.trackRef().kind()).isEqualTo(ResourceKind.CLOUD_TRACK);
        assertThat(document.tracks().getFirst().content()).isEqualTo("[00:02.30]云盘歌词");
        fixture.assertExhausted();
    }

    @Test
    void lyricFallbackKeepsCreditTextAndRemovesTimingWithoutChangingRawTracks() throws Exception {
        String credits = """
            {"t":0,"c":[{"tx":"作曲: "},{"tx":"甲 [乙]","uid":12}]}
            """;
        String yrc = credits + "[1000,500](1000,250,0)你(1250,250,0)好";
        String lrc = credits + "[00:01.00]<00:01.00>你<00:01.25>好";
        var fixture = new Fixture(call("https://interface.music.163.com/eapi/song/lyric/v1",
            JSON.writeValueAsString(Map.of("code", 200, "yrc", Map.of("lyric", yrc), "lrc", Map.of("lyric", lrc)))));

        var tracks = fixture.provider.getLyrics(USER, "91").block().tracks();
        assertThat(tracks).extracting(LyricTrack::content).containsExactly(yrc, lrc);
        assertThat(tracks).extracting(LyricTrack::fallbackText).containsExactly("作曲: 甲 [乙]\n你好", "作曲: 甲 [乙]\n你好");
        fixture.assertExhausted();
    }

    @Test
    void lyricFallbackPreservesLiteralPunctuationAndDoesNotRejectMalformedCreditLines() throws Exception {
        String text = "{未完成}\n[00:01.00][副歌]你好[00:01.25] (1,2,3)\n[00:02.00]第二行";
        var fixture = new Fixture(call("https://interface.music.163.com/eapi/song/lyric/v1",
            JSON.writeValueAsString(Map.of("code", 200, "lrc", Map.of("lyric", text)))));

        var track = fixture.provider.getLyrics(USER, "91").block().tracks().getFirst();
        assertThat(track.fallbackText()).isEqualTo("{未完成}\n[副歌]你好 (1,2,3)\n第二行");
        fixture.assertExhausted();
    }

    @Test
    void instrumentalMarkerStillWorksWithInlineTimestamps() {
        var fixture = new Fixture(call("https://interface.music.163.com/eapi/song/lyric/v1", """
            {"code":200,"lrc":{"lyric":"[00:00.00]纯[00:00.50]音乐，请欣赏"}}
            """));
        var doc = fixture.provider.getLyrics(USER, "91").block();
        assertThat(doc.instrumental()).isTrue();
        assertThat(doc.tracks()).isEmpty();
        fixture.assertExhausted();
    }

    @Test
    void timedLyricsPreserveWordTranslationsAndChorusMilliseconds() {
        var fixture = new Fixture(call("https://interface.music.163.com/eapi/song/lyric/v1", """
            {"code":200,"yrc":{"lyric":"[3000,400](3000,400,0)Original"},
             "lrc":{"lyric":"[00:03.00]<00:03.00>Original"},
             "ytlrc":{"lyric":"[3000,400](3000,400,0)逐字译文"}}
            """), call("https://interfacepc.music.163.com/eapi/song/chorus", """
                {"code":200,"chorus":[{"startTime":13000,"endTime":18500},{"startTime":20000,"endTime":10000}]}
                """));

        assertThat(fixture.provider.getLyrics(USER, "91").block().tracks()).extracting(LyricTrack::format)
            .containsExactly("yrc", "enhanced-lrc", "yrc");
        assertThat(fixture.provider.getChorusRanges(USER, "91").block()).containsExactly(new ChorusRange(13000, 18500));
        fixture.assertExhausted();
    }

    @Test
    void preservesWhichNetEaseCompanionBelongsToTheWordTimedTrackEvenWhenBothAreLrc() {
        var fixture = new Fixture(call("https://interface.music.163.com/eapi/song/lyric/v1", """
            {"code":200,"yrc":{"lyric":"[3000,400](3000,400,0)Original"},
             "lrc":{"lyric":"[00:03.00]Original","yromalrc":{"lyric":"[00:03.05]word romanization"}},
             "tlyric":{"lyric":"[00:03.00]line translation"},"romalrc":{"lyric":"[00:03.00]line romanization"},
             "ytlrc":{"lyric":"[00:03.05]word translation"}}
            """));

        var tracks = JSON.valueToTree(fixture.provider.getLyrics(USER, "91").block()).path("tracks");
        assertThat(tracks.valueStream().filter(track -> track.has("appliesTo"))
            .map(track -> List.of(track.path("role").asText(), track.path("format").asText(),
                track.path("appliesTo").asText(), track.path("content").asText())).toList()).containsExactly(
            List.of("translation", "lrc", "wordByWord", "[00:03.05]word translation"),
            List.of("romanization", "lrc", "wordByWord", "[00:03.05]word romanization"));
        assertThat(tracks.valueStream().filter(track -> !track.has("appliesTo"))
            .map(track -> track.path("content").asText()).toList()).containsExactly(
            "[3000,400](3000,400,0)Original", "[00:03.00]Original",
            "[00:03.00]line translation", "[00:03.00]line romanization");
        fixture.assertExhausted();
    }

    @Test
    void replacementFollowsTheUpstreamAlternativeInsteadOfRelabelingTheOriginal() {
        var fixture = new Fixture(call("/weapi/v3/song/detail", """
            {"code":200,"songs":[{"id":91,"name":"原版","noCopyrightRcmd":{"songId":92,"typeDesc":"其他版本"}}],
             "privileges":[{"id":91,"st":-200}]}
            """), call("/weapi/v3/song/detail", """
                {"code":200,"songs":[{"id":92,"name":"替代版"}],"privileges":[{"id":92,"st":0}]}
                """));

        var replacement = fixture.provider.getTrackReplacement(USER, "91").block();
        assertThat(replacement.song().ref().itemId()).isEqualTo("92");
        assertThat(replacement.label()).isEqualTo("其他版本");
        fixture.assertExhausted();
    }

    @Test
    void dailyStyleUsesTheBoundXeapiSessionAndPreservesSavedSelection() {
        var fixture = new Fixture(registration(), encrypted("homepage/daily/song/config/get", """
            {"code":200,"data":{"categorys":[{"categoryId":4,"categoryName":"语种",
              "tagVOList":[{"tagId":17,"tagName":"华语"}]},{"categoryId":5,"tagVOList":[]}]}}
            """), encrypted("homepage/category/daily/song/list", """
                {"code":200,"data":{"dailySongs":[{"id":745,"name":"风格日推","artists":[{"id":51,"name":"歌手"}]}],
                 "tags":{"categoryId":4,"categoryName":"语种","tagVOList":[{"tagId":17,"tagName":"华语"}]}}}
                """), encrypted("homepage/daily/song/tag/save", """
                    {"code":200,"data":{"saveSuccess":false}}
                    """));

        var groups = fixture.provider.getDailyStyleGroups(USER).block();
        assertThat(groups).singleElement().satisfies(group ->
            assertThat(group.tags()).containsExactly(new DailyStyleTag("17", "华语")));
        var style = fixture.provider.getDailyStyleTracks(USER).block();
        assertThat(style.songs()).extracting(Track::title).containsExactly("风格日推");
        assertThat(style.selection()).isEqualTo(new DailyStyleSelection("4", List.of("17")));
        assertError(() -> fixture.provider.setDailyStyle(USER, style.selection()).block(), MusicErrorCode.PROTOCOL_ERROR);
        fixture.assertExhausted();
    }

    @Test
    void xeapiRejectsAnUnverifiedUpstreamKeyBeforeSendingThePersonalCookie() {
        var fixture = new Fixture(new Call(KEY_URL, false, request ->
            "{\"code\":200,\"data\":{\"signature\":\"wrong\",\"timestamp\":\"1700000000000\"}}"));
        assertThat(NeteaseCrypto.xeapiKeySignature("1700000000000", "0123456789012345"))
            .isEqualTo("Z9T+aFZBr0nWVV5WMzIyYWvtSQUx7ysC9WcxILLfs2c=");
        assertError(() -> fixture.provider.getDailyStyleGroups(USER).block(), MusicErrorCode.PROTOCOL_ERROR);
        fixture.assertExhausted();
    }

    @Test
    void exploreShelfContinuationCannotReadAnotherBindingAndKeepsTheNextBatch() {
        String resources = IntStream.rangeClosed(1001, 1013).mapToObj(id -> """
            {"resourceType":"song","resourceId":"%1$d","resourceExtInfo":{"songData":{"id":%1$d,"name":"曲目%1$d"}}}
            """.formatted(id)).collect(Collectors.joining(","));
        var fixture = new Fixture(call("/weapi/homepage/block/page", """
            {"code":200,"data":{"hasMore":true,"cursor":{"position":"upstream-page-2"},"blocks":[
              {"blockCode":"HOMEPAGE_BLOCK_LISTEN_RECENT","uiElement":{"mainTitle":{"title":"最近播放"}},
               "creatives":[{"resources":[%s]}]},
              {"blockCode":"HOMEPAGE_BLOCK_RECOMMENDED","uiElement":{"mainTitle":{"title":"推荐曲目"}},
               "creatives":[{"resources":[%s]}]}]}}
            """.formatted(resources, resources)), call("/weapi/toplist", """
                {"code":200,"list":[{"id":55,"name":"公开榜单","updateFrequency":"每日更新"}]}
                """), call("/weapi/v3/discovery/recommend/songs", """
                    {"code":200,"data":{"dailySongs":[{"id":11,"name":"日推"}]}}
                    """), call("/weapi/v1/discovery/recommend/resource", """
                        {"code":200,"recommend":[{"id":56,"name":"账号推荐歌单"}]}
                        """), call("/weapi/homepage/block/page", """
                            {"code":200,"data":{"hasMore":false,"blocks":[
                             {"blockCode":"HOMEPAGE_BLOCK_MORE","uiElement":{"mainTitle":{"title":"更多推荐"}},
                              "creatives":[{"resources":[{"resourceType":"album","resourceId":81,
                               "uiElement":{"mainTitle":{"title":"新专辑"}}}]}]}]}}
                            """));

        var initial = fixture.provider.getExploreFeed(USER, null).block();
        assertThat(initial.sections()).extracting(ExploreSection::title)
            .containsExactly("每日推荐", "推荐曲目", "每日推荐歌单", "排行榜");
        var section = initial.sections().get(1);
        assertThat(section.items()).hasSize(12);
        var differentBinding = CallerContext.user("tester", "other-binding", null, null, null,
            Map.of("cookie", "MUSIC_U=other"), Map.of());
        assertError(() -> fixture.provider.getExploreSectionItems(differentBinding, section.moreCursor()).block(),
            MusicErrorCode.INVALID_ARGUMENT);
        assertError(() -> fixture.provider.getExploreFeed(differentBinding, initial.nextCursor()).block(),
            MusicErrorCode.INVALID_ARGUMENT);
        var more = fixture.provider.getExploreSectionItems(USER, section.moreCursor()).block();
        assertThat(more.items()).singleElement().satisfies(item -> assertThat(item.song().title()).isEqualTo("曲目1013"));
        var later = fixture.provider.getExploreFeed(USER, initial.nextCursor()).block();
        assertThat(later.sections()).extracting(ExploreSection::title).containsExactly("更多推荐");
        fixture.assertExhausted();
    }

    private static JsonNode searchPage(Fixture fixture, SearchScope scope, int offset, int limit, String field) {
        return JSON.valueToTree(fixture.provider.search(USER, "分页", scope, offset, limit).block()).path(field);
    }

    private static Call searchCall(int type, int offset, int limit, String result) {
        return call("https://interface.music.163.com/eapi/cloudsearch/pc", request -> {
            String decoded = NeteaseCrypto.eapiReqDecrypt(form(request).get("params"));
            assertThat(decoded).contains("\"type\":" + type + ",", "\"offset\":" + offset + ",", "\"limit\":" + limit + ",");
            return "{\"code\":200,\"result\":" + result + "}";
        });
    }

    private static Call call(String path, String json) {
        return call(path, request -> json);
    }

    private static Call call(String path, Function<SafeHttpClient.Request, String> answer) {
        return new Call(path, true, answer);
    }

    private static Call registration() {
        return registration("device");
    }

    private static Call registration(String deviceId) {
        return new Call(KEY_URL, false, request -> {
            assertThat(request.headers().get("Cookie").getFirst()).isEqualTo("deviceId=" + deviceId);
            String nonce = form(request).get("nonce");
            String timestamp = "1700000000000";
            return """
                {"code":200,"data":{"timestamp":"%s","signature":"%s","encryptedData":"%s"}}
                """.formatted(timestamp, NeteaseCrypto.xeapiKeySignature(timestamp, nonce), KEY_CIPHERTEXT);
        });
    }

    private static Call encrypted(String path, String json) {
        return call(XEAPI_BASE + path, request -> {
            assertThat(request.headers().get("x-music-u")).containsExactly("fixture");
            assertThat(form(request)).containsOnlyKeys("C", "S", "R");
            return json;
        });
    }

    private static Map<String, String> form(SafeHttpClient.Request request) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String part : new String(request.body(), StandardCharsets.UTF_8).split("&")) {
            String[] entry = part.split("=", 2);
            fields.put(entry[0], URLDecoder.decode(entry[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    private record Call(String path, boolean personal, Function<SafeHttpClient.Request, String> answer) {
    }

    private static final class Fixture {
        private final ArrayDeque<Call> calls;
        private final NeteaseProvider provider;
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-10T00:00:00Z"));

        Fixture(Call... calls) {
            this.calls = new ArrayDeque<>(List.of(calls));
            provider = new NeteaseProvider(this::execute, now::get);
        }

        void advance(Duration duration) {
            now.updateAndGet(current -> current.plus(duration));
        }

        private Mono<SafeHttpClient.Response> execute(SafeHttpClient.Request request) {
            Call next = calls.poll();
            assertThat(next).as(request.method() + " " + request.url()).isNotNull();
            String url = next.path().startsWith("/") ? "https://music.163.com" + next.path() : next.path();
            assertThat(request.url()).isEqualTo(url);
            assertThat(request.method()).isEqualTo("POST");
            if (next.personal()) {
                assertThat(request.headers().get("Cookie").getFirst()).contains("MUSIC_U=fixture");
            } else {
                assertThat(request.headers().get("Cookie").getFirst()).doesNotContain("MUSIC_U=");
            }
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), next.answer().apply(request).getBytes(StandardCharsets.UTF_8)));
        }

        void assertExhausted() {
            assertThat(calls).isEmpty();
        }
    }

    private static void assertError(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation, MusicErrorCode code) {
        assertThatThrownBy(operation).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(code));
    }

    @Test
    void rejectsQrWithoutMusicUAndUsesDistinctRequestIdsAtFixedTime() {
        var ids = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var provider = new NeteaseProvider(req -> {
            ids.add(NeteaseProvider.extractCookieValue(req.headers().get("Cookie").getFirst(), "requestId"));
            return Mono.just(new SafeHttpClient.Response(200, Map.of("Set-Cookie", List.of("NMTID=n", "MUSIC_U= ")),
                "{\"code\":803}".getBytes(StandardCharsets.UTF_8)));
        }, () -> Instant.EPOCH);
        IntStream.range(0, 16).parallel().forEach(i -> {
            var result = provider.pollAuth("qr", null, null, Map.of("unikey", "k"), Map.of()).block();
            assertThat(result.state().name()).isEqualTo("REJECTED");
            assertThat(result.upstreamErrorKey()).isEqualTo("missing_cookie");
            assertThat(result.credentialFields()).isEmpty();
        });
        assertThat(ids).hasSize(16);
        assertError(() -> provider.confirmAuth("qr", null, null, Map.of(), Map.of("cookie", "NMTID=n"), Map.of()).block(),
            MusicErrorCode.CONFLICT);
    }

    @ParameterizedTest
    @CsvSource({"200,429", "429,301"})
    void qrRateLimitsAreNotReportedAsRejectedLogins(int httpStatus, int code) {
        var provider = new NeteaseProvider(req -> Mono.just(new SafeHttpClient.Response(httpStatus, Map.of(),
            ("{\"code\":" + code + "}").getBytes(StandardCharsets.UTF_8))), Instant::now);
        assertError(() -> provider.startAuth("qr", null, null, Map.of(), Map.of()).block(), MusicErrorCode.RATE_LIMITED);
        assertError(() -> provider.pollAuth("qr", null, null, Map.of("unikey", "k"), Map.of()).block(),
            MusicErrorCode.RATE_LIMITED);
    }

    @ParameterizedTest
    @CsvSource({"8821", "8810"})
    void suggestsQrForLoginRestrictions(int code) {
        var provider = new NeteaseProvider(req -> Mono.just(new SafeHttpClient.Response(200, Map.of(),
            ("{\"code\":" + code + "}").getBytes(StandardCharsets.UTF_8))), Instant::now);
        var input = Map.of("phone", "13800000000", "captcha", "1234");
        for (boolean start : List.of(true, false)) {
            assertThatThrownBy(() -> {
                if (start) provider.startAuth("sms", null, null, input, Map.of()).block();
                else provider.confirmAuth("sms", null, null, input, Map.of(), Map.of()).block();
            }).isInstanceOfSatisfying(MusicException.class, error -> {
                assertThat(error.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN);
                assertThat(error.getMessage()).contains("扫码", String.valueOf(code));
            });
        }
    }

    @Test
    void playlistConflictDoesNotReplayWrite() {
        var fixture = new Fixture(call("/weapi/w/nuser/account/get", ACCOUNT),
            call("/weapi/v6/playlist/detail", """
                {"code":200,"playlist":{"id":52,"privacy":0,"creator":{"userId":17}}}
                """), call("/weapi/playlist/manipulate/tracks", """
                {"status":200,"body":{"code":512}}
                """));
        assertThatThrownBy(() -> fixture.provider.addTracksToPlaylist(USER, "52", List.of("42")).block())
            .isInstanceOfSatisfying(MusicException.class, error -> {
                assertThat(error.errorCode()).isEqualTo(MusicErrorCode.CONFLICT);
                assertThat(error.getMessage()).contains("512", "刷新");
            });
        fixture.assertExhausted();
    }

    @Test
    void refreshesCachedKeyOnceOnBadPayloadAndExpiresAfterThirtyMinutes() {
        String path = "homepage/daily/song/config/get";
        Call ok = encrypted(path, "{\"code\":200,\"data\":{\"categorys\":[]}}");
        Call bad = encrypted(path, "broken");
        var fixture = new Fixture(registration(), ok, bad, registration(), bad, registration(), ok, registration(), ok);
        var read = fixture.provider.getDailyStyleGroups(USER);
        read.block();
        assertError(read::block, MusicErrorCode.PROTOCOL_ERROR);
        read.block();
        fixture.advance(Duration.ofMinutes(30));
        read.block();
        fixture.assertExhausted();
    }

    @Test
    void verifiedKeysAreScopedToTheDeviceAndFailedRegistrationsAreNotReused() {
        Call ok = encrypted("homepage/daily/song/config/get", """
            {"code":200,"data":{"categorys":[]}}
            """);
        var fixture = new Fixture(registration(), ok, new Call(KEY_URL, false, request -> """
            {"code":200,"data":{"signature":"invalid","timestamp":"1700000000000"}}
            """), registration("other"), ok, ok);
        var other = CallerContext.user("tester", "other", null, null, null,
            Map.of("cookie", "MUSIC_U=fixture"), Map.of("deviceId", "other"));
        fixture.provider.getDailyStyleGroups(USER).block();
        assertError(() -> fixture.provider.getDailyStyleGroups(other).block(), MusicErrorCode.PROTOCOL_ERROR);
        fixture.provider.getDailyStyleGroups(other).block();
        fixture.provider.getDailyStyleGroups(USER).block();
        fixture.assertExhausted();
    }

    @Test
    void xeapiWriteDoesNotReplayAfterCachedKeyFailureAndEvictsKey() {
        var requests = new java.util.ArrayList<String>();
        var saveCalls = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            requests.add(request.url());
            if (KEY_URL.equals(request.url())) {
                String nonce = form(request).get("nonce");
                String timestamp = "1700000000000";
                String body = """
                    {"code":200,"data":{"timestamp":"%s","signature":"%s","encryptedData":"%s"}}
                    """.formatted(timestamp, NeteaseCrypto.xeapiKeySignature(timestamp, nonce), KEY_CIPHERTEXT);
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
            }
            if ((XEAPI_BASE + "homepage/daily/song/tag/save").equals(request.url())) {
                saveCalls.incrementAndGet();
                return Mono.error(new MusicException(MusicErrorCode.TIMEOUT, "save timeout"));
            }
            assertThat(request.url()).isEqualTo(XEAPI_BASE + "homepage/daily/song/config/get");
            return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":200,\"data\":{\"categorys\":[]}}".getBytes(StandardCharsets.UTF_8)));
        }, () -> Instant.parse("2026-12-10T00:00:00Z"));

        provider.getDailyStyleGroups(USER).block();
        assertError(() -> provider.setDailyStyle(USER, new DailyStyleSelection("1", List.of("2"))).block(),
            MusicErrorCode.TIMEOUT);
        assertThat(saveCalls.get()).isEqualTo(1);
        provider.getDailyStyleGroups(USER).block();
        assertThat(requests).containsExactly(
            KEY_URL,
            XEAPI_BASE + "homepage/daily/song/config/get",
            XEAPI_BASE + "homepage/daily/song/tag/save",
            KEY_URL,
            XEAPI_BASE + "homepage/daily/song/config/get");
    }
}
