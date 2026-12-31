package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.app.MusicAccessService;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.AuthModels.AuthPollResult;
import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

/** QQ 音乐 Provider 的认证通道、MQTT 5.0 协议、搜索/榜单/音质降级、封面代理与资料回退单元测试。 */
class QqMqttAndChannelTest {

    private static final byte[] FAKE_PNG = new byte[] {
        (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
    };

    private static String musicuPayload(SafeHttpClient.Request request) {
        if ("GET".equals(request.method())) {
            for (String field : URI.create(request.url()).getRawQuery().split("&")) {
                if (field.startsWith("data=")) {
                    return URLDecoder.decode(field.substring("data=".length()), StandardCharsets.UTF_8);
                }
            }
            throw new AssertionError("Missing musicu data parameter");
        }
        return new String(request.body(), StandardCharsets.UTF_8);
    }

    private static Mono<SafeHttpClient.Response> musicuReply(String json) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
    }

    private static Mono<SafeHttpClient.Response> playbackTrackDetail(String songMid, String mediaMid) {
        return musicuReply("""
            {"req":{"code":0,"data":{"track_info":{"mid":"%s","file":{"media_mid":"%s"}}}}}
            """.formatted(songMid, mediaMid));
    }

    private static Mono<SafeHttpClient.Response> vkeyReply(String songMid, int result, String purl) {
        return musicuReply("""
            {"req_0":{"code":0,"data":{"sip":["http://ws.stream.qqmusic.qq.com/"],
              "midurlinfo":[{"songmid":"%s","result":%d,"purl":"%s"}]}}}
            """.formatted(songMid, result, purl));
    }

    @Test
    void guestPlaybackUsesThePublicWebRouteAndTheTracksMediaMid() {
        SafeHttpClient upstream = req -> {
            String payload = musicuPayload(req);
            assertThat(req.headers()).doesNotContainKey("Cookie");
            if (payload.contains("get_song_detail_yqq")) {
                return playbackTrackDetail("001TESTTRACK01", "003TESTMEDIA01");
            }
            assertThat(req.method()).isEqualTo("GET");
            assertThat(payload).contains("\"module\":\"vkey.GetVkeyServer\"", "\"method\":\"CgiGetVkey\"",
                "\"uin\":\"0\"", "\"ct\":24", "\"cv\":0", "\"loginflag\":1", "\"guid\":\"1429839143\"");
            assertThat(payload).contains("M500001TESTTRACK01003TESTMEDIA01.mp3");
            return vkeyReply("001TESTTRACK01", 0, "M500001TESTTRACK01.mp3?vkey=test");
        };
        var provider = new QqProvider(upstream, Instant::now, null);

        var play = provider.resolvePlay(CallerContext.guest(Map.of()), "001TESTTRACK01", "standard").block();

        assertThat(play.status()).isEqualTo(PlayStatus.FULL);
        assertThat(play.identityKind()).isEqualTo(IdentityKind.GUEST);
        assertThat(play.actualQuality()).isEqualTo("standard");
    }

    @Test
    void signedInPlaybackUsesTheSameBindingForWebFallbackAfterVkeyRefusal() {
        List<String> playRequests = new ArrayList<>();
        String musicKey = "fixture-key";
        SafeHttpClient upstream = req -> {
            String payload = musicuPayload(req);
            assertThat(req.headers().get("Cookie").getFirst()).contains("uin=100", "qm_keyst=" + musicKey);
            if (payload.contains("get_song_detail_yqq")) {
                return playbackTrackDetail("001TESTTRACK01", "003TESTMEDIA01");
            }
            playRequests.add(payload);
            assertThat(payload).contains("M500001TESTTRACK01003TESTMEDIA01.mp3", "\"uin\":\"100\"");
            if (payload.contains("\"ct\":11")) {
                assertThat(payload).contains("\"authst\":\"" + musicKey + "\"", "\"ctx\":0",
                    "\"QIMEI36\":\"test-device\"", "\"tmeLoginType\":2");
                return vkeyReply("001TESTTRACK01", 104003, "");
            }
            int gtk = QqProvider.hash33(musicKey, 5381);
            assertThat(payload).contains("\"cv\":4747474", "\"g_tk\":" + gtk,
                "\"g_tk_new_20200303\":" + gtk, "\"loginflag\":1", "\"platform\":\"20\"")
                .doesNotContain("\"authst\":", "\"QIMEI36\":");
            return musicuReply("""
                {"req_0":{"code":0,"data":{"sip":["http://ws.stream.qqmusic.qq.com/","http://sjy6.stream.qqmusic.qq.com/"],
                  "midurlinfo":[{"songmid":"unrelated","result":0,"purl":"M500unrelated.mp3"},
                    {"songmid":"001TESTTRACK01","result":0,"purl":"M500001TESTTRACK01.mp3?vkey=test"}]}}}
                """);
        };
        var provider = new QqProvider(upstream, Instant::now, null);
        var bound = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("uin", "100", "musickey", musicKey, "loginType", "2"), Map.of("qimei", "test-device"));

        var play = provider.resolvePlay(bound, "001TESTTRACK01", "standard").block();

        assertThat(play.status()).isEqualTo(PlayStatus.FULL);
        assertThat(play.identityKind()).isEqualTo(IdentityKind.USER);
        assertThat(((DirectHttpsUrl) play.delivery()).url())
            .isEqualTo("https://sjy6.stream.qqmusic.qq.com/M500001TESTTRACK01.mp3?vkey=test");
        assertThat(playRequests).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 127, 128, 255, 256, 16383, 16384, 65535, 2097151})
    void roundTripsMqttVariableInteger(int value) {
        byte[] enc = QqMqttCodec.encodeVariableInteger(value);
        var dec = QqMqttCodec.decodeVariableInteger(enc, 0);
        assertThat(dec).isNotNull();
        assertThat(dec.value()).isEqualTo(value);
        assertThat(dec.bytesRead()).isEqualTo(enc.length);
    }

    @Test
    void buildsAndSplitsConnectSubscribeConnAckAndPublishPackets() {
        byte[] connect = QqMqttCodec.buildConnectPacket("client-01", "qr-abc");
        assertThat(connect[0]).isEqualTo(QqMqttCodec.TYPE_CONNECT);
        assertThat(new String(connect, StandardCharsets.UTF_8)).contains("MQTT", "tmeAppID", "qqmusic", "qr-abc");

        byte[] sub = QqMqttCodec.buildSubscribePacket("qr-abc");
        assertThat(sub[0]).isEqualTo(QqMqttCodec.TYPE_SUBSCRIBE);
        assertThat(new String(sub, StandardCharsets.UTF_8)).contains("management.qrcode_login/qr-abc");

        // 拼接 2 个完整帧 + 半截残留帧验证 splitPackets
        ByteArrayOutputStream pubBody = new ByteArrayOutputStream();
        pubBody.writeBytes(QqMqttCodec.encodeUtf8("management.qrcode_login/qr-abc"));
        pubBody.writeBytes(QqMqttCodec.encodeProperties(null, List.of(new QqMqttCodec.PropertyEntry("k", "v"))));
        pubBody.writeBytes("{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        byte[] pub = QqMqttCodec.wrapPacket(0x30, pubBody.toByteArray());

        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        stream.writeBytes(connect);
        stream.writeBytes(pub);
        stream.writeBytes(new byte[] {0x30, 0x10, 0x01, 0x02}); // truncated third frame

        var split = QqMqttCodec.splitPackets(stream.toByteArray());
        assertThat(split.packets()).hasSize(2);
        assertThat(split.remainder()).hasSize(4);

        var parsedPub = QqMqttCodec.parsePublish(split.packets().get(1));
        assertThat(parsedPub.topic()).isEqualTo("management.qrcode_login/qr-abc");
        assertThat(parsedPub.properties().userProperties()).containsEntry("k", "v");
        assertThat(parsedPub.payloadUtf8()).isEqualTo("{\"status\":\"ok\"}");

        assertThatThrownBy(() -> QqMqttCodec.decodeVariableInteger(
            new byte[] {(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80}, 0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void handlesDisconnectDuplicateCallbackExpiryAndCloseRelease() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-08T00:00:00Z"));
        var mgr = new QqMqttSessionManager(now::get);
        AtomicBoolean closed1 = new AtomicBoolean(false);
        var s1 = mgr.register(null, "k1", "qqmusic", now.get().plusSeconds(120), () -> closed1.set(true));

        // 1. 首次 CONFIRMED 生效并关闭底层 socket，重复回调被幂等忽略
        assertThat(s1.accept(new AuthPollResult(PollState.CONFIRMED, "0", null, null, "ok", "Sky", null, false, Map.of(), Map.of()))).isTrue();
        assertThat(closed1.get()).isTrue();
        assertThat(s1.accept(new AuthPollResult(PollState.REJECTED, "800", null, null, "late", null, null, false, Map.of(), Map.of()))).isFalse();
        assertThat(s1.snapshot(now.get()).state()).isEqualTo(PollState.CONFIRMED);

        // 2. 未终态断连 -> 标 CHANNEL_UNAVAILABLE 且提示显式重选通道（不静默切换非等价身份）
        AtomicBoolean closed2 = new AtomicBoolean(false);
        var s2 = mgr.register(null, "k2", "qq", now.get().plusSeconds(120), () -> closed2.set(true));
        s2.onDisconnect("EOF");
        assertThat(closed2.get()).isTrue();
        var snap2 = s2.snapshot(now.get());
        assertThat(snap2.state()).isEqualTo(PollState.CHANNEL_UNAVAILABLE);
        assertThat(snap2.switchChannelSuggested()).isTrue();

        // 3. 过期清理释放资源
        AtomicBoolean closed3 = new AtomicBoolean(false);
        mgr.register(null, "k3", "qqmusic", now.get().plusSeconds(30), () -> closed3.set(true));
        now.set(now.get().plusSeconds(31));
        assertThat(mgr.purgeExpired()).isEqualTo(1);
        assertThat(closed3.get()).isTrue();

        mgr.closeAll();
        assertThat(mgr.activeCount()).isZero();
        assertThat(QqProvider.normalizeChannel("mobile")).isEqualTo("qq");
        assertThat(QqProvider.normalizeChannel("QQMUSIC")).isEqualTo("qqmusic");
    }

    @Test
    void mqttClientHandlesRedirectSubAckQos1PubAckAndRejectsUnsafeServerReference() {
        assertThat(QqMqttClient.redirectPath("/ws/handshake", "node1:443")).isEqualTo("/ws/handshake/node1:443");
        assertThat(QqMqttClient.redirectPath("/ws/handshake/node1:443", "node2:443")).isEqualTo("/ws/handshake/node2:443");
        assertThatThrownBy(() -> QqMqttClient.redirectPath("/ws/handshake", "../evil.com"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QqMqttClient.redirectPath("/ws/handshake", "a/b"))
            .isInstanceOf(IllegalArgumentException.class);

        List<String> urls = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean pubAckSent = new AtomicBoolean(false);
        AtomicInteger attempt = new AtomicInteger(0);
        AtomicReference<QqMqttClient.MqttSocketListener> activeListener = new AtomicReference<>();

        QqMqttClient.MqttTransport fakeTransport = (url, proto, listener) -> {
            assertThat(proto).isEqualTo("mqtt");
            urls.add(url);
            int cur = attempt.incrementAndGet();
            activeListener.set(listener);
            return CompletableFuture.completedFuture(new QqMqttClient.MqttSocket() {
                @Override
                public void send(byte[] data) {
                    int type = data[0] & 0xF0;
                    if (type == QqMqttCodec.TYPE_CONNECT) {
                        if (cur == 1) {
                            // 0x9C Use another server with serverReference property 0x1C
                            ByteArrayOutputStream props = new ByteArrayOutputStream();
                            props.write(0x1C);
                            props.writeBytes(QqMqttCodec.encodeUtf8("edge2:443"));
                            byte[] pBytes = props.toByteArray();
                            ByteArrayOutputStream body = new ByteArrayOutputStream();
                            body.write(0x00);
                            body.write(0x9C);
                            body.writeBytes(QqMqttCodec.encodeVariableInteger(pBytes.length));
                            body.writeBytes(pBytes);
                            listener.onBinary(QqMqttCodec.wrapPacket(QqMqttCodec.TYPE_CONNACK, body.toByteArray()));
                        } else {
                            listener.onBinary(new byte[] {QqMqttCodec.TYPE_CONNACK, 0x03, 0x00, 0x00, 0x00});
                        }
                    } else if (type == (QqMqttCodec.TYPE_SUBSCRIBE & 0xF0)) {
                        // SUBACK packetId=1, propsLen=0, reasonCode=0x00
                        listener.onBinary(new byte[] {QqMqttCodec.TYPE_SUBACK, 0x04, 0x00, 0x01, 0x00, 0x00});
                    } else if (type == QqMqttCodec.TYPE_PUBACK) {
                        pubAckSent.set(true);
                    }
                }

                @Override
                public void close() {
                    // no-op
                }
            });
        };

        String fakePngB64 = Base64.getEncoder().encodeToString(FAKE_PNG);
        SafeHttpClient qrHttp = req -> {
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("CreateQRCode")) {
                String json = "{\"req\":{\"code\":0,\"data\":{\"qrcodeID\":\"qr-live-001\",\"qrcode\":\""
                    + fakePngB64 + "\",\"expiresIn\":120}}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (body.contains("music.login.LoginServer") && body.contains("\"Login\"")) {
                assertThat(body).contains("\"qrCodeID\":\"qr-live-001\"", "\"token\":\"mqtt-exchange-tok\"");
                String json = "{\"req\":{\"code\":0,\"data\":{\"str_musicid\":\"123456\",\"musickey\":\"final-mk-secret\",\"refresh_key\":\"rk-1\",\"nick\":\"Alice\",\"loginType\":6}}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected HTTP call: " + req.url()));
        };
        QqProvider provider = new QqProvider(qrHttp, Instant::now, fakeTransport);
        try {
            var started = provider.startAuth("mobile", null, null, Map.of(), Map.of()).block();
            assertThat(started).isNotNull();
            assertThat(started.flowId()).isEqualTo("qq");
            assertThat(started.qrKey()).isEqualTo("qr-live-001");
            assertThat(started.qrImageDataUrl()).startsWith("data:image/png;base64,");
            assertThat(urls).containsExactly(
                "wss://mu.y.qq.com/ws/handshake",
                "wss://mu.y.qq.com/ws/handshake/edge2:443");

            // 推送嵌套结构 QoS 1 cookies PUBLISH（对齐 qq-music-api@3.3.9 qrService.ts，拆成两片模拟分片）
            ByteArrayOutputStream pubBody = new ByteArrayOutputStream();
            pubBody.writeBytes(QqMqttCodec.encodeUtf8("management.qrcode_login/" + started.qrKey()));
            pubBody.write(0x00);
            pubBody.write(0x07); // packetId = 7
            pubBody.writeBytes(QqMqttCodec.encodeProperties(null, List.of(new QqMqttCodec.PropertyEntry("type", "cookies"))));
            pubBody.writeBytes("{\"cookies\":{\"qqmusic_uin\":{\"value\":\"123456\"},\"qqmusic_key\":{\"value\":\"mqtt-exchange-tok\"},\"tmeLoginType\":{\"value\":\"6\"}},\"nickname\":\"Alice\"}".getBytes(StandardCharsets.UTF_8));
            byte[] pubFrame = QqMqttCodec.wrapPacket(0x32, pubBody.toByteArray()); // QoS 1
            activeListener.get().onBinary(java.util.Arrays.copyOfRange(pubFrame, 0, 10));
            activeListener.get().onBinary(java.util.Arrays.copyOfRange(pubFrame, 10, pubFrame.length));

            // 轮询等待虚拟线程消费完 PUBLISH
            AuthPollResult poll = null;
            long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < waitDeadline) {
                poll = provider.pollAuth("qq", null, null, started.sessionState(), Map.of()).block();
                if (poll != null && poll.state() == PollState.CONFIRMED) break;
                try {
                    Thread.sleep(25);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while waiting for MQTT PUBLISH consumption", ex);
                }
            }
            assertThat(poll).isNotNull();
            assertThat(poll.state()).isEqualTo(PollState.CONFIRMED);
            assertThat(poll.nickname()).isEqualTo("Alice");
            assertThat(poll.updatedSessionState())
                .containsEntry("mqttUin", "123456")
                .containsEntry("mqttToken", "mqtt-exchange-tok");
            assertThat(pubAckSent.get()).isTrue();

            // 空 MQTT cookies 载荷不得误报 CONFIRMED
            var emptyEvt = QqMqttClient.mapEvent("cookies", null);
            assertThat(emptyEvt.state()).isEqualTo(PollState.REJECTED);

            // 客户端 input 注入的未核验 uin/musickey 必须被拒绝
            assertThatThrownBy(() -> provider.confirmAuth("qq", null, null,
                Map.of("uin", "999", "musickey", "forged"), started.sessionState(), Map.of()).block())
                .isInstanceOf(MusicException.class);

            // 使用服务端写入的 sessionState 完成真实 Login 换票
            var sess = new java.util.LinkedHashMap<>(started.sessionState());
            sess.putAll(poll.updatedSessionState());
            var confirmed = provider.confirmAuth("qq", null, null, Map.of(), sess, Map.of()).block();
            assertThat(confirmed).isNotNull();
            assertThat(confirmed.accountId()).isEqualTo("123456");
            assertThat(confirmed.credentialFields())
                .containsEntry("musickey", "final-mk-secret")
                .containsEntry("loginType", "6");
        } finally {
            provider.shutdown();
        }
    }

    @Test
    void resolvePlayKeepsUnknownTrialOriginStartNullAndUpgradesHttpAndPreservesOpaqueIds() {
        List<String> playRequests = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            String body = musicuPayload(req);
            if (body.contains("UrlGetVkey")) {
                playRequests.add(body);
                assertThat(req.headers().get("Cookie").getFirst()).contains("uin=100");
                if (!body.contains("RS02003TESTMEDIA01.mp3")) {
                    return vkeyReply("001JD2", 104001, "");
                }
                return vkeyReply("001JD2", 0, "RS02003TESTMEDIA01.mp3?vkey=123");
            }
            if (body.contains("get_song_detail_yqq")) {
                String json = """
                    {"req":{"code":0,"data":{"track_info":{
                      "id":97773,"mid":"001JD2","name":"晴天","interval":269,
                      "file":{"media_mid":"003TESTMEDIA01","size_try":960887,"b_30s":10000,"e_30s":55000},
                      "album":{"mid":"000MkM","name":"叶惠美"},
                      "singer":[{"mid":"0025NhlN","name":"周杰伦"}],
                      "pay":{"pay_play":1}
                    }}}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected request: " + body));
        };

        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"), null);
        var bound = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("uin", "100", "musickey", "test-binding-key", "loginType", "2"), Map.of());
        var play = provider.resolvePlay(bound, "001JD2", "standard").block();
        assertThat(play).isNotNull();
        assertThat(play.status()).isEqualTo(PlayStatus.TRIAL);
        assertThat(play.actualQuality()).isEqualTo("standard");
        assertThat(play.delivery()).isInstanceOf(DirectHttpsUrl.class);
        assertThat(((DirectHttpsUrl) play.delivery()).url()).startsWith("https://ws.stream.qqmusic.qq.com/");
        assertThat(play.trial()).isNotNull();
        assertThat(play.trial().originStartMs()).isNull();
        assertThat(play.trial().originEndMs()).isNull();
        assertThat(play.trial().durationMs()).isEqualTo(45_000L);
        assertThat(playRequests).satisfiesExactly(
            body -> assertThat(body).contains("M500001JD2003TESTMEDIA01.mp3"),
            body -> assertThat(body).contains("M500001JD2003TESTMEDIA01.mp3"),
            body -> assertThat(body).contains("C400001JD2003TESTMEDIA01.m4a"),
            body -> assertThat(body).contains("C400001JD2003TESTMEDIA01.m4a"),
            body -> assertThat(body).contains("RS02003TESTMEDIA01.mp3", "\"ct\":11"));

        var tracks = provider.getTracks(CallerContext.guest(Map.of()), List.of("001JD2")).block();
        assertThat(tracks).hasSize(1);
        assertThat(tracks.get(0).opaqueIds())
            .containsEntry("songmid", "001JD2")
            .containsEntry("songid", "97773")
            .containsEntry("mediaMid", "003TESTMEDIA01");

        // 缺失本地 MQTT 会话时绝不静默切换通道
        var missing = provider.pollAuth("qqmusic", null, null, Map.of("qrKey", "gone"), Map.of()).block();
        assertThat(missing).isNotNull();
        assertThat(missing.state()).isEqualTo(PollState.CHANNEL_UNAVAILABLE);
        assertThat(missing.switchChannelSuggested()).isTrue();
    }

    @Test
    void wechatQrAuthFollowsRealQrconnectPollAndMusicuExchange() {
        AtomicInteger pollStep = new AtomicInteger();
        SafeHttpClient stubHttp = req -> {
            if (req.url().startsWith("https://open.weixin.qq.com/connect/qrconnect")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "<script>var u=\"https://lp.open.weixin.qq.com/connect/l/qrconnect?uuid=081wxUuidXYZ\";</script>".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://open.weixin.qq.com/connect/qrcode/081wxUuidXYZ")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of("Content-Type", List.of("image/png")), FAKE_PNG));
            }
            if (req.url().startsWith("https://lp.open.weixin.qq.com/connect/l/qrconnect")) {
                int step = pollStep.incrementAndGet();
                String script = switch (step) {
                    case 1 -> "window.wx_errcode=408;window.wx_code='';";
                    case 2 -> "window.wx_errcode=404;window.wx_code='';";
                    default -> "window.wx_errcode=405;window.wx_code='WX_AUTH_CODE_99';";
                };
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), script.getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://u.y.qq.com/cgi-bin/musicu.fcg")) {
                String body = new String(req.body(), StandardCharsets.UTF_8);
                if (body.contains("GetLoginUserInfo")) {
                    assertThat(body).contains("\"qq\":\"888001\"", "\"tmeLoginType\":1");
                    return musicuReply("{\"req\":{\"code\":0,\"data\":{\"info\":{\"nick\":\"WxUser\"}}}}");
                }
                assertThat(body).contains("music.login.LoginServer", "\"Login\"", "WX_AUTH_CODE_99", "\"tmeLoginType\":1");
                String resp = "{\"req\":{\"code\":0,\"data\":{\"str_musicid\":\"888001\",\"musickey\":\"wx-mk-1\",\"refresh_key\":\"wx-rk-1\",\"nick\":\"WxUser\"}}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), resp.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"), null);
        var started = provider.startAuth("wechat", null, null, Map.of(), Map.of()).block();
        assertThat(started).isNotNull();
        assertThat(started.qrKey()).isEqualTo("081wxUuidXYZ");
        assertThat(started.qrImageDataUrl()).startsWith("data:image/png;base64,");

        var p1 = provider.pollAuth("wechat", null, null, started.sessionState(), Map.of()).block();
        assertThat(p1.state()).isEqualTo(PollState.WAITING);
        var p2 = provider.pollAuth("wechat", null, null, started.sessionState(), Map.of()).block();
        assertThat(p2.state()).isEqualTo(PollState.SCANNED);
        assertThat(p2.updatedSessionState()).containsEntry("lastCode", "404");
        var p3 = provider.pollAuth("wechat", null, null, started.sessionState(), Map.of()).block();
        assertThat(p3.state()).isEqualTo(PollState.CONFIRMED);
        assertThat(p3.updatedSessionState()).containsEntry("wxCode", "WX_AUTH_CODE_99");

        var sess = new java.util.LinkedHashMap<>(started.sessionState());
        sess.putAll(p3.updatedSessionState());
        var confirmed = provider.confirmAuth("wechat", null, null, Map.of(), sess, Map.of()).block();
        assertThat(confirmed).isNotNull();
        assertThat(confirmed.accountId()).isEqualTo("888001");
        assertThat(confirmed.credentialFields()).containsEntry("musickey", "wx-mk-1");
        assertThat(confirmed.profile().nickname()).isEqualTo("WxUser");
    }

    @Test
    void ptloginQrExchangesCodeStrictlyAndRejectsUntrustedRedirectHost() {
        String qrsig = "TestQrSigValue_123456";
        AtomicReference<String> ptPollBody = new AtomicReference<>(
            "ptuiCB('0','0','https://ssl.ptlogin2.graph.qq.com/check_sig?pttype=1&uin=10086','0','登录成功！','PtUser')");
        SafeHttpClient stubHttp = req -> {
            if (req.url().startsWith("https://xui.ptlogin2.qq.com/ssl/ptqrshow")) {
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("qrsig=" + qrsig + "; Path=/; HttpOnly")), FAKE_PNG));
            }
            if (req.url().startsWith("https://xui.ptlogin2.qq.com/ssl/ptqrlogin")) {
                assertThat(req.url()).contains("ptqrtoken=" + QqProvider.hash33(qrsig, 0));
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), ptPollBody.get().getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://ssl.ptlogin2.graph.qq.com/check_sig")) {
                return Mono.just(new SafeHttpClient.Response(302, Map.of(
                    "Location", List.of("https://graph.qq.com/oauth2.0/login_jump"),
                    "Set-Cookie", List.of("p_uin=o10086; Path=/", "p_skey=skey_abc; Path=/", "pt_oauth_token=oat_xyz; Path=/")
                ), new byte[0]));
            }
            if (req.url().equals("https://graph.qq.com/oauth2.0/login_jump")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), "ok".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://graph.qq.com/oauth2.0/authorize")) {
                String form = new String(req.body(), StandardCharsets.UTF_8);
                assertThat(form).contains("g_tk=" + QqProvider.hash33("skey_abc", 5381));
                String state = form.replaceAll(".*state=([0-9a-f]{32}).*", "$1");
                String code = "0123456789ABCDEF0123456789ABCDEF";
                return Mono.just(new SafeHttpClient.Response(302,
                    Map.of("Location", List.of("https://y.qq.com/portal/wx_redirect.html?code=" + code + "&state=" + state)),
                    new byte[0]));
            }
            if (req.url().equals("https://u.y.qq.com/cgi-bin/musicu.fcg")) {
                String body = new String(req.body(), StandardCharsets.UTF_8);
                assertThat(body).contains("QQConnectLogin.LoginServer", "QQLogin", "0123456789ABCDEF0123456789ABCDEF");
                String resp = "{\"req\":{\"code\":0,\"data\":{\"str_musicid\":\"10086\",\"musickey\":\"pt-mk-9\",\"nick\":\"PtUser\"}}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), resp.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"), null);
        var started = provider.startAuth("ptlogin", null, null, Map.of(), Map.of()).block();
        assertThat(started).isNotNull();
        assertThat(started.flowId()).isEqualTo("ptlogin");

        var poll = provider.pollAuth("ptlogin", null, null, started.sessionState(), Map.of()).block();
        assertThat(poll.state()).isEqualTo(PollState.CONFIRMED);
        var sess = new java.util.LinkedHashMap<>(started.sessionState());
        sess.putAll(poll.updatedSessionState());
        var confirmed = provider.confirmAuth("ptlogin", null, null, Map.of(), sess, Map.of()).block();
        assertThat(confirmed.accountId()).isEqualTo("10086");
        assertThat(confirmed.credentialFields()).containsEntry("musickey", "pt-mk-9");
        // 绝不持久化中间 QQ 全局 Cookie
        assertThat(confirmed.credentialFields()).doesNotContainKeys("p_skey", "pt_oauth_token", "p_uin");

        // 恶意跨站 check_sig URL 必须被白名单拒绝
        ptPollBody.set("ptuiCB('0','0','https://evil.example.com/check_sig?uin=1','0','ok','x')");
        assertThatThrownBy(() -> provider.pollAuth("ptlogin", null, null, started.sessionState(), Map.of()).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.FORBIDDEN);
    }

    @Test
    void guestTrackSearchUsesFoliaLiteAndKeepsTheUpstreamPageCursor() throws Exception {
        List<SafeHttpClient.Request> requests = new ArrayList<>();
        SafeHttpClient upstream = req -> {
            requests.add(req);
            if (musicuPayload(req).contains("DoSearchForQQMusicDesktop")) {
                return musicuReply("""
                    {"code":0,"req":{"code":2001}}
                    """);
            }
            if (requests.size() == 2) {
                return musicuReply("""
                    {"code":0,"request":{"code":0,"data":{"code":0,
                      "meta":{"curpage":2,"nextpage":-1,"perpage":20,"sum":978},
                      "body":{"item_song":[
                        {"mid":"invalid","songmid":"0007xwA70TsIR9","id":489896471,
                         "name":"晴天","title":"晴天 (伴奏)"}
                      ]}}}}
                    """);
            }
            // 晴天的实测 Lite 响应节选，插入两条无可用曲目 MID 的行。
            return musicuReply("""
                {"code":0,"request":{"code":0,"data":{"code":0,
                  "meta":{"curpage":1,"nextpage":2,"perpage":20,"sum":978},
                  "body":{"item_song":[
                    {"mid":"0039MnYb0qxYhV","id":97773,"name":"晴天","title":"晴天","interval":269,
                     "singer":[{"mid":"0025NhlN2yWrP4","id":4558,"name":"周杰伦"}],
                     "album":{"mid":"000MkMni19ClKG","name":"叶惠美"},
                     "file":{"media_mid":"003Qui1q2u1Zho"},"pay":{"pay_play":1}},
                    null,
                    {"mid":"","id":123,"file":{"media_mid":"003TESTMEDIA01"}},
                    {"mid":"001zRq273320wD","id":752630668,"name":"晴天","title":"晴天","interval":201,
                     "singer":[{"mid":"","id":0,"name":"傅镜霏"}],
                     "album":{"mid":"002x7hP62dNfOi","name":"晴天"},
                     "file":{"media_mid":"001zRq273320wD"},"pay":{"pay_play":0}}
                  ]}}}}
                """);
        };
        MusicClock clock = Instant::now;
        var provider = new QqProvider(upstream, clock, null);
        var guest = CallerContext.guest(Map.of());
        var mapper = new ObjectMapper();

        var result = provider.search(guest, " 晴天 ", SearchScope.TRACK, 0, 30).block();
        var page = result.tracks();
        assertThat(page.items()).hasSize(2);
        var original = page.items().getFirst();
        assertThat(original.ref().itemId()).isEqualTo("0039MnYb0qxYhV");
        assertThat(original.opaqueIds()).containsEntry("songid", "97773").containsEntry("mediaMid", "003Qui1q2u1Zho");
        assertThat(original.durationMs()).isEqualTo(269_000);
        assertThat(original.artists().getFirst().ref().itemId()).isEqualTo("0025NhlN2yWrP4");
        var coverVersion = page.items().getLast();
        assertThat(coverVersion.artists()).singleElement().satisfies(artist -> {
            assertThat(artist.name()).isEqualTo("傅镜霏");
            assertThat(artist.ref()).isNull();
        });

        var access = new MusicAccessService(null, null, null, null, new MediaTicketService(new byte[32], clock), clock);
        var auth = new MusicAccessService.AuthorizedContext(provider, new ProviderAccountPool.Spec(), guest, 0, 0, false);
        JsonNode webPage = mapper.valueToTree(access.withCoverUrls(auth, result).tracks());
        assertThat(webPage.path("total").intValue()).isEqualTo(978);
        assertThat(webPage.path("hasMore").booleanValue()).isTrue();
        int nextOffset = webPage.path("nextOffset").asInt(-1);
        assertThat(nextOffset).isEqualTo(20);
        assertThat(webPage.path("items").path(0).path("coverUrl").asText())
            .startsWith("https://y.gtimg.cn/").contains("#halo-cover-read=").doesNotContain("?ticket=");

        var lastPage = provider.search(guest, "晴天", SearchScope.TRACK, nextOffset, 30).block().tracks();
        assertThat(lastPage.items()).singleElement().satisfies(track -> {
            assertThat(track.ref().itemId()).isEqualTo("0007xwA70TsIR9");
            assertThat(track.opaqueIds()).containsEntry("songmid", "0007xwA70TsIR9");
            assertThat(track.title()).isEqualTo("晴天 (伴奏)");
        });
        assertThat(lastPage.hasMore()).isFalse();
        assertThat(mapper.<JsonNode>valueToTree(lastPage).has("nextOffset")).isFalse();

        assertThat(requests).hasSize(2);
        var firstRequest = requests.getFirst();
        assertThat(firstRequest.method()).isEqualTo("POST");
        assertThat(firstRequest.headers()).doesNotContainKey("Cookie");
        var payload = mapper.readTree(musicuPayload(firstRequest));
        assertThat(payload.path("comm").path("tmeAppID").asText()).isEqualTo("qqmusiclight");
        var rpc = payload.path("request");
        assertThat(rpc.path("method").asText()).isEqualTo("DoSearchForQQMusicLite");
        assertThat(rpc.path("module").asText()).isEqualTo("music.search.SearchCgiService");
        var param = rpc.path("param");
        assertThat(param.path("search_id").asText()).matches("[0-9]+");
        assertThat(param.path("query").asText()).isEqualTo("晴天");
        assertThat(param.path("remoteplace").asText()).isEqualTo("search.android.keyboard");
        assertThat(param.path("page_num").intValue()).isEqualTo(1);
        assertThat(param.path("num_per_page").intValue()).isEqualTo(20);
        assertThat(param.path("search_type").intValue()).isEqualTo(7);
        assertThat(mapper.readTree(musicuPayload(requests.getLast())).at("/request/param/page_num").intValue()).isEqualTo(2);
    }

    @Test
    void boundTrackSearchUsesTheFoliaLiteRpcAndTheCallersBinding() {
        SafeHttpClient upstream = req -> {
            assertThat(req.headers().get("Cookie").getFirst()).contains("uin=100", "qm_keyst=bound-search-test");
            assertThat(musicuPayload(req)).contains("\"method\":\"DoSearchForQQMusicLite\"", "\"search_type\":0", "\"qq\":\"100\"");
            return musicuReply("""
                {"code":0,"req_0":{"code":0,"data":{"meta":{"sum":1},"body":{"item_song":[
                  {"mid":"0039MnYb0qxYhV","name":"晴天"}
                ]}}}}
                """);
        };
        var provider = new QqProvider(upstream, Instant::now, null);
        var bound = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("uin", "100", "musickey", "bound-search-test"), Map.of());

        var page = provider.search(bound, "晴天", SearchScope.TRACK, 0, 30).block().tracks();

        assertThat(page.limit()).isEqualTo(20);
        assertThat(page.items()).singleElement().satisfies(track ->
            assertThat(track.ref().itemId()).isEqualTo("0039MnYb0qxYhV"));
    }

    @Test
    void guestAlbumSearchUsesTheFoliaLiteAlbumRpcAndAnonymousHeaders() {
        AtomicReference<SafeHttpClient.Request> captured = new AtomicReference<>();
        SafeHttpClient stubHttp = req -> {
            captured.set(req);
            String json = "{\"request\":{\"code\":0,\"data\":{\"meta\":{\"sum\":0},\"body\":{\"item_album\":[]}}}}";
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
        };
        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"), null);
        provider.search(CallerContext.guest(Map.of()), "晴天", SearchScope.ALBUM, 0, 10).block();
        assertThat(captured.get()).isNotNull();
        String body = new String(captured.get().body(), StandardCharsets.UTF_8);
        assertThat(body).contains("\"tmeAppID\":\"qqmusiclight\"", "\"ct\":11",
            "\"method\":\"DoSearchForQQMusicLite\"", "\"search_type\":2");
        assertThat(captured.get().headers()).containsEntry("Cookie", List.of("tmeLoginType=-1"));
        assertThat(captured.get().headers()).containsEntry("User-Agent", List.of("okhttp/3.14.9"));
    }

    @Test
    void qqmusicChannelPreserves19DigitWechatAccountIdAndLoginType1() {
        AtomicReference<String> seenBody = new AtomicReference<>();
        SafeHttpClient stubHttp = req -> {
            seenBody.set(new String(req.body(), StandardCharsets.UTF_8));
            String json = "{\"req\":{\"code\":0,\"data\":{\"str_musicid\":\"1152921504606846977\",\"musickey\":\"wx-app-mk\",\"nick\":\"WxApp\"}}}";
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
        };
        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"), null);
        var confirmed = provider.confirmAuth("qqmusic", null, null, Map.of(),
            Map.of("qrKey", "q-19", "mqttUin", "1152921504606846977", "mqttToken", "t-19", "mqttLoginType", "1"),
            Map.of()).block();
        assertThat(seenBody.get()).contains("\"musicid\":1152921504606846977");
        assertThat(confirmed).isNotNull();
        assertThat(confirmed.credentialFields()).containsEntry("loginType", "1");
    }

    @Test
    void resolvePlayFallsBackThroughQualityLadderWhenHighQualityPurlEmpty() {
        List<String> filenames = new ArrayList<>();
        SafeHttpClient stubHttp = req -> {
            String body = musicuPayload(req);
            if (body.contains("get_song_detail_yqq")) {
                String mid = body.contains("001TEST") ? "001TEST" : "002C400";
                return playbackTrackDetail(mid, "");
            }
            filenames.add(body);
            // F000 和 M800 返回空 purl；M500 返回可播直链（验证 hires 一路降级且不中断）
            if (body.contains("F000001TEST001TEST.flac") || body.contains("M800001TEST001TEST.mp3")) {
                return vkeyReply("001TEST", 104003, "");
            }
            if (body.contains("M500001TEST001TEST.mp3")) {
                return vkeyReply("001TEST", 0, "M500001TEST.mp3?vkey=ok");
            }
            // standard 场景仅 M500 空，验证 C400 m4a 兜底
            if (body.contains("M500002C400")) {
                return vkeyReply("002C400", 104003, "");
            }
            if (body.contains("C400002C400")) {
                return vkeyReply("002C400", 0, "C400002C400.m4a?vkey=ok");
            }
            return Mono.error(new AssertionError("Unexpected request: " + body));
        };

        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"), null);
        var res = provider.resolvePlay(CallerContext.guest(Map.of()), "001TEST", "hires").block();
        assertThat(res).isNotNull();
        assertThat(res.status()).isEqualTo(PlayStatus.FULL);
        assertThat(res.actualQuality()).isEqualTo("standard");
        assertThat(res.codec()).isEqualTo("mp3");
        assertThat(((DirectHttpsUrl) res.delivery()).url()).startsWith("https://ws.stream.qqmusic.qq.com/M500001TEST.mp3");
        assertThat(filenames).satisfiesExactly(
            body -> assertThat(body).contains("F000001TEST001TEST.flac"),
            body -> assertThat(body).contains("M800001TEST001TEST.mp3"),
            body -> assertThat(body).contains("M500001TEST001TEST.mp3"));

        var c400 = provider.resolvePlay(CallerContext.guest(Map.of()), "002C400", "standard").block();
        assertThat(c400).isNotNull();
        assertThat(c400.status()).isEqualTo(PlayStatus.FULL);
        assertThat(c400.codec()).isEqualTo("aac");
        assertThat(c400.container()).isEqualTo("m4a");
    }

    @Test
    void guestWithAnAdvertisedPreviewGetsAnUnavailableResultWithoutUsingABinding() {
        SafeHttpClient upstream = req -> {
            String payload = musicuPayload(req);
            assertThat(req.headers()).doesNotContainKey("Cookie");
            if (payload.contains("get_song_detail_yqq")) {
                return musicuReply("""
                    {"req":{"code":0,"data":{"track_info":{"mid":"001TESTTRACK01",
                      "file":{"media_mid":"003TESTMEDIA01","size_try":960887,"e_30s":60000}}}}}
                    """);
            }
            assertThat(payload).contains("CgiGetVkey", "\"uin\":\"0\"").doesNotContain("RS02", "authst");
            return vkeyReply("001TESTTRACK01", 104003, "");
        };
        var provider = new QqProvider(upstream, Instant::now, null);

        var play = provider.resolvePlay(CallerContext.guest(Map.of()), "001TESTTRACK01", "standard").block();

        assertThat(play.status()).isEqualTo(PlayStatus.UNAVAILABLE);
        assertThat(play.identityKind()).isEqualTo(IdentityKind.GUEST);
        assertThat(play.delivery()).isNull();
        assertThat(play.message()).contains("绑定 QQ 音乐后可重试");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"media_mid\":\"003TESTMEDIA01\",\"size_try\":0}",
        "{\"media_mid\":\"invalid-mid\",\"size_try\":960887}",
        "{\"media_mid\":\"003TESTMEDIA01\",\"size_try\":0.5}"
    })
    void boundPlaybackOnlyRequestsPreviewForAnExistingFile(String file) {
        SafeHttpClient upstream = req -> {
            String payload = musicuPayload(req);
            if (payload.contains("get_song_detail_yqq")) {
                return musicuReply("""
                    {"req":{"code":0,"data":{"track_info":{"mid":"001TESTTRACK01","file":%s}}}}
                    """.formatted(file));
            }
            assertThat(payload).contains("UrlGetVkey").doesNotContain("RS02");
            return vkeyReply("001TESTTRACK01", 104001, "");
        };
        var provider = new QqProvider(upstream, Instant::now, null);
        var bound = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("uin", "100", "musickey", "test"), Map.of());

        var play = provider.resolvePlay(bound, "001TESTTRACK01", "standard").block();

        assertThat(play.status()).isEqualTo(PlayStatus.UNAVAILABLE);
        assertThat(play.delivery()).isNull();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = MusicErrorCode.class,
        names = {"RATE_LIMITED", "REBIND_REQUIRED", "FORBIDDEN", "UPSTREAM_UNAVAILABLE", "TIMEOUT", "PROTOCOL_ERROR"})
    void unresolvedFullPlaybackErrorsNeverTriggerPreview(MusicErrorCode error) {
        SafeHttpClient upstream = req -> {
            String payload = musicuPayload(req);
            if (payload.contains("get_song_detail_yqq")) {
                return musicuReply("""
                    {"req":{"code":0,"data":{"track_info":{"mid":"001TESTTRACK01",
                      "file":{"media_mid":"003TESTMEDIA01","size_try":960887,"e_30s":60000}}}}}
                    """);
            }
            assertThat(payload).doesNotContain("RS02");
            if (payload.contains("M500")) {
                return vkeyReply("001TESTTRACK01", 104001, "");
            }
            return switch (error) {
                case RATE_LIMITED -> Mono.just(new SafeHttpClient.Response(429, Map.of("Retry-After", List.of("7")), new byte[0]));
                case FORBIDDEN -> Mono.just(new SafeHttpClient.Response(403, Map.of(), new byte[0]));
                case UPSTREAM_UNAVAILABLE -> Mono.just(new SafeHttpClient.Response(503, Map.of(), new byte[0]));
                case REBIND_REQUIRED -> musicuReply("{\"code\":200501,\"req_0\":{\"code\":0}}");
                case TIMEOUT -> Mono.error(new MusicException(error, "Test upstream timeout"));
                case PROTOCOL_ERROR -> vkeyReply("001TESTTRACK01", 0, "unsupported.bin");
                default -> throw new AssertionError(error);
            };
        };
        var provider = new QqProvider(upstream, Instant::now, null);
        var bound = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("uin", "100", "musickey", "test"), Map.of());

        assertThatThrownBy(() -> provider.resolvePlay(bound, "001TESTTRACK01", "standard").block())
            .isInstanceOfSatisfying(MusicException.class, failure -> {
                assertThat(failure.errorCode()).isEqualTo(error);
                if (error == MusicErrorCode.RATE_LIMITED) assertThat(failure.retryAfter()).isEqualTo(Duration.ofSeconds(7));
            });
    }

    @Test
    void opensRankedCollectionsAnonymouslyWithTheirPeriodAndRawPageOffset() {
        SafeHttpClient upstream = req -> {
            assertThat(req.headers()).doesNotContainKey("Cookie");
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("\"method\":\"GetAll\"")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), """
                    {"code":0,"req":{"code":0,"data":{"group":[{"toplist":[
                      {"topId":62,"title":"飙升榜","totalNum":100,"period":"2026-12-10"}
                    ]}]}}}
                    """.getBytes(StandardCharsets.UTF_8)));
            }
            assertThat(body).contains("\"module\":\"musicToplist.ToplistInfoServer\"", "\"method\":\"GetDetail\"",
                "\"topid\":62", "\"period\":\"2026-12-10\"", "\"offset\":5", "\"num\":2");
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), """
                {"code":0,"req":{"code":0,"data":{
                  "data":{"topId":62,"title":"飙升榜","totalNum":100,"period":"2026-12-10",
                          "intro":"榜单介绍<br>每日更新<BR />共 100 首",
                          "frontPicUrl":"http://y.gtimg.cn/music/photo_new/T003R300x300M000TEST.jpg"},
                  "songInfoList":[{"id":101,"mid":"003TESTRANK","title":"特写镜头","interval":226,
                                   "singer":[{"mid":"001ART","name":"歌手"}]},
                                  {"id":102,"name":"缺少公开曲目标识"}]
                }}}
                """.getBytes(StandardCharsets.UTF_8)));
        };
        var provider = new QqProvider(upstream, Instant::now, null);
        var caller = CallerContext.user("tester", "test-binding", null, null, null,
            Map.of("uin", "100", "musickey", "test"), Map.of());

        var chart = provider.charts(caller).block().getFirst();
        assertThat(chart.ref().itemId()).isEqualTo("toplist-62-2026-12-10");
        var page = provider.getPlaylist(caller, chart.ref().itemId(), 5, 2).block();
        assertThat(page.summary().title()).isEqualTo("飙升榜");
        assertThat(page.summary().description()).isEqualTo("榜单介绍\n每日更新\n共 100 首");
        assertThat(page.summary().coverUrl()).startsWith("https://y.gtimg.cn/");
        assertThat(page.tracks()).singleElement().satisfies(track ->
            assertThat(track.ref().itemId()).isEqualTo("003TESTRANK"));
        assertThat(page.total()).isEqualTo(100);
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextOffset()).isEqualTo(7);
    }

    @Test
    void buildsCoverMediaProxyRequestsOnlyForAllowedCdnHostsAndPopulatesCoverProxyRef() {
        SafeHttpClient stubHttp = req -> {
            if (req.method().equals("GET")) {
                assertThat(req.url()).startsWith("https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?")
                    .endsWith("&disstid=2719032046");
                assertThat(req.headers()).doesNotContainKey("Cookie");
                return musicuReply("{\"code\":0,\"subcode\":4000}");
            }
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("uniform_get_Dissinfo")) {
                String json = """
                    {"req":{"code":0,"data":{
                      "dirinfo":{
                        "id":2719032046,"dir_show":1,"title":"我喜欢","desc":"test","songnum":1,
                        "picurl":"http://y.gtimg.cn/mediastyle/y/img/cover_love_300.jpg",
                        "creator":{"nick":"Tester","uin":"100"}
                      },
                      "songlist":[{
                        "mid":"001TRK","id":101,"name":"晴天","interval":269,
                        "album":{"mid":"000ALB","name":"叶惠美"},
                        "singer":[{"mid":"001ART","name":"周杰伦"}],
                        "pay":{"pay_play":0}
                      }]
                    }}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected request: " + body));
        };

        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-09T00:00:00Z"), null);
        var pl = provider.getPlaylist(CallerContext.guest(Map.of()), "2719032046", 0, 10).block();
        assertThat(pl).isNotNull();
        assertThat(pl.summary().coverProxyRef()).isNotNull();
        assertThat(pl.summary().coverProxyRef().kind()).isEqualTo(ResourceKind.COVER);
        assertThat(pl.tracks().get(0).coverProxyRef()).isEqualTo(new ResourceRef("qq", null, ResourceKind.COVER, "a:000ALB"));

        var reqAlbum = provider.buildMediaRequest(CallerContext.guest(Map.of()),
            pl.tracks().get(0).coverProxyRef(), null, null, null).block();
        assertThat(reqAlbum).isNotNull();
        assertThat(reqAlbum.expectImage()).isTrue();
        assertThat(reqAlbum.url()).isEqualTo("https://y.gtimg.cn/music/photo_new/T002R500x500M000000ALB.jpg");

        var reqPl = provider.buildMediaRequest(CallerContext.guest(Map.of()),
            pl.summary().coverProxyRef(), null, null, null).block();
        assertThat(reqPl).isNotNull();
        assertThat(reqPl.url()).isEqualTo("https://y.gtimg.cn/mediastyle/y/img/cover_love_300.jpg");

        // 拒绝非 COVER 与非白名单域名
        assertThatThrownBy(() -> provider.buildMediaRequest(CallerContext.guest(Map.of()),
            new ResourceRef("qq", null, ResourceKind.TRACK, "001TRK"), null, null, null).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN);

        String evilB64 = Base64.getUrlEncoder().withoutPadding().encodeToString("https://evil.example.com/a.jpg".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> provider.buildMediaRequest(CallerContext.guest(Map.of()),
            new ResourceRef("qq", null, ResourceKind.COVER, "u:" + evilB64), null, null, null).block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode()).isEqualTo(MusicErrorCode.INVALID_REF);
    }

    @Test
    void getProfileReadsInfoLogoAndFallsBackToHomepageAndAcceptsQlogoProxy() {
        List<String> urls = new ArrayList<>();
        SafeHttpClient stubPrimary = req -> {
            urls.add(req.url());
            assertThat(String.join("; ", req.headers().getOrDefault("Cookie", List.of())))
                .contains("qm_keyst=mk-1", "qqmusic_key=mk-1", "uin=121303867", "qqmusic_uin=121303867");
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("SRFVipQuery_V2")) {
                assertThat(body).contains("\"uin_list\":[\"121303867\"]");
                return musicuReply("{\"req_0\":{\"code\":0,\"data\":{\"infoMap\":{\"121303867\":{\"HugeVip\":1,\"iVipFlag\":1}}}}}");
            }
            assertThat(body).contains("\"music.UserInfo.userInfoServer\"", "\"GetLoginUserInfo\"");
            String json = "{\"req\":{\"code\":0,\"data\":{\"info\":{\"nick\":\"真实昵称\",\"logo\":\"http://thirdqq.qlogo.cn/g?b=qq&k=abc&s=140\",\"vip\":1}}}}";
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
        };
        QqProvider provider = new QqProvider(stubPrimary, () -> Instant.parse("2026-12-09T00:00:00Z"), null);
        CallerContext user = CallerContext.user("u1", "b1", null, null, null,
            Map.of("uin", "121303867", "musickey", "mk-1"), Map.of());
        var prof = provider.getProfile(user).block();
        assertThat(prof).isNotNull();
        assertThat(prof.nickname()).isEqualTo("真实昵称");
        assertThat(prof.avatarUrl()).isEqualTo("https://thirdqq.qlogo.cn/g?b=qq&k=abc&s=140");
        assertThat(prof.vip()).isTrue();
        assertThat(prof.extras()).containsEntry("vipType", "2");
        assertThat(urls).hasSize(2);

        // Fallback to c6.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg when GetLoginUserInfo lacks nick/logo
        SafeHttpClient stubFallback = req -> {
            if (req.url().contains("musicu.fcg")) {
                if (musicuPayload(req).contains("SRFVipQuery_V2")) {
                    return Mono.just(new SafeHttpClient.Response(503, Map.of(), new byte[0]));
                }
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"req\":{\"code\":0,\"data\":{\"info\":{}}}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().startsWith("https://c6.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg")) {
                String json = "{\"code\":0,\"data\":{\"creator\":{\"nick\":\"主页昵称\",\"headpic\":\"http://y.gtimg.cn/avatar/121.jpg\"}}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };
        QqProvider fallbackProvider = new QqProvider(stubFallback, () -> Instant.parse("2026-12-09T00:00:00Z"), null);
        var hpProf = fallbackProvider.getProfile(user).block();
        assertThat(hpProf).isNotNull();
        assertThat(hpProf.nickname()).isEqualTo("主页昵称");
        assertThat(hpProf.avatarUrl()).isEqualTo("https://y.gtimg.cn/avatar/121.jpg");

        // thirdqq.qlogo.cn is accepted by QQ MediaProxyCapability for same-origin avatar delivery
        String qlogoB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("https://thirdqq.qlogo.cn/g?b=qq&k=abc&s=140".getBytes(StandardCharsets.UTF_8));
        var proxyReq = provider.buildMediaRequest(CallerContext.guest(Map.of()),
            new ResourceRef("qq", null, ResourceKind.COVER, "u:" + qlogoB64), null, null, null).block();
        assertThat(proxyReq).isNotNull();
        assertThat(proxyReq.expectImage()).isTrue();
        assertThat(proxyReq.url()).isEqualTo("https://thirdqq.qlogo.cn/g?b=qq&k=abc&s=140");
    }

    @Test
    void profileHomepageRejectsMismatchedAccountOrNonHostWithProtocolError() {
        CallerContext user = CallerContext.user("u1", "b1", null, null, null,
            Map.of("uin", "123456", "musickey", "mk-1", "loginType", "6"),
            Map.of("qimei", "q1", "guid", "100000001"));
        for (String creatorJson : List.of(
            "{\"uin\":\"999999\",\"nick\":\"Other\",\"ishost\":1}",
            "{\"uin\":\"123456\",\"nick\":\"NotHost\",\"ishost\":0}"
        )) {
            SafeHttpClient stub = req -> {
                if (req.url().contains("musicu.fcg")) {
                    return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                        "{\"req\":{\"code\":0,\"data\":{\"info\":{}}}}".getBytes(StandardCharsets.UTF_8)));
                }
                if (req.url().startsWith("https://c6.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg")) {
                    String json = "{\"code\":0,\"data\":{\"creator\":" + creatorJson + "}}";
                    return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
                }
                return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
            };
            QqProvider provider = new QqProvider(stub, () -> Instant.parse("2026-12-09T00:00:00Z"), null);
            assertThatThrownBy(() -> provider.getProfile(user).block())
                .isInstanceOfSatisfying(MusicException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR);
                    assertThat(e.getMessage()).contains("different account");
                });
        }
    }

    @Test
    void mqttFallbackPreservesHintNickAndCodecRejectsTruncatedFrames() {
        SafeHttpClient stub = req -> {
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("\"Login\"")) {
                return Mono.just(new SafeHttpClient.Response(500, Map.of(), new byte[0]));
            }
            if (body.contains("GetLoginUserInfo")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"req\":{\"code\":0,\"data\":{\"info\":{}}}}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };
        QqProvider provider = new QqProvider(stub, () -> Instant.parse("2026-12-09T00:00:00Z"), null);
        var confirmed = provider.confirmAuth("qq", null, null, Map.of(),
            Map.of("channel", "qq", "qrKey", "qr-1", "qimei", "q1", "guid", "100000001",
                "mqttUin", "123456", "mqttToken", "mk-1", "nickname", "ScannedNick"),
            Map.of()).block();
        assertThat(confirmed).isNotNull();
        assertThat(confirmed.profile().nickname()).isEqualTo("ScannedNick");

        // Malformed short CONNACK / PUBLISH / properties throw IllegalArgumentException (not AIOOBE / SIOOBE)
        assertThatThrownBy(() -> QqMqttCodec.parseConnAck(new byte[] {0x20, (byte) 0x80, 0x01, 0x00}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QqMqttCodec.parsePublish(new byte[] {0x30, 0x03, 0x00, 0x10, 0x41}))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> QqMqttCodec.parseProperties(new byte[] {0x04, 0x1C, 0x00, 0x10, 0x41}, 0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toplistFallsBackToSongmidAndSkipsInvalidTrackAndFailedReservationReleasesSlot() {
        SafeHttpClient stub = req -> {
            String payload = musicuPayload(req);
            if (payload.contains("\"GetDetail\"")) {
                String json = """
                    {"req":{"code":0,"data":{"data":{"topId":4,"title":"热歌榜","totalNum":2},"songInfoList":[
                      {"mid":"","songmid":"001VALIDMID","name":"Valid Track"},
                      {"mid":"bad/mid!","id":0,"name":"Invalid Track"}
                    ]}}}
                    """;
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (payload.contains("CreateQRCode")) {
                return Mono.just(new SafeHttpClient.Response(503, Map.of(), new byte[0]));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };
        QqProvider provider = new QqProvider(stub, () -> Instant.parse("2026-12-09T00:00:00Z"),
            (url, sub, listener) -> CompletableFuture.failedFuture(new IllegalStateException("fail")));
        try {
            var toplist = provider.getPlaylist(CallerContext.guest(Map.of()), "toplist-4", 0, 10).block();
            assertThat(toplist).isNotNull();
            assertThat(toplist.tracks()).singleElement()
                .extracting(t -> t.ref().itemId()).isEqualTo("001VALIDMID");

            Instant deadline = Instant.parse("2026-12-09T00:05:00Z");
            assertThatThrownBy(() -> provider.startReservedAuth("retry-slot", deadline, "qq", null, null, Map.of(), Map.of()).block())
                .isInstanceOf(MusicException.class);
            assertThat(provider.localAuthReservationIds()).doesNotContain("retry-slot");
            // Retrying the same opId must NOT fail with CONFLICT
            assertThatThrownBy(() -> provider.startReservedAuth("retry-slot", deadline, "qq", null, null, Map.of(), Map.of()).block())
                .isInstanceOfSatisfying(MusicException.class,
                    e -> assertThat(e.errorCode()).isNotEqualTo(MusicErrorCode.CONFLICT));
        } finally {
            provider.shutdown();
        }
    }
}
