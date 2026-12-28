package cn.sky.music.core.model;

import java.util.Objects;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 个人资料库总清单头对象（内部 Extension，严禁在 {@code role-templates.yaml} 直接暴露）。
 */
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "MusicUserLibraryManifest",
    plural = "musicuserlibrarymanifests",
    singular = "musicuserlibrarymanifest"
)
public class UserLibraryManifest extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String extensionName(String ownerHash) {
        return "music-v1-lib-head-" + ownerHash;
    }

    public static UserLibraryManifest create(String ownerKey, String ownerHash) {
        UserLibraryManifest ext = new UserLibraryManifest();
        ext.setMetadata(UserLibraryData.buildMetadata(
            extensionName(ownerHash), ownerHash, "library-manifest"));
        Spec s = new Spec();
        s.setOwnerKey(ownerKey);
        s.setSchemaVersion(1);
        s.setRevision(0L);
        s.setNotesRevisions(UserLibraryData.emptyNotesRevisions());
        ext.setSpec(s);
        return ext;
    }

    public static class PlaylistHeader {
        private String id;
        private String name = "";
        private boolean favorite;
        private double rank = 1024;
        private int trackCount;
        private long revision;
        private long createdAt;
        private long updatedAt;
        private String coverUrl;
        private UserLibraryData.PlaylistOrigin origin;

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

        public boolean isFavorite() {
            return this.favorite;
        }

        public void setFavorite(boolean favorite) {
            this.favorite = favorite;
        }

        public double getRank() {
            return this.rank;
        }

        public void setRank(double rank) {
            this.rank = rank;
        }

        public int getTrackCount() {
            return this.trackCount;
        }

        public void setTrackCount(int trackCount) {
            this.trackCount = trackCount;
        }

        public long getRevision() {
            return this.revision;
        }

        public void setRevision(long revision) {
            this.revision = revision;
        }

        public long getCreatedAt() {
            return this.createdAt;
        }

        public void setCreatedAt(long createdAt) {
            this.createdAt = createdAt;
        }

        public long getUpdatedAt() {
            return this.updatedAt;
        }

        public void setUpdatedAt(long updatedAt) {
            this.updatedAt = updatedAt;
        }

        public String getCoverUrl() {
            return this.coverUrl;
        }

        public void setCoverUrl(String coverUrl) {
            this.coverUrl = coverUrl;
        }

        public UserLibraryData.PlaylistOrigin getOrigin() {
            return this.origin;
        }

        public void setOrigin(UserLibraryData.PlaylistOrigin origin) {
            this.origin = origin;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PlaylistHeader that)) return false;
            return Objects.equals(this.id, that.id)
                && Objects.equals(this.name, that.name)
                && this.favorite == that.favorite
                && Double.compare(this.rank, that.rank) == 0
                && this.trackCount == that.trackCount
                && this.revision == that.revision
                && this.createdAt == that.createdAt
                && this.updatedAt == that.updatedAt
                && Objects.equals(this.coverUrl, that.coverUrl)
                && Objects.equals(this.origin, that.origin);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.id, this.name, this.favorite, this.rank, this.trackCount, this.revision, this.createdAt, this.updatedAt, this.coverUrl, this.origin);
        }

        @Override
        public String toString() {
            return "PlaylistHeader(" + "id=" + this.id + ", name=" + this.name + ", favorite=" + this.favorite + ", rank=" + this.rank + ", trackCount=" + this.trackCount + ", revision=" + this.revision + ", createdAt=" + this.createdAt + ", updatedAt=" + this.updatedAt + ", coverUrl=" + this.coverUrl + ", origin=" + this.origin + ")";
        }
    }

    public static class TagDef {
        private String key;
        private String name = "";
        private int order;
        private long createdAt;

        public String getKey() {
            return this.key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public String getName() {
            return this.name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public int getOrder() {
            return this.order;
        }

        public void setOrder(int order) {
            this.order = order;
        }

        public long getCreatedAt() {
            return this.createdAt;
        }

        public void setCreatedAt(long createdAt) {
            this.createdAt = createdAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TagDef that)) return false;
            return Objects.equals(this.key, that.key)
                && Objects.equals(this.name, that.name)
                && this.order == that.order
                && this.createdAt == that.createdAt;
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.key, this.name, this.order, this.createdAt);
        }

        @Override
        public String toString() {
            return "TagDef(" + "key=" + this.key + ", name=" + this.name + ", order=" + this.order + ", createdAt=" + this.createdAt + ")";
        }
    }

    public static class Spec {
        private String ownerKey;
        private int schemaVersion = 1;
        private long revision;
        /** 本人已清空云端资料，须按当前清单修订显式恢复才能再次写入。 */
        private boolean cleared;
        /** 单调递增，跨清空和恢复保留。旧客户端在第 0 代可继续写入。 */
        private long generation;
        /** 已接受清空，清理过程失败可按同一版本重试。 */
        private boolean clearing;
        /** 删除后新建同 ID 分片的修订必须高于已删除版本。 */
        private long revisionFloor;
        /** 已提交分片指针。旧版按约定名称定位，在首次写入时建立索引。 */
        private Map<String, String> shardRefs;

        private Long updatedAt;
        private List<PlaylistHeader> playlists = new ArrayList<>();
        private List<TagDef> tags = new ArrayList<>();
        private long scratchpadRevision;
        private Map<String, Long> notesRevisions = UserLibraryData.emptyNotesRevisions();
        /** 各独立分片（pl:{id} / scratchpad / notes:{0..3}）最近一次保存的 UTF-8 JSON 字节数。 */
        private Map<String, Long> shardBytes = new LinkedHashMap<>();
        private long usedBytes;

        public String getOwnerKey() {
            return this.ownerKey;
        }

        public void setOwnerKey(String ownerKey) {
            this.ownerKey = ownerKey;
        }

        public int getSchemaVersion() {
            return this.schemaVersion;
        }

        public void setSchemaVersion(int schemaVersion) {
            this.schemaVersion = schemaVersion;
        }

        public long getRevision() {
            return this.revision;
        }

        public void setRevision(long revision) {
            this.revision = revision;
        }

        public boolean isCleared() {
            return this.cleared;
        }

        public void setCleared(boolean cleared) {
            this.cleared = cleared;
        }

        public long getGeneration() {
            return this.generation;
        }

        public void setGeneration(long generation) {
            this.generation = generation;
        }

        public boolean isClearing() {
            return this.clearing;
        }

        public void setClearing(boolean clearing) {
            this.clearing = clearing;
        }

        public long getRevisionFloor() {
            return this.revisionFloor;
        }

        public void setRevisionFloor(long revisionFloor) {
            this.revisionFloor = revisionFloor;
        }

        public Map<String, String> getShardRefs() {
            return this.shardRefs;
        }

        public void setShardRefs(Map<String, String> shardRefs) {
            this.shardRefs = shardRefs;
        }

        public Long getUpdatedAt() {
            return this.updatedAt;
        }

        public void setUpdatedAt(Long updatedAt) {
            this.updatedAt = updatedAt;
        }

        public List<PlaylistHeader> getPlaylists() {
            return this.playlists;
        }

        public void setPlaylists(List<PlaylistHeader> playlists) {
            this.playlists = playlists;
        }

        public List<TagDef> getTags() {
            return this.tags;
        }

        public void setTags(List<TagDef> tags) {
            this.tags = tags;
        }

        public long getScratchpadRevision() {
            return this.scratchpadRevision;
        }

        public void setScratchpadRevision(long scratchpadRevision) {
            this.scratchpadRevision = scratchpadRevision;
        }

        public Map<String, Long> getNotesRevisions() {
            return this.notesRevisions;
        }

        public void setNotesRevisions(Map<String, Long> notesRevisions) {
            this.notesRevisions = notesRevisions;
        }

        public Map<String, Long> getShardBytes() {
            return this.shardBytes;
        }

        public void setShardBytes(Map<String, Long> shardBytes) {
            this.shardBytes = shardBytes;
        }

        public long getUsedBytes() {
            return this.usedBytes;
        }

        public void setUsedBytes(long usedBytes) {
            this.usedBytes = usedBytes;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec that)) return false;
            return Objects.equals(this.ownerKey, that.ownerKey)
                && this.schemaVersion == that.schemaVersion
                && this.revision == that.revision
                && this.cleared == that.cleared
                && this.generation == that.generation
                && this.clearing == that.clearing
                && this.revisionFloor == that.revisionFloor
                && Objects.equals(this.shardRefs, that.shardRefs)
                && Objects.equals(this.updatedAt, that.updatedAt)
                && Objects.equals(this.playlists, that.playlists)
                && Objects.equals(this.tags, that.tags)
                && this.scratchpadRevision == that.scratchpadRevision
                && Objects.equals(this.notesRevisions, that.notesRevisions)
                && Objects.equals(this.shardBytes, that.shardBytes)
                && this.usedBytes == that.usedBytes;
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.ownerKey, this.schemaVersion, this.revision, this.cleared, this.generation, this.clearing, this.revisionFloor, this.shardRefs, this.updatedAt, this.playlists, this.tags, this.scratchpadRevision, this.notesRevisions, this.shardBytes, this.usedBytes);
        }

        @Override
        public String toString() {
            return "Spec(" + "ownerKey=" + this.ownerKey + ", schemaVersion=" + this.schemaVersion + ", revision=" + this.revision + ", cleared=" + this.cleared + ", generation=" + this.generation + ", clearing=" + this.clearing + ", revisionFloor=" + this.revisionFloor + ", shardRefs=" + this.shardRefs + ", updatedAt=" + this.updatedAt + ", playlists=" + this.playlists + ", tags=" + this.tags + ", scratchpadRevision=" + this.scratchpadRevision + ", notesRevisions=" + this.notesRevisions + ", shardBytes=" + this.shardBytes + ", usedBytes=" + this.usedBytes + ")";
        }
    }

    public Spec getSpec() {
        return this.spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof UserLibraryManifest that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "UserLibraryManifest(" + "spec=" + this.spec + ")";
    }
}
