package cn.sky.music.provider.kugou;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MusicModels.ListeningRankRange;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import reactor.core.publisher.Mono;

class KugouWebAccountTest {

    private static final String HASH = "ABCDEF0123456789ABCDEF0123456789";
    private static final String FIXTURE_KEY = "test19";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext USER = CallerContext.user("owner", "binding", null, null, null,
        Map.of("userid", "101", "token", "fixture-token"), Map.of("mid", "fixture-mid"));
    private static final CallerContext OTHER_USER = CallerContext.user("other", "other-binding", null, null, null,
        Map.of("userid", "202", "token", "other-fixture-token"), Map.of("mid", "other-mid"));
    private static final CallerContext GUEST = CallerContext.guest(Map.of());

    @Test
    void albumSubscriptionUsesTheCatalogAuthorAndTheBoundAccountsLocalRowToRemove() {
        var saved = new AtomicBoolean();
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> switch (path(req)) {
                case "/v7/get_all_list" -> saved.get() ? ok("""
                    {"status":1,"data":{"info":[
                      {"type":1,"source":2,"listid":17,"musiclib_id":75,"name":"示例专辑"},
                      {"type":1,"source":1,"listid":75,"name":"其他歌单","global_collection_id":"other"}]}}
                    """) : ok("{\"status\":1,\"data\":{\"info\":[]}}");
                case "/kmr/v2/albums" -> ok("""
                    {"status":1,"data":[{"album_id":75,"album_name":"示例专辑",
                       "authors":[{"base":{"author_id":420,"author_name":"歌手"}}]}]}
                    """);
                case "/cloudlist.service/v5/add_list" -> Mono.fromCallable(() -> {
                    var body = JSON.readTree(req.body());
                    assertThat(body.path("source").asInt()).isEqualTo(2);
                    assertThat(body.path("list_create_userid").asLong()).isEqualTo(420);
                    assertThat(body.path("list_create_listid").asLong()).isEqualTo(75);
                    assertThat(saved.compareAndSet(false, true)).isTrue();
                    return response("{\"status\":1,\"error_code\":0}");
                });
                case "/v2/delete_list" -> Mono.fromCallable(() -> {
                    var body = JSON.readTree(KugouCrypto.playlistAesDecryptBytes(Base64.getDecoder().decode(req.body()), FIXTURE_KEY));
                    assertThat(body.path("listid").asLong()).isEqualTo(17);
                    assertThat(saved.compareAndSet(true, false)).isTrue();
                    return encrypted("{\"status\":1,\"error_code\":0}");
                });
                default -> throw new AssertionError(path(req));
            }, Instant::now);

            assertThat(provider.getSubscriptionStatus(USER, ResourceKind.ALBUM, "75").block()).isFalse();
            provider.setAlbumSubscribed(USER, "75", true).block();
            assertThat(provider.getSubscriptionStatus(USER, ResourceKind.ALBUM, "75").block()).isTrue();
            assertThat(provider.getSavedAlbumPage(USER, 0, 10).block().items()).singleElement()
                .satisfies(album -> assertThat(album.ref().itemId()).isEqualTo("75"));
            provider.setAlbumSubscribed(USER, "75", false).block();
            assertThat(provider.getSubscriptionStatus(USER, ResourceKind.ALBUM, "75").block()).isFalse();
        }
    }

    @Test
    void personalPlaylistPaginationAdvancesPastAlbumsAndItsReadbackFindsTheSubscription() {
        var provider = new KugouProvider(req -> Mono.fromCallable(() -> {
            assertThat(path(req)).isEqualTo("/v7/get_all_list");
            if (JSON.readTree(req.body()).path("page").asInt() == 1) {
                return response("""
                    {"status":1,"data":{"has_more":1,"info":[{"type":1,"source":2,"musiclib_id":75}]}}
                    """);
            }
            return response("""
                {"status":1,"data":{"has_more":0,"info":[
                  {"type":1,"source":1,"name":"已收藏","listid":17,
                   "global_collection_id":"saved_gid","list_create_gid":"creator_gid"}]}}
                """);
        }), Instant::now);

        var first = provider.getUserPlaylistPage(USER, 0, 1).block();
        assertThat(first.items()).isEmpty();
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(1);
        assertThat(provider.getUserPlaylistPage(USER, first.nextOffset(), 1).block().items()).singleElement()
            .satisfies(item -> assertThat(item.ref().itemId()).isEqualTo("saved_gid"));
        assertThat(provider.getSubscriptionStatus(USER, ResourceKind.PLAYLIST, "creator_gid").block()).isTrue();
    }

    @Test
    void cloudTracksAndRangeDeliveryRequireMembershipOfTheCurrentBinding() {
        var audioLookups = new ArrayList<String>();
        var now = new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-11T00:00:00Z"));
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> switch (path(req)) {
                case "/v1/get_list" -> Mono.fromCallable(() -> {
                    assertThat(URI.create(req.url()).getHost()).isEqualTo("mcloudservice.kugou.com");
                    assertThat(req.url()).doesNotContain("fixture-token", "token=", "signature=");
                    var query = JSON.readTree(KugouCrypto.playlistAesDecryptBytes(req.body(), FIXTURE_KEY));
                    assertThat(query.path("page").asInt()).isEqualTo(1);
                    assertThat(query.path("getkmr").asInt()).isEqualTo(1);
                    if (req.headers().get("mid").equals(List.of("other-mid"))) {
                        return encrypted("{\"status\":1,\"data\":{\"info\":[]}}");
                    }
                    return encrypted("""
                        {"status":1,"data":{"total":1,"info":[
                          {"fileid":71,"hash":"%s","name":"曲目","album_audio_id":81,"audio_id":91}]}}
                        """.formatted(HASH));
                });
                case "/bsstrackercdngz/v2/query_musicclound_url" -> {
                    assertThat(req.url()).contains("userid=101", "album_audio_id=81", "audio_id=91", "ssl=1");
                    audioLookups.add(path(req));
                    yield ok("""
                        {"status":1,"error_code":0,"data":{"url":"https://fs.kugou.com/cloud-audio-%s.mp3","bitRate":128000}}
                        """.formatted(audioLookups.size()));
                }
                default -> throw new AssertionError(path(req));
            }, now::get);

            var page = provider.getCloudTracks(USER, 0, 3).block();
            var cloud = page.items().getFirst();
            assertThat(cloud.ref().kind()).isEqualTo(ResourceKind.CLOUD_TRACK);
            assertThat(cloud.ref().itemId()).isEqualTo("cloud:" + HASH + ":71");
            assertThat(page.hasMore()).isFalse();
            var played = provider.resolveCloudPlay(USER, cloud.ref().itemId(), "lossless").block();
            assertThat(played.status()).isEqualTo(PlayStatus.FULL);
            assertThat(played.actualQuality()).isEqualTo("original");
            var delivery = (SameOriginMediaRef) played.delivery();
            assertThat(delivery.revocable()).isTrue();
            assertThat(delivery.mediaRef().kind()).isEqualTo(ResourceKind.MEDIA);
            var metered = provider.buildMediaRequest(USER, delivery.mediaRef(), "bytes=10-", "etag", null).block();
            assertThat(metered.expectImage()).isFalse();
            assertThat(metered.headers()).containsEntry("Range", List.of("bytes=10-")).containsEntry("If-Range", List.of("etag"));
            assertThat(metered.url()).isEqualTo("https://fs.kugou.com/cloud-audio-1.mp3");

            // 连续 Range 必须复用同一次云盘扫描与签名 URL，而不是每段重查全库。
            for (int offset = 20; offset < 30; offset++) {
                provider.buildMediaRequest(USER, delivery.mediaRef(), "bytes=" + offset + "-", null, null).block();
            }
            assertThat(audioLookups).hasSize(1);

            // An explicit replay can recover an early CDN failure before the Range cache expires.
            provider.resolveCloudPlay(USER, cloud.ref().itemId(), "lossless").block();
            assertThat(provider.buildMediaRequest(USER, delivery.mediaRef(), "bytes=30-", null, null).block().url())
                .isEqualTo("https://fs.kugou.com/cloud-audio-2.mp3");
            assertThat(audioLookups).hasSize(2);

            // 缓存到期后重新解析一次。
            now.set(now.get().plusSeconds(31));
            provider.buildMediaRequest(USER, delivery.mediaRef(), "bytes=40-", null, null).block();
            assertThat(audioLookups).hasSize(3);

            // 并发冷启动只允许一个上游查找。
            now.set(now.get().plusSeconds(31));
            reactor.core.publisher.Flux.range(0, 8)
                .flatMap(offset -> provider.buildMediaRequest(USER, delivery.mediaRef(), "bytes=" + (50 + offset) + "-", null, null))
                .collectList().block();
            assertThat(audioLookups).hasSize(4);

            // 绑定凭证变化必须视为新解析，不能继续使用旧地址。
            var refreshed = CallerContext.user("owner", "binding", null, null, null,
                Map.of("userid", "101", "token", "refreshed-token"), Map.of("mid", "refreshed-mid"));
            provider.buildMediaRequest(refreshed, delivery.mediaRef(), "bytes=70-", null, null).block();
            assertThat(audioLookups).hasSize(5);

            assertThatThrownBy(() -> provider.buildMediaRequest(OTHER_USER, delivery.mediaRef(), "bytes=10-", null, null).block())
                .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                    .isEqualTo(MusicErrorCode.NOT_FOUND));
            assertThatThrownBy(() -> provider.resolveCloudPlay(GUEST, cloud.ref().itemId(), "standard").block())
                .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                    .isEqualTo(MusicErrorCode.REBIND_REQUIRED));
            assertThat(audioLookups).hasSize(5);
        }
    }

    @Test
    void cloudLyricsUseTheMatchedFileMetadataInsteadOfThePublicHashCache() {
        String firstId = "cloud:" + HASH + ":71";
        String secondId = "cloud:" + HASH + ":72";
        var catalogLookups = new ArrayList<String>();
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> switch (path(req)) {
                case "/v1/audio/audio" -> ok("""
                    {"status":1,"data":[{"hash":"%s","album_audio_id":99}]}
                    """.formatted(HASH));
                case "/v1/get_list" -> {
                    assertThat(URI.create(req.url()).getHost()).isEqualTo("mcloudservice.kugou.com");
                    assertThat(req.url()).contains("p=").doesNotContain("token=", "userid=");
                    assertThat(req.headers()).containsEntry("mid", List.of("fixture-mid"));
                    yield Mono.just(encrypted("""
                        {"status":1,"data":{"list_count":2,"list":[
                          {"fileid":71,"hash":"%s","name":"first-private-name", "albumAudioId":81,"MixSongID":91,"timelen":180123},
                          {"fileid":72,"hash":"%s","name":"second-private-name","MixSongID":82,"timelength":201456}]}}
                        """.formatted(HASH, HASH)));
                }
                case "/v1/search" -> {
                    assertCatalogLyricRequest(req);
                    String query = URI.create(req.url()).getQuery();
                    assertThat(query).doesNotContain("fileid=", "private-name");
                    var fields = List.of(query.split("&"));
                    assertThat(fields).contains("hash=" + HASH).doesNotContain("album_audio_id=91");
                    if (fields.contains("album_audio_id=81")) {
                        assertThat(fields).contains("duration=180123");
                        catalogLookups.add("81");
                        yield ok("""
                            {"status":200,"errcode":200,"candidates":[{"id":81,"accesskey":"fixture-key-81"}]}
                            """);
                    }
                    assertThat(fields).contains("album_audio_id=82", "duration=201456");
                    catalogLookups.add("82");
                    yield ok("""
                        {"status":200,"errcode":200,"candidates":[{"id":82,"accesskey":"fixture-key-82"}]}
                        """);
                }
                case "/download" -> {
                    assertCatalogLyricRequest(req);
                    var fields = List.of(URI.create(req.url()).getQuery().split("&"));
                    String line;
                    if (fields.contains("id=81")) {
                        assertThat(fields).contains("accesskey=fixture-key-81");
                        line = "第一版";
                    } else {
                        assertThat(fields).contains("id=82", "accesskey=fixture-key-82");
                        line = "第二版";
                    }
                    String content = Base64.getEncoder().encodeToString(
                        ("[1000,250]<0,250,0>" + line).getBytes(StandardCharsets.UTF_8));
                    yield ok("""
                        {"status":200,"contenttype":0,"content":"%s"}
                        """.formatted(content));
                }
                default -> throw new AssertionError(path(req));
            }, Instant::now);

            provider.getTracks(GUEST, List.of(HASH)).block();
            var first = provider.getCloudLyrics(USER, firstId).block();
            var second = provider.getCloudLyrics(USER, secondId).block();

            assertThat(first.trackRef()).isEqualTo(new ResourceRef("kugou", null, ResourceKind.CLOUD_TRACK, firstId));
            assertThat(second.trackRef()).isEqualTo(new ResourceRef("kugou", null, ResourceKind.CLOUD_TRACK, secondId));
            assertThat(first.tracks()).singleElement().satisfies(track -> assertThat(track.fallbackText()).isEqualTo("第一版"));
            assertThat(second.tracks()).singleElement().satisfies(track -> assertThat(track.fallbackText()).isEqualTo("第二版"));
            assertThat(catalogLookups).containsExactly("81", "82");
        }
    }

    @Test
    void cloudLyricsRequireABindingAndTheExactFileInThatAccountsCloud() {
        String trackId = "cloud:" + HASH + ":71";
        var upstreamCalls = new ArrayList<String>();
        var unbound = CallerContext.user("owner", null, null, null, null, USER.credentials(), USER.deviceCredentials());
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> {
                upstreamCalls.add(path(req));
                assertThat(path(req)).isEqualTo("/v1/get_list");
                assertThat(req.headers()).containsEntry("mid", List.of("other-mid"));
                return Mono.just(encrypted("""
                    {"status":1,"data":{"list_count":1,"list":[{"fileid":72,"hash":"%s"}]}}
                    """.formatted(HASH)));
            }, Instant::now);

            for (var ctx : List.of(GUEST, unbound)) {
                assertThatThrownBy(() -> provider.getCloudLyrics(ctx, trackId).block())
                    .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                        .isEqualTo(MusicErrorCode.REBIND_REQUIRED));
            }
            assertThat(upstreamCalls).isEmpty();
            assertThatThrownBy(() -> provider.getCloudLyrics(OTHER_USER, trackId).block())
                .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                    .isEqualTo(MusicErrorCode.NOT_FOUND));
            assertThat(upstreamCalls).containsExactly("/v1/get_list");
        }
    }

    private static void assertCatalogLyricRequest(SafeHttpClient.Request req) {
        assertThat(URI.create(req.url()).getHost()).isEqualTo("lyrics.kugou.com");
        assertThat(req.url()).doesNotContain("token=", "userid=", "fixture-mid");
        assertThat(req.headers().toString()).doesNotContain("fixture-token", "fixture-mid");
    }

    @Test
    void cloudTracksUseTheEncryptedOneBasedPageAndContinueFromAnUnalignedOffset() {
        var pages = new ArrayList<Integer>();
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> Mono.fromCallable(() -> {
                assertThat(req.method()).isEqualTo("POST");
                assertThat(URI.create(req.url()).getHost()).isEqualTo("mcloudservice.kugou.com");
                assertThat(path(req)).isEqualTo("/v1/get_list");
                var params = queryParams(req);
                assertThat(params).containsOnlyKeys("clienttime", "mid", "key", "clientver", "appid", "p")
                    .containsEntry("mid", "fixture-mid").containsEntry("clientver", "20489").containsEntry("appid", "1005");
                assertThat(params.get("p")).matches("[0-9A-F]{256}");
                assertThat(params.get("key")).isEqualTo(KugouCrypto.signParamsKey(
                    params.get("clienttime"), "1005", "20489", false));
                var body = JSON.readTree(KugouCrypto.playlistAesDecryptBytes(req.body(), FIXTURE_KEY));
                assertThat(body.size()).isEqualTo(3);
                assertThat(body.path("pagesize").asInt()).isEqualTo(2);
                assertThat(body.path("getkmr").asInt()).isEqualTo(1);
                int page = body.path("page").asInt();
                pages.add(page);
                return page == 1 ? encrypted("""
                    {"status":1,"error_code":0,"data":{"list_count":3,"list":[
                       {"hash":"%s","name":"甲","fileid":71},
                       {"hash":"%s","name":"乙","fileid":72,"timelen":130533}]}}
                    """.formatted(HASH, HASH)) : encrypted("""
                    {"status":1,"error_code":0,"data":{"list_count":3,"list":[
                       {"hash":"%s","name":"丙","fileid":73}]}}
                    """.formatted(HASH));
            }), Instant::now);

            var first = provider.getCloudTracks(USER, 1, 2).block();
            assertThat(first.items()).singleElement().satisfies(track -> {
                assertThat(track.title()).isEqualTo("乙");
                assertThat(track.durationMs()).isEqualTo(130533);
                assertThat(track.ref().kind()).isEqualTo(ResourceKind.CLOUD_TRACK);
                assertThat(track.ref().itemId()).isEqualTo("cloud:" + HASH + ":72");
            });
            assertThat(first.total()).isEqualTo(3);
            assertThat(first.hasMore()).isTrue();
            assertThat(first.nextOffset()).isEqualTo(2);

            var second = provider.getCloudTracks(USER, first.nextOffset(), 2).block();
            assertThat(second.items()).singleElement().satisfies(track -> assertThat(track.title()).isEqualTo("丙"));
            assertThat(second.hasMore()).isFalse();
            assertThat(second.nextOffset()).isEqualTo(3);
            assertThat(pages).containsExactly(1, 2);
        }
    }

    @Test
    void cloudTracksRecognizeTheUpstreamsEmptyStringList() {
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> Mono.just(encrypted("""
                {"status":1,"error_code":0,"data":{"list":"","list_count":0,"used_size":0,"max_size":1073741824}}
                """)), Instant::now);
            var empty = provider.getCloudTracks(USER, 0, 2).block();
            assertThat(empty.items()).isEmpty();
            assertThat(empty.total()).isZero();
            assertThat(empty.hasMore()).isFalse();
            assertThat(empty.nextOffset()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"status\":1,\"data\":{\"list\":\"invalid\",\"list_count\":0}}",
        "{\"status\":1,\"data\":{\"list\":\"\",\"list_count\":2}}",
        "{\"status\":1,\"data\":{\"list\":\"\",\"list_count\":0,\"total\":1}}",
        "{\"status\":1,\"data\":{\"list\":\"\",\"list_count\":0,\"has_more\":1}}",
        "{\"status\":1,\"data\":{\"status\":0,\"list\":[]}}"
    })
    void cloudTracksRejectMalformedOrContradictoryEmptyPages(String reply) {
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> Mono.just(encrypted(reply)), Instant::now);
            assertThatThrownBy(() -> provider.getCloudTracks(USER, 0, 2).block())
                .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                    .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {152, 20028, 200101})
    void privateReadsPreserveUpstreamRejectionsWithAnEmptyLookingList(int businessCode) {
        var expected = switch (businessCode) {
            case 152 -> MusicErrorCode.REBIND_REQUIRED;
            case 20028 -> MusicErrorCode.FORBIDDEN;
            default -> MusicErrorCode.PROTOCOL_ERROR;
        };
        try (var crypto = fixedEncryptionKey()) {
            var provider = new KugouProvider(req -> {
                boolean cloud = path(req).equals("/v1/get_list");
                String reply = """
                    {"status":0,"error_code":%d,"data":{"list":%s,"list_count":0}}
                    """.formatted(businessCode, cloud ? "\"\"" : "[]");
                return cloud ? Mono.just(encrypted(reply)) : ok(reply);
            }, Instant::now);
            assertThatThrownBy(() -> provider.getCloudTracks(USER, 0, 2).block())
                .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected));
            assertThatThrownBy(() -> provider.getHistoryEntries(USER).block())
                .isInstanceOfSatisfying(MusicException.class, error -> {
                    assertThat(error.errorCode()).isEqualTo(expected);
                    if (businessCode == 200101) assertThat(error.getMessage()).contains("200101");
                });
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 504})
    void privateReadsPreserveHttpAuthDenialsAndTransportTimeouts(int status) {
        var expected = switch (status) {
            case 401 -> MusicErrorCode.REBIND_REQUIRED;
            case 403 -> MusicErrorCode.FORBIDDEN;
            default -> MusicErrorCode.TIMEOUT;
        };
        var provider = new KugouProvider(req -> status == 504
            ? Mono.error(new MusicException(MusicErrorCode.TIMEOUT, "Fixture request timed out"))
            : Mono.just(new SafeHttpClient.Response(status, Map.of(), new byte[0])), Instant::now);
        assertThatThrownBy(() -> provider.getCloudTracks(USER, 0, 2).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected));
        assertThatThrownBy(() -> provider.getHistoryEntries(USER).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(expected));
    }

    @Test
    void historyResolvesTheInternalNameFromTheCurrentAccountAndRejectsAnUnknownEntry() {
        var detailCalls = new ArrayList<String>();
        var provider = new KugouProvider(req -> {
            assertThat(req.method()).isEqualTo("POST");
            assertThat(URI.create(req.url()).getHost()).isEqualTo("gateway.kugou.com");
            assertThat(path(req)).isEqualTo("/everyday/api/v1/get_history");
            assertThat(req.body()).isNull();
            assertThat(req.headers()).containsEntry("x-router", List.of("everydayrec.service.kugou.com"));
            var params = queryParams(req);
            String signature = params.remove("signature");
            assertThat(signature).isEqualTo(KugouCrypto.signatureAndroidParams(params, "", false));
            assertThat(params).containsEntry("userid", "101").containsEntry("token", "fixture-token")
                .containsEntry("platform", "ios").containsEntry("uuid", "-");
            if ("list".equals(params.get("mode"))) {
                assertThat(params).doesNotContainKeys("date", "history_name");
                return ok("""
                    {"status":1,"data":{"info":[{"date":"20251231","history_name":"RT_verified_20251231"}]}}
                    """);
            }
            assertThat(params).containsEntry("mode", "song").containsEntry("date", "20251231")
                .containsEntry("history_name", "RT_verified_20251231");
            detailCalls.add(path(req));
            return ok("""
                {"status":1,"data":{"result":{"song_list":[{"hash":"%s","songname":"历史曲目"}]}}}
                """.formatted(HASH));
        }, Instant::now);
        assertThat(provider.getHistoryEntries(USER).block()).singleElement()
            .satisfies(entry -> assertThat(entry.id()).isEqualTo("20251231"));
        assertThat(provider.getHistoryTracks(USER, "20251231").block()).singleElement()
            .satisfies(track -> assertThat(track.title()).isEqualTo("历史曲目"));
        assertThatThrownBy(() -> provider.getHistoryTracks(USER, "20251230").block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.NOT_FOUND));
        assertThat(detailCalls).hasSize(1);
    }

    @Test
    void historyReturnsAnExplicitEmptyListAndRequiresTheServersDetailParameters() {
        var empty = new KugouProvider(req -> ok("{\"status\":1,\"error_code\":0,\"data\":{\"info\":[]}}"), Instant::now);
        assertThat(empty.getHistoryEntries(USER).block()).isEmpty();
        var missingHistoryName = new KugouProvider(req -> {
            assertThat(queryParams(req)).containsEntry("mode", "list");
            return ok("{\"status\":1,\"data\":{\"info\":[{\"date\":\"20251231\",\"name\":\"显示名称\"}]}}");
        }, Instant::now);
        assertThatThrownBy(() -> missingHistoryName.getHistoryTracks(USER, "20251231").block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void dailyTracksSendTheSignedEmptyPostForTheCurrentBinding() {
        var bound = CallerContext.user("owner", "binding", null, null, null,
            Map.of("userid", "101", "token", "fixture-token"), Map.of("mid", "fixture-mid", "dfid", "fixture-dfid"));
        var provider = new KugouProvider(req -> {
            assertThat(req.method()).isEqualTo("POST");
            var uri = URI.create(req.url());
            assertThat(uri.getScheme()).isEqualTo("https");
            assertThat(uri.getHost()).isEqualTo("gateway.kugou.com");
            assertThat(uri.getPath()).isEqualTo("/everyday_song_recommend");
            assertThat(req.body()).isNull();
            var params = queryParams(req);
            var signature = params.remove("signature");
            assertThat(params).containsExactlyInAnyOrderEntriesOf(Map.of(
                "appid", "1005", "clientver", "20489", "clienttime", "1763001234", "uuid", "-",
                "mid", "fixture-mid", "dfid", "fixture-dfid", "userid", "101", "token", "fixture-token",
                "platform", "ios"));
            // Vector from the pinned KuGouMusicApi module using only the fixture session.
            assertThat(signature).isEqualTo("43d09417097ee387a3971ddec545da2c");
            assertThat(req.headers()).containsAllEntriesOf(Map.of(
                "x-router", List.of("everydayrec.service.kugou.com"),
                "Content-Type", List.of("application/x-www-form-urlencoded"),
                "User-Agent", List.of("Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"),
                "dfid", List.of("fixture-dfid"), "mid", List.of("fixture-mid"), "clienttime", List.of("1763001234"),
                "kg-rc", List.of("1"), "kg-thash", List.of("5d816a0"), "kg-rec", List.of("1"),
                "kg-rf", List.of("B9EDA08A64250DEFFBCADDEE00F8F25F")));
            return ok("""
                {"status":1,"error_code":0,"data":{"data":{"songs":[{"hash":"%s","name":"今日曲目"}]}}}
                """.formatted(HASH));
        }, () -> Instant.ofEpochSecond(1_763_001_234));

        assertThat(provider.getDailyTracks(bound, false).block()).singleElement().satisfies(track -> {
            assertThat(track.ref().itemId()).isEqualTo(HASH);
            assertThat(track.title()).isEqualTo("今日曲目");
        });
    }

    @Test
    void dailyTracksKeepTheUpstreamRejectionWithoutAdditionalRequests() {
        var paths = new ArrayList<String>();
        var provider = new KugouProvider(req -> {
            paths.add(path(req));
            return ok("""
                {"status":0,"error_code":200103,"data":{"songs":[{"hash":"%s","name":"今日曲目"}]}}
                """.formatted(HASH));
        }, Instant::now);

        assertThatThrownBy(() -> provider.getDailyTracks(USER, false).block())
            .isInstanceOfSatisfying(MusicException.class, error -> {
                assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR);
                assertThat(error.getMessage()).contains("error_code=200103");
            });
        assertThat(paths).containsExactly("/everyday_song_recommend");
    }

    @Test
    void dailyTracksReturnAnExplicitlyEmptySuccessAndRequireABinding() {
        var provider = new KugouProvider(req -> {
            assertThat(queryParams(req)).containsEntry("userid", "101").containsEntry("token", "fixture-token");
            return ok("{\"status\":1,\"error_code\":0,\"data\":{\"songs\":[]}}");
        }, Instant::now);

        assertThat(provider.getRecommendedTracks(USER).block()).isEmpty();
        assertThatThrownBy(() -> provider.getDailyTracks(GUEST, false).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.REBIND_REQUIRED));
    }

    @Test
    void accountFmAndDailySongsDistinguishTheReadFromTheRejectedDislike() {
        var provider = new KugouProvider(req -> switch (path(req)) {
            case "/everyday_song_recommend" -> ok("""
                {"status":1,"data":{"songs":[{"hash":"%s","songname":"今日曲目"}]}}
                """.formatted(HASH));
            case "/v2/personal_recommend" -> Mono.fromCallable(() -> {
                var body = JSON.readTree(req.body());
                assertThat(body.path("userid").asLong()).isEqualTo(101);
                assertThat(body.path("mid").asText()).isEqualTo("fixture-mid");
                if (body.path("action").asText().equals("garbage")) {
                    assertThat(body.path("hash").asText()).isEqualTo(HASH);
                    return response("{\"status\":0,\"error_code\":99,\"data\":{\"song_list\":[]}}");
                }
                assertThat(body.path("action").asText()).isEqualTo("play");
                return response("""
                    {"status":1,"data":{"song_list":[{"hash":"%s","songname":"电台曲目"}]}}
                    """.formatted(HASH));
            });
            default -> throw new AssertionError(path(req));
        }, Instant::now);

        assertThat(provider.getDailyTracks(USER, true).block()).singleElement()
            .satisfies(track -> assertThat(track.title()).isEqualTo("今日曲目"));
        assertThat(provider.getPersonalFm(USER, new PersonalFmRequest(null, null, null)).block()).singleElement()
            .satisfies(track -> assertThat(track.title()).isEqualTo("电台曲目"));
        assertThatThrownBy(() -> provider.dislikeDailyTrack(USER, HASH).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void listeningRankUsesTheBoundAccountAndPreservesTheListenCount() {
        var provider = new KugouProvider(req -> Mono.fromCallable(() -> {
            assertThat(URI.create(req.url()).getHost()).isEqualTo("listenservice.kugou.com");
            var body = JSON.readTree(req.body());
            assertThat(body.path("t_userid").asLong()).isEqualTo(101);
            assertThat(body.path("userid").asLong()).isEqualTo(101);
            if (body.path("list_type").asInt() == 0) return response("{\"status\":1,\"data\":{\"lists\":[]}}");
            return response("""
                {"status":1,"data":{"lists":[
                  {"hash":"%s","songname":"常听曲目","listen_count":27}]}}
                """.formatted(HASH));
        }), Instant::now);

        assertThat(provider.getListeningRankCollections(USER).block()).singleElement()
            .satisfies(collection -> assertThat(collection.range()).isEqualTo(ListeningRankRange.ALL));
        assertThat(provider.getListeningRankTracks(USER, ListeningRankRange.ALL, 0, 5).block().items()).singleElement()
            .satisfies(track -> assertThat(track.metadata().listenCount()).isEqualTo(27));
    }

    @Test
    void personalizedRecommendationCardsDoNotReuseAnotherAccountsSnapshot() {
        var provider = new KugouProvider(req -> {
            assertThat(path(req)).isEqualTo("/youth/v1/song/single_card_recommend");
            boolean ownerCard = req.url().contains("userid=101") && req.url().contains("card_id=3004");
            return ownerCard ? ok("""
                {"status":1,"data":{"song_list":[{"hash":"%s","songname":"个人卡片曲目"}]}}
                """.formatted(HASH)) : ok("{\"status\":1,\"data\":{\"song_list\":[]}}");
        }, Instant::now);

        var card = provider.getRecommendedCollections(USER, 6).block().getFirst();
        String ref = card.ref().itemId();
        assertThat(card.isPrivate()).isTrue();
        assertThat(provider.getPlaylist(USER, ref, 0, 6).block().tracks()).singleElement()
            .satisfies(track -> assertThat(track.title()).isEqualTo("个人卡片曲目"));
        assertThat(provider.getPlaylist(OTHER_USER, ref, 0, 6).block().tracks()).isEmpty();
        assertThatThrownBy(() -> provider.getPlaylist(GUEST, ref, 0, 6).block())
            .isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode())
                .isEqualTo(MusicErrorCode.REBIND_REQUIRED));
    }

    private static MockedStatic<KugouCrypto> fixedEncryptionKey() {
        return mockStatic(KugouCrypto.class, invocation -> {
            if (invocation.getMethod().getName().equals("playlistAesEncrypt") && invocation.getArgument(1) == null) {
                return KugouCrypto.playlistAesEncrypt(invocation.getArgument(0), FIXTURE_KEY);
            }
            return invocation.callRealMethod();
        });
    }

    private static SafeHttpClient.Response encrypted(String json) {
        return new SafeHttpClient.Response(200, Map.of(), Base64.getDecoder().decode(
            KugouCrypto.playlistAesEncrypt(json, FIXTURE_KEY).cipherHex()));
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

    private static Map<String, String> queryParams(SafeHttpClient.Request request) {
        var params = new LinkedHashMap<String, String>();
        for (String part : URI.create(request.url()).getQuery().split("&")) {
            String[] pair = part.split("=", 2);
            params.put(pair[0], pair[1]);
        }
        return params;
    }
}
