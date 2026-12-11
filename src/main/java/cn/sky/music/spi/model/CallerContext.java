package cn.sky.music.spi.model;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * 传入各 {@code MusicProvider} 能力方法的强类型调用上下文。
 * <p>
 * 游客请求严禁携带任何个人 {@code credentials}；私有 NAS 源仅携带该绑定对应的 {@code serverBaseUrl}。
 */
public record CallerContext(
    MediaModels.IdentityKind identityKind,
    String ownerKey,
    String bindingId,
    String serverId,
    String serverBaseUrl,
    String musicFolderId,
    Map<String, String> credentials,
    Map<String, String> deviceCredentials
) {
    public CallerContext {
        credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
        deviceCredentials = deviceCredentials == null ? Map.of() : Map.copyOf(deviceCredentials);
        if (identityKind == MediaModels.IdentityKind.GUEST && !credentials.isEmpty()) {
            throw new IllegalArgumentException("GUEST caller context must NEVER carry personal credentials");
        }
    }

    public static CallerContext guest(Map<String, String> guestDevice) {
        return new CallerContext(MediaModels.IdentityKind.GUEST, null, null, null, null, null, Map.of(), guestDevice);
    }

    public static CallerContext showcase(String serverId, String serverBaseUrl, Map<String, String> showcaseCreds) {
        return new CallerContext(MediaModels.IdentityKind.SHOWCASE, null, null, serverId, serverBaseUrl, null, showcaseCreds, Map.of());
    }

    public static CallerContext user(
        String ownerKey,
        String bindingId,
        String serverId,
        String serverBaseUrl,
        String musicFolderId,
        Map<String, String> userCreds,
        Map<String, String> deviceCreds
    ) {
        return new CallerContext(MediaModels.IdentityKind.USER, ownerKey, bindingId, serverId, serverBaseUrl, musicFolderId, userCreds, deviceCreds);
    }

    public boolean isAuthenticatedUpstream() {
        return identityKind != MediaModels.IdentityKind.GUEST;
    }

    /** Cache partition for upstream results. Include both credential sets without retaining their values in keys. */
    public String upstreamFingerprint() {
        var value = new StringBuilder(256);
        appendPart(value, identityKind.name());
        appendPart(value, ownerKey);
        appendPart(value, bindingId);
        appendPart(value, serverId);
        appendPart(value, serverBaseUrl);
        appendPart(value, musicFolderId);
        appendMap(value, credentials);
        appendMap(value, deviceCredentials);
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(value.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static void appendMap(StringBuilder target, Map<String, String> values) {
        target.append(values.size()).append(':');
        values.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            appendPart(target, entry.getKey());
            appendPart(target, entry.getValue());
        });
    }

    private static void appendPart(StringBuilder target, String value) {
        if (value == null) {
            target.append("-:");
        } else {
            target.append(value.length()).append(':').append(value);
        }
    }
}
