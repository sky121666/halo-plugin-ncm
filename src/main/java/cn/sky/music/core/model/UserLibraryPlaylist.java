package cn.sky.music.core.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 个人资料库单个歌单分片（内部 Extension，严禁在 {@code role-templates.yaml} 直接暴露）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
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

    @Data
    public static class Entry {
        private String key;
        private double pos;
        private long addedAt;
        private boolean fromOrigin;
        private UserLibraryData.TrackItem track;
    }

    @Data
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
    }
}
