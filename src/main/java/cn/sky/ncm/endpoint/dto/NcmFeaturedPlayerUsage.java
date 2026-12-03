package cn.sky.ncm.endpoint.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {"selected"})
public record NcmFeaturedPlayerUsage(
    @Schema(description = "此歌单是否被主题播放器选中，包括播放器暂时关闭的情况") boolean selected) {}
