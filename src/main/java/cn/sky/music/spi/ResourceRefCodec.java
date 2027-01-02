package cn.sky.music.spi;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * {@link ResourceRef} 规范二进制无填充 Base64URL（RFC 4648 §5）编解码器。
 * <p>
 * 二进制布局（所有长度均按 UTF-8 字节数计，解码总长上限 {@value #MAX_DECODED_BYTES} 字节，
 * 对应最长 {@value #MAX_ENCODED_CHARS} 个无填充 Base64URL 字符）：
 * <pre>
 * [0x01 version][u8 kind][u8 providerLen][provider UTF-8]
 * [u8 serverIdLen (0=null)][serverId UTF-8][u16-be itemIdLen][itemId UTF-8]
 * </pre>
 */
public final class ResourceRefCodec {

    public static final byte VERSION = 0x01;
    public static final int MAX_DECODED_BYTES = 512;
    public static final int MAX_ENCODED_CHARS = 683;
    private static final int HEADER_BYTES = 6; // version(1) + kind(1) + pLen(1) + sLen(1) + iLen(2)

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final byte[] B64URL_VAL = new byte[128];
    private static final ThreadLocal<CharsetDecoder> UTF8_DECODER = ThreadLocal.withInitial(() ->
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT));

    static {
        Arrays.fill(B64URL_VAL, (byte) -1);
        for (int i = 'A'; i <= 'Z'; i++) B64URL_VAL[i] = (byte) (i - 'A');
        for (int i = 'a'; i <= 'z'; i++) B64URL_VAL[i] = (byte) (i - 'a' + 26);
        for (int i = '0'; i <= '9'; i++) B64URL_VAL[i] = (byte) (i - '0' + 52);
        B64URL_VAL['-'] = 62;
        B64URL_VAL['_'] = 63;
    }

    private ResourceRefCodec() {
    }

    public static String encode(ResourceRef ref) {
        Objects.requireNonNull(ref, "ref must not be null");
        String provider = ref.provider();
        String serverId = ref.serverId();
        String itemId = ref.itemId();

        // provider 经 ResourceRef 构造校验必为纯 ASCII (^[a-z][a-z0-9-]{1,31}$)
        int pLen = provider.length();
        int sLen = serverId == null ? 0 : serverId.length();
        int iLen = itemId.length();
        int total = HEADER_BYTES + pLen + sLen + iLen;

        // 乐观单遍 ASCII 快路径：无额外扫描与中间 byte[] 分配；遇非 ASCII 字符回退 UTF-8
        if (sLen <= 0xFF && iLen <= 0xFFFF && total <= MAX_DECODED_BYTES) {
            byte[] out = new byte[total];
            int pos = 0;
            out[pos++] = VERSION;
            out[pos++] = ref.kind().code();
            out[pos++] = (byte) pLen;
            for (int i = 0; i < pLen; i++) {
                out[pos++] = (byte) provider.charAt(i);
            }
            out[pos++] = (byte) sLen;
            boolean asciiOk = true;
            if (sLen > 0) {
                for (int i = 0; i < sLen; i++) {
                    char c = serverId.charAt(i);
                    if (c >= 0x80) {
                        asciiOk = false;
                        break;
                    }
                    out[pos++] = (byte) c;
                }
            }
            if (asciiOk) {
                out[pos++] = (byte) ((iLen >>> 8) & 0xFF);
                out[pos++] = (byte) (iLen & 0xFF);
                for (int i = 0; i < iLen; i++) {
                    char c = itemId.charAt(i);
                    if (c >= 0x80) {
                        asciiOk = false;
                        break;
                    }
                    out[pos++] = (byte) c;
                }
            }
            if (asciiOk) {
                return ENCODER.encodeToString(out);
            }
        }
        return encodeUtf8Fallback(ref, provider, serverId, itemId);
    }

    private static String encodeUtf8Fallback(ResourceRef ref, String provider, String serverId, String itemId) {
        byte[] providerBytes = provider.getBytes(StandardCharsets.UTF_8);
        byte[] serverBytes = serverId == null ? new byte[0] : serverId.getBytes(StandardCharsets.UTF_8);
        byte[] itemBytes = itemId.getBytes(StandardCharsets.UTF_8);

        if (providerBytes.length == 0 || providerBytes.length > 0xFF) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "provider byte length out of range");
        }
        if (serverBytes.length > 0xFF) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "serverId byte length out of range");
        }
        if (itemBytes.length == 0 || itemBytes.length > 0xFFFF) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "itemId byte length out of range");
        }
        int total = HEADER_BYTES + providerBytes.length + serverBytes.length + itemBytes.length;
        if (total > MAX_DECODED_BYTES) {
            throw new MusicException(MusicErrorCode.INVALID_REF,
                "Encoded ResourceRef exceeds max " + MAX_DECODED_BYTES + " bytes: " + total);
        }

        byte[] out = new byte[total];
        int pos = 0;
        out[pos++] = VERSION;
        out[pos++] = ref.kind().code();
        out[pos++] = (byte) providerBytes.length;
        System.arraycopy(providerBytes, 0, out, pos, providerBytes.length);
        pos += providerBytes.length;
        out[pos++] = (byte) serverBytes.length;
        if (serverBytes.length > 0) {
            System.arraycopy(serverBytes, 0, out, pos, serverBytes.length);
            pos += serverBytes.length;
        }
        out[pos++] = (byte) ((itemBytes.length >>> 8) & 0xFF);
        out[pos++] = (byte) (itemBytes.length & 0xFF);
        System.arraycopy(itemBytes, 0, out, pos, itemBytes.length);
        return ENCODER.encodeToString(out);
    }

    /**
     * 严格单次解码：拒绝 {@code =} 填充、非法字符、非规范尾部填充位、非法 UTF-8、多余尾部字节及超长输入。
     */
    public static ResourceRef decode(String encoded) {
        if (encoded == null || encoded.isEmpty() || encoded.length() > MAX_ENCODED_CHARS) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid encoded ResourceRef length");
        }
        int len = encoded.length();
        int mod = len & 3;
        if (mod == 1) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid unpadded Base64URL length");
        }
        int fullGroups = len >>> 2;
        int outLen = fullGroups * 3 + (mod == 0 ? 0 : mod - 1);
        if (outLen < HEADER_BYTES + 2 || outLen > MAX_DECODED_BYTES) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Decoded ResourceRef byte length out of range");
        }
        byte[] raw = new byte[outLen];
        int src = 0;
        int dst = 0;
        for (int g = 0; g < fullGroups; g++) {
            int v0 = b64Val(encoded.charAt(src++));
            int v1 = b64Val(encoded.charAt(src++));
            int v2 = b64Val(encoded.charAt(src++));
            int v3 = b64Val(encoded.charAt(src++));
            int bits = (v0 << 18) | (v1 << 12) | (v2 << 6) | v3;
            raw[dst++] = (byte) (bits >>> 16);
            raw[dst++] = (byte) (bits >>> 8);
            raw[dst++] = (byte) bits;
        }
        if (mod == 2) {
            int v0 = b64Val(encoded.charAt(src++));
            int v1 = b64Val(encoded.charAt(src));
            if ((v1 & 0x0F) != 0) {
                throw new MusicException(MusicErrorCode.INVALID_REF, "Non-canonical Base64URL trailing bits");
            }
            raw[dst] = (byte) ((v0 << 2) | (v1 >>> 4));
        } else if (mod == 3) {
            int v0 = b64Val(encoded.charAt(src++));
            int v1 = b64Val(encoded.charAt(src++));
            int v2 = b64Val(encoded.charAt(src));
            if ((v2 & 0x03) != 0) {
                throw new MusicException(MusicErrorCode.INVALID_REF, "Non-canonical Base64URL trailing bits");
            }
            raw[dst++] = (byte) ((v0 << 2) | (v1 >>> 4));
            raw[dst] = (byte) ((v1 << 4) | (v2 >>> 2));
        }

        int pos = 0;
        byte version = raw[pos++];
        if (version != VERSION) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Unsupported ResourceRef version: " + version);
        }
        ResourceKind kind = ResourceKind.fromCode(raw[pos++]);
        int pLen = raw[pos++] & 0xFF;
        if (pLen == 0 || pos + pLen + 1 > raw.length) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Truncated provider in ResourceRef");
        }
        String provider = decodeStrictUtf8(raw, pos, pLen);
        pos += pLen;

        int sLen = raw[pos++] & 0xFF;
        if (pos + sLen + 2 > raw.length) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Truncated serverId in ResourceRef");
        }
        String serverId = sLen == 0 ? null : decodeStrictUtf8(raw, pos, sLen);
        pos += sLen;

        int iLen = ((raw[pos++] & 0xFF) << 8) | (raw[pos++] & 0xFF);
        if (iLen == 0 || pos + iLen != raw.length) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid itemId length or trailing bytes");
        }
        String itemId = decodeStrictUtf8(raw, pos, iLen);
        return new ResourceRef(provider, serverId, kind, itemId);
    }

    private static int b64Val(char c) {
        if (c >= 128) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Non-Base64URL character in ResourceRef");
        }
        int v = B64URL_VAL[c];
        if (v < 0) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Non-Base64URL character in ResourceRef");
        }
        return v;
    }

    private static String decodeStrictUtf8(byte[] bytes, int offset, int length) {
        boolean ascii = true;
        for (int i = offset, end = offset + length; i < end; i++) {
            if (bytes[i] < 0) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            return new String(bytes, offset, length, StandardCharsets.ISO_8859_1);
        }
        CharsetDecoder decoder = UTF8_DECODER.get();
        decoder.reset();
        try {
            return decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString();
        } catch (CharacterCodingException e) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid UTF-8 in ResourceRef", e);
        }
    }
}
