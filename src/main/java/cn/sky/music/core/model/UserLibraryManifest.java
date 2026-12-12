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
 * 个人资料库总清单头对象（内部 Extension，严禁在 {@code role-templates.yaml} 直接暴露）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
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

    @Data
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
    }

    @Data
    public static class TagDef {
        private String key;
        private String name = "";
        private int order;
        private long createdAt;
    }

    @Data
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
    }
}
