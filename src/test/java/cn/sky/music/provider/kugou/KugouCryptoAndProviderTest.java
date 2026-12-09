package cn.sky.music.provider.kugou;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/**
 * 酷狗 5 类签名向量（与 Node {@code node:crypto} 及 {@code KuGouMusicApi@v1.6.3} {@code util/helper.js} 对拍）
 * 及每用户独立 {@code dfid/mid}、大小写敏感 {@code opaqueIds}、独立歌词域名回归测试。
 */
class KugouCryptoAndProviderTest {

    @Test
    void matchesDeterministicNodeCryptoVectors() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("clienttime", "1700000000");
        params.put("appid", "1005");
        params.put("keyword", "周杰伦");
        params.put("page", "1");
        String body = "{\"hash\":\"ABCDEF0123456789\"}";

        assertThat(KugouCrypto.signatureWebParams(params, body))
            .isEqualTo("5c00abfbfe490697fd9329fe3bdff4d5");
        assertThat(KugouCrypto.signatureAndroidParams(params, body, false))
            .isEqualTo("6b98ed87b3e5d15b99562a1710c72aa7");
        assertThat(KugouCrypto.signatureAndroidParams(params, body, true))
            .isEqualTo("9e5434aa200da81a6e14df2e79044ebd");
        assertThat(KugouCrypto.signatureRegisterParams(params))
            .isEqualTo("ad0bcb628f83d189170e9f422c4b22f0");
        assertThat(KugouCrypto.signParams(params, body))
            .isEqualTo("6de3d38e58d703bec5d43a52ef73e530");
        assertThat(KugouCrypto.signParamsKey("1700000000", "1005", "20489", false))
            .isEqualTo("a1f65b6a8fe7e191521406ce8661ae02");
        assertThat(KugouCrypto.signParamsKey("1700000000", "3116", "10518", true))
            .isEqualTo("3d112325e4d84aaf58a21cb9cda51234");

        String plain = "{\"mobile\":\"13800138000\",\"code\":\"123456\"}";
        var aes = KugouCrypto.aesEncryptLogin(plain, "fixedkey12345678");
        assertThat(aes.cipherHex())
            .isEqualTo("3d991330d89ac1e611da70d64d07bd054faf3df5af29a2a9f2232d48b99e32349cb9093d8c5b196a2642217865c15aa7");
        assertThat(KugouCrypto.aesDecryptLogin(aes.cipherHex(), "fixedkey12345678"))
            .isEqualTo(plain);

        String pkJson = "{\"clienttime_ms\":1700000000000,\"key\":\"fixedkey12345678\"}";
        assertThat(KugouCrypto.rsaEncryptLogin(pkJson))
            .isEqualTo("7488878944c9c3a4083d596e9d6b8d1e5f343991acc553999d7f85a7b605ad0744c38bf08a0797c8ebaa5fc3661c1c6b1be5de59b2c5544eccc36d963433e9ddbb6d9eff7c2a40f4418e9e0da050888e1bb548c97d7976d8d09bb567b0c5f8d5960577cf1918ca82f422a187820ff0ff1c2834d1419205afe96cfa8b7324b180");
    }

    @Test
    void qrAndSmsAuthUseDedicatedKugouHostsAndDecryptSecuParams() {
        List<String> seenUrls = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            seenUrls.add(req.url());
            if (req.url().startsWith("https://login-user.kugou.com/v2/qrcode")) {
                assertThat(req.url()).contains("signature=", "uuid=", "clientver=1000");
                String json = "{\"status\":1,\"data\":{\"qrcode\":\"kg-qr-99\",\"qrcode_img\":\"data:image/png;base64,AA==\"}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://login-user.kugou.com/v2/get_userinfo_qrcode")) {
                assertThat(req.url()).contains("qrcode=kg-qr-99", "signature=", "uuid=", "clientver=1000");
                String json = "{\"status\":1,\"data\":{\"status\":4,\"token\":\"kg-tok-qr\",\"userid\":\"5511\",\"nickname\":\"KgQr\"}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://login.user.kugou.com/v7/send_mobile_code")) {
                String body = new String(req.body(), StandardCharsets.UTF_8);
                assertThat(body).contains("13800138000", "\"businessid\":5", "\"plat\":3");
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), "{\"status\":1,\"data\":{}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://loginserviceretry.kugou.com/v7/login_by_verifycode")) {
                String body = new String(req.body(), StandardCharsets.UTF_8);
                assertThat(body).contains("\"mobile\":\"13*****0\"", "\"pk\":\"", "\"params\":\"", "\"key\":\"");
                assertThat(req.headers()).containsEntry("support-calm", List.of("1"));
                String json = "{\"status\":1,\"data\":{\"userid\":\"7788\",\"token\":\"sms-tok\",\"nickname\":\"KgSms\",\"t1\":\"t1-val\"}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        KugouProvider provider = new KugouProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"));
        var qrStart = provider.startAuth("qr", null, null, Map.of(), Map.of("mid", "m1", "dfid", "d1")).block();
        assertThat(qrStart).isNotNull();
        assertThat(qrStart.qrKey()).isEqualTo("kg-qr-99");
        var qrPoll = provider.pollAuth("qr", null, null, qrStart.sessionState(), Map.of()).block();
        assertThat(qrPoll.state()).isEqualTo(PollState.CONFIRMED);
        assertThat(qrPoll.credentialFields()).containsEntry("token", "kg-tok-qr").containsEntry("userid", "5511");

        var smsStart = provider.startAuth("sms", null, null, Map.of("phone", "13800138000"), Map.of("mid", "m1", "dfid", "d1")).block();
        assertThat(smsStart).isNotNull();
        assertThat(smsStart.smsSent()).isTrue();
        assertThat(smsStart.immediateConfirmReady()).isTrue();
        var smsConfirm = provider.confirmAuth("sms", null, null, Map.of("code", "123456"), smsStart.sessionState(), Map.of()).block();
        assertThat(smsConfirm).isNotNull();
        assertThat(smsConfirm.accountId()).isEqualTo("7788");
        assertThat(smsConfirm.credentialFields()).containsEntry("token", "sms-tok").containsEntry("userid", "7788");
        assertThat(seenUrls).hasSize(4);

        // QR confirm 严禁接受客户端 input 注入任意 token/userid
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            provider.confirmAuth("qr", null, null,
                Map.of("token", "forged-tok", "userid", "9999"),
                Map.of("mid", "m1", "dfid", "-"), Map.of()).block())
            .isInstanceOf(cn.sky.music.spi.MusicException.class);

        // 首次绑定无有效 dfid 时，r_register_dev 失败绝不把占位符 "-" 持久化到 deviceFields
        SafeHttpClient failRegHttp = req -> Mono.error(new RuntimeException("offline"));
        KugouProvider noDfidProvider = new KugouProvider(failRegHttp, () -> Instant.parse("2026-12-08T00:00:00Z"));
        var qrConfirmed = noDfidProvider.confirmAuth("qr", null, null, Map.of(),
            Map.of("token", "srv-tok", "userid", "5511", "mid", "m-fresh", "dfid", "-"), Map.of()).block();
        assertThat(qrConfirmed).isNotNull();
        assertThat(qrConfirmed.deviceFields()).containsEntry("mid", "m-fresh").doesNotContainKey("dfid");
    }

    @Test
    void preservesCaseSensitiveOpaqueIdsPerUserDeviceFieldsAndLyricsHost() {
        List<SafeHttpClient.Request> seen = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            seen.add(req);
            if (req.url().contains("/v3/album_audio/audio")) {
                String json = """
                    {"errcode":0,"data":[[{
                      "FileHash":"AbCdEf0123456789aBcDeF0123456789",
                      "MixSongID":"987654321",
                      "EMixSongID":"eMixCaseSensitive9X",
                      "SongName":"七里香",
                      "SingerName":"周杰伦",
                      "Image":"http://imge.kugou.com/stdmusic/{size}/cover.jpg",
                      "Duration":299,
                      "Privilege":8
                    }]]}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://lyrics.kugou.com/v1/search")) {
                String json = """
                    {"errcode":0,"candidates":[{"id":"111","accesskey":"KEY999"}]}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://lyrics.kugou.com/download")) {
                String lrc = Base64.getEncoder().encodeToString("[00:01.00]窗外的麻雀".getBytes(StandardCharsets.UTF_8));
                String json = "{\"errcode\":0,\"content\":\"" + lrc + "\"}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        KugouProvider provider = new KugouProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"));
        CallerContext userA = CallerContext.user(
            "alice", "bind-a", null, null, null,
            Map.of("userid", "u100", "token", "tok-a"),
            Map.of("mid", "mid-alice-001", "dfid", "dfid-alice-999"));

        var tracks = provider.getTracks(userA, List.of("AbCdEf0123456789aBcDeF0123456789")).block();
        assertThat(tracks).hasSize(1);
        assertThat(tracks.get(0).ref().itemId()).isEqualTo("AbCdEf0123456789aBcDeF0123456789");
        assertThat(tracks.get(0).opaqueIds())
            .containsEntry("hash", "AbCdEf0123456789aBcDeF0123456789")
            .containsEntry("mixSongId", "987654321")
            .containsEntry("emixsongid", "eMixCaseSensitive9X");
        assertThat(tracks.get(0).coverUrl()).isEqualTo("https://imge.kugou.com/stdmusic/480/cover.jpg");
        assertThat(seen.get(0).headers()).containsEntry("mid", List.of("mid-alice-001"));
        assertThat(seen.get(0).headers()).containsEntry("dfid", List.of("dfid-alice-999"));
        assertThat(seen.get(0).url()).contains("signature=");

        var lyric = provider.getLyrics(userA, "AbCdEf0123456789aBcDeF0123456789").block();
        assertThat(lyric).isNotNull();
        assertThat(lyric.tracks()).hasSize(1);
        assertThat(lyric.tracks().get(0).fallbackText()).isEqualTo("窗外的麻雀");
        assertThat(tracks.get(0).coverProxyRef()).isNotNull();
        assertThat(tracks.get(0).coverProxyRef().kind()).isEqualTo(ResourceKind.COVER);

        var proxyReq = provider.buildMediaRequest(CallerContext.guest(Map.of()),
            tracks.get(0).coverProxyRef(), null, null, null).block();
        assertThat(proxyReq).isNotNull();
        assertThat(proxyReq.expectImage()).isTrue();
        assertThat(proxyReq.url()).isEqualTo("https://imge.kugou.com/stdmusic/480/cover.jpg");

        // 拒绝非 COVER 与非酷狗域名
        assertThatThrownBy(() -> provider.buildMediaRequest(CallerContext.guest(Map.of()),
            new ResourceRef("kugou", null, ResourceKind.TRACK, "abc"), null, null, null).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN);

        String evilB64 = Base64.getUrlEncoder().withoutPadding().encodeToString("https://169.254.169.254/a.jpg".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> provider.buildMediaRequest(CallerContext.guest(Map.of()),
            new ResourceRef("kugou", null, ResourceKind.COVER, "u:" + evilB64), null, null, null).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode()).isEqualTo(MusicErrorCode.INVALID_REF);
    }

    @Test
    void authenticatedEndpointsSendXRouterHeadersAndParseProfilePlaylists() {
        List<SafeHttpClient.Request> requests = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            requests.add(req);
            if (req.url().contains("/v3/get_my_info")) {
                assertThat(req.method()).isEqualTo("POST");
                assertThat(req.url()).contains("plat=1");
                assertThat(req.headers()).containsEntry("x-router", List.of("usercenter.kugou.com"));
                String body = new String(req.body(), StandardCharsets.UTF_8);
                assertThat(body).contains("\"visit_time\":", "\"usertype\":1", "\"p\":\"", "\"userid\":123456");
                String json = """
                    {"status":1,"errcode":0,"data":{"nickname":"酷狗测试号","pic":"http://imge.kugou.com/avatar/{size}/u.jpg","is_vip":1}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/v7/get_all_list")) {
                assertThat(req.method()).isEqualTo("POST");
                assertThat(req.url()).contains("plat=1");
                assertThat(req.headers()).containsEntry("x-router", List.of("cloudlist.service.kugou.com"));
                String body = new String(req.body(), StandardCharsets.UTF_8);
                assertThat(body).contains("\"total_ver\":979", "\"type\":2", "\"token\":\"tok-kg\"");
                String json = """
                    {"status":1,"errcode":0,"data":{"info":[
                      {"global_collection_id":"collection_3_123456_2","listid":2,"name":"我喜欢","pic":"http://imge.kugou.com/stdmusic/{size}/like.jpg","count":18,"list_create_userid":"123456","list_create_username":"酷狗测试号","is_pri":0,"list_ver":11},
                      {"global_collection_id":"","listid":"","name":""},
                      {"global_collection_id":"collection_2_999_1","listid":1,"name":"他人的歌单","count":5,"list_create_userid":"999999","is_pri":0,"list_ver":3}
                    ]}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/pubsongs/v2/get_other_list_file_nofilt")) {
                assertThat(req.method()).isEqualTo("GET");
                assertThat(req.url()).contains("area_code=1", "plat=1", "global_collection_id=collection_3_123456_2");
                String json = """
                    {"status":1,"errcode":0,"data":{"name":"我喜欢","count":1,"pic":"http://imge.kugou.com/stdmusic/{size}/like.jpg","list":[{
                      "hash":"FEDCBA9876543210FEDCBA9876543210",
                      "name":"晴天",
                      "singerinfo":[{"id":"88","name":"周杰伦"}],
                      "trans_param":{"union_cover":"http://imge.kugou.com/stdmusic/{size}/song.jpg"},
                      "timelen":269000,
                      "privilege":0
                    }]}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/v3/search/song")) {
                assertThat(req.headers()).containsEntry("x-router", List.of("complexsearch.kugou.com"));
                assertThat(req.url()).contains("platform=AndroidFilter");
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), "{\"errcode\":0,\"data\":{\"total\":0,\"lists\":[]}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/v5/url")) {
                assertThat(req.headers()).containsEntry("x-router", List.of("trackercdn.kugou.com"));
                assertThat(req.url()).contains("hash=fedcba9876543210fedcba9876543210", "cmd=26");
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"status\":1,\"url\":[\"http://fs.w.kugou.com/test.mp3\"],\"extName\":\"mp3\",\"bitRate\":128000}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        KugouProvider provider = new KugouProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"));
        CallerContext user = CallerContext.user("u1", "b1", null, null, null,
            Map.of("userid", "123456", "token", "tok-kg"),
            Map.of("mid", "m-kg", "dfid", "dfid-kg"));

        var profile = provider.getProfile(user).block();
        assertThat(profile).isNotNull();
        assertThat(profile.nickname()).isEqualTo("酷狗测试号");
        assertThat(profile.avatarUrl()).isEqualTo("https://imge.kugou.com/avatar/480/u.jpg");
        assertThat(profile.vip()).isTrue();

        var playlists = provider.getUserPlaylists(user).block();
        assertThat(playlists).hasSize(2);
        assertThat(playlists.get(0).title()).isEqualTo("我喜欢");
        assertThat(playlists.get(0).ownedByCaller()).isTrue();
        assertThat(playlists.get(1).ownedByCaller()).isFalse();

        var detail = provider.getPlaylist(user, "collection_3_123456_2", 0, 50).block();
        assertThat(detail).isNotNull();
        assertThat(detail.tracks()).hasSize(1);
        assertThat(detail.tracks().get(0).artists().get(0).name()).isEqualTo("周杰伦");
        assertThat(detail.tracks().get(0).durationMs()).isEqualTo(269_000L);
        assertThat(detail.tracks().get(0).coverUrl()).isEqualTo("https://imge.kugou.com/stdmusic/480/song.jpg");

        var sr = provider.search(CallerContext.guest(Map.of()), "晴天", cn.sky.music.spi.model.MusicModels.SearchScope.TRACK, 0, 10).block();
        assertThat(sr).isNotNull();

        var play = provider.resolvePlay(user, "FEDCBA9876543210FEDCBA9876543210", "128").block();
        assertThat(play).isNotNull();
        assertThat(requests).hasSize(5);
    }
}
