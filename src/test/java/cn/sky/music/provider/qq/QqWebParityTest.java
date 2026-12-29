package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.PlayFailureReason;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.ListeningRankRange;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceChanges;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.Track;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class QqWebParityTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MID = "001TestTrack01";
    private static final String ALBUM = "001TestAlbum01";
    private static final String ARTIST = "001TestSinger1";
    private static final String OWNER_ID = "1000000000000000001";
    private static final CallerContext OWNER = bound("owner", OWNER_ID);
    private static final CallerContext OTHER = bound("someone-else", "1000000000000000002");
    private static final CallerContext GUEST = CallerContext.guest(Map.of());

    @Test
    void batchesDetailsInTwentyFivesWithPositionalMissesAndNumericAliases() {
        List<Integer> sizes = new ArrayList<>();
        var provider = provider(request -> {
            assertThat(request.headers().get("Cookie")).singleElement().asString().startsWith("uin=" + OWNER_ID + ";");
            JsonNode payload = json(request.body());
            assertThat(payload.path("comm").path("qq").asText()).isEqualTo(OWNER_ID);
            sizes.add(payload.size() - 1);
            var answer = JSON.createObjectNode().put("code", 0);
            for (var entry : payload.properties()) {
                if (!entry.getKey().startsWith("q")) continue;
                JsonNode param = entry.getValue().path("param");
                var item = answer.putObject(entry.getKey());
                if (param.path("song_id").isIntegralNumber()) {
                    assertThat(param.path("song_id").intValue()).isEqualTo(624);
                    item.put("code", 0).putObject("data").set("track_info", track(MID, 624));
                } else {
                    assertThat(param.path("song_mid").asText()).isEqualTo("001MissingMid1");
                    item.put("code", 404);
                }
            }
            return reply(200, answer.toString());
        });
        List<String> ids = new ArrayList<>(Collections.nCopies(25, "624"));
        ids.add(1, "001MissingMid1");

        List<Track> tracks = provider.getTrackDetails(OWNER, ids).block();

        assertThat(provider.operations()).contains(Operation.TRACK_DETAILS);
        assertThat(provider.trackDetailsPerRequest()).isEqualTo(25);
        assertThat(sizes).containsExactly(25, 1);
        assertThat(tracks).hasSize(26);
        assertThat(tracks.get(1)).isNull();
        assertThat(tracks.getLast().ref().itemId()).isEqualTo(MID);
        assertThat(tracks.getFirst().metadata().aliases()).containsExactly("原名");
        assertThat(tracks.getFirst().metadata().pageUrl()).endsWith("/songDetail/" + MID);
    }

    @Test
    void distinguishesUnexpectedOrMissingBatchResultsFromDefinitiveMissingTracks() {
        var provider = provider(request -> {
            assertThat(request.headers()).doesNotContainKey("Cookie");
            assertThat(json(request.body()).path("comm")).isEqualTo(JSON.createObjectNode().put("ct", 24).put("cv", 0));
            return reply(200, """
                {"code":0,"q0":{"code":0,"data":{"track_info":{"mid":"001OtherTrack1","id":624}}}}
                """);
        });
        fail(MusicErrorCode.PROTOCOL_ERROR, () -> provider.getTrackDetails(GUEST, List.of(MID)).block());
        fail(MusicErrorCode.PROTOCOL_ERROR, () -> provider.getTrackDetails(GUEST, List.of("624", MID)).block());
    }

    @Test
    void qqNumericMissingShellRequiresAnExplicitEmptyIdentity() {
        var provider = provider(request -> reply(200, """
            {"code":0,"q0":{"code":0,"data":{"track_info":{"mid":"","id":0}}},
             "q1":{"code":0,"data":{}}}
            """));
        assertThat(provider.getTracks(GUEST, List.of("2000000000")).block()).isEmpty();
        fail(MusicErrorCode.PROTOCOL_ERROR, () -> provider.getTrackDetails(GUEST, List.of("2000000000", MID)).block());
    }

    @Test
    void playbackPropagatesSongDetailBusinessRejectionWithNullTrack() {
        var provider = provider(request -> {
            Call call = call(request);
            assertThat(call.method()).isEqualTo("get_song_detail_yqq");
            assertThat(call.param().path("song_mid").asText()).isEqualTo(MID);
            return call.ok("{\"code\":404,\"track_info\":null}");
        });

        fail(MusicErrorCode.PROTOCOL_ERROR, () -> provider.resolvePlay(OWNER, MID, "standard").block());
    }

    @Test
    void artistTrackAndAlbumOffsetsUseDifferentWireParametersAndAdvancePastFilteredRows() {
        List<String> methods = new ArrayList<>();
        var provider = provider(request -> {
            assertThat(request.headers()).doesNotContainKey("Cookie");
            Call call = call(request);
            methods.add(call.method());
            return switch (call.method()) {
                case "get_singer_detail_info" -> {
                    assertThat(call.param().path("sin").asInt()).isIn(0, 55);
                    yield call.ok("""
                        {"singer_info":{"mid":"%s","name":"Singer"},"singer_brief":"Biography","total_song":60,"total_album":31,
                         "songlist":[{"id":624,"mid":"%s","title":"Track"},null]}
                        """.formatted(ARTIST, MID));
                }
                case "GetAlbumList" -> {
                    assertThat(call.param().path("begin").asInt()).isEqualTo(14);
                    yield call.ok("""
                        {"albumList":[{"albumName":"No MID"},{"albumMid":"%s","albumName":"Valid"}],"total":21}
                        """.formatted(ALBUM));
                }
                default -> throw new AssertionError(call.method());
            };
        });

        var detail = provider.getArtist(OWNER, ARTIST).block();
        assertThat(detail.summary().avatarUrl()).contains("T001", ARTIST);
        assertThat(detail.summary().metadata().trackCount()).isEqualTo(60);
        assertThat(detail.bio()).isEqualTo("Biography");
        var songs = provider.getArtistTracks(OWNER, ARTIST, 55, 2).block();
        assertThat(songs.nextOffset()).isEqualTo(57);
        assertThat(songs.items()).hasSize(1);
        assertThat(songs.hasMore()).isTrue();
        var albums = provider.getArtistAlbums(OWNER, ARTIST, 14, 2).block();
        assertThat(albums.nextOffset()).isEqualTo(16);
        assertThat(albums.items()).singleElement().satisfies(album -> assertThat(album.ref().itemId()).isEqualTo(ALBUM));
        assertThat(methods).containsExactly("get_singer_detail_info", "get_singer_detail_info", "GetAlbumList");
    }

    @Test
    void albumCgiSuppliesRealMetadataAndSupportsEmptyLocalPagePastTheEnd() {
        var provider = provider(request -> {
            assertThat(request.url()).startsWith("https://c.y.qq.com/v8/fcg-bin/fcg_v8_album_info_cp.fcg?")
                .endsWith("&albummid=" + ALBUM);
            assertThat(request.headers()).doesNotContainKey("Cookie");
            return reply(200, """
                {"code":0,"data":{"mid":"%s","name":"Album","publictime":"2020-06-05","company":"Label","desc":"Details",
                  "singer":[{"mid":"%s","name":"Singer"}],"total_song_num":3,"list":[null,%s,%s]}}
                """.formatted(ALBUM, ARTIST, track(MID, 624), track("001TestTrack02", 625)));
        });

        var detail = provider.getAlbum(OWNER, ALBUM).block();
        assertThat(detail.artists().getFirst().ref().itemId()).isEqualTo(ARTIST);
        assertThat(detail.summary().publishTimeMs()).isEqualTo(Instant.parse("2020-06-05T00:00:00Z").toEpochMilli());
        assertThat(detail.summary().metadata().publisher()).isEqualTo("Label");
        assertThat(detail.tracks()).allSatisfy(track -> assertThat(track.album().title()).isEqualTo("Album"));
        var first = provider.getAlbumTracks(OWNER, ALBUM, 0, 1).block();
        assertThat(first.items()).isEmpty();
        assertThat(first.nextOffset()).isEqualTo(1);
        assertThat(first.hasMore()).isTrue();
        var end = provider.getAlbumTracks(OWNER, ALBUM, 3, 1).block();
        assertThat(end.items()).isEmpty();
        assertThat(end.hasMore()).isFalse();
    }

    @Test
    void searchSendsTheObservedLiteTypeAndReadsAlbumAndPlaylistRows() {
        var provider = provider(request -> {
            Call call = call(request);
            assertThat(call.method()).isEqualTo("DoSearchForQQMusicLite");
            return switch (call.param().path("search_type").asInt()) {
                case 2 -> call.ok("""
                    {"meta":{"sum":1,"nextpage":-1},"body":{"item_album":[{"albummid":"%s","name":"Album","publish_date":"2020-06-05"}]}}
                    """.formatted(ALBUM));
                case 3 -> call.ok("""
                    {"meta":{"sum":1,"nextpage":-1},"body":{"item_songlist":[{"dissid":7000000001,"dissname":"List","listennum":23570}]}}
                    """);
                default -> throw new AssertionError(call.param());
            };
        });
        assertThat(provider.search(GUEST, "Album", SearchScope.ALBUM, 0, 10).block().albums().items())
            .singleElement().satisfies(result -> assertThat(result.ref().itemId()).isEqualTo(ALBUM));
        assertThat(provider.search(OWNER, "List", SearchScope.PLAYLIST, 0, 10).block().playlists().items())
            .singleElement().satisfies(result -> assertThat(result.metadata().playCount()).isEqualTo(23570));
    }

    @Test
    void validAlbumWriteReadsBackTheExactAccountAndStateAndDoesNotTreatOmissionsAsFalse() {
        List<String> calls = new ArrayList<>();
        AtomicBoolean favorite = new AtomicBoolean();
        var provider = provider(request -> {
            Call call = call(request);
            calls.add(call.method());
            assertThat(call.root().path("comm").path("qq").asText()).isEqualTo(OWNER_ID);
            assertThat(call.param().path("uin").isTextual()).isTrue();
            assertThat(call.param().path("uin").asText()).isEqualTo(OWNER_ID);
            return switch (call.method()) {
                case "IsAlbumFan" -> call.ok(call.param().path("v_albumMid").path(0).asText().equals(ALBUM)
                    ? "{\"m_fan\":{\"" + ALBUM + "\":" + favorite.get() + "}}" : "{\"m_fan\":{}}");
                case "FavAlbum", "CancelFavAlbum" -> {
                    favorite.set(call.method().equals("FavAlbum"));
                    yield call.ok("{\"result\":0,\"v_failedAlbumId\":[],\"v_failedAlbumMid\":[]}");
                }
                default -> throw new AssertionError(call.method());
            };
        });
        provider.setAlbumSubscribed(OWNER, ALBUM, true).block();
        provider.setAlbumSubscribed(OWNER, ALBUM, true).block();
        provider.setAlbumSubscribed(OWNER, ALBUM, false).block();
        assertThat(calls).containsExactly("IsAlbumFan", "FavAlbum", "IsAlbumFan", "IsAlbumFan", "IsAlbumFan", "CancelFavAlbum", "IsAlbumFan");
        fail(MusicErrorCode.PROTOCOL_ERROR, () -> provider.getSubscriptionStatus(OWNER, ResourceKind.ALBUM, "001MissingMid1").block());
    }

    @Test
    void albumWritesForOneAccountVerifyInOrderEvenWhenTheSecondCallerArrivesDuringTheFirstWrite() {
        List<String> calls = new ArrayList<>();
        AtomicBoolean favorite = new AtomicBoolean();
        Sinks.One<SafeHttpClient.Response> firstWrite = Sinks.one();
        var provider = provider(request -> {
            Call call = call(request);
            calls.add(call.method());
            String success = "{\"result\":0,\"v_failedAlbumId\":[],\"v_failedAlbumMid\":[]}";
            return switch (call.method()) {
                case "IsAlbumFan" -> call.ok("{\"m_fan\":{\"" + ALBUM + "\":" + favorite.get() + "}}");
                case "FavAlbum" -> firstWrite.asMono();
                case "CancelFavAlbum" -> {
                    favorite.set(false);
                    yield call.ok(success);
                }
                default -> throw new AssertionError(call.method());
            };
        });

        var add = provider.setAlbumSubscribed(OWNER, ALBUM, true).toFuture();
        var remove = provider.setAlbumSubscribed(OWNER, ALBUM, false).toFuture();
        assertThat(calls).containsExactly("IsAlbumFan", "FavAlbum");
        assertThat(remove.isDone()).isFalse();
        favorite.set(true);
        firstWrite.tryEmitValue(reply(200, """
            {"code":0,"req_0":{"code":0,"data":{"result":0,"v_failedAlbumId":[],"v_failedAlbumMid":[]}}}
            """).block()).orThrow();
        add.join();
        remove.join();
        assertThat(calls).containsExactly("IsAlbumFan", "FavAlbum", "IsAlbumFan", "IsAlbumFan", "CancelFavAlbum", "IsAlbumFan");
        assertThat(favorite).isFalse();
    }

    @Test
    void likingATrackRequiresBothCatalogIdentityAndMatchingReadback() {
        List<String> calls = new ArrayList<>();
        var provider = provider(request -> {
            Call call = call(request);
            calls.add(call.method());
            assertThat(request.headers().get("Cookie").getFirst()).startsWith("uin=" + OWNER_ID + ";");
            return switch (call.method()) {
                case "get_song_detail_yqq" -> call.ok("{\"track_info\":" + track(MID, 624) + "}");
                case "IsSongFanByMid" -> call.ok("{\"m_fan\":{\"" + MID + "\":false}}");
                case "AddSonglist" -> {
                    assertThat(call.param().path("dirId").intValue()).isEqualTo(201);
                    assertThat(call.param().path("v_songInfo").path(0).path("songId").intValue()).isEqualTo(624);
                    yield call.ok("{\"retCode\":0,\"result\":{\"dirId\":201,\"tid\":7000000001}}");
                }
                default -> throw new AssertionError(call.method());
            };
        });

        fail(MusicErrorCode.PROTOCOL_ERROR, () -> provider.setTrackLiked(OWNER, MID, true).block());
        assertThat(calls).containsExactly("get_song_detail_yqq", "IsSongFanByMid", "AddSonglist", "IsSongFanByMid");
    }

    @Test
    void refusesToAuthenticateFromPublicHomepageAfterTransientOrExplicitProfileFailure() {
        for (String envelope : List.of("{\"code\":0,\"req\":{\"code\":0,\"data\":{}}}", "{\"code\":0,\"req\":{\"code\":104401}}")) {
            var provider = provider(request -> {
                assertThat(request.method()).isEqualTo("POST");
                assertThat(call(request).root().path("comm").path("qq").asText()).isEqualTo(OWNER_ID);
                return reply(200, envelope);
            });
            var expected = envelope.contains("104401") ? MusicErrorCode.REBIND_REQUIRED : MusicErrorCode.PROTOCOL_ERROR;
            fail(expected, () -> provider.getProfile(OWNER).block());
        }
        var offline = provider(request -> reply(503, ""));
        fail(MusicErrorCode.UPSTREAM_UNAVAILABLE, () -> offline.getProfile(OWNER).block());
    }

    @Test
    void canceledReservationCannotCreateAnMqttSessionFromALateQrResponse() {
        Sinks.One<SafeHttpClient.Response> qr = Sinks.one();
        var provider = new QqProvider(request -> qr.asMono(), () -> Instant.parse("2026-12-10T00:00:00Z"),
            (url, protocol, listener) -> { throw new AssertionError("Canceled QR must not open a socket"); });
        var response = provider.startReservedAuth("canceled-slot", Instant.parse("2026-12-10T00:00:30Z"),
            "qq", null, null, Map.of(), Map.of()).toFuture();

        provider.cancelAuth("canceled-slot");
        qr.tryEmitValue(qrResponse("late-qr")).orThrow();

        assertThatThrownBy(() -> response.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(MusicException.class)
            .satisfies(error -> assertThat(((MusicException) error.getCause()).errorCode()).isEqualTo(MusicErrorCode.GONE));
        assertThat(provider.mqttSessions().activeCount()).isZero();
    }

    @Test
    void canceledMqttHandshakeClosesItsLateSocketWithoutSendingConnect() throws Exception {
        var issuedAt = Instant.parse("2026-12-10T00:00:00Z");
        var opening = new CompletableFuture<QqMqttClient.MqttSocket>();
        var connecting = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var packets = new AtomicInteger();
        var provider = new QqProvider(request -> Mono.just(qrResponse("mqtt-opening")), () -> issuedAt,
            (url, protocol, listener) -> {
                connecting.countDown();
                return opening;
            });
        try {
            var response = provider.startReservedAuth("opening-slot", issuedAt.plusSeconds(30),
                "qqmusic", null, null, Map.of(), Map.of()).toFuture();
            assertThat(connecting.await(2, TimeUnit.SECONDS)).isTrue();
            provider.cancelAuth("opening-slot");
            assertThatThrownBy(() -> response.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(MusicException.class)
                .satisfies(error -> assertThat(((MusicException) error.getCause()).errorCode()).isEqualTo(MusicErrorCode.GONE));
            opening.complete(new QqMqttClient.MqttSocket() {
                @Override
                public void send(byte[] data) {
                    packets.incrementAndGet();
                }

                @Override
                public void close() {
                    closed.countDown();
                }
            });
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(packets).hasValue(0);
            assertThat(provider.mqttSessions().activeCount()).isZero();
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void dailyHistoryAndListeningRankAreBoundAndPublishOnlyTheirObservedDatesAndCounts() {
        var provider = provider(request -> {
            Call call = call(request);
            assertThat(call.root().path("comm").path("qq").asText()).isEqualTo(OWNER_ID);
            return switch (call.method()) {
                case "uniform_get_Dissinfo" -> {
                    assertThat(call.param().path("dirid").asInt()).isEqualTo(202);
                    yield call.ok("{\"songlist\":[]}");
                }
                case "get_aiHistoryinfo" -> call.param().path("spec").isEmpty()
                    ? call.ok("{\"items\":[{\"year\":2026,\"month\":11,\"day\":3},{\"year\":2026,\"month\":11,\"day\":7}]}")
                    : call.ok("{\"songlist\":[{\"track\":" + track(MID, 624) + "}]}");
                case "GetRank" -> {
                    assertThat(call.param().path("uin").asText()).isEmpty();
                    yield call.param().path("type").asInt() == 2 ? call.ok("{\"rank\":null}")
                        : call.ok("{\"rank\":[{\"listenCnt\":14,\"track\":" + track(MID, 624)
                            + "},{\"track\":" + track("001TestTrack02", 625)
                            + "},{\"listenCnt\":0,\"track\":" + track("001TestTrack03", 626) + "}]}");
                }
                default -> throw new AssertionError(call.method());
            };
        });
        assertThat(provider.getDailyTracks(OWNER, false).block()).isEmpty();
        assertThat(provider.getHistoryEntries(OWNER).block()).extracting(entry -> entry.id())
            .containsExactly("2026-11-03", "2026-11-07");
        assertThat(provider.getHistoryTracks(OWNER, "2026-11-03").block()).singleElement()
            .satisfies(track -> assertThat(track.ref().itemId()).isEqualTo(MID));
        fail(MusicErrorCode.INVALID_ARGUMENT, () -> provider.getHistoryTracks(OWNER, "2026-02-29").block());
        fail(MusicErrorCode.AUTH_REQUIRED, () -> provider.getHistoryEntries(GUEST).block());
        assertThat(provider.getListeningRankCollections(OWNER).block()).singleElement()
            .satisfies(rank -> assertThat(rank.title()).contains("今年"));
        var rank = provider.getListeningRankTracks(OWNER, ListeningRankRange.ALL, 0, 1).block();
        assertThat(rank.items().getFirst().metadata().listenCount()).isEqualTo(14);
        assertThat(rank.hasMore()).isTrue();
        var rest = provider.getListeningRankTracks(OWNER, ListeningRankRange.ALL, 1, 2).block();
        assertThat(rest.items()).extracting(t -> t.ref().itemId()).containsExactly("001TestTrack02", "001TestTrack03");
        assertThat(rest.items()).extracting(t -> t.metadata().listenCount()).containsExactly(null, 0L);
        assertThat(rest.hasMore()).isFalse();
    }

    @Test
    void cloudContinuationCountsUnmatchedUploadsAndReturnsNormalCatalogTracksForMatches() {
        List<Integer> pages = new ArrayList<>();
        var provider = provider(request -> {
            Call call = call(request);
            assertThat(call.param().path("uin").asText()).isEqualTo(OWNER_ID);
            assertThat(call.param().path("page_size").asInt()).isEqualTo(2000);
            int page = call.param().path("page_no").asInt();
            pages.add(page);
            return call.ok(page == 1 ? "{\"info_list\":[{\"matched\":2,\"song_info\":" + track(MID, 624)
                + "}],\"total\":2,\"has_more\":1}" : "{\"info_list\":[{\"matched\":1,\"song_info\":"
                + track("001TestTrack02", 625) + "}],\"total\":2,\"has_more\":0}");
        });
        var first = provider.getCloudTracks(OWNER, 0, 1).block();
        assertThat(first.items()).isEmpty();
        assertThat(first.hasMore()).isTrue();
        assertThat(first.nextOffset()).isEqualTo(1);
        var second = provider.getCloudTracks(OWNER, first.nextOffset(), 1).block();
        assertThat(second.items()).singleElement().satisfies(track -> {
            assertThat(track.ref().kind()).isEqualTo(ResourceKind.TRACK);
            assertThat(track.ref().itemId()).isEqualTo("001TestTrack02");
        });
        assertThat(second.hasMore()).isFalse();
        assertThat(pages).containsExactly(1, 1, 2);
    }

    @Test
    void privateFmContinuesPerBindingAndReusesThePageAfterAnUpstreamFailure() {
        List<String> reads = new ArrayList<>();
        AtomicBoolean reject = new AtomicBoolean(true);
        var provider = provider(request -> {
            Call call = call(request);
            String uin = call.root().path("comm").path("qq").asText();
            int page = call.param().path("Page").asInt();
            reads.add(uin + "/" + page);
            if (uin.equals(OWNER_ID) && page == 2 && reject.getAndSet(false)) return reply(503, "");
            return call.ok("{\"VecSongs\":[{\"Track\":" + track(MID, 624) + "}],\"HasMore\":true}");
        });
        assertThat(provider.operations())
            .contains(Operation.PERSONAL_FM_STATION_MODES)
            .doesNotContain(Operation.PERSONAL_FM_MODES);
        assertThat(provider.getPersonalFm(OWNER, null).block()).hasSize(1);
        assertThat(provider.getPersonalFm(OTHER, null).block()).hasSize(1);
        fail(MusicErrorCode.UPSTREAM_UNAVAILABLE, () -> provider.getPersonalFm(OWNER, null).block());
        assertThat(provider.getPersonalFm(OWNER, null).block()).hasSize(1);
        assertThat(reads).containsExactly(OWNER_ID + "/1", "1000000000000000002/1", OWNER_ID + "/2", OWNER_ID + "/2");
    }

    @Test
    void explorationSectionCursorCannotBeUsedWithAnotherBindingOrWithTheFeedRoute() {
        var provider = provider(request -> {
            Call call = call(request);
            return switch (call.method()) {
                case "GetRadarSong" -> call.ok("{\"VecSongs\":[{\"Track\":" + track(MID, 624) + "}],\"HasMore\":true}");
                case "uniform_get_Dissinfo" -> call.ok("{\"songlist\":[]}");
                case "get_recommend_feed" -> call.ok("{\"retcode\":0,\"v_shelf\":[]}");
                case "GetRecommendFeed" -> call.ok("{\"List\":[]}");
                case "GetAll" -> call.ok("{\"group\":[]}");
                default -> throw new AssertionError(call.method());
            };
        });
        var feed = provider.getExploreFeed(OWNER, null).block();
        String section = feed.sections().getFirst().moreCursor();
        assertThat(section).isNotBlank();
        fail(MusicErrorCode.INVALID_ARGUMENT, () -> provider.getExploreSectionItems(OTHER, section).block());
        fail(MusicErrorCode.INVALID_ARGUMENT, () -> provider.getExploreFeed(OWNER, section).block());
        assertThat(provider.getExploreSectionItems(OWNER, section).block().items()).hasSize(1);
    }

    @Test
    void preferenceWriteRetainsUnselectedScoresAndFlagsAndVerifiesReadback() {
        AtomicInteger scores = new AtomicInteger(50);
        AtomicInteger writes = new AtomicInteger();
        var provider = provider(request -> {
            assertThat(request.headers().get("Cookie").getFirst()).startsWith("uin=" + OWNER_ID + ";");
            if (request.method().equals("GET")) {
                return reply(200, """
                    <script>window.__ssrFirstPageData__ = {"code":0,"data":{"ProfileScore":[
                      {"ProfileKey":"10008","ProfileName":"Familiarity {x}","CurrentScore":%d,"IsBlack":false},
                      {"ProfileKey":"10003","ProfileName":"Mandarin","CurrentScore":27,"IsBlack":true}]}};</script>
                    """.formatted(scores.get()));
            }
            Call call = call(request);
            writes.incrementAndGet();
            assertThat(call.method()).isEqualTo("SetUserProfile");
            var profileRows = call.param().path("Profiles");
            assertThat(profileRows.path(0).path("Score").asInt()).isEqualTo(75);
            assertThat(profileRows.path(1).path("Score").asInt()).isEqualTo(27);
            assertThat(profileRows.path(1).path("IsSetBlack").asInt()).isEqualTo(1);
            scores.set(75);
            return call.ok("{\"Msg\":\"accepted\"}");
        });

        assertThat(provider.getRecommendationPreferences(OWNER).block().items()).hasSize(2);
        var changes = new RecommendationPreferenceChanges(Map.of("10008", "75"), Map.of());
        assertThat(provider.saveRecommendationPreferences(OWNER, changes).block().confirmed()).isTrue();
        assertThat(provider.saveRecommendationPreferences(OWNER, changes).block().confirmed()).isTrue();
        assertThat(writes).hasValue(1);
    }

    @Test
    void expiredRecommendationPreferencesCodeOneStillReadsAndWritesWhileOtherCodesFail() {
        AtomicInteger scores = new AtomicInteger(50);
        AtomicInteger pageCode = new AtomicInteger(1);
        var provider = provider(request -> {
            if (request.method().equals("GET")) {
                return reply(200, """
                    <script>window.__ssrFirstPageData__ = {"code":%d,"data":{"ProfileScore":[
                      {"ProfileKey":"10008","ProfileName":"Familiarity","CurrentScore":%d,"IsBlack":false}]}};</script>
                    """.formatted(pageCode.get(), scores.get()));
            }
            Call call = call(request);
            assertThat(call.method()).isEqualTo("SetUserProfile");
            scores.set(75);
            pageCode.set(0);
            return call.ok("{\"Msg\":\"accepted\"}");
        });

        assertThat(provider.getRecommendationPreferences(OWNER).block().items()).hasSize(1);
        var changes = new RecommendationPreferenceChanges(Map.of("10008", "75"), Map.of());
        assertThat(provider.saveRecommendationPreferences(OWNER, changes).block().confirmed()).isTrue();

        pageCode.set(2);
        assertThatThrownBy(() -> provider.getRecommendationPreferences(OWNER).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.PROTOCOL_ERROR);
    }

    @Test
    void cleansLegacyBreaksAndHtmlEntitiesInQqDescriptions() {
        assertThat(QqProvider.cleanQqDescription(
            " 第一行<BR />第二行&#160;🎶&#127875;&#x1F383;&nbsp;&quot;引号&apos; &lt;歌名&gt; &amp; <3 "))
            .isEqualTo("第一行\n第二行 🎶🎃🎃 \"引号' <歌名> & <3");
        assertThat(QqProvider.cleanQqDescription(
            "第一段<br>\r\n<br />\n第二段"))
            .isEqualTo("第一段\n\n第二段");
        assertThat(QqProvider.cleanQqDescription(
            "&lt;br&gt; &amp;lt; &amp;#160; &#x110000; &#1114112; &#xD800; &unknown;"))
            .isEqualTo("<br> &lt; &#160; &#x110000; &#1114112; &#xD800; &unknown;");
        assertThat(QqProvider.cleanQqDescription("<br/>&nbsp;")).isEmpty();

        var provider = provider(request -> {
            if (request.url().contains("fcg_v8_album_info_cp.fcg")) {
                return reply(200, """
                    {"code":0,"data":{"mid":"001Alb0001","name":"Album","desc":"专辑第一段<br><br>第二段&nbsp;&amp;lt;",
                      "singername":"Artist","singermid":"001Art0001","list":[]}}
                    """);
            }
            if (request.url().contains("fcg_ucc_getcdinfo_byids_cp.fcg")) {
                return reply(200, """
                    {"code":0,"cdlist":[{"disstid":"90001","dissname":"歌单","desc":"第一段<br>第二段&quot;词&quot;","dir_show":1,"total_song_num":0,"songlist":[]}]}
                    """);
            }
            Call call = call(request);
            if (call.method().equals("get_singer_detail_info")) {
                return call.ok("""
                    {"singer_info":{"mid":"001Art0001","name":"Artist"},"singer_brief":"简介A<BR />简介B&#160;&#127875;","total_song":0,"songlist":[]}
                    """);
            }
            return call.ok("""
                {"dirinfo":{"id":90001,"title":"歌单","desc":"第一段<br>第二段&quot;词&quot;","dir_show":1,"songnum":0},"total_song_num":0,"songlist":[]}
                """);
        });

        assertThat(provider.getAlbum(GUEST, "001Alb0001").block().description()).isEqualTo("专辑第一段\n\n第二段 &lt;");
        assertThat(provider.getArtist(GUEST, "001Art0001").block().bio()).isEqualTo("简介A\n简介B 🎃");
        assertThat(provider.getPlaylist(GUEST, "90001", 0, 20).block().summary().description())
            .isEqualTo("第一段\n第二段\"词\"");
    }

    @Test
    void numericTrackPlaysWithTheCanonicalMidAndPaidOrTakenDownDoesNotBecomeFree() {
        var provider = provider(request -> {
            if (request.method().equals("POST")) {
                Call call = call(request);
                if (call.param().path("song_mid").asText().equals("001TakenDown01")) {
                    return call.ok("{\"track_info\":{\"mid\":\"001TakenDown01\",\"id\":626,\"action\":{\"switch\":134217728}}}");
                }
                assertThat(call.param().path("song_id").asInt()).isEqualTo(624);
                return call.ok("{\"track_info\":" + track(MID, 624) + "}");
            }
            String query = URI.create(request.url()).getRawQuery();
            var payload = json(URLDecoder.decode(query.split("&data=", 2)[1], StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8));
            String requested = payload.path("req_0").path("param").path("songmid").path(0).asText();
            if (requested.equals("001TakenDown01")) return reply(200, "{\"req_0\":{\"data\":{\"midurlinfo\":[]}}}");
            assertThat(requested).isEqualTo(MID);
            return reply(200, """
                {"req_0":{"code":0,"data":{"sip":["https://ws.stream.qqmusic.qq.com/"],
                  "midurlinfo":[{"songmid":"%s","result":0,"purl":"M500%s.mp3?vkey=fixture"}]}}}
                """.formatted(MID, MID));
        });
        var play = provider.resolvePlay(GUEST, "624", "standard").block();
        assertThat(play.status()).isEqualTo(PlayStatus.FULL);
        assertThat(play.delivery()).isInstanceOf(DirectHttpsUrl.class);
        assertThat(provider.getTracks(GUEST, List.of("624")).block().getFirst().availabilityHint()).isEqualTo(AvailabilityHint.UNKNOWN);
        assertThat(provider.getTracks(GUEST, List.of("001TakenDown01")).block().getFirst().availabilityHint())
            .isEqualTo(AvailabilityHint.TAKEN_DOWN);
        var takenDown = provider.resolvePlay(GUEST, "001TakenDown01", "standard").block();
        assertThat(takenDown.status()).isEqualTo(PlayStatus.UNAVAILABLE);
        assertThat(takenDown.failure().reason()).isEqualTo(PlayFailureReason.TAKEN_DOWN);
        assertThat(takenDown.delivery()).isNull();
    }

    @Test
    void verifiesSuspectedDelistingBeforeLookingForOtherVersions() {
        var playable = new AtomicBoolean(true);
        List<String> operations = new ArrayList<>();
        var provider = provider(request -> {
            var rpc = call(request);
            if (rpc.method().equals("get_song_detail_yqq")) {
                return rpc.ok("""
                    {"track_info":{"mid":"%s","id":624,"action":{"switch":134217728}}}
                    """.formatted(MID));
            }
            if (rpc.method().equals("GetOtherVersionSongs")) {
                operations.add("versions");
                return rpc.ok("{\"versionList\":[" + track("001TestTrack02", 625) + "]}");
            }
            String mid = rpc.param().path("songmid").path(0).asText();
            operations.add(mid);
            if (mid.equals(MID) && !playable.get()) {
                return rpc.ok("""
                    {"midurlinfo":[{"songmid":"%s","result":104003,"subcode":1,"purl":""}]}
                    """.formatted(mid));
            }
            return playableFile(rpc, mid);
        });
        assertThat(provider.getTrackReplacement(OWNER, MID).block()).isNull();
        assertThat(operations).containsExactly(MID);
        operations.clear();
        playable.set(false);
        assertThat(provider.getTrackReplacement(OWNER, MID).block().song().ref().itemId()).isEqualTo("001TestTrack02");
        assertThat(operations).containsExactly(MID, MID, MID, MID, "versions", "001TestTrack02");
    }

    @Test
    void retriesMissingStandardFilesOnceEachAndCanStillReachPreview() {
        List<String> formats = new ArrayList<>();
        var succeedOn = new AtomicInteger(2);
        var provider = provider(request -> {
            var rpc = call(request);
            if (rpc.method().equals("get_song_detail_yqq")) {
                return rpc.ok("""
                    {"track_info":{"mid":"%s","file":{"media_mid":"003TESTMEDIA01","size_try":1}}}
                    """.formatted(MID));
            }
            assertThat(rpc.method()).isEqualTo("UrlGetVkey");
            assertThat(rpc.param().path("uin").asText()).isEqualTo(OWNER_ID);
            formats.add(rpc.param().path("filename").path(0).asText().substring(0, 4));
            if (formats.size() == succeedOn.get()) return playableFile(rpc, MID);
            if (formats.size() == 2) return Mono.error(new MusicException(MusicErrorCode.TIMEOUT, "retry timeout"));
            return rpc.ok("{\"midurlinfo\":[{\"songmid\":\"unrelated\",\"purl\":\"M500unrelated.mp3\"}]}");
        });
        assertThat(provider.resolvePlay(OWNER, MID, "standard").block().status()).isEqualTo(PlayStatus.FULL);
        assertThat(formats).containsExactly("M500", "M500");
        formats.clear();
        succeedOn.set(4);
        assertThat(provider.resolvePlay(OWNER, MID, "standard").block().status()).isEqualTo(PlayStatus.FULL);
        assertThat(formats).containsExactly("M500", "M500", "C400", "C400");
        formats.clear();
        succeedOn.set(5);
        assertThat(provider.resolvePlay(OWNER, MID, "standard").block().status()).isEqualTo(PlayStatus.TRIAL);
        assertThat(formats).containsExactly("M500", "M500", "C400", "C400", "RS02");
    }

    @Test
    void propagatesAuthAndRateLimitErrorsFromStandardPlaybackRetry() {
        for (MusicErrorCode terminal : List.of(MusicErrorCode.REBIND_REQUIRED, MusicErrorCode.RATE_LIMITED)) {
            var vkeyCalls = new AtomicInteger();
            var provider = provider(request -> {
                var rpc = call(request);
                if (rpc.method().equals("get_song_detail_yqq")) {
                    return rpc.ok("""
                        {"track_info":{"mid":"%s","file":{"media_mid":"003TESTMEDIA01","size_try":1}}}
                        """.formatted(MID));
                }
                assertThat(rpc.method()).isEqualTo("UrlGetVkey");
                if (vkeyCalls.incrementAndGet() == 1) {
                    return rpc.ok("{\"midurlinfo\":[{\"songmid\":\"%s\",\"result\":0,\"purl\":\"\"}]}".formatted(MID));
                }
                return Mono.error(new MusicException(terminal, "retry failed"));
            });
            fail(terminal, () -> provider.resolvePlay(OWNER, MID, "standard").block());
            assertThat(vkeyCalls.get()).isEqualTo(2);
        }
    }

    private static Mono<SafeHttpClient.Response> playableFile(Call rpc, String mid) {
        return rpc.ok("""
            {"sip":["https://ws.stream.qqmusic.qq.com/"],"midurlinfo":[{"songmid":"%s","result":0,"purl":"%s"}]}
            """.formatted(mid, rpc.param().path("filename").path(0).asText()));
    }

    private static CallerContext bound(String owner, String uin) {
        return CallerContext.user(owner, "binding-" + owner, null, null, null,
            Map.of("uin", uin, "musickey", "fixture-key", "encryptUin", "encoded-" + owner), Map.of());
    }

    private static QqProvider provider(SafeHttpClient transport) {
        return new QqProvider(transport, () -> Instant.parse("2026-12-10T00:00:00Z"), null);
    }

    private static JsonNode track(String mid, int id) {
        return json("""
            {"mid":"%s","id":%d,"title":"原名 (显示)","name":"原名","interval":112,
              "singer":[{"mid":"001TestSinger1","name":"Singer"}],"album":{"mid":"001TestAlbum01","name":"Album"}}
            """.formatted(mid, id).getBytes(StandardCharsets.UTF_8));
    }

    private static Call call(SafeHttpClient.Request request) {
        JsonNode root = json(request.body());
        for (var entry : root.properties()) {
            if (entry.getValue().has("method")) {
                return new Call(root, entry.getKey(), entry.getValue().path("method").asText(), entry.getValue().path("param"));
            }
        }
        throw new AssertionError("Expected a musicu request");
    }

    private static JsonNode json(byte[] body) {
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static Mono<SafeHttpClient.Response> reply(int status, String body) {
        return Mono.just(new SafeHttpClient.Response(status, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private static SafeHttpClient.Response qrResponse(String key) {
        byte[] png = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0x0d, 0x49, 0x48, 0x44, 0x52};
        String base64 = Base64.getEncoder().encodeToString(png);
        return reply(200, """
            {"code":0,"req":{"code":0,"data":{"qrcodeID":"%s","qrcode":"%s","expiresIn":300}}}
            """.formatted(key, base64)).block();
    }

    private static void fail(MusicErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(MusicException.class, error -> assertThat(error.errorCode()).isEqualTo(code));
    }

    private record Call(JsonNode root, String key, String method, JsonNode param) {
        Mono<SafeHttpClient.Response> ok(String data) {
            return reply(200, "{\"code\":0,\"" + key + "\":{\"code\":0,\"data\":" + data + "}}");
        }
    }
}
