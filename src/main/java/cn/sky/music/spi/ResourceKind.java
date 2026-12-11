package cn.sky.music.spi;

/**
 * 资源类别；编码进 {@link ResourceRef} 二进制格式以隔离同库同 ID 的不同实体。
 */
public enum ResourceKind {
    TRACK((byte) 1, "track"),
    ALBUM((byte) 2, "album"),
    ARTIST((byte) 3, "artist"),
    PLAYLIST((byte) 4, "playlist"),
    COVER((byte) 5, "cover"),
    LYRIC((byte) 6, "lyric"),
    MEDIA((byte) 7, "media"),
    CLOUD_TRACK((byte) 8, "cloud-track");

    private final byte code;
    private final String slug;

    ResourceKind(byte code, String slug) {
        this.code = code;
        this.slug = slug;
    }

    public byte code() {
        return code;
    }

    public String slug() {
        return slug;
    }

    public static ResourceKind fromCode(byte code) {
        for (ResourceKind k : values()) {
            if (k.code == code) {
                return k;
            }
        }
        throw new MusicException(MusicErrorCode.INVALID_REF, "Unknown resource kind code: " + code);
    }

    public static ResourceKind fromSlug(String slug) {
        if (slug != null) {
            for (ResourceKind k : values()) {
                if (k.slug.equals(slug)) {
                    return k;
                }
            }
        }
        throw new MusicException(MusicErrorCode.INVALID_REF, "Unknown resource kind: " + slug);
    }
}
