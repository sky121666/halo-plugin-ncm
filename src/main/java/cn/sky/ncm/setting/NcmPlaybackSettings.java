package cn.sky.ncm.setting;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(requiredProperties = {"revision", "miniPlayer", "resume", "musicPageEnabled", "selectedPlaylistAvailable", "playlists"})
public record NcmPlaybackSettings(Long revision, NcmToolSettings.MiniPlayer miniPlayer,
                                  @Schema(description = "音乐页和主题播放器共用的跨页自动续播开关") boolean resume,
                                  boolean musicPageEnabled, boolean selectedPlaylistAvailable,
                                  List<NcmToolConfig.PlaylistChoice> playlists) {
    @Schema(name = "NcmPlaybackSettingsWrite", requiredProperties = {"revision", "miniPlayer", "resume"})
    public record Write(Long revision, NcmToolSettings.MiniPlayer miniPlayer, Boolean resume) {}
}
