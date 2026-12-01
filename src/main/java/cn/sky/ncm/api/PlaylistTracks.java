package cn.sky.ncm.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 对齐歌单曲目切片与批量曲目详情。 */
public final class PlaylistTracks {
    private static final Pattern ID = Pattern.compile("[0-9]{1,20}");

    private PlaylistTracks() {
    }

    public static boolean validId(String id) {
        return id != null && ID.matcher(id.trim()).matches();
    }

    public static List<String> slice(JsonNode trackIds, long offset, long limit) {
        int from = (int) Math.min(Math.max(0, offset), trackIds.size());
        int count = (int) Math.min(Math.max(0, limit), trackIds.size() - from);
        var ids = new ArrayList<String>(count);
        for (int i = from; i < from + count; i++) {
            String id = trackIds.get(i).path("id").asText();
            if (validId(id)) {
                ids.add(id.trim());
            }
        }
        return ids;
    }

    public static JsonNode inOrder(JsonNode body, List<String> ids) {
        if (!(body instanceof ObjectNode object) || !body.path("songs").isArray()) {
            return body;
        }
        var songs = index(body.path("songs"));
        var privileges = index(body.path("privileges"));
        var ordered = JsonNodeFactory.instance.objectNode();
        ordered.setAll(object);
        var orderedSongs = ordered.putArray("songs");
        var orderedPrivileges = body.path("privileges").isArray() ? ordered.putArray("privileges") : null;
        for (String id : ids) {
            var song = songs.get(id);
            if (song != null) {
                orderedSongs.add(song);
                if (orderedPrivileges != null && privileges.containsKey(id)) {
                    orderedPrivileges.add(privileges.get(id));
                }
            }
        }
        return ordered;
    }

    private static Map<String, JsonNode> index(JsonNode rows) {
        var result = new HashMap<String, JsonNode>();
        rows.forEach(row -> result.put(row.path("id").asText(), row));
        return result;
    }
}
