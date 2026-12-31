package cn.sky.music.provider.fnmusic;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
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
import cn.sky.music.spi.model.MusicModels.CollectionMetadata;
import cn.sky.music.spi.model.MusicModels.LikedTracks;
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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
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
    private static final int FAVORITE_PAGE_SIZE = 100;
    private static final int MAX_FAVORITE_PAGES = 100;
    private static final int PLAYLIST_REMOVAL_PAGE_SIZE = 100;
    private static final int MAX_PLAYLIST_PAGES_WITHOUT_TOTAL = 100;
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

    private static final Set<Operation> OPERATIONS = Set.of(
        Operation.ALBUM_TRACKS, Operation.ARTIST_TRACKS, Operation.ARTIST_ALBUMS,
        Operation.SEARCH_ALBUMS, Operation.SEARCH_ARTISTS, Operation.SEARCH_PLAYLISTS, Operation.SEARCH_SUGGEST,
        Operation.USER_PLAYLIST_PAGE, Operation.SAVED_ALBUMS, Operation.LIKED_TRACK_IDS,
        Operation.LIKED_TRACK_COUNT, Operation.TRACK_LIKE_STATUS, Operation.RECENT_TRACKS,
        Operation.PLAYLIST_CREATE, Operation.PLAYLIST_DELETE, Operation.PLAYLIST_ADD_TRACKS, Operation.PLAYLIST_REMOVE_TRACKS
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
    public Set<Operation> operations() {
        return OPERATIONS;
    }

    @Override
    public List<String> audioQualityLevels() {
        return List.of("standard");
    }

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        return Flux.fromIterable(trackIds)
            .concatMap(id -> getTrackMetadata(ctx, id).map(d -> mapTrack(ctx, unwrapTrackNode(d), d)))
            .collectList();
    }

    private Mono<JsonNode> getTrackMetadata(CallerContext ctx, String trackId) {
        String encodedId = enc(requiredId(trackId));
        return getJson(ctx, "/track/metadata?trackGUID=" + encodedId)
            .onErrorResume(MusicException.class, error -> {
                // Older fnOS v1 installations used guid for metadata as well as for the stream.
                if (error.errorCode() == MusicErrorCode.INVALID_ARGUMENT
                    && "invalid arguments".equalsIgnoreCase(error.getMessage())) {
                    return getJson(ctx, "/track/metadata?guid=" + encodedId);
                }
                return Mono.error(error);
            })
            .map(d -> {
                if (!trackId.equals(trackIdOf(unwrapTrackNode(d), d))) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS returned different track metadata");
                }
                return d;
            });
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return Mono.zip(
            getDetail(ctx, "album", albumId),
            getAlbumTracks(ctx, albumId, 0, 200)
        ).map(t -> {
            JsonNode d = t.getT1();
            AlbumSummary summary = mapAlbum(ctx, d);
            List<Track> tracks = t.getT2().items();
            List<ArtistSummary> artists = mapArtists(ctx, d.path("artists"));
            if (artists.isEmpty() && !tracks.isEmpty()) {
                artists = collectUniqueTrackArtists(tracks);
            }
            return new AlbumDetail(summary, artists, d.path("description").asText(""), tracks);
        });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return Mono.zip(
            getDetail(ctx, "artist", artistId),
            getArtistTracks(ctx, artistId, 0, 100),
            getArtistAlbums(ctx, artistId, 0, 100)
        ).map(t -> {
            JsonNode d = t.getT1();
            return new ArtistDetail(mapArtist(ctx, d), firstTextOr(d, "", "bio", "description"),
                t.getT2().items(), t.getT3().items());
        });
    }

    @Override
    public Mono<PageResult<Track>> getAlbumTracks(CallerContext ctx, String albumId, int offset, int limit) {
        return readPage(ctx, "/track/album-detail/list?albumGUID=" + enc(requiredId(albumId)), "", offset,
            Math.clamp(limit, 1, 200), n -> mapTrack(ctx, unwrapTrackNode(n), n));
    }

    @Override
    public Mono<PageResult<Track>> getArtistTracks(CallerContext ctx, String artistId, int offset, int limit) {
        return readPage(ctx, "/track/artist-detail/list?artistGUID=" + enc(requiredId(artistId)), "", offset,
            Math.clamp(limit, 1, 200), n -> mapTrack(ctx, unwrapTrackNode(n), n));
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getArtistAlbums(CallerContext ctx, String artistId, int offset, int limit) {
        return readPage(ctx, "/album/artist-detail/list?artistGUID=" + enc(requiredId(artistId)), "", offset,
            Math.clamp(limit, 1, 200), n -> mapAlbum(ctx, n));
    }

    private Mono<JsonNode> getDetail(CallerContext ctx, String resource, String id) {
        return getJson(ctx, "/" + resource + "/detail?guid=" + enc(requiredId(id)))
            .map(d -> {
                if (!id.equals(firstId(d, "guid", "id"))) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS returned different " + resource + " details");
                }
                return d;
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        requireAuth(ctx);
        int safeLimit = Math.clamp(limit, 1, 500);
        Function<JsonNode, Track> mapper = n -> mapTrack(ctx, unwrapTrackNode(n), n);
        if (VIRTUAL_ALL_TRACKS_ID.equals(playlistId)) {
            return readPage(ctx, "/track/list", "&sort=createdAt%2Cdesc", offset, safeLimit, mapper)
                .map(d -> buildVirtualPlaylistDetail(
                    ctx, VIRTUAL_ALL_TRACKS_ID, "全部歌曲", "飞牛音乐库全部歌曲", d));
        }
        if (VIRTUAL_FAVORITES_ID.equals(playlistId)) {
            return readPage(ctx, "/favorite-track/list", "", offset, safeLimit, mapper)
                .map(d -> buildVirtualPlaylistDetail(
                    ctx, VIRTUAL_FAVORITES_ID, "我喜欢的音乐", "飞牛音乐收藏曲目", d));
        }
        return Mono.zip(
            getDetail(ctx, "playlist", playlistId),
            readPage(ctx, "/track/playlist-detail/list?playlistGUID=" + enc(playlistId), "", offset, safeLimit, mapper)
        ).map(t -> {
            PlaylistSummary rawSummary = mapPlaylist(ctx, t.getT1(), true);
            PageResult<Track> page = t.getT2();
            int total = page.total() < 0 && rawSummary.trackCount() > 0 ? rawSummary.trackCount() : page.total();
            PlaylistSummary summary = rawSummary.trackCount() > 0
                ? rawSummary
                : new PlaylistSummary(rawSummary.ref(), rawSummary.title(), rawSummary.description(),
                    rawSummary.coverUrl(), rawSummary.coverProxyRef(), rawSummary.creatorName(),
                    rawSummary.creatorId(), Math.max(0, total), rawSummary.ownedByCaller(), rawSummary.isPrivate(),
                    rawSummary.revision());
            boolean hasMore = total >= 0 ? !page.items().isEmpty() && page.nextOffset() < total : page.hasMore();
            return new PlaylistDetail(summary, playlistRows(summary, page), hasMore, total, page.nextOffset());
        });
    }

    @Override
    public boolean requiresAccountForSearch() {
        return true;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        String path = "/search/" + scope.name().toLowerCase(Locale.ROOT) + "?q=" + enc(query);
        int safeLimit = Math.clamp(limit, 1, 100);
        return switch (scope) {
            case TRACK -> readPage(ctx, path, "", offset, safeLimit, d -> mapTrack(ctx, unwrapTrackNode(d), d))
                .map(p -> new SearchResult(scope, p, null, null, null));
            case ALBUM -> readPage(ctx, path, "", offset, safeLimit, d -> mapAlbum(ctx, d))
                .map(p -> new SearchResult(scope, null, p, null, null));
            case ARTIST -> readPage(ctx, path, "", offset, safeLimit, d -> mapArtist(ctx, d))
                .map(p -> new SearchResult(scope, null, null, p, null));
            case PLAYLIST -> readPage(ctx, path, "", offset, safeLimit, d -> mapPlaylist(ctx, d, false))
                .map(p -> new SearchResult(scope, null, null, null, p));
        };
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
    public Optional<AudioDelivery> trackDelivery() {
        return Optional.of(AudioDelivery.PROXY);
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        requireAuth(ctx);
        ResourceRef mediaRef = new ResourceRef(ID, ctx.serverId(), ResourceKind.MEDIA, trackId);
        return getTrackMetadata(ctx, trackId)
            .map(d -> {
                JsonNode trackNode = unwrapTrackNode(d);
                JsonNode spec = d.path("audioSpec").isObject() ? d.path("audioSpec") : trackNode.path("audioSpec");
                if (!spec.isObject()) spec = d;
                if (accessStatus(trackNode, d) != 0) {
                    return PlayResolution.unavailable(requestedQuality, ctx.identityKind(), "fnOS track is unavailable");
                }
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
                String raw = firstText(d, "content", "lyric", "lyrics", "lrc", "text");
                JsonNode listNode = d.path("list");
                if (raw == null && listNode.isArray() && !listNode.isEmpty()) {
                    JsonNode chosen = pickPreferredLyric(listNode, d.path("preferred"));
                    raw = firstText(chosen, "content", "lyric", "lyrics", "lrc", "text");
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
        if (!"password".equals(flowId) || isBlank(serverId) || isBlank(serverBaseUrl)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "fnOS requires a server and password login"));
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
        if (!"password".equals(flowId) || isBlank(serverId) || isBlank(serverBaseUrl)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "fnOS requires a server and password login"));
        }
        String username = require(input, "username").trim();
        String password = require(input, "password");
        String deviceId = sessionState.getOrDefault("deviceId",
            deviceFields.getOrDefault("deviceId", randomDeviceId32Hex()));
        byte[] payload = toJsonBytes(Map.of(
            "username", username,
            "password", sha256Hex(password),
            "deviceId", deviceId));
        String url = apiUrl(serverBaseUrl, "/user/password-login");
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Content-Type", List.of("application/json"));
        headers.put("Accept", List.of("application/json"));
        headers.put("authx", List.of(buildAuthxHeader(url, payload)));
        if (usesRelayCookie(url)) {
            headers.put("Cookie", List.of("mode=relay"));
        }
        return http.execute(SafeHttpClient.Request.post(url, headers, payload, serverId))
            .flatMap(resp -> {
                JsonNode root = parseEnvelope(resp);
                String token = extractMusicToken(resp, root);
                if (token == null || token.isBlank()) {
                    return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "fnOS login did not return music-token"));
                }
                Map<String, String> creds = Map.of("musicToken", token, "username", username);
                Map<String, String> dev = Map.of("deviceId", deviceId);
                CallerContext temp = CallerContext.user("pending", "pending", serverId, serverBaseUrl, null, creds, dev);
                return getProfile(temp).map(profile -> new AuthConfirmResult(profile.accountId(), profile,
                    Map.of("musicToken", token, "username", username, "accountId", profile.accountId()),
                    dev, false, false, null));
            })
            .onErrorMap(MusicException.class, e -> e.errorCode() == MusicErrorCode.REBIND_REQUIRED
                ? new MusicException(MusicErrorCode.AUTH_REQUIRED, e.getMessage(), e) : e);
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
                String uid = firstId(userNode, "guid", "uid", "id", "username");
                if (uid == null && userNode.isObject() && firstText(userNode, "name", "nickname") != null) {
                    uid = ctx.credentials().get("username");
                }
                if (uid == null || uid.isBlank()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid fnOS user profile response");
                }
                String nick = firstText(userNode, "nickname", "displayName", "name", "username");
                return new UserProfile(uid, nick == null ? uid : nick, null, false, Map.of());
            });
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        return Mono.zip(getJson(ctx, "/playlist/list").map(FnMusicProvider::decodePage)
            .flatMap(first -> allPlaylists(ctx, first)), virtualPlaylists(ctx))
            .map(pair -> {
                List<PlaylistSummary> out = new ArrayList<>(pair.getT2());
                out.addAll(pair.getT1());
                return out;
            });
    }

    private Mono<List<PlaylistSummary>> allPlaylists(CallerContext ctx, FnPage first) {
        int size = first.rows().size();
        List<PlaylistSummary> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        return Mono.just(first).expand(page -> {
            for (JsonNode row : page.rows()) {
                PlaylistSummary item = mapPlaylist(ctx, row, true);
                if (!seen.add(item.ref().itemId())) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS 歌单分页重复"));
                }
                items.add(item);
            }
            if (first.total() >= 0) {
                if (items.size() >= first.total()) return Mono.empty();
                if (page.rows().size() != size || size == 0) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS 歌单分页不完整"));
                }
            } else if (size == 0 || page.rows().size() < size) {
                return Mono.empty();
            }
            return getJson(ctx, pageUrl("/playlist/list", "", items.size() / size + 1L, size))
                .map(FnMusicProvider::decodePage);
        }).then(Mono.just(items));
    }

    @Override
    public Mono<PageResult<PlaylistSummary>> getUserPlaylistPage(CallerContext ctx, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.clamp(limit, 1, 200);
        return virtualPlaylists(ctx).flatMap(virtuals -> {
            int virtualStart = Math.min(safeOffset, virtuals.size());
            int virtualEnd = Math.min(virtualStart + safeLimit, virtuals.size());
            int realOffset = Math.max(0, safeOffset - virtuals.size());
            int remaining = safeLimit - (virtualEnd - virtualStart);
            return readPage(ctx, "/playlist/list", "", realOffset, Math.max(1, remaining), n -> mapPlaylist(ctx, n, true))
                .map(real -> {
                    List<PlaylistSummary> items = new ArrayList<>(virtuals.subList(virtualStart, virtualEnd));
                    if (remaining > 0) items.addAll(real.items());
                    boolean hasMore = virtualEnd < virtuals.size() || real.hasMore()
                        || (remaining == 0 && !real.items().isEmpty());
                    int total = real.total() < 0 ? -1 : virtuals.size() + real.total();
                    return new PageResult<>(items, safeOffset, safeLimit, total, hasMore, safeOffset + items.size());
                });
        });
    }

    private Mono<List<PlaylistSummary>> virtualPlaylists(CallerContext ctx) {
        return Mono.zip(
            probeVirtual(ctx, VIRTUAL_ALL_TRACKS_ID, "全部歌曲", "飞牛音乐库全部歌曲",
                "/track/list?page=1&size=1&sort=createdAt%2Cdesc"),
            probeVirtual(ctx, VIRTUAL_FAVORITES_ID, "我喜欢的音乐", "飞牛音乐收藏曲目", "/favorite-track/list?page=1&size=1")
        ).map(p -> {
            List<PlaylistSummary> items = new ArrayList<>(p.getT1());
            items.addAll(p.getT2());
            return items;
        });
    }

    private Mono<List<PlaylistSummary>> probeVirtual(CallerContext ctx, String id, String title, String description, String path) {
        return getJson(ctx, path)
            .map(FnMusicProvider::decodePage)
            .map(p -> {
                int count = p.total() < 0 ? p.rows().size() : p.total();
                return count == 0 ? List.<PlaylistSummary>of()
                    : List.of(virtualPlaylist(ctx, id, title, description, count, firstTrackCover(ctx, p.rows())));
            })
            .onErrorResume(MusicException.class, e -> switch (e.errorCode()) {
                case AUTH_REQUIRED, AUTH_EXPIRED, REBIND_REQUIRED, FORBIDDEN -> Mono.error(e);
                default -> Mono.just(List.of());
            });
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        return getLikedTracks(ctx).map(result -> {
            if (!result.whole()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS returned an incomplete favorite list");
            }
            return result.ids();
        });
    }

    @Override
    public Mono<LikedTracks> getLikedTracks(CallerContext ctx) {
        return Mono.defer(() -> readLikedPages(ctx, 1, new LinkedHashSet<>()));
    }

    private Mono<LikedTracks> readLikedPages(CallerContext ctx, int page, Set<String> ids) {
        return getJson(ctx, pageUrl("/favorite-track/list", "", page, FAVORITE_PAGE_SIZE))
            .map(FnMusicProvider::decodePage)
            .flatMap(result -> {
                int previousSize = ids.size();
                for (JsonNode row : result.rows()) {
                    String id = row.isTextual() ? row.asText() : trackIdOf(unwrapTrackNode(row), row);
                    ids.add(requiredUpstreamId(id));
                }
                boolean distinctRows = ids.size() - previousSize == result.rows().size();
                boolean complete = result.total() >= 0
                    ? ids.size() == result.total()
                    : result.rows().isEmpty();
                if (complete || !distinctRows || result.rows().isEmpty() || page >= MAX_FAVORITE_PAGES) {
                    return Mono.just(new LikedTracks(Set.copyOf(ids), complete && distinctRows));
                }
                return readLikedPages(ctx, page + 1, ids);
            });
    }

    @Override
    public Mono<Long> getLikedTrackCount(CallerContext ctx) {
        return getJson(ctx, "/favorite-track/list?page=1&size=1")
            .map(FnMusicProvider::decodePage)
            .flatMap(page -> page.total() < 0
                ? getLikedTrackIds(ctx).map(ids -> (long) ids.size())
                : Mono.just((long) page.total()));
    }

    @Override
    public Mono<Map<String, Boolean>> areTracksLiked(CallerContext ctx, List<String> trackIds) {
        if (trackIds.size() == 1) {
            String id = requiredId(trackIds.getFirst());
            return getTrackMetadata(ctx, id)
                .<Map<String, Boolean>>handle((metadata, sink) -> {
                    JsonNode isFavorite = unwrapTrackNode(metadata).path("isFavorite");
                    if (!isFavorite.isBoolean()) isFavorite = metadata.path("isFavorite");
                    if (isFavorite.isBoolean()) sink.next(Map.of(id, isFavorite.asBoolean()));
                })
                .onErrorResume(MusicException.class, error -> switch (error.errorCode()) {
                    case NOT_FOUND, GONE -> Mono.empty();
                    default -> Mono.error(error);
                })
                .switchIfEmpty(Mono.defer(() -> likedStatusFromCollection(ctx, trackIds)));
        }
        return likedStatusFromCollection(ctx, trackIds);
    }

    private Mono<Map<String, Boolean>> likedStatusFromCollection(CallerContext ctx, List<String> trackIds) {
        return getLikedTrackIds(ctx).map(liked -> {
            Map<String, Boolean> states = new LinkedHashMap<>();
            for (String id : trackIds) states.put(requiredId(id), liked.contains(id));
            return states;
        });
    }

    @Override
    public Mono<List<AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
        return getSavedAlbumPage(ctx, offset, limit).map(PageResult::items);
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getSavedAlbumPage(CallerContext ctx, int offset, int limit) {
        return readPage(ctx, "/album/list", "&sort=newTrackAddedAt%2Cdesc", offset,
            Math.clamp(limit, 1, 200), n -> mapAlbum(ctx, n));
    }

    @Override
    public Mono<List<Track>> getRecentTracks(CallerContext ctx, int limit) {
        return readPage(ctx, "/play-history/list", "", 0, Math.clamp(limit, 1, 200),
            row -> mapTrack(ctx, unwrapTrackNode(row), row)).map(PageResult::items);
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        String path = liked ? "/favorite-track/create" : "/favorite-track/delete";
        return postJson(ctx, path, Map.of("trackGUID", requiredId(trackId))).then();
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        if (title == null || title.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist title is required"));
        }
        return postJson(ctx, "/playlist/create", Map.of("name", title.trim()))
            .map(d -> mapPlaylist(ctx, d.path("playlist").isObject() ? d.path("playlist") : d, true));
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        if (isVirtualPlaylistId(playlistId)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Virtual playlist cannot be deleted"));
        }
        return postJson(ctx, "/playlist/delete", Map.of("guid", requiredId(playlistId))).then();
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        if (isVirtualPlaylistId(playlistId)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Virtual playlist cannot be modified"));
        }
        return postJson(ctx, "/playlist/add-track",
            Map.of("guid", requiredId(playlistId), "trackGUIDs", requiredTrackIds(trackIds))).then();
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        return removeTracksFromPlaylist(ctx, playlistId, trackIds, indices, null);
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(
        CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices, String expectedPlaylistRevision
    ) {
        if (isVirtualPlaylistId(playlistId)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Virtual playlist cannot be modified"));
        }
        String id = requiredId(playlistId);
        List<String> selectedIds = requiredTrackIds(trackIds);
        List<Integer> selectedPositions = indices == null ? List.of() : new ArrayList<>(indices);
        if (new LinkedHashSet<>(selectedIds).size() != selectedIds.size()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Duplicate fnOS playlist track GUIDs"));
        }
        if (!selectedPositions.isEmpty() && selectedPositions.size() != selectedIds.size()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist track IDs and indices must have the same number of rows"));
        }
        Set<Integer> distinct = new LinkedHashSet<>();
        for (Integer index : selectedPositions) {
            if (index == null || index < 0 || !distinct.add(index)) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid playlist track index"));
            }
        }
        return getDetail(ctx, "playlist", id).flatMap(playlist -> {
            PlaylistSummary summary = writablePlaylist(ctx, playlist);
            verifyPlaylistRevision(expectedPlaylistRevision, summary.revision());
            Map<String, Integer> positions = new LinkedHashMap<>();
            for (String trackId : selectedIds) positions.put(trackId, -1);
            String path = "/track/playlist-detail/list?playlistGUID=" + enc(id);
            return readRemovalPositions(ctx, path, 1, 0, trackCount(playlist), positions).flatMap(total -> {
                verifyRemovalSelection(selectedIds, selectedPositions, positions, total);
                // Check the version after the position scan as well, even for one page if the caller supplied it.
                boolean recheckRevision = expectedPlaylistRevision != null
                    || (total > PLAYLIST_REMOVAL_PAGE_SIZE && !summary.revision().isBlank());
                Mono<JsonNode> verified = recheckRevision ? getDetail(ctx, "playlist", id).doOnNext(current ->
                    verifyPlaylistRevision(summary.revision(), writablePlaylist(ctx, current).revision())) : Mono.just(playlist);
                return verified.flatMap(current -> postJson(ctx, "/playlist/remove-track", Map.of("guid", id, "trackGUIDs", selectedIds)));
            }).then();
        });
    }

    private static void verifyPlaylistRevision(String expectedRevision, String currentRevision) {
        if (expectedRevision != null && !expectedRevision.equals(currentRevision)) {
            throw new MusicException(MusicErrorCode.CONFLICT, "fnOS playlist revision changed. Refresh the playlist.");
        }
    }

    private static PlaylistSummary writablePlaylist(CallerContext ctx, JsonNode playlist) {
        PlaylistSummary summary = mapPlaylist(ctx, playlist, true);
        if (!summary.ownedByCaller()) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "fnOS playlist is read-only or belongs to another account");
        }
        return summary;
    }

    private Mono<Integer> readRemovalPositions(
        CallerContext ctx, String path, int page, int offset, int knownTotal, Map<String, Integer> positions
    ) {
        return getJson(ctx, pageUrl(path, "", page, PLAYLIST_REMOVAL_PAGE_SIZE)).map(FnMusicProvider::decodePage)
            .flatMap(result -> {
                if (knownTotal >= 0 && result.total() >= 0 && result.total() != knownTotal) {
                    throw new MusicException(MusicErrorCode.CONFLICT, "fnOS playlist size changed");
                }
                int total = result.total() >= 0 ? result.total() : knownTotal;
                int size = result.rows().size();
                long next = (long) offset + size;
                if (next > Integer.MAX_VALUE || (total >= 0 && next > total)
                    || (size == 0 && offset < total)
                    || (size != 0 && offset != (long) (page - 1) * PLAYLIST_REMOVAL_PAGE_SIZE)) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS returned incomplete or inconsistent playlist pages");
                }
                for (int i = 0; i < size; i++) {
                    JsonNode row = result.rows().get(i);
                    String trackId = requiredUpstreamId(trackIdOf(unwrapTrackNode(row), row));
                    Integer previous = positions.replace(trackId, offset + i);
                    if (previous != null && previous >= 0) {
                        throw new MusicException(MusicErrorCode.CONFLICT, "fnOS playlist contains multiple copies of a requested track GUID");
                    }
                }
                if (next == total || size == 0) return Mono.just((int) next);
                if (total < 0 && page >= MAX_PLAYLIST_PAGES_WITHOUT_TOTAL) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS playlist size could not be verified");
                }
                return readRemovalPositions(ctx, path, page + 1, (int) next, total, positions);
            });
    }

    private static void verifyRemovalSelection(List<String> ids, List<Integer> indices, Map<String, Integer> positions, int total) {
        if (indices.isEmpty()) {
            if (positions.containsValue(-1)) {
                throw new MusicException(MusicErrorCode.NOT_FOUND, "fnOS playlist is missing a requested track");
            }
            return;
        }
        for (int i = 0; i < ids.size(); i++) {
            int index = indices.get(i);
            if (index >= total) throw new MusicException(MusicErrorCode.CONFLICT, "fnOS playlist positions changed");
            if (positions.get(ids.get(i)) != index) {
                throw new MusicException(MusicErrorCode.CONFLICT, "fnOS playlist entries changed");
            }
        }
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        requireAuth(ctx);
        if (!ID.equals(ref.provider()) || !Objects.equals(ctx.serverId(), ref.serverId())
            || (ref.kind() != ResourceKind.COVER && ref.kind() != ResourceKind.MEDIA)) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "fnOS media ref must match the bound server");
        }
        boolean isCover = ref.kind() == ResourceKind.COVER;
        String url = isCover
            ? apiUrl(ctx.serverBaseUrl(), "/static/cover?coverId=" + enc(ref.itemId())
                + (sizeVariant != null && sizeVariant.matches("^\\d{2,4}$") ? "&size=" + sizeVariant : ""))
            : apiUrl(ctx.serverBaseUrl(), "/track/stream?guid=" + enc(ref.itemId()));
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Cookie", List.of(authCookie(ctx)));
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
            "Cookie", List.of(authCookie(ctx)),
            "authx", List.of(buildAuthxHeader(url, null)));
        return executeJson(SafeHttpClient.Request.get(url, headers, ctx.serverId()));
    }

    private Mono<JsonNode> postJson(CallerContext ctx, String suffix, Map<String, Object> body) {
        requireAuth(ctx);
        String url = apiUrl(ctx.serverBaseUrl(), suffix);
        byte[] payload = toJsonBytes(body);
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/json"),
            "Accept", List.of("application/json"),
            "Cookie", List.of(authCookie(ctx)),
            "authx", List.of(buildAuthxHeader(url, payload)));
        return executeJson(SafeHttpClient.Request.post(url, headers, payload, ctx.serverId()));
    }

    private Mono<JsonNode> executeJson(SafeHttpClient.Request request) {
        return http.execute(request)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS HTTP response is missing")))
            .map(FnMusicProvider::parseEnvelope);
    }

    private static JsonNode parseEnvelope(SafeHttpClient.Response resp) {
        if (resp.status() == 400) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "fnOS invalid arguments (400)");
        }
        if (resp.status() == 401) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "fnOS token invalid or expired (401)");
        }
        if (resp.status() == 403) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "fnOS forbidden (403)");
        }
        if (resp.status() == 404) {
            throw new MusicException(MusicErrorCode.NOT_FOUND, "fnOS resource not found (404)");
        }
        if (resp.status() == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "fnOS rate limited");
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "fnOS HTTP " + resp.status());
        }
        if (resp.status() < 200 || resp.status() >= 300) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Unexpected fnOS HTTP " + resp.status());
        }
        try {
            JsonNode root = MAPPER.readTree(resp.bodyUtf8());
            JsonNode status = root.path("code");
            if (!status.isIntegralNumber() && !status.isTextual()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS response missing a business code");
            }
            int code = Integer.parseInt(status.asText());
            if (code != 0 && code != 200) {
                String msg = firstTextOr(root, "fnOS error " + code, "msg", "message");
                MusicErrorCode error = switch (code) {
                    case 400 -> MusicErrorCode.INVALID_ARGUMENT;
                    case 401, 120001 -> MusicErrorCode.REBIND_REQUIRED;
                    case 403 -> MusicErrorCode.FORBIDDEN;
                    case 404 -> MusicErrorCode.NOT_FOUND;
                    case 429 -> MusicErrorCode.RATE_LIMITED;
                    default -> "invalid arguments".equalsIgnoreCase(msg.trim())
                        ? MusicErrorCode.INVALID_ARGUMENT
                        : MusicErrorCode.PROTOCOL_ERROR;
                };
                throw new MusicException(error, msg);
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
        CallerContext ctx, String virtualId, String title, String description, PageResult<Track> page
    ) {
        List<Track> tracks = page.items();
        ResourceRef cover = tracks.isEmpty() ? null : tracks.get(0).coverProxyRef();
        int count = page.total() < 0 ? tracks.size() : page.total();
        return new PlaylistDetail(virtualPlaylist(ctx, virtualId, title, description, count, cover),
            tracks, page.hasMore(), page.total(), page.nextOffset());
    }

    private static List<Track> playlistRows(PlaylistSummary summary, PageResult<Track> page) {
        if (!summary.ownedByCaller() || page.items().isEmpty()) return page.items();
        String playlistRef = ResourceRefCodec.encode(summary.ref());
        List<Track> rows = new ArrayList<>();
        for (int i = 0; i < page.items().size(); i++) {
            Track track = page.items().get(i);
            Map<String, String> opaqueIds = new LinkedHashMap<>(track.opaqueIds());
            opaqueIds.put("playlistRowRef", playlistRef);
            opaqueIds.put("playlistRowIndex", String.valueOf((long) page.offset() + i));
            if (!summary.revision().isBlank()) opaqueIds.put("playlistRowRevision", summary.revision());
            rows.add(new Track(track.ref(), track.title(), track.artists(), track.album(), track.durationMs(),
                track.coverUrl(), track.coverProxyRef(), track.explicit(), track.availabilityHint(), opaqueIds, track.metadata()));
        }
        return rows;
    }

    private static PlaylistSummary virtualPlaylist(
        CallerContext ctx, String virtualId, String title, String description, int total, ResourceRef cover
    ) {
        return new PlaylistSummary(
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
                    out.add(new ArtistSummary(null, name, null, null));
                }
                continue;
            }
            if (!a.isObject()) continue;
            String name = firstTextOr(a, "", "name", "title");
            String guid = firstId(a, "guid", "id");
            if (!name.isEmpty() || guid != null) {
                out.add(new ArtistSummary(
                    guid == null ? null : new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, guid),
                    name,
                    null,
                    coverRef(ctx, firstText(a, "coverId", "coverID", "cover"))));
            }
        }
        return out;
    }

    private static Track mapTrack(CallerContext ctx, JsonNode n, JsonNode wrapper) {
        String id = requiredUpstreamId(trackIdOf(n, wrapper));
        List<ArtistSummary> artists = mapArtists(ctx, n.path("artists"));
        if (artists.isEmpty()) {
            String artistName = firstText(n, "artist", "artistName");
            if (artistName != null) {
                String artistId = firstId(n, "artistGUID", "artistGuid", "artistId");
                artists = List.of(new ArtistSummary(artistId == null ? null
                    : new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, artistId), artistName, null, null));
            }
        }

        ResourceRef directCover = coverRef(ctx, firstText(n, "coverId", "coverID", "cover", "albumCover"));
        AlbumSummary album = null;
        if (n.path("album").isObject()) {
            JsonNode al = n.path("album");
            String alId = firstId(al, "guid", "id");
            String alName = firstTextOr(al, "", "name", "title");
            ResourceRef alCover = coverRef(ctx, firstText(al, "coverId", "coverID", "cover"));
            album = new AlbumSummary(
                alId == null ? null : new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, alId),
                alName,
                null,
                alCover != null ? alCover : directCover,
                null);
        } else if (n.has("albumGUID") || n.has("albumGuid") || n.has("albumId") || firstText(n, "album", "albumName") != null) {
            String alId = firstId(n, "albumGUID", "albumGuid", "albumId");
            String alName = firstTextOr(n, "", "album", "albumName");
            album = new AlbumSummary(
                alId == null ? null : new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, alId),
                alName,
                null,
                directCover,
                null);
        }

        ResourceRef cover = directCover != null ? directCover : (album != null ? album.coverProxyRef() : null);
        long durMs = Math.max(0L, n.path("duration").asLong(n.path("durationMs").asLong(0L)));
        AvailabilityHint availability = accessStatus(n, wrapper) != 0
            ? AvailabilityHint.UNAVAILABLE : AvailabilityHint.FREE_FULL;

        return new Track(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.TRACK, id),
            firstTextOr(n, "", "title", "trackName", "name"),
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
            new ResourceRef(ID, ctx.serverId(), ResourceKind.ALBUM, requiredUpstreamId(firstId(a, "guid", "id"))),
            firstTextOr(a, "", "title", "name"),
            null,
            coverRef(ctx, firstText(a, "coverId", "coverID", "cover")),
            null,
            collectionCounts(trackCount(a), -1));
    }

    private static ArtistSummary mapArtist(CallerContext ctx, JsonNode a) {
        return new ArtistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.ARTIST, requiredUpstreamId(firstId(a, "guid", "id"))),
            firstTextOr(a, "", "name", "title"), null, coverRef(ctx, firstText(a, "coverId", "coverID", "cover")),
            collectionCounts(trackCount(a), a.path("albumCount").asInt(a.path("album_total").asInt(-1))));
    }

    private static CollectionMetadata collectionCounts(int tracks, int albums) {
        if (tracks < 0 && albums < 0) return null;
        return new CollectionMetadata(tracks < 0 ? null : tracks, albums < 0 ? null : albums,
            List.of(), null, null, null, null, null, null);
    }

    private static int trackCount(JsonNode node) {
        for (String field : List.of("trackCount", "track_total", "songCount", "trackTotal", "count")) {
            int count = node.path(field).asInt(-1);
            if (count >= 0) return count;
        }
        return -1;
    }

    private static PlaylistSummary mapPlaylist(CallerContext ctx, JsonNode p, boolean ownByDefault) {
        String ownerId = firstId(p, "ownerGUID", "ownerGuid", "ownerId", "userGUID", "userGuid", "userId");
        String accountId = ctx.credentials().get("accountId");
        boolean owned = ownerId != null ? ownerId.equals(accountId) : ownByDefault;
        return new PlaylistSummary(
            new ResourceRef(ID, ctx.serverId(), ResourceKind.PLAYLIST, requiredUpstreamId(firstId(p, "guid", "id"))),
            firstTextOr(p, "", "title", "name"),
            p.path("description").asText(""),
            null,
            coverRef(ctx, firstText(p, "coverId", "coverID", "cover")),
            firstTextOr(p, "", "ownerName", "creatorName"),
            ownerId == null ? "" : ownerId,
            Math.max(0, trackCount(p)),
            p.path("isOwner").asBoolean(owned) && !p.path("readonly").asBoolean(false),
            true,
            p.path("updatedAt").asText(""));
    }

    private static List<ArtistSummary> collectUniqueTrackArtists(List<Track> tracks) {
        Map<String, ArtistSummary> seen = new LinkedHashMap<>();
        for (Track track : tracks) {
            for (ArtistSummary artist : track.artists()) {
                String id = artist.ref() != null ? artist.ref().itemId() : null;
                String key = (id != null && !id.isBlank())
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
        if (listNode.isEmpty()) return null;
        JsonNode track = unwrapTrackNode(listNode.get(0));
        String cover = firstText(track, "coverId", "coverID", "cover", "albumCover");
        return coverRef(ctx, cover == null ? firstText(track.path("album"), "coverId", "coverID", "cover") : cover);
    }

    private static JsonNode unwrapTrackNode(JsonNode n) {
        if (n.path("track").isObject()) return n.path("track");
        return n.path("song").isObject() ? n.path("song") : n;
    }

    private record FnPage(JsonNode rows, int total) {
    }

    private static FnPage decodePage(JsonNode data) {
        if (data.isArray()) return new FnPage(data, -1);
        int total = data.path("total").asInt(-1);
        for (String key : List.of("list", "items", "tracks")) {
            if (data.path(key).isArray()) return new FnPage(data.path(key), total);
        }
        if (total == 0) return new FnPage(MAPPER.createArrayNode(), 0);
        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS list response missing its rows");
    }

    private <T> Mono<PageResult<T>> readPage(
        CallerContext ctx, String path, String queryTail, int offset, int limit, Function<JsonNode, T> mapper
    ) {
        int start = Math.max(0, offset);
        long page = (long) start / limit + 1L;
        int skip = start % limit;
        return getJson(ctx, pageUrl(path, queryTail, page, limit)).map(FnMusicProvider::decodePage).flatMap(first -> {
            List<T> items = new ArrayList<>();
            // Some installations return a whole array even when paging parameters are supplied.
            if (first.rows().size() > limit && (first.total() < 0 || first.rows().size() == first.total())) {
                addRows(items, first.rows(), start, limit, mapper);
                return Mono.just(finishPage(items, start, limit, new FnPage(first.rows(), first.rows().size()), false));
            }
            // A server may cap size. Recompute the page number from its actual first-page width.
            if (start < first.total() && first.rows().size() < limit
                && (skip >= first.rows().size() || page > 1)) {
                Mono<FnPage> probe = page == 1 ? Mono.just(first)
                    : getJson(ctx, pageUrl(path, queryTail, 1, limit)).map(FnMusicProvider::decodePage);
                return probe.flatMap(head -> {
                    int width = head.rows().size();
                    if (width > 0 && width < limit) {
                        return readPage(ctx, path, queryTail, start, width, mapper)
                            .map(result -> new PageResult<>(result.items(), start, limit, result.total(),
                                result.hasMore(), result.nextOffset()));
                    }
                    addRows(items, first.rows(), skip, limit, mapper);
                    if (items.isEmpty()) {
                        return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS 分页未返回剩余条目"));
                    }
                    return Mono.just(finishPage(items, start, limit, first, false));
                });
            }
            addRows(items, first.rows(), skip, limit, mapper);
            boolean knownEnd = first.total() >= 0 && page * limit >= first.total();
            if (skip == 0 || first.rows().size() < limit || knownEnd) {
                return Mono.just(finishPage(items, start, limit, first, first.rows().size() >= limit));
            }
            return getJson(ctx, pageUrl(path, queryTail, page + 1L, limit))
                .map(FnMusicProvider::decodePage)
                .map(second -> {
                    addRows(items, second.rows(), 0, limit - items.size(), mapper);
                    FnPage end = second.total() >= 0 ? second : new FnPage(second.rows(), first.total());
                    return finishPage(items, start, limit, end, second.rows().size() > skip);
                });
        });
    }

    private static <T> void addRows(
        List<T> target, JsonNode rows, int from, int count, Function<JsonNode, T> mapper
    ) {
        for (int i = from; i < rows.size() && i - from < count; i++) {
            target.add(mapper.apply(rows.get(i)));
        }
    }

    private static <T> PageResult<T> finishPage(List<T> items, int offset, int limit, FnPage page, boolean maybeMore) {
        int nextOffset = (int) Math.min(Integer.MAX_VALUE, (long) offset + items.size());
        boolean more = nextOffset > offset && (page.total() >= 0 ? nextOffset < page.total() : maybeMore);
        return new PageResult<>(items, offset, limit, page.total(), more, nextOffset);
    }

    private static String pageUrl(String path, String queryTail, long page, int size) {
        return path + (path.contains("?") ? "&" : "?") + "page=" + page + "&size=" + size + queryTail;
    }

    private static int accessStatus(JsonNode track, JsonNode wrapper) {
        return track.path("accessStatus").asInt(wrapper.path("accessStatus").asInt(0));
    }

    private static String trackIdOf(JsonNode track, JsonNode wrapper) {
        String id = firstId(track, "trackGUID", "trackGuid", "guid");
        if (id == null && track != wrapper) id = firstId(wrapper, "trackGUID", "trackGuid");
        return id != null ? id : firstId(track, "id", "mediaId");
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

    private static ResourceRef coverRef(CallerContext ctx, String coverId) {
        return (coverId == null || coverId.isBlank()) ? null
            : new ResourceRef(ID, ctx.serverId(), ResourceKind.COVER, coverId);
    }

    private static void requireAuth(CallerContext ctx) {
        if (ctx.identityKind() != IdentityKind.USER || isBlank(ctx.serverId()) || isBlank(ctx.serverBaseUrl())) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "fnOS requires authenticated personal binding");
        }
        if (isBlank(ctx.credentials().get("musicToken"))) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "fnOS binding is missing its music token");
        }
    }

    private static boolean usesRelayCookie(String url) {
        String host = URI.create(url).getHost();
        return host != null && host.toLowerCase(Locale.ROOT).endsWith(".fnos.net");
    }

    private static String authCookie(CallerContext ctx) {
        return "music-token=" + ctx.credentials().get("musicToken")
            + (usesRelayCookie(ctx.serverBaseUrl().trim()) ? "; mode=relay" : "");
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

    private static String firstId(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode value = node.path(key);
            if ((value.isTextual() || value.isIntegralNumber()) && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return null;
    }

    private static String requiredUpstreamId(String id) {
        if (isBlank(id)) throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "fnOS response missing a resource ID");
        return id;
    }

    private static String requiredId(String id) {
        if (isBlank(id) || id.chars().anyMatch(Character::isISOControl)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Resource ID is required");
        }
        return id;
    }

    private static List<String> requiredTrackIds(List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist track IDs are required");
        }
        return trackIds.stream().map(FnMusicProvider::requiredId).toList();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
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
        return v;
    }
}
