package cn.sky.music.provider.netease;

import cn.sky.music.spi.CoverMediaVariants;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.AuthModels.AuthConfirmResult;
import cn.sky.music.spi.model.AuthModels.AuthPollResult;
import cn.sky.music.spi.model.AuthModels.AuthStartResult;
import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.LikelyCause;
import cn.sky.music.spi.model.MediaModels.PlayFailure;
import cn.sky.music.spi.model.MediaModels.PlayFailureReason;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MediaModels.TrialWindow;
import cn.sky.music.spi.model.MediaModels.UpstreamMediaRequest;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.ChorusRange;
import cn.sky.music.spi.model.MusicModels.CloudCollection;
import cn.sky.music.spi.model.MusicModels.CollectionMetadata;
import cn.sky.music.spi.model.MusicModels.DailyDislikeResult;
import cn.sky.music.spi.model.MusicModels.DailyStyleGroup;
import cn.sky.music.spi.model.MusicModels.DailyStyleSelection;
import cn.sky.music.spi.model.MusicModels.DailyStyleTag;
import cn.sky.music.spi.model.MusicModels.DailyStyleTracks;
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
import cn.sky.music.spi.model.MusicModels.ExploreItemsPage;
import cn.sky.music.spi.model.MusicModels.ExplorePage;
import cn.sky.music.spi.model.MusicModels.HistoryEntry;
import cn.sky.music.spi.model.MusicModels.ListeningRankCollection;
import cn.sky.music.spi.model.MusicModels.ListeningRankRange;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PersonalFmCatalog;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.SuggestItem;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.TrackMetadata;
import cn.sky.music.spi.model.MusicModels.TrackReplacement;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * 网易云音乐产品级音源实现（MIT，仅依赖 {@code cn.sky.music.spi}）。
 * <p>
 * 仅覆盖真实产品能力，不暴露 459 项原始透传网关；游客请求强制使用匿名会话 {@code register/anonimous}，
 * 绝不接触任何个人账号凭据。
 */
@Component
public class NeteaseProvider implements
    MusicProvider,
    MusicProvider.CatalogCapability,
    MusicProvider.SearchCapability,
    MusicProvider.ExploreCapability,
    MusicProvider.PlaybackCapability,
    MusicProvider.LyricsCapability,
    MusicProvider.AuthCapability,
    MusicProvider.LibraryReadCapability,
    MusicProvider.LibraryWriteCapability,
    MusicProvider.RecommendationCapability,
    MusicProvider.TrackEnrichmentCapability,
    MusicProvider.MediaProxyCapability {

    public static final String ID = "netease";
    private static final String BASE = "https://music.163.com";
    private static final String PC_API_BASE = "https://interfacepc.music.163.com";
    private static final String EAPI_BASE = "https://interface.music.163.com";
    private static final String USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final List<String> VALID_LEVELS = List.of(
        "standard", "higher", "exhigh", "lossless", "hires", "jyeffect", "sky", "vivid", "jymaster");
    private static final int SONG_DETAIL_BATCH = 50;
    private static final int USER_PLAYLIST_BATCH = 200;
    private static final Pattern POSITIVE_ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern NON_LATIN_LETTER = Pattern.compile("[^\\p{IsLatin}\\p{IsCommon}\\p{IsInherited}]");
    private static final Pattern LATIN_LETTER = Pattern.compile("\\p{IsLatin}");
    private static final Pattern ENHANCED_LRC = Pattern.compile(
        "<\\d{2}:\\d{2}[.:]\\d{2,3}>|(?m)^\\s*\\[\\d{2}:\\d{2}[.:]\\d{2,3}][^\\[\\]\\n]+\\[\\d{2}:\\d{2}[.:]\\d{2,3}]");
    private static final Pattern LRC_TAG = Pattern.compile(
        "\\[\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?]|<\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?>|\\[[a-zA-Z]+:[^]]*]");
    private static final Pattern YRC_LINE = Pattern.compile("^\\[\\d+,\\d+]");
    private static final Pattern YRC_WORD = Pattern.compile("\\(-?\\d+,\\d+,\\d+\\)");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ProviderDescriptor DESCRIPTOR = new ProviderDescriptor(
        ID,
        "网易云音乐",
        new Badge("网", "#E60026"),
        10,
        ProviderDescriptor.SURFACE_AUDIO,
        AccessModel.PUBLIC_GUEST_AND_ACCOUNT,
        ServerModel.FIXED_UPSTREAM,
        Set.of(
            CapabilityFamily.CATALOG,
            CapabilityFamily.SEARCH,
            CapabilityFamily.EXPLORE,
            CapabilityFamily.PLAYBACK,
            CapabilityFamily.LYRICS,
            CapabilityFamily.AUTH,
            CapabilityFamily.LIBRARY_READ,
            CapabilityFamily.LIBRARY_WRITE,
            CapabilityFamily.MEDIA_PROXY
        ),
        List.of(
            new AuthFlowDescriptor("qr", AuthFlowKind.QR, "网易云 App 扫码", true, false, List.of()),
            new AuthFlowDescriptor("sms", AuthFlowKind.SMS, "手机短信验证码", true, false, List.of("phone", "countryCode", "captcha")),
            new AuthFlowDescriptor("password", AuthFlowKind.PASSWORD, "手机号密码", true, false, List.of("phone", "countryCode", "password")),
            new AuthFlowDescriptor("cookie", AuthFlowKind.COOKIE, "导入 Cookie", true, false, List.of("cookie"))
        ),
        Set.of("lrc", "enhanced-lrc", "yrc"),
        true,
        List.of()
    );

    private static final Set<Operation> OPERATIONS = Set.of(
        Operation.TRACK_DETAILS, Operation.ALBUM_TRACKS, Operation.ARTIST_TRACKS, Operation.ARTIST_ALBUMS,
        Operation.CLOUD_TRACK_DETAIL, Operation.CLOUD_PLAYBACK, Operation.CLOUD_LYRICS,
        Operation.SEARCH_ALBUMS, Operation.SEARCH_ARTISTS, Operation.SEARCH_PLAYLISTS, Operation.SEARCH_SUGGEST,
        Operation.EXPLORE_CHARTS, Operation.EXPLORE_CATEGORY_PLAYLISTS, Operation.EXPLORE_FEED, Operation.EXPLORE_SECTION_ITEMS,
        Operation.USER_PLAYLIST_PAGE, Operation.LIKED_TRACK_IDS, Operation.LIKED_TRACK_COUNT, Operation.TRACK_LIKE_STATUS,
        Operation.SAVED_ALBUMS, Operation.PLAYLIST_SUBSCRIPTION_STATUS, Operation.ALBUM_SUBSCRIPTION_STATUS,
        Operation.RECENT_TRACKS, Operation.LISTENING_RANK_COLLECTIONS, Operation.LISTENING_RANK_TRACKS,
        Operation.CLOUD_COLLECTION, Operation.CLOUD_TRACKS,
        Operation.PLAYLIST_CREATE, Operation.PLAYLIST_DELETE, Operation.PLAYLIST_ADD_TRACKS,
        Operation.PLAYLIST_REMOVE_TRACKS, Operation.PLAYLIST_SUBSCRIBE, Operation.ALBUM_SUBSCRIBE,
        Operation.DAILY_TRACKS, Operation.RECOMMENDED_COLLECTIONS, Operation.HISTORY_ENTRIES, Operation.HISTORY_TRACKS,
        Operation.PERSONAL_FM, Operation.PERSONAL_FM_MODES, Operation.PERSONAL_FM_CATALOG, Operation.DAILY_DISLIKE,
        Operation.DAILY_STYLE_GROUPS, Operation.DAILY_STYLE_TRACKS, Operation.DAILY_STYLE_SAVE,
        Operation.TRACK_REPLACEMENT, Operation.LYRIC_CHORUS, Operation.LYRIC_ALTERNATE_ARTIST
    );

    private final SafeHttpClient http;
    private final MusicClock clock;
    private static final AtomicLong REQUEST_SEQUENCE = new AtomicLong();

    private static String requestId(long nowMs) {
        return nowMs + "_" + String.format(java.util.Locale.ROOT, "%04d", Math.floorMod(REQUEST_SEQUENCE.getAndIncrement(), 10_000L));
    }

    private final NeteaseXeapi xeapi;
    private final NeteaseExploreFeed exploreFeed;
    private final NeteaseProviderCaches.PlaylistSnapshots playlistSnapshots;
    private final NeteaseProviderCaches.CloudMediaCache cloudMediaCache;
    private final AtomicReference<GuestSession> guestSession = new AtomicReference<>();
    private Mono<GuestSession> guestRegistration;

    private record GuestSession(String cookie, Instant expiresAt, Set<String> successfulReads) {
    }

    public NeteaseProvider(SafeHttpClient http, MusicClock clock) {
        this.http = http;
        this.clock = clock;
        this.xeapi = new NeteaseXeapi(http, clock);
        this.exploreFeed = new NeteaseExploreFeed(this, clock);
        this.playlistSnapshots = new NeteaseProviderCaches.PlaylistSnapshots(clock);
        this.cloudMediaCache = new NeteaseProviderCaches.CloudMediaCache(clock);
    }

    @Override
    public ProviderDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Set<Operation> operations() {
        return OPERATIONS;
    }

    // ---- Catalog ----

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        return readTracks(ctx, trackIds, false);
    }

    private Mono<List<Track>> readTracks(CallerContext ctx, List<String> trackIds, boolean includeCloud) {
        if (trackIds == null || trackIds.isEmpty()) {
            return Mono.just(List.of());
        }
        List<String> requested = trackIds.stream().filter(NeteaseProvider::isPositiveId).toList();
        return Flux.fromIterable(new LinkedHashSet<>(requested))
            .buffer(SONG_DETAIL_BATCH)
            .concatMap(batch -> readSongDetails(ctx, batch)
                .flatMapIterable(root -> mapTrackRows(
                    requireArray(root.path("songs"), "曲目详情").valueStream()
                        .filter(song -> isCatalogSong(song) || includeCloud && isCloudSong(song)).toList(),
                    root.path("privileges"), includeCloud)))
            .collectMap(Map.Entry::getKey, Map.Entry::getValue)
            .map(found -> requested.stream().filter(found::containsKey).map(found::get).toList());
    }

    private Mono<JsonNode> readSongDetails(CallerContext ctx, List<String> songIds) {
        List<Map<String, Long>> songs = songIds.stream().map(id -> Map.of("id", Long.parseLong(id))).toList();
        return weapi(ctx, "/weapi/v3/song/detail", Map.of("c", toJson(songs)));
    }

    @Override
    public Mono<Track> getCloudTrack(CallerContext ctx, String trackId) {
        String id = requireId(trackId);
        return personalWeapi(ctx, "/weapi/v1/cloud/get/byids", Map.of("songIds", List.of(id)))
            .map(root -> requireArray(root.path("data"), "云盘曲目详情").valueStream()
                .filter(row -> id.equals(cloudId(row)))
                .findFirst().map(NeteaseProvider::mapCloudTrack)
                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "网易云云盘没有这首歌曲")));
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return readAlbum(ctx, albumId)
            .map(root -> {
                JsonNode album = root.path("album");
                List<Track> tracks = mapTracksWithPrivileges(albumSongs(root), root.path("privileges"));
                return new AlbumDetail(mapAlbum(album), mapArtists(album.path("artists")),
                    album.path("description").asText(""), tracks);
            });
    }

    @Override
    public Mono<PageResult<Track>> getAlbumTracks(CallerContext ctx, String albumId, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.clamp(limit, 1, 200);
        return readAlbum(ctx, albumId).map(root -> {
            JsonNode rows = albumSongs(root);
            List<Track> tracks = mapTracksWithPrivileges(rows.valueStream().skip(start).limit(size).toList(),
                root.path("privileges"));
            int next = advance(start, Math.min(size, Math.max(0, rows.size() - start)));
            return new PageResult<>(tracks, start, size, rows.size(), next < rows.size(), next);
        });
    }

    private Mono<JsonNode> readAlbum(CallerContext ctx, String albumId) {
        return weapi(ctx, "/weapi/v1/album/" + requireId(albumId), Map.of()).map(root -> {
            if (!albumId.equals(root.path("album").path("id").asText())) {
                throw new MusicException(MusicErrorCode.NOT_FOUND, "网易云专辑不存在");
            }
            return root;
        });
    }

    private static JsonNode albumSongs(JsonNode root) {
        return requireArray(root.path("songs"), "专辑曲目");
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return eapiPc(ctx, Operation.ARTIST_DETAIL, "/api/artist/head/info/get", Map.of("id", requireId(artistId)))
            .flatMap(root -> {
                JsonNode artist = root.path("data").path("artist");
                if (!artistId.equals(artist.path("id").asText())) {
                    return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "网易云歌手不存在"));
                }
                return getArtistTracks(ctx, artistId, 0, SONG_DETAIL_BATCH).map(page ->
                    new ArtistDetail(mapArtist(artist), firstText(artist, "briefDesc", "description"), page.items(), List.of()));
            });
    }

    @Override
    public Mono<PageResult<Track>> getArtistTracks(CallerContext ctx, String artistId, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.clamp(limit, 1, 100);
        return eapiPc(ctx, Operation.ARTIST_TRACKS, "/api/v1/artist/songs",
            Map.of("id", requireId(artistId), "private_cloud", "false", "work_type", 1, "order", "hot", "offset", start, "limit", size))
            .map(root -> {
                JsonNode rows = requireArray(root.path("songs"), "歌手曲目");
                List<Track> tracks = mapTracksWithPrivileges(rows, root.path("privileges"));
                return pageOf(tracks, rows, start, size, root.path("total").asInt(-1), root.path("more"));
            });
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getArtistAlbums(CallerContext ctx, String artistId, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.clamp(limit, 1, 100);
        return weapi(ctx, "/weapi/artist/albums/" + requireId(artistId), Map.of("offset", start, "limit", size, "total", true))
            .map(root -> {
                JsonNode rows = requireArray(root.path("hotAlbums"), "歌手专辑");
                return pageOf(mapAlbums(rows), rows, start, size, root.path("total").asInt(-1), root.path("more"));
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.clamp(limit, 1, 500);
        return readPlaylist(ctx, playlistId)
            .flatMap(root -> {
                JsonNode playlist = root.path("playlist");
                if ("0".equals(playlist.path("privacy").asText())) {
                    return publicPlaylistTracks(ctx, root, safeOffset, safeLimit);
                }
                if (ctx.identityKind() != IdentityKind.USER) {
                    return Mono.error(playlistNotVisible());
                }
                return getProfile(ctx).flatMap(profile -> {
                    if (!isPlaylistMember(playlist, profile.accountId())) {
                        return Mono.error(playlistNotVisible());
                    }
                    boolean owned = profile.accountId().equals(creatorId(playlist));
                    return playlistTracks(ctx, root, profile.accountId(), safeOffset, safeLimit, owned);
                });
            });
    }

    private Mono<JsonNode> readPlaylist(CallerContext ctx, String playlistId) {
        return Mono.defer(() -> {
            String id = requireId(playlistId);
            var key = new NeteaseProviderCaches.PlaylistSnapshots.Key(
                ctx.upstreamFingerprint(), id);
            return playlistSnapshots.get(key, () -> weapi(ctx, "/weapi/v6/playlist/detail",
                Map.of("id", id, "n", 100000, "s", 0)).map(root -> {
                    if (!id.equals(root.path("playlist").path("id").asText())) {
                        throw playlistNotVisible();
                    }
                    return root;
                }));
        });
    }

    private Mono<PlaylistDetail> publicPlaylistTracks(CallerContext ctx, JsonNode root, int offset, int limit) {
        return playlistTracks(ctx, root, null, offset, limit, ctx.identityKind() == IdentityKind.USER)
            .flatMap(detail -> {
                if (detail.tracks().stream().noneMatch(track -> track.ref().kind() == ResourceKind.CLOUD_TRACK)) {
                    return Mono.just(detail);
                }
                return getProfile(ctx).map(profile -> {
                    if (profile.accountId().equals(detail.summary().creatorId())) {
                        return detail;
                    }
                    List<Track> catalog = detail.tracks().stream()
                        .filter(track -> track.ref().kind() != ResourceKind.CLOUD_TRACK).toList();
                    return new PlaylistDetail(detail.summary(), catalog, detail.hasMore(), detail.total(), detail.nextOffset());
                });
            });
    }

    private Mono<PlaylistDetail> playlistTracks(CallerContext ctx, JsonNode root, String ownerId, int offset, int limit,
        boolean includeCloud) {
        JsonNode playlist = root.path("playlist");
        PlaylistSummary summary = mapPlaylist(playlist, ownerId);
        JsonNode trackIds = playlist.path("trackIds");
        JsonNode inline = playlist.path("tracks");
        int total = trackIds.isEmpty() ? inline.size() : trackIds.size();
        int end = Math.min(total, advance(offset, limit));
        int nextOffset = Math.max(offset, end);
        if (offset >= end) {
            return Mono.just(new PlaylistDetail(summary, List.of(), false, total, nextOffset));
        }
        if (trackIds.isEmpty()) {
            List<Track> tracks = mapTrackRows(inline.valueStream().skip(offset).limit(end - offset).toList(),
                root.path("privileges"), includeCloud).stream().map(Map.Entry::getValue).toList();
            return Mono.just(new PlaylistDetail(summary, tracks, end < total, total, nextOffset));
        }
        List<String> ids = trackIds.valueStream().skip(offset).limit(end - offset)
            .map(row -> row.path("id").asText()).toList();
        return readTracks(ctx, ids, includeCloud)
            .map(tracks -> new PlaylistDetail(summary, tracks, end < total, total, nextOffset));
    }

    // ---- Search ----

    @Override
    public boolean requiresAccountForSearch() {
        return false;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        int type = switch (scope) {
            case TRACK -> 1;
            case ALBUM -> 10;
            case ARTIST -> 100;
            case PLAYLIST -> 1000;
        };
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 100));
        Operation read = switch (scope) {
            case TRACK -> Operation.SEARCH_TRACKS;
            case ALBUM -> Operation.SEARCH_ALBUMS;
            case ARTIST -> Operation.SEARCH_ARTISTS;
            case PLAYLIST -> Operation.SEARCH_PLAYLISTS;
        };
        return eapi(ctx, read, "/api/cloudsearch/pc", Map.of(
            "s", query, "type", type, "offset", safeOffset, "limit", safeLimit, "total", true, "e_r", false))
            .map(root -> {
                JsonNode res = root.path("result");
                return switch (scope) {
                    case TRACK -> {
                        JsonNode rows = res.path("songs");
                        JsonNode privileges = res.path("privileges").isArray() ? res.path("privileges") : root.path("privileges");
                        var page = searchPage(mapTracksWithPrivileges(rows, privileges), rows, safeOffset, safeLimit, res.path("songCount"));
                        yield new SearchResult(scope, page, null, null, null);
                    }
                    case ALBUM -> {
                        JsonNode rows = res.path("albums");
                        var page = searchPage(mapAlbums(rows), rows, safeOffset, safeLimit, res.path("albumCount"));
                        yield new SearchResult(scope, null, page, null, null);
                    }
                    case ARTIST -> {
                        JsonNode rows = res.path("artists");
                        var page = searchPage(mapArtists(rows), rows, safeOffset, safeLimit, res.path("artistCount"));
                        yield new SearchResult(scope, null, null, page, null);
                    }
                    case PLAYLIST -> {
                        JsonNode rows = res.path("playlists");
                        var page = searchPage(mapPlaylists(rows, null), rows, safeOffset, safeLimit, res.path("playlistCount"));
                        yield new SearchResult(scope, null, null, null, page);
                    }
                };
            });
    }

    private static <T> PageResult<T> searchPage(List<T> items, JsonNode rows, int offset, int limit, JsonNode count) {
        return pageOf(items, rows, offset, limit, count.asInt(-1), MissingNode.getInstance());
    }

    @Override
    public Mono<List<SuggestItem>> suggest(CallerContext ctx, String query) {
        return weapi(ctx, "/weapi/search/suggest/keyword", Map.of("s", query))
            .map(root -> {
                List<SuggestItem> items = new ArrayList<>();
                for (JsonNode m : root.path("result").path("allMatch")) {
                    String kw = m.path("keyword").asText("");
                    if (!kw.isEmpty()) items.add(new SuggestItem(kw, SearchScope.TRACK, null));
                }
                return items;
            });
    }

    // ---- Explore ----

    @Override
    public Mono<List<ExploreBlock>> homeBlocks(CallerContext ctx, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 30));
        return categoryPlaylists(ctx, "全部", 0, safeLimit)
            .zipWith(charts(ctx))
            .map(t -> List.of(
                new ExploreBlock("hot-playlists", "热门歌单", "playlists", t.getT1().items(), List.of(), List.of()),
                new ExploreBlock("charts", "排行榜", "charts", t.getT2(), List.of(), List.of())
            ));
    }

    @Override
    public Mono<List<PlaylistSummary>> charts(CallerContext ctx) {
        return weapi(ctx, "/weapi/toplist", Map.of())
            .map(root -> mapPlaylists(requireArray(root.path("list"), "排行榜"), null));
    }

    @Override
    public Mono<PageResult<PlaylistSummary>> categoryPlaylists(CallerContext ctx, String category, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 50));
        return weapi(ctx, "/weapi/playlist/list", Map.of(
            "cat", category == null || category.isBlank() ? "全部" : category,
            "order", "hot",
            "offset", safeOffset,
            "limit", safeLimit,
            "total", true))
            .map(root -> {
                JsonNode rows = requireArray(root.path("playlists"), "分类歌单");
                return pageOf(mapPlaylists(rows, null), rows, safeOffset, safeLimit, root.path("total").asInt(-1), root.path("more"));
            });
    }

    @Override
    public Mono<ExplorePage> getExploreFeed(CallerContext ctx, String cursor) {
        return exploreFeed.feed(ctx, cursor);
    }

    @Override
    public Mono<ExplorePage> startExploreFeed(CallerContext ctx, List<ResourceRef> seeds) {
        return exploreFeed.start(ctx, seeds);
    }

    @Override
    public Mono<ExploreItemsPage> getExploreSectionItems(CallerContext ctx, String cursor) {
        return exploreFeed.section(ctx, cursor);
    }

    // ---- Playback ----

    @Override
    public Optional<AudioDelivery> trackDelivery() {
        return Optional.of(AudioDelivery.DIRECT);
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        return requestTrackStream(ctx, trackId, requestedQuality).flatMap(play -> {
            if (ctx.identityKind() != IdentityKind.USER || play.delivery() == null) {
                return Mono.just(play);
            }
            // A bound song URL request can also resolve an upload. A catalogue ID cannot grant that private delivery.
            return readSongDetails(ctx, List.of(trackId)).map(root -> {
                boolean publicSong = requireArray(root.path("songs"), "曲目详情").valueStream().anyMatch(song ->
                    trackId.equals(song.path("id").asText()) && isCatalogSong(song));
                return publicSong ? play : PlayResolution.unavailable(play.requestedQuality(), ctx.identityKind(),
                    "网易云目录中没有这首歌曲", PlayFailureReason.UNKNOWN);
            });
        });
    }

    @Override
    public List<String> audioQualityLevels() {
        return VALID_LEVELS;
    }

    private Mono<PlayResolution> requestTrackStream(CallerContext ctx, String trackId, String requestedQuality) {
        String level = playLevel(requestedQuality);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ids", "[" + requireId(trackId) + "]");
        payload.put("level", level);
        payload.put("encodeType", "flac");
        if ("sky".equals(level)) {
            payload.put("immerseType", "c51");
        }
        Mono<JsonNode> stream = "vivid".equals(level)
            ? resolveCookie(ctx).flatMap(cookie -> xeapi.execute("song/enhance/player/url/v1",
                Map.of("ids", "[" + trackId + "]", "level", level, "encodeType", "mp3"), cookie, "9.5.61", true))
            : eapi(ctx, Operation.PLAYBACK, "/api/song/enhance/player/url/v1", payload);
        return stream
            .map(root -> {
                JsonNode item = requireArray(root.path("data"), "播放地址").path(0);
                if (item.isMissingNode()) {
                    return PlayResolution.unavailable(level, ctx.identityKind(), "No playable stream available");
                }
                if (!item.isObject() || item.hasNonNull("id") && !trackId.equals(item.path("id").asText())) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "无效的网易云播放曲目响应");
                }
                JsonNode code = item.path("code");
                int upstreamCode = responseCode(code);
                if (upstreamCode == -110) {
                    // Folia documents these fee values as possible reasons for the explicit entitlement refusal.
                    LikelyCause cause = switch (responseCode(item.path("fee"))) {
                        case 1 -> LikelyCause.SUBSCRIPTION;
                        case 4 -> LikelyCause.PURCHASE;
                        default -> null;
                    };
                    return PlayResolution.unavailable(level, ctx.identityKind(), "当前账号没有这首歌的播放权限",
                        new PlayFailure(PlayFailureReason.ENTITLEMENT_REQUIRED, cause, null, upstreamCode));
                }
                String rawUrl = item.path("url").isTextual() ? item.path("url").asText() : null;
                boolean hasUrl = rawUrl != null && !rawUrl.isBlank() && !"null".equals(rawUrl);
                if (!code.isMissingNode() && upstreamCode != 200) {
                    if (upstreamCode == Integer.MIN_VALUE) requireSuccessCode(code);
                    MusicErrorCode rejection = upstreamErrorCode(upstreamCode);
                    // Known account and temporary errors keep their actions. Other item codes describe the empty result.
                    if (hasUrl || rejection != MusicErrorCode.PROTOCOL_ERROR) {
                        throw MusicException.upstreamRefused(rejection, "网易云请求失败 (" + upstreamCode + ")", upstreamCode);
                    }
                }
                if (!hasUrl) {
                    return PlayResolution.unavailable(level, ctx.identityKind(), "No playable stream available",
                        new PlayFailure(PlayFailureReason.NO_AUDIO, null, null, code.isMissingNode() ? null : upstreamCode));
                }
                String url = NeteaseCrypto.upgradeKnownCdnToHttps(rawUrl);
                JsonNode trialNode = item.path("freeTrialInfo");
                boolean isTrial = trialNode.isObject();
                TrialWindow trial = null;
                if (isTrial) {
                    Long startMs = trialNode.has("start") && trialNode.get("start").isNumber()
                        ? trialNode.get("start").asLong() * 1000L : null;
                    Long endMs = trialNode.has("end") && trialNode.get("end").isNumber()
                        ? trialNode.get("end").asLong() * 1000L : null;
                    Long durationMs = (startMs != null && endMs != null && endMs >= startMs)
                        ? (endMs - startMs) : (item.has("time") ? item.get("time").asLong() : null);
                    trial = new TrialWindow(startMs, endMs, durationMs);
                }
                long expiSec = item.path("expi").asLong(0L);
                // 上游未给出期限时不要假设 20 分钟；使用短保守值，避免缓存把未知期限的地址长期复用。
                long expirySec = expiSec > 0 ? Math.min(expiSec, 1200L) : 30L;
                Double gain = item.has("gain") && item.get("gain").isNumber() ? item.get("gain").asDouble() : null;
                String type = item.path("type").asText("mp3").toLowerCase(Locale.ROOT);
                return new PlayResolution(
                    isTrial ? PlayStatus.TRIAL : PlayStatus.FULL,
                    new DirectHttpsUrl(url, true),
                    trial,
                    level,
                    item.path("level").asText(level),
                    type,
                    type,
                    item.path("br").asLong(0L),
                    gain,
                    clock.now().plusSeconds(expirySec),
                    ctx.identityKind(),
                    isTrial ? "仅支持试听片段" : null);
            });
    }

    @Override
    public Mono<PlayResolution> resolveCloudPlay(CallerContext ctx, String trackId, String requestedQuality) {
        return resolveCloudMedia(ctx, trackId, requestedQuality, true)
            .map(play -> {
                if (!(play.delivery() instanceof DirectHttpsUrl direct)) {
                    return play;
                }
                cloudMediaUrl(direct.url());
                ResourceRef ref = new ResourceRef(ID, null, ResourceKind.MEDIA, "cloud:" + trackId + ":" + play.requestedQuality());
                String mime = switch (play.codec()) {
                    case "flac" -> "audio/flac";
                    case "aac", "m4a" -> "audio/mp4";
                    default -> "audio/mpeg";
                };
                return new PlayResolution(play.status(), new SameOriginMediaRef(ref, mime, true), play.trial(),
                    play.requestedQuality(), play.actualQuality(), play.codec(), play.container(), play.bitrate(),
                    play.replayGainDb(), play.expiresAt(), play.identityKind(), play.message());
            });
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        if (ref != null && ref.kind() == ResourceKind.COVER) {
            return Mono.fromSupplier(() -> new UpstreamMediaRequest(
                "GET", CoverMediaVariants.read(ID, ref).target(sizeVariant), Map.of(), true, 5L * 1024 * 1024));
        }
        String[] parts = ref.itemId().split(":", -1);
        if (!ID.equals(ref.provider()) || ref.serverId() != null || ref.kind() != ResourceKind.MEDIA
            || parts.length != 3 || !"cloud".equals(parts[0]) || !isPositiveId(parts[1]) || !VALID_LEVELS.contains(parts[2])) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "无效的网易云云盘媒体引用"));
        }
        return resolveCloudMedia(ctx, parts[1], parts[2], false)
            .map(play -> {
                if (!(play.delivery() instanceof DirectHttpsUrl direct)) {
                    throw new MusicException(MusicErrorCode.NOT_FOUND, "网易云云盘曲目暂无播放地址");
                }
                Map<String, List<String>> headers = new LinkedHashMap<>();
                if (rangeHeader != null && !rangeHeader.isBlank()) {
                    headers.put("Range", List.of(rangeHeader));
                }
                if (ifRangeHeader != null && !ifRangeHeader.isBlank()) {
                    headers.put("If-Range", List.of(ifRangeHeader));
                }
                return new UpstreamMediaRequest("GET", cloudMediaUrl(direct.url()), headers, false, Long.MAX_VALUE);
            });
    }

    /**
     * 取 Range 时复用当前云盘播放地址。播放器主动解析时更新地址，也覆盖 CDN 提前失效后的重试。
     */
    private Mono<PlayResolution> resolveCloudMedia(
        CallerContext ctx, String trackId, String requestedQuality, boolean refresh
    ) {
        return Mono.defer(() -> {
            String id = requireId(trackId);
            String level = playLevel(requestedQuality);
            var key = new NeteaseProviderCaches.CloudMediaCache.Key(
                ctx.upstreamFingerprint(), id, level);
            return cloudMediaCache.get(key, refresh, () -> getCloudTrack(ctx, id)
                .flatMap(track -> requestTrackStream(ctx, track.ref().itemId(), level)));
        });
    }

    private static String playLevel(String requestedQuality) {
        return "high".equals(requestedQuality) ? "exhigh"
            : requestedQuality != null && VALID_LEVELS.contains(requestedQuality) ? requestedQuality : "standard";
    }

    private static String cloudMediaUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException error) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "无效的网易云云盘播放地址");
        }
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || uri.getRawUserInfo() != null
            || uri.getPort() != -1 && uri.getPort() != 443
            || !host.endsWith(".music.126.net") && !host.endsWith(".music.163.com")) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云云盘播放地址域名无效");
        }
        return value;
    }

    // ---- Lyrics ----

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        Map<String, Object> body = Map.of(
            "id", requireId(trackId), "cp", false, "tv", 0, "lv", 0, "rv", 0, "kv", 0, "yv", 0, "ytv", 0, "yrv", 0);
        return eapi(ctx, Operation.LYRICS, "/api/song/lyric/v1", body)
            .map(root -> {
                JsonNode lrc = root.path("lrc");
                String main = lyricText(root, "lrc");
                boolean instrumental = root.path("pureMusic").asBoolean(false) || lrc.path("pureMusic").asBoolean(false)
                    || root.path("yrc").path("pureMusic").asBoolean(false)
                    || root.path("ytlrc").path("pureMusic").asBoolean(false)
                    || root.path("tlyric").path("pureMusic").asBoolean(false)
                    || main != null && LRC_TAG.matcher(main).replaceAll("").strip().matches(".*纯音乐[，, ]*请欣赏[。. ]*");
                return new LyricDocument(new ResourceRef(ID, null, ResourceKind.TRACK, trackId), instrumental, false,
                    instrumental ? List.of() : lyricTracks(root, lrc, main));
            });
    }

    private static List<LyricTrack> lyricTracks(JsonNode root, JsonNode lrc, String main) {
        List<LyricTrack> tracks = new ArrayList<>();
        String wordTimed = firstNonBlankStr(lyricText(root, "yrc"), lyricText(lrc, "yrc"));
        String translation = lyricText(root, "tlyric");
        String romanization = firstNonBlankStr(lyricText(root, "romalrc"), lyricText(lrc, "romalrc"));
        addLyricIfPresent(tracks, wordTimed, "orig", "main", "yrc", "ms");
        addLyricIfPresent(tracks, main, "orig", "main", lrcFormat(main), "ms");
        addLyricIfPresent(tracks, translation, "zh-CN", "translation", lrcFormat(translation), "ms");
        addLyricIfPresent(tracks, romanization, "und", "romanization", lrcFormat(romanization), "ms");
        addWordTimedCompanion(tracks, firstNonBlankStr(lyricText(root, "ytlrc"), lyricText(lrc, "ytlrc")),
            translation, "zh-CN", "translation");
        addWordTimedCompanion(tracks, firstNonBlankStr(lyricText(root, "yromalrc"), lyricText(lrc, "yromalrc")),
            romanization, "und", "romanization");
        return tracks;
    }

    private static void addWordTimedCompanion(List<LyricTrack> tracks, String content, String lineTimed, String language, String role) {
        if (content != null && !content.isBlank() && !content.equals(lineTimed)) {
            String format = content.matches("(?s).*\\[\\d+,\\d+].*") ? "yrc" : lrcFormat(content);
            tracks.add(new LyricTrack(language, role, format, "1", "ms", content, lyricPlainText(content), "wordByWord"));
        }
    }

    private static String lyricText(JsonNode root, String field) {
        JsonNode node = root.path(field);
        return node.isTextual() ? node.asText() : node.path("lyric").asText(null);
    }

    private static String lrcFormat(String content) {
        return content != null && ENHANCED_LRC.matcher(content).find() ? "enhanced-lrc" : "lrc";
    }

    @Override
    public Mono<LyricDocument> getCloudLyrics(CallerContext ctx, String trackId) {
        return getCloudTrack(ctx, trackId).then(Mono.defer(() -> getProfile(ctx)))
            .flatMap(profile -> personalEapi(ctx, Operation.CLOUD_LYRICS, "/api/cloud/lyric/get",
                Map.of("userId", profile.accountId(), "songId", trackId, "lv", -1, "kv", -1)))
            .map(root -> {
                JsonNode data = root.path("data");
                String content = firstNonBlankStr(firstNonBlankStr(lyricText(root, "lrc"), lyricText(data, "lrc")),
                    firstNonBlankStr(lyricText(root, "lyric"), lyricText(data, "lyric")));
                List<LyricTrack> tracks = new ArrayList<>();
                addLyricIfPresent(tracks, content, "orig", "main", lrcFormat(content), "ms");
                return new LyricDocument(new ResourceRef(ID, null, ResourceKind.CLOUD_TRACK, trackId), false, false, tracks);
            });
    }

    @Override
    public Mono<List<ChorusRange>> getChorusRanges(CallerContext ctx, String trackId) {
        return eapiPc(ctx, Operation.LYRIC_CHORUS, "/api/song/chorus", Map.of("ids", "[" + requireId(trackId) + "]"))
            .map(root -> firstArray(root.path("chorus"), root.path("data")).valueStream()
                .filter(row -> row.path("startTime").asLong(-1) >= 0
                    && row.path("endTime").asLong(-1) > row.path("startTime").asLong())
                .map(row -> new ChorusRange(row.path("startTime").asLong(), row.path("endTime").asLong()))
                .toList());
    }

    @Override
    public Mono<String> getAlternateArtistName(CallerContext ctx, String trackId) {
        return getTracks(ctx, List.of(requireId(trackId))).flatMap(tracks ->
            tracks.isEmpty() ? Mono.empty() : Mono.justOrEmpty(tracks.getFirst().metadata().alternateArtistName()));
    }

    @Override
    public Mono<TrackReplacement> getTrackReplacement(CallerContext ctx, String trackId) {
        return readSongDetails(ctx, List.of(requireId(trackId))).flatMap(root -> {
            JsonNode origin = requireArray(root.path("songs"), "曲目详情").valueStream()
                .filter(song -> trackId.equals(song.path("id").asText()))
                .findFirst().orElse(MissingNode.getInstance());
            if (origin.isMissingNode() || !isCatalogSong(origin)
                || classifyAvailability(origin, trackPrivilege(origin, root.path("privileges"))) != AvailabilityHint.UNAVAILABLE) {
                return Mono.empty();
            }
            JsonNode replacementHint = origin.path("noCopyrightRcmd");
            String alternateId = replacementHint.path("songId").asText();
            String label = firstText(replacementHint, "typeDesc");
            Mono<TrackReplacement> fromHint = isPositiveId(alternateId) && !trackId.equals(alternateId)
                ? getTracks(ctx, List.of(alternateId)).flatMapIterable(tracks -> tracks)
                    .filter(track -> track.availabilityHint() != AvailabilityHint.UNAVAILABLE)
                    .next().map(track -> new TrackReplacement(track, label))
                : Mono.empty();
            return fromHint.switchIfEmpty(Mono.defer(() -> recommendReplacement(ctx, trackId, label)));
        });
    }

    private Mono<TrackReplacement> recommendReplacement(CallerContext ctx, String trackId, String originalLabel) {
        return eapiPc(ctx, Operation.TRACK_REPLACEMENT, "/api/song/copyright/rcmd", Map.of("songid", trackId)).flatMap(root -> {
            JsonNode data = root.path("data");
            JsonNode song = data.path("rcmd");
            String alternateId = song.path("id").asText();
            JsonNode privilege = data.path("sp").isObject() ? data.path("sp") : song.path("privilege");
            if (!isPositiveId(alternateId) || trackId.equals(alternateId) || !isCatalogSong(song)
                || classifyAvailability(song, privilege) == AvailabilityHint.UNAVAILABLE) {
                return Mono.empty();
            }
            String label = firstNonBlankStr(firstText(data.path("originSong").path("noCopyrightRcmd"), "typeDesc"), originalLabel);
            return Mono.just(new TrackReplacement(mapTrack(song, privilege), label));
        });
    }

    private static JsonNode trackPrivilege(JsonNode song, JsonNode privileges) {
        String id = song.path("id").asText();
        return privileges.valueStream().filter(priv -> id.equals(priv.path("id").asText()))
            .findFirst().orElse(song.path("privilege"));
    }

    // ---- Auth ----

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        String existingDevId = deviceFields == null ? null : deviceFields.get("deviceId");
        String devId = (existingDevId == null || existingDevId.isBlank())
            ? NeteaseCrypto.randomDeviceIdHex()
            : existingDevId.trim();
        String existingNmtid = deviceFields == null ? null : deviceFields.get("nmtid");
        return switch (flowId) {
            case "qr" -> rawEapi("/api/login/qrcode/unikey", Map.of("type", 3), devId, existingNmtid)
                .map(resp -> {
                    int code = resp.json().path("code").asInt(-1);
                    String key = resp.json().path("unikey").asText("");
                    if ((code != -1 && code != 200) || key.isEmpty()) {
                        String msg = resp.json().path("message").asText(resp.json().path("msg").asText("Failed to obtain NetEase QR unikey"));
                        throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "获取网易云二维码失败 (" + code + "): " + msg);
                    }
                    String qrUrl = "https://music.163.com/login?codekey=" + urlEncode(key);
                    Map<String, String> state = new LinkedHashMap<>();
                    state.put("unikey", key);
                    state.put("deviceId", devId);
                    String respNmtid = extractCookieValue(resp.cookieHeader(), "NMTID");
                    if (respNmtid != null && !respNmtid.isBlank()) {
                        state.put("nmtid", respNmtid);
                    } else if (existingNmtid != null && !existingNmtid.isBlank()) {
                        state.put("nmtid", existingNmtid);
                    }
                    return new AuthStartResult("qr", key, qrUrl, null, false, false,
                        clock.now().plus(Duration.ofMinutes(3)),
                        Map.copyOf(state), "请使用网易云音乐 App 扫码");
                });
            case "sms" -> {
                String phone = requireField(input, "phone");
                String ctcode = normalizeCountryCode(firstNonBlank(input, "countryCode", "countrycode", "ctcode"));
                yield rawWeapi(
                    "/weapi/sms/captcha/sent",
                    Map.of("cellphone", phone, "ctcode", ctcode, "secrete", "music_middleuser_pclogin"),
                    null,
                    devId,
                    existingNmtid)
                    .map(resp -> {
                        int code = resp.json().path("code").asInt(-1);
                        if (code != 200) {
                            String upMsg = resp.json().path("message").asText(resp.json().path("msg").asText(""));
                            if (code == 8821 || code == 8810) {
                                throw upstreamRejection(code);
                            }
                            if (code == 405 || code == 406) {
                                throw new MusicException(MusicErrorCode.RATE_LIMITED,
                                    upMsg.isBlank() ? "发送验证码过于频繁，请稍后再试" : upMsg);
                            }
                            if (code == 400) {
                                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                                    upMsg.isBlank() ? "手机号格式有误或暂不支持" : upMsg);
                            }
                            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE,
                                (upMsg.isBlank() ? "网易云暂时无法发送验证码" : upMsg) + " (" + code + ")");
                        }
                        Map<String, String> state = new LinkedHashMap<>();
                        state.put("phone", phone);
                        state.put("countryCode", ctcode);
                        state.put("deviceId", devId);
                        String respNmtid = extractCookieValue(resp.cookieHeader(), "NMTID");
                        if (respNmtid != null && !respNmtid.isBlank()) {
                            state.put("nmtid", respNmtid);
                        } else if (existingNmtid != null && !existingNmtid.isBlank()) {
                            state.put("nmtid", existingNmtid);
                        }
                        return new AuthStartResult("sms", null, null, null, true, true,
                            clock.now().plus(Duration.ofMinutes(5)),
                            Map.copyOf(state), "验证码已发送");
                    });
            }
            case "password", "cookie" -> {
                // 仅保留本站分配的设备信息，凭据由 confirm 一次性提交。
                Map<String, String> state = new LinkedHashMap<>();
                state.put("deviceId", devId);
                if (existingNmtid != null && !existingNmtid.isBlank()) {
                    state.put("nmtid", existingNmtid);
                }
                yield Mono.just(new AuthStartResult(flowId, null, null, null, false, true,
                    clock.now().plus(Duration.ofMinutes(5)), Map.copyOf(state),
                    "cookie".equals(flowId) ? "请提交本人的网易云音乐 Cookie" : "请提交手机号与密码"));
            }
            default -> Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported flow: " + flowId));
        };
    }

    @Override
    public Mono<AuthPollResult> pollAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        if (!"qr".equals(flowId)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Polling only supported for qr"));
        }
        String key = sessionState.get("unikey");
        if (key == null || key.isEmpty()) {
            return Mono.error(new MusicException(MusicErrorCode.GONE, "Missing QR unikey"));
        }
        String devId = sessionState.getOrDefault("deviceId", deviceFields.getOrDefault("deviceId", ""));
        String nmtid = firstNonBlankStr(sessionState.get("nmtid"), deviceFields.get("nmtid"));
        return rawEapi("/api/login/qrcode/client/login", Map.of("key", key, "type", 3), devId, nmtid)
            .map(resp -> {
                int code = resp.json().path("code").asInt(0);
                String msg = resp.json().path("message").asText(resp.json().path("msg").asText(""));
                return switch (code) {
                    case 800 -> new AuthPollResult(PollState.EXPIRED, "800", "qr_expired", "二维码已过期，请刷新", msg, null, null, false, Map.of(), Map.of());
                    case 801 -> new AuthPollResult(PollState.WAITING, "801", null, null, msg, null, null, false, Map.of(), Map.of());
                    case 802 -> new AuthPollResult(PollState.SCANNED, "802", null, null, msg,
                        resp.json().path("nickname").asText(null),
                        NeteaseCrypto.upgradeKnownCdnToHttps(resp.json().path("avatarUrl").asText(null)),
                        false, Map.of(), Map.of());
                    case 803 -> {
                        String cookie = resp.cookieHeader();
                        if (!hasMusicU(cookie)) {
                            yield new AuthPollResult(PollState.REJECTED, "803", "missing_cookie",
                                "网易云未返回有效登录凭据，请刷新重试", msg, null, null, false, Map.of(), Map.of());
                        }
                        Map<String, String> updated = new LinkedHashMap<>();
                        updated.put("cookie", cookie);
                        updated.put("deviceId", devId);
                        String respNmtid = extractCookieValue(cookie, "NMTID");
                        if (respNmtid != null && !respNmtid.isBlank()) {
                            updated.put("nmtid", respNmtid);
                        } else if (nmtid != null && !nmtid.isBlank()) {
                            updated.put("nmtid", nmtid);
                        }
                        yield new AuthPollResult(PollState.CONFIRMED, "803", null, null, msg, null, null, false,
                            Map.copyOf(updated), Map.of("cookie", cookie));
                    }
                    default -> {
                        String hint = msg != null && !msg.isBlank()
                            ? "扫码确认未完成 (" + code + "): " + msg
                            : "扫码确认被拒绝 (" + code + ")";
                        yield new AuthPollResult(PollState.REJECTED, String.valueOf(code), "upstream_rejected",
                            hint, msg, null, null, false, Map.of(), Map.of());
                    }
                };
            });
    }

    @Override
    public Mono<AuthConfirmResult> confirmAuth(
        String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String rawDev = sessionState.getOrDefault("deviceId", deviceFields.getOrDefault("deviceId", ""));
        String devId = rawDev.isBlank() ? NeteaseCrypto.randomDeviceIdHex() : rawDev.trim();
        String nmtid = firstNonBlankStr(sessionState.get("nmtid"), deviceFields.get("nmtid"));
        Mono<String> cookieMono = switch (flowId) {
            case "cookie" -> Mono.fromCallable(() -> importedCookie(input.get("cookie")));
            case "qr" -> {
                String c = sessionState.get("cookie");
                yield !hasMusicU(c)
                    ? Mono.error(new MusicException(MusicErrorCode.CONFLICT, "扫码登录凭据缺失，请刷新二维码后重新扫码"))
                    : Mono.just(c);
            }
            case "sms" -> {
                String phone = firstNonBlankStr(firstNonBlank(input, "phone", "cellphone"), sessionState.get("phone"));
                if (phone == null) {
                    yield Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing required field: phone"));
                }
                String ctcode = normalizeCountryCode(
                    firstNonBlankStr(firstNonBlank(input, "countryCode", "countrycode", "ctcode"), sessionState.get("countryCode")));
                String captcha = firstNonBlank(input, "captcha", "code");
                if (captcha == null) {
                    yield Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing required field: captcha"));
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("type", "1");
                body.put("https", "true");
                body.put("phone", phone);
                body.put("countrycode", ctcode);
                body.put("captcha", captcha);
                body.put("remember", "true");
                body.put("secureCaptcha", "");
                yield rawWeapi("/weapi/w/login/cellphone", body, null, devId, nmtid)
                    .map(NeteaseProvider::requireLoginOkCookie);
            }
            case "password" -> {
                String phone = requireField(input, "phone");
                String ctcode = normalizeCountryCode(firstNonBlank(input, "countryCode", "countrycode", "ctcode"));
                String pwd = requireField(input, "password");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("type", "1");
                body.put("https", "true");
                body.put("phone", phone);
                body.put("countrycode", ctcode);
                body.put("password", NeteaseCrypto.md5Hex(pwd));
                body.put("remember", "true");
                body.put("secureCaptcha", "");
                yield rawWeapi("/weapi/w/login/cellphone", body, null, devId, nmtid)
                    .map(NeteaseProvider::requireLoginOkCookie);
            }
            default -> Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported flow: " + flowId));
        };
        return cookieMono.flatMap(cookie -> {
            if (cookie == null || cookie.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "Upstream did not issue session cookie"));
            }
            Map<String, String> outDev = new LinkedHashMap<>();
            outDev.put("deviceId", devId);
            String resolvedNmtid = firstNonBlankStr(extractCookieValue(cookie, "NMTID"), nmtid);
            if (resolvedNmtid != null) {
                outDev.put("nmtid", resolvedNmtid);
            }
            Map<String, String> finalDev = Map.copyOf(outDev);
            CallerContext temp = CallerContext.user("pending", "pending", null, null, null,
                Map.of("cookie", cookie), finalDev);
            return readProfile(temp, "cookie".equals(flowId))
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云未返回账号资料")))
                .onErrorMap(MusicException.class, error ->
                    "cookie".equals(flowId) && error.errorCode() == MusicErrorCode.REBIND_REQUIRED
                        ? new MusicException(MusicErrorCode.REBIND_REQUIRED, "网易云 Cookie 无效或已过期，请重新导入")
                        : error)
                .map(profile -> new AuthConfirmResult(
                    profile.accountId(),
                    profile,
                    Map.of("cookie", cookie),
                    finalDev,
                    false,
                    false,
                    clock.now().plus(Duration.ofDays(14))));
        });
    }

    // ---- Library Read / Write ----

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        return readProfile(ctx, false);
    }

    private Mono<UserProfile> readProfile(CallerContext ctx, boolean requireProfileId) {
        return personalWeapi(ctx, "/weapi/w/nuser/account/get", Map.of())
            .map(root -> {
                JsonNode acc = root.path("account");
                JsonNode p = root.path("profile");
                // A logged-out account response explicitly clears both fields. A generic 403
                // or a malformed success must not permanently invalidate the binding.
                if (acc.isNull() && p.isNull()) {
                    throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "NetEase account session invalid or expired");
                }
                String uid = acc.path("id").asText("");
                if (!isPositiveId(uid) || (requireProfileId || p.hasNonNull("userId"))
                    && !uid.equals(p.path("userId").asText())) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid NetEase profile identity");
                }
                int vipType = p.path("vipType").asInt(acc.path("vipType").asInt(0));
                Map<String, String> extras = new LinkedHashMap<>();
                extras.put("vipType", String.valueOf(vipType));
                String background = NeteaseCrypto.upgradeKnownCdnToHttps(firstText(p, "backgroundUrl"));
                if (background != null) {
                    extras.put("backgroundUrl", background);
                }
                return new UserProfile(
                    uid,
                    p.path("nickname").asText(acc.path("userName").asText("user-" + uid)),
                    NeteaseCrypto.upgradeKnownCdnToHttps(p.path("avatarUrl").asText(null)),
                    vipType > 0,
                    extras);
            });
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        return getProfile(ctx).flatMap(profile -> {
            String uid = profile.accountId();
            return readUserPlaylistBatches(ctx, uid)
                .flatMapIterable(batch -> visibleUserPlaylists(batch.items().stream(), uid).toList())
                .distinct(item -> item.ref().itemId())
                .collectList();
        });
    }

    @Override
    public Mono<PageResult<PlaylistSummary>> getUserPlaylistPage(CallerContext ctx, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.clamp(limit, 1, USER_PLAYLIST_BATCH);
        int end = advance(start, size);
        return getProfile(ctx).flatMap(profile -> {
            String uid = profile.accountId();
            // 网易云的小页可能超量或与后续 offset 重叠，用从首批开始的原始行顺序切页。
            return readUserPlaylistBatches(ctx, uid)
                .filter(batch -> batch.nextOffset() > start || !batch.hasMore())
                .takeUntil(batch -> batch.nextOffset() >= end)
                .collectList()
                .filter(batches -> !batches.isEmpty())
                .map(batches -> {
                    var last = batches.getLast();
                    int nextOffset = Math.clamp(last.nextOffset(), start, end);
                    var rows = batches.stream().flatMap(batch -> batch.items().stream())
                        .skip(start - batches.getFirst().offset()).limit(size);
                    return new PageResult<>(visibleUserPlaylists(rows, uid).toList(), start, size, last.total(),
                        nextOffset < last.nextOffset() || last.hasMore(), nextOffset);
                });
        });
    }

    private Stream<PlaylistSummary> visibleUserPlaylists(Stream<JsonNode> rows, String uid) {
        return rows.filter(row -> isPositiveId(row.path("id").asText()))
            .filter(row -> row.path("privacy").asInt(0) != 10 || isPlaylistMember(row, uid))
            .map(row -> mapPlaylist(row, uid));
    }

    private Flux<PageResult<JsonNode>> readUserPlaylistBatches(CallerContext ctx, String uid) {
        Set<List<String>> seenPages = new LinkedHashSet<>();
        return readUserPlaylistBatch(ctx, uid, 0)
            .expand(batch -> batch.hasMore() ? readUserPlaylistBatch(ctx, uid, batch.nextOffset()) : Mono.empty())
            .handle((batch, sink) -> {
                List<String> rawRowKeys = batch.items().stream().map(row -> {
                    String id = row.path("id").asText();
                    return isPositiveId(id) ? id : "row:" + row;
                }).toList();
                if (!rawRowKeys.isEmpty() && !seenPages.add(rawRowKeys)) {
                    sink.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云歌单分页未推进"));
                } else {
                    sink.next(batch);
                }
            });
    }

    private Mono<PageResult<JsonNode>> readUserPlaylistBatch(CallerContext ctx, String uid, int offset) {
        return personalWeapi(ctx, "/weapi/user/playlist",
            Map.of("uid", uid, "limit", USER_PLAYLIST_BATCH, "offset", offset, "includeVideo", true))
            .map(root -> {
                JsonNode rows = requireArray(root.path("playlist"), "用户歌单");
                JsonNode more = root.path("more");
                var page = pageOf(rows.valueStream().toList(), rows, offset, USER_PLAYLIST_BATCH,
                    root.path("count").asInt(-1), more);
                if (more.asBoolean(false) && page.nextOffset() <= offset) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云歌单分页未推进");
                }
                return page;
            });
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        return getProfile(ctx).flatMap(profile ->
            personalWeapi(ctx, "/weapi/song/like/get", Map.of("uid", profile.accountId()))
                .map(root -> {
                    Set<String> ids = new LinkedHashSet<>();
                    for (JsonNode id : requireArray(root.path("ids"), "红心列表")) {
                        if (isPositiveId(id.asText())) {
                            ids.add(id.asText());
                        }
                    }
                    return Set.copyOf(ids);
                }));
    }

    @Override
    public Mono<Long> getLikedTrackCount(CallerContext ctx) {
        return getLikedTrackIds(ctx).map(ids -> (long) ids.size());
    }

    @Override
    public Mono<Map<String, Boolean>> areTracksLiked(CallerContext ctx, List<String> trackIds) {
        return getLikedTrackIds(ctx).map(liked -> {
            Map<String, Boolean> states = new LinkedHashMap<>();
            for (String trackId : trackIds) {
                states.put(trackId, liked.contains(trackId));
            }
            return states;
        });
    }

    @Override
    public Mono<List<AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
        return getSavedAlbumPage(ctx, offset, limit).map(PageResult::items);
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getSavedAlbumPage(CallerContext ctx, int offset, int limit) {
        int pageOffset = Math.max(0, offset);
        int pageSize = Math.clamp(limit, 1, 200);
        return personalWeapi(ctx, "/weapi/album/sublist", Map.of("offset", pageOffset, "limit", pageSize, "total", true))
            .map(root -> {
                JsonNode rows = requireArray(root.path("data"), "收藏专辑");
                return pageOf(mapAlbums(rows), rows, pageOffset, pageSize, root.path("count").asInt(-1), root.path("hasMore"));
            });
    }

    @Override
    public Mono<Boolean> getSubscriptionStatus(CallerContext ctx, ResourceKind kind, String itemId) {
        String id = requireId(itemId);
        return switch (kind) {
            case PLAYLIST -> personalEapi(ctx, Operation.PLAYLIST_SUBSCRIPTION_STATUS, "/api/playlist/detail/dynamic", Map.of("id", id, "n", 100000, "s", 0))
                .map(root -> requireBoolean(root.path("subscribed"), "歌单收藏状态"));
            case ALBUM -> personalWeapi(ctx, "/weapi/album/detail/dynamic", Map.of("id", id))
                .map(root -> requireBoolean(root.path("isSub"), "专辑收藏状态"));
            default -> Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "该资源没有网易云收藏状态"));
        };
    }

    @Override
    public Mono<List<Track>> getRecentTracks(CallerContext ctx, int limit) {
        int size = Math.clamp(limit, 1, 100);
        return personalWeapi(ctx, "/weapi/play-record/song/list", Map.of("limit", size))
            .map(root -> requireArray(root.path("data").path("list"), "最近播放").valueStream()
                .limit(size)
                .map(row -> {
                    Track track = mapPersonalTrack(row.path("data"), null);
                    return track != null ? track : mapPersonalTrack(row.path("song"), null);
                })
                .filter(Objects::nonNull)
                .toList());
    }

    @Override
    public Mono<CloudCollection> getCloudCollection(CallerContext ctx) {
        return getCloudTracks(ctx, 0, 1).flatMap(page -> {
            if (page.total() == 0) {
                return Mono.empty();
            }
            if (page.total() < 0) {
                return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云云盘响应缺少曲目总量"));
            }
            return getProfile(ctx).map(profile -> {
                String cover = page.items().stream().map(Track::coverUrl).filter(url -> url != null)
                    .findFirst().orElse(profile.avatarUrl());
                return new CloudCollection("-100", "音乐云盘", "网易云音乐账号的云盘歌曲", cover, page.total());
            });
        });
    }

    @Override
    public Mono<PageResult<Track>> getCloudTracks(CallerContext ctx, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.clamp(limit, 1, 200);
        return personalWeapi(ctx, "/weapi/v1/cloud/get", Map.of("offset", start, "limit", size))
            .map(root -> {
                JsonNode rows = requireArray(root.path("data"), "云盘曲目");
                List<Track> tracks = rows.valueStream().filter(row -> isPositiveId(cloudId(row)))
                    .map(NeteaseProvider::mapCloudTrack).toList();
                return pageOf(tracks, rows, start, size, root.path("count").asInt(-1), root.path("hasMore"));
            });
    }

    private static String cloudId(JsonNode row) {
        return row.path("songId").asText(row.path("simpleSong").path("id").asText());
    }

    private static Track mapCloudTrack(JsonNode row) {
        return mapCloudTrack(row, cloudId(row), null);
    }

    private static Track mapCloudTrack(JsonNode row, String id, Long listenCount) {
        JsonNode song = songFields(row);
        JsonNode artists = firstArray(song.path("ar"), song.path("artists"));
        List<ArtistSummary> credits = mapArtists(artists);
        String uploadedArtist = firstText(row, "artist");
        if (credits.isEmpty() && uploadedArtist != null) {
            credits = List.of(new ArtistSummary(null, uploadedArtist, null, null));
        }
        JsonNode albumInfo = song.path("al").isObject() ? song.path("al") : song.path("album");
        String uploadedAlbum = firstText(row, "album");
        AlbumSummary album = albumInfo.isObject() ? mapAlbum(albumInfo)
            : uploadedAlbum == null ? null : new AlbumSummary(null, uploadedAlbum, null, null, null);
        String cover = album == null ? null : album.coverUrl();
        long fallbackDuration = row.path("duration").asLong(row.path("songLength").asLong(0L));
        long durationMs = song.path("durationMs").asLong(song.path("dt").asLong(song.path("duration").asLong(fallbackDuration)));
        return new Track(new ResourceRef(ID, null, ResourceKind.CLOUD_TRACK, id),
            firstNonBlankStr(firstText(song, "name"), firstNonBlankStr(firstText(row, "songName", "fileName"), "未知曲目")),
            credits, album, durationMs, cover, null, false, AvailabilityHint.UNKNOWN, Map.of(),
            new TrackMetadata(words(firstArray(song.path("alia"), song.path("aliases"))),
                words(firstArray(song.path("tns"), song.path("translatedNames"))), alternateArtist(artists), listenCount, null));
    }

    @Override
    public Mono<List<ListeningRankCollection>> getListeningRankCollections(CallerContext ctx) {
        return getProfile(ctx).flatMap(profile ->
            Flux.fromArray(ListeningRankRange.values())
                .concatMap(range -> readListeningRank(ctx, profile.accountId(), range)
                    .map(rows -> rankTracks(rows, 0, rows.size()))
                    .filter(songs -> !songs.isEmpty())
                    .map(songs -> {
                        String title = range == ListeningRankRange.WEEK ? "最近一周听歌排行" : "所有时间听歌排行";
                        String cover = songs.stream().map(Track::coverUrl).filter(url -> url != null)
                            .findFirst().orElse(profile.avatarUrl());
                        return new ListeningRankCollection(range, title, "网易云音乐记录的个人听歌排行", cover, songs.size());
                    }))
                .collectList());
    }

    @Override
    public Mono<PageResult<Track>> getListeningRankTracks(CallerContext ctx, ListeningRankRange range, int offset, int limit) {
        if (range == null) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "缺少听歌排行范围"));
        }
        int start = Math.max(0, offset);
        int size = Math.clamp(limit, 1, 100);
        return getProfile(ctx).flatMap(profile -> readListeningRank(ctx, profile.accountId(), range))
            .map(rows -> {
                int next = advance(start, Math.min(size, Math.max(0, rows.size() - start)));
                return new PageResult<>(rankTracks(rows, start, size), start, size, rows.size(), next < rows.size(), next);
            });
    }

    private Mono<JsonNode> readListeningRank(CallerContext ctx, String uid, ListeningRankRange range) {
        boolean weekly = range == ListeningRankRange.WEEK;
        return personalWeapi(ctx, "/weapi/v1/play/record", Map.of("uid", uid, "type", weekly ? 1 : 0))
            .map(root -> requireArray(root.path(weekly ? "weekData" : "allData"), "听歌排行"));
    }

    private static List<Track> rankTracks(JsonNode rows, int offset, int limit) {
        return rows.valueStream().skip(offset).limit(limit)
            .map(row -> mapPersonalTrack(row.path("song"), number(row.path("playCount"))))
            .filter(Objects::nonNull)
            .toList();
    }

    // ---- Recommendations ----

    @Override
    public Mono<List<Track>> getRecommendedTracks(CallerContext ctx) {
        return getDailyTracks(ctx, false);
    }

    @Override
    public Mono<List<Track>> getDailyTracks(CallerContext ctx, boolean refresh) {
        return personalWeapi(ctx, "/weapi/v3/discovery/recommend/songs", Map.of("afresh", refresh))
            .map(NeteaseProvider::recommendationTracks);
    }

    @Override
    public Mono<List<PlaylistSummary>> getRecommendedCollections(CallerContext ctx, int limit) {
        int size = Math.clamp(limit, 1, 50);
        return personalWeapi(ctx, "/weapi/personalized/playlist", Map.of("limit", size, "total", true, "n", 1000))
            .map(root -> mapPlaylists(requireArray(root.path("result"), "推荐歌单"), null));
    }

    @Override
    public Mono<List<HistoryEntry>> getHistoryEntries(CallerContext ctx) {
        return personalWeapi(ctx, "/weapi/discovery/recommend/songs/history/recent", Map.of())
            .map(root -> requireArray(firstArray(root.path("data").path("dates"), root.path("dates"), root.path("data")),
                "历史日推日期").valueStream()
                .map(row -> row.isTextual() ? row.asText() : row.path("date").asText())
                .filter(NeteaseProvider::isHistoryDate)
                .distinct()
                .map(date -> new HistoryEntry(date, date))
                .toList());
    }

    @Override
    public Mono<List<Track>> getHistoryTracks(CallerContext ctx, String entryId) {
        if (!isHistoryDate(entryId)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "无效的网易云历史日推日期"));
        }
        return personalWeapi(ctx, "/weapi/discovery/recommend/songs/history/detail", Map.of("date", entryId))
            .map(NeteaseProvider::recommendationTracks);
    }

    private static boolean isHistoryDate(String date) {
        if (date == null || date.length() != 10) {
            return false;
        }
        try {
            return date.equals(LocalDate.parse(date).toString());
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    @Override
    public Mono<List<Track>> getPersonalFm(CallerContext ctx, PersonalFmRequest options) {
        return Mono.defer(() -> {
            requirePersonal(ctx);
            String mode = NeteaseFmCatalog.validate(options);
            Mono<List<Track>> defaultFm = Mono.defer(() ->
                personalWeapi(ctx, "/weapi/v1/radio/get", Map.of()).map(NeteaseProvider::fmTracks));
            if ("DEFAULT".equals(mode)) {
                return defaultFm;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("mode", mode);
            body.put("limit", 3);
            if ("SCENE_RCMD".equals(mode) && options.submode() != null && !options.submode().isBlank()) {
                body.put("subMode", options.submode());
            }
            return personalEapi(ctx, null, "/api/v1/radio/get", body)
                .map(NeteaseProvider::fmTracks)
                .filter(songs -> !songs.isEmpty())
                .onErrorResume(MusicException.class, error -> {
                    return error.errorCode() == MusicErrorCode.NOT_FOUND || error.errorCode() == MusicErrorCode.INVALID_ARGUMENT
                        ? Mono.empty() : Mono.error(error);
                })
                .switchIfEmpty(defaultFm);
        });
    }

    @Override
    public Mono<PersonalFmCatalog> getPersonalFmCatalog(CallerContext ctx, String station) {
        return Mono.fromSupplier(() -> {
            requirePersonal(ctx);
            NeteaseFmCatalog.requireNoStation(station);
            return NeteaseFmCatalog.CATALOG;
        });
    }

    private static List<Track> fmTracks(JsonNode root) {
        return mapTracksWithPrivileges(requireArray(root.path("data"), "私人 FM 曲目"), root.path("privileges"));
    }

    @Override
    public Mono<DailyDislikeResult> dislikeDailyTrack(CallerContext ctx, String trackId) {
        return personalWeapi(ctx, "/weapi/v2/discovery/recommend/dislike",
            Map.of("resId", requireId(trackId), "resType", 4, "sceneType", 1), 432).map(root -> {
                boolean limitReached = root.path("code").asInt() == 432;
                JsonNode replacement = root.path("data");
                Track track = !limitReached && isPositiveId(replacement.path("id").asText())
                    ? mapTrack(replacement, replacement.path("privilege")) : null;
                return new DailyDislikeResult(track, limitReached, false);
            });
    }

    @Override
    public Mono<List<DailyStyleGroup>> getDailyStyleGroups(CallerContext ctx) {
        return personalXeapi(ctx, "homepage/daily/song/config/get", Map.of(), true)
            .map(root -> requireArray(root.path("data").path("categorys"), "日推风格").valueStream()
                .map(NeteaseProvider::dailyStyleGroup)
                .filter(group -> isStyleId(group.id()) && !group.tags().isEmpty())
                .toList());
    }

    @Override
    public Mono<DailyStyleTracks> getDailyStyleTracks(CallerContext ctx) {
        return personalXeapi(ctx, "homepage/category/daily/song/list", Map.of(), true).map(root -> {
            JsonNode data = root.path("data");
            DailyStyleGroup chosen = dailyStyleGroup(data.path("tags"));
            DailyStyleSelection selection = isStyleId(chosen.id()) && !chosen.tags().isEmpty()
                ? new DailyStyleSelection(chosen.id(), chosen.tags().stream().map(DailyStyleTag::id).toList()) : null;
            List<Track> songs = mapTracksWithPrivileges(requireArray(data.path("dailySongs"), "风格日推曲目"),
                data.path("privileges"));
            return new DailyStyleTracks(songs, selection);
        });
    }

    @Override
    public Mono<Void> setDailyStyle(CallerContext ctx, DailyStyleSelection selection) {
        if (selection == null || selection.tagIds().isEmpty()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "网易云日推风格需要选定分组和标签"));
        }
        return Mono.defer(() -> {
            long categoryId = styleId(selection.groupId());
            List<Long> tagIds = selection.tagIds().stream().map(NeteaseProvider::styleId).distinct().toList();
            return personalXeapi(ctx, "homepage/daily/song/tag/save",
                Map.of("tags", toJson(Map.of("tagIds", tagIds, "categoryId", categoryId))), false)
                .doOnNext(root -> {
                    if (root.path("data").path("saveSuccess").isBoolean()
                        && !root.path("data").path("saveSuccess").booleanValue()) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云未确认日推风格保存");
                    }
                }).then();
        });
    }

    private static DailyStyleGroup dailyStyleGroup(JsonNode row) {
        List<DailyStyleTag> tags = row.path("tagVOList").valueStream()
            .filter(tag -> isStyleId(tag.path("tagId").asText()))
            .map(tag -> new DailyStyleTag(tag.path("tagId").asText(), tag.path("tagName").asText(tag.path("tagId").asText())))
            .toList();
        return new DailyStyleGroup(row.path("categoryId").asText(), row.path("categoryName").asText(), tags);
    }

    private static boolean isStyleId(String id) {
        return "0".equals(id) || isPositiveId(id);
    }

    private static long styleId(String id) {
        return "0".equals(id) ? 0L : Long.parseLong(requireId(id));
    }

    private static List<Track> recommendationTracks(JsonNode root) {
        JsonNode data = root.path("data");
        JsonNode songs = firstArray(data.path("dailySongs"), data.path("songs"), root.path("recommendData").path("dailySongs"),
            root.path("songs"));
        return mapTracksWithPrivileges(requireArray(songs, "推荐曲目"), firstArray(data.path("privileges"), root.path("privileges")));
    }

    private Mono<JsonNode> requireOwnedPlaylist(CallerContext ctx, String playlistId, boolean deleting) {
        return getProfile(ctx).flatMap(profile -> readPlaylist(ctx, playlistId).map(root -> {
            JsonNode playlist = root.path("playlist");
            if (!profile.accountId().equals(creatorId(playlist))) {
                throw new MusicException(MusicErrorCode.FORBIDDEN, "只能修改自己创建的网易云歌单");
            }
            if (deleting && playlist.path("specialType").asInt() == 5) {
                throw new MusicException(MusicErrorCode.FORBIDDEN, "不能删除「我喜欢的音乐」");
            }
            return playlist;
        }));
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        return personalWeapi(ctx, "/weapi/radio/like",
            Map.of("alg", "itembased", "trackId", requireId(trackId), "like", liked, "time", "3"))
            .then(Mono.fromRunnable(playlistSnapshots::invalidateAll));
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        return personalWeapi(ctx, "/weapi/playlist/create", Map.of("name", title, "privacy", isPrivate ? 10 : 0, "type", "NORMAL"))
            .map(root -> {
                JsonNode playlist = root.path("playlist");
                if (isPositiveId(playlist.path("id").asText())) {
                    PlaylistSummary s = mapPlaylist(playlist, null);
                    return new PlaylistSummary(s.ref(), s.title(), s.description(), s.coverUrl(), s.coverProxyRef(),
                        s.creatorName(), s.creatorId(), s.trackCount(), true, s.isPrivate(), s.revision());
                }
                String id = root.path("id").asText();
                if (!isPositiveId(id)) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云未返回新歌单 ID");
                }
                return new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST, id), title, "",
                    null, null, "", "", 0, true, isPrivate, null);
            });
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        return requireOwnedPlaylist(ctx, playlistId, true)
            .flatMap(playlist -> personalWeapi(ctx, "/weapi/playlist/remove", Map.of("ids", "[" + playlistId + "]")))
            .then(Mono.fromRunnable(playlistSnapshots::invalidateAll));
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        return updatePlaylistTracks(ctx, playlistId, trackIds, "add");
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        return updatePlaylistTracks(ctx, playlistId, trackIds, "del");
    }

    private Mono<Void> updatePlaylistTracks(CallerContext ctx, String playlistId, List<String> trackIds, String operation) {
        if (trackIds == null || trackIds.isEmpty()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "网易云歌单操作需要曲目 ID"));
        }
        List<String> ids = trackIds.stream().map(NeteaseProvider::requireId).toList();
        return requireOwnedPlaylist(ctx, playlistId, false)
            .flatMap(playlist -> personalWeapi(ctx, "/weapi/playlist/manipulate/tracks",
                Map.of("op", operation, "pid", playlistId, "trackIds", toJson(ids), "imme", "true")))
            .then(Mono.fromRunnable(playlistSnapshots::invalidateAll));
    }

    @Override
    public Mono<Void> setPlaylistSubscribed(CallerContext ctx, String playlistId, boolean subscribed) {
        String path = subscribed ? "/weapi/playlist/subscribe" : "/weapi/playlist/unsubscribe";
        return personalWeapi(ctx, path, Map.of("id", requireId(playlistId)))
            .then(Mono.fromRunnable(playlistSnapshots::invalidateAll));
    }

    @Override
    public Mono<Void> setAlbumSubscribed(CallerContext ctx, String albumId, boolean subscribed) {
        String path = subscribed ? "/weapi/album/sub" : "/weapi/album/unsub";
        return personalWeapi(ctx, path, Map.of("id", requireId(albumId))).then();
    }

    // ---- Internal HTTP helpers ----

    private record RawResp(JsonNode json, String cookieHeader, int httpStatus) {
    }

    private Mono<String> resolveCookie(CallerContext ctx) {
        if (ctx.identityKind() == IdentityKind.USER) {
            String c = ctx.credentials().get("cookie");
            if (extractCookieValue(c, "MUSIC_U") == null) {
                return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing NetEase user cookie"));
            }
            String devId = ctx.deviceCredentials().getOrDefault("deviceId", "");
            String nmtid = ctx.deviceCredentials().get("nmtid");
            return Mono.just(buildClientCookie(c, devId, nmtid, true));
        }
        return Mono.defer(this::resolveGuestSession).map(GuestSession::cookie);
    }

    private synchronized Mono<GuestSession> resolveGuestSession() {
        GuestSession cached = guestSession.get();
        if (cached != null && clock.now().isBefore(cached.expiresAt())) {
            return Mono.just(cached);
        }
        if (guestRegistration != null) {
            return guestRegistration;
        }
        String devId = NeteaseCrypto.randomGuestDeviceId();
        String encoded = NeteaseCrypto.encodeAnonymousUsername(devId);
        guestRegistration = Mono.defer(() -> rawWeapi("/weapi/register/anonimous", Map.of("username", encoded), null, devId, null))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云未返回游客注册结果")))
            .map(resp -> {
                JsonNode root = checkedResponse(resp);
                Map<String, String> fields = cookieFields(resp.cookieHeader());
                fields.remove("MUSIC_U");
                String token = firstNonBlankStr(fields.get("MUSIC_A"), firstText(root, "musicA"));
                if (token == null || token.indexOf(';') >= 0 || token.chars().anyMatch(Character::isWhitespace)) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云未返回有效游客凭据");
                }
                fields.put("MUSIC_A", token);
                String cookie = buildClientCookie(cookieHeader(fields), devId, fields.get("NMTID"), true);
                return new GuestSession(cookie, clock.now().plus(Duration.ofHours(6)), ConcurrentHashMap.newKeySet());
            })
            // 游客注册参数由插件生成，拒绝注册不代表调用方的歌单或歌曲 ID 有误。
            .onErrorMap(MusicException.class, error -> error.errorCode() == MusicErrorCode.INVALID_ARGUMENT
                ? new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云游客初始化失败，请稍后重试", error)
                : error)
            // 成功时先结束单飞，否则同步发起的下一次查询可能重用已失效的注册结果。失败仍由本批共享。
            .doOnSuccess(this::finishGuestRegistration)
            .doFinally(signal -> {
                if (signal != SignalType.ON_COMPLETE) finishGuestRegistration(null);
            })
            .cache();
        return guestRegistration;
    }

    private synchronized void finishGuestRegistration(GuestSession session) {
        if (session != null) {
            guestSession.set(session);
        }
        guestRegistration = null;
    }

    private static void requirePersonal(CallerContext ctx) {
        if (ctx.identityKind() != IdentityKind.USER) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "此操作需要本人网易云绑定");
        }
    }

    private Mono<JsonNode> personalWeapi(CallerContext ctx, String path, Map<String, Object> body, int... additionalCodes) {
        return Mono.defer(() -> {
            requirePersonal(ctx);
            return weapi(ctx, path, body, additionalCodes);
        });
    }

    Mono<JsonNode> weapi(CallerContext ctx, String path, Map<String, Object> body, int... additionalCodes) {
        // 探索页各栏的访问条件可能不同。按公开接口分别记录成功，不保存动态资源 ID。
        String read = switch (path) {
            case "/weapi/toplist", "/weapi/playlist/list", "/weapi/v3/song/detail", "/weapi/search/suggest/keyword",
                "/weapi/homepage/block/page", "/weapi/v1/discovery/new/songs", "/weapi/v1/discovery/simiSong",
                "/weapi/album/new" -> path;
            case String p when p.startsWith("/weapi/v1/album/") -> "/weapi/v1/album/";
            case String p when p.startsWith("/weapi/artist/albums/") -> "/weapi/artist/albums/";
            default -> null;
        };
        return checkedRequest(ctx, read, false, cookie -> postWeapi(path, body, cookie,
            ctx.deviceCredentials().get("deviceId"), ctx.deviceCredentials().get("nmtid")), additionalCodes);
    }

    private Mono<JsonNode> checkedRequest(CallerContext ctx, String read, boolean encrypted,
        Function<String, Mono<SafeHttpClient.Response>> send, int... additionalCodes) {
        // 301 也可能表示资源要求登录。排除播放和私密性未知的歌单详情，只采信本会话成功过的公开查询。
        if (ctx.identityKind() != IdentityKind.GUEST || read == null) {
            return resolveCookie(ctx).flatMap(send)
                .map(resp -> checkedResponse(parseJsonResponse(resp, encrypted), additionalCodes));
        }
        return Mono.defer(this::resolveGuestSession).flatMap(session -> {
            boolean previouslySucceeded = session.successfulReads().contains(read);
            return send.apply(session.cookie()).map(resp -> {
                JsonNode root = parseResponseBody(resp, encrypted);
                if (previouslySucceeded && resp.status() >= 200 && resp.status() < 300 && loginRequired(root)) {
                    guestSession.compareAndSet(session, null);
                }
                JsonNode result = checkedResponse(checkEnvelope(resp, root), additionalCodes);
                session.successfulReads().add(read);
                return result;
            });
        });
    }

    private static boolean loginRequired(JsonNode root) {
        int code = responseCode(root.path("code"));
        return code == 301 || ((!root.has("code") || code == 200)
            && responseCode(root.path("body").path("code")) == 301);
    }

    private Mono<RawResp> rawWeapi(
        String path,
        Map<String, Object> body,
        String cookie,
        String deviceId,
        String nmtid
    ) {
        return postWeapi(path, body, cookie, deviceId, nmtid).map(resp -> parseJsonResponse(resp, false));
    }

    private Mono<SafeHttpClient.Response> postWeapi(
        String path, Map<String, Object> body, String cookie, String deviceId, String nmtid
    ) {
        String fullCookie = buildClientCookie(cookie, deviceId, nmtid, true);
        Map<String, Object> mutable = new LinkedHashMap<>(body);
        mutable.putIfAbsent("e_r", false);
        mutable.putIfAbsent("csrf_token", extractCsrf(fullCookie));
        Map<String, String> enc = NeteaseCrypto.weapi(toJson(mutable));
        byte[] form = formEncode(enc).getBytes(StandardCharsets.UTF_8);
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/x-www-form-urlencoded"),
            "User-Agent", List.of(USER_AGENT),
            "Referer", List.of(BASE),
            "Cookie", List.of(fullCookie)
        );
        return http.execute(SafeHttpClient.Request.post(BASE + path, headers, form, null));
    }

    private Mono<RawResp> rawEapi(String apiPath, Map<String, Object> body, String deviceId, String nmtid) {
        long nowMs = clock.now().toEpochMilli();
        String devId = (deviceId == null || deviceId.isBlank()) ? NeteaseCrypto.randomDeviceIdHex() : deviceId;
        Map<String, String> header = new LinkedHashMap<>();
        header.put("osver", "Microsoft-Windows-10-Professional-build-19045-64bit");
        header.put("deviceId", devId);
        header.put("os", "pc");
        header.put("appver", "3.1.17.204416");
        header.put("versioncode", "140");
        header.put("mobilename", "");
        header.put("buildver", String.valueOf(nowMs / 1000L));
        header.put("resolution", "1920x1080");
        header.put("__csrf", "");
        header.put("channel", "netease");
        header.put("requestId", requestId(nowMs));
        if (nmtid != null && !nmtid.isBlank()) {
            header.put("NMTID", nmtid.trim());
        }
        String cookieHeader = header.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .reduce((a, b) -> a + "; " + b)
            .orElse("");
        Map<String, Object> mutable = new LinkedHashMap<>(body);
        mutable.put("e_r", false);
        mutable.put("header", header);
        Map<String, String> enc = NeteaseCrypto.eapi(apiPath, toJson(mutable));
        byte[] form = formEncode(enc).getBytes(StandardCharsets.UTF_8);
        String url = "https://interfacepc.music.163.com" + apiPath.replaceFirst("^/api/", "/eapi/");
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/x-www-form-urlencoded"),
            "User-Agent", List.of("NeteaseMusic 9.0.90/5038 (iPhone; iOS 16.2; zh_CN)"),
            "Cookie", List.of(cookieHeader)
        );
        return http.execute(SafeHttpClient.Request.post(url, headers, form, null))
            .map(resp -> parseJsonResponse(resp, true));
    }

    private Mono<JsonNode> eapi(CallerContext ctx, Operation read, String apiPath, Map<String, Object> body) {
        return eapiAt(ctx, read, EAPI_BASE, apiPath, body);
    }

    private Mono<JsonNode> eapiPc(CallerContext ctx, Operation read, String apiPath, Map<String, Object> body) {
        return eapiAt(ctx, read, PC_API_BASE, apiPath, body);
    }

    private Mono<JsonNode> personalEapi(CallerContext ctx, Operation read, String apiPath, Map<String, Object> body) {
        return Mono.defer(() -> {
            requirePersonal(ctx);
            return eapiPc(ctx, read, apiPath, body);
        });
    }

    private Mono<JsonNode> personalXeapi(CallerContext ctx, String path, Map<String, String> body, boolean readOnly) {
        return Mono.defer(() -> {
            requirePersonal(ctx);
            return resolveCookie(ctx).flatMap(cookie -> xeapi.execute(path, body, cookie, "9.1.65", readOnly));
        });
    }

    /** EAPI 以 POST 承载查询。仅显式标记的只读操作允许重放，私人电台换批等请求传 null。 */
    private Mono<JsonNode> eapiAt(
        CallerContext ctx, Operation read, String domain, String apiPath, Map<String, Object> body
    ) {
        String guestRead = read == null || read == Operation.PLAYBACK ? null : read.name();
        return checkedRequest(ctx, guestRead, true, cookie -> {
            Map<String, Object> mutable = new LinkedHashMap<>(body);
            Map<String, String> client = new LinkedHashMap<>();
            for (String key : List.of("deviceId", "os", "osver", "appver", "channel", "NMTID", "MUSIC_U", "MUSIC_A")) {
                String value = extractCookieValue(cookie, key);
                if (value != null) {
                    client.put(key, value);
                }
            }
            long nowMs = clock.now().toEpochMilli();
            client.put("buildver", String.valueOf(nowMs / 1000));
            client.put("versioncode", "140");
            client.put("requestId", requestId(nowMs));
            client.put("__csrf", extractCsrf(cookie));
            mutable.putIfAbsent("e_r", false);
            mutable.put("header", client);
            Map<String, String> enc = NeteaseCrypto.eapi(apiPath, toJson(mutable));
            byte[] form = formEncode(enc).getBytes(StandardCharsets.UTF_8);
            String url = domain + apiPath.replaceFirst("^/api/", "/eapi/");
            Map<String, List<String>> headers = Map.of(
                "Content-Type", List.of("application/x-www-form-urlencoded"),
                "User-Agent", List.of(USER_AGENT),
                "Referer", List.of(BASE),
                "Cookie", List.of(cookie)
            );
            var request = SafeHttpClient.Request.post(url, headers, form, null);
            return read == null ? http.execute(request) : http.executeRead(request, read);
        });
    }

    private static RawResp parseJsonResponse(SafeHttpClient.Response resp, boolean allowEapiDecrypt) {
        return checkEnvelope(resp, parseResponseBody(resp, allowEapiDecrypt));
    }

    private static JsonNode parseResponseBody(SafeHttpClient.Response resp, boolean allowEapiDecrypt) {
        if (resp.status() == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "NetEase rate limited", resp.retryAfter(), null);
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "NetEase upstream HTTP " + resp.status(),
                resp.retryAfter(), null);
        }
        byte[] bytes = resp.body() == null ? new byte[0] : resp.body();
        String text = new String(bytes, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = MAPPER.readTree(text);
        } catch (Exception first) {
            if (allowEapiDecrypt && bytes.length > 0) {
                try {
                    root = MAPPER.readTree(NeteaseCrypto.eapiResDecrypt(bytes, false));
                } catch (Exception second) {
                    if (resp.status() >= 400) {
                        throw upstreamRejection(resp.status());
                    }
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid NetEase encrypted payload", second);
                }
            } else {
                if (resp.status() >= 400) {
                    throw upstreamRejection(resp.status());
                }
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid NetEase JSON response", first);
            }
        }
        if (root == null || !root.isObject()) {
            if (resp.status() >= 400) {
                throw upstreamRejection(resp.status());
            }
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid NetEase JSON response");
        }
        return root;
    }

    private static RawResp checkEnvelope(SafeHttpClient.Response resp, JsonNode root) {
        int code = root.path("code").asInt(200);
        if (code == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "网易云请求过于频繁，请稍后重试", resp.retryAfter(), null);
        }
        if (code == 301) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "NetEase login required (301)");
        }
        if (code == 460 || code == -460 || code == -462) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED,
                "网易云触发风控校验 (" + code + ")，请稍后重试或改用扫码登录");
        }
        return new RawResp(root, mergeSetCookies(resp.headerValues("Set-Cookie")), resp.status());
    }

    private static JsonNode checkedResponse(RawResp response, int... additionalCodes) {
        JsonNode root = response.json();
        JsonNode nested = root.path("body");
        int httpStatus = response.httpStatus();
        if (httpStatus < 200 || httpStatus >= 300) {
            throw upstreamRejection(httpStatus);
        }
        if (root.has("code")) {
            requireSuccessCode(root.path("code"), additionalCodes);
        }
        if (nested.has("code")) {
            requireSuccessCode(nested.path("code"), additionalCodes);
            return nested;
        }
        if (!root.has("code")) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云响应缺少状态码");
        }
        return root;
    }

    static JsonNode decodeResponse(SafeHttpClient.Response response, boolean encrypted) {
        return checkedResponse(parseJsonResponse(response, encrypted));
    }

    private static int responseCode(JsonNode status) {
        return status.isTextual() && status.asText().strip().matches("-?[0-9]+")
            || status.isIntegralNumber() && status.canConvertToInt()
            ? status.asInt(Integer.MIN_VALUE) : Integer.MIN_VALUE;
    }

    private static void requireSuccessCode(JsonNode status, int... additionalCodes) {
        int code = responseCode(status);
        if (code == 200) {
            return;
        }
        for (int accepted : additionalCodes) {
            if (code == accepted) {
                return;
            }
        }
        if (code == Integer.MIN_VALUE) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云返回无效状态码");
        }
        throw upstreamRejection(code);
    }

    private static MusicException upstreamRejection(int code) {
        String message = switch (code) {
            case 512 -> "歌单曲目操作冲突，请刷新歌单并核对曲目";
            case 8821, 8810 -> "网易云限制了当前登录方式，请改用扫码登录";
            default -> "网易云请求失败";
        };
        return new MusicException(upstreamErrorCode(code), message + " (" + code + ")");
    }

    private static MusicErrorCode upstreamErrorCode(int code) {
        return switch (code) {
            case 301, 401 -> MusicErrorCode.REBIND_REQUIRED;
            case 400 -> MusicErrorCode.INVALID_ARGUMENT;
            case -2, 402, 403 -> MusicErrorCode.FORBIDDEN;
            case 404 -> MusicErrorCode.NOT_FOUND;
            case 409, 512 -> MusicErrorCode.CONFLICT;
            case 8821, 8810 -> MusicErrorCode.FORBIDDEN;
            case 429, 460, -460, -462 -> MusicErrorCode.RATE_LIMITED;
            case 500, 502, 503 -> MusicErrorCode.UPSTREAM_UNAVAILABLE;
            case 504 -> MusicErrorCode.TIMEOUT;
            default -> MusicErrorCode.PROTOCOL_ERROR;
        };
    }

    private static JsonNode firstArray(JsonNode... candidates) {
        for (JsonNode candidate : candidates) {
            if (candidate.isArray()) {
                return candidate;
            }
        }
        return MissingNode.getInstance();
    }

    static JsonNode requireArray(JsonNode rows, String subject) {
        if (!rows.isArray()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云未返回" + subject + "列表");
        }
        return rows;
    }

    static boolean isPositiveId(String id) {
        return id != null && POSITIVE_ID.matcher(id).matches()
            && (id.length() < 19 || id.compareTo(Long.toString(Long.MAX_VALUE)) <= 0);
    }

    private static String requireId(String id) {
        if (!isPositiveId(id)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "无效的网易云 ID");
        }
        return id;
    }

    private static int advance(int offset, int rows) {
        return (int) Math.min(Integer.MAX_VALUE, (long) offset + rows);
    }

    private static <T> PageResult<T> pageOf(List<T> items, JsonNode rows, int offset, int limit, int total, JsonNode more) {
        int nextOffset = advance(offset, rows.size());
        boolean hasMore = nextOffset > offset && more.asBoolean(total >= 0 ? nextOffset < total : rows.size() >= limit);
        return new PageResult<>(items, offset, limit, total, hasMore, nextOffset);
    }

    private static String creatorId(JsonNode playlist) {
        return playlist.path("creator").path("userId").asText(playlist.path("userId").asText(""));
    }

    private static boolean isPlaylistMember(JsonNode playlist, String uid) {
        if (uid.equals(creatorId(playlist))) {
            return true;
        }
        JsonNode shared = playlist.path("sharedUsers");
        return shared.isArray() && shared.valueStream()
            .anyMatch(member -> uid.equals((member.isObject() ? member.path("userId") : member).asText()));
    }

    private static MusicException playlistNotVisible() {
        return new MusicException(MusicErrorCode.NOT_FOUND, "歌单不存在，或者没有权限查看");
    }

    private static JsonNode songFields(JsonNode row) {
        return row.path("simpleSong").isObject() ? row.path("simpleSong") : row;
    }

    private static boolean isCloudSong(JsonNode row) {
        JsonNode song = songFields(row);
        double type = song.path("t").asDouble(row.path("t").asDouble(0));
        return type == 1 || type == 2 || "cloud".equals(song.path("sourceType").textValue())
            || "cloud".equals(row.path("sourceType").textValue());
    }

    static boolean isCatalogSong(JsonNode row) {
        return !isCloudSong(row) && songFields(row).path("t").asInt(row.path("t").asInt(0)) == 0;
    }

    private static String mixedTrackId(JsonNode row, boolean cloud) {
        String id = row.path("id").asText();
        return cloud ? firstNonBlankStr(cloudId(row), id) : id;
    }

    private static Track mapPersonalTrack(JsonNode row, Long listenCount) {
        boolean cloud = isCloudSong(row);
        String id = mixedTrackId(row, cloud);
        if (!isPositiveId(id)) {
            return null;
        }
        return cloud ? mapCloudTrack(row, id, listenCount) : mapTrack(row, row.path("privilege"), listenCount);
    }

    static List<Track> mapTracksWithPrivileges(Iterable<JsonNode> songs, JsonNode privileges) {
        return mapTrackRows(songs, privileges, false).stream().map(Map.Entry::getValue).toList();
    }

    private static List<Map.Entry<String, Track>> mapTrackRows(Iterable<JsonNode> songs, JsonNode privileges, boolean includeCloud) {
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        for (JsonNode privilege : privileges) {
            if (privilege.hasNonNull("id")) {
                byId.put(privilege.path("id").asText(), privilege);
            }
        }
        List<Map.Entry<String, Track>> tracks = new ArrayList<>();
        for (JsonNode song : songs) {
            boolean cloud = isCloudSong(song);
            if (cloud && !includeCloud) {
                continue;
            }
            String id = mixedTrackId(song, cloud);
            if (isPositiveId(id)) {
                Track track = cloud ? mapCloudTrack(song, id, null) : mapTrack(song, byId.getOrDefault(id, song.path("privilege")));
                // 歌单按请求的歌曲 ID 拼回顺序，云盘引用仍使用本人的上传 ID。
                tracks.add(Map.entry(song.path("id").asText(id), track));
            }
        }
        return tracks;
    }

    static Track mapTrack(JsonNode s, JsonNode priv) {
        return mapTrack(s, priv, null);
    }

    private static Track mapTrack(JsonNode s, JsonNode priv, Long listenCount) {
        String id = s.path("id").asText();
        JsonNode al = s.has("al") ? s.path("al") : s.path("album");
        JsonNode ars = firstArray(s.path("ar"), s.path("artists"));
        long dt = s.path("dt").asLong(s.path("durationMs").asLong(s.path("duration").asLong(0L)));
        AlbumSummary album = al.isObject() ? mapAlbum(al) : null;
        AvailabilityHint hint = priv != null && priv.path("st").asInt(0) == -200
            && priv.path("pl").asInt(0) <= 0 && !priv.path("cs").asBoolean(false) && s.path("t").asInt(0) == 0
            ? AvailabilityHint.TAKEN_DOWN : classifyAvailability(s, priv);
        String availabilityLabel = hint == AvailabilityHint.TAKEN_DOWN
            ? s.path("noCopyrightRcmd").path("typeDesc").textValue() : null;
        return new Track(
            new ResourceRef(ID, null, ResourceKind.TRACK, id),
            s.path("name").asText(""),
            mapArtists(ars),
            album,
            dt,
            album == null ? null : album.coverUrl(),
            null,
            false,
            hint,
            Map.of("fee", String.valueOf(priv == null ? s.path("fee").asInt(0)
                : priv.path("fee").asInt(s.path("fee").asInt(0)))),
            new TrackMetadata(words(firstArray(s.path("alia"), s.path("alias"))),
                words(firstArray(s.path("tns"), s.path("transNames"))), alternateArtist(ars), listenCount,
                "https://music.163.com/#/song?id=" + id, availabilityLabel));
    }

    static AvailabilityHint classifyAvailability(JsonNode s, JsonNode priv) {
        int st = priv != null && !priv.isMissingNode() ? priv.path("st").asInt(0) : 0;
        if (st < 0) return AvailabilityHint.UNAVAILABLE;
        int fee = priv != null && priv.has("fee") ? priv.path("fee").asInt(0) : s.path("fee").asInt(0);
        return switch (fee) {
            case 0, 8 -> AvailabilityHint.FREE_FULL;
            case 1, 4 -> AvailabilityHint.VIP_OR_PAID;
            default -> AvailabilityHint.UNKNOWN;
        };
    }

    static AlbumSummary mapAlbum(JsonNode al) {
        String id = al.path("id").asText();
        ResourceRef ref = isPositiveId(id) ? new ResourceRef(ID, null, ResourceKind.ALBUM, id) : null;
        Long pt = al.has("publishTime") && al.get("publishTime").isNumber() ? al.get("publishTime").asLong() : null;
        return new AlbumSummary(
            ref,
            al.path("name").asText(""),
            NeteaseCrypto.upgradeKnownCdnToHttps(firstText(al, "picUrl", "coverUrl", "blurPicUrl")),
            null,
            pt,
            new CollectionMetadata(count(al.path("size")), null,
                words(firstArray(al.path("alias"), al.path("aliases"))), firstText(al, "publisher", "company"),
                null, null, null, null, null));
    }

    private static List<ArtistSummary> mapArtists(JsonNode arr) {
        return arr.valueStream().filter(JsonNode::isObject).map(NeteaseProvider::mapArtist).toList();
    }

    private static ArtistSummary mapArtist(JsonNode artist) {
        String id = artist.path("id").asText();
        ResourceRef ref = isPositiveId(id) ? new ResourceRef(ID, null, ResourceKind.ARTIST, id) : null;
        return new ArtistSummary(ref, artist.path("name").asText(""),
            NeteaseCrypto.upgradeKnownCdnToHttps(firstText(artist, "cover", "picUrl", "img1v1Url")), null,
            new CollectionMetadata(count(artist.path("musicSize")), count(artist.path("albumSize")),
                words(firstArray(artist.path("transNames"), artist.path("tns"), artist.path("alias"))),
                null, null, null, null, null, null));
    }

    static PlaylistSummary mapPlaylist(JsonNode p, String ownerAccountId) {
        String id = p.path("id").asText();
        JsonNode creator = p.path("creator");
        String cid = creatorId(p);
        boolean owned = ownerAccountId != null && !ownerAccountId.isBlank()
            && !cid.isBlank() && ownerAccountId.equals(cid);
        String cover = NeteaseCrypto.upgradeKnownCdnToHttps(firstText(p, "coverImgUrl", "picUrl", "coverUrl"));
        Long updatedAt = number(p.path("updateTime"));
        Long tracksUpdatedAt = number(p.path("trackUpdateTime"));
        boolean liked = owned && p.path("specialType").asInt(0) == 5;
        return new PlaylistSummary(
            new ResourceRef(ID, null, ResourceKind.PLAYLIST, id),
            p.path("name").asText(""),
            Objects.requireNonNullElse(firstText(p, "description", "copywriter"), ""),
            cover,
            null,
            creator.path("nickname").asText(""),
            cid,
            p.path("trackCount").asInt(0),
            owned,
            p.path("privacy").asInt(0) == 10,
            String.valueOf(p.path("trackUpdateTime").asLong(p.path("updateTime").asLong(0L))),
            new CollectionMetadata(count(p.path("trackCount")), null, List.of(), null,
                number(p.hasNonNull("playCount") ? p.path("playCount") : p.path("playcount")),
                updatedAt, tracksUpdatedAt, liked ? true : null, null));
    }

    static List<PlaylistSummary> mapPlaylists(JsonNode rows, String ownerId) {
        return rows.valueStream().filter(row -> isPositiveId(row.path("id").asText()))
            .map(row -> mapPlaylist(row, ownerId)).toList();
    }

    private static List<AlbumSummary> mapAlbums(JsonNode rows) {
        return rows.valueStream().filter(row -> isPositiveId(row.path("id").asText()))
            .map(NeteaseProvider::mapAlbum).toList();
    }

    static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = node.path(field).asText(null);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static Long number(JsonNode node) {
        long value = node.asLong(-1);
        return value >= 0 ? value : null;
    }

    private static Integer count(JsonNode node) {
        Long value = number(node);
        return value != null && value <= Integer.MAX_VALUE ? value.intValue() : null;
    }

    private static boolean requireBoolean(JsonNode node, String field) {
        if (!node.isBoolean()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "网易云未返回" + field);
        }
        return node.booleanValue();
    }

    private static List<String> words(JsonNode rows) {
        return rows.valueStream().filter(JsonNode::isTextual).map(JsonNode::asText)
            .map(String::strip).filter(value -> !value.isEmpty()).toList();
    }

    private static String alternateArtist(JsonNode artists) {
        List<String> names = new ArrayList<>();
        List<String> alternatives = new ArrayList<>();
        for (JsonNode artist : artists) {
            String name = artist.path("name").asText("").strip();
            if (name.isEmpty()) {
                continue;
            }
            boolean needsLatin = NON_LATIN_LETTER.matcher(name).find();
            String alternate = Stream.concat(words(artist.path("tns")).stream(),
                    words(artist.path("alias")).stream())
                .filter(value -> !name.equals(value))
                .filter(value -> needsLatin ? LATIN_LETTER.matcher(value).find() && !NON_LATIN_LETTER.matcher(value).find()
                    : NON_LATIN_LETTER.matcher(value).find())
                .findFirst().orElse(name);
            names.add(name);
            alternatives.add(alternate);
        }
        return names.equals(alternatives) ? null : String.join(", ", alternatives);
    }

    private static void addLyricIfPresent(List<LyricTrack> target, String content, String lang, String role, String fmt, String timeBase) {
        if (content != null && !content.isBlank()) {
            target.add(new LyricTrack(lang, role, fmt, "1", timeBase, content, lyricPlainText(content)));
        }
    }

    private static String lyricPlainText(String content) {
        return content.lines().map(NeteaseProvider::lyricPlainLine).collect(Collectors.joining("\n")).strip();
    }

    private static String lyricPlainLine(String raw) {
        String line = raw.strip();
        // NetEase embeds credits as JSON lines in both LRC and YRC. Preserve the displayed text only.
        if (line.startsWith("{") && line.endsWith("}")) {
            try {
                JsonNode credit = MAPPER.readTree(line);
                if (credit.has("t") && credit.path("c").isArray()) {
                    StringBuilder text = new StringBuilder();
                    for (JsonNode part : credit.path("c")) {
                        text.append(part.path("tx").asText(""));
                    }
                    return text.toString().strip();
                }
            } catch (JsonProcessingException ignored) {
                // A lyric can itself be enclosed in braces.
            }
            return line;
        }
        var timing = YRC_LINE.matcher(line);
        if (timing.find()) {
            return YRC_WORD.matcher(line.substring(timing.end())).replaceAll("").strip();
        }
        return LRC_TAG.matcher(line).replaceAll("").strip();
    }

    private static String requireLoginOkCookie(RawResp resp) {
        if (resp.json() == null || !resp.json().has("code")) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "NetEase login response missing code");
        }
        int code = resp.json().path("code").asInt(-1);
        if (code != 200) {
            String msg = resp.json().path("message").asText(resp.json().path("msg").asText(""));
            if (code == 8821 || code == 8810) {
                throw upstreamRejection(code);
            }
            if (code == 509) {
                throw new MusicException(MusicErrorCode.RATE_LIMITED,
                    msg.isBlank() ? "密码错误次数过多，请稍后再试或改用扫码" : msg);
            }
            if (code == 400) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                    msg.isBlank() ? "参数错误，请核对手机号与区号" : msg);
            }
            String friendly = switch (code) {
                case 502 -> "账号或密码错误";
                case 503 -> "验证码错误或已过期";
                case 250 -> "网易云登录受限，请改用扫码登录";
                default -> msg.isBlank() ? ("网易云登录失败 (" + code + ")") : (msg + " (" + code + ")");
            };
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, friendly);
        }
        String cookie = resp.cookieHeader();
        String musicU = extractCookieValue(cookie, "MUSIC_U");
        if (cookie == null || cookie.isBlank() || musicU == null || musicU.isBlank()) {
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "网易云未返回有效登录凭据 (MUSIC_U)，请改用扫码登录");
        }
        return cookie;
    }

    /** 只接收本人登录态与配套的 CSRF 值。禁止用粘贴的浏览器字段覆盖客户端或设备信息。 */
    private static String importedCookie(String raw) {
        if (raw == null || raw.length() > 8192 || raw.chars().anyMatch(c -> c < ' ' || c > '~')) {
            throw invalidCookie();
        }
        String header = raw.trim();
        if (header.regionMatches(true, 0, "Cookie:", 0, 7)) header = header.substring(7);
        Map<String, String> fields = new LinkedHashMap<>();
        for (String part : header.split(";")) {
            int equals = part.indexOf('=');
            String name = (equals < 0 ? part : part.substring(0, equals)).trim();
            if (!"MUSIC_U".equals(name) && !"__csrf".equals(name)) continue;
            if (equals < 0 || fields.containsKey(name)) throw invalidCookie();
            String value = part.substring(equals + 1).trim();
            if (value.isEmpty() || value.length() > 4096
                || value.chars().anyMatch(c -> c == ' ' || c == '"' || c == ',' || c == '\\')) {
                throw invalidCookie();
            }
            fields.put(name, value);
        }
        if (!fields.containsKey("MUSIC_U")) throw invalidCookie();
        return cookieHeader(fields);
    }

    private static MusicException invalidCookie() {
        return new MusicException(MusicErrorCode.INVALID_ARGUMENT, "请填写包含 MUSIC_U 的有效单行网易云音乐 Cookie");
    }

    private String buildClientCookie(String baseCookie, String deviceId, String nmtid, boolean forWeapi) {
        Map<String, String> cookies = cookieFields(baseCookie);
        long nowMs = clock.now().toEpochMilli();
        String devId = (deviceId == null || deviceId.isBlank()) ? NeteaseCrypto.randomDeviceIdHex() : deviceId.trim();
        String nuid = NeteaseCrypto.randomLowerHex(32);
        cookies.putIfAbsent("__remember_me", "true");
        cookies.putIfAbsent("ntes_kaola_ad", "1");
        cookies.putIfAbsent("_ntes_nuid", nuid);
        cookies.putIfAbsent("_ntes_nnid", nuid + "," + nowMs);
        cookies.putIfAbsent("WNMCID", NeteaseCrypto.randomLowerAlpha(6) + "." + nowMs + ".01.0");
        cookies.putIfAbsent("WEVNSM", "1.0.0");
        cookies.putIfAbsent("osver", "Microsoft-Windows-10-Professional-build-19045-64bit");
        cookies.putIfAbsent("deviceId", devId);
        cookies.putIfAbsent("os", "pc");
        cookies.putIfAbsent("channel", "netease");
        cookies.putIfAbsent("appver", "3.1.17.204416");
        if (!cookies.containsKey("NMTID")) {
            if (nmtid != null && !nmtid.isBlank()) {
                cookies.put("NMTID", nmtid.trim());
            } else if (forWeapi) {
                cookies.put("NMTID", "00O" + NeteaseCrypto.randomLowerHex(19));
            }
        }
        return cookieHeader(cookies);
    }

    static Map<String, String> cookieFields(String cookie) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (cookie == null || cookie.isBlank()) {
            return fields;
        }
        for (String part : cookie.split(";")) {
            int equals = part.indexOf('=');
            if (equals > 0) {
                String key = part.substring(0, equals).trim();
                String value = part.substring(equals + 1).trim();
                if (!key.isEmpty() && !value.isEmpty()) {
                    fields.put(key, value);
                }
            }
        }
        return fields;
    }

    static String cookieHeader(Map<String, String> cookies) {
        return cookies.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .reduce((a, b) -> a + "; " + b)
            .orElse("");
    }

    static String mergeSetCookies(List<String> setCookies) {
        if (setCookies == null || setCookies.isEmpty()) {
            return "";
        }
        Map<String, String> cookies = new LinkedHashMap<>();
        for (String header : setCookies) {
            if (header == null || header.isBlank()) continue;
            String[] parts = header.split(";");
            String kv = parts[0].trim();
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String name = kv.substring(0, eq).trim();
            String val = kv.substring(eq + 1).trim();
            boolean deleted = val.isEmpty();
            for (int i = 1; i < parts.length && !deleted; i++) {
                String attr = parts[i].trim();
                int attrEq = attr.indexOf('=');
                if (attrEq > 0 && "max-age".equalsIgnoreCase(attr.substring(0, attrEq).trim())) {
                    try {
                        if (Long.parseLong(attr.substring(attrEq + 1).trim()) <= 0) {
                            deleted = true;
                        }
                    } catch (NumberFormatException ignored) {
                        // ignore malformed Max-Age attribute
                    }
                }
            }
            if (deleted) {
                cookies.remove(name);
            } else if (!name.isEmpty()) {
                cookies.put(name, val);
            }
        }
        return cookies.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue())
            .reduce((a, b) -> a + "; " + b)
            .orElse("");
    }

    static String extractCookieValue(String cookie, String name) {
        if (cookie == null || name == null || name.isEmpty()) return null;
        for (String part : cookie.split(";")) {
            String t = part.trim();
            int eq = t.indexOf('=');
            if (eq > 0 && name.equals(t.substring(0, eq).trim())) {
                String val = t.substring(eq + 1).trim();
                return val.isEmpty() ? null : val;
            }
        }
        return null;
    }

    private static boolean hasMusicU(String cookie) {
        String value = extractCookieValue(cookie, "MUSIC_U");
        return value != null && !value.isBlank();
    }

    private static String extractCsrf(String cookie) {
        String v = extractCookieValue(cookie, "__csrf");
        return v == null ? "" : v;
    }

    private static String normalizeCountryCode(String raw) {
        if (raw == null) return "86";
        String cleaned = raw.trim().replaceFirst("^\\+", "").replaceAll("\\s+", "");
        return cleaned.isEmpty() ? "86" : cleaned;
    }

    private static String firstNonBlank(Map<String, String> map, String... keys) {
        if (map == null || keys == null) return null;
        for (String key : keys) {
            String v = map.get(key);
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String firstNonBlankStr(String first, String second) {
        if (first != null && !first.isBlank()) return first.trim();
        if (second != null && !second.isBlank()) return second.trim();
        return null;
    }

    private static String requireField(Map<String, String> input, String key) {
        String v = input == null ? null : input.get(key);
        if (v == null || v.isBlank()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing required field: " + key);
        }
        return v.trim();
    }

    static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String formEncode(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (var e : params.entrySet()) {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(urlEncode(e.getKey())).append('=').append(urlEncode(e.getValue()));
        }
        return sb.toString();
    }

    @Override
    public java.util.Optional<ParsedLink> parseShareLink(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return java.util.Optional.empty();
        var m = java.util.regex.Pattern.compile(
            "(?:https?://)?(?:y\\.|m\\.)?music\\.163\\.com/(?:#/)?(?:m/)?(song|playlist|album)(?:/([0-9]{1,20})|\\?[^\\s#]*?(?:^|[?&])id=([0-9]{1,20}))",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(rawInput);
        if (!m.find()) {
            var q = java.util.regex.Pattern.compile(
                "music\\.163\\.com/[^\\s]*?(song|playlist|album)[^\\s]*?[?&]id=([0-9]{1,20})",
                java.util.regex.Pattern.CASE_INSENSITIVE
            ).matcher(rawInput);
            if (!q.find()) return java.util.Optional.empty();
            return toParsedLink(q.group(1), q.group(2));
        }
        String id = m.group(2) != null ? m.group(2) : m.group(3);
        return toParsedLink(m.group(1), id);
    }

    private static java.util.Optional<ParsedLink> toParsedLink(String type, String id) {
        if (id == null || id.isBlank()) return java.util.Optional.empty();
        return switch (type.toLowerCase(java.util.Locale.ROOT)) {
            case "song" -> java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.TRACK, id));
            case "playlist" -> java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.PLAYLIST, id));
            case "album" -> java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.ALBUM, id));
            default -> java.util.Optional.empty();
        };
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
