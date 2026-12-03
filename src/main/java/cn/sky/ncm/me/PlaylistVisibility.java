package cn.sky.ncm.me;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 对同一份上游歌单详情核对对象 ID、公开状态与当前协作者。 */
public final class PlaylistVisibility {
    private PlaylistVisibility() {
    }

    public static JsonNode playlist(JsonNode body, String id) {
        JsonNode playlist = body.path("playlist");
        if (!id.equals(playlist.path("id").asText())) {
            throw notVisible();
        }
        return playlist;
    }

    public static boolean isPublic(JsonNode playlist) {
        return "0".equals(playlist.path("privacy").asText());
    }

    /** viewerUid 为空表示游客。上游未声明公开时，须有绑定 UID 对应的所有权或当前协作关系。 */
    public static JsonNode requireVisible(JsonNode playlist, String viewerUid) {
        if (isPublic(playlist)
            || viewerUid != null && viewerUid.equals(MeMapper.creatorId(playlist))) {
            return playlist;
        }
        JsonNode members = playlist.path("sharedUsers");
        if (viewerUid != null && members.isArray()) {
            for (JsonNode member : members) {
                JsonNode uid = member.isObject() ? member.path("userId") : member;
                if (viewerUid.equals(uid.asText())) {
                    return playlist;
                }
            }
        }
        throw notVisible();
    }

    private static ResponseStatusException notVisible() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "歌单不存在，或者没有权限查看");
    }
}
