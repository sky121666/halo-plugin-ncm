package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.AuthModels.AuthPollResult;
import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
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

        SafeHttpClient noopHttp = req -> Mono.error(new AssertionError("Unexpected HTTP call"));
        QqProvider provider = new QqProvider(noopHttp, Instant::now, fakeTransport);
        try {
            var started = provider.startAuth("mobile", null, null, Map.of(), Map.of()).block();
            assertThat(started).isNotNull();
            assertThat(started.flowId()).isEqualTo("qq");
            assertThat(urls).containsExactly(
                "wss://mu.y.qq.com/ws/handshake",
                "wss://mu.y.qq.com/ws/handshake/edge2:443");

            // 推送 QoS 1 cookies PUBLISH（拆成两片模拟 TCP/WS 分片）
            ByteArrayOutputStream pubBody = new ByteArrayOutputStream();
            pubBody.writeBytes(QqMqttCodec.encodeUtf8("management.qrcode_login/" + started.qrKey()));
            pubBody.write(0x00);
            pubBody.write(0x07); // packetId = 7
            pubBody.writeBytes(QqMqttCodec.encodeProperties(null, List.of(new QqMqttCodec.PropertyEntry("type", "cookies"))));
            pubBody.writeBytes("{\"uin\":\"123456\",\"musickey\":\"mk-secret\",\"nickname\":\"Alice\"}".getBytes(StandardCharsets.UTF_8));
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
            assertThat(poll.credentialFields()).containsEntry("uin", "123456").containsEntry("musickey", "mk-secret");
            assertThat(pubAckSent.get()).isTrue();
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
}
