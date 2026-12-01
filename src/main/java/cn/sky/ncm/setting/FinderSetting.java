package cn.sky.ncm.setting;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 读取升级前的主题查询配置，以兼容旧记录和回退。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FinderSetting(Boolean siteProfile, Boolean sitePlaylists, Boolean siteRank, Integer cacheSeconds) {

    public static final FinderSetting DEFAULT = new FinderSetting(false, false, false, 600);

    public boolean profileOpen() {
        return Boolean.TRUE.equals(siteProfile);
    }

    public boolean playlistsOpen() {
        return Boolean.TRUE.equals(sitePlaylists);
    }

    public boolean rankOpen() {
        return Boolean.TRUE.equals(siteRank);
    }

    public int cacheTtl() {
        return cacheSeconds == null ? 600 : Math.max(60, cacheSeconds);
    }
}
