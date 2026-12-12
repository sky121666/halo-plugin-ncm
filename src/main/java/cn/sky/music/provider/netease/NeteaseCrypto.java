package cn.sky.music.provider.netease;

import static java.nio.charset.StandardCharsets.UTF_8;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.interfaces.XECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 网易云音乐协议加密工具（MIT，WEAPI / EAPI / XEAPI / LinuxAPI）。
 */
public final class NeteaseCrypto {

    private static final String IV = "0102030405060708";
    private static final String PRESET_KEY = "0CoJUm6Qyw8W8jud";
    private static final String LINUXAPI_KEY = "rFgB&h#%2?^eDg:Q";
    private static final String EAPI_KEY = "e82ckenh8dichen8";
    private static final byte[] XEAPI_STATIC_KEY = HexFormat.of()
        .parseHex("ab1d5a430f6bb04a3f01e81ddd72bd916d5ce591248ac128714806d7f8fb1b84");
    private static final byte[] XEAPI_SIGN_KEY = "mUHCwVNWJbunMqAHf5MImuirT6plvs6VSFW62MGHstFQxhBGdEoIhLItH3djc4+FB/OKty3+lL2rGeoFBpVe5g==".getBytes(UTF_8);
    private static final String BASE62 =
        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String RSA_PUBLIC_KEY =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDgtQn2JZ34ZC28NWYpAUd98iZ37BUrX/aKzmFbt7clFSs6sXqHauqKWqdtLkF2KexO40H1YTX8z2lSgBBOAxLsvaklV8k4cBFK9snQXE9/DDaFt6Rr7iVZMldczhC0JNgTz+SHXT6CBHuX3e9SdB1Ua44oncaTWz7OBGLbCiK45wIDAQAB";
    private static final byte[] ANON_XOR_KEY = "3go8&$8*3*3h0k(2)2".getBytes(UTF_8);
    private static final byte[] X25519_SPKI_PREFIX = HexFormat.of().parseHex("302a300506032b656e032100");
    private static final byte[] X25519_PKCS8_PREFIX = HexFormat.of().parseHex("302e020100300506032b656e04220420");

    private static final BigInteger RSA_MODULUS;
    private static final BigInteger RSA_EXPONENT;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    static {
        try {
            var spec = new X509EncodedKeySpec(Base64.getDecoder().decode(RSA_PUBLIC_KEY));
            var key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
            RSA_MODULUS = key.getModulus();
            RSA_EXPONENT = key.getPublicExponent();
        } catch (GeneralSecurityException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private NeteaseCrypto() {
    }

    public static String randomSecretKey() {
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 16; i++) {
            sb.append(BASE62.charAt(RANDOM.nextInt(BASE62.length())));
        }
        return sb.toString();
    }

    public static String randomDeviceIdHex() {
        byte[] b = new byte[26];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b).toUpperCase();
    }

    public static String randomLowerHex(int byteLen) {
        byte[] b = new byte[Math.max(1, byteLen)];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b);
    }

    public static String randomLowerAlpha(int charLen) {
        int len = Math.max(1, charLen);
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) ('a' + RANDOM.nextInt(26)));
        }
        return sb.toString();
    }

    /**
     * 游客注册对内层 Base64 含 '+' 或 '/' 的摘要会返回业务码 400。
     * 仅在本地生成新游客标识时检查，保留标准编码和填充，个人设备标识不参与。
     */
    static String randomGuestDeviceId() {
        for (int attempt = 0; attempt < 64; attempt++) {
            String deviceId = randomDeviceIdHex();
            String digest = anonymousDigest(deviceId);
            if (digest.indexOf('+') < 0 && digest.indexOf('/') < 0) {
                return deviceId;
            }
        }
        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "无法生成网易云游客标识");
    }

    private static String anonymousDigest(String deviceId) {
        byte[] raw = deviceId.getBytes(UTF_8);
        byte[] xored = new byte[raw.length];
        for (int i = 0; i < raw.length; i++) {
            xored[i] = (byte) (raw[i] ^ ANON_XOR_KEY[i % ANON_XOR_KEY.length]);
        }
        return Base64.getEncoder().encodeToString(md5Bytes(xored));
    }

    /** 构造 {@code register/anonimous} 的 XOR + MD5 Base64 用户名载荷。 */
    public static String encodeAnonymousUsername(String deviceId) {
        return Base64.getEncoder().encodeToString((deviceId + " " + anonymousDigest(deviceId)).getBytes(UTF_8));
    }

    public static Map<String, String> weapi(String json) {
        return weapi(json, randomSecretKey());
    }

    public static Map<String, String> weapi(String json, String secretKey) {
        String params = aesCbcBase64(aesCbcBase64(json, PRESET_KEY, IV), secretKey, IV);
        String reversed = new StringBuilder(secretKey).reverse().toString();
        Map<String, String> out = new LinkedHashMap<>();
        out.put("params", params);
        out.put("encSecKey", rsaNoPadding(reversed));
        return out;
    }

    public static Map<String, String> linuxapi(String json) {
        return Map.of("eparams", aesEcbHex(json, LINUXAPI_KEY));
    }

    public static Map<String, String> eapi(String urlPath, String jsonText) {
        String digest = md5Hex("nobody" + urlPath + "use" + jsonText + "md5forencrypt");
        String data = urlPath + "-36cd479b6b5-" + jsonText + "-36cd479b6b5-" + digest;
        return Map.of("params", aesEcbHex(data, EAPI_KEY));
    }

    public static String eapiResDecrypt(byte[] cipherBytes, boolean gzip) {
        byte[] plain = aesEcb(Cipher.DECRYPT_MODE, cipherBytes, EAPI_KEY);
        if (gzip || plain.length > 1 && (plain[0] & 0xff) == 0x1f && (plain[1] & 0xff) == 0x8b) {
            plain = gunzip(plain);
        }
        return new String(plain, UTF_8);
    }

    public static String eapiReqDecrypt(String hexParams) {
        return new String(aesEcb(Cipher.DECRYPT_MODE, HEX.parseHex(hexParams.toLowerCase()), EAPI_KEY), UTF_8);
    }

    static String xeapiKeySignature(String timestamp, String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(XEAPI_SIGN_KEY, "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal((timestamp + nonce).getBytes(UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("XEAPI public key signature failed", error);
        }
    }

    static String xeapiPublicKeyDecrypt(String encryptedData) {
        return new String(aesEcb(Cipher.DECRYPT_MODE, Base64.getDecoder().decode(encryptedData), XEAPI_STATIC_KEY), UTF_8);
    }

    static Map<String, String> xeapi(String plaintext, String publicKey, String version, String sk) {
        try {
            byte[] server = Base64.getDecoder().decode(publicKey);
            if (server.length != 32) {
                throw new IllegalArgumentException("Invalid XEAPI public key size");
            }
            byte[] dynamicKey = randomBytes(16);
            byte[] message = aesEcb(Cipher.ENCRYPT_MODE, plaintext.getBytes(UTF_8), XEAPI_STATIC_KEY);
            byte[] cipher = aesEcb(Cipher.ENCRYPT_MODE, xeapiPayload(message), dynamicKey);
            var ephemeral = KeyPairGenerator.getInstance("X25519").generateKeyPair();
            byte[] encodedPub = ephemeral.getPublic().getEncoded();
            byte[] publicRaw = Arrays.copyOfRange(encodedPub, encodedPub.length - 32, encodedPub.length);
            byte[] privateRaw = ((XECPrivateKey) ephemeral.getPrivate()).getScalar().orElseThrow();
            byte[] envelope = (Base64.getEncoder().encodeToString(dynamicKey) + "|android|" + sk).getBytes(UTF_8);
            byte[] sealed = sealX25519Envelope(privateRaw, publicRaw, server, randomBytes(12), publicRaw, envelope);
            byte[] revision = aesEcb(Cipher.ENCRYPT_MODE, (version + "|").getBytes(UTF_8), XEAPI_STATIC_KEY);
            return Map.of(
                "C", Base64.getUrlEncoder().withoutPadding().encodeToString(cipher),
                "S", Base64.getEncoder().encodeToString(sealed),
                "R", Base64.getEncoder().encodeToString(revision));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("XEAPI payload encryption failed", error);
        }
    }

    private static byte[] xeapiPayload(byte[] ciphertext) {
        byte[] mask = randomBytes(16);
        int shift = (mask[0] & 0x0f) % ciphertext.length;
        byte[] payload = Arrays.copyOf(mask, mask.length + ciphertext.length);
        for (int i = 0; i < ciphertext.length; i++) {
            int position = (i + shift) % ciphertext.length;
            payload[mask.length + i] = (byte) (ciphertext[position] ^ mask[position % mask.length]);
        }
        return payload;
    }

    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /**
     * 确定性 X25519 + HKDF-SHA256 + AES-128-GCM 封装（支持固定双方密钥对与 IV 断言 XEAPI {@code S} 载荷）。
     */
    public static byte[] sealX25519Envelope(
        byte[] clientPriv32,
        byte[] clientPub32,
        byte[] serverPub32,
        byte[] iv12,
        byte[] hkdfInfo,
        byte[] plaintext
    ) {
        try {
            byte[] pkcs8 = concat(X25519_PKCS8_PREFIX, clientPriv32);
            byte[] spki = concat(X25519_SPKI_PREFIX, serverPub32);
            KeyFactory kf = KeyFactory.getInstance("X25519");
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(spki));

            KeyAgreement ka = KeyAgreement.getInstance("X25519");
            ka.init(priv);
            ka.doPhase(pub, true);
            byte[] shared = ka.generateSecret();

            // HKDF-SHA256 (zero salt, 16-byte AES-128 key)
            Mac extract = Mac.getInstance("HmacSHA256");
            extract.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
            byte[] prk = extract.doFinal(shared);
            Mac expand = Mac.getInstance("HmacSHA256");
            expand.init(new SecretKeySpec(prk, "HmacSHA256"));
            expand.update(hkdfInfo);
            expand.update((byte) 0x01);
            byte[] aesKey = Arrays.copyOf(expand.doFinal(), 16);

            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, iv12));
            byte[] ctTag = gcm.doFinal(plaintext);
            return concat(clientPub32, iv12, ctTag);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("X25519 envelope seal failed", e);
        }
    }

    /** 已知支持 HTTPS 的网易云官方音频 CDN 升级（避免 HTTPS 博客混合内容）。 */
    public static String upgradeKnownCdnToHttps(String url) {
        if (url != null && url.startsWith("http://")) {
            try {
                String host = java.net.URI.create(url).getHost();
                if (host != null && (host.endsWith(".music.126.net") || host.endsWith(".music.163.com"))) {
                    return "https://" + url.substring("http://".length());
                }
            } catch (IllegalArgumentException ignored) {
                return url;
            }
        }
        return url;
    }

    public static String md5Hex(String text) {
        return HEX.formatHex(md5Bytes(text.getBytes(UTF_8)));
    }

    private static byte[] md5Bytes(byte[] input) {
        try {
            return MessageDigest.getInstance("MD5").digest(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String aesCbcBase64(String text, String key, String iv) {
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key.getBytes(UTF_8), "AES"),
                new IvParameterSpec(iv.getBytes(UTF_8)));
            return Base64.getEncoder().encodeToString(c.doFinal(text.getBytes(UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String aesEcbHex(String text, String key) {
        return HEX.formatHex(aesEcb(Cipher.ENCRYPT_MODE, text.getBytes(UTF_8), key)).toUpperCase();
    }

    private static byte[] aesEcb(int mode, byte[] input, String key) {
        return aesEcb(mode, input, key.getBytes(UTF_8));
    }

    private static byte[] aesEcb(int mode, byte[] input, byte[] key) {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
            c.init(mode, new SecretKeySpec(key, "AES"));
            return c.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String rsaNoPadding(String text) {
        BigInteger m = new BigInteger(1, text.getBytes(UTF_8));
        String hex = m.modPow(RSA_EXPONENT, RSA_MODULUS).toString(16);
        int len = (RSA_MODULUS.bitLength() + 7) / 8 * 2;
        return "0".repeat(Math.max(0, len - hex.length())) + hex;
    }

    private static byte[] gunzip(byte[] data) {
        try (var in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            int limit = 8 * 1024 * 1024;
            byte[] uncompressed = in.readNBytes(limit + 1);
            if (uncompressed.length > limit) {
                throw new IOException("NetEase response exceeds the decompression limit");
            }
            return uncompressed;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
