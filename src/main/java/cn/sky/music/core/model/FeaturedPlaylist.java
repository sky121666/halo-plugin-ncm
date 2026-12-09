package cn.sky.music.core.model;

import cn.sky.music.core.GenerationLabels;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.Metadata;

/**
 * 站长精选歌单（{@code music.5ee.net/v1alpha1 · FeaturedPlaylist}）。
 * <p>
 * 列表可混排多家公开源或已启用 Showcase 的只读展示源，但<b>单个歌单内部仅属同一 (provider, serverId)</b>。
 */
@Data
@EqualsAndHashCode(callSuper = true)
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

    @Data
    public static class PreflightSummary {
        private String playlistRevision;
        private int totalTracks;
        private int fullCount;
        private int trialCount;
        private int unavailableCount;
        private int pendingCount;
        private Instant verifiedAt;
    }

    @Data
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
    }
}
