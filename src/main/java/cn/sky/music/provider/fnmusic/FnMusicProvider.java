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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 飞牛音乐（fnOS）独立洁净室 MIT HTTP 客户端实现（仅依赖 {@code cn.sky.music.spi}）。
 * <p>
 * 严格基于公开 {@code /music/api/v1/} HTTP 协议编写，不复制任何 AGPL 源码：
 * <ul>
 *   <li>纯私有 NAS 源（{@link AccessModel#ACCOUNT_ONLY}，无发现/推荐页，未登录不可搜索）；</li>
 *   <li>密码登录使用 SHA-256 十六进制摘要 + 32 位小写 hex 持久 {@code deviceId}；</li>
 *   <li>全部音频与封面强制走 {@link SameOriginMediaRef} 同源受控代理；</li>
 *   <li>歌词子项字段标注 {@code unverifiedFormat=true}，待 P4 真机实测确认。</li>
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
    private static final String API_PREFIX = "/music/api/v1";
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
        return reactor.core.publisher.Flux.fromIterable(trackIds)
            .concatMap(id -> getJson(ctx, "/track/metadata?guid=" + enc(id))
                .map(d -> mapTrack(ctx, d)))
            .collectList();
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return getJson(ctx, "/album/detail?guid=" + enc(albumId))
            .map(d -> {
                AlbumSummary summary = mapAlbum(ctx, d);
                List<Track> tracks = mapTracks(ctx, d.has("tracks") ? d.path("tracks") : d.path("list"));
                return new AlbumDetail(summary, List.of(), d.path("description").asText(""), tracks);
            });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return getJson(ctx, "/artist/detail?guid=" + enc(artistId))
            .map(d -> {
                ArtistSummary summary = new ArtistSummary(
                    new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, d.path("guid").asText(artistId)),
                    d.path("name").asText(""), null, coverRef(ctx, d.path("cover").asText(d.path("coverId").asText(null))));
                List<Track> tracks = mapTracks(ctx, d.path("tracks"));
                List<AlbumSummary> albums = new ArrayList<>();
                for (JsonNode a : d.path("albums")) albums.add(mapAlbum(ctx, a));
                return new ArtistDetail(summary, d.path("bio").asText(""), tracks, albums);
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return getJson(ctx, "/playlist/detail?guid=" + enc(playlistId) + "&offset=" + safeOffset + "&limit=" + safeLimit)
            .map(d -> {
                PlaylistSummary summary = mapPlaylist(ctx, d);
                List<Track> tracks = mapTracks(ctx, d.has("tracks") ? d.path("tracks") : d.path("list"));
                int total = d.path("total").asInt(tracks.size());
                return new PlaylistDetail(summary, tracks, safeOffset + tracks.size() < total, total);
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
        String seg = switch (scope) {
            case TRACK -> "track";
            case ALBUM -> "album";
            case ARTIST -> "artist";
            case PLAYLIST -> "playlist";
        };
        return getJson(ctx, "/search/" + seg + "?keyword=" + enc(query) + "&offset=" + safeOffset + "&limit=" + safeLimit)
            .map(d -> {
                JsonNode arr = d.has("list") ? d.path("list") : d.path("items");
                int total = d.path("total").asInt(arr.size());
                return switch (scope) {
                    case TRACK -> {
                        List<Track> items = mapTracks(ctx, arr);
                        yield new SearchResult(scope, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total), null, null, null);
                    }
                    case ALBUM -> {
                        List<AlbumSummary> items = new ArrayList<>();
                        for (JsonNode a : arr) items.add(mapAlbum(ctx, a));
                        yield new SearchResult(scope, null, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total), null, null);
                    }
                    case ARTIST -> {
                        List<ArtistSummary> items = new ArrayList<>();
                        for (JsonNode ar : arr) {
                            items.add(new ArtistSummary(
                                new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, ar.path("guid").asText()),
                                ar.path("name").asText(""), null, coverRef(ctx, ar.path("coverId").asText(null))));
                        }
                        yield new SearchResult(scope, null, null, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total), null);
                    }
                    case PLAYLIST -> {
                        List<PlaylistSummary> items = new ArrayList<>();
                        for (JsonNode p : arr) items.add(mapPlaylist(ctx, p));
                        yield new SearchResult(scope, null, null, null, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total));
                    }
                };
            });
    }

    @Override
    public Mono<List<SuggestItem>> suggest(CallerContext ctx, String query) {
        return getJson(ctx, "/search/suggest?keyword=" + enc(query))
            .map(d -> {
                List<SuggestItem> items = new ArrayList<>();
                JsonNode arr = d.isArray() ? d : d.path("list");
                for (JsonNode n : arr) {
                    String text = n.isTextual() ? n.asText() : n.path("keyword").asText(n.path("title").asText(""));
                    if (!text.isEmpty()) items.add(new SuggestItem(text, SearchScope.TRACK, null));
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
                String fmt = d.path("format").asText(d.path("codec").asText("flac")).toLowerCase();
                String mime = d.path("mimeType").asText("flac".equals(fmt) ? "audio/flac" : "audio/mpeg");
                return new PlayResolution(
                    PlayStatus.FULL,
                    new SameOriginMediaRef(mediaRef, mime, true),
                    null,
                    "original",
                    "original",
                    fmt,
                    fmt,
                    d.path("bitrate").asLong(0L),
                    null,
                    clock.now().plus(Duration.ofMinutes(15)),
                    ctx.identityKind(),
                    null);
            });
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        return getJson(ctx, "/lyric/list?guid=" + enc(trackId))
            .map(d -> {
                // 公开协议仍标注歌词子项字段待实机确认，保留多候选字段兜底并标 unverifiedFormat=true
                List<LyricTrack> tracks = new ArrayList<>();
                String raw = firstText(d, "content", "lyric", "lrc", "text");
                if (raw == null && d.path("list").isArray() && !d.path("list").isEmpty()) {
                    JsonNode first = d.path("list").get(0);
                    raw = firstText(first, "content", "lyric", "lrc", "text");
                    if (raw == null && first.isObject()) {
                        raw = first.toString();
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
        return http.execute(SafeHttpClient.Request.post(url,
            Map.of("Content-Type", List.of("application/json"), "Accept", List.of("application/json")),
            payload, serverId))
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
        return getJson(ctx, "/playlist/list")
            .map(d -> {
                List<PlaylistSummary> out = new ArrayList<>();
                JsonNode arr = d.isArray() ? d : (d.has("list") ? d.path("list") : d.path("items"));
                for (JsonNode p : arr) out.add(mapPlaylist(ctx, p));
                return out;
            });
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        return getJson(ctx, "/favorite-track/list")
            .map(d -> {
                Set<String> ids = new LinkedHashSet<>();
                JsonNode arr = d.isArray() ? d : (d.has("list") ? d.path("list") : d.path("items"));
                for (JsonNode item : arr) {
                    String id = item.isTextual() ? item.asText() : firstText(item, "guid", "trackGuid", "id");
                    if (id != null && !id.isEmpty()) ids.add(id);
                }
                return Set.copyOf(ids);
            });
    }

    @Override
    public Mono<List<Track>> getRecentTracks(CallerContext ctx, int limit) {
        return getJson(ctx, "/play-history/list?limit=" + Math.max(1, Math.min(limit, 200)))
            .map(d -> mapTracks(ctx, d.isArray() ? d : d.path("list")));
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        String path = liked ? "/favorite-track/create" : "/favorite-track/delete";
        return postJson(ctx, path, Map.of("guid", trackId)).then();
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

    private Mono<JsonNode> getJson(CallerContext ctx, String suffix) {
        requireAuth(ctx);
        String url = apiUrl(ctx.serverBaseUrl(), suffix);
        Map<String, List<String>> headers = Map.of(
            "Accept", List.of("application/json"),
            "Cookie", List.of("music-token=" + ctx.credentials().getOrDefault("musicToken", "")));
        return http.execute(SafeHttpClient.Request.get(url, headers, ctx.serverId()))
            .map(FnMusicProvider::parseEnvelope);
    }

    private Mono<JsonNode> postJson(CallerContext ctx, String suffix, Map<String, Object> body) {
        requireAuth(ctx);
        String url = apiUrl(ctx.serverBaseUrl(), suffix);
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/json"),
            "Accept", List.of("application/json"),
            "Cookie", List.of("music-token=" + ctx.credentials().getOrDefault("musicToken", "")));
        return http.execute(SafeHttpClient.Request.post(url, headers, toJsonBytes(body), ctx.serverId()))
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
                    if (code == 401) throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "fnOS auth required");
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

    private static List<Track> mapTracks(CallerContext ctx, JsonNode arr) {
        List<Track> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) out.add(mapTrack(ctx, n));
        }
        return out;
    }

    private static Track mapTrack(CallerContext ctx, JsonNode n) {
        String id = firstText(n, "guid", "id");
        ResourceRef cover = coverRef(ctx, firstText(n, "coverId", "cover", "albumCover"));
        String artistName = firstText(n, "artist", "artistName");
        List<ArtistSummary> artists = artistName != null
            ? List.of(new ArtistSummary(new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST,
                n.path("artistGuid").asText("unknown")), artistName, null, null))
            : List.of();
        long dur = n.path("duration").asLong(0L);
        long durMs = dur > 10_000L ? dur : dur * 1000L;
        return new Track(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, id == null ? "unknown" : id),
            n.path("title").asText(n.path("name").asText("")),
            artists,
            n.has("albumGuid") ? new AlbumSummary(new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, n.path("albumGuid").asText()),
                n.path("album").asText(""), null, cover, null) : null,
            durMs,
            null,
            cover,
            false,
            AvailabilityHint.FREE_FULL,
            Map.of());
    }

    private static AlbumSummary mapAlbum(CallerContext ctx, JsonNode a) {
        return new AlbumSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, a.path("guid").asText(a.path("id").asText("unknown"))),
            a.path("title").asText(a.path("name").asText("")),
            null,
            coverRef(ctx, firstText(a, "coverId", "cover")),
            null);
    }

    private static PlaylistSummary mapPlaylist(CallerContext ctx, JsonNode p) {
        return new PlaylistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, p.path("guid").asText(p.path("id").asText("unknown"))),
            p.path("title").asText(p.path("name").asText("")),
            p.path("description").asText(""),
            null,
            coverRef(ctx, firstText(p, "coverId", "cover")),
            "",
            "",
            p.path("trackCount").asInt(p.path("count").asInt(0)),
            true,
            true,
            p.path("updatedAt").asText(""));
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
