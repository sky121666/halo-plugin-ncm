package cn.sky.music.core.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 个人资料库暂存列表分片（内部 Extension，严禁在 {@code role-templates.yaml} 直接暴露）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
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

    @Data
    public static class Entry {
        private String key;
        private long addedAt;
        private String originLabel;
        private UserLibraryData.TrackItem track;
    }

    @Data
    public static class Spec {
        private String ownerKey;
        private long revision;
        private long updatedAt;
        private List<Entry> entries = new ArrayList<>();
    }
}
