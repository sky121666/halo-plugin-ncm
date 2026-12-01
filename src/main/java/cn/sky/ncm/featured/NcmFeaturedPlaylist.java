package cn.sky.ncm.featured;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 发布到 /music 首页的歌单，在后台「网抑云 → 精选歌单」管理。
 * <p>
 * metadata.name 固定为 {@code playlist-{网易云歌单 ID}}，同一个歌单只能添加一次，迁移重复执行也不会产生重复记录。
 * 只有 spec.published = true 并且游客能公开访问的歌单才会出现在 /music。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "ncm.5ee.net", version = "v1alpha1", kind = "NcmFeaturedPlaylist",
    plural = "ncmfeaturedplaylists", singular = "ncmfeaturedplaylist")
@Schema(description = "网抑云精选歌单。metadata.name 为 playlist-{网易云歌单 ID}。")
public class NcmFeaturedPlaylist extends AbstractExtension {

    public static final String NAME_PREFIX = "playlist-";

    @Schema(description = "精选歌单内容、排序与发布状态")
    private Spec spec;

    @Schema(description = "插件以网易云游客身份核对后写入的结果，由插件维护")
    private Status status;

    public static String nameOf(String playlistId) {
        return NAME_PREFIX + playlistId;
    }

    @Data
    public static class Spec {
        @Schema(description = "网易云歌单 ID，使用数字字符串", example = "123456789")
        private String playlistId;

        @Schema(description = "展示标题，留空时使用网易云歌单名")
        private String title;

        @Schema(description = "展示简介，留空时使用网易云歌单简介")
        private String description;

        /** 显示封面，空则用网易云的封面（预留，后台暂不提供编辑） */
        private String coverUrl;

        @Schema(description = "排序值，越小越靠前", example = "0")
        private Integer priority;

        @Schema(description = "发布开关。设为 true 且最近一次游客核对为 ok 时，歌单才在 /music 显示")
        private Boolean published;

        /** 歌单页是否对访客隐藏不可播的歌（预留，默认 false：保留并标明状态） */
        private Boolean hideUnavailable;
    }

    @Data
    public static class Status {
        @Schema(description = "游客核对结果：ok 可公开访问，private 私密或无权访问，missing 不存在，"
            + "error 核对失败，unchecked 尚未核对", example = "ok")
        private String state;

        /** 最近一次核对时的歌单名 */
        private String name;

        private String creator;

        private String coverUrl;

        private Integer trackCount;

        @Schema(description = "游客可播性预估，实际结果以播放时的取址为准")
        private Stats guest;

        @Schema(description = "历史版本的核对统计字段", deprecated = true)
        private Stats site;

        @Schema(description = "最近一次游客核对时间，ISO 8601", example = "2026-01-01T12:00:00Z")
        private String checkedAt;

        /** 最近一次核对的说明（不能公开的原因或错误），没有时为 null */
        private String lastError;

        /** 歌单已被删除、设为私密或访客无权访问 */
        private Boolean missing;
    }

    /** 按版权信息（privileges）预估的可播放数量；pending 为没有版权信息或核对失败的数量（待确认）。 */
    @Data
    public static class Stats {
        private Integer full;
        private Integer trial;
        private Integer unavailable;
        private Integer pending;
        /** 实际统计的曲目数（最多 1000） */
        private Integer counted;
        /** 歌单总曲目数 */
        private Integer total;
        /** 曲目数超过 1000，只统计了前 1000 首 */
        private Boolean truncated;
    }
}
