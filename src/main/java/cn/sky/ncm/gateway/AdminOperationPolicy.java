package cn.sky.ncm.gateway;

import cn.sky.ncm.api.ApiDef;
import java.util.Set;
import org.springframework.security.core.Authentication;

/** 高风险网易云接口只能由 Halo 超级管理员通过通用接口入口调用。 */
public final class AdminOperationPolicy {

    private static final Set<String> ADMIN_WRITES = Set.of(
        "user_replacephone",
        "user_bindingcellphone",
        "device_kickoff",
        "digitalAlbum_ordering",
        "yunbei_rcmd_song",
        "playlist_update_playcount",
        "cloud_upload_token",
        "cloud_upload_complete",
        "cloud_import"
    );

    private AdminOperationPolicy() {
    }

    public static boolean adminOnly(ApiDef api) {
        return api != null && ("admin".equals(api.tier()) || ADMIN_WRITES.contains(api.name()));
    }

    public static boolean isAdmin(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream()
            .anyMatch(authority -> "ROLE_super-role".equals(authority.getAuthority()));
    }
}
