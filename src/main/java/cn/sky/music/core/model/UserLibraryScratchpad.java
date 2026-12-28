package cn.sky.music.core.model;

import java.util.Objects;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 个人资料库暂存列表分片（内部 Extension，严禁在 {@code role-templates.yaml} 直接暴露）。
 */
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "MusicUserScratchpad",
    plural = "musicuserscratchpads",
    singular = "musicuserscratchpad"
)
public class UserLibraryScratchpad extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String extensionName(String ownerHash) {
        return "music-v1-lib-pad-" + ownerHash;
    }

    public static UserLibraryScratchpad create(String ownerKey, String ownerHash) {
        UserLibraryScratchpad ext = new UserLibraryScratchpad();
        ext.setMetadata(UserLibraryData.buildMetadata(
            extensionName(ownerHash), ownerHash, "library-scratchpad"));
        Spec s = new Spec();
        s.setOwnerKey(ownerKey);
        ext.setSpec(s);
        return ext;
    }

    public static class Entry {
        private String key;
        private long addedAt;
        private String originLabel;
        private UserLibraryData.TrackItem track;

        public String getKey() {
            return this.key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public long getAddedAt() {
            return this.addedAt;
        }

        public void setAddedAt(long addedAt) {
            this.addedAt = addedAt;
        }

        public String getOriginLabel() {
            return this.originLabel;
        }

        public void setOriginLabel(String originLabel) {
            this.originLabel = originLabel;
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
                && this.addedAt == that.addedAt
                && Objects.equals(this.originLabel, that.originLabel)
                && Objects.equals(this.track, that.track);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.key, this.addedAt, this.originLabel, this.track);
        }

        @Override
        public String toString() {
            return "Entry(" + "key=" + this.key + ", addedAt=" + this.addedAt + ", originLabel=" + this.originLabel + ", track=" + this.track + ")";
        }
    }

    public static class Spec {
        private String ownerKey;
        private long revision;
        private long updatedAt;
        private List<Entry> entries = new ArrayList<>();

        public String getOwnerKey() {
            return this.ownerKey;
        }

        public void setOwnerKey(String ownerKey) {
            this.ownerKey = ownerKey;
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
                && this.revision == that.revision
                && this.updatedAt == that.updatedAt
                && Objects.equals(this.entries, that.entries);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.ownerKey, this.revision, this.updatedAt, this.entries);
        }

        @Override
        public String toString() {
            return "Spec(" + "ownerKey=" + this.ownerKey + ", revision=" + this.revision + ", updatedAt=" + this.updatedAt + ", entries=" + this.entries + ")";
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
        if (!(o instanceof UserLibraryScratchpad that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "UserLibraryScratchpad(" + "spec=" + this.spec + ")";
    }
}
