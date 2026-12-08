package cn.sky.music.provider.kugou;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 酷狗音乐 3 类请求签名算法（MIT，参考 {@code MakcRe/KuGouMusicApi@v1.6.3} {@code util/helper.js}）：
 * <ul>
 *   <li>{@link #signatureAndroidParams}（标准版 / 概念版 lite）；</li>
 *   <li>{@link #signatureWebParams}；</li>
 *   <li>{@link #signatureRegisterParams}（设备注册）。</li>
 * </ul>
 */
public final class KugouCrypto {

    public static final String SALT_WEB = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt";
    public static final String SALT_ANDROID_STD = "OIlwieks28dk2k092lksi2UIkp";
    public static final String SALT_ANDROID_LITE = "LnT6xpN3khm36zse0QzvmgTZ3waWdRSA";
    public static final String SALT_REGISTER = "1014";
    public static final String SALT_SIGN_PARAMS = "R6snCXJgbCaj9WFRJKefTMIFp0ey6Gza";

    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();

    private KugouCrypto() {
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

    public static String randomMid() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b);
    }

    public static String md5Hex(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
