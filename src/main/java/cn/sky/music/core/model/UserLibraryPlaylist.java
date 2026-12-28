package cn.sky.music.core.model;

import java.util.Objects;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 个人资料库单个歌单分片（内部 Extension，严禁在 {@code role-templates.yaml} 直接暴露）。
 */
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "MusicUserPlaylist",
    plural = "musicuserplaylists",
    singular = "musicuserplaylist"
)
public class UserLibraryPlaylist extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String extensionName(String ownerHash, String playlistId) {
        return "music-v1-lib-pl-" + ownerHash + "-" + playlistId;
    }

    public static UserLibraryPlaylist create(String ownerKey, String ownerHash, String playlistId) {
        UserLibraryPlaylist ext = new UserLibraryPlaylist();
        ext.setMetadata(UserLibraryData.buildMetadata(
            extensionName(ownerHash, playlistId), ownerHash, "library-playlist"));
        Spec s = new Spec();
        s.setOwnerKey(ownerKey);
        s.setId(playlistId);
        s.setFavorite("favorites".equals(playlistId));
        ext.setSpec(s);
        return ext;
    }

    public static class Entry {
        private String key;
        private double pos;
        private long addedAt;
        private boolean fromOrigin;
        private UserLibraryData.TrackItem track;

        public String getKey() {
            return this.key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public double getPos() {
            return this.pos;
        }

        public void setPos(double pos) {
            this.pos = pos;
        }

        public long getAddedAt() {
            return this.addedAt;
        }

        public void setAddedAt(long addedAt) {
            this.addedAt = addedAt;
        }

        public boolean isFromOrigin() {
            return this.fromOrigin;
        }

        public void setFromOrigin(boolean fromOrigin) {
            this.fromOrigin = fromOrigin;
        }

        public UserLibraryData.TrackItem getTrack() {
            return this.track;
        }

        public void setTrack(UserLibraryData.TrackItem track) {
            this.track = track;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Entry that)) return false;
            return Objects.equals(this.key, that.key)
                && Double.compare(this.pos, that.pos) == 0
                && this.addedAt == that.addedAt
                && this.fromOrigin == that.fromOrigin
                && Objects.equals(this.track, that.track);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.key, this.pos, this.addedAt, this.fromOrigin, this.track);
        }

        @Override
        public String toString() {
            return "Entry(" + "key=" + this.key + ", pos=" + this.pos + ", addedAt=" + this.addedAt + ", fromOrigin=" + this.fromOrigin + ", track=" + this.track + ")";
        }
    }

    public static class Spec {
        private String ownerKey;
        private String id;
        private long revision;
        private String name = "";
        private boolean favorite;
        private double rank = 1024;
        private long updatedAt;
        private UserLibraryData.PlaylistOrigin origin;
        private List<Entry> entries = new ArrayList<>();

        public String getOwnerKey() {
            return this.ownerKey;
        }

        public void setOwnerKey(String ownerKey) {
            this.ownerKey = ownerKey;
        }

        public String getId() {
            return this.id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public long getRevision() {
            return this.revision;
        }

        public void setRevision(long revision) {
            this.revision = revision;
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

        public long getUpdatedAt() {
            return this.updatedAt;
        }

        public void setUpdatedAt(long updatedAt) {
            this.updatedAt = updatedAt;
        }

        public UserLibraryData.PlaylistOrigin getOrigin() {
            return this.origin;
        }

        public void setOrigin(UserLibraryData.PlaylistOrigin origin) {
            this.origin = origin;
        }

        public List<Entry> getEntries() {
            return this.entries;
        }

        public void setEntries(List<Entry> entries) {
            this.entries = entries;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec that)) return false;
            return Objects.equals(this.ownerKey, that.ownerKey)
                && Objects.equals(this.id, that.id)
                && this.revision == that.revision
                && Objects.equals(this.name, that.name)
                && this.favorite == that.favorite
                && Double.compare(this.rank, that.rank) == 0
                && this.updatedAt == that.updatedAt
                && Objects.equals(this.origin, that.origin)
                && Objects.equals(this.entries, that.entries);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.ownerKey, this.id, this.revision, this.name, this.favorite, this.rank, this.updatedAt, this.origin, this.entries);
        }

        @Override
        public String toString() {
            return "Spec(" + "ownerKey=" + this.ownerKey + ", id=" + this.id + ", revision=" + this.revision + ", name=" + this.name + ", favorite=" + this.favorite + ", rank=" + this.rank + ", updatedAt=" + this.updatedAt + ", origin=" + this.origin + ", entries=" + this.entries + ")";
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
        if (!(o instanceof UserLibraryPlaylist that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "UserLibraryPlaylist(" + "spec=" + this.spec + ")";
    }
}
