package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.AuthModels.AuthPollResult;
import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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

/** 覆盖 MQTT 5.0 帧编解码、0x9C 同域重定向、QoS1 PUBACK、断连/重复/过期/关闭释放，以及 QQ 试听 null 起点与 opaqueIds。 */
class QqMqttAndChannelTest {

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
        var s1 = mgr.register("k1", "qqmusic", now.get().plusSeconds(120), () -> closed1.set(true));

        // 1. 首次 CONFIRMED 生效并关闭底层 socket，重复回调被幂等忽略
        assertThat(s1.accept(new AuthPollResult(PollState.CONFIRMED, "0", null, null, "ok", "Sky", null, false, Map.of(), Map.of()))).isTrue();
        assertThat(closed1.get()).isTrue();
        assertThat(s1.accept(new AuthPollResult(PollState.REJECTED, "800", null, null, "late", null, null, false, Map.of(), Map.of()))).isFalse();
        assertThat(s1.snapshot(now.get()).state()).isEqualTo(PollState.CONFIRMED);

        // 2. 未终态断连 -> 标 CHANNEL_UNAVAILABLE 且提示显式重选通道（不静默切换非等价身份）
        AtomicBoolean closed2 = new AtomicBoolean(false);
        var s2 = mgr.register("k2", "qq", now.get().plusSeconds(120), () -> closed2.set(true));
        s2.onDisconnect("EOF");
        assertThat(closed2.get()).isTrue();
        var snap2 = s2.snapshot(now.get());
        assertThat(snap2.state()).isEqualTo(PollState.CHANNEL_UNAVAILABLE);
        assertThat(snap2.switchChannelSuggested()).isTrue();

        // 3. 过期清理释放资源
        AtomicBoolean closed3 = new AtomicBoolean(false);
        mgr.register("k3", "qqmusic", now.get().plusSeconds(30), () -> closed3.set(true));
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

        byte[] fakePng = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52, 0x01, 0x02
        };
        String fakePngB64 = Base64.getEncoder().encodeToString(fakePng);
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
            for (int i = 0; i < 40; i++) {
                poll = provider.pollAuth("qq", null, null, started.sessionState(), Map.of()).block();
                if (poll != null && poll.state() == PollState.CONFIRMED) break;
                try { Thread.sleep(25); } catch (InterruptedException ignored) {}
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
        SafeHttpClient stubHttp = req -> {
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("UrlGetVkey")) {
                String json = """
                    {"req":{"code":0,"data":{
                      "sip":["http://ws.stream.qqmusic.qq.com/"],
                      "midurlinfo":[{"purl":"RS02003abc.mp3?vkey=123","try_duration":45}]
                    }}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            if (body.contains("get_song_detail_yqq")) {
                String json = """
                    {"req":{"code":0,"data":{"track_info":{
                      "id":97773,"mid":"001JD2","name":"晴天","interval":269,
                      "file":{"media_mid":"001MEDIA"},
                      "album":{"mid":"000MkM","name":"叶惠美"},
                      "singer":[{"mid":"0025NhlN","name":"周杰伦"}],
                      "pay":{"pay_play":1}
                    }}}}""";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected request: " + body));
        };

        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"), null);
        var play = provider.resolvePlay(CallerContext.guest(Map.of()), "001JD2", "standard").block();
        assertThat(play).isNotNull();
        assertThat(play.status()).isEqualTo(PlayStatus.TRIAL);
        assertThat(play.delivery()).isInstanceOf(DirectHttpsUrl.class);
        assertThat(((DirectHttpsUrl) play.delivery()).url()).startsWith("https://ws.stream.qqmusic.qq.com/");
        assertThat(play.trial()).isNotNull();
        assertThat(play.trial().originStartMs()).isNull();
        assertThat(play.trial().originEndMs()).isNull();
        assertThat(play.trial().durationMs()).isEqualTo(45_000L);

        var tracks = provider.getTracks(CallerContext.guest(Map.of()), List.of("001JD2")).block();
        assertThat(tracks).hasSize(1);
        assertThat(tracks.get(0).opaqueIds())
            .containsEntry("songmid", "001JD2")
            .containsEntry("songid", "97773")
            .containsEntry("mediaMid", "001MEDIA");

        // 缺失本地 MQTT 会话时绝不静默切换通道
        var missing = provider.pollAuth("qqmusic", null, null, Map.of("qrKey", "gone"), Map.of()).block();
        assertThat(missing).isNotNull();
        assertThat(missing.state()).isEqualTo(PollState.CHANNEL_UNAVAILABLE);
        assertThat(missing.switchChannelSuggested()).isTrue();
    }

    @Test
    void wechatQrAuthFollowsRealQrconnectPollAndMusicuExchange() {
        byte[] fakePng = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
        };
        AtomicInteger pollStep = new AtomicInteger();
        SafeHttpClient stubHttp = req -> {
            if (req.url().startsWith("https://open.weixin.qq.com/connect/qrconnect")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "<script>var u=\"https://lp.open.weixin.qq.com/connect/l/qrconnect?uuid=081wxUuidXYZ\";</script>".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().equals("https://open.weixin.qq.com/connect/qrcode/081wxUuidXYZ")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of("Content-Type", List.of("image/png")), fakePng));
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
        byte[] fakePng = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52
        };
        String qrsig = "TestQrSigValue_123456";
        AtomicReference<String> ptPollBody = new AtomicReference<>(
            "ptuiCB('0','0','https://ssl.ptlogin2.graph.qq.com/check_sig?pttype=1&uin=10086','0','登录成功！','PtUser')");
        SafeHttpClient stubHttp = req -> {
            if (req.url().startsWith("https://xui.ptlogin2.qq.com/ssl/ptqrshow")) {
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("qrsig=" + qrsig + "; Path=/; HttpOnly")), fakePng));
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
    void anonymousSearchUsesLiteAnonymousCommHeaders() {
        AtomicReference<SafeHttpClient.Request> captured = new AtomicReference<>();
        SafeHttpClient stubHttp = req -> {
            captured.set(req);
            String json = "{\"req\":{\"code\":0,\"data\":{\"meta\":{\"sum\":0},\"body\":{\"song\":{\"list\":[]}}}}}";
            return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
        };
        QqProvider provider = new QqProvider(stubHttp, () -> Instant.parse("2026-12-08T00:00:00Z"), null);
        provider.search(CallerContext.guest(Map.of()), "晴天", SearchScope.TRACK, 0, 10).block();
        assertThat(captured.get()).isNotNull();
        String body = new String(captured.get().body(), StandardCharsets.UTF_8);
        assertThat(body).contains("\"tmeAppID\":\"qqmusiclight\"", "\"ct\":11");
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
            String body = new String(req.body(), StandardCharsets.UTF_8);
            filenames.add(body);
            // F000 和 M800 返回空 purl；M500 返回可播直链（验证 hires 一路降级且不中断）
            if (body.contains("F000001TEST") || body.contains("M800001TEST")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"req\":{\"code\":0,\"data\":{\"sip\":[],\"midurlinfo\":[{\"purl\":\"\"}]}}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (body.contains("M500001TEST")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"req\":{\"code\":0,\"data\":{\"sip\":[\"http://ws.stream.qqmusic.qq.com/\"],\"midurlinfo\":[{\"purl\":\"M500001TEST.mp3?vkey=ok\"}]}}}".getBytes(StandardCharsets.UTF_8)));
            }
            // standard 场景仅 M500 空，验证 C400 m4a 兜底
            if (body.contains("M500002C400")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"req\":{\"code\":0,\"data\":{\"sip\":[],\"midurlinfo\":[{\"purl\":\"\"}]}}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (body.contains("C400002C400")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"req\":{\"code\":0,\"data\":{\"sip\":[\"https://ws.stream.qqmusic.qq.com/\"],\"midurlinfo\":[{\"purl\":\"C400002C400.m4a?vkey=ok\"}]}}}".getBytes(StandardCharsets.UTF_8)));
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
        assertThat(filenames).hasSize(3);

        var c400 = provider.resolvePlay(CallerContext.guest(Map.of()), "002C400", "standard").block();
        assertThat(c400).isNotNull();
        assertThat(c400.status()).isEqualTo(PlayStatus.FULL);
        assertThat(c400.codec()).isEqualTo("aac");
        assertThat(c400.container()).isEqualTo("m4a");
    }

    @Test
    void buildsCoverMediaProxyRequestsOnlyForAllowedCdnHostsAndPopulatesCoverProxyRef() {
        SafeHttpClient stubHttp = req -> {
            String body = new String(req.body(), StandardCharsets.UTF_8);
            if (body.contains("uniform_get_Dissinfo")) {
                String json = """
                    {"req":{"code":0,"data":{
                      "dirinfo":{
                        "title":"我喜欢","desc":"test","songnum":1,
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
        assertThat(urls).hasSize(1);

        // Fallback to c6.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg when GetLoginUserInfo lacks nick/logo
        SafeHttpClient stubFallback = req -> {
            if (req.url().contains("musicu.fcg")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"req\":{\"code\":0,\"data\":{}}}".getBytes(StandardCharsets.UTF_8)));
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
}
