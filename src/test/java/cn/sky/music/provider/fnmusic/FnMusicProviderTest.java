package cn.sky.music.provider.fnmusic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class FnMusicProviderTest {

    @Test
    void enforcesAccountOnlySha256LoginAndProxiedMedia() {
        AtomicReference<SafeHttpClient.Request> lastReq = new AtomicReference<>();
        SafeHttpClient stub = req -> {
            lastReq.set(req);
            if (req.url().endsWith("/user/password-login")) {
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("music-token=tok-xyz; HttpOnly; Path=/")),
                    "{\"code\":0,\"data\":{}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/user/me")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"guid\":\"u-99\",\"nickname\":\"Sky\"}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/track/metadata")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"audioSpec\":{\"format\":\"flac\",\"bitrate\":1024000},\"track\":{\"guid\":\"g-1\",\"title\":\"Hi\"}}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":0,\"data\":{\"list\":[{\"content\":\"[00:01.00]hello\"}]}}".getBytes(StandardCharsets.UTF_8)));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-08T00:00:00Z"));
        assertThat(fn.capability(MusicProvider.ExploreCapability.class)).isEmpty();
        assertThat(fn.requiresAccountForSearch()).isTrue();
        assertThat(fn.descriptor().allowedRelaySuffixes()).containsExactly("5ddd.com", "fnos.net");

        // 游客不可访问
        assertThatThrownBy(() -> fn.resolvePlay(CallerContext.guest(Map.of()), "g-1", "original").block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.AUTH_REQUIRED);

        String srvId = UUID.randomUUID().toString();
        String fixedDev = "0123456789abcdef0123456789abcdef";
        var confirmed = fn.confirmAuth("password", srvId, "https://nas.local:5666",
            Map.of("username", "sky", "password", "secret"), Map.of("deviceId", fixedDev), Map.of()).block();
        assertThat(confirmed.accountId()).isEqualTo("u-99");
        assertThat(confirmed.credentialFields().get("musicToken")).isEqualTo("tok-xyz");
        assertThat(FnMusicProvider.sha256Hex("secret")).hasSize(64);

        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "https://nas.local:5666", null,
            confirmed.credentialFields(), confirmed.deviceFields());
        var play = fn.resolvePlay(ctx, "g-1", "original").block();
        assertThat(play.delivery()).isInstanceOf(SameOriginMediaRef.class);
        assertThat(lastReq.get().headers().get("authx")).isNotEmpty();

        var lrc = fn.getLyrics(ctx, "g-1").block();
        assertThat(lastReq.get().url()).contains("/lyric/list?trackGUID=g-1");
        assertThat(lrc.unverifiedFormat()).isTrue();
        assertThat(lrc.tracks()).hasSize(1);
    }

    @Test
    void supportsJsonUserTokenNestedUserProfileMsgEnvelopeAndMusicBaseSuffix() {
        List<String> urls = new ArrayList<>();
        SafeHttpClient stub = req -> {
            urls.add(req.url());
            if (req.url().endsWith("/music/api/v1/user/password-login")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"msg\":\"ok\",\"data\":{\"userToken\":\"json-tok-1\"}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/music/api/v1/user/me")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"user\":{\"id\":\"uid-42\",\"name\":\"fn-alice\"}}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/track/metadata")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":5001,\"msg\":\"无效凭据\"}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-09T07:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        var confirmed = fn.confirmAuth("password", srvId, "http://10.255.255.246:5666/music/",
            Map.of("username", "alice", "password", "pw"), Map.of(), Map.of()).block();
        assertThat(confirmed).isNotNull();
        assertThat(confirmed.accountId()).isEqualTo("uid-42");
        assertThat(confirmed.profile().nickname()).isEqualTo("fn-alice");
        assertThat(confirmed.credentialFields().get("musicToken")).isEqualTo("json-tok-1");
        assertThat(urls).containsExactly(
            "http://10.255.255.246:5666/music/api/v1/user/password-login",
            "http://10.255.255.246:5666/music/api/v1/user/me");

        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "http://10.255.255.246:5666/music/", null,
            confirmed.credentialFields(), confirmed.deviceFields());
        assertThatThrownBy(() -> fn.getTracks(ctx, List.of("t1")).block())
            .isInstanceOf(MusicException.class)
            .hasMessageContaining("无效凭据");
    }

    @Test
    void computesDeterministicAuthxSignatureForGetAndPostRequests() throws Exception {
        String nonce = "123456";
        long ts = 1_700_000_000_000L;

        String getUrl = "http://10.255.255.246:5666/music/api/v1/track/list?size=50&sort=createdAt%2Cdesc&dropA=undefined&dropB=null&page=1";
        String getAuthx = FnMusicProvider.buildAuthxHeader(getUrl, null, nonce, ts);
        String canonical = "page=1&size=50&sort=createdAt,desc";
        String getDataHash = md5Hex(canonical.getBytes(StandardCharsets.UTF_8));
        String expectedGetSign = md5Hex(("NDzZTVxnRKP8Z0jXg1VAMonaG8akvh_/music/api/v1/track/list_"
            + nonce + "_" + ts + "_" + getDataHash + "_6D5602D4-A342-4799-A0F0-BB795E7167D0")
            .getBytes(StandardCharsets.UTF_8));
        assertThat(getAuthx).isEqualTo("nonce=123456&timestamp=1700000000000&sign=" + expectedGetSign);

        byte[] postBody = "{\"trackGUID\":\"t-99\"}".getBytes(StandardCharsets.UTF_8);
        String postUrl = "https://nas.local:5666/music/api/v1/favorite-track/create";
        String postAuthx = FnMusicProvider.buildAuthxHeader(postUrl, postBody, nonce, ts);
        String postDataHash = md5Hex(postBody);
        String expectedPostSign = md5Hex(("NDzZTVxnRKP8Z0jXg1VAMonaG8akvh_/music/api/v1/favorite-track/create_"
            + nonce + "_" + ts + "_" + postDataHash + "_6D5602D4-A342-4799-A0F0-BB795E7167D0")
            .getBytes(StandardCharsets.UTF_8));
        assertThat(postAuthx).isEqualTo("nonce=123456&timestamp=1700000000000&sign=" + expectedPostSign);
    }

    @Test
    void loadsVirtualAndCustomPlaylistsAlbumsArtistsAndPlaylistDetail() {
        List<String> requestedUrls = new ArrayList<>();
        SafeHttpClient stub = req -> {
            requestedUrls.add(req.url());
            if (req.url().endsWith("/playlist/list")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"pl-1\",\"name\":\"自建歌单\",\"coverId\":\"playlist_c1\",\"trackCount\":1}],\"total\":1}}");
            }
            if (req.url().contains("/track/list?page=1&size=1")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-1\",\"title\":\"Song A\",\"coverId\":\"track_a\"}],\"total\":42}}");
            }
            if (req.url().contains("/favorite-track/list?page=1&size=1")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-fav\",\"title\":\"Fav A\",\"album\":{\"guid\":\"al-1\",\"name\":\"Alb 1\",\"coverId\":\"album_f\"}}],\"total\":5}}");
            }
            if (req.url().contains("/album/list?page=2&size=50")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"al-51\",\"name\":\"Page 2 Album\",\"coverId\":\"album_51\"}],\"total\":51}}");
            }
            if (req.url().contains("/track/list?page=2&size=10")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-11\",\"title\":\"Song 11\",\"artists\":[{\"guid\":\"ar-1\",\"name\":\"Singer 1\"}],\"album\":{\"guid\":\"al-2\",\"name\":\"Alb 2\",\"coverId\":\"album_2\"},\"duration\":245000,\"accessStatus\":0},{\"guid\":\"tr-12\",\"title\":\"Missing File\",\"accessStatus\":1,\"duration\":1478}],\"total\":15}}");
            }
            if (req.url().contains("/favorite-track/list?page=1&size=20")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-fav\",\"title\":\"Fav A\",\"duration\":120000}],\"total\":1}}");
            }
            if (req.url().endsWith("/playlist/detail?guid=pl-1")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"pl-1\",\"name\":\"自建歌单\",\"coverId\":\"playlist_c1\",\"trackCount\":2}}");
            }
            if (req.url().contains("/track/playlist-detail/list?playlistGUID=pl-1&page=1&size=50")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-1\",\"title\":\"Song A\",\"duration\":200000}],\"total\":2}}");
            }
            if (req.url().endsWith("/album/detail?guid=al-9")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"al-9\",\"name\":\"Album Nine\",\"coverId\":\"album_9\",\"artists\":[{\"guid\":\"ar-9\",\"name\":\"Artist Nine\",\"coverId\":\"artist_9\"}]}}");
            }
            if (req.url().contains("/track/album-detail/list?albumGUID=al-9&page=1&size=200")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-a9\",\"title\":\"Track 9\",\"duration\":210000}],\"total\":1}}");
            }
            if (req.url().endsWith("/album/detail?guid=al-fallback")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"al-fallback\",\"name\":\"Fallback Album\",\"coverID\":\"album_fb\",\"artists\":[]}}");
            }
            if (req.url().contains("/track/album-detail/list?albumGUID=al-fallback&page=1&size=200")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-fb-1\",\"title\":\"FB 1\",\"artists\":[{\"guid\":\"ar-fb\",\"name\":\"Cola Lee\"}],\"duration\":164847},{\"guid\":\"tr-fb-2\",\"title\":\"FB 2\",\"artists\":[{\"guid\":\"ar-fb\",\"name\":\"Cola Lee\"}],\"duration\":95000}],\"total\":2}}");
            }
            if (req.url().endsWith("/artist/detail?guid=ar-9")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"ar-9\",\"name\":\"Artist Nine\",\"coverId\":\"artist_9\",\"bio\":\"Bio\"}}");
            }
            if (req.url().contains("/track/artist-detail/list?artistGUID=ar-9&page=1&size=100")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-a9\",\"title\":\"Track 9\",\"duration\":210000}],\"total\":1}}");
            }
            if (req.url().contains("/album/artist-detail/list?artistGUID=ar-9&page=1&size=100")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"al-9\",\"name\":\"Album Nine\",\"coverId\":\"album_9\"}],\"total\":1}}");
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-09T08:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.user("alice", "b1", srvId, "http://10.255.255.246:5666", null,
            Map.of("musicToken", "tok-1"), Map.of("deviceId", "0123456789abcdef0123456789abcdef"));

        var playlists = fn.getUserPlaylists(ctx).block();
        assertThat(playlists).hasSize(3);
        assertThat(playlists.get(0).ref().itemId()).isEqualTo(FnMusicProvider.VIRTUAL_ALL_TRACKS_ID);
        assertThat(playlists.get(0).title()).isEqualTo("全部歌曲");
        assertThat(playlists.get(0).trackCount()).isEqualTo(42);
        assertThat(playlists.get(0).coverProxyRef().itemId()).isEqualTo("track_a");
        assertThat(playlists.get(0).ownedByCaller()).isFalse();

        assertThat(playlists.get(1).ref().itemId()).isEqualTo(FnMusicProvider.VIRTUAL_FAVORITES_ID);
        assertThat(playlists.get(1).title()).isEqualTo("我喜欢的音乐");
        assertThat(playlists.get(1).trackCount()).isEqualTo(5);
        assertThat(playlists.get(1).coverProxyRef().itemId()).isEqualTo("album_f");

        assertThat(playlists.get(2).ref().itemId()).isEqualTo("pl-1");
        assertThat(playlists.get(2).title()).isEqualTo("自建歌单");

        var albums = fn.getSavedAlbums(ctx, 50, 50).block();
        assertThat(albums).hasSize(1);
        assertThat(albums.get(0).ref().itemId()).isEqualTo("al-51");
        assertThat(albums.get(0).title()).isEqualTo("Page 2 Album");

        var allDetail = fn.getPlaylist(ctx, FnMusicProvider.VIRTUAL_ALL_TRACKS_ID, 10, 10).block();
        assertThat(allDetail.summary().title()).isEqualTo("全部歌曲");
        assertThat(allDetail.total()).isEqualTo(15);
        assertThat(allDetail.hasMore()).isTrue();
        assertThat(allDetail.tracks()).hasSize(2);
        assertThat(allDetail.tracks().get(0).artists()).extracting("name").containsExactly("Singer 1");
        assertThat(allDetail.tracks().get(0).album().title()).isEqualTo("Alb 2");
        assertThat(allDetail.tracks().get(0).coverProxyRef().itemId()).isEqualTo("album_2");
        assertThat(allDetail.tracks().get(0).availabilityHint()).isEqualTo(AvailabilityHint.FREE_FULL);
        assertThat(allDetail.tracks().get(1).availabilityHint()).isEqualTo(AvailabilityHint.UNAVAILABLE);
        assertThat(allDetail.tracks().get(1).durationMs()).isEqualTo(1478L);

        var favDetail = fn.getPlaylist(ctx, FnMusicProvider.VIRTUAL_FAVORITES_ID, 0, 20).block();
        assertThat(favDetail.tracks()).hasSize(1);
        assertThat(favDetail.hasMore()).isFalse();

        var realPlDetail = fn.getPlaylist(ctx, "pl-1", 0, 50).block();
        assertThat(realPlDetail.tracks()).hasSize(1);
        assertThat(realPlDetail.total()).isEqualTo(2);
        assertThat(realPlDetail.hasMore()).isTrue();

        var alDetail = fn.getAlbum(ctx, "al-9").block();
        assertThat(alDetail.artists()).extracting("name").containsExactly("Artist Nine");
        assertThat(alDetail.tracks()).hasSize(1);

        var alFallback = fn.getAlbum(ctx, "al-fallback").block();
        assertThat(alFallback.summary().coverProxyRef().itemId()).isEqualTo("album_fb");
        assertThat(alFallback.artists()).extracting("name").containsExactly("Cola Lee");
        assertThat(alFallback.tracks()).hasSize(2);

        var arDetail = fn.getArtist(ctx, "ar-9").block();
        assertThat(arDetail.summary().name()).isEqualTo("Artist Nine");
        assertThat(arDetail.hotTracks()).hasSize(1);
        assertThat(arDetail.albums()).hasSize(1);
        assertThat(requestedUrls).anyMatch(u -> u.contains("/track/album-detail/list?albumGUID=al-9"));
    }

    @Test
    void toleratesVirtualProbeErrorsButPropagatesRebindRequiredOnUserPlaylists() {
        SafeHttpClient nonAuthFailStub = req -> {
            if (req.url().endsWith("/playlist/list")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"pl-only\",\"name\":\"Only\"}],\"total\":1}}");
            }
            return Mono.just(new SafeHttpClient.Response(500, Map.of(), new byte[0]));
        };
        var fn1 = new FnMusicProvider(nonAuthFailStub, () -> Instant.parse("2026-12-09T08:00:00Z"));
        CallerContext ctx = CallerContext.user("alice", "b1", UUID.randomUUID().toString(),
            "http://10.255.255.246:5666", null, Map.of("musicToken", "tok-1"), Map.of());
        var res = fn1.getUserPlaylists(ctx).block();
        assertThat(res).hasSize(1);
        assertThat(res.get(0).ref().itemId()).isEqualTo("pl-only");

        SafeHttpClient authExpiredStub = req -> {
            if (req.url().endsWith("/playlist/list")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[],\"total\":0}}");
            }
            return jsonOk("{\"code\":120001,\"msg\":\"token expired\"}");
        };
        var fn2 = new FnMusicProvider(authExpiredStub, () -> Instant.parse("2026-12-09T08:00:00Z"));
        assertThatThrownBy(() -> fn2.getUserPlaylists(ctx).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.REBIND_REQUIRED);
    }

    @Test
    void handlesSearchSuggestLyricsPlaybackMimesRecentAndPlaylistWrites() {
        List<SafeHttpClient.Request> requests = new ArrayList<>();
        SafeHttpClient stub = req -> {
            requests.add(req);
            if (req.url().contains("/search/track?q=hi&page=2&size=10")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"tr-s1\",\"title\":\"Found\",\"duration\":123000}],\"total\":25}}");
            }
            if (req.url().contains("/search/suggest?q=hi")) {
                return jsonOk("{\"code\":0,\"data\":{\"track\":[{\"guid\":\"tr-1\",\"title\":\"Hi Track\"}],\"album\":[{\"guid\":\"al-1\",\"name\":\"Hi Album\"}],\"artist\":[],\"playlist\":[]}}");
            }
            if (req.url().contains("/lyric/list?trackGUID=tr-lrc")) {
                return jsonOk("{\"code\":0,\"data\":{\"preferred\":\"lrc-2\",\"list\":[{\"guid\":\"lrc-1\",\"content\":\"[00:01.00]old\"},{\"guid\":\"lrc-2\",\"content\":\"[00:02.00]preferred line\"}]}}");
            }
            if (req.url().contains("/track/metadata?guid=tr-m4a")) {
                return jsonOk("{\"code\":0,\"data\":{\"audioSpec\":{\"format\":\"m4a\",\"bitrate\":320000},\"track\":{\"guid\":\"tr-m4a\",\"title\":\"AAC Track\",\"artists\":[{\"guid\":\"ar-1\",\"name\":\"Singer\"}],\"album\":{\"guid\":\"al-1\",\"name\":\"Alb\",\"coverId\":\"al_c\"}}}}");
            }
            if (req.url().contains("/play-history/list?page=1&size=15")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"track\":{\"guid\":\"tr-r1\",\"title\":\"Recent Song\",\"duration\":90000}}],\"total\":1}}");
            }
            if (req.url().endsWith("/favorite-track/create")) {
                return jsonOk("{\"code\":0,\"data\":{}}");
            }
            if (req.url().endsWith("/playlist/create")) {
                return jsonOk("{\"code\":0,\"data\":{\"guid\":\"pl-new\",\"name\":\"新建歌单\"}}");
            }
            if (req.url().endsWith("/playlist/add-track")
                || req.url().endsWith("/playlist/remove-track")
                || req.url().endsWith("/playlist/delete")) {
                return jsonOk("{\"code\":0,\"data\":{}}");
            }
            if (req.url().contains("/favorite-track/list?page=1&size=500")) {
                return jsonOk("{\"code\":0,\"data\":{\"list\":[{\"guid\":\"fav-1\"},{\"track\":{\"guid\":\"fav-2\"}}],\"total\":2}}");
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-09T09:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        CallerContext ctx = CallerContext.user("alice", "b1", srvId, "https://nas.local:5666/music", null,
            Map.of("musicToken", "tok-1"), Map.of());

        var searchRes = fn.search(ctx, "hi", SearchScope.TRACK, 10, 10).block();
        assertThat(searchRes.tracks().items()).extracting("title").containsExactly("Found");
        assertThat(searchRes.tracks().hasMore()).isTrue();

        var suggestions = fn.suggest(ctx, "hi").block();
        assertThat(suggestions).hasSize(2);
        assertThat(suggestions.get(0).scope()).isEqualTo(SearchScope.TRACK);
        assertThat(suggestions.get(0).ref().kind()).isEqualTo(ResourceKind.TRACK);
        assertThat(suggestions.get(1).scope()).isEqualTo(SearchScope.ALBUM);
        assertThat(suggestions.get(1).ref().kind()).isEqualTo(ResourceKind.ALBUM);

        var lrc = fn.getLyrics(ctx, "tr-lrc").block();
        assertThat(lrc.tracks()).hasSize(1);
        assertThat(lrc.tracks().get(0).content()).isEqualTo("[00:02.00]preferred line");

        var tracks = fn.getTracks(ctx, List.of("tr-m4a")).block();
        assertThat(tracks).hasSize(1);
        assertThat(tracks.get(0).title()).isEqualTo("AAC Track");
        assertThat(tracks.get(0).coverProxyRef().itemId()).isEqualTo("al_c");

        var play = fn.resolvePlay(ctx, "tr-m4a", "original").block();
        assertThat(((SameOriginMediaRef) play.delivery()).contentTypeHint()).isEqualTo("audio/mp4");

        var recent = fn.getRecentTracks(ctx, 15).block();
        assertThat(recent).hasSize(1);
        assertThat(recent.get(0).title()).isEqualTo("Recent Song");

        var likes = fn.getLikedTrackIds(ctx).block();
        assertThat(likes).containsExactlyInAnyOrder("fav-1", "fav-2");

        fn.setTrackLiked(ctx, "tr-99", true).block();
        var created = fn.createPlaylist(ctx, "新建歌单", true).block();
        assertThat(created.ref().itemId()).isEqualTo("pl-new");
        fn.addTracksToPlaylist(ctx, "pl-new", List.of("tr-1", "tr-2")).block();
        fn.removeTracksFromPlaylist(ctx, "pl-new", List.of("tr-1"), List.of(0)).block();
        fn.deletePlaylist(ctx, "pl-new").block();

        String favCreateBody = new String(requests.stream()
            .filter(r -> r.url().endsWith("/favorite-track/create"))
            .findFirst().orElseThrow().body(), StandardCharsets.UTF_8);
        assertThat(favCreateBody).contains("\"trackGUID\":\"tr-99\"");

        String createPlBody = new String(requests.stream()
            .filter(r -> r.url().endsWith("/playlist/create"))
            .findFirst().orElseThrow().body(), StandardCharsets.UTF_8);
        assertThat(createPlBody).isEqualTo("{\"name\":\"新建歌单\"}");

        String addTrackBody = new String(requests.stream()
            .filter(r -> r.url().endsWith("/playlist/add-track"))
            .findFirst().orElseThrow().body(), StandardCharsets.UTF_8);
        assertThat(addTrackBody).contains("\"guid\":\"pl-new\"").contains("\"trackGUIDs\":[\"tr-1\",\"tr-2\"]");

        assertThatThrownBy(() -> fn.deletePlaylist(ctx, FnMusicProvider.VIRTUAL_ALL_TRACKS_ID).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.FORBIDDEN);
        assertThatThrownBy(() -> fn.addTracksToPlaylist(ctx, FnMusicProvider.VIRTUAL_FAVORITES_ID, List.of("tr-1")).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.FORBIDDEN);
    }

    private static Mono<SafeHttpClient.Response> jsonOk(String json) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
    }

    private static String md5Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
    }
}
