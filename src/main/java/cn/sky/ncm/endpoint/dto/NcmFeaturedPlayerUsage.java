package cn.sky.ncm.endpoint.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {"selected"})
public record NcmFeaturedPlayerUsage(
    @Schema(description = "是否配置为游客默认歌单，包含主题播放器暂时关闭的情况") boolean selected) {}
