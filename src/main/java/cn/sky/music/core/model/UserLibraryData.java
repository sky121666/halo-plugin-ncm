package cn.sky.music.core.model;

import java.util.Objects;
import cn.sky.music.core.GenerationLabels;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import run.halo.app.extension.Metadata;

/**
 * 个人资料库分片 Extension 共用存储结构与命名/标签辅助方法。
 * <p>
 * 仅使用标准 Java POJO 字段，确保在 Halo 2.28（Jackson 3）与单测替身（Jackson 2）下往返序列化一致。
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

    public static class ArtistRef {
        private String id;
        private String name;

        public String getId() {
            return this.id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return this.name;
        }

        public void setName(String name) {
            this.name = name;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ArtistRef that)) return false;
            return Objects.equals(this.id, that.id)
                && Objects.equals(this.name, that.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.id, this.name);
        }

        @Override
        public String toString() {
            return "ArtistRef(" + "id=" + this.id + ", name=" + this.name + ")";
        }
    }

    public static class AlbumRef {
        private String id;
        private String title;

        public String getId() {
            return this.id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getTitle() {
            return this.title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof AlbumRef that)) return false;
            return Objects.equals(this.id, that.id)
                && Objects.equals(this.title, that.title);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.id, this.title);
        }

        @Override
        public String toString() {
            return "AlbumRef(" + "id=" + this.id + ", title=" + this.title + ")";
        }
    }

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

        public String getKey() {
            return this.key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public String getEncodedRef() {
            return this.encodedRef;
        }

        public void setEncodedRef(String encodedRef) {
            this.encodedRef = encodedRef;
        }

        public String getProvider() {
            return this.provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getServerId() {
            return this.serverId;
        }

        public void setServerId(String serverId) {
            this.serverId = serverId;
        }

        public String getMediaId() {
            return this.mediaId;
        }

        public void setMediaId(String mediaId) {
            this.mediaId = mediaId;
        }

        public String getTitle() {
            return this.title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public List<ArtistRef> getArtists() {
            return this.artists;
        }

        public void setArtists(List<ArtistRef> artists) {
            this.artists = artists;
        }

        public AlbumRef getAlbum() {
            return this.album;
        }

        public void setAlbum(AlbumRef album) {
            this.album = album;
        }

        public long getDurationMs() {
            return this.durationMs;
        }

        public void setDurationMs(long durationMs) {
            this.durationMs = durationMs;
        }

        public String getCoverUrl() {
            return this.coverUrl;
        }

        public void setCoverUrl(String coverUrl) {
            this.coverUrl = coverUrl;
        }

        public String getCoverRef() {
            return this.coverRef;
        }

        public void setCoverRef(String coverRef) {
            this.coverRef = coverRef;
        }

        public Map<String, String> getOpaqueIds() {
            return this.opaqueIds;
        }

        public void setOpaqueIds(Map<String, String> opaqueIds) {
            this.opaqueIds = opaqueIds;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TrackItem that)) return false;
            return Objects.equals(this.key, that.key)
                && Objects.equals(this.encodedRef, that.encodedRef)
                && Objects.equals(this.provider, that.provider)
                && Objects.equals(this.serverId, that.serverId)
                && Objects.equals(this.mediaId, that.mediaId)
                && Objects.equals(this.title, that.title)
                && Objects.equals(this.artists, that.artists)
                && Objects.equals(this.album, that.album)
                && this.durationMs == that.durationMs
                && Objects.equals(this.coverUrl, that.coverUrl)
                && Objects.equals(this.coverRef, that.coverRef)
                && Objects.equals(this.opaqueIds, that.opaqueIds);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.key, this.encodedRef, this.provider, this.serverId, this.mediaId, this.title, this.artists, this.album, this.durationMs, this.coverUrl, this.coverRef, this.opaqueIds);
        }

        @Override
        public String toString() {
            return "TrackItem(" + "key=" + this.key + ", encodedRef=" + this.encodedRef + ", provider=" + this.provider + ", serverId=" + this.serverId + ", mediaId=" + this.mediaId + ", title=" + this.title + ", artists=" + this.artists + ", album=" + this.album + ", durationMs=" + this.durationMs + ", coverUrl=" + this.coverUrl + ", coverRef=" + this.coverRef + ", opaqueIds=" + this.opaqueIds + ")";
        }
    }

    public static class PlaylistOrigin {
        private String sourceId;
        private String collectionId;
        private String name;
        private String collectionType;

        public String getSourceId() {
            return this.sourceId;
        }

        public void setSourceId(String sourceId) {
            this.sourceId = sourceId;
        }

        public String getCollectionId() {
            return this.collectionId;
        }

        public void setCollectionId(String collectionId) {
            this.collectionId = collectionId;
        }

        public String getName() {
            return this.name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getCollectionType() {
            return this.collectionType;
        }

        public void setCollectionType(String collectionType) {
            this.collectionType = collectionType;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PlaylistOrigin that)) return false;
            return Objects.equals(this.sourceId, that.sourceId)
                && Objects.equals(this.collectionId, that.collectionId)
                && Objects.equals(this.name, that.name)
                && Objects.equals(this.collectionType, that.collectionType);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.sourceId, this.collectionId, this.name, this.collectionType);
        }

        @Override
        public String toString() {
            return "PlaylistOrigin(" + "sourceId=" + this.sourceId + ", collectionId=" + this.collectionId + ", name=" + this.name + ", collectionType=" + this.collectionType + ")";
        }
    }
}
