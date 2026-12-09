package cn.sky.music.core.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 个人资料库歌曲笔记分片（0..3，按 key 的 32 位 FNV-1a {@code & 3} 分片；内部 Extension，严禁暴露给 RBAC）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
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

    @Data
    public static class Comment {
        private String id;
        private String text = "";
        private Double at;
        private long createdAt;
        private Long editedAt;
    }

    @Data
    public static class SongNote {
        private String key;
        private List<String> tags = new ArrayList<>();
        private Map<String, Long> tagAddedAt = new LinkedHashMap<>();
        private long updatedAt;
        private UserLibraryData.TrackItem track;
        private List<Comment> comments = new ArrayList<>();
    }

    @Data
    public static class Spec {
        private String ownerKey;
        private int shard;
        private long revision;
        private long updatedAt;
        private List<SongNote> songs = new ArrayList<>();
    }
}
