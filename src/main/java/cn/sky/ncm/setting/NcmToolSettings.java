package cn.sky.ncm.setting;

import cn.sky.ncm.featured.FeaturedInput;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.web.server.ServerWebInputException;

@Schema(requiredProperties = {"ai", "miniPlayer"})
public record NcmToolSettings(Ai ai, MiniPlayer miniPlayer) {
    @Schema(name = "NcmToolAiSettings", requiredProperties = {"enabled", "audience", "allowedRoles"})
    public record Ai(Boolean enabled, String audience, List<String> allowedRoles,
                     @Schema(description = "全站每日模型调用上限，0 表示不限。旧客户端保存时可省略。",
                         minimum = "0", defaultValue = "100") Integer dailyCallLimit) {
        public static final int DEFAULT_DAILY_CALL_LIMIT = 100;
        public static final Ai DEFAULT = new Ai(false, "roles", List.of());

        public Ai(Boolean enabled, String audience, List<String> allowedRoles) {
            this(enabled, audience, allowedRoles, DEFAULT_DAILY_CALL_LIMIT);
        }
    }

    @Schema(name = "NcmMiniPlayerSettings", requiredProperties = {"enabled", "playlistId"})
    public record MiniPlayer(Boolean enabled, String playlistId,
                             @Schema(description = "显示自动悬浮黑胶。旧配置默认显示，旧客户端写入时保留现值。")
                             Boolean showFloating,
                             @Schema(description = "进站自动播放。默认关闭，旧客户端写入时保留现值。")
                             Boolean autoplayOnEntry) {
        static final MiniPlayer DEFAULT = new MiniPlayer(false, "");

        public MiniPlayer(Boolean enabled, String playlistId) {
            this(enabled, playlistId, true, false);
        }

        public MiniPlayer(Boolean enabled, String playlistId, Boolean showFloating) {
            this(enabled, playlistId, showFloating, null);
        }

        boolean sameSelection(MiniPlayer other) {
            return Objects.equals(enabled, other.enabled) && Objects.equals(playlistId, other.playlistId);
        }

        void validateForSave() {
            if (enabled == null || playlistId == null) {
                throw new ServerWebInputException("播放器设置不完整");
            }
            if ((enabled || !playlistId.isEmpty()) && !FeaturedInput.validId(playlistId)) {
                throw new ServerWebInputException("请选择已发布的精选歌单");
            }
        }
    }

    void validateForSave() {
        if (ai == null || ai.enabled() == null || ai.audience() == null || ai.allowedRoles() == null
            || miniPlayer == null || miniPlayer.enabled() == null || miniPlayer.playlistId() == null) {
            throw new ServerWebInputException("工具设置不完整");
        }
        if (!Set.of("signed-in", "roles").contains(ai.audience())
            || ai.allowedRoles().size() > 100 || ai.allowedRoles().stream().anyMatch(Objects::isNull)) {
            throw new ServerWebInputException("音乐 AI 使用范围无效");
        }
        if (ai.dailyCallLimit() != null && ai.dailyCallLimit() < 0) {
            throw new ServerWebInputException("每日调用上限须为非负整数");
        }
        miniPlayer.validateForSave();
    }
}
