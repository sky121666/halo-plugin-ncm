package cn.sky.ncm.finder;

import cn.sky.ncm.api.PlaylistTracks;
import cn.sky.ncm.featured.FeaturedInput;
import cn.sky.ncm.finder.vo.AlbumVo;
import cn.sky.ncm.finder.vo.ArtistVo;
import cn.sky.ncm.finder.vo.HotKeywordVo;
import cn.sky.ncm.finder.vo.LyricVo;
import cn.sky.ncm.finder.vo.PlaylistVo;
import cn.sky.ncm.finder.vo.SearchResultVo;
import cn.sky.ncm.finder.vo.SongVo;
import cn.sky.ncm.finder.vo.SuggestVo;
import cn.sky.ncm.me.PlaylistVisibility;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.theme.finders.Finder;

@Finder("ncmFinder")
public class NcmFinderImpl implements NcmFinder {

    static final int MAX_LIMIT = 200;

    private final FinderSource source;
    private final boolean strict;

    @Autowired
    public NcmFinderImpl(FinderSource source) {
        this(source, false);
    }

    private NcmFinderImpl(FinderSource source, boolean strict) {
        this.source = source;
        this.strict = strict;
    }

    /**
     * 同样的查询，但网易云出错、超时时抛 {@link NcmUnavailableException} 而不是返回空。
     * 给插件自己的页面用，以便区分“服务暂时不可用”和“没有内容”；主题里的 ncmFinder 仍然是宽松的。
     */
    public NcmFinderImpl strict() {
        return strict ? this : new NcmFinderImpl(source, true);
    }

    Mono<JsonNode> call(String api, Map<String, String> query) {
        return strict ? source.fetch(api, query) : source.call(api, query);
    }

    // ---------- 公开数据 ----------

    public Mono<Map<String, Object>> foliaDiscovery(String feed, int offset, int limit, String seed) {
        Map<String, String> page = Map.of("limit", String.valueOf(limit), "offset", String.valueOf(offset));
        return switch (feed) {
            case "charts" -> call("toplist", Map.of())
                .map(body -> Map.of("list", FoliaFeedPayload.collections(body.path("list"))));
            case "new-songs" -> call("top_song", Map.of())
                .map(body -> Map.of("songs", FoliaFeedPayload.songs(body, "data", "songs")));
            case "new-albums" -> call("album_new", page)
                .map(body -> Map.of("albums", FoliaFeedPayload.collections(body.path("albums")),
                    "total", body.path("total").asInt(0)));
            case "hot-playlists" -> call("top_playlist", page)
                .map(body -> Map.of("playlists", FoliaFeedPayload.collections(body.path("playlists")),
                    "more", body.path("more").asBoolean(false)));
            case "similar-songs" -> validId(seed) ? call("simi_song", Map.of("id", seed))
                .map(body -> Map.of("songs", FoliaFeedPayload.songs(body, "songs"))) : Mono.empty();
            default -> Mono.empty();
        };
    }

    public Mono<Map<String, Object>> foliaGuestHome(String cursor) {
        return call("homepage_block_page", foliaHomeParams(cursor)).map(FoliaFeedPayload::home);
    }

    public static Map<String, String> foliaHomeParams(String cursor) {
        return cursor.isEmpty() ? Map.of("refresh", "true") : Map.of("cursor", cursor);
    }

    @Override
    public Mono<SongVo> song(String id) {
        if (!validId(id)) {
            return Mono.empty();
        }
        return call("song_detail", Map.of("ids", id.trim()))
            .flatMap(b -> Mono.justOrEmpty(NcmVoMapper.songs(b).stream().findFirst()));
    }

    @Override
    public Flux<SongVo> songs(String ids) {
        List<String> list = ids == null ? List.of() : Arrays.stream(ids.split(","))
            .map(String::trim).filter(NcmFinderImpl::validId).distinct().limit(MAX_LIMIT).toList();
        return readSongs(list);
    }

    private Flux<SongVo> readSongs(List<String> list) {
        if (list.isEmpty()) {
            return Flux.empty();
        }
        return call("song_detail", Map.of("ids", String.join(",", list)))
            .flatMapIterable(body -> NcmVoMapper.songs(PlaylistTracks.inOrder(body, list)));
    }

    @Override
    public Mono<PlaylistVo> playlist(String id) {
        return playlist(id, 50);
    }

    @Override
    public Mono<PlaylistVo> playlist(String id, Integer limit) {
        return playlistPage(id, 0, limit == null ? 50 : limit);
    }

    /** 同一份游客可见的详情同时给出歌单信息和本页曲目 ID。 */
    public Mono<PlaylistVo> playlistPage(String id, int offset, int limit) {
        if (!validId(id)) {
            return Mono.empty();
        }
        int n = limit(limit, 50);
        return publicPlaylistDetail(id.trim()).flatMap(detail -> n == 0
            ? Mono.just(NcmVoMapper.playlist(detail, List.of()))
            : readPlaylistTracks(detail, Math.max(0, offset), n).collectList()
                .map(tracks -> NcmVoMapper.playlist(detail, tracks)));
    }

    @Override
    public Flux<SongVo> playlistTracks(String id, Integer offset, Integer limit) {
        if (!validId(id)) {
            return Flux.empty();
        }
        int n = limit(limit, 50);
        int from = offset == null ? 0 : Math.max(0, offset);
        if (n == 0) {
            return Flux.empty();
        }
        String pid = id.trim();
        return publicPlaylistDetail(pid).flatMapMany(detail -> readPlaylistTracks(detail, from, n));
    }

    private Mono<JsonNode> publicPlaylistDetail(String id) {
        String canonicalId = FeaturedInput.trimZeros(id);
        return call("playlist_detail", Map.of("id", canonicalId))
            .filter(body -> body.path("code").asInt(200) == 200
                && canonicalId.equals(body.path("playlist").path("id").asText())
                && PlaylistVisibility.isPublic(body.path("playlist")));
    }

    private Flux<SongVo> readPlaylistTracks(JsonNode detail, int offset, int limit) {
        var trackIds = detail.path("playlist").path("trackIds");
        if (!trackIds.isArray()) {
            return strict ? Flux.error(new NcmUnavailableException("playlist_detail", "网易云返回的歌单缺少曲目列表"))
                : Flux.empty();
        }
        return readSongs(PlaylistTracks.slice(trackIds, offset, limit));
    }

    @Override
    public Mono<SearchResultVo> search(String keyword, String type, Integer page, Integer size) {
        String kw = normalizeKeyword(keyword);
        if (kw == null) {
            return Mono.empty();
        }
        SearchType t = SearchType.of(type);
        int n = size == null ? 30 : Math.max(1, Math.min(size, 100));
        int p = Math.max(1, Math.min(page == null ? 1 : page, maxSearchPage(n)));
        return call("cloudsearch", Map.of("keywords", kw, "type", String.valueOf(t.code()),
                "limit", String.valueOf(n), "offset", String.valueOf((p - 1) * n)))
            .filter(b -> b.path("result").isObject())
            .map(b -> NcmVoMapper.search(b, kw, t, p, n))
            .defaultIfEmpty(NcmVoMapper.emptySearch(kw, t, p, n));
    }

    @Override
    public Mono<SuggestVo> suggest(String keyword) {
        String kw = normalizeKeyword(keyword);
        if (kw == null) {
            return Mono.empty();
        }
        return call("search_suggest", Map.of("keywords", kw))
            .map(b -> NcmVoMapper.suggest(b, kw, 5))
            .defaultIfEmpty(SuggestVo.builder().keyword(kw).groups(List.of()).build());
    }

    @Override
    public Flux<HotKeywordVo> hotKeywords(Integer limit) {
        int n = limit == null ? 10 : Math.max(0, Math.min(limit, 30));
        if (n == 0) {
            return Flux.empty();
        }
        return call("search_hot_detail", Map.of())
            .flatMapIterable(b -> NcmVoMapper.hotKeywords(b, n));
    }

    /** 搜索最多返回到第 MAX_SEARCH_RESULTS 条。 */
    public static final int MAX_SEARCH_RESULTS = 1000;

    static int maxSearchPage(int size) {
        return Math.max(1, (MAX_SEARCH_RESULTS + size - 1) / size);
    }

    /** 去掉首尾空白和控制字符，连续空白合并为一个空格；为空或超过 100 个字符时返回 null。 */
    public static String normalizeKeyword(String keyword) {
        if (keyword == null) {
            return null;
        }
        String s = keyword.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").strip();
        return s.isEmpty() || s.codePointCount(0, s.length()) > 100 ? null : s;
    }

    @Override
    public Mono<AlbumVo> album(String id) {
        if (!validId(id)) {
            return Mono.empty();
        }
        return call("album", Map.of("id", id.trim()))
            .filter(NcmVoMapper::hasAlbum)
            .map(NcmVoMapper::album);
    }

    @Override
    public Mono<ArtistVo> artist(String id) {
        return artist(id, 20);
    }

    @Override
    public Mono<ArtistVo> artist(String id, Integer limit) {
        if (!validId(id)) {
            return Mono.empty();
        }
        int n = limit(limit, 20);
        return call("artists", Map.of("id", id.trim()))
            .filter(NcmVoMapper::hasArtist)
            .map(b -> NcmVoMapper.artist(b, n));
    }

    public Mono<Map<String, Object>> foliaArtist(String id, String section, int offset, int limit) {
        if (!validId(id)) {
            return Mono.empty();
        }
        String artistId = id.trim();
        Map<String, String> page = Map.of("id", artistId, "offset", String.valueOf(offset),
            "limit", String.valueOf(limit));
        return switch (section) {
            case "profile" -> call("artist_detail", Map.of("id", artistId))
                .map(body -> body.path("data").path("artist"))
                .filter(artist -> artist.hasNonNull("id"))
                .map(artist -> Map.of("artist", NcmVoMapper.artistOf(artist, List.of())));
            case "songs" -> call("artist_songs", page)
                .map(body -> artistPage("artist_songs", body, "songs", NcmVoMapper.songs(body), offset));
            case "albums" -> call("artist_album", page)
                .map(body -> artistPage("artist_album", body, "hotAlbums",
                    FoliaFeedPayload.collections(body.path("hotAlbums")), offset));
            default -> Mono.empty();
        };
    }

    private static Map<String, Object> artistPage(String api, JsonNode body, String field, List<?> items, int offset) {
        JsonNode rows = body.path(field);
        if (!rows.isArray()) {
            throw new NcmUnavailableException(api, "网易云未返回歌手作品列表");
        }
        int nextOffset = offset + rows.size();
        int total = body.path("total").asInt(-1);
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("items", items);
        page.put("nextOffset", nextOffset);
        page.put("hasMore", !rows.isEmpty() && body.path("more").asBoolean(nextOffset < total));
        if (total >= 0) {
            page.put("total", total);
        }
        return page;
    }

    @Override
    public Mono<LyricVo> lyric(String id) {
        if (!validId(id)) {
            return Mono.empty();
        }
        String sid = id.trim();
        return call("lyric_new", Map.of("id", sid)).map(b -> NcmVoMapper.lyric(sid, b));
    }

    public Mono<List<Map<String, Long>>> foliaChorus(String id) {
        if (!validId(id)) {
            return Mono.empty();
        }
        return call("song_chorus", Map.of("id", id.trim())).map(NcmVoMapper::chorus);
    }

    @Override
    public String playUrl(String id) {
        return playUrl(id, "standard");
    }

    @Override
    public String playUrl(String id, String level) {
        return validId(id) ? NcmVoMapper.playUrl(id.trim(), level) : "";
    }

    @Override
    public String thumbnail(String url, Integer size) {
        return NcmVoMapper.thumbnail(url, size);
    }

    static boolean validId(String id) {
        return PlaylistTracks.validId(id);
    }

    static int limit(Integer limit, int def) {
        if (limit == null) {
            return def;
        }
        return Math.max(0, Math.min(limit, MAX_LIMIT));
    }
}
