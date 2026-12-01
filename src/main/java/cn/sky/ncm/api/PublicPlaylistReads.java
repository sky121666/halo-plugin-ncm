package cn.sky.ncm.api;

import cn.sky.ncm.client.NcmResponse;
import cn.sky.ncm.client.RequestOptions;
import cn.sky.ncm.me.MeParams;
import cn.sky.ncm.me.PlaylistVisibility;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Mono;

/** 通用公开路由只使用本次游客可见的歌单快照，包括按歌单取曲目的两个步骤。 */
public final class PublicPlaylistReads {
    public static final Set<String> NAMES = Set.of("playlist_detail", "playlist_track_all", "top_list");
    private final ApiRegistry registry;
    private final ApiExecutor executor;

    public PublicPlaylistReads(ApiRegistry registry, ApiExecutor executor) {
        this.registry = registry;
        this.executor = executor;
    }

    public Mono<NcmResponse> read(ApiDef def, Map<String, String> query, RequestOptions options) {
        String id = MeParams.id(query.get("id"), "歌单 ID");
        var detailQuery = new HashMap<>(query);
        detailQuery.put("id", id);
        boolean trackPage = "playlist_track_all".equals(def.name());
        var detailApi = trackPage ? registry.find("playlist_detail").orElseThrow() : def;
        return executor.execute(detailApi, detailQuery, options).flatMap(detail -> {
            if (!detail.successful()) {
                // 上游错误也可能附带歌单数据，只返回状态。
                int code = detail.transportStatus() >= 400 ? detail.transportStatus() : detail.businessCode();
                var error = JsonNodeFactory.instance.objectNode().put("code", code).put("msg", "无法读取公开歌单");
                return Mono.just(new NcmResponse(detail.status(), error, List.of(), null, detail.transportStatus()));
            }
            JsonNode playlist = PlaylistVisibility.requireVisible(PlaylistVisibility.playlist(detail.body(), id), null);
            return trackPage ? tracks(query, options, detail, playlist.path("trackIds")) : Mono.just(detail);
        });
    }

    private Mono<NcmResponse> tracks(Map<String, String> query, RequestOptions options,
                                     NcmResponse detail, JsonNode trackIds) {
        if (!trackIds.isArray()) {
            return Mono.just(NcmResponse.error(502, "网易云返回的歌单缺少曲目列表"));
        }
        Object offset = ExprEval.parseInt(query.get("offset"));
        Object limit = ExprEval.parseInt(query.get("limit"));
        List<String> ids = PlaylistTracks.slice(trackIds, offset instanceof Long n ? n : 0,
            limit instanceof Long n && n != 0 ? n : 1000);
        if (ids.isEmpty()) {
            var empty = JsonNodeFactory.instance.objectNode().put("code", 200);
            empty.putArray("songs");
            empty.putArray("privileges");
            return Mono.just(detail.withBody(empty));
        }
        return executor.execute(registry.find("song_detail").orElseThrow(), Map.of("ids", String.join(",", ids)),
                options)
            .map(batch -> batch.successful() ? batch.withBody(PlaylistTracks.inOrder(batch.body(), ids)) : batch);
    }
}
