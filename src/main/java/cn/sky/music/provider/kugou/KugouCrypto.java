package cn.sky.music.provider.kugou;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 酷狗音乐请求签名与登录加解密工具（MIT，参考 {@code MakcRe/KuGouMusicApi@v1.6.3} {@code util/helper.js} / {@code util/crypto.js}）。
 */
public final class KugouCrypto {

    public static final String SALT_WEB = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt";
    public static final String SALT_ANDROID_STD = "OIlwieks28dk2k092lksi2UIkp";
    public static final String SALT_ANDROID_LITE = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA";
    public static final String SALT_REGISTER = "1014";
    public static final String SALT_SIGN_PARAMS = "R6snCXJgbCaj9WFRJKefTMIFp0ey6Gza";

    private static final String RSA_PUB_STD_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDIAG7QOELSYoIJvTFJhMpe1s/gbjDJX51HBNnEl5HX"
            + "qTW6lQ7LC8jr9fWZTwusknp+sVGzwd40MwP6U5yDE27M/X1+UR4tvOGOqp94TJtQ1EPnWGWXngpeIW5G"
            + "xoQGao1rmYWAu6oi1z9XkChrsUdC6DJE5E221wf/4WLFxwAtRQIDAQAB";
    private static final String ALPHANUM = "abcdefghijklmnopqrstuvwxyz0123456789";

    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final RSAPublicKey STD_RSA_KEY = parseRsaPublicKey(RSA_PUB_STD_B64);

    private KugouCrypto() {
    }

    public record AesResult(String cipherHex, String tempKey) {
    }

    /** Web 版签名：{@code md5(salt + sort(k=v).join('') + data + salt)}。 */
    public static String signatureWebParams(Map<String, String> params, String data) {
        String joined = params.entrySet().stream()
            .map(e -> e.getKey() + "=" + (e.getValue() == null ? "" : e.getValue()))
            .sorted()
            .collect(Collectors.joining());
        return md5Hex(SALT_WEB + joined + (data == null ? "" : data) + SALT_WEB);
    }

    /** Android 版签名（按 key 排序后拼接 {@code k=v}，支持标准版与概念版 lite）。 */
    public static String signatureAndroidParams(Map<String, String> params, String data, boolean lite) {
        String salt = lite ? SALT_ANDROID_LITE : SALT_ANDROID_STD;
        String joined = params.keySet().stream()
            .sorted()
            .map(k -> k + "=" + (params.get(k) == null ? "" : params.get(k)))
            .collect(Collectors.joining());
        return md5Hex(salt + joined + (data == null ? "" : data) + salt);
    }

    /** 设备注册签名（仅取值、按字典序排序）：{@code md5("1014" + sort(values).join('') + "1014")}。 */
    public static String signatureRegisterParams(Map<String, String> params) {
        List<String> values = params.values().stream()
            .map(v -> v == null ? "" : v)
            .sorted()
            .toList();
        return md5Hex(SALT_REGISTER + String.join("", values) + SALT_REGISTER);
    }

    /** 通用 sign 签名：{@code md5(sortByKey(k+v).join('') + data + salt)}。 */
    public static String signParams(Map<String, String> params, String data) {
        String joined = params.keySet().stream()
            .sorted()
            .map(k -> k + (params.get(k) == null ? "" : params.get(k)))
            .collect(Collectors.joining());
        return md5Hex(joined + (data == null ? "" : data) + SALT_SIGN_PARAMS);
    }

    /** 参数密钥签名 {@code signParamsKey}：{@code md5(appid + salt + clientver + data)}。 */
    public static String signParamsKey(String data, String appId, String clientVer, boolean lite) {
        String salt = lite ? SALT_ANDROID_LITE : SALT_ANDROID_STD;
        return md5Hex(appId + salt + clientVer + data);
    }

    /** 短信登录 AES-256-CBC/PKCS5 加密（{@code key = md5(tempKey)}, {@code iv = key.substring(16)}，输出小写 hex）。 */
    public static AesResult aesEncryptLogin(String plaintext, String fixedTempKey) {
        String tempKey = (fixedTempKey != null && !fixedTempKey.isEmpty()) ? fixedTempKey : randomLowerString(16);
        String keyStr = md5Hex(tempKey); // 32 ASCII hex bytes = 256-bit key
        String ivStr = keyStr.substring(16); // 16 ASCII hex bytes
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(keyStr.getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(ivStr.getBytes(StandardCharsets.UTF_8)));
            byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new AesResult(HEX.formatHex(ct), tempKey);
        } catch (Exception e) {
            throw new IllegalStateException("KuGou AES encrypt failed", e);
        }
    }

    /** 短信登录回包 {@code secu_params} 解密。 */
    public static String aesDecryptLogin(String cipherHex, String tempKey) {
        String keyStr = md5Hex(tempKey);
        String ivStr = keyStr.substring(16);
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(keyStr.getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(ivStr.getBytes(StandardCharsets.UTF_8)));
            byte[] pt = c.doFinal(HEX.parseHex(cipherHex.trim()));
            return new String(pt, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("KuGou AES decrypt failed", e);
        }
    }

    /** 短信登录 {@code pk} 字段：右补零至模长后的裸 RSA {@code m^e mod n}（小写 hex）。 */
    public static String rsaEncryptLogin(String plaintext) {
        byte[] raw = plaintext.getBytes(StandardCharsets.UTF_8);
        int keyLen = (STD_RSA_KEY.getModulus().bitLength() + 7) / 8;
        if (raw.length > keyLen) {
            throw new IllegalArgumentException("RSA input exceeds key size");
        }
        byte[] padded = new byte[keyLen];
        System.arraycopy(raw, 0, padded, 0, raw.length);
        BigInteger m = new BigInteger(1, padded);
        BigInteger enc = m.modPow(STD_RSA_KEY.getPublicExponent(), STD_RSA_KEY.getModulus());
        String hex = enc.toString(16);
        int targetLen = keyLen * 2;
        return hex.length() >= targetLen ? hex : "0".repeat(targetLen - hex.length()) + hex;
    }

    /** 设备注册 {@code r_register_dev} 的 PKCS1 v1.5 RSA 加密（输出小写 hex）。 */
    public static String rsaEncryptPkcs1(String plaintext) {
        try {
            Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            c.init(Cipher.ENCRYPT_MODE, STD_RSA_KEY);
            return HEX.formatHex(c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("KuGou RSA PKCS1 encrypt failed", e);
        }
    }

    /** 设备注册 / 歌单 AES-128-CBC/PKCS5 加密（6 位随机 key，输出 Base64）。 */
    public static AesResult playlistAesEncrypt(String plaintext, String fixedKey) {
        String key = (fixedKey != null && !fixedKey.isEmpty()) ? fixedKey : randomLowerString(6);
        String md5 = md5Hex(key);
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(md5.substring(0, 16).getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(md5.substring(16, 32).getBytes(StandardCharsets.UTF_8)));
            byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new AesResult(Base64.getEncoder().encodeToString(ct), key);
        } catch (Exception e) {
            throw new IllegalStateException("KuGou playlist AES encrypt failed", e);
        }
    }

    /** 设备注册回包 AES-128-CBC/PKCS5 解密（输入原始字节）。 */
    public static String playlistAesDecryptBytes(byte[] cipherBytes, String key) {
        String md5 = md5Hex(key);
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(md5.substring(0, 16).getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(md5.substring(16, 32).getBytes(StandardCharsets.UTF_8)));
            return new String(c.doFinal(cipherBytes), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("KuGou playlist AES decrypt failed", e);
        }
    }

    public static String randomMid() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b);
    }

    public static String randomLowerString(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(ALPHANUM.charAt(RANDOM.nextInt(ALPHANUM.length())));
        }
        return sb.toString();
    }

    public static String md5Hex(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAPublicKey parseRsaPublicKey(String b64) {
        try {
            byte[] der = Base64.getDecoder().decode(b64);
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load KuGou RSA public key", e);
        }
    }
}
