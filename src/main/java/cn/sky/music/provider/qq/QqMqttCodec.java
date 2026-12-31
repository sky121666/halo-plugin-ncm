package cn.sky.music.provider.qq;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 零依赖纯 Java MQTT 5.0-over-WebSocket（{@code wss://mu.y.qq.com/ws/handshake}）帧编解码器。
 * <p>
 * 对应 {@code qq-music-api@v3.3.9}（MIT）{@code src/services/auth/mqtt.ts} 协议格式，
 * 不引入 HiveMQ 等第三方依赖，避免 Halo PF4J 类加载器中的 Netty 版本冲突。
 */
public final class QqMqttCodec {

    public static final String MQTT_HOST = "mu.y.qq.com";
    public static final String MQTT_INITIAL_PATH = "/ws/handshake";
    public static final String MQTT_SUBPROTOCOL = "mqtt";
    public static final String DEFAULT_APP_ID = "qqmusic";

    public static final byte TYPE_CONNECT = 0x10;
    public static final byte TYPE_CONNACK = 0x20;
    public static final byte TYPE_PUBLISH_MASK = 0x30;
    public static final byte TYPE_PUBACK = 0x40;
    public static final byte TYPE_SUBSCRIBE = (byte) 0x82;
    public static final byte TYPE_SUBACK = (byte) 0x90;
    public static final byte TYPE_PINGREQ = (byte) 0xC0;
    public static final byte TYPE_DISCONNECT = (byte) 0xE0;

    private QqMqttCodec() {
    }

    public record VarInt(int value, int bytesRead) {
    }

    public record PropertyEntry(String key, String value) {
    }

    public record ParsedProperties(Map<String, String> userProperties, String serverReference, String reasonString, int nextOffset) {
    }

    public record SplitResult(List<byte[]> packets, byte[] remainder) {
    }

    public record PublishPacket(String topic, int qos, int packetId, ParsedProperties properties, byte[] payload) {
        public String payloadUtf8() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    public record ConnAckPacket(boolean sessionPresent, int reasonCode, ParsedProperties properties) {
    }

    public static byte[] encodeVariableInteger(int input) {
        if (input < 0 || input > 268_435_455) {
            throw new IllegalArgumentException("MQTT variable integer out of range: " + input);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(4);
        int value = input;
        do {
            int digit = value % 128;
            value /= 128;
            if (value > 0) digit |= 0x80;
            out.write(digit);
        } while (value > 0);
        return out.toByteArray();
    }

    public static VarInt decodeVariableInteger(byte[] buf, int offset) {
        return decodeVariableInteger(buf, offset, buf.length);
    }

    private static VarInt decodeVariableInteger(byte[] buf, int offset, int limit) {
        int multiplier = 1;
        int value = 0;
        for (int i = 0; i < 4; i++) {
            if (offset + i >= limit) return null;
            int digit = buf[offset + i] & 0xFF;
            value += (digit & 0x7F) * multiplier;
            if ((digit & 0x80) == 0) {
                return new VarInt(value, i + 1);
            }
            multiplier *= 128;
        }
        throw new IllegalArgumentException("Malformed MQTT variable integer (> 4 bytes)");
    }

    public static byte[] encodeUtf8(String value) {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        if (data.length > 0xFFFF) {
            throw new IllegalArgumentException("MQTT UTF-8 string exceeds 65535 bytes");
        }
        byte[] out = new byte[2 + data.length];
        out[0] = (byte) ((data.length >>> 8) & 0xFF);
        out[1] = (byte) (data.length & 0xFF);
        System.arraycopy(data, 0, out, 2, data.length);
        return out;
    }

    public static byte[] encodeProperties(String authMethod, List<PropertyEntry> userProps) {
        ByteArrayOutputStream body = new ByteArrayOutputStream(128);
        if (authMethod != null && !authMethod.isEmpty()) {
            body.write(0x15);
            body.writeBytes(encodeUtf8(authMethod));
        }
        if (userProps != null) {
            for (PropertyEntry entry : userProps) {
                body.write(0x26);
                body.writeBytes(encodeUtf8(entry.key()));
                body.writeBytes(encodeUtf8(entry.value()));
            }
        }
        byte[] raw = body.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream(4 + raw.length);
        out.writeBytes(encodeVariableInteger(raw.length));
        out.writeBytes(raw);
        return out.toByteArray();
    }

    public static byte[] wrapPacket(int headerByte, byte[] body) {
        byte[] len = encodeVariableInteger(body.length);
        byte[] out = new byte[1 + len.length + body.length];
        out[0] = (byte) (headerByte & 0xFF);
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(body, 0, out, 1 + len.length, body.length);
        return out;
    }

    public static byte[] buildConnectPacket(String clientId, String qrcodeId) {
        ByteArrayOutputStream body = new ByteArrayOutputStream(256);
        body.writeBytes(encodeUtf8("MQTT"));
        body.write(0x05); // protocol version 5.0
        body.write(0x02); // clean start
        body.write(0x00); // keepAlive = 45s (big-endian)
        body.write(45);
        body.writeBytes(encodeProperties("pass", List.of(
            new PropertyEntry("tmeAppID", DEFAULT_APP_ID),
            new PropertyEntry("business", "management"),
            new PropertyEntry("hashTag", qrcodeId),
            new PropertyEntry("clientTag", "management.user"),
            new PropertyEntry("userID", qrcodeId)
        )));
        body.writeBytes(encodeUtf8(clientId));
        return wrapPacket(TYPE_CONNECT, body.toByteArray());
    }

    public static byte[] buildSubscribePacket(String qrcodeId) {
        ByteArrayOutputStream body = new ByteArrayOutputStream(128);
        body.write(0x00);
        body.write(0x01); // packet id = 1
        body.writeBytes(encodeProperties(null, List.of(
            new PropertyEntry("authorization", "tmelogin"),
            new PropertyEntry("pubsub", "unicast")
        )));
        body.writeBytes(encodeUtf8("management.qrcode_login/" + qrcodeId));
        body.write(0x00); // QoS 0
        return wrapPacket(TYPE_SUBSCRIBE, body.toByteArray());
    }

    public static byte[] buildPubAckPacket(int packetId) {
        return new byte[] {
            TYPE_PUBACK, 0x02,
            (byte) ((packetId >>> 8) & 0xFF),
            (byte) (packetId & 0xFF)
        };
    }

    public static byte[] buildPingReqPacket() {
        return new byte[] { TYPE_PINGREQ, 0x00 };
    }

    public static byte[] buildDisconnectPacket(int reasonCode) {
        return new byte[] { TYPE_DISCONNECT, 0x01, (byte) (reasonCode & 0xFF) };
    }

    /** 将字节流切分为完整的 MQTT 帧列表与尚未收齐的尾部残留字节。 */
    public static SplitResult splitPackets(byte[] buffer) {
        List<byte[]> packets = new ArrayList<>();
        int cursor = 0;
        while (cursor < buffer.length) {
            if (cursor + 1 >= buffer.length) break;
            VarInt rem = decodeVariableInteger(buffer, cursor + 1);
            if (rem == null) break;
            int totalLen = 1 + rem.bytesRead() + rem.value();
            if (cursor + totalLen > buffer.length) break;
            packets.add(Arrays.copyOfRange(buffer, cursor, cursor + totalLen));
            cursor += totalLen;
        }
        byte[] rest = cursor == buffer.length ? new byte[0] : Arrays.copyOfRange(buffer, cursor, buffer.length);
        return new SplitResult(packets, rest);
    }

    public static ConnAckPacket parseConnAck(byte[] packet) {
        if (packet.length < 4 || (packet[0] & 0xF0) != TYPE_CONNACK) {
            throw new IllegalArgumentException("Not a CONNACK packet");
        }
        VarInt rem = decodeVariableInteger(packet, 1);
        if (rem == null) throw new IllegalArgumentException("Truncated CONNACK");
        int pos = 1 + rem.bytesRead();
        int end = pos + rem.value();
        if (end > packet.length || pos + 2 > end) {
            throw new IllegalArgumentException("Truncated CONNACK");
        }
        boolean sessionPresent = (packet[pos] & 0x01) != 0;
        int reasonCode = packet[pos + 1] & 0xFF;
        ParsedProperties props = parseProperties(packet, pos + 2, end);
        return new ConnAckPacket(sessionPresent, reasonCode, props);
    }

    public static PublishPacket parsePublish(byte[] packet) {
        if (packet.length < 4 || (packet[0] & 0xF0) != TYPE_PUBLISH_MASK) {
            throw new IllegalArgumentException("Not a PUBLISH packet");
        }
        int qos = (packet[0] & 0x06) >>> 1;
        VarInt rem = decodeVariableInteger(packet, 1);
        if (rem == null) throw new IllegalArgumentException("Truncated PUBLISH");
        int start = 1 + rem.bytesRead();
        int end = start + rem.value();
        if (end > packet.length) throw new IllegalArgumentException("PUBLISH length overflow");

        int topicLen = readUint16(packet, start, end);
        String topic = readUtf8(packet, start + 2, topicLen, end);
        int pos = start + 2 + topicLen;
        int packetId = 0;
        if (qos > 0) {
            packetId = readUint16(packet, pos, end);
            pos += 2;
        }
        ParsedProperties props = parseProperties(packet, pos, end);
        byte[] payload = Arrays.copyOfRange(packet, props.nextOffset(), end);
        return new PublishPacket(topic, qos, packetId, props, payload);
    }

    public static ParsedProperties parseProperties(byte[] buf, int offset) {
        return parseProperties(buf, offset, buf.length);
    }

    private static ParsedProperties parseProperties(byte[] buf, int offset, int limit) {
        if (offset < 0 || offset > limit || limit > buf.length) {
            throw new IllegalArgumentException("MQTT properties offset out of bounds");
        }
        VarInt len = decodeVariableInteger(buf, offset, limit);
        if (len == null) throw new IllegalArgumentException("Truncated MQTT properties");
        int cursor = offset + len.bytesRead();
        int end = cursor + len.value();
        if (end > limit) throw new IllegalArgumentException("MQTT properties overflow");

        Map<String, String> userProps = new LinkedHashMap<>();
        String serverRef = null;
        String reason = null;
        while (cursor < end) {
            int id = buf[cursor++] & 0xFF;
            switch (id) {
                case 0x26 -> {
                    int kLen = readUint16(buf, cursor, end);
                    String k = readUtf8(buf, cursor + 2, kLen, end);
                    cursor += 2 + kLen;
                    int vLen = readUint16(buf, cursor, end);
                    String v = readUtf8(buf, cursor + 2, vLen, end);
                    cursor += 2 + vLen;
                    userProps.put(k, v);
                }
                case 0x1C -> {
                    int sLen = readUint16(buf, cursor, end);
                    serverRef = readUtf8(buf, cursor + 2, sLen, end);
                    cursor += 2 + sLen;
                }
                case 0x1F -> {
                    int rLen = readUint16(buf, cursor, end);
                    reason = readUtf8(buf, cursor + 2, rLen, end);
                    cursor += 2 + rLen;
                }
                default -> cursor = skipProperty(buf, cursor, end, id);
            }
        }
        return new ParsedProperties(Map.copyOf(userProps), serverRef, reason, end);
    }

    private static int skipProperty(byte[] buf, int offset, int limit, int id) {
        int next = switch (id) {
            case 0x03, 0x08, 0x12, 0x15, 0x1A, 0x09, 0x16 -> offset + 2 + readUint16(buf, offset, limit);
            case 0x13, 0x21, 0x22, 0x23 -> offset + 2;
            case 0x02, 0x11, 0x18, 0x27 -> offset + 4;
            case 0x01, 0x17, 0x19, 0x24, 0x25, 0x28, 0x29, 0x2A -> offset + 1;
            case 0x0B -> {
                VarInt v = decodeVariableInteger(buf, offset, limit);
                if (v == null) throw new IllegalArgumentException("Truncated subscription identifier");
                yield offset + v.bytesRead();
            }
            default -> throw new IllegalArgumentException("Unsupported MQTT 5.0 property 0x" + Integer.toHexString(id));
        };
        if (next > limit) throw new IllegalArgumentException("Truncated MQTT 5.0 property 0x" + Integer.toHexString(id));
        return next;
    }

    private static int readUint16(byte[] buf, int offset, int limit) {
        if (offset + 2 > limit) throw new IllegalArgumentException("Truncated uint16");
        return ((buf[offset] & 0xFF) << 8) | (buf[offset + 1] & 0xFF);
    }

    private static String readUtf8(byte[] buf, int offset, int length, int limit) {
        if (length < 0 || offset + length > limit) throw new IllegalArgumentException("Truncated MQTT UTF-8 string");
        return new String(buf, offset, length, StandardCharsets.UTF_8);
    }
}
