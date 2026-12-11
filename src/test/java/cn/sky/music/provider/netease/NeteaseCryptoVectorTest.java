package cn.sky.music.provider.netease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** 强断言（绝不使用 assumeTrue 跳过）：vectors.json 缺失即直接失败。 */
class NeteaseCryptoVectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void guestCloudSearchUsesThePcRouteAndMapsResultPrivileges() {
        SafeHttpClient upstream = req -> {
            if (req.url().endsWith("/weapi/register/anonimous")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of("Set-Cookie", List.of("MUSIC_A=guest; Path=/")),
                    "{\"code\":200}".getBytes(StandardCharsets.UTF_8)));
            }
            if (!req.url().equals("https://interface.music.163.com/eapi/cloudsearch/pc")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":50000005}".getBytes(StandardCharsets.UTF_8)));
            }
            assertThat(req.headers().get("Cookie").getFirst()).contains("MUSIC_A=guest").doesNotContain("MUSIC_U=");
            String body = new String(req.body(), StandardCharsets.UTF_8);
            assertThat(body).startsWith("params=");
            assertThat(NeteaseCrypto.eapiReqDecrypt(URLDecoder.decode(body.substring("params=".length()), StandardCharsets.UTF_8)))
                .startsWith("/api/cloudsearch/pc-")
                .contains("\"s\":\"晴天\"", "\"type\":1", "\"offset\":3", "\"limit\":2");
            String answer = """
                {"code":200,"result":{"songCount":12,
                  "songs":[{"id":186016,"name":"晴天","dt":269000,"fee":0,"ar":[{"id":6452,"name":"周杰伦"}],
                            "al":{"id":18912,"name":"叶惠美"}}],
                  "privileges":[{"id":186016,"st":0,"fee":1}]}}
                """;
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), answer.getBytes(StandardCharsets.UTF_8)));
        };
        var provider = new NeteaseProvider(upstream, Instant::now);

        var page = provider.search(CallerContext.guest(Map.of()), "晴天", SearchScope.TRACK, 3, 2).block().tracks();

        assertThat(page.total()).isEqualTo(12);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.items()).singleElement().satisfies(track -> {
            assertThat(track.title()).isEqualTo("晴天");
            assertThat(track.availabilityHint()).isEqualTo(AvailabilityHint.VIP_OR_PAID);
        });
    }

    @Test
    void cloudSearchDoesNotTurnAnUpstreamBusinessErrorIntoZeroMatches() {
        var provider = new NeteaseProvider(req -> Mono.just(new SafeHttpClient.Response(200, Map.of(),
            "{\"code\":50000005}".getBytes(StandardCharsets.UTF_8))), Instant::now);
        var caller = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("cookie", "MUSIC_U=test"), Map.of());

        assertThatThrownBy(() -> provider.search(caller, "晴天", SearchScope.TRACK, 0, 5).block())
            .isInstanceOf(MusicException.class)
            .satisfies(error -> assertThat(((MusicException) error).errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
    }

    @Test
    void savedAlbumsReadTheBoundAccountAndPageByUpstreamRows() {
        var caller = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("cookie", "MUSIC_U=test"), Map.of());
        var provider = new NeteaseProvider(req -> {
            assertThat(req.url()).isEqualTo("https://music.163.com/weapi/album/sublist");
            assertThat(req.headers().get("Cookie").getFirst()).contains("MUSIC_U=test");
            String answer = """
                {"code":200,"count":20,"hasMore":true,"data":[
                    {"id":42,"name":"收藏专辑","picUrl":"http://p1.music.163.com/cover.jpg"},{}
                ]}
                """;
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), answer.getBytes(StandardCharsets.UTF_8)));
        }, Instant::now);

        var page = provider.getSavedAlbumPage(caller, 4, 2).block();

        assertThat(page.items()).singleElement().satisfies(album -> {
            assertThat(album.ref().itemId()).isEqualTo("42");
            assertThat(album.title()).isEqualTo("收藏专辑");
            assertThat(album.coverUrl()).isEqualTo("https://p1.music.163.com/cover.jpg");
        });
        assertThat(page.total()).isEqualTo(20);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextOffset()).isEqualTo(6);
    }

    @Test
    void matchesDeterministicNodeCryptoVectorsIncludingFixedX25519() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/vectors.json")) {
            assertThat(in).as("src/test/resources/vectors.json must exist (0 skipped)").isNotNull();
            JsonNode v = MAPPER.readTree(in);

            // WEAPI
            JsonNode weapi = v.path("weapi");
            var weapiOut = NeteaseCrypto.weapi(weapi.path("json").asText(), weapi.path("secretKey").asText());
            assertThat(weapiOut.get("params")).isEqualTo(weapi.path("params").asText());
            assertThat(weapiOut.get("encSecKey")).isEqualTo(weapi.path("encSecKey").asText());

            // EAPI
            JsonNode eapi = v.path("eapi");
            var eapiOut = NeteaseCrypto.eapi(eapi.path("url").asText(), eapi.path("text").asText());
            assertThat(eapiOut.get("params")).isEqualTo(eapi.path("params").asText());
            assertThat(NeteaseCrypto.eapiReqDecrypt(eapiOut.get("params"))).contains(eapi.path("text").asText());

            // LinuxAPI
            JsonNode linux = v.path("linuxapi");
            assertThat(NeteaseCrypto.linuxapi(linux.path("json").asText()).get("eparams"))
                .isEqualTo(linux.path("eparams").asText());

            // Anonymous XOR username
            JsonNode anon = v.path("anonymous");
            assertThat(NeteaseCrypto.encodeAnonymousUsername(anon.path("deviceId").asText()))
                .isEqualTo(anon.path("username").asText());

            // Fixed both-sides X25519 + HKDF-SHA256 + AES-128-GCM envelope (S)
            JsonNode x = v.path("x25519");
            byte[] envelope = NeteaseCrypto.sealX25519Envelope(
                HEX.parseHex(x.path("clientPrivHex").asText()),
                HEX.parseHex(x.path("clientPubHex").asText()),
                HEX.parseHex(x.path("serverPubHex").asText()),
                HEX.parseHex(x.path("ivHex").asText()),
                x.path("info").asText().getBytes(StandardCharsets.UTF_8),
                x.path("plaintext").asText().getBytes(StandardCharsets.UTF_8));
            assertThat(HEX.formatHex(envelope)).isEqualTo(x.path("envelopeHex").asText());
        }
    }

    @Test
    void upgradesOnlyKnownNeteaseCdnHostsToHttps() {
        assertThat(NeteaseCrypto.upgradeKnownCdnToHttps("http://m801.music.126.net/a.mp3"))
            .isEqualTo("https://m801.music.126.net/a.mp3");
        assertThat(NeteaseCrypto.upgradeKnownCdnToHttps("http://p1.music.163.com/cover.jpg"))
            .isEqualTo("https://p1.music.163.com/cover.jpg");
        assertThat(NeteaseCrypto.upgradeKnownCdnToHttps("http://evil.example.com/a.mp3"))
            .isEqualTo("http://evil.example.com/a.mp3");
    }

    @Test
    void qrAuthUsesEapiWithType3AndPreservesSetCookie() {
        SafeHttpClient stubHttp = req -> {
            String form = new String(req.body(), StandardCharsets.UTF_8);
            assertThat(form).startsWith("params=");
            String paramsHex = URLDecoder.decode(form.substring("params=".length()), StandardCharsets.UTF_8);
            String plain = NeteaseCrypto.eapiReqDecrypt(paramsHex);
            if (req.url().equals("https://interfacepc.music.163.com/eapi/login/qrcode/unikey")) {
                assertThat(plain).contains("/api/login/qrcode/unikey", "\"type\":3", "\"e_r\":false", "\"deviceId\":\"dev-1\"");
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":200,\"unikey\":\"uk-99\"}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://interfacepc.music.163.com/eapi/login/qrcode/client/login")) {
                assertThat(plain).contains("/api/login/qrcode/client/login", "\"key\":\"uk-99\"", "\"type\":3", "\"e_r\":false");
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("MUSIC_U=tok123; Path=/; HttpOnly", "__csrf=abc; Path=/")),
                    "{\"code\":803,\"message\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
            }
            throw new AssertionError("Unexpected URL: " + req.url());
        };
        var provider = new NeteaseProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"));
        var started = provider.startAuth("qr", null, null, Map.of(), Map.of("deviceId", "dev-1")).block();
        assertThat(started).isNotNull();
        assertThat(started.qrKey()).isEqualTo("uk-99");
        assertThat(started.qrUrl()).isEqualTo("https://music.163.com/login?codekey=uk-99");

        var polled = provider.pollAuth("qr", null, null, started.sessionState(), Map.of()).block();
        assertThat(polled).isNotNull();
        assertThat(polled.state()).isEqualTo(PollState.CONFIRMED);
        assertThat(polled.credentialFields().get("cookie")).isEqualTo("MUSIC_U=tok123; __csrf=abc");
    }

    @Test
    void qrFlowPreserves52CharDeviceIdForwardsNmtidMergesSetCookiesAndConfirmsProfile() {
        List<String> urls = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            urls.add(req.url());
            if (req.url().equals("https://interfacepc.music.163.com/eapi/login/qrcode/unikey")) {
                String form = new String(req.body(), StandardCharsets.UTF_8);
                String plain = NeteaseCrypto.eapiReqDecrypt(URLDecoder.decode(form.substring("params=".length()), StandardCharsets.UTF_8));
                assertThat(plain).matches("(?s).*\"deviceId\":\"[0-9A-F]{52}\".*");
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("NMTID=nmt-init-1; Path=/", "MUSIC_U=; Max-Age=0; Path=/")),
                    "{\"code\":200,\"unikey\":\"uk-52\"}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://interfacepc.music.163.com/eapi/login/qrcode/client/login")) {
                String form = new String(req.body(), StandardCharsets.UTF_8);
                String plain = NeteaseCrypto.eapiReqDecrypt(URLDecoder.decode(form.substring("params=".length()), StandardCharsets.UTF_8));
                assertThat(plain).contains("\"NMTID\":\"nmt-init-1\"");
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of(
                        "MUSIC_U=old; Path=/",
                        "MUSIC_U=; Max-Age=0; Path=/",
                        "MUSIC_U=fresh-u; Path=/; HttpOnly",
                        "__csrf=csrf-99; Path=/")),
                    "{\"code\":803,\"message\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://music.163.com/weapi/w/nuser/account/get")) {
                String cookieHdr = String.join("; ", req.headers().getOrDefault("Cookie", List.of()));
                assertThat(cookieHdr)
                    .contains("MUSIC_U=fresh-u")
                    .contains("__csrf=csrf-99")
                    .contains("NMTID=nmt-init-1")
                    .contains("__remember_me=true")
                    .contains("appver=3.1.17.204416");
                assertThat(new String(req.body(), StandardCharsets.UTF_8)).contains("params=").contains("encSecKey=");
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":200,\"account\":{\"id\":123456,\"vipType\":1},\"profile\":{\"nickname\":\"Sky\"}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            throw new AssertionError("Unexpected URL: " + req.url());
        };
        var provider = new NeteaseProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"));
        var started = provider.startAuth("qr", null, null, Map.of(), Map.of()).block();
        assertThat(started).isNotNull();
        assertThat(started.sessionState().get("deviceId")).matches("[0-9A-F]{52}");
        assertThat(started.sessionState().get("nmtid")).isEqualTo("nmt-init-1");

        var polled = provider.pollAuth("qr", null, null, started.sessionState(), Map.of()).block();
        assertThat(polled).isNotNull();
        assertThat(polled.state()).isEqualTo(PollState.CONFIRMED);
        assertThat(polled.updatedSessionState().get("cookie")).isEqualTo("MUSIC_U=fresh-u; __csrf=csrf-99");

        var confirmed = provider.confirmAuth("qr", null, null, Map.of(), polled.updatedSessionState(), Map.of()).block();
        assertThat(confirmed).isNotNull();
        assertThat(confirmed.accountId()).isEqualTo("123456");
        assertThat(confirmed.profile().nickname()).isEqualTo("Sky");
        assertThat(confirmed.deviceFields().get("nmtid")).isEqualTo("nmt-init-1");
        assertThat(confirmed.deviceFields().get("deviceId")).matches("[0-9A-F]{52}");
        assertThat(urls).containsExactly(
            "https://interfacepc.music.163.com/eapi/login/qrcode/unikey",
            "https://interfacepc.music.163.com/eapi/login/qrcode/client/login",
            "https://music.163.com/weapi/w/nuser/account/get");

        // Package helper coverage for Max-Age=0 deletion
        assertThat(NeteaseProvider.mergeSetCookies(List.of(
            "MUSIC_U=stale; Path=/",
            "MUSIC_U=; Path=/; Max-Age=0",
            "NMTID=nmt-x; HttpOnly"
        ))).isEqualTo("NMTID=nmt-x");
    }

    @Test
    void smsAndPasswordFlowsSendFullClientCookiesCheckErrorsAndUseWLoginCellphone() {
        AtomicInteger smsAttempt = new AtomicInteger();
        SafeHttpClient stubHttp = req -> {
            String cookieHdr = String.join("; ", req.headers().getOrDefault("Cookie", List.of()));
            assertThat(cookieHdr)
                .contains("__remember_me=true")
                .contains("ntes_kaola_ad=1")
                .contains("_ntes_nuid=")
                .contains("_ntes_nnid=")
                .contains("WNMCID=")
                .contains("osver=")
                .contains("os=pc")
                .contains("appver=3.1.17.204416");
            String body = new String(req.body(), StandardCharsets.UTF_8);
            assertThat(body).contains("params=").contains("encSecKey=");

            if (req.url().equals("https://music.163.com/weapi/sms/captcha/sent")) {
                if (smsAttempt.getAndIncrement() == 0) {
                    return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                        "{\"code\":405,\"message\":\"发送间隔过短\"}".getBytes(StandardCharsets.UTF_8)));
                }
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("NMTID=nmt-sms-1; Path=/")),
                    "{\"code\":200,\"data\":true}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://music.163.com/weapi/w/login/cellphone")) {
                if (smsAttempt.get() == 2) {
                    return Mono.just(new SafeHttpClient.Response(200,
                        Map.of("Set-Cookie", List.of("MUSIC_U=sms-u; Path=/", "__csrf=sms-csrf; Path=/")),
                        "{\"code\":200}".getBytes(StandardCharsets.UTF_8)));
                }
                if (smsAttempt.get() == 3) {
                    return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                        "{\"code\":502,\"message\":\"bad password\"}".getBytes(StandardCharsets.UTF_8)));
                }
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":200}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://music.163.com/weapi/w/nuser/account/get")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":200,\"account\":{\"id\":777,\"vipType\":0},\"profile\":{\"nickname\":\"PhoneUser\"}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            throw new AssertionError("Unexpected URL: " + req.url());
        };
        var provider = new NeteaseProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"));

        assertThatThrownBy(() -> provider.startAuth("sms", null, null,
            Map.of("phone", "13800138000", "countryCode", "+86"), Map.of()).block())
            .isInstanceOf(MusicException.class)
            .satisfies(err -> assertThat(((MusicException) err).errorCode()).isEqualTo(MusicErrorCode.RATE_LIMITED));

        var started = provider.startAuth("sms", null, null,
            Map.of("phone", "13800138000", "countryCode", "+86"), Map.of()).block();
        assertThat(started).isNotNull();
        assertThat(started.sessionState().get("countryCode")).isEqualTo("86");
        assertThat(started.sessionState().get("nmtid")).isEqualTo("nmt-sms-1");

        var smsConfirmed = provider.confirmAuth("sms", null, null,
            Map.of("phone", "13800138000", "countryCode", "+86", "captcha", "1234"),
            started.sessionState(), Map.of()).block();
        assertThat(smsConfirmed).isNotNull();
        assertThat(smsConfirmed.accountId()).isEqualTo("777");
        assertThat(smsConfirmed.credentialFields().get("cookie")).isEqualTo("MUSIC_U=sms-u; __csrf=sms-csrf");

        smsAttempt.incrementAndGet(); // 3 -> trigger 502 bad password
        assertThatThrownBy(() -> provider.confirmAuth("password", null, null,
            Map.of("phone", "13800138000", "countryCode", "+86", "password", "secret"),
            Map.of(), Map.of()).block())
            .isInstanceOf(MusicException.class)
            .satisfies(err -> assertThat(((MusicException) err).errorCode()).isEqualTo(MusicErrorCode.AUTH_EXPIRED));

        smsAttempt.incrementAndGet(); // 4 -> trigger 200 missing MUSIC_U
        assertThatThrownBy(() -> provider.confirmAuth("password", null, null,
            Map.of("phone", "13800138000", "countryCode", "+86", "password", "secret"),
            Map.of(), Map.of()).block())
            .isInstanceOf(MusicException.class)
            .satisfies(err -> assertThat(((MusicException) err).errorCode()).isEqualTo(MusicErrorCode.AUTH_EXPIRED));
    }

    @Test
    void setsOwnedByCallerForMatchingUserPlaylistsAndCreatedPlaylists() {
        SafeHttpClient stubHttp = req -> {
            if (req.url().endsWith("/weapi/w/nuser/account/get")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":200,\"account\":{\"id\":777,\"vipType\":0},\"profile\":{\"nickname\":\"Sky\",\"avatarUrl\":\"http://p1.music.126.net/a.jpg\"}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/weapi/user/playlist")) {
                String json = """
                    {"code":200,"playlist":[
                      {"id":101,"name":"My Fav","trackCount":10,"creator":{"userId":777,"nickname":"Sky"}},
                      {"id":202,"name":"Subscribed","trackCount":25,"creator":{"userId":888,"nickname":"Other"}}
                    ]}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/weapi/playlist/create")) {
                String json = """
                    {"code":200,"playlist":{"id":303,"name":"BrandNew","trackCount":0,"privacy":10}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            throw new AssertionError("Unexpected URL: " + req.url());
        };
        var provider = new NeteaseProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"));
        CallerContext user = CallerContext.user("alice", "b1", null, null, null,
            Map.of("cookie", "MUSIC_U=tok"), Map.of());

        var playlists = provider.getUserPlaylists(user).block();
        assertThat(playlists).hasSize(2);
        assertThat(playlists.get(0).ownedByCaller()).isTrue();
        assertThat(playlists.get(1).ownedByCaller()).isFalse();

        var created = provider.createPlaylist(user, "BrandNew", true).block();
        assertThat(created).isNotNull();
        assertThat(created.ownedByCaller()).isTrue();
    }
}
