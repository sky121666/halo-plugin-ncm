package cn.sky.music.core.model;

import java.util.Objects;
import cn.sky.music.core.GenerationLabels;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;

/**
 * 站长精选歌单（{@code music.5ee.net/v1alpha1 · FeaturedPlaylist}）。
 * <p>
 * 列表可混排多家公开源或已启用 Showcase 的只读展示源，但<b>单个歌单内部仅属同一 (provider, serverId)</b>。
 */
@GVK(
    group = "music.5ee.net",
    version = "v1alpha1",
    kind = "FeaturedPlaylist",
    plural = "featuredplaylists",
    singular = "featuredplaylist"
)
public class FeaturedPlaylist extends AbstractExtension {

    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private Spec spec = new Spec();

    public static String extensionName(String id) {
        return "music-v1-feat-" + id;
    }

    public static FeaturedPlaylist create(String id, Spec spec) {
        FeaturedPlaylist fp = new FeaturedPlaylist();
        Metadata md = new Metadata();
        md.setName(extensionName(id));
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(GenerationLabels.LABEL_PLUGIN, GenerationLabels.PLUGIN_NAME);
        labels.put(GenerationLabels.LABEL_GENERATION, GenerationLabels.GENERATION_V1);
        labels.put(GenerationLabels.LABEL_PROVIDER, spec.getProviderId());
        labels.put(GenerationLabels.LABEL_PURPOSE, "featured-playlist");
        md.setLabels(labels);
        fp.setMetadata(md);
        spec.setId(id);
        fp.setSpec(spec);
        return fp;
    }

    public static class PreflightSummary {
        private String playlistRevision;
        private int totalTracks;
        private int fullCount;
        private int trialCount;
        private int unavailableCount;
        private int pendingCount;
        private Instant verifiedAt;

        public String getPlaylistRevision() {
            return this.playlistRevision;
        }

        public void setPlaylistRevision(String playlistRevision) {
            this.playlistRevision = playlistRevision;
        }

        public int getTotalTracks() {
            return this.totalTracks;
        }

        public void setTotalTracks(int totalTracks) {
            this.totalTracks = totalTracks;
        }

        public int getFullCount() {
            return this.fullCount;
        }

        public void setFullCount(int fullCount) {
            this.fullCount = fullCount;
        }

        public int getTrialCount() {
            return this.trialCount;
        }

        public void setTrialCount(int trialCount) {
            this.trialCount = trialCount;
        }

        public int getUnavailableCount() {
            return this.unavailableCount;
        }

        public void setUnavailableCount(int unavailableCount) {
            this.unavailableCount = unavailableCount;
        }

        public int getPendingCount() {
            return this.pendingCount;
        }

        public void setPendingCount(int pendingCount) {
            this.pendingCount = pendingCount;
        }

        public Instant getVerifiedAt() {
            return this.verifiedAt;
        }

        public void setVerifiedAt(Instant verifiedAt) {
            this.verifiedAt = verifiedAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PreflightSummary that)) return false;
            return Objects.equals(this.playlistRevision, that.playlistRevision)
                && this.totalTracks == that.totalTracks
                && this.fullCount == that.fullCount
                && this.trialCount == that.trialCount
                && this.unavailableCount == that.unavailableCount
                && this.pendingCount == that.pendingCount
                && Objects.equals(this.verifiedAt, that.verifiedAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.playlistRevision, this.totalTracks, this.fullCount, this.trialCount, this.unavailableCount, this.pendingCount, this.verifiedAt);
        }

        @Override
        public String toString() {
            return "PreflightSummary(" + "playlistRevision=" + this.playlistRevision + ", totalTracks=" + this.totalTracks + ", fullCount=" + this.fullCount + ", trialCount=" + this.trialCount + ", unavailableCount=" + this.unavailableCount + ", pendingCount=" + this.pendingCount + ", verifiedAt=" + this.verifiedAt + ")";
        }
    }

    public static class Spec {
        private String id;
        private String providerId;
        private String serverId;
        private String playlistId;
        private String encodedRef;
        private String title;
        private String description;
        private String coverUrl;
        private String coverRef;
        private String creatorName;
        private int trackCount;
        private int sortOrder;
        private boolean published = true;
        private boolean guestDefaultPlayer;
        private boolean usesShowcase;
        private String revision;
        private PreflightSummary preflight;
        private Instant updatedAt;

        public String getId() {
            return this.id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getProviderId() {
            return this.providerId;
        }

        public void setProviderId(String providerId) {
            this.providerId = providerId;
        }

        public String getServerId() {
            return this.serverId;
        }

        public void setServerId(String serverId) {
            this.serverId = serverId;
        }

        public String getPlaylistId() {
            return this.playlistId;
        }

        public void setPlaylistId(String playlistId) {
            this.playlistId = playlistId;
        }

        public String getEncodedRef() {
            return this.encodedRef;
        }

        public void setEncodedRef(String encodedRef) {
            this.encodedRef = encodedRef;
        }

        public String getTitle() {
            return this.title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String getDescription() {
            return this.description;
        }

        public void setDescription(String description) {
            this.description = description;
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

        public String getCreatorName() {
            return this.creatorName;
        }

        public void setCreatorName(String creatorName) {
            this.creatorName = creatorName;
        }

        public int getTrackCount() {
            return this.trackCount;
        }

        public void setTrackCount(int trackCount) {
            this.trackCount = trackCount;
        }

        public int getSortOrder() {
            return this.sortOrder;
        }

        public void setSortOrder(int sortOrder) {
            this.sortOrder = sortOrder;
        }

        public boolean isPublished() {
            return this.published;
        }

        public void setPublished(boolean published) {
            this.published = published;
        }

        public boolean isGuestDefaultPlayer() {
            return this.guestDefaultPlayer;
        }

        public void setGuestDefaultPlayer(boolean guestDefaultPlayer) {
            this.guestDefaultPlayer = guestDefaultPlayer;
        }

        public boolean isUsesShowcase() {
            return this.usesShowcase;
        }

        public void setUsesShowcase(boolean usesShowcase) {
            this.usesShowcase = usesShowcase;
        }

        public String getRevision() {
            return this.revision;
        }

        public void setRevision(String revision) {
            this.revision = revision;
        }

        public PreflightSummary getPreflight() {
            return this.preflight;
        }

        public void setPreflight(PreflightSummary preflight) {
            this.preflight = preflight;
        }

        public Instant getUpdatedAt() {
            return this.updatedAt;
        }

        public void setUpdatedAt(Instant updatedAt) {
            this.updatedAt = updatedAt;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Spec that)) return false;
            return Objects.equals(this.id, that.id)
                && Objects.equals(this.providerId, that.providerId)
                && Objects.equals(this.serverId, that.serverId)
                && Objects.equals(this.playlistId, that.playlistId)
                && Objects.equals(this.encodedRef, that.encodedRef)
                && Objects.equals(this.title, that.title)
                && Objects.equals(this.description, that.description)
                && Objects.equals(this.coverUrl, that.coverUrl)
                && Objects.equals(this.coverRef, that.coverRef)
                && Objects.equals(this.creatorName, that.creatorName)
                && this.trackCount == that.trackCount
                && this.sortOrder == that.sortOrder
                && this.published == that.published
                && this.guestDefaultPlayer == that.guestDefaultPlayer
                && this.usesShowcase == that.usesShowcase
                && Objects.equals(this.revision, that.revision)
                && Objects.equals(this.preflight, that.preflight)
                && Objects.equals(this.updatedAt, that.updatedAt);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.id, this.providerId, this.serverId, this.playlistId, this.encodedRef, this.title, this.description, this.coverUrl, this.coverRef, this.creatorName, this.trackCount, this.sortOrder, this.published, this.guestDefaultPlayer, this.usesShowcase, this.revision, this.preflight, this.updatedAt);
        }

        @Override
        public String toString() {
            return "Spec(" + "id=" + this.id + ", providerId=" + this.providerId + ", serverId=" + this.serverId + ", playlistId=" + this.playlistId + ", encodedRef=" + this.encodedRef + ", title=" + this.title + ", description=" + this.description + ", coverUrl=" + this.coverUrl + ", coverRef=" + this.coverRef + ", creatorName=" + this.creatorName + ", trackCount=" + this.trackCount + ", sortOrder=" + this.sortOrder + ", published=" + this.published + ", guestDefaultPlayer=" + this.guestDefaultPlayer + ", usesShowcase=" + this.usesShowcase + ", revision=" + this.revision + ", preflight=" + this.preflight + ", updatedAt=" + this.updatedAt + ")";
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
        if (!(o instanceof FeaturedPlaylist that)) return false;
        if (!super.equals(o)) return false;
        return Objects.equals(this.spec, that.spec);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), this.spec);
    }

    @Override
    public String toString() {
        return "FeaturedPlaylist(" + "spec=" + this.spec + ")";
    }
}
