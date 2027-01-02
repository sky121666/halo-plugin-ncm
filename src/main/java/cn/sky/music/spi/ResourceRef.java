package cn.sky.music.spi;

import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 跨音源、跨 NAS 实例的统一资源四元组引用。
 *
 * @param provider 开放短 ID，匹配 {@code ^[a-z][a-z0-9-]{1,31}$} 且非保留路由前缀
 * @param serverId 固定上游源为 {@code null}；管理员托管 NAS 源为非空不可复用 UUIDv4（禁止空串）
 * @param kind     资源类别（防止同库同 ID 音频与封面/专辑冲突）
 * @param itemId   平台原生不透明 ID（非空，保留大小写及 {@code / % + :} 等合法字符）
 */
public record ResourceRef(
    String provider,
    String serverId,
    ResourceKind kind,
    String itemId
) {
    public static final Pattern PROVIDER_ID_PATTERN = Pattern.compile("^[a-z][a-z0-9-]{1,31}$");

    /** 保留路由前缀：禁止作为 {@code providerId} 注册，避免与版本、旧卡片及 SPA 路径碰撞。 */
    public static final Set<String> RESERVED_PROVIDER_IDS = Set.of(
        "card", "v1", "r", "song", "playlist", "album", "artist",
        "search", "library", "explore", "meta", "assets"
    );

    public ResourceRef {
        validateProviderId(provider);
        if (serverId != null && serverId.isEmpty()) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "serverId must be null or non-empty");
        }
        Objects.requireNonNull(kind, "kind must not be null");
        if (itemId == null || itemId.isEmpty()) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "itemId must not be empty");
        }
    }

    public static boolean isValidProviderIdFormat(String providerId) {
        if (providerId == null) {
            return false;
        }
        int len = providerId.length();
        if (len < 2 || len > 32) {
            return false;
        }
        char c0 = providerId.charAt(0);
        if (c0 < 'a' || c0 > 'z') {
            return false;
        }
        for (int i = 1; i < len; i++) {
            char c = providerId.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) {
                return false;
            }
        }
        return true;
    }

    public static void validateProviderId(String providerId) {
        if (!isValidProviderIdFormat(providerId)) {
            throw new MusicException(MusicErrorCode.INVALID_REF,
                "Invalid provider id (expected ^[a-z][a-z0-9-]{1,31}$): " + providerId);
        }
        if (RESERVED_PROVIDER_IDS.contains(providerId)) {
            throw new MusicException(MusicErrorCode.INVALID_REF,
                "Reserved provider id: " + providerId);
        }
    }
}
