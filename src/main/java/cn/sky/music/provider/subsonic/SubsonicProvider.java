package cn.sky.music.provider.subsonic;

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
 * OpenSubsonic / Navidrome 产品级音源实现（MIT，仅依赖 {@code cn.sky.music.spi}）。
 * <ul>
 *   <li>支持标准 MD5 {@code salt + token} 与 OpenSubsonic {@code apiKey} 认证；</li>
 *   <li>保留同名可重复多值参数顺序（如 {@code updatePlaylist} 的重复 {@code songIdToAdd} / {@code songIndexToRemove}）；</li>
 *   <li>{@code getPlaylists} 查询本人时<b>严格省略 {@code username} 参数</b>（上游规范：带该参数即要求 {@code adminRole}）；</li>
 *   <li>所有音频与封面一律通过 {@link SameOriginMediaRef} 经 Halo 同源受控代理交付，绝不向浏览器暴露凭据；</li>
 *   <li>支持独立只读 Showcase 展示账号（{@link AccessModel#ACCOUNT_ONLY_WITH_SHOWCASE}）；</li>
 *   <li>Navidrome {@code v0.65.0} 将 {@code hls}/{@code getCaptions} 映射为 {@code 410 GONE}。</li>
 * </ul>
 */
@Component
public class SubsonicProvider implements
    MusicProvider,
    MusicProvider.CatalogCapability,
    MusicProvider.SearchCapability,
    MusicProvider.PlaybackCapability,
    MusicProvider.LyricsCapability,
    MusicProvider.AuthCapability,
    MusicProvider.LibraryReadCapability,
    MusicProvider.LibraryWriteCapability,
    MusicProvider.MediaProxyCapability {

    public static final String ID = "subsonic";
    private static final String CLIENT_NAME = "halo-music";
    private static final String API_VERSION = "1.16.1";
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ProviderDescriptor DESCRIPTOR = new ProviderDescriptor(
        ID,
        "OpenSubsonic / Navidrome",
        new Badge("S", "#2563EB"),
        20,
        ProviderDescriptor.SURFACE_AUDIO,
        AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE,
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
            new AuthFlowDescriptor("password", AuthFlowKind.SERVER_FORM, "账号与密码（MD5 Token）", true, true, List.of("username", "password")),
            new AuthFlowDescriptor("apikey", AuthFlowKind.SERVER_FORM, "OpenSubsonic API Key", true, true, List.of("apiKey"))
        ),
        Set.of("lrc", "plain"),
        false,
        List.of()
    );

    private final SafeHttpClient http;
    private final MusicClock clock;

    public SubsonicProvider(SafeHttpClient http, MusicClock clock) {
        this.http = http;
        this.clock = clock;
    }

    @Override
    public ProviderDescriptor descriptor() {
        return DESCRIPTOR;
    }

    /** 有序可重复键值对，绝不使用单值 Map 吞掉同名参数。 */
    public record Param(String key, String value) {
    }

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        return reactor.core.publisher.Flux.fromIterable(trackIds)
            .concatMap(id -> callGet(ctx, "getSong", List.of(new Param("id", id)))
                .map(r -> mapTrack(ctx, r.path("song"))))
            .collectList();
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return callGet(ctx, "getAlbum", List.of(new Param("id", albumId)))
            .map(r -> {
                JsonNode al = r.path("album");
                AlbumSummary summary = mapAlbum(ctx, al);
                List<ArtistSummary> artists = al.has("artistId")
                    ? List.of(new ArtistSummary(new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, al.path("artistId").asText()),
                        al.path("artist").asText(""), null, null))
                    : List.of();
                List<Track> songs = new ArrayList<>();
                for (JsonNode s : al.path("song")) songs.add(mapTrack(ctx, s));
                return new AlbumDetail(summary, artists, "", songs);
            });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return callGet(ctx, "getArtist", List.of(new Param("id", artistId)))
            .map(r -> {
                JsonNode ar = r.path("artist");
                ResourceRef cover = ar.has("coverArt") ? coverRef(ctx, ar.path("coverArt").asText()) : null;
                ArtistSummary summary = new ArtistSummary(
                    new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, ar.path("id").asText(artistId)),
                    ar.path("name").asText(""), null, cover);
                List<AlbumSummary> albums = new ArrayList<>();
                for (JsonNode al : ar.path("album")) albums.add(mapAlbum(ctx, al));
                return new ArtistDetail(summary, "", List.of(), albums);
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return callGet(ctx, "getPlaylist", List.of(new Param("id", playlistId)))
            .map(r -> {
                JsonNode pl = r.path("playlist");
                PlaylistSummary summary = mapPlaylist(ctx, pl);
                JsonNode entries = pl.path("entry");
                int total = entries.size();
                List<Track> page = new ArrayList<>();
                for (int i = safeOffset; i < Math.min(total, safeOffset + safeLimit); i++) {
                    page.add(mapTrack(ctx, entries.get(i)));
                }
                return new PlaylistDetail(summary, page, safeOffset + page.size() < total, total);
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
        List<Param> params = new ArrayList<>();
        params.add(new Param("query", query));
        params.add(new Param("songCount", scope == SearchScope.TRACK ? String.valueOf(safeLimit) : "0"));
        params.add(new Param("songOffset", String.valueOf(safeOffset)));
        params.add(new Param("albumCount", scope == SearchScope.ALBUM ? String.valueOf(safeLimit) : "0"));
        params.add(new Param("albumOffset", String.valueOf(safeOffset)));
        params.add(new Param("artistCount", scope == SearchScope.ARTIST ? String.valueOf(safeLimit) : "0"));
        params.add(new Param("artistOffset", String.valueOf(safeOffset)));
        if (ctx.musicFolderId() != null && !ctx.musicFolderId().isBlank()) {
            params.add(new Param("musicFolderId", ctx.musicFolderId()));
        }
        return callGet(ctx, "search3", params).map(r -> {
            JsonNode sr = r.path("searchResult3");
            return switch (scope) {
                case TRACK -> {
                    List<Track> items = new ArrayList<>();
                    for (JsonNode s : sr.path("song")) items.add(mapTrack(ctx, s));
                    yield new SearchResult(scope, new PageResult<>(items, safeOffset, safeLimit, safeOffset + items.size(), items.size() == safeLimit), null, null, null);
                }
                case ALBUM -> {
                    List<AlbumSummary> items = new ArrayList<>();
                    for (JsonNode a : sr.path("album")) items.add(mapAlbum(ctx, a));
                    yield new SearchResult(scope, null, new PageResult<>(items, safeOffset, safeLimit, safeOffset + items.size(), items.size() == safeLimit), null, null);
                }
                case ARTIST -> {
                    List<ArtistSummary> items = new ArrayList<>();
                    for (JsonNode ar : sr.path("artist")) {
                        items.add(new ArtistSummary(
                            new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, ar.path("id").asText()),
                            ar.path("name").asText(""), null,
                            ar.has("coverArt") ? coverRef(ctx, ar.path("coverArt").asText()) : null));
                    }
                    yield new SearchResult(scope, null, null, new PageResult<>(items, safeOffset, safeLimit, safeOffset + items.size(), items.size() == safeLimit), null);
                }
                case PLAYLIST -> new SearchResult(scope, null, null, null, new PageResult<>(List.of(), safeOffset, safeLimit, 0, false));
            };
        });
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        requireServerAndAuth(ctx);
        ResourceRef mediaRef = new ResourceRef(ID, ctx.serverId(), ResourceKind.MEDIA, trackId);
        // 所有含凭据/可撤权 Subsonic 媒体强制走同源 Halo 受控代理（绝不泄漏 token/apiKey 给浏览器）
        return callGet(ctx, "getSong", List.of(new Param("id", trackId)))
            .map(r -> {
                JsonNode song = r.path("song");
                String suffix = song.path("suffix").asText("mp3");
                String contentType = song.path("contentType").asText("audio/mpeg");
                long br = song.path("bitRate").asLong(0L) * 1000L;
                return new PlayResolution(
                    PlayStatus.FULL,
                    new SameOriginMediaRef(mediaRef, contentType, true),
                    null,
                    requestedQuality == null ? "original" : requestedQuality,
                    "original",
                    suffix,
                    suffix,
                    br,
                    null,
                    clock.now().plus(Duration.ofMinutes(15)),
                    ctx.identityKind(),
                    null);
            });
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        return callGet(ctx, "getLyricsBySongId", List.of(new Param("id", trackId)))
            .map(r -> {
                List<LyricTrack> tracks = new ArrayList<>();
                for (JsonNode sl : r.path("lyricsList").path("structuredLyrics")) {
                    String lang = sl.path("lang").asText("und");
                    boolean synced = sl.path("synced").asBoolean(false);
                    StringBuilder content = new StringBuilder();
                    StringBuilder plain = new StringBuilder();
                    for (JsonNode line : sl.path("line")) {
                        String val = line.path("value").asText("");
                        if (synced && line.has("start")) {
                            content.append(formatLrcTimestamp(line.path("start").asLong())).append(val).append('\n');
                        } else {
                            content.append(val).append('\n');
                        }
                        plain.append(val).append('\n');
                    }
                    tracks.add(new LyricTrack(lang, "main", synced ? "lrc" : "plain", "1",
                        synced ? "ms" : "line", content.toString(), plain.toString().trim()));
                }
                return new LyricDocument(new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, trackId), false, false, tracks);
            })
            .onErrorResume(MusicException.class, e -> e.errorCode() == MusicErrorCode.GONE || e.errorCode() == MusicErrorCode.NOT_FOUND
                ? Mono.just(new LyricDocument(new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, trackId), false, false, List.of()))
                : Mono.error(e));
    }

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        if (serverId == null || serverBaseUrl == null || serverBaseUrl.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "serverId and serverBaseUrl are required"));
        }
        return Mono.just(new AuthStartResult(flowId, null, null, null, false, true,
            clock.now().plus(Duration.ofMinutes(5)), Map.of("serverId", serverId), "请填写 OpenSubsonic 凭据"));
    }

    @Override
    public Mono<AuthConfirmResult> confirmAuth(
        String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        Map<String, String> creds = new LinkedHashMap<>();
        if ("apikey".equals(flowId)) {
            String apiKey = require(input, "apiKey");
            creds.put("authType", "apiKey");
            creds.put("apiKey", apiKey);
        } else if ("password".equals(flowId)) {
            creds.put("authType", "password");
            creds.put("username", require(input, "username"));
            creds.put("password", require(input, "password"));
        } else {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported flow: " + flowId));
        }
        CallerContext temp = CallerContext.user("pending", "pending", serverId, serverBaseUrl, null, creds, Map.of());
        return callGet(temp, "ping", List.of())
            .then(Mono.defer(() -> getProfile(temp)))
            .map(profile -> new AuthConfirmResult(profile.accountId(), profile, creds, Map.of(), false, false, null));
    }

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        String userHint = ctx.credentials().get("username");
        List<Param> params = userHint != null && !userHint.isBlank() ? List.of(new Param("username", userHint)) : List.of();
        return callGet(ctx, "getUser", params)
            .map(r -> {
                JsonNode u = r.path("user");
                String username = u.path("username").asText(userHint != null ? userHint : "apiKey-user");
                return new UserProfile(username, username, null, false,
                    Map.of("adminRole", String.valueOf(u.path("adminRole").asBoolean(false))));
            });
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        // 上游规范 getplaylists.md:18：发送 username 参数（即使等于本人）均要求 adminRole，故查询本人必须省略！
        return callGet(ctx, "getPlaylists", List.of())
            .map(r -> {
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode p : r.path("playlists").path("playlist")) out.add(mapPlaylist(ctx, p));
                return out;
            });
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        List<Param> params = ctx.musicFolderId() != null && !ctx.musicFolderId().isBlank()
            ? List.of(new Param("musicFolderId", ctx.musicFolderId())) : List.of();
        return callGet(ctx, "getStarred2", params)
            .map(r -> {
                Set<String> ids = new LinkedHashSet<>();
                for (JsonNode s : r.path("starred2").path("song")) ids.add(s.path("id").asText());
                return Set.copyOf(ids);
            });
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        return callGet(ctx, liked ? "star" : "unstar", List.of(new Param("id", trackId))).then();
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        return callPostForm(ctx, "createPlaylist", List.of(new Param("name", title)))
            .map(r -> mapPlaylist(ctx, r.path("playlist")));
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        return callGet(ctx, "deletePlaylist", List.of(new Param("id", playlistId))).then();
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        List<Param> params = new ArrayList<>();
        params.add(new Param("playlistId", playlistId));
        for (String id : trackIds) {
            params.add(new Param("songIdToAdd", id));
        }
        return callPostForm(ctx, "updatePlaylist", params).then();
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        if (indices == null || indices.isEmpty()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Subsonic updatePlaylist requires songIndexToRemove"));
        }
        List<Param> params = new ArrayList<>();
        params.add(new Param("playlistId", playlistId));
        for (Integer idx : indices) {
            params.add(new Param("songIndexToRemove", String.valueOf(idx)));
        }
        return callPostForm(ctx, "updatePlaylist", params).then();
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        requireServerAndAuth(ctx);
        boolean isCover = ref.kind() == ResourceKind.COVER;
        String endpoint = isCover ? "getCoverArt" : "stream";
        List<Param> params = new ArrayList<>();
        params.add(new Param("id", ref.itemId()));
        if (isCover && sizeVariant != null && sizeVariant.matches("^\\d{2,4}$")) {
            params.add(new Param("size", sizeVariant));
        }
        String url = buildRestUrl(ctx, endpoint, buildAuthParams(ctx, params));
        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (!isCover && rangeHeader != null && !rangeHeader.isBlank()) {
            headers.put("Range", List.of(rangeHeader));
        }
        if (!isCover && ifRangeHeader != null && !ifRangeHeader.isBlank()) {
            headers.put("If-Range", List.of(ifRangeHeader));
        }
        return Mono.just(new UpstreamMediaRequest("GET", url, headers, isCover, isCover ? MAX_COVER_BYTES : Long.MAX_VALUE));
    }

    /** 构建包含认证与有序可重复参数的查询串（同时支持单元测试直接校验重复参数顺序）。 */
    public static String encodeOrderedParams(List<Param> params) {
        StringBuilder sb = new StringBuilder();
        for (Param p : params) {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(URLEncoder.encode(p.key(), StandardCharsets.UTF_8))
                .append('=')
                .append(URLEncoder.encode(p.value() == null ? "" : p.value(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private Mono<JsonNode> callGet(CallerContext ctx, String endpoint, List<Param> extra) {
        requireServerAndAuth(ctx);
        String url = buildRestUrl(ctx, endpoint, buildAuthParams(ctx, extra));
        return http.execute(SafeHttpClient.Request.get(url, Map.of("Accept", List.of("application/json")), ctx.serverId()))
            .map(SubsonicProvider::parseSubsonicJson);
    }

    private Mono<JsonNode> callPostForm(CallerContext ctx, String endpoint, List<Param> extra) {
        requireServerAndAuth(ctx);
        String base = trimTrailingSlash(ctx.serverBaseUrl()) + "/rest/" + endpoint + ".view";
        byte[] body = encodeOrderedParams(buildAuthParams(ctx, extra)).getBytes(StandardCharsets.UTF_8);
        return http.execute(SafeHttpClient.Request.post(base,
            Map.of("Content-Type", List.of("application/x-www-form-urlencoded"), "Accept", List.of("application/json")),
            body, ctx.serverId()))
            .map(SubsonicProvider::parseSubsonicJson);
    }

    private static List<Param> buildAuthParams(CallerContext ctx, List<Param> extra) {
        List<Param> all = new ArrayList<>();
        String authType = ctx.credentials().getOrDefault("authType", "password");
        if ("apiKey".equals(authType)) {
            all.add(new Param("apiKey", ctx.credentials().getOrDefault("apiKey", "")));
        } else {
            String salt = randomSalt();
            String token = md5Hex(ctx.credentials().getOrDefault("password", "") + salt);
            all.add(new Param("u", ctx.credentials().getOrDefault("username", "")));
            all.add(new Param("t", token));
            all.add(new Param("s", salt));
        }
        all.add(new Param("v", API_VERSION));
        all.add(new Param("c", CLIENT_NAME));
        all.add(new Param("f", "json"));
        all.addAll(extra);
        return all;
    }

    private static String buildRestUrl(CallerContext ctx, String endpoint, List<Param> params) {
        return trimTrailingSlash(ctx.serverBaseUrl()) + "/rest/" + endpoint + ".view?" + encodeOrderedParams(params);
    }

    private static JsonNode parseSubsonicJson(SafeHttpClient.Response resp) {
        if (resp.status() == 410) {
            throw new MusicException(MusicErrorCode.GONE, "OpenSubsonic endpoint unsupported (410 Gone)");
        }
        if (resp.status() == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "Subsonic rate limited");
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Subsonic server HTTP " + resp.status());
        }
        final JsonNode envelope;
        try {
            envelope = MAPPER.readTree(resp.bodyUtf8()).path("subsonic-response");
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid Subsonic JSON response", e);
        }
        if ("failed".equalsIgnoreCase(envelope.path("status").asText())) {
            int code = envelope.path("error").path("code").asInt(0);
            String msg = envelope.path("error").path("message").asText("Subsonic error");
            if (code == 40 || code == 41 || code == 42 || code == 43 || code == 44) {
                throw new MusicException(MusicErrorCode.REBIND_REQUIRED, msg);
            }
            if (code == 50) throw new MusicException(MusicErrorCode.FORBIDDEN, msg);
            if (code == 70) throw new MusicException(MusicErrorCode.NOT_FOUND, msg);
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, msg + " (code=" + code + ")");
        }
        return envelope;
    }

    private static Track mapTrack(CallerContext ctx, JsonNode s) {
        String id = s.path("id").asText();
        ResourceRef cover = s.has("coverArt") ? coverRef(ctx, s.path("coverArt").asText()) : null;
        AlbumSummary album = s.has("albumId")
            ? new AlbumSummary(new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, s.path("albumId").asText()),
                s.path("album").asText(""), null, cover, null)
            : null;
        List<ArtistSummary> artists = s.has("artist")
            ? List.of(new ArtistSummary(
                new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, s.path("artistId").asText("unknown")),
                s.path("artist").asText(""), null, null))
            : List.of();
        return new Track(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, id),
            s.path("title").asText(""),
            artists,
            album,
            s.path("duration").asLong(0L) * 1000L,
            null,
            cover,
            false,
            AvailabilityHint.FREE_FULL,
            Map.of());
    }

    private static AlbumSummary mapAlbum(CallerContext ctx, JsonNode al) {
        return new AlbumSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, al.path("id").asText()),
            al.path("name").asText(al.path("title").asText("")),
            null,
            al.has("coverArt") ? coverRef(ctx, al.path("coverArt").asText()) : null,
            null);
    }

    private static PlaylistSummary mapPlaylist(CallerContext ctx, JsonNode pl) {
        return new PlaylistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, pl.path("id").asText()),
            pl.path("name").asText(""),
            pl.path("comment").asText(""),
            null,
            pl.has("coverArt") ? coverRef(ctx, pl.path("coverArt").asText()) : null,
            pl.path("owner").asText(""),
            pl.path("owner").asText(""),
            pl.path("songCount").asInt(0),
            ctx.credentials().getOrDefault("username", "").equals(pl.path("owner").asText()),
            !pl.path("public").asBoolean(false),
            pl.path("changed").asText(""));
    }

    private static ResourceRef coverRef(CallerContext ctx, String coverArtId) {
        return (coverArtId == null || coverArtId.isBlank()) ? null
            : new ResourceRef(ID, ctx.serverId(), ResourceKind.COVER, coverArtId);
    }

    private static void requireServerAndAuth(CallerContext ctx) {
        if (ctx.identityKind() == IdentityKind.GUEST || ctx.serverId() == null || ctx.serverBaseUrl() == null) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "OpenSubsonic requires server binding or Showcase account");
        }
    }

    private static String randomSalt() {
        byte[] b = new byte[8];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b);
    }

    private static String md5Hex(String s) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String formatLrcTimestamp(long ms) {
        long safe = Math.max(0L, ms);
        long min = safe / 60_000L;
        long sec = (safe % 60_000L) / 1000L;
        long rem = safe % 1000L;
        return String.format("[%02d:%02d.%03d]", min, sec, rem);
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String require(Map<String, String> input, String key) {
        String v = input == null ? null : input.get(key);
        if (v == null || v.isBlank()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing field: " + key);
        }
        return v.trim();
    }
}
