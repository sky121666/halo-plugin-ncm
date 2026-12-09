package cn.sky.music.provider.fnmusic;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.AuthModels.AuthConfirmResult;
import cn.sky.music.spi.model.AuthModels.AuthStartResult;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MediaModels.UpstreamMediaRequest;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.SuggestItem;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 飞牛音乐（fnOS）独立洁净室 MIT HTTP 客户端实现（仅依赖 {@code cn.sky.music.spi}）。
 * <p>
 * 严格基于公开 {@code /music/api/v1/} HTTP 协议编写，不复制任何 AGPL 源码：
 * <ul>
 *   <li>纯私有 NAS 源（{@link AccessModel#ACCOUNT_ONLY}，无发现/推荐页，未登录不可搜索）；</li>
 *   <li>密码登录使用 SHA-256 十六进制摘要 + 32 位小写 hex 持久 {@code deviceId}；</li>
 *   <li>全部音乐 API 与媒体代理请求均携带规范化 {@code authx} 请求签名头；</li>
 *   <li>全部音频与封面强制走 {@link SameOriginMediaRef} 同源受控代理；</li>
 *   <li>歌词子项字段标注 {@code unverifiedFormat=true}，保留多候选字段兜底。</li>
 * </ul>
 */
@Component
public class FnMusicProvider implements
    MusicProvider,
    MusicProvider.CatalogCapability,
    MusicProvider.SearchCapability,
    MusicProvider.PlaybackCapability,
    MusicProvider.LyricsCapability,
    MusicProvider.AuthCapability,
    MusicProvider.LibraryReadCapability,
    MusicProvider.LibraryWriteCapability,
    MusicProvider.MediaProxyCapability {

    public static final String ID = "fnmusic";
    public static final String VIRTUAL_ALL_TRACKS_ID = "__fn_all_tracks__";
    public static final String VIRTUAL_FAVORITES_ID = "__fn_favorites__";

    private static final String API_PREFIX = "/music/api/v1";
    private static final String AUTHX_PREFIX = "NDzZTVxnRKP8Z0jXg1VAMonaG8akvh";
    private static final String MUSIC_API_KEY = "6D5602D4-A342-4799-A0F0-BB795E7167D0";
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ProviderDescriptor DESCRIPTOR = new ProviderDescriptor(
        ID,
        "飞牛音乐 (fnOS)",
        new Badge("飞", "#0EA5E9"),
        30,
        ProviderDescriptor.SURFACE_AUDIO,
        AccessModel.ACCOUNT_ONLY,
        ServerModel.ADMIN_MANAGED_SERVER,
        Set.of(
            CapabilityFamily.CATALOG,
            CapabilityFamily.SEARCH,
            CapabilityFamily.PLAYBACK,
            CapabilityFamily.LYRICS,
            CapabilityFamily.AUTH,
            CapabilityFamily.LIBRARY_READ,
            CapabilityFamily.LIBRARY_WRITE,
            CapabilityFamily.MEDIA_PROXY
        ),
        List.of(
            new AuthFlowDescriptor("password", AuthFlowKind.SERVER_FORM, "fnOS 账号密码登录", true, true, List.of("username", "password"))
        ),
        Set.of("folia", "lrc", "plain"),
        false,
        List.of("5ddd.com", "fnos.net")
    );

    private final SafeHttpClient http;
    private final MusicClock clock;

    public FnMusicProvider(SafeHttpClient http, MusicClock clock) {
        this.http = http;
        this.clock = clock;
    }

    @Override
    public ProviderDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        return Flux.fromIterable(trackIds)
            .concatMap(id -> getJson(ctx, "/track/metadata?guid=" + enc(id))
                .map(d -> mapTrack(ctx, unwrapTrackNode(d))))
            .collectList();
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        requireAuth(ctx);
        String encoded = enc(albumId);
        return Mono.zip(
            getJson(ctx, "/album/detail?guid=" + encoded),
            getJson(ctx, "/track/album-detail/list?albumGUID=" + encoded + "&page=1&size=200")
        ).map(t -> {
            JsonNode d = t.getT1();
            AlbumSummary summary = mapAlbum(ctx, d);
            List<Track> tracks = mapTracks(ctx, extractListNode(t.getT2()));
            List<ArtistSummary> artists = mapArtists(ctx, d.path("artists"));
            if (artists.isEmpty() && !tracks.isEmpty()) {
                artists = collectUniqueTrackArtists(tracks);
            }
            return new AlbumDetail(summary, artists, d.path("description").asText(""), tracks);
        });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        requireAuth(ctx);
        String encoded = enc(artistId);
        return Mono.zip(
            getJson(ctx, "/artist/detail?guid=" + encoded),
            getJson(ctx, "/track/artist-detail/list?artistGUID=" + encoded + "&page=1&size=100"),
            getJson(ctx, "/album/artist-detail/list?artistGUID=" + encoded + "&page=1&size=100")
        ).map(t -> {
            JsonNode d = t.getT1();
            ArtistSummary summary = new ArtistSummary(
                new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, firstTextOr(d, artistId, "guid", "id")),
                firstTextOr(d, "", "name", "title"),
                null,
                coverRef(ctx, firstText(d, "coverId", "coverID", "cover")));
            List<Track> tracks = mapTracks(ctx, extractListNode(t.getT2()));
            List<AlbumSummary> albums = new ArrayList<>();
            for (JsonNode a : extractListNode(t.getT3())) {
                albums.add(mapAlbum(ctx, a));
            }
            return new ArtistDetail(summary, d.path("bio").asText(""), tracks, albums);
        });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        requireAuth(ctx);
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        int page = (safeOffset / safeLimit) + 1;
        if (VIRTUAL_ALL_TRACKS_ID.equals(playlistId)) {
            return getJson(ctx, "/track/list?page=" + page + "&size=" + safeLimit + "&sort=createdAt%2Cdesc")
                .map(d -> buildVirtualPlaylistDetail(
                    ctx, VIRTUAL_ALL_TRACKS_ID, "全部歌曲", "飞牛音乐库全部歌曲", d, safeOffset));
        }
        if (VIRTUAL_FAVORITES_ID.equals(playlistId)) {
            return getJson(ctx, "/favorite-track/list?page=" + page + "&size=" + safeLimit)
                .map(d -> buildVirtualPlaylistDetail(
                    ctx, VIRTUAL_FAVORITES_ID, "我喜欢的音乐", "飞牛音乐收藏曲目", d, safeOffset));
        }
        String encoded = enc(playlistId);
        return Mono.zip(
            getJson(ctx, "/playlist/detail?guid=" + encoded),
            getJson(ctx, "/track/playlist-detail/list?playlistGUID=" + encoded + "&page=" + page + "&size=" + safeLimit)
        ).map(t -> {
            PlaylistSummary rawSummary = mapPlaylist(ctx, t.getT1());
            JsonNode listNode = t.getT2();
            List<Track> tracks = mapTracks(ctx, extractListNode(listNode));
            int total = listNode.path("total").asInt(rawSummary.trackCount() > 0 ? rawSummary.trackCount() : tracks.size());
            PlaylistSummary summary = rawSummary.trackCount() > 0
                ? rawSummary
                : new PlaylistSummary(rawSummary.ref(), rawSummary.title(), rawSummary.description(),
                    rawSummary.coverUrl(), rawSummary.coverProxyRef(), rawSummary.creatorName(),
                    rawSummary.creatorId(), total, rawSummary.ownedByCaller(), rawSummary.isPrivate(),
                    rawSummary.revision());
            boolean hasMore = !tracks.isEmpty() && safeOffset + tracks.size() < total;
            return new PlaylistDetail(summary, tracks, hasMore, total);
        });
    }

    @Override
    public boolean requiresAccountForSearch() {
        return true;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 100));
        int page = (safeOffset / safeLimit) + 1;
        String seg = switch (scope) {
            case TRACK -> "track";
            case ALBUM -> "album";
            case ARTIST -> "artist";
            case PLAYLIST -> "playlist";
        };
        return getJson(ctx, "/search/" + seg + "?q=" + enc(query) + "&page=" + page + "&size=" + safeLimit)
            .map(d -> {
                JsonNode arr = extractListNode(d);
                int total = d.path("total").asInt(arr.size());
                return switch (scope) {
                    case TRACK -> {
                        List<Track> items = mapTracks(ctx, arr);
                        yield new SearchResult(scope,
                            new PageResult<>(items, safeOffset, safeLimit, total, !items.isEmpty() && safeOffset + items.size() < total),
                            null, null, null);
                    }
                    case ALBUM -> {
                        List<AlbumSummary> items = new ArrayList<>();
                        for (JsonNode a : arr) items.add(mapAlbum(ctx, a));
                        yield new SearchResult(scope, null,
                            new PageResult<>(items, safeOffset, safeLimit, total, !items.isEmpty() && safeOffset + items.size() < total),
                            null, null);
                    }
                    case ARTIST -> {
                        List<ArtistSummary> items = new ArrayList<>();
                        for (JsonNode ar : arr) {
                            items.add(new ArtistSummary(
                                new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, firstTextOr(ar, "unknown", "guid", "id")),
                                firstTextOr(ar, "", "name", "title"),
                                null,
                                coverRef(ctx, firstText(ar, "coverId", "coverID", "cover"))));
                        }
                        yield new SearchResult(scope, null, null,
                            new PageResult<>(items, safeOffset, safeLimit, total, !items.isEmpty() && safeOffset + items.size() < total),
                            null);
                    }
                    case PLAYLIST -> {
                        List<PlaylistSummary> items = new ArrayList<>();
                        for (JsonNode p : arr) items.add(mapPlaylist(ctx, p));
                        yield new SearchResult(scope, null, null, null,
                            new PageResult<>(items, safeOffset, safeLimit, total, !items.isEmpty() && safeOffset + items.size() < total));
                    }
                };
            });
    }

    @Override
    public Mono<List<SuggestItem>> suggest(CallerContext ctx, String query) {
        return getJson(ctx, "/search/suggest?q=" + enc(query))
            .map(d -> {
                List<SuggestItem> items = new ArrayList<>();
                appendSuggestGroup(ctx, items, d.path("track"), SearchScope.TRACK, ResourceKind.TRACK);
                appendSuggestGroup(ctx, items, d.path("album"), SearchScope.ALBUM, ResourceKind.ALBUM);
                appendSuggestGroup(ctx, items, d.path("artist"), SearchScope.ARTIST, ResourceKind.ARTIST);
                appendSuggestGroup(ctx, items, d.path("playlist"), SearchScope.PLAYLIST, ResourceKind.PLAYLIST);
                if (items.isEmpty()) {
                    JsonNode arr = d.isArray() ? d : d.path("list");
                    appendSuggestGroup(ctx, items, arr, SearchScope.TRACK, ResourceKind.TRACK);
                }
                return items;
            });
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        requireAuth(ctx);
        ResourceRef mediaRef = new ResourceRef(ID, ctx.serverId(), ResourceKind.MEDIA, trackId);
        return getJson(ctx, "/track/metadata?guid=" + enc(trackId))
            .map(d -> {
                JsonNode spec = d.path("audioSpec").isObject() ? d.path("audioSpec") : d;
                JsonNode trackNode = unwrapTrackNode(d);
                String fmt = firstTextOr(spec, firstTextOr(trackNode, "flac", "format", "codec"), "format", "codec")
                    .toLowerCase(Locale.ROOT);
                String mime = firstText(spec, "mimeType", "mime");
                if (mime == null) {
                    mime = firstText(trackNode, "mimeType", "mime");
                }
                if (mime == null) {
                    mime = inferAudioMime(fmt);
                }
                long bitrate = spec.has("bitrate") ? spec.path("bitrate").asLong(0L)
                    : (spec.has("bitRate") ? spec.path("bitRate").asLong(0L) : trackNode.path("bitrate").asLong(0L));
                return new PlayResolution(
                    PlayStatus.FULL,
                    new SameOriginMediaRef(mediaRef, mime, true),
                    null,
                    "original",
                    "original",
                    fmt,
                    fmt,
                    bitrate,
                    null,
                    clock.now().plus(Duration.ofMinutes(15)),
                    ctx.identityKind(),
                    null);
            });
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        return getJson(ctx, "/lyric/list?trackGUID=" + enc(trackId))
            .map(d -> {
                List<LyricTrack> tracks = new ArrayList<>();
                String raw = firstText(d, "content", "lyric", "lrc", "text");
                JsonNode listNode = d.path("list");
                if (raw == null && listNode.isArray() && !listNode.isEmpty()) {
                    JsonNode chosen = pickPreferredLyric(listNode, d.path("preferred"));
                    raw = firstText(chosen, "content", "lyric", "lrc", "text");
                    if (raw == null && chosen.isObject()) {
                        raw = chosen.toString();
                    }
                }
                if (raw != null && !raw.isBlank()) {
                    String fmt = raw.trim().startsWith("{") ? "folia" : (raw.contains("[") ? "lrc" : "plain");
                    String fallback = "lrc".equals(fmt) ? raw.replaceAll("\\[[^\\]]*\\]", "").trim() : raw;
                    tracks.add(new LyricTrack("und", "main", fmt, "1", "ms", raw, fallback));
                }
                return new LyricDocument(new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, trackId), false, true, tracks);
            });
    }

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        if (serverId == null || serverBaseUrl == null || serverBaseUrl.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "serverId and serverBaseUrl are required"));
        }
        String deviceId = deviceFields.getOrDefault("deviceId", randomDeviceId32Hex());
        return Mono.just(new AuthStartResult("password", null, null, null, false, true,
            clock.now().plus(Duration.ofMinutes(5)), Map.of("deviceId", deviceId), "请输入 fnOS 账号与密码"));
    }

    @Override
    public Mono<AuthConfirmResult> confirmAuth(
        String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String username = require(input, "username");
        String password = require(input, "password");
        String deviceId = sessionState.getOrDefault("deviceId",
            deviceFields.getOrDefault("deviceId", randomDeviceId32Hex()));
        byte[] payload = toJsonBytes(Map.of(
            "username", username,
            "password", sha256Hex(password),
            "deviceId", deviceId));
        String url = apiUrl(serverBaseUrl, "/user/password-login");
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/json"),
            "Accept", List.of("application/json"),
            "authx", List.of(buildAuthxHeader(url, payload)));
        return http.execute(SafeHttpClient.Request.post(url, headers, payload, serverId))
            .flatMap(resp -> {
                JsonNode root = parseEnvelope(resp);
                String token = extractMusicToken(resp, root);
                if (token == null || token.isBlank()) {
                    return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "fnOS login did not return music-token"));
                }
                Map<String, String> creds = Map.of("musicToken", token);
                Map<String, String> dev = Map.of("deviceId", deviceId);
                CallerContext temp = CallerContext.user("pending", "pending", serverId, serverBaseUrl, null, creds, dev);
                return getProfile(temp).map(profile ->
                    new AuthConfirmResult(profile.accountId(), profile, creds, dev, false, false, null));
            });
    }

    @Override
    public Mono<Void> logoutUpstream(CallerContext ctx) {
        if (!ctx.isAuthenticatedUpstream()) return Mono.empty();
        return postJson(ctx, "/user/logout", Map.of()).then().onErrorComplete();
    }

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        return getJson(ctx, "/user/me")
            .map(d -> {
                JsonNode userNode = (d != null && d.path("user").isObject()) ? d.path("user") : d;
                String uid = firstText(userNode, "guid", "uid", "id", "username", "name");
                if (uid == null || uid.isBlank()) {
                    throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "Invalid fnOS user profile response");
                }
                String nick = firstText(userNode, "nickname", "displayName", "name", "username");
                return new UserProfile(uid, nick == null ? uid : nick, null, false, Map.of());
            });
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        requireAuth(ctx);
        Mono<JsonNode> playlistsMono = getJson(ctx, "/playlist/list");
        Mono<JsonNode> allTracksMono = getJson(ctx, "/track/list?page=1&size=1&sort=createdAt%2Cdesc")
            .onErrorResume(err -> isAuthFailure(err) ? Mono.error(err) : Mono.just(MAPPER.createObjectNode()));
        Mono<JsonNode> favTracksMono = getJson(ctx, "/favorite-track/list?page=1&size=1")
            .onErrorResume(err -> isAuthFailure(err) ? Mono.error(err) : Mono.just(MAPPER.createObjectNode()));

        return Mono.zip(playlistsMono, allTracksMono, favTracksMono)
            .map(t -> {
                List<PlaylistSummary> out = new ArrayList<>();
                JsonNode allNode = t.getT2();
                JsonNode allList = extractListNode(allNode);
                int allTotal = allNode.path("total").asInt(allList.size());
                if (allTotal > 0) {
                    out.add(new PlaylistSummary(
                        new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, VIRTUAL_ALL_TRACKS_ID),
                        "全部歌曲",
                        "飞牛音乐库全部歌曲",
                        null,
                        firstTrackCover(ctx, allList),
                        "飞牛音乐",
                        "",
                        allTotal,
                        false,
                        true,
                        ""));
                }

                JsonNode favNode = t.getT3();
                JsonNode favList = extractListNode(favNode);
                int favTotal = favNode.path("total").asInt(favList.size());
                if (favTotal > 0) {
                    out.add(new PlaylistSummary(
                        new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, VIRTUAL_FAVORITES_ID),
                        "我喜欢的音乐",
                        "飞牛音乐收藏曲目",
                        null,
                        firstTrackCover(ctx, favList),
                        "飞牛音乐",
                        "",
                        favTotal,
                        false,
                        true,
                        ""));
                }

                for (JsonNode p : extractListNode(t.getT1())) {
                    out.add(mapPlaylist(ctx, p));
                }
                return out;
            });
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        return getJson(ctx, "/favorite-track/list?page=1&size=500")
            .flatMap(firstPage -> {
                Set<String> ids = new LinkedHashSet<>();
                JsonNode firstArr = extractListNode(firstPage);
                collectLikedIds(firstArr, ids);
                int total = firstPage.path("total").asInt(firstArr.size());
                if (total <= 500 || firstArr.isEmpty()) {
                    return Mono.just(Set.copyOf(ids));
                }
                int maxPage = Math.min(20, (total + 499) / 500);
                if (maxPage < 2) {
                    return Mono.just(Set.copyOf(ids));
                }
                return Flux.range(2, maxPage - 1)
                    .concatMap(pg -> getJson(ctx, "/favorite-track/list?page=" + pg + "&size=500"))
                    .doOnNext(pgNode -> collectLikedIds(extractListNode(pgNode), ids))
                    .then(Mono.fromSupplier(() -> Set.copyOf(ids)));
            });
    }

    @Override
    public Mono<List<AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int page = (safeOffset / safeLimit) + 1;
        return getJson(ctx, "/album/list?page=" + page + "&size=" + safeLimit + "&sort=newTrackAddedAt%2Cdesc")
            .map(d -> {
                List<AlbumSummary> out = new ArrayList<>();
                for (JsonNode a : extractListNode(d)) {
                    out.add(mapAlbum(ctx, a));
                }
                return out;
            });
    }

    @Override
    public Mono<List<Track>> getRecentTracks(CallerContext ctx, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        return getJson(ctx, "/play-history/list?page=1&size=" + safeLimit)
            .map(d -> mapTracks(ctx, extractListNode(d)));
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        String path = liked ? "/favorite-track/create" : "/favorite-track/delete";
        return postJson(ctx, path, Map.of("trackGUID", trackId)).then();
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        if (title == null || title.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist title is required"));
        }
        return postJson(ctx, "/playlist/create", Map.of("name", title.trim()))
            .map(d -> mapPlaylist(ctx, d.path("playlist").isObject() ? d.path("playlist") : d));
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        if (isVirtualPlaylistId(playlistId)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Virtual playlist cannot be deleted"));
        }
        return postJson(ctx, "/playlist/delete", Map.of("guid", playlistId)).then();
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        if (isVirtualPlaylistId(playlistId)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Virtual playlist cannot be modified"));
        }
        if (trackIds == null || trackIds.isEmpty()) return Mono.empty();
        return postJson(ctx, "/playlist/add-track", Map.of("guid", playlistId, "trackGUIDs", trackIds)).then();
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        if (isVirtualPlaylistId(playlistId)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Virtual playlist cannot be modified"));
        }
        if (trackIds == null || trackIds.isEmpty()) return Mono.empty();
        return postJson(ctx, "/playlist/remove-track", Map.of("guid", playlistId, "trackGUIDs", trackIds)).then();
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        requireAuth(ctx);
        boolean isCover = ref.kind() == ResourceKind.COVER;
        String url = isCover
            ? apiUrl(ctx.serverBaseUrl(), "/static/cover?coverId=" + enc(ref.itemId())
                + (sizeVariant != null && sizeVariant.matches("^\\d{2,4}$") ? "&size=" + sizeVariant : ""))
            : apiUrl(ctx.serverBaseUrl(), "/track/stream?guid=" + enc(ref.itemId()));
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Cookie", List.of("music-token=" + ctx.credentials().getOrDefault("musicToken", "")));
        headers.put("authx", List.of(buildAuthxHeader(url, null)));
        if (!isCover && rangeHeader != null && !rangeHeader.isBlank()) {
            headers.put("Range", List.of(rangeHeader));
        }
        if (!isCover && ifRangeHeader != null && !ifRangeHeader.isBlank()) {
            headers.put("If-Range", List.of(ifRangeHeader));
        }
        return Mono.just(new UpstreamMediaRequest("GET", url, headers, isCover, isCover ? MAX_COVER_BYTES : Long.MAX_VALUE));
    }

    public static String sha256Hex(String plain) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String randomDeviceId32Hex() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b);
    }

    static String buildAuthxHeader(String fullUrl, byte[] body, String nonce, long timestampMs) {
        URI uri = URI.create(fullUrl);
        String requestPath = uri.getRawPath();
        if (requestPath == null || requestPath.isEmpty()) {
            requestPath = "/";
        }
        String dataHash;
        if (body == null) {
            String canonicalQuery = canonicalizeQuery(uri.getRawQuery());
            dataHash = md5Hex(canonicalQuery.getBytes(StandardCharsets.UTF_8));
        } else {
            dataHash = md5Hex(body);
        }
        String signingText = AUTHX_PREFIX
            + "_" + requestPath
            + "_" + nonce
            + "_" + timestampMs
            + "_" + dataHash
            + "_" + MUSIC_API_KEY;
        String sign = md5Hex(signingText.getBytes(StandardCharsets.UTF_8));
        return "nonce=" + nonce + "&timestamp=" + timestampMs + "&sign=" + sign;
    }

    private String buildAuthxHeader(String fullUrl, byte[] body) {
        String nonce = String.valueOf(100_000 + RANDOM.nextInt(900_000));
        return buildAuthxHeader(fullUrl, body, nonce, clock.now().toEpochMilli());
    }

    private static String canonicalizeQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return "";
        List<String[]> pairs = new ArrayList<>();
        for (String part : rawQuery.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String rawK = eq >= 0 ? part.substring(0, eq) : part;
            String rawV = eq >= 0 ? part.substring(eq + 1) : "";
            String k = URLDecoder.decode(rawK, StandardCharsets.UTF_8);
            String v = URLDecoder.decode(rawV, StandardCharsets.UTF_8);
            if (k.isEmpty() || "undefined".equals(v) || "null".equals(v)) continue;
            pairs.add(new String[] { k, v });
        }
        pairs.sort(Comparator.comparing(p -> p[0]));
        return pairs.stream().map(p -> p[0] + "=" + p[1]).collect(Collectors.joining("&"));
    }

    private static String md5Hex(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Mono<JsonNode> getJson(CallerContext ctx, String suffix) {
        requireAuth(ctx);
        String url = apiUrl(ctx.serverBaseUrl(), suffix);
        Map<String, List<String>> headers = Map.of(
            "Accept", List.of("application/json"),
            "Cookie", List.of("music-token=" + ctx.credentials().getOrDefault("musicToken", "")),
            "authx", List.of(buildAuthxHeader(url, null)));
        return http.execute(SafeHttpClient.Request.get(url, headers, ctx.serverId()))
            .map(FnMusicProvider::parseEnvelope);
    }

    private Mono<JsonNode> postJson(CallerContext ctx, String suffix, Map<String, Object> body) {
        requireAuth(ctx);
        String url = apiUrl(ctx.serverBaseUrl(), suffix);
        byte[] payload = toJsonBytes(body);
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/json"),
            "Accept", List.of("application/json"),
            "Cookie", List.of("music-token=" + ctx.credentials().getOrDefault("musicToken", "")),
            "authx", List.of(buildAuthxHeader(url, payload)));
        return http.execute(SafeHttpClient.Request.post(url, headers, payload, ctx.serverId()))
            .map(FnMusicProvider::parseEnvelope);
    }

    private static JsonNode parseEnvelope(SafeHttpClient.Response resp) {
        if (resp.status() == 401) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "fnOS token invalid or expired (401)");
        }
        if (resp.status() == 403) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "fnOS forbidden (403)");
        }
        if (resp.status() == 404) {
            throw new MusicException(MusicErrorCode.NOT_FOUND, "fnOS resource not found (404)");
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "fnOS HTTP " + resp.status());
        }
        try {
            JsonNode root = MAPPER.readTree(resp.bodyUtf8());
            if (root.has("code") && root.get("code").isInt()) {
                int code = root.get("code").asInt();
                if (code != 0 && code != 200) {
                    if (code == 401 || code == 120001) {
                        throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "fnOS auth required (" + code + ")");
                    }
                    String msg = firstText(root, "msg", "message");
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, msg != null ? msg : "fnOS error " + code);
                }
            }
            return root.has("data") ? root.path("data") : root;
        } catch (MusicException me) {
            throw me;
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid fnOS JSON response", e);
        }
    }

    private static String extractMusicToken(SafeHttpClient.Response resp, JsonNode data) {
        for (String sc : resp.headerValues("Set-Cookie")) {
            String first = sc.split(";", 2)[0].trim();
            if (first.startsWith("music-token=")) {
                return first.substring("music-token=".length());
            }
        }
        return firstText(data, "userToken", "token", "musicToken", "accessToken");
    }

    private static PlaylistDetail buildVirtualPlaylistDetail(
        CallerContext ctx, String virtualId, String title, String description, JsonNode d, int safeOffset
    ) {
        List<Track> tracks = mapTracks(ctx, extractListNode(d));
        int total = d.path("total").asInt(tracks.size());
        ResourceRef cover = tracks.isEmpty() ? null : tracks.get(0).coverProxyRef();
        PlaylistSummary summary = new PlaylistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, virtualId),
            title,
            description,
            null,
            cover,
            "飞牛音乐",
            "",
            total,
            false,
            true,
            "");
        boolean hasMore = !tracks.isEmpty() && safeOffset + tracks.size() < total;
        return new PlaylistDetail(summary, tracks, hasMore, total);
    }

    private static void appendSuggestGroup(
        CallerContext ctx, List<SuggestItem> items, JsonNode arr, SearchScope scope, ResourceKind kind
    ) {
        if (arr == null || !arr.isArray()) return;
        for (JsonNode n : arr) {
            String text = n.isTextual() ? n.asText() : firstText(n, "title", "name", "keyword");
            if (text == null || text.isBlank()) continue;
            String id = n.isObject() ? firstText(n, "guid", "id") : null;
            ResourceRef ref = (id != null && !id.isBlank())
                ? new ResourceRef(ID, ctx.serverId(), kind, id)
                : null;
            items.add(new SuggestItem(text, scope, ref));
        }
    }

    private static void collectLikedIds(JsonNode arr, Set<String> ids) {
        if (arr == null || !arr.isArray()) return;
        for (JsonNode item : arr) {
            String id = null;
            if (item.isTextual()) {
                id = item.asText();
            } else if (item.isObject()) {
                JsonNode trackNode = unwrapTrackNode(item);
                id = firstText(trackNode, "guid", "trackGUID", "trackGuid", "id");
                if (id == null) {
                    id = firstText(item, "guid", "trackGUID", "trackGuid", "id");
                }
            }
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
        }
    }

    private static JsonNode pickPreferredLyric(JsonNode listNode, JsonNode pref) {
        if (pref != null && !pref.isMissingNode() && !pref.isNull()) {
            if (pref.isInt()) {
                int idx = pref.asInt();
                if (idx >= 0 && idx < listNode.size()) {
                    return listNode.get(idx);
                }
            } else if (pref.isTextual() && !pref.asText().isBlank()) {
                String wanted = pref.asText();
                for (JsonNode item : listNode) {
                    if (wanted.equals(firstText(item, "guid", "id", "lyricGuid", "name"))) {
                        return item;
                    }
                }
            }
        }
        return listNode.get(0);
    }

    private static List<ArtistSummary> mapArtists(CallerContext ctx, JsonNode artistsNode) {
        List<ArtistSummary> out = new ArrayList<>();
        if (artistsNode == null || !artistsNode.isArray()) return out;
        for (JsonNode a : artistsNode) {
            if (a.isTextual()) {
                String name = a.asText("").trim();
                if (!name.isEmpty()) {
                    out.add(new ArtistSummary(
                        new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, "unknown"),
                        name, null, null));
                }
                continue;
            }
            if (!a.isObject()) continue;
            String name = firstTextOr(a, "", "name", "title");
            String guid = firstTextOr(a, "unknown", "guid", "id");
            if (!name.isEmpty() || !"unknown".equals(guid)) {
                out.add(new ArtistSummary(
                    new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, guid),
                    name,
                    null,
                    coverRef(ctx, firstText(a, "coverId", "coverID", "cover"))));
            }
        }
        return out;
    }

    private static List<Track> mapTracks(CallerContext ctx, JsonNode arr) {
        List<Track> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                JsonNode trackNode = unwrapTrackNode(n);
                out.add(mapTrack(ctx, trackNode, n));
            }
        }
        return out;
    }

    private static Track mapTrack(CallerContext ctx, JsonNode n) {
        return mapTrack(ctx, n, n);
    }

    private static Track mapTrack(CallerContext ctx, JsonNode n, JsonNode wrapper) {
        String id = firstText(n, "guid", "id");
        List<ArtistSummary> artists = mapArtists(ctx, n.path("artists"));
        if (artists.isEmpty()) {
            String artistName = firstText(n, "artist", "artistName");
            if (artistName != null) {
                artists = List.of(new ArtistSummary(
                    new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, firstTextOr(n, "unknown", "artistGuid")),
                    artistName, null, null));
            }
        }

        ResourceRef directCover = coverRef(ctx, firstText(n, "coverId", "coverID", "cover", "albumCover"));
        AlbumSummary album = null;
        if (n.path("album").isObject()) {
            JsonNode al = n.path("album");
            String alId = firstTextOr(al, "unknown", "guid", "id");
            String alName = firstTextOr(al, "", "name", "title");
            ResourceRef alCover = coverRef(ctx, firstText(al, "coverId", "coverID", "cover"));
            album = new AlbumSummary(
                new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, alId),
                alName,
                null,
                alCover != null ? alCover : directCover,
                null);
        } else if (n.has("albumGuid") || firstText(n, "album", "albumName") != null) {
            String alId = firstTextOr(n, "unknown", "albumGuid");
            String alName = firstTextOr(n, "", "album", "albumName");
            album = new AlbumSummary(
                new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, alId),
                alName,
                null,
                directCover,
                null);
        }

        ResourceRef cover = directCover != null ? directCover : (album != null ? album.coverProxyRef() : null);
        long durMs = Math.max(0L, n.path("duration").asLong(0L));
        int accessStatus = n.has("accessStatus")
            ? n.path("accessStatus").asInt(0)
            : (wrapper != null && wrapper.has("accessStatus") ? wrapper.path("accessStatus").asInt(0) : 0);
        AvailabilityHint availability = accessStatus != 0 ? AvailabilityHint.UNAVAILABLE : AvailabilityHint.FREE_FULL;

        return new Track(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, id == null ? "unknown" : id),
            firstTextOr(n, "", "title", "name"),
            artists,
            album,
            durMs,
            null,
            cover,
            false,
            availability,
            Map.of());
    }

    private static AlbumSummary mapAlbum(CallerContext ctx, JsonNode a) {
        return new AlbumSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, firstTextOr(a, "unknown", "guid", "id")),
            firstTextOr(a, "", "title", "name"),
            null,
            coverRef(ctx, firstText(a, "coverId", "coverID", "cover")),
            null);
    }

    private static PlaylistSummary mapPlaylist(CallerContext ctx, JsonNode p) {
        return new PlaylistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, firstTextOr(p, "unknown", "guid", "id")),
            firstTextOr(p, "", "title", "name"),
            p.path("description").asText(""),
            null,
            coverRef(ctx, firstText(p, "coverId", "coverID", "cover")),
            "",
            "",
            p.path("trackCount").asInt(p.path("count").asInt(0)),
            true,
            true,
            p.path("updatedAt").asText(""));
    }

    private static List<ArtistSummary> collectUniqueTrackArtists(List<Track> tracks) {
        Map<String, ArtistSummary> seen = new LinkedHashMap<>();
        for (Track track : tracks) {
            for (ArtistSummary artist : track.artists()) {
                String id = artist.ref() != null ? artist.ref().itemId() : null;
                String key = (id != null && !id.isBlank() && !"unknown".equals(id))
                    ? id
                    : (artist.name() == null ? "" : artist.name());
                if (!key.isEmpty()) {
                    seen.putIfAbsent(key, artist);
                }
            }
        }
        return List.copyOf(seen.values());
    }

    private static ResourceRef firstTrackCover(CallerContext ctx, JsonNode listNode) {
        if (listNode == null || !listNode.isArray() || listNode.isEmpty()) return null;
        JsonNode first = listNode.get(0);
        Track t = mapTrack(ctx, unwrapTrackNode(first), first);
        return t.coverProxyRef();
    }

    private static JsonNode unwrapTrackNode(JsonNode n) {
        return (n != null && n.isObject() && n.path("track").isObject()) ? n.path("track") : n;
    }

    private static JsonNode extractListNode(JsonNode d) {
        if (d == null || d.isNull() || d.isMissingNode()) return MAPPER.createArrayNode();
        if (d.isArray()) return d;
        if (d.path("list").isArray()) return d.path("list");
        if (d.path("items").isArray()) return d.path("items");
        if (d.path("tracks").isArray()) return d.path("tracks");
        return MAPPER.createArrayNode();
    }

    private static String inferAudioMime(String fmt) {
        return switch (fmt) {
            case "flac" -> "audio/flac";
            case "mp3", "mpeg" -> "audio/mpeg";
            case "m4a", "aac", "alac", "mp4" -> "audio/mp4";
            case "ogg", "vorbis", "opus" -> "audio/ogg";
            case "wav" -> "audio/wav";
            case "dsf", "dff" -> "audio/x-dsf";
            case "ape" -> "audio/x-ape";
            case "wma" -> "audio/x-ms-wma";
            default -> "audio/mpeg";
        };
    }

    private static boolean isVirtualPlaylistId(String playlistId) {
        return VIRTUAL_ALL_TRACKS_ID.equals(playlistId) || VIRTUAL_FAVORITES_ID.equals(playlistId);
    }

    private static boolean isAuthFailure(Throwable t) {
        if (t instanceof MusicException me) {
            return me.errorCode() == MusicErrorCode.REBIND_REQUIRED
                || me.errorCode() == MusicErrorCode.AUTH_REQUIRED;
        }
        return false;
    }

    private static ResourceRef coverRef(CallerContext ctx, String coverId) {
        return (coverId == null || coverId.isBlank()) ? null
            : new ResourceRef(ID, ctx.serverId(), ResourceKind.COVER, coverId);
    }

    private static void requireAuth(CallerContext ctx) {
        if (ctx.identityKind() != IdentityKind.USER || ctx.serverId() == null || ctx.serverBaseUrl() == null) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "fnOS requires authenticated personal binding");
        }
    }

    private static String apiUrl(String baseUrl, String suffix) {
        String clean = baseUrl == null ? "" : baseUrl.trim();
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.endsWith("/music")) {
            return clean + "/api/v1" + suffix;
        }
        return clean + API_PREFIX + suffix;
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return null;
        for (String k : keys) {
            JsonNode v = node.path(k);
            if (v.isTextual() && !v.asText().isBlank()) return v.asText();
        }
        return null;
    }

    private static String firstTextOr(JsonNode node, String fallback, String... keys) {
        String found = firstText(node, keys);
        return found != null ? found : fallback;
    }

    private static byte[] toJsonBytes(Object o) {
        try {
            return MAPPER.writeValueAsBytes(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private static String require(Map<String, String> input, String key) {
        String v = input == null ? null : input.get(key);
        if (v == null || v.isBlank()) throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing field: " + key);
        return v.trim();
    }
}
