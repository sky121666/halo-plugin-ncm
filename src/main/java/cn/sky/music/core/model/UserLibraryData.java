package cn.sky.music.core.model;

import cn.sky.music.core.GenerationLabels;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;
import run.halo.app.extension.Metadata;

/**
 * 个人资料库分片 Extension 共用存储结构与命名/标签辅助方法。
 * <p>
 * 仅使用标准 Java / Lombok POJO 字段，确保在 Halo 2.27（Jackson 3）与单测替身（Jackson 2）下往返序列化一致。
 */
public final class UserLibraryData {

    private static final HexFormat HEX = HexFormat.of();

    private UserLibraryData() {
    }

    /** 与 {@code ClientConfigExtension} 一致的 24 位小写十六进制 SHA-256 归属哈希。 */
    public static String ownerHash(String ownerKey) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                .digest(ownerKey.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(d).substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 构造带代际隔离与 {@code owner-hash} 标签的标准 Metadata。 */
    public static Metadata buildMetadata(String name, String ownerHash, String purpose) {
        Metadata md = new Metadata();
        md.setName(name);
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME);
        labels.put(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1);
        labels.put(GenerationLabels.LABEL_OWNER_HASH, ownerHash);
        labels.put(GenerationLabels.LABEL_PURPOSE, purpose);
        md.setLabels(labels);
        return md;
    }

    /** 构造固定包含 {@code "0".."3"} 四个分片键的 revision 映射。 */
    public static Map<String, Long> emptyNotesRevisions() {
        Map<String, Long> map = new LinkedHashMap<>();
        map.put("0", 0L);
        map.put("1", 0L);
        map.put("2", 0L);
        map.put("3", 0L);
        return map;
    }

    @Data
    public static class ArtistRef {
        private String id;
        private String name;
    }

    @Data
    public static class AlbumRef {
        private String id;
        private String title;
    }

    @Data
    public static class TrackItem {
        private String key;
        private String encodedRef;
        private String provider;
        private String serverId;
        private String mediaId;
        private String title = "";
        private List<ArtistRef> artists = new ArrayList<>();
        private AlbumRef album;
        private long durationMs;
        private String coverUrl;
        private String coverRef;
        private Map<String, String> opaqueIds = new LinkedHashMap<>();
    }

    @Data
    public static class PlaylistOrigin {
        private String sourceId;
        private String collectionId;
        private String name;
        private String collectionType;
    }
}
