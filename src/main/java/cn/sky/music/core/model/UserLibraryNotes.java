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
 * 个人资料库歌曲笔记分片（0..3，按 key 的 32 位 FNV-1a {@code & 3} 分片；内部 Extension，严禁暴露给 RBAC）。
 */
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "MusicUserSongNotes",
    plural = "musicusersongnotes",
    singular = "musicusersongnote"
)
public class UserLibraryNotes extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String extensionName(String ownerHash, int shard) {
        return "music-v1-lib-notes-" + ownerHash + "-" + shard;
    }

    public static UserLibraryNotes create(String ownerKey, String ownerHash, int shard) {
        UserLibraryNotes ext = new UserLibraryNotes();
        ext.setMetadata(UserLibraryData.buildMetadata(
            extensionName(ownerHash, shard), ownerHash, "library-notes"));
        Spec s = new Spec();
        s.setOwnerKey(ownerKey);
        s.setShard(shard);
        ext.setSpec(s);
        return ext;
    }

    public static class Comment {
        private String id;
        private String text = "";
        private Double at;
        private long createdAt;
        private Long editedAt;

        public String getId() {
            return this.id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getText() {
            return this.text;
        }

        public void setText(String text) {
            this.text = text;
        }

        public Double getAt() {
            return this.at;
        }

        public void setAt(Double at) {
            this.at = at;
        }

        public long getCreatedAt() {
            return this.createdAt;
        }

        public void setCreatedAt(long createdAt) {
            this.createdAt = createdAt;
        }

        public Long getEditedAt() {
            return this.editedAt;
        }

        public void setEditedAt(Long editedAt) {
            this.editedAt = editedAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Comment that)) return false;
            return Objects.equals(this.id, that.id)
                && Objects.equals(this.text, that.text)
                && Objects.equals(this.at, that.at)
                && this.createdAt == that.createdAt
                && Objects.equals(this.editedAt, that.editedAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.id, this.text, this.at, this.createdAt, this.editedAt);
        }

        @Override
        public String toString() {
            return "Comment(" + "id=" + this.id + ", text=" + this.text + ", at=" + this.at + ", createdAt=" + this.createdAt + ", editedAt=" + this.editedAt + ")";
        }
    }

    public static class SongNote {
        private String key;
        private List<String> tags = new ArrayList<>();
        private Map<String, Long> tagAddedAt = new LinkedHashMap<>();
        private long updatedAt;
        private UserLibraryData.TrackItem track;
        private List<Comment> comments = new ArrayList<>();

        public String getKey() {
            return this.key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public List<String> getTags() {
            return this.tags;
        }

        public void setTags(List<String> tags) {
            this.tags = tags;
        }

        public Map<String, Long> getTagAddedAt() {
            return this.tagAddedAt;
        }

        public void setTagAddedAt(Map<String, Long> tagAddedAt) {
            this.tagAddedAt = tagAddedAt;
        }

        public long getUpdatedAt() {
            return this.updatedAt;
        }

        public void setUpdatedAt(long updatedAt) {
            this.updatedAt = updatedAt;
        }

        public UserLibraryData.TrackItem getTrack() {
            return this.track;
        }

        public void setTrack(UserLibraryData.TrackItem track) {
            this.track = track;
        }

        public List<Comment> getComments() {
            return this.comments;
        }

        public void setComments(List<Comment> comments) {
            this.comments = comments;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SongNote that)) return false;
            return Objects.equals(this.key, that.key)
                && Objects.equals(this.tags, that.tags)
                && Objects.equals(this.tagAddedAt, that.tagAddedAt)
                && this.updatedAt == that.updatedAt
                && Objects.equals(this.track, that.track)
                && Objects.equals(this.comments, that.comments);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.key, this.tags, this.tagAddedAt, this.updatedAt, this.track, this.comments);
        }

        @Override
        public String toString() {
            return "SongNote(" + "key=" + this.key + ", tags=" + this.tags + ", tagAddedAt=" + this.tagAddedAt + ", updatedAt=" + this.updatedAt + ", track=" + this.track + ", comments=" + this.comments + ")";
        }
    }

    public static class Spec {
        private String ownerKey;
        private int shard;
        private long revision;
        private long updatedAt;
        private List<SongNote> songs = new ArrayList<>();

        public String getOwnerKey() {
            return this.ownerKey;
        }

        public void setOwnerKey(String ownerKey) {
            this.ownerKey = ownerKey;
        }

        public int getShard() {
            return this.shard;
        }

        public void setShard(int shard) {
            this.shard = shard;
        }

        public long getRevision() {
            return this.revision;
        }

        public void setRevision(long revision) {
            this.revision = revision;
        }

        public long getUpdatedAt() {
            return this.updatedAt;
        }

        public void setUpdatedAt(long updatedAt) {
            this.updatedAt = updatedAt;
        }

        public List<SongNote> getSongs() {
            return this.songs;
        }

        public void setSongs(List<SongNote> songs) {
            this.songs = songs;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec that)) return false;
            return Objects.equals(this.ownerKey, that.ownerKey)
                && this.shard == that.shard
                && this.revision == that.revision
                && this.updatedAt == that.updatedAt
                && Objects.equals(this.songs, that.songs);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.ownerKey, this.shard, this.revision, this.updatedAt, this.songs);
        }

        @Override
        public String toString() {
            return "Spec(" + "ownerKey=" + this.ownerKey + ", shard=" + this.shard + ", revision=" + this.revision + ", updatedAt=" + this.updatedAt + ", songs=" + this.songs + ")";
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
        if (!(o instanceof UserLibraryNotes that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "UserLibraryNotes(" + "spec=" + this.spec + ")";
    }
}
