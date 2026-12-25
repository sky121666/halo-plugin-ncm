package cn.sky.music.provider.kugou;

import cn.sky.music.spi.CoverMediaVariants;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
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
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
import cn.sky.music.spi.model.MusicModels.HistoryEntry;
import cn.sky.music.spi.model.MusicModels.ListeningRankCollection;
import cn.sky.music.spi.model.MusicModels.ListeningRankRange;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricSearchAlias;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistKind;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.TrackMetadata;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 酷狗音乐音源。对照 Folia Web 注册和 {@code MakcRe/KuGouMusicApi@v1.6.0} 的对应模块。
 * <ul>
 *   <li>仅实现核心产品能力（不移植 234 项全量网关与文件中转上传）；</li>
 *   <li>每用户独立持久化 {@code dfid} / {@code mid}（存入独立加密 device Secret，绝不跨用户共享）；</li>
 *   <li>完整保留 {@code hash} / {@code mixSongId} / {@code emixsongid} 原始大小写于 {@code opaqueIds}。</li>
 * </ul>
 */
@Component
public class KugouProvider implements
    MusicProvider,
    MusicProvider.CatalogCapability,
    MusicProvider.SearchCapability,
    MusicProvider.ExploreCapability,
    MusicProvider.PlaybackCapability,
    MusicProvider.LyricsCapability,
    MusicProvider.AuthCapability,
    MusicProvider.LibraryReadCapability,
    MusicProvider.LibraryWriteCapability,
    MusicProvider.MediaProxyCapability,
    MusicProvider.RecommendationCapability,
    MusicProvider.TrackEnrichmentCapability {

    public static final String ID = "kugou";
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final long MAX_CLOUD_AUDIO_BYTES = 512L * 1024 * 1024;
    private static final String GATEWAY = "https://gateway.kugou.com";
    private static final String LYRICS_GATEWAY = "https://lyrics.kugou.com";
    private static final String CLOUD_GATEWAY = "https://mcloudservice.kugou.com";
    private static final String QR_LOGIN_GATEWAY = "https://login-user.kugou.com";
    private static final String SMS_SEND_GATEWAY = "https://login.user.kugou.com";
    private static final String SMS_LOGIN_GATEWAY = "https://loginserviceretry.kugou.com";
    private static final String APP_ID = "1005";
    private static final String SRC_APP_ID = "2919";
    private static final String QR_APP_ID = "1001";
    private static final String CLIENT_VER = "20489";
    private static final String WEB_PLAY_VERSION = "11430";
    private static final String STANDARD_QUALITY = "128";
    private static final String CLOUD_TRACK_PREFIX = "cloud:";
    private static final String CLOUD_TRACKS_PATH = "/v1/get_list";
    private static final String SMS_LOGIN_PATH = "/v7/login_by_verifycode";
    private static final String SMS_SEND_PATH = "/v7/send_mobile_code";
    private static final String PLAYBACK_PATH = "/v5/url";
    private static final String CLOUD_URL_PATH = "/bsstrackercdngz/v2/query_musicclound_url";
    private static final String CLOUD_LIST_PATH = "/v7/get_all_list";
    private static final String PLAYLIST_TRACKS_PATH = "/pubsongs/v2/get_other_list_file_nofilt";
    private static final String PLAYLIST_DETAIL_PATH = "/v3/get_list_info";
    private static final String OPEN_API = "https://openapi.kugou.com";
    private static final Map<String, List<String>> ALBUM_ROUTER = Map.of(
        "x-router", List.of("openapi.kugou.com"), "kg-tid", List.of("255"));
    private static final Map<String, List<String>> ARTIST_ROUTER = Map.of(
        "x-router", List.of("openapi.kugou.com"), "kg-tid", List.of("36"));
    private static final Map<String, List<String>> CLOUD_LIST_ROUTER = Map.of(
        "x-router", List.of("cloudlist.service.kugou.com"));
    private static final int MAX_PLAYBACK_CATALOG_ENTRIES = 2048;
    // KuGou's cloud response does not supply a lifetime. Keep a short window for adjacent Range requests.
    private static final Duration CLOUD_AUDIO_TTL = Duration.ofSeconds(30);
    private static final int MAX_CLOUD_AUDIO_ENTRIES = 256;
    private static final Pattern ALBUM_ID = Pattern.compile("[1-9][0-9]{0,15}");
    private static final Pattern TRACK_HASH = Pattern.compile("[0-9a-f]{32}");
    private static final List<String> AUDIO_DETAIL_HASH_FIELDS = List.of(
        "hash", "hash_128", "hash_320", "hash_high", "hash_flac", "hash_ape", "hash_super");
    private static final Pattern CLOUD_TRACK_ID = Pattern.compile("cloud:[0-9A-F]{32}(?::[1-9][0-9]{0,18})?");
    private static final TrialWindow UNKNOWN_TRIAL_WINDOW = new TrialWindow(null, null, null);
    private static final String RANK_REF_PREFIX = "rank:";
    private static final String RECOMMENDATION_REF_PREFIX = "kugou-card-";
    private static final String PERSONAL_RECOMMENDATION_REF_PREFIX = "kugou-personal-card-";
    private static final String EVERYDAY_HISTORY_PATH = "/everyday/api/v1/get_history";
    private static final Map<String, List<String>> EVERYDAY_ROUTER = Map.of("x-router", List.of("everydayrec.service.kugou.com"));
    private static final List<String> RECOMMENDATION_CONTAINERS = List.of(
        "song_list", "songlist", "songList", "songs", "audios", "list", "lists", "info", "items", "records",
        "song_info", "songInfo", "data", "result", "response");
    private static final int RECOMMENDATION_TRACK_LIMIT = 30;
    private static final Duration RECOMMENDATION_TTL = Duration.ofMinutes(2);
    private static final Duration ANONYMOUS_SEARCH_TTL = Duration.ofMinutes(2);
    private static final List<RecommendationCard> RECOMMENDATION_CARDS = List.of(
        new RecommendationCard(3006, "VIP 专属推荐"), new RecommendationCard(3001, "私人专属好歌"),
        new RecommendationCard(3004, "小众宝藏佳作"), new RecommendationCard(3014, "喜欢这首歌的 TA 也喜欢"),
        new RecommendationCard(3101, "概念 er 新推"), new RecommendationCard(3005, "潮流尝鲜"));
    private static final CallerContext RECOMMENDATION_GUEST = CallerContext.guest(Map.of());
    private static final CallerContext LYRICS_GUEST = CallerContext.guest(Map.of());
    private static final int CLOUD_LIST_PAGE_SIZE = 100;
    private static final int LIKED_TRACK_PAGE_SIZE = 100;
    private static final int MAX_LIKED_PLAYLIST_LOOKUP_PAGES = 20;
    private static final int MAX_LIKED_TRACK_PAGES = 200;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ProviderDescriptor DESCRIPTOR = new ProviderDescriptor(
        ID,
        "酷狗音乐",
        new Badge("酷", "#0284C7"),
        50,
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
            new AuthFlowDescriptor("qr", AuthFlowKind.QR, "酷狗 App 扫码", true, false, List.of()),
            new AuthFlowDescriptor("sms", AuthFlowKind.SMS, "手机验证码登录", true, false, List.of("phone", "code", "userid"))
        ),
        Set.of("lrc", "krc"),
        true,
        List.of()
    );

    private final SafeHttpClient http;
    private final MusicClock clock;
    private final Map<RecommendationCard, Mono<RecommendationSnapshot>> recommendationCache = new ConcurrentHashMap<>();
    private final Map<AccountRecommendationKey, TimedRecommendation> accountRecommendationCache =
        Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<AccountRecommendationKey, TimedRecommendation> eldest) {
                return size() > 256;
            }
        });
    private final Map<BoundSearchKey, Instant> anonymousSearchQueries =
        Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<BoundSearchKey, Instant> eldest) {
                return size() > 256;
            }
        });
    // Playback and lyrics receive a hash. Remember catalog context within the caller's binding.
    private final Map<PlaybackCatalogKey, PlaybackAlbumIds> playbackCatalog =
        Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<PlaybackCatalogKey, PlaybackAlbumIds> eldest) {
                return size() > MAX_PLAYBACK_CATALOG_ENTRIES;
            }
        });
    private final Map<CloudAudioKey, CloudAudioEntry> cloudAudioCache =
        Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CloudAudioKey, CloudAudioEntry> eldest) {
                return size() > MAX_CLOUD_AUDIO_ENTRIES;
            }
        });
    /** 同一 Range 并发到达时只发起一次云盘查找与签名请求。 */
    private final Map<CloudAudioKey, Mono<CloudAudio>> cloudAudioLoads = new HashMap<>();

    public KugouProvider(SafeHttpClient http, MusicClock clock) {
        this.http = http;
        this.clock = clock;
    }

    @Override
    public ProviderDescriptor descriptor() {
        return DESCRIPTOR;
    }

    @Override
    public Set<Operation> operations() {
        return Set.of(
            Operation.TRACK_DETAILS, Operation.ALBUM_TRACKS, Operation.ARTIST_TRACKS, Operation.ARTIST_ALBUMS,
            Operation.SEARCH_ALBUMS, Operation.SEARCH_ARTISTS, Operation.SEARCH_PLAYLISTS, Operation.EXPLORE_CHARTS,
            Operation.USER_PLAYLIST_PAGE, Operation.SAVED_ALBUMS, Operation.LIKED_TRACK_IDS, Operation.LIKED_TRACK_COUNT,
            Operation.PLAYLIST_SUBSCRIPTION_STATUS, Operation.ALBUM_SUBSCRIPTION_STATUS,
            Operation.PLAYLIST_ADD_TRACKS, Operation.PLAYLIST_REMOVE_TRACKS,
            Operation.PLAYLIST_SUBSCRIBE, Operation.ALBUM_SUBSCRIBE,
            Operation.CLOUD_COLLECTION, Operation.CLOUD_TRACKS, Operation.CLOUD_TRACK_DETAIL, Operation.CLOUD_PLAYBACK,
            Operation.CLOUD_LYRICS, Operation.LISTENING_RANK_COLLECTIONS, Operation.LISTENING_RANK_TRACKS,
            Operation.DAILY_TRACKS, Operation.RECOMMENDED_COLLECTIONS, Operation.HISTORY_ENTRIES, Operation.HISTORY_TRACKS,
            Operation.PERSONAL_FM, Operation.DAILY_DISLIKE,
            Operation.TRACK_CATALOG_REFS, Operation.LYRIC_SEARCH_ALIAS, Operation.LYRIC_CHORUS);
    }

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        return getTrackDetails(ctx, trackIds).map(tracks -> tracks.stream().filter(Objects::nonNull).toList());
    }

    @Override
    public Mono<List<Track>> getTrackDetails(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        List<String> hashes = trackIds.stream().filter(id -> id != null && id.matches("[0-9A-Za-z]{1,64}"))
            .map(KugouProvider::canonicalTrackId).distinct().toList();
        return Flux.fromIterable(hashes).buffer(trackDetailsPerRequest())
            .concatMap(batch -> readTrackDetails(ctx, batch))
            .collect(HashMap<String, Track>::new, Map::putAll)
            .map(tracks -> trackIds.stream().map(id -> tracks.get(canonicalTrackId(id))).toList());
    }

    private Mono<Map<String, Track>> readTrackDetails(CallerContext ctx, List<String> trackIds) {
        String mid = requestMid(ctx);
        long clientTime = clock.now().toEpochMilli();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appid", Integer.parseInt(APP_ID));
        body.put("clienttime", clientTime);
        body.put("clientver", Integer.parseInt(CLIENT_VER));
        body.put("data", trackIds.stream().map(hash -> Map.of("hash", hash, "audio_id", 0)).toList());
        body.put("dfid", ctx.deviceCredentials().getOrDefault("dfid", "-"));
        body.put("mid", mid);
        body.put("key", KugouCrypto.signParamsKey(Long.toString(clientTime), APP_ID, CLIENT_VER, false));
        if (ctx.identityKind() == IdentityKind.USER) {
            if (ctx.credentials().containsKey("userid")) body.put("userid", ctx.credentials().get("userid"));
            if (ctx.credentials().containsKey("token")) body.put("token", ctx.credentials().get("token"));
        }
        return androidPost(ctx, "/v1/audio/audio", Map.of("mid", mid), body,
            Map.of("x-router", List.of("kmr.service.kugou.com"), "mid", List.of(mid)))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou track detail response")))
            .map(root -> {
                requireReadSuccess(root, "track detail");
                JsonNode data = root.path("data");
                JsonNode rows = trackHash(data).isBlank() ? arrayIn(data, "info", "list", "songs")
                    : MAPPER.createArrayNode().add(data);
                if (!rows.isArray()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou track detail rows");
                }
                return matchTrackDetails(ctx, trackIds, rows);
            });
    }

    private Map<String, Track> matchTrackDetails(CallerContext ctx, List<String> trackIds, JsonNode rows) {
        Map<String, JsonNode> byHash = new HashMap<>();
        Map<String, JsonNode> byQualityHash = new HashMap<>();
        for (JsonNode group : rows) {
            Iterable<JsonNode> candidates = group.isArray() ? group : List.of(group);
            for (JsonNode row : candidates) {
                String hash = trackHash(row);
                if (hash.isBlank()) continue;
                byHash.putIfAbsent(canonicalTrackId(hash), row);
                JsonNode audio = row.path("audio_info");
                for (String field : AUDIO_DETAIL_HASH_FIELDS) {
                    String alias = firstNonBlank(row.path(field).asText(""), audio.path(field).asText(""));
                    if (isPlayableHash(alias)) byQualityHash.putIfAbsent(canonicalTrackId(alias), row);
                }
            }
        }
        Map<String, Track> matched = new HashMap<>();
        for (String hash : trackIds) {
            // KuGou can return the standard hash for a request made with an alternate quality's hash.
            JsonNode row = byHash.getOrDefault(hash, byQualityHash.get(hash));
            if (row != null) matched.put(hash, mapTrack(ctx, row));
        }
        return matched;
    }

    private static String canonicalTrackId(String hash) {
        return isPlayableHash(hash) ? hash.toUpperCase(Locale.ROOT) : hash;
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return readAlbumMetadata(ctx, albumId).zipWith(getAlbumTracks(ctx, albumId, 0, 30), (album, page) -> {
            AlbumSummary summary = mapAlbum(album, albumId);
            List<Track> tracks = page.items().stream().map(track -> track.album() != null ? track
                : new Track(track.ref(), track.title(), track.artists(), summary, track.durationMs(), track.coverUrl(),
                    track.coverProxyRef(), track.explicit(), track.availabilityHint(), track.opaqueIds(), track.metadata()))
                .toList();
            return new AlbumDetail(summary, mapArtists(album), description(album), tracks);
        });
    }

    private Mono<JsonNode> readAlbumMetadata(CallerContext ctx, String albumId) {
        return Mono.defer(() -> androidPost(ctx, "/kmr/v2/albums", Map.of(),
            Map.of("data", List.of(Map.of("album_id", requireCatalogId(albumId))), "is_buy", 0,
                "fields", "album_id,album_name,publish_date,sizable_cover,intro,language,is_publish,heat,type,quality,authors,exclusive,author_name,trans_param"),
            ALBUM_ROUTER).map(root -> {
                requireReadSuccess(root, "album detail", true);
                JsonNode data = root.path("data");
                JsonNode albums = arrayIn(data, "albums", "info", "lists", "list");
                JsonNode album = albums.isArray() ? albums.path(0) : data.path("album").isObject() ? data.path("album") : data;
                if (!album.isObject() || album.isEmpty()) {
                    throw new MusicException(MusicErrorCode.NOT_FOUND, "KuGou album not found");
                }
                String actualId = albumIdFrom(album);
                if (positiveId(actualId) != 0 && !albumId.equals(actualId)) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Incorrect KuGou album detail");
                }
                return album;
            }));
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return Mono.defer(() -> androidPost(ctx, "/kmr/v3/author", Map.of(),
            Map.of("author_id", requireCatalogId(artistId)), ARTIST_ROUTER))
            .map(root -> {
                JsonNode d = requireReadData(root, "artist detail");
                String name = firstNonBlank(d.path("author_name").asText(""), d.path("authorName").asText(""));
                if (name.isBlank()) throw new MusicException(MusicErrorCode.NOT_FOUND, "KuGou artist not found");
                String avatar = collectionCover(d);
                ArtistSummary summary = new ArtistSummary(
                    new ResourceRef(ID, null, ResourceKind.ARTIST, artistId), name, avatar, coverProxyRefForUrl(avatar),
                    collectionMetadata(d));
                return new ArtistDetail(summary, description(d), List.of(), List.of());
            });
    }

    @Override
    public Mono<PageResult<Track>> getAlbumTracks(CallerContext ctx, String albumId, int offset, int limit) {
        var page = NumberedPage.of(offset, limit, 30);
        return Mono.defer(() -> androidPost(ctx, "/v1/album_audio/lite", Map.of(),
            Map.of("album_id", requireCatalogId(albumId), "is_buy", "", "page", page.number(), "pagesize", page.size()),
            ALBUM_ROUTER)).map(root -> page.map(root, "album tracks",
                arrayIn(root.path("data"), "songs", "audios", "info"), row -> mapPlayableTrack(ctx, row)));
    }

    @Override
    public Mono<PageResult<Track>> getArtistTracks(CallerContext ctx, String artistId, int offset, int limit) {
        var page = NumberedPage.of(offset, limit, 100);
        return Mono.defer(() -> {
            String mid = requestMid(ctx);
            long now = clock.now().getEpochSecond();
            Map<String, Object> body = Map.of("author_id", requireCatalogId(artistId), "page", page.number(),
                "pagesize", page.size(), "sort", 2, "area_code", "all", "appid", Integer.parseInt(APP_ID),
                "clientver", Integer.parseInt(CLIENT_VER), "mid", mid, "clienttime", now,
                "key", KugouCrypto.signParamsKey(Long.toString(now), APP_ID, CLIENT_VER, false));
            return androidPost(OPEN_API, ctx, "/kmr/v1/audio_group/author", Map.of("mid", mid, "uuid", "-"), body,
                Map.of("x-router", List.of("openapi.kugou.com"), "kg-tid", List.of("220"), "mid", List.of(mid),
                    "clienttime", List.of(Long.toString(now))));
        }).map(root -> page.map(root, "artist tracks",
            arrayIn(root.path("data"), "songs", "audios", "info", "lists"), row -> mapPlayableTrack(ctx, row)));
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getArtistAlbums(CallerContext ctx, String artistId, int offset, int limit) {
        var page = NumberedPage.of(offset, limit, 100);
        return Mono.defer(() -> androidPost(ctx, "/kmr/v1/author/albums", Map.of("uuid", "-"),
            Map.of("author_id", requireCatalogId(artistId), "page", page.number(), "pagesize", page.size(),
                "sort", 1, "category", 1, "area_code", "all"), ARTIST_ROUTER))
            .map(root -> page.map(root, "artist albums", arrayIn(root.path("data"), "albums", "info", "lists"),
                row -> mapAlbum(row, albumIdFrom(row))));
    }

    private static String requireCatalogId(String id) {
        if (id == null || !ALBUM_ID.matcher(id).matches()) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid KuGou catalog id");
        }
        return id;
    }

    private record NumberedPage(int offset, int size, int number) {
        static NumberedPage of(int offset, int limit, int maximum) {
            int start = Math.max(0, offset);
            int size = Math.max(1, Math.min(limit, maximum));
            return new NumberedPage(start, size, start / size + 1);
        }

        <T> PageResult<T> map(JsonNode root, String resource, JsonNode rows, Function<JsonNode, T> mapper) {
            requireReadSuccess(root, resource, true);
            if (!rows.isArray() || rows.size() > size) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou " + resource + " rows");
            }
            JsonNode data = root.path("data");
            Integer count = nonnegativeCount(data.path("total"), root.path("total"), data.path("total_count"),
                data.path("list_count"), root.path("total_count"));
            if (count == null && data.path("count").asInt(-1) > size) count = data.path("count").asInt();
            int total = count != null ? count : -1;
            int base = (number - 1) * size;
            boolean more = upstreamHasMore(data, upstreamHasMore(root,
                total < 0 ? rows.size() == size : number * size < total));
            if (rows.isEmpty() && more) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou " + resource + " page did not advance");
            }
            int skip = offset - base;
            List<T> items = rows.valueStream().skip(skip).map(mapper).filter(item -> item != null).toList();
            int next = more ? number * size : Math.max(offset, base + rows.size());
            return new PageResult<>(items, offset, size, total, more, next);
        }
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 200));
        if (playlistId.startsWith(RANK_REF_PREFIX)) {
            return getRankPlaylist(ctx, playlistId, safeOffset, Math.min(safeLimit, 100));
        }
        if (isRecommendationRef(playlistId)) {
            return getRecommendationPlaylist(ctx, playlistId, safeOffset, safeLimit);
        }
        return readPlaylist(ctx, playlistId, safeOffset, safeLimit).flatMap(root -> {
            JsonNode data = requireReadData(root, "playlist tracks", true);
            JsonNode info = playlistInfo(data);
            if (playlistName(info).isBlank() && playlistName(data).isBlank()) {
                return readPlaylistMetadata(ctx, playlistId)
                    .flatMap(metadata -> mapPlaylistDetail(ctx, playlistId, safeOffset, safeLimit, data, metadata));
            }
            return mapPlaylistDetail(ctx, playlistId, safeOffset, safeLimit, data, info);
        });
    }

    private Mono<PlaylistDetail> mapPlaylistDetail(CallerContext ctx, String id, int offset, int limit, JsonNode data, JsonNode info) {
        JsonNode rows = playlistRows(data);
        if (!rows.isArray()) throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou playlist tracks");
        int nextOffset = offset + rows.size();
        int count = data.path("count").asInt(-1);
        Integer totalValue = nonnegativeCount(data.path("total"), data.path("total_count"), info.path("count"),
            info.path("song_count"));
        int total = totalValue != null ? totalValue : (count > rows.size() || offset == 0 && rows.size() < limit ? count : -1);
        String image = firstNonBlank(collectionCover(info), collectionCover(data));
        String cover = image.isBlank() ? null : image;
        String creatorId = firstNonBlank(info.path("list_create_userid").asText(""), info.path("create_userid").asText(""));
        boolean personal = ctx.identityKind() == IdentityKind.USER;
        boolean owned = personal && creatorId.equals(ctx.credentials().get("userid"));
        boolean builtIn = isBuiltInLikedPlaylist(info) || isBuiltInLikedPlaylist(data);
        boolean named = isNamedLikedPlaylist(info) || isNamedLikedPlaylist(data);
        Mono<Boolean> liked = personal && (owned || creatorId.isBlank())
            ? isDefaultLikedPlaylist(ctx, id, owned && builtIn, builtIn || named) : Mono.just(false);
        var ref = new ResourceRef(ID, null, ResourceKind.PLAYLIST, id);
        String encodedPlaylist = personal && ctx.bindingId() != null && (owned || creatorId.isBlank())
            && playlistResponseMatches(data, id) && data.path("begin_idx").asInt(offset) == offset
            ? ResourceRefCodec.encode(ref) : null;
        String rowRevision = playlistRowRevision(data);
        boolean more = upstreamHasMore(data, total < 0 ? rows.size() == limit : nextOffset < total);
        if (more && rows.isEmpty()) throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou playlist page did not advance");
        return liked.map(isLiked -> {
            PlaylistKind kind = isLiked ? PlaylistKind.LIKED : owned
                ? (builtIn || named ? PlaylistKind.OWNED_SYSTEM : PlaylistKind.OWNED_ORDINARY) : null;
            var summary = new PlaylistSummary(ref, firstNonBlank(playlistName(info), playlistName(data), id),
                description(info), cover, coverProxyRefForUrl(cover),
                firstNonBlank(info.path("list_create_username").asText(""), info.path("create_username").asText("")),
                creatorId, total < 0 ? nextOffset : total, owned || isLiked, info.path("is_pri").asInt(0) == 1,
                info.path("list_ver").asText(data.path("list_ver").asText("")), collectionMetadata(info), kind);
            List<Track> tracks = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                JsonNode row = rows.path(i);
                if (row.path("shield").asInt() == 1 || (trackHash(row).isBlank() && trackMixSongId(row).isBlank())) continue;
                Track track = mapTrack(ctx, row);
                long fileId = fileId(row);
                if (encodedPlaylist != null && !isLiked && fileId > 0 && isPlayableHash(track.ref().itemId())) {
                    var ids = new LinkedHashMap<>(track.opaqueIds());
                    ids.put("playlistRowRef", encodedPlaylist);
                    ids.put("playlistRowIndex", String.valueOf(offset + i));
                    ids.put("playlistRowId", playlistRowId(ctx, encodedPlaylist, fileId));
                    if (rowRevision != null) ids.put("playlistRowRevision", rowRevision);
                    track = new Track(track.ref(), track.title(), track.artists(), track.album(), track.durationMs(),
                        track.coverUrl(), track.coverProxyRef(), track.explicit(), track.availabilityHint(), ids, track.metadata());
                }
                tracks.add(track);
            }
            return new PlaylistDetail(summary, tracks, more, total, nextOffset);
        });
    }

    private Mono<JsonNode> readPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("area_code", "1");
        params.put("begin_idx", String.valueOf(offset));
        params.put("plat", "1");
        params.put("type", "1");
        params.put("mode", "1");
        params.put("personal_switch", "1");
        params.put("extend_fields", "abtags,hot_cmt,popularization");
        params.put("pagesize", String.valueOf(limit));
        params.put("global_collection_id", playlistId);
        return androidGet(ctx, PLAYLIST_TRACKS_PATH, params);
    }

    private static JsonNode playlistInfo(JsonNode data) {
        return data.path("list_info").isObject() ? data.path("list_info") : data.path("info");
    }

    private static JsonNode playlistRows(JsonNode data) {
        return arrayIn(data, "songs", "list", "lists", "info");
    }

    private static boolean playlistResponseMatches(JsonNode data, String playlistId) {
        String infoId = globalListId(playlistInfo(data));
        String dataId = globalListId(data);
        return (infoId.isBlank() || infoId.equals(playlistId)) && (dataId.isBlank() || dataId.equals(playlistId));
    }

    private static String playlistRowRevision(JsonNode data) {
        String revision = firstNonBlank(playlistInfo(data).path("list_ver").asText(""), data.path("list_ver").asText(""));
        return revision.isBlank() || "0".equals(revision) ? null : revision;
    }

    private static String playlistRowId(CallerContext ctx, String encodedPlaylist, long fileId) {
        // A fileid belongs to one playlist. Keep the row identity independent of its position and page.
        String identity = encodedPlaylist + "." + ctx.bindingId() + "." + fileId;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private Mono<JsonNode> readPlaylistMetadata(CallerContext ctx, String playlistId) {
        Map<String, Object> body = ctx.identityKind() == IdentityKind.USER
            ? accountBody(ctx) : new LinkedHashMap<>(Map.of("userid", 0, "token", ""));
        body.put("data", List.of(Map.of("global_collection_id", playlistId)));
        return androidPost(ctx, PLAYLIST_DETAIL_PATH, Map.of(), body, Map.of("x-router", List.of("pubsongs.kugou.com")))
            .map(root -> {
                requireReadSuccess(root, "playlist detail", true);
                JsonNode data = root.path("data");
                JsonNode rows = arrayIn(data, "info", "list", "lists");
                JsonNode playlist = rows.isArray() ? rows.path(0) : data;
                if (!playlist.isObject() || playlist.isEmpty() || playlistName(playlist).isBlank()) {
                    throw new MusicException(MusicErrorCode.NOT_FOUND, "KuGou playlist not found");
                }
                String actualId = globalListId(playlist);
                if (!actualId.isBlank() && !actualId.equals(playlistId) && !playlistId.equals(playlist.path("gid").asText(""))) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Incorrect KuGou playlist detail");
                }
                return playlist;
            });
    }

    @Override
    public boolean requiresAccountForSearch() {
        return false;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        var page = NumberedPage.of(offset, limit, 50);
        return Mono.defer(() -> {
            if (query == null || query.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "KuGou search requires a query"));
            }
            if (scope != SearchScope.TRACK || ctx.identityKind() != IdentityKind.USER) {
                return readSearch(ctx, query, scope, page).map(root -> mapSearch(ctx, scope, page, root));
            }
            var key = new BoundSearchKey(ctx.ownerKey(), ctx.bindingId(), ctx.credentials().get("userid"), query.trim());
            var fallbackUntil = anonymousSearchQueries.get(key);
            CallerContext guest = CallerContext.guest(Map.of());
            if (page.offset() > 0 && fallbackUntil != null && clock.now().isBefore(fallbackUntil)) {
                return readSearch(guest, query, scope, page).map(root -> mapSearch(ctx, scope, page, root));
            }
            return readSearch(ctx, query, scope, page).flatMap(root -> {
                var primary = mapSearch(ctx, scope, page, root);
                if (page.offset() > 0) return Mono.just(primary);
                if (!searchRows(root).isEmpty()) {
                    anonymousSearchQueries.remove(key);
                    return Mono.just(primary);
                }
                return readSearch(guest, query, scope, page).map(answer -> {
                    var fallback = mapSearch(ctx, scope, page, answer);
                    if (searchRows(answer).isEmpty()) return primary;
                    anonymousSearchQueries.put(key, clock.now().plus(ANONYMOUS_SEARCH_TTL));
                    return fallback;
                }).onErrorReturn(primary);
            });
        });
    }

    private record BoundSearchKey(String owner, String binding, String upstreamUser, String query) {}

    private Mono<JsonNode> readSearch(CallerContext ctx, String query, SearchScope scope, NumberedPage page) {
        String path = switch (scope) {
            case TRACK -> "/v3/search/song";
            case ALBUM -> "/v1/search/album";
            case ARTIST -> "/v1/search/author";
            case PLAYLIST -> "/v1/search/special";
        };
        Map<String, String> params = new LinkedHashMap<>();
        params.put("keyword", query);
        params.put("page", String.valueOf(page.number()));
        params.put("pagesize", String.valueOf(page.size()));
        params.put("platform", "AndroidFilter");
        params.put("iscorrection", "1");
        params.put("albumhide", "0");
        params.put("nocollect", "0");
        return androidGet(ctx, path, params, Map.of("x-router", List.of("complexsearch.kugou.com")));
    }

    private static JsonNode searchRows(JsonNode root) {
        return arrayIn(root.path("data"), "lists", "info", "list");
    }

    private SearchResult mapSearch(CallerContext ctx, SearchScope scope, NumberedPage page, JsonNode root) {
        JsonNode rows = searchRows(root);
        return switch (scope) {
            case TRACK -> new SearchResult(scope, page.map(root, "track search", rows, row -> mapPlayableTrack(ctx, row)),
                null, null, null);
            case ALBUM -> new SearchResult(scope, null, page.map(root, "album search", rows,
                row -> mapAlbum(row, albumIdFrom(row))), null, null);
            case ARTIST -> new SearchResult(scope, null, null, page.map(root, "artist search", rows, row -> {
                String id = firstNonBlank(row.path("AuthorId").asText(""), row.path("author_id").asText(""));
                if (positiveId(id) == 0) return null;
                String avatar = fixCover(firstNonBlank(row.path("Avatar").asText(""), collectionCover(row)));
                String name = firstNonBlank(row.path("AuthorName").asText(""), row.path("author_name").asText(""));
                return new ArtistSummary(new ResourceRef(ID, null, ResourceKind.ARTIST, id), name, avatar,
                    coverProxyRefForUrl(avatar), collectionMetadata(row));
            }), null);
            case PLAYLIST -> new SearchResult(scope, null, null, null, page.map(root, "playlist search", rows, row -> {
                String id = firstNonBlank(row.path("gid").asText(""), globalListId(row));
                if (id.isBlank()) return null;
                String cover = collectionCover(row);
                return new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST, id), playlistName(row),
                    description(row), cover, coverProxyRefForUrl(cover), row.path("nickname").asText(""),
                    row.path("suid").asText(""), row.path("song_count").asInt(0), false, false, "", collectionMetadata(row));
            }));
        };
    }

    @Override
    public Mono<List<ExploreBlock>> homeBlocks(CallerContext ctx, int limit) {
        int size = Math.max(1, limit);
        var recommendations = Flux.fromIterable(RECOMMENDATION_CARDS)
            .flatMapSequential(card -> recommendationSnapshot(card)
                .filter(snapshot -> !snapshot.tracks().isEmpty())
                .map(RecommendationSnapshot::summary)
                .onErrorResume(error -> Mono.empty()), 3)
            .take(size)
            .collectList();
        return recommendations.zipWith(Mono.defer(() -> charts(ctx)).materialize()).flatMap(result -> {
            var cards = result.getT1();
            var charts = result.getT2();
            List<ExploreBlock> blocks = new ArrayList<>();
            if (!cards.isEmpty()) {
                blocks.add(new ExploreBlock("kg-recommendations", "酷狗推荐", "playlists", cards, List.of(), List.of()));
            }
            if (charts.isOnNext()) {
                var chartList = charts.get();
                blocks.add(new ExploreBlock("kg-charts", "酷狗排行榜", "charts",
                    chartList.subList(0, Math.min(chartList.size(), size)), List.of(), List.of()));
            } else if (charts.isOnError() && blocks.isEmpty()) {
                return Mono.error(charts.getThrowable());
            }
            return Mono.just(blocks);
        });
    }

    private record RecommendationCard(int id, String fallbackTitle) {
        String ref(boolean personal) {
            return (personal ? PERSONAL_RECOMMENDATION_REF_PREFIX : RECOMMENDATION_REF_PREFIX) + id;
        }
    }

    private record RecommendationSnapshot(PlaylistSummary summary, List<Track> tracks) {}

    private record AccountRecommendationKey(String owner, String binding, String upstreamUser, RecommendationCard card) {}

    private record TimedRecommendation(RecommendationSnapshot snapshot, Instant expiresAt) {}

    private static boolean isRecommendationRef(String id) {
        return id.startsWith(RECOMMENDATION_REF_PREFIX) || id.startsWith(PERSONAL_RECOMMENDATION_REF_PREFIX);
    }

    private Mono<PlaylistDetail> getRecommendationPlaylist(CallerContext ctx, String ref, int offset, int limit) {
        boolean personal = ref.startsWith(PERSONAL_RECOMMENDATION_REF_PREFIX);
        return RECOMMENDATION_CARDS.stream().filter(card -> card.ref(personal).equals(ref)).findFirst()
            .map(card -> (personal ? accountRecommendationSnapshot(ctx, card) : recommendationSnapshot(card)).map(snapshot -> {
                var allTracks = snapshot.tracks();
                int start = Math.min(offset, allTracks.size());
                var page = allTracks.subList(start, Math.min(start + limit, allTracks.size()));
                for (Track track : page) {
                    var ids = track.opaqueIds();
                    rememberPlaybackCatalog(ctx, ids.get("hash"), new PlaybackAlbumIds(
                        ids.getOrDefault("albumId", "0"), ids.getOrDefault("albumAudioId", "0"),
                        albumIdOrZero(ids.getOrDefault("mixSongId", "")), track.durationMs()));
                }
                int nextOffset = offset + page.size();
                return new PlaylistDetail(snapshot.summary(), page, nextOffset < allTracks.size(), allTracks.size(), nextOffset);
            }))
            .orElseGet(() -> Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Unknown KuGou recommendation card")));
    }

    private Mono<RecommendationSnapshot> recommendationSnapshot(RecommendationCard card) {
        return recommendationCache.computeIfAbsent(card, key -> cachedCard(RECOMMENDATION_GUEST, key));
    }

    private Mono<RecommendationSnapshot> accountRecommendationSnapshot(CallerContext ctx, RecommendationCard card) {
        return Mono.defer(() -> {
            accountBody(ctx);
            var key = new AccountRecommendationKey(ctx.ownerKey(), ctx.bindingId(), ctx.credentials().get("userid"), card);
            var cached = accountRecommendationCache.get(key);
            if (cached != null && clock.now().isBefore(cached.expiresAt())) return Mono.just(cached.snapshot());
            return fetchRecommendationCard(ctx, card).doOnNext(snapshot -> {
                if (!snapshot.tracks().isEmpty()) {
                    accountRecommendationCache.put(key, new TimedRecommendation(snapshot, clock.now().plus(RECOMMENDATION_TTL)));
                }
            });
        });
    }

    private Mono<RecommendationSnapshot> cachedCard(CallerContext ctx, RecommendationCard card) {
        return Mono.defer(() -> fetchRecommendationCard(ctx, card))
            .cache(snapshot -> snapshot.tracks().isEmpty() ? Duration.ZERO : RECOMMENDATION_TTL,
                error -> Duration.ZERO, () -> Duration.ZERO);
    }

    private Mono<RecommendationSnapshot> fetchRecommendationCard(CallerContext ctx, RecommendationCard card) {
        return androidPost(ctx, "/youth/v1/song/single_card_recommend", Map.of(
            "card_id", String.valueOf(card.id()), "area_code", "1", "platform", "ios", "module_id", "1", "ver", "v2",
            "pagesize", String.valueOf(RECOMMENDATION_TRACK_LIMIT), "clientver", "11490"),
            Map.of("tagid", "", "u_info", "", "source_mixsong", ""))
            .map(root -> {
                JsonNode data = recommendationData(requireReadData(root, "recommendation card"), 3);
                List<Track> tracks = new ArrayList<>();
                JsonNode rows = recommendationSongRows(data);
                if (!rows.isArray()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou recommendation card songs");
                }
                for (JsonNode song : rows) {
                    if (song.path("shield").asInt() == 1 || !isPlayableHash(trackHash(song))) continue;
                    tracks.add(mapTrack(ctx, song));
                    if (tracks.size() == RECOMMENDATION_TRACK_LIMIT) break;
                }
                JsonNode cardInfo = data.path("card_info");
                String title = firstNonBlank(cardInfo.path("card_title").asText(""),
                    data.path("card_name").asText(""), data.path("title").asText(""), card.fallbackTitle());
                String description = firstNonBlank(cardInfo.path("description").asText(""), data.path("description").asText(""),
                    data.path("desc").asText(""), data.path("subtitle").asText(""));
                String cover = tracks.stream().map(Track::coverUrl).filter(url -> url != null).findFirst().orElse(null);
                boolean personal = ctx.identityKind() == IdentityKind.USER;
                var summary = new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST, card.ref(personal)),
                    title, description, cover, coverProxyRefForUrl(cover), "酷狗音乐", "", tracks.size(), false, personal, "",
                    null, PlaylistKind.RECOMMENDATION);
                return new RecommendationSnapshot(summary, List.copyOf(tracks));
            });
    }

    private static JsonNode recommendationData(JsonNode data, int depth) {
        if (depth == 0 || data.path("song_list").isArray()) return data;
        for (String envelope : List.of("data", "result", "response")) {
            if (data.path(envelope).isObject()) {
                JsonNode nested = recommendationData(data.path(envelope), depth - 1);
                if (nested.path("song_list").isArray()) return nested;
            }
        }
        return data;
    }

    @Override
    public Mono<List<PlaylistSummary>> getRecommendedCollections(CallerContext ctx, int limit) {
        return Mono.defer(() -> {
            accountBody(ctx);
            return Flux.fromIterable(RECOMMENDATION_CARDS)
                .flatMapSequential(card -> accountRecommendationSnapshot(ctx, card).materialize(), 3)
                .collectList().flatMap(answers -> {
                    if (answers.stream().allMatch(answer -> answer.isOnError())) {
                        return Mono.error(answers.getFirst().getThrowable());
                    }
                    return Mono.just(answers.stream().filter(answer -> answer.isOnNext())
                        .map(answer -> answer.get()).filter(card -> !card.tracks().isEmpty())
                        .map(RecommendationSnapshot::summary).limit(Math.max(1, limit)).toList());
                });
        });
    }

    @Override
    public Mono<List<Track>> getRecommendedTracks(CallerContext ctx) {
        return getDailyTracks(ctx, false);
    }

    @Override
    public Mono<List<Track>> getDailyTracks(CallerContext ctx, boolean refresh) {
        return Mono.defer(() -> {
            accountBody(ctx);
            String path = "/everyday_song_recommend";
            Map<String, String> params = baseParams(ctx, Map.of("platform", "ios", "uuid", "-"));
            // KuGouMusicApi v1.6.0 everyday_recommend signs an empty POST body.
            params.put("signature", KugouCrypto.signatureAndroidParams(params, "", false));
            Map<String, List<String>> headers = new LinkedHashMap<>(baseHeaders(ctx));
            headers.putAll(EVERYDAY_ROUTER);
            headers.put("clienttime", List.of(params.get("clienttime")));
            headers.put("Content-Type", List.of("application/x-www-form-urlencoded"));
            headers.put("User-Agent", List.of("Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"));
            headers.put("kg-rc", List.of("1"));
            headers.put("kg-thash", List.of("5d816a0"));
            headers.put("kg-rec", List.of("1"));
            headers.put("kg-rf", List.of("B9EDA08A64250DEFFBCADDEE00F8F25F"));
            String url = GATEWAY + path + "?" + encodeParams(params);
            return http.execute(SafeHttpClient.Request.post(url, headers, null, null))
                .map(resp -> parseJson(resp, ctx, path))
                .map(root -> recommendationTracks(ctx, root, "daily tracks"));
        });
    }

    @Override
    public Mono<List<HistoryEntry>> getHistoryEntries(CallerContext ctx) {
        return readHistoryEntries(ctx).map(rows -> rows.valueStream()
            .map(row -> new HistoryEntry(historyDate(row), historyLabel(row))).filter(entry -> !entry.id().isBlank())
            .toList());
    }

    @Override
    public Mono<List<Track>> getHistoryTracks(CallerContext ctx, String entryId) {
        return readHistoryEntries(ctx).flatMap(rows -> {
            var entry = rows.valueStream().filter(row -> historyDate(row).equals(entryId)).findFirst();
            if (entry.isEmpty()) {
                return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "KuGou recommendation history entry not found"));
            }
            String date = entry.get().path("date").asText("");
            String name = entry.get().path("history_name").asText("");
            if (date.isBlank() || name.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR,
                    "KuGou recommendation history entry is missing its date or history name"));
            }
            return readHistory(ctx, Map.of("mode", "song", "date", date, "history_name", name))
                .map(root -> recommendationTracks(ctx, root, "recommendation history tracks"));
        });
    }

    private Mono<JsonNode> readHistoryEntries(CallerContext ctx) {
        return readHistory(ctx, Map.of("mode", "list")).map(root -> {
            JsonNode entries = nestedRows(root.path("data"), 4, "list", "lists", "history_list", "history", "info");
            if (!entries.isArray()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou recommendation history entries");
            }
            return entries;
        });
    }

    private Mono<JsonNode> readHistory(CallerContext ctx, Map<String, String> fields) {
        return Mono.defer(() -> {
            accountBody(ctx);
            Map<String, String> params = baseParams(ctx, fields);
            params.put("platform", "ios");
            params.put("uuid", "-");
            // KuGouMusicApi v1.6.0 everyday_history signs an empty POST body.
            params.put("signature", KugouCrypto.signatureAndroidParams(params, "", false));
            Map<String, List<String>> headers = new LinkedHashMap<>(baseHeaders(ctx));
            headers.putAll(EVERYDAY_ROUTER);
            headers.put("clienttime", List.of(params.get("clienttime")));
            headers.put("Content-Type", List.of("application/x-www-form-urlencoded"));
            headers.put("User-Agent", List.of("Android15-1070-11083-46-0-DiscoveryDRADProtocol-wifi"));
            headers.put("kg-rc", List.of("1"));
            headers.put("kg-thash", List.of("5d816a0"));
            headers.put("kg-rec", List.of("1"));
            headers.put("kg-rf", List.of("B9EDA08A64250DEFFBCADDEE00F8F25F"));
            String url = GATEWAY + EVERYDAY_HISTORY_PATH + "?" + encodeParams(params);
            return http.execute(SafeHttpClient.Request.post(url, headers, null, null))
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR,
                    "Missing KuGou recommendation history response")))
                .map(resp -> parseJson(resp, ctx, EVERYDAY_HISTORY_PATH))
                .doOnNext(root -> requireBoundReadSuccess(root, "recommendation history"));
        });
    }

    private static String historyDate(JsonNode row) {
        return firstNonBlank(row.path("date").asText(""), row.path("id").asText(""), row.path("history_name").asText(""));
    }

    private static String historyLabel(JsonNode row) {
        return firstNonBlank(row.path("history_name").asText(""), row.path("name").asText(""), historyDate(row));
    }

    @Override
    public Mono<List<Track>> getPersonalFm(CallerContext ctx, PersonalFmRequest options) {
        return requestPersonalFm(ctx, null).map(root -> recommendationTracks(ctx, root, "personal FM"));
    }

    @Override
    public Mono<DailyDislikeResult> dislikeDailyTrack(CallerContext ctx, String trackId) {
        return Mono.defer(() -> requestPersonalFm(ctx, requireTrackHash(trackId)).map(root -> {
            requireMutationAcknowledged(root, "personal FM dislike");
            JsonNode rows = recommendationSongRows(root.path("data"));
            Track replacement = rows.valueStream().map(row -> mapPlayableTrack(ctx, row))
                .filter(track -> track != null).findFirst().orElse(null);
            return new DailyDislikeResult(replacement, false, false);
        }));
    }

    private Mono<JsonNode> requestPersonalFm(CallerContext ctx, String dislikedHash) {
        return Mono.defer(() -> {
            var body = accountBody(ctx);
            String mid = requestMid(ctx);
            long time = clock.now().toEpochMilli();
            body.put("kguid", body.get("userid"));
            body.put("appid", Integer.parseInt(APP_ID));
            body.put("clienttime", time);
            body.put("mid", mid);
            body.put("clientver", Integer.parseInt(CLIENT_VER));
            body.put("action", dislikedHash == null ? "play" : "garbage");
            body.put("recommend_source_locked", 0);
            body.put("song_pool_id", 0);
            body.put("callerid", 0);
            body.put("m_type", 1);
            body.put("platform", "ios");
            body.put("area_code", 1);
            body.put("remain_songcnt", 0);
            body.put("is_overplay", 0);
            body.put("mode", "normal");
            body.put("key", KugouCrypto.signParamsKey(Long.toString(time), APP_ID, CLIENT_VER, false));
            if (dislikedHash != null) {
                body.put("hash", dislikedHash);
            }
            return androidPost(ctx, "/v2/personal_recommend", Map.of("mid", mid), body,
                Map.of("x-router", List.of("persnfm.service.kugou.com"), "mid", List.of(mid)));
        });
    }

    private List<Track> recommendationTracks(CallerContext ctx, JsonNode root, String resource) {
        requireReadSuccess(root, resource);
        JsonNode rows = recommendationSongRows(root.path("data"));
        if (!rows.isArray()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou " + resource + " rows");
        }
        return rows.valueStream().map(row -> mapPlayableTrack(ctx, row)).filter(track -> track != null).toList();
    }

    private static JsonNode recommendationSongRows(JsonNode data) {
        var pending = new ArrayDeque<JsonNode>();
        pending.add(data);
        boolean foundArray = false;
        while (!pending.isEmpty()) {
            JsonNode element = pending.removeFirst();
            if (element.isArray()) {
                foundArray = true;
                if (element.valueStream().anyMatch(row -> isPlayableHash(trackHash(row)))) return element;
                element.valueStream().filter(JsonNode::isObject).forEach(pending::addLast);
            } else if (element.isObject()) {
                if (isPlayableHash(trackHash(element))) return MAPPER.createArrayNode().add(element);
                for (String field : RECOMMENDATION_CONTAINERS) {
                    JsonNode child = element.path(field);
                    if (child.isArray() || child.isObject()) pending.addLast(child);
                }
            }
        }
        return foundArray ? MAPPER.createArrayNode() : MAPPER.missingNode();
    }

    private static JsonNode nestedRows(JsonNode data, int depth, String... keys) {
        JsonNode rows = arrayIn(data, keys);
        if (rows.isArray() || depth == 0) return rows;
        for (String envelope : List.of("data", "result", "response", "song_info", "songInfo")) {
            JsonNode node = data.path(envelope);
            if (node.isArray() || node.isObject()) {
                JsonNode nested = nestedRows(node, depth - 1, keys);
                if (nested.isArray()) return nested;
            }
        }
        return rows;
    }

    @Override
    public Mono<CloudCollection> getCloudCollection(CallerContext ctx) {
        return Mono.defer(() -> {
            accountBody(ctx);
            return Mono.just(new CloudCollection("cloud", "音乐云盘", "", null, -1));
        });
    }

    @Override
    public Mono<PageResult<Track>> getCloudTracks(CallerContext ctx, int offset, int limit) {
        var page = NumberedPage.of(offset, limit, 100);
        return readCloudTracks(ctx, page).map(root -> page.map(root, "cloud tracks", cloudTrackRows(root),
            row -> isPlayableHash(trackHash(row)) ? mapCloudTrack(ctx, row) : null));
    }

    @Override
    public Mono<Track> getCloudTrack(CallerContext ctx, String trackId) {
        return findCloudTrack(ctx, trackId).map(row -> mapCloudTrack(ctx, row));
    }

    private Mono<JsonNode> findCloudTrack(CallerContext ctx, String trackId) {
        return Mono.defer(() -> {
            accountBody(ctx);
            if (trackId == null || !CLOUD_TRACK_ID.matcher(trackId).matches()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Invalid KuGou cloud track id"));
            }
            return readCloudLookupPage(ctx, 0).expand(page -> {
                if (!page.hasMore()) return Mono.empty();
                if (page.nextOffset() / 100 >= MAX_LIKED_TRACK_PAGES) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou cloud track scan exceeded its page limit"));
                }
                return readCloudLookupPage(ctx, page.nextOffset());
            }).concatMapIterable(PageResult::items)
                .filter(row -> isPlayableHash(trackHash(row)) && trackId.equals(cloudTrackId(row)))
                .next().switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "KuGou cloud track not found")));
        });
    }

    private Mono<PageResult<JsonNode>> readCloudLookupPage(CallerContext ctx, int offset) {
        var page = NumberedPage.of(offset, 100, 100);
        return readCloudTracks(ctx, page)
            .map(root -> page.map(root, "cloud tracks", cloudTrackRows(root), Function.identity()));
    }

    private Mono<JsonNode> readCloudTracks(CallerContext ctx, NumberedPage page) {
        return Mono.defer(() -> {
            var payload = sealAccountPayload(ctx, Map.of("page", page.number(), "pagesize", page.size(), "getkmr", 1));
            String mid = requestMid(ctx);
            String now = String.valueOf(clock.now().getEpochSecond());
            Map<String, String> params = Map.of("mid", mid, "clienttime", now, "clientver", CLIENT_VER,
                "appid", APP_ID, "p", payload.rsa(), "key", KugouCrypto.signParamsKey(now, APP_ID, CLIENT_VER, false));
            Map<String, List<String>> headers = new LinkedHashMap<>(baseHeaders(ctx));
            headers.put("Content-Type", List.of("application/octet-stream"));
            headers.put("mid", List.of(mid));
            headers.put("clienttime", List.of(now));
            byte[] body = Base64.getDecoder().decode(payload.aes().cipherHex());
            String url = CLOUD_GATEWAY + CLOUD_TRACKS_PATH + "?" + encodeParams(params);
            return http.execute(SafeHttpClient.Request.post(url, headers, body, null))
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou cloud track response")))
                .map(resp -> decodeEncryptedResponse(ctx, CLOUD_TRACKS_PATH, resp, payload.aes().tempKey()))
                .doOnNext(root -> requireBoundReadSuccess(root, "cloud tracks"));
        });
    }

    private static JsonNode cloudTrackRows(JsonNode root) {
        JsonNode data = root.path("data");
        JsonNode list = data.path("list");
        // The cloud service encodes an empty library as an empty string in a successful response.
        if (list.isTextual() && list.textValue().isEmpty() && root.path("status").asInt(-1) == 1
            && "0".equals(data.path("list_count").asText())) {
            Integer count = nonnegativeCount(data.path("total"), root.path("total"), data.path("total_count"),
                root.path("total_count"), data.path("count"));
            if (count == null || count == 0) return MAPPER.createArrayNode();
        }
        return arrayIn(data, "list", "lists", "info", "songs", "files", "filelist");
    }

    private static String cloudTrackId(JsonNode row) {
        long fileId = fileId(row);
        return CLOUD_TRACK_PREFIX + trackHash(row).toUpperCase(Locale.ROOT) + (fileId == 0 ? "" : ":" + fileId);
    }

    private Track mapCloudTrack(CallerContext ctx, JsonNode row) {
        Track track = mapTrack(ctx, row);
        return new Track(new ResourceRef(ID, ctx.serverId(), ResourceKind.CLOUD_TRACK, cloudTrackId(row)),
            track.title(), track.artists(), track.album(), track.durationMs(), track.coverUrl(), track.coverProxyRef(),
            track.explicit(), track.availabilityHint(), track.opaqueIds(), track.metadata());
    }

    @Override
    public Mono<PlayResolution> resolveCloudPlay(CallerContext ctx, String trackId, String requestedQuality) {
        String quality = requestedQuality == null || requestedQuality.isBlank() ? "original" : requestedQuality;
        return resolveCloudAudio(ctx, trackId, true)
            .map(audio -> new PlayResolution(PlayStatus.FULL,
                new SameOriginMediaRef(new ResourceRef(ID, ctx.serverId(), ResourceKind.MEDIA, trackId), audioContentType(audio.format()), true),
                null, quality, "original", audio.format(), audio.format(), audio.bitrate(), null,
                clock.now().plus(Duration.ofMinutes(10)), ctx.identityKind(), null))
            .defaultIfEmpty(PlayResolution.unavailable(quality, ctx.identityKind(), "酷狗未提供可播放的云盘音频"));
    }

    private record CloudAudio(String url, String format, long bitrate) {}

    private record CloudAudioKey(String scope, String trackId) {}

    private record CloudAudioEntry(CloudAudio audio, Instant expiresAt) {}

    // An explicit play request can recover a CDN link that became unusable before its cache entry expired.
    private Mono<CloudAudio> resolveCloudAudio(CallerContext ctx, String trackId, boolean refresh) {
        return Mono.defer(() -> {
            if (ctx == null || ctx.identityKind() != IdentityKind.USER || ctx.bindingId() == null) {
                return findCloudTrack(ctx, trackId).flatMap(row -> readCloudAudio(ctx, row));
            }
            var key = new CloudAudioKey(ctx.upstreamFingerprint(), trackId);
            synchronized (cloudAudioCache) {
                CloudAudioEntry cached = cloudAudioCache.get(key);
                if (!refresh && cached != null && clock.now().isBefore(cached.expiresAt())) {
                    return Mono.just(cached.audio());
                }
                cloudAudioCache.remove(key);
                return cloudAudioLoads.computeIfAbsent(key, ignored -> loadCloudAudio(ctx, trackId, key));
            }
        });
    }

    private Mono<CloudAudio> loadCloudAudio(CallerContext ctx, String trackId, CloudAudioKey key) {
        return Mono.defer(() -> findCloudTrack(ctx, trackId).flatMap(row -> readCloudAudio(ctx, row)))
            .doOnSuccess(audio -> completeCloudAudioLoad(key, audio))
            .doOnError(error -> completeCloudAudioLoad(key, null))
            .cache();
    }

    private void completeCloudAudioLoad(CloudAudioKey key, CloudAudio audio) {
        synchronized (cloudAudioCache) {
            if (audio != null) {
                cloudAudioCache.put(key, new CloudAudioEntry(audio, clock.now().plus(CLOUD_AUDIO_TTL)));
            }
            cloudAudioLoads.remove(key);
        }
    }

    private void invalidateCloudAudio(CloudAudioKey key, CloudAudio rejected) {
        // 迟到的拒绝响应不能删除新一轮解析结果，即使两次签名返回了相同的 URL。
        cloudAudioCache.computeIfPresent(key, (ignored, entry) -> entry.audio() == rejected ? null : entry);
    }

    private Mono<CloudAudio> readCloudAudio(CallerContext ctx, JsonNode row) {
        String hash = trackHash(row).toLowerCase(Locale.ROOT);
        var params = new LinkedHashMap<String, String>();
        params.put("hash", hash);
        params.put("ssa_flag", "is_fromtrack");
        params.put("version", "20102");
        params.put("ssl", "1");
        params.put("album_audio_id", albumIdOrZero(trackMixSongId(row)));
        params.put("pid", "20026");
        params.put("audio_id", albumIdOrZero(row.path("audio_id").asText("")));
        params.put("kv_id", "2");
        params.put("key", KugouCrypto.md5Hex("musicclound" + hash + "20026ebd1ac3134c880bda6a2194537843caa0162e2e7"));
        params.put("bucket", "musicclound");
        params.put("name", firstNonBlank(row.path("name").asText(""), row.path("filename").asText("")));
        params.put("with_res_tag", "0");
        return androidGet(ctx, CLOUD_URL_PATH, params)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou cloud audio response")))
            .handle((root, sink) -> {
                requireReadSuccess(root, "cloud audio");
                JsonNode payload = root.path("data");
                if (payload.isArray()) payload = payload.path(0);
                if (!payload.isObject()) payload = root;
                String url = firstNonBlank(playbackUrl(payload.path("play_url")), playbackUrl(payload.path("url")));
                if (url.isBlank()) return;
                String format = cloudAudioFormat(payload, url);
                // Only request the account's own audio from a fixed, validated KuGou CDN destination.
                if (!isCloudAudioDestination(url) || format == null || readTrialWindow(payload) != null
                    || "0".equals(payload.path("priv_status").asText())) {
                    throw new MusicException(MusicErrorCode.FORBIDDEN, "KuGou did not authorize this cloud audio");
                }
                sink.next(new CloudAudio(url, format, payload.path("bitRate").asLong(payload.path("bitrate").asLong(0))));
            });
    }

    private static boolean isCloudAudioDestination(String playbackUrl) {
        if (playbackUrl == null || playbackUrl.isBlank()) return false;
        final URI uri;
        try {
            uri = URI.create(playbackUrl);
        } catch (IllegalArgumentException e) {
            return false;
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) return false;
        String host = rawHost.toLowerCase(Locale.ROOT);
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getRawUserInfo() == null
            && (uri.getPort() == -1 || uri.getPort() == 443)
            && (host.endsWith(".kugou.com") || host.endsWith(".kgimg.com") || host.endsWith(".kugou.net"));
    }

    private static String cloudAudioFormat(JsonNode payload, String url) {
        String path = URI.create(url).getPath();
        int dot = path.lastIndexOf('.');
        String ext = firstNonBlank(payload.path("extName").asText(""), payload.path("extname").asText(""),
            dot < path.lastIndexOf('/') ? "" : path.substring(dot + 1), "mp3").toLowerCase(Locale.ROOT);
        return audioContentType(ext) == null ? null : ext;
    }

    private static String audioContentType(String format) {
        return switch (format) {
            case "mp3" -> "audio/mpeg";
            case "flac" -> "audio/flac";
            case "aac" -> "audio/aac";
            case "m4a", "mp4" -> "audio/mp4";
            case "ogg" -> "audio/ogg";
            case "wav" -> "audio/wav";
            default -> null;
        };
    }

    @Override
    public Mono<LyricDocument> getCloudLyrics(CallerContext ctx, String trackId) {
        if (ctx.bindingId() == null || ctx.bindingId().isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing KuGou cloud binding"));
        }
        return findCloudTrack(ctx, trackId)
            .flatMap(row -> searchCatalogLyrics(new ResourceRef(ID, ctx.serverId(), ResourceKind.CLOUD_TRACK, trackId),
                trackHash(row), trackAlbumAudioId(row), trackDurationMs(row)));
    }

    @Override
    public Mono<List<ListeningRankCollection>> getListeningRankCollections(CallerContext ctx) {
        return Flux.fromArray(ListeningRankRange.values()).flatMapSequential(range -> readListeningRank(ctx, range)
            .filter(tracks -> !tracks.isEmpty()).map(tracks -> {
                String cover = tracks.stream().map(Track::coverUrl).filter(url -> url != null).findFirst().orElse(null);
                return new ListeningRankCollection(range, range == ListeningRankRange.WEEK ? "最近一周" : "全部时间",
                    "酷狗听歌排行", cover, tracks.size());
            }), 2).collectList();
    }

    @Override
    public Mono<PageResult<Track>> getListeningRankTracks(CallerContext ctx, ListeningRankRange range, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.max(1, Math.min(100, limit));
        return readListeningRank(ctx, range).map(tracks -> {
            List<Track> page = tracks.stream().skip(start).limit(size).toList();
            int next = start + page.size();
            return new PageResult<>(page, start, size, tracks.size(), next < tracks.size(), next);
        });
    }

    private Mono<List<Track>> readListeningRank(CallerContext ctx, ListeningRankRange range) {
        return Mono.defer(() -> {
            var account = accountBody(ctx);
            long now = clock.now().getEpochSecond();
            String proof = KugouCrypto.rsaEncryptLogin(MAPPER.createObjectNode().put("clienttime", now)
                .put("token", account.get("token").toString()).toString()).toUpperCase(Locale.ROOT);
            Map<String, Object> body = Map.of("t_userid", account.get("userid"), "userid", account.get("userid"),
                "list_type", range == ListeningRankRange.WEEK ? 0 : 1, "area_code", 1, "cover", 2, "p", proof);
            return androidPost("https://listenservice.kugou.com", ctx, "/v2/get_list",
                Map.of("clienttime", Long.toString(now), "plat", "0"), body, Map.of());
        }).map(root -> {
            JsonNode data = requireReadData(root, "listening rank");
            if (!data.path("lists").isArray()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou listening rank rows");
            }
            return data.path("lists").valueStream().map(row -> mapPlayableTrack(ctx, row)).filter(track -> track != null).toList();
        });
    }

    @Override
    public Mono<List<PlaylistSummary>> charts(CallerContext ctx) {
        return androidGet(ctx, "/ocean/v6/rank/list", Map.of("withsong", "1", "plat", "2", "parentid", "0"))
            .map(root -> {
                JsonNode rows = arrayIn(requireReadData(root, "rank list"), "info", "list", "ranks");
                if (!rows.isArray()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou rank list");
                }
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode r : rows) {
                    long rankId = r.path("rankid").asLong();
                    if (rankId > 0) out.add(rankSummary(RANK_REF_PREFIX + rankId, r, 0));
                }
                return out;
            });
    }

    private Mono<PlaylistDetail> getRankPlaylist(CallerContext ctx, String ref, int offset, int limit) {
        final long rankId;
        try {
            rankId = Long.parseLong(ref.substring(RANK_REF_PREFIX.length()));
            if (rankId <= 0) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Invalid KuGou rank ID"));
        }
        int page = offset / limit + 1;
        int skip = offset % limit;
        Mono<RankPage> tracks = readRankPage(ctx, rankId, page, limit).flatMap(first -> {
            if (skip == 0) return Mono.just(first);
            if (page * limit >= first.total()) {
                return Mono.just(new RankPage(first.rows().stream().skip(skip).toList(), first.total()));
            }
            return readRankPage(ctx, rankId, page + 1, limit).map(next -> new RankPage(
                Stream.concat(first.rows().stream().skip(skip), next.rows().stream()).limit(limit).toList(),
                first.total()));
        });
        Mono<JsonNode> info = androidGet(ctx, "/ocean/v6/rank/info", Map.of(
            "rankid", String.valueOf(rankId), "rank_cid", "0", "with_album_img", "1", "zone", ""))
            .map(root -> requireReadData(root, "rank detail"))
            .onErrorReturn(MAPPER.missingNode());
        return tracks.zipWith(info, (result, metadata) -> {
            var songs = result.rows().stream().filter(row -> !trackHash(row).isBlank())
                .map(row -> mapTrack(ctx, row)).toList();
            int nextOffset = offset + result.rows().size();
            return new PlaylistDetail(rankSummary(ref, metadata, result.total()), songs,
                nextOffset > offset && nextOffset < result.total(), result.total(), nextOffset);
        });
    }

    private record RankPage(List<JsonNode> rows, int total) {}

    private Mono<RankPage> readRankPage(CallerContext ctx, long rankId, int page, int limit) {
        return androidPost(ctx, "/openapi/kmr/v2/rank/audio", Map.of(), Map.of(
            "rank_id", rankId, "rank_cid", 0, "page", page, "pagesize", limit, "area_code", 1, "type", 1,
            "show_portrait_mv", 1, "show_type_total", 1, "filter_original_remarks", 1),
            Map.of("kg-tid", List.of("369")))
            .map(root -> {
                JsonNode data = requireReadData(root, "rank tracks");
                JsonNode tracks = arrayIn(data, "songlist", "song_list", "songs");
                if (!tracks.isArray()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou rank tracks");
                }
                List<JsonNode> rows = new ArrayList<>();
                tracks.forEach(rows::add);
                return new RankPage(rows, data.path("total").asInt(root.path("total").asInt(rows.size())));
            });
    }

    private static PlaylistSummary rankSummary(String ref, JsonNode rank, int total) {
        String cover = fixCover(rank.path("imgurl").asText(null));
        return new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST, ref),
            firstNonBlank(rank.path("rankname").asText(""), "酷狗排行榜"), rank.path("intro").asText(""),
            cover, coverProxyRefForUrl(cover), "酷狗音乐", "", total, false, false, "", null, PlaylistKind.TOPLIST);
    }

    @Override
    public Optional<AudioDelivery> trackDelivery() {
        return Optional.of(AudioDelivery.DIRECT);
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        String quality = (requestedQuality == null || requestedQuality.isBlank()) ? "standard" : requestedQuality;
        List<String> upstreamQualities = switch (quality.toLowerCase(Locale.ROOT)) {
            case "high", "higher", "exhigh", "ultra", "320" -> List.of("320", STANDARD_QUALITY);
            case "lossless", "flac" -> List.of("flac", "320", STANDARD_QUALITY);
            case "hires" -> List.of("high", "flac", "320", STANDARD_QUALITY);
            default -> List.of(STANDARD_QUALITY);
        };
        return Mono.defer(() -> {
            String hash = trackId.toLowerCase(Locale.ROOT);
            String mid = requestMid(ctx);
            var params = playbackParams(ctx, hash, mid);
            var albumIds = playbackCatalog.getOrDefault(
                new PlaybackCatalogKey(ctx.identityKind(), ctx.bindingId(), hash), PlaybackAlbumIds.NONE);
            var misses = new PlaybackMisses();
            return resolvePlayback(ctx, params, albumIds, upstreamQualities, misses)
                .map(answer -> mapPlayResolution(ctx, quality, answer))
                .switchIfEmpty(Mono.fromSupplier(() -> misses.unavailable(ctx.identityKind(), quality)));
        });
    }

    private static Map<String, String> playbackParams(CallerContext ctx, String hash, String mid) {
        String uid = ctx.identityKind() == IdentityKind.USER ? ctx.credentials().getOrDefault("userid", "0") : "0";
        String key = KugouCrypto.md5Hex(hash + "57ae12eb6890223e355ccfcb74edf70d" + APP_ID + mid + uid);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("mid", mid);
        params.put("hash", hash);
        params.put("key", key);
        // KuGouMusicApi v1.6.0 /song/url, standard client.
        params.put("uuid", "-");
        params.put("ssa_flag", "is_fromtrack");
        params.put("version", WEB_PLAY_VERSION);
        params.put("clientver", WEB_PLAY_VERSION);
        params.put("page_id", "151369488");
        params.put("ppage_id", "463467626,350369493,788954147");
        params.put("module", "");
        params.put("pid", "2");
        params.put("behavior", "play");
        params.put("area_code", "1");
        params.put("cmd", "26");
        params.put("pidversion", "3001");
        params.put("cdnBackup", "1");
        return params;
    }

    private record PlaybackCatalogKey(IdentityKind identityKind, String bindingId, String hash) {}

    private record PlaybackAlbumIds(String albumId, String albumAudioId, String mixSongId, long durationMs) {
        private static final PlaybackAlbumIds NONE = new PlaybackAlbumIds("0", "0", "0", 0);

        boolean present() {
            return !"0".equals(albumId) || !"0".equals(albumAudioId) || !"0".equals(mixSongId);
        }
    }

    private record PlaybackAnswer(String quality, JsonNode payload, String url, TrialWindow trial) {
        boolean hasUrl() {
            return !url.isBlank();
        }

        boolean full() {
            return hasUrl() && trial == null;
        }

        PlaybackAnswer withTrial(TrialWindow window) {
            return new PlaybackAnswer(quality, payload, url, window);
        }
    }

    private static final Pattern PAYMENT_ERROR = Pattern.compile("(?<![0-9])3120[567](?![0-9])");

    private static final class PlaybackMisses {
        private Integer status;
        private MusicException refusal;
        private int priority;

        private void retain(int rank, MusicException error) {
            if (rank > priority) {
                priority = rank;
                refusal = error;
            }
        }
        private boolean sawNoUrl;

        void observe(PlaybackAnswer answer) {
            if (answer.hasUrl()) return;
            sawNoUrl = true;
            JsonNode payload = answer.payload();
            Integer reportedStatus = integerField(payload.path("status"));
            if (reportedStatus != null) status = reportedStatus;
            int code = businessCodeField(payload, PLAYBACK_PATH).asInt(0);
            String error = payload.path("error").asText("").toLowerCase(Locale.ROOT);
            if (code == 20030) {
                throw MusicException.upstreamRefused(MusicErrorCode.QUOTA_EXCEEDED, "酷狗播放次数已用尽 (20030)", code);
            }
            if (Integer.valueOf(5).equals(reportedStatus) && error.contains("failed")) {
                var match = PAYMENT_ERROR.matcher(error);
                if (match.find()) code = Integer.parseInt(match.group());
            }
            if (code == 31205 || code == 31206 || code == 31207) {
                throw MusicException.upstreamRefused(MusicErrorCode.FORBIDDEN, "酷狗播放权限不足 (" + code + ")", code);
            }
            if (code != 0) {
                retain(3, MusicException.upstreamRefused("酷狗拒绝播放请求 (error_code=" + code + ")", code));
            }
            if (reportedStatus == null) return;
            if (reportedStatus == 5) {
                if (error.contains("bad behavior")) {
                    throw new MusicException(MusicErrorCode.FORBIDDEN, "酷狗拦截播放请求 (bad behavior)");
                }
                if (error.contains("crash")) {
                    retain(2, new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "酷狗播放服务异常 (crash)"));
                } else if (error.contains("failed")) {
                    retain(1, new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "酷狗播放请求失败 (failed)"));
                }
            } else if (reportedStatus == 0) {
                if (error.contains("file not found") || error.contains("hash not found")) {
                    throw new MusicException(MusicErrorCode.NOT_FOUND, error.contains("hash not found")
                        ? "KuGou Hash not found" : "KuGou File not found");
                }
                if (error.contains("m4a not found")) {
                    retain(2, new MusicException(MusicErrorCode.NOT_FOUND, "KuGou M4a not found"));
                } else if (error.contains("bad key")) {
                    retain(2, new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou Bad key"));
                }
            }
        }

        PlayResolution unavailable(IdentityKind identityKind, String requestedQuality) {
            if (refusal != null) throw refusal;
            boolean mayNeedBinding = sawNoUrl && identityKind == IdentityKind.GUEST;
            String message = mayNeedBinding ? "酷狗未提供可播放地址，播放此曲可能需要绑定酷狗账号" : "酷狗未提供可播放地址";
            return PlayResolution.unavailable(requestedQuality, identityKind, message,
                new PlayFailure(PlayFailureReason.NO_AUDIO, mayNeedBinding ? LikelyCause.SIGN_IN : null, null, status));
        }
    }

    private static Integer integerField(JsonNode value) {
        if (value.isIntegralNumber() && value.canConvertToInt()) return value.intValue();
        if (!value.isTextual()) return null;
        try {
            return Integer.valueOf(value.textValue());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Mono<PlaybackAnswer> resolvePlayback(
        CallerContext ctx, Map<String, String> params, PlaybackAlbumIds albumIds, List<String> qualities, PlaybackMisses misses
    ) {
        List<PlaybackAnswer> trials = new ArrayList<>();
        return Flux.fromIterable(qualities)
            .concatMap(quality -> requestPlaybackVariants(ctx, params, albumIds, quality, false, misses))
            .doOnNext(answer -> {
                if (answer.trial() != null) trials.add(answer);
            })
            .filter(answer -> answer.full() && trials.stream().noneMatch(
                trial -> containsPlaybackAsset(trial.payload(), answer.url())))
            .next()
            .switchIfEmpty(Mono.defer(() -> resolvePreview(ctx, params, albumIds, trials, misses)))
            .onErrorResume(MusicException.class, error -> Mono.justOrEmpty(trials.stream()
                .filter(KugouProvider::isBoundedTrial).findFirst())
                .switchIfEmpty(Mono.error(error)));
    }

    private Mono<PlaybackAnswer> requestPlaybackVariants(
        CallerContext ctx, Map<String, String> params, PlaybackAlbumIds albumIds, String quality, boolean preview, PlaybackMisses misses
    ) {
        return requestPlayback(ctx, params, albumIds, quality, preview).flatMap(answer -> {
            misses.observe(answer);
            // The same hash may work without a catalog album ID.
            if (answer.hasUrl() || !albumIds.present() || (!preview && answer.trial() != null)) {
                return Mono.just(answer);
            }
            return requestPlayback(ctx, params, PlaybackAlbumIds.NONE, quality, preview).doOnNext(misses::observe);
        });
    }

    private Mono<PlaybackAnswer> requestPlayback(
        CallerContext ctx, Map<String, String> params, PlaybackAlbumIds albumIds, String quality, boolean preview
    ) {
        Map<String, String> query = new LinkedHashMap<>(params);
        query.put("album_id", albumIds.albumId());
        query.put("album_audio_id", albumIds.albumAudioId());
        query.put("quality", quality);
        query.put("IsFreePart", preview ? "1" : "0");
        String clientTime = String.valueOf(clock.now().getEpochSecond());
        query.put("clienttime", clientTime);
        return androidGet(ctx, PLAYBACK_PATH, query, Map.of(
            "x-router", List.of("trackercdn.kugou.com"),
            "mid", List.of(params.get("mid")),
            "clienttime", List.of(clientTime)))
            .map(root -> {
                String url = root.path("status").asInt() == 1
                    && successfulBusinessCodes(root) && successfulBusinessCodes(root.path("data"))
                    ? firstNonBlank(playbackUrl(root.path("url")), playbackUrl(root.path("backupUrl"))) : "";
                TrialWindow window = readTrialWindow(root);
                if (window == null && !url.isBlank() && "0".equals(root.path("priv_status").asText())) {
                    window = UNKNOWN_TRIAL_WINDOW;
                }
                return new PlaybackAnswer(quality, root, url, window);
            });
    }

    private Mono<PlaybackAnswer> resolvePreview(
        CallerContext ctx, Map<String, String> params, PlaybackAlbumIds albumIds, List<PlaybackAnswer> trials, PlaybackMisses misses
    ) {
        var shortTrial = trials.stream().filter(KugouProvider::isBoundedTrial).findFirst();
        if (shortTrial.isPresent()) return Mono.just(shortTrial.get());
        var retained = firstPlayableTrial(trials);
        return requestPlaybackVariants(ctx, params, albumIds, STANDARD_QUALITY, true, misses)
            .flatMap(answer -> {
                if (!answer.hasUrl()) return Mono.justOrEmpty(retained);
                TrialWindow window = answer.trial();
                if (window == null || window.durationMs() == null) {
                    window = trials.stream().filter(trial -> STANDARD_QUALITY.equals(trial.quality()))
                        .map(PlaybackAnswer::trial).filter(candidate -> candidate.durationMs() != null)
                        .findFirst().orElse(null);
                    if (window == null && retained != null) return Mono.just(retained);
                }
                return Mono.just(answer.withTrial(window == null ? UNKNOWN_TRIAL_WINDOW : window));
            })
            .flatMap(preview -> resolveIndependentClip(ctx, params, preview));
    }

    private Mono<PlaybackAnswer> resolveIndependentClip(
        CallerContext ctx, Map<String, String> params, PlaybackAnswer preview
    ) {
        String clipHash = preview.payload().path("hash_offset").path("clip_hash").asText("").toLowerCase(Locale.ROOT);
        if (preview.trial().durationMs() == null || fitsTrialWindow(preview, preview.trial())
            || !TRACK_HASH.matcher(clipHash).matches() || clipHash.equals(params.get("hash"))) {
            return Mono.just(preview);
        }
        Map<String, String> clipParams = playbackParams(ctx, clipHash, params.get("mid"));
        return requestPlayback(ctx, clipParams, PlaybackAlbumIds.NONE, STANDARD_QUALITY, true)
            .filter(clip -> clip.full() && clip.payload().path("priv_status").asInt() > 0
                && fitsTrialWindow(clip, preview.trial()) && !containsPlaybackAsset(preview.payload(), clip.url()))
            // The authorization belongs to this clip. Keep the original track's trial window.
            .map(clip -> clip.withTrial(preview.trial()))
            .defaultIfEmpty(preview)
            .onErrorReturn(MusicException.class, preview);
    }

    private static PlaybackAnswer firstPlayableTrial(List<PlaybackAnswer> trials) {
        return trials.stream().filter(PlaybackAnswer::hasUrl).findFirst().orElse(null);
    }

    private static boolean isBoundedTrial(PlaybackAnswer answer) {
        return answer.hasUrl() && answer.trial() != null && fitsTrialWindow(answer, answer.trial());
    }

    private static boolean fitsTrialWindow(PlaybackAnswer answer, TrialWindow window) {
        JsonNode payload = answer.payload();
        double seconds = payload.path("timeLength").asDouble(payload.path("time_length").asDouble(0));
        return window.durationMs() != null && seconds > 0 && seconds * 1000 <= window.durationMs();
    }

    private static boolean containsPlaybackAsset(JsonNode payload, String url) {
        URI asset = URI.create(url);
        return containsPlaybackAsset(payload.path("url"), asset) || containsPlaybackAsset(payload.path("backupUrl"), asset);
    }

    private static boolean containsPlaybackAsset(JsonNode candidates, URI asset) {
        if (candidates.isArray()) {
            for (JsonNode candidate : candidates) {
                if (containsPlaybackAsset(candidate, asset)) return true;
            }
            return false;
        }
        String url = playbackUrl(candidates);
        if (url.isBlank()) return false;
        URI previous = URI.create(url);
        // CDN signatures are refreshed independently of the underlying media.
        return previous.getHost().equalsIgnoreCase(asset.getHost()) && previous.getRawPath().equals(asset.getRawPath());
    }

    private PlayResolution mapPlayResolution(CallerContext ctx, String requestedQuality, PlaybackAnswer answer) {
        JsonNode root = answer.payload();
        TrialWindow trial = answer.trial();
        if (trial != null && !fitsTrialWindow(answer, trial)) {
            return PlayResolution.unavailable(requestedQuality, ctx.identityKind(), "酷狗未提供可用的试听片段");
        }
        String ext = root.path("extName").asText("mp3").toLowerCase(Locale.ROOT);
        long bitrate = root.path("bitRate").asLong(root.path("bit_rate").asLong(128_000L));
        if (bitrate > 0 && bitrate < 1000) bitrate *= 1000;
        String actualQuality = switch (root.path("q").asText(root.path("quality").asText())) {
            case "128" -> "standard";
            case "320" -> "exhigh";
            case "flac" -> "lossless";
            case "high" -> "hires";
            default -> "flac".equals(ext) ? "lossless" : bitrate >= 300_000L ? "exhigh" : "standard";
        };
        return new PlayResolution(
            trial != null ? PlayStatus.TRIAL : PlayStatus.FULL,
            new DirectHttpsUrl(answer.url(), false),
            trial,
            requestedQuality,
            actualQuality,
            ext,
            ext,
            bitrate,
            finiteDouble(root.path("volume")),
            clock.now().plus(Duration.ofMinutes(15)),
            ctx.identityKind(),
            trial != null ? "仅支持试听片段" : null);
    }

    private static String requestMid(CallerContext ctx) {
        String storedMid = ctx.deviceCredentials().get("mid");
        return storedMid == null || storedMid.isBlank() || "0".equals(storedMid) ? KugouCrypto.randomMid() : storedMid;
    }

    private static String playbackUrl(JsonNode value) {
        if (value.isArray()) {
            for (JsonNode candidate : value) {
                String url = playbackUrl(candidate);
                if (!url.isBlank()) return url;
            }
            return "";
        }
        if (!value.isTextual()) return "";
        String url = value.asText().trim();
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getRawUserInfo() != null) return "";
            if ("https".equalsIgnoreCase(uri.getScheme())) return url;
            if ("http".equalsIgnoreCase(uri.getScheme())) return "https" + url.substring(uri.getScheme().length());
        } catch (IllegalArgumentException ignored) {
            // An unreadable candidate leaves the other CDN addresses eligible.
        }
        return "";
    }

    private static TrialWindow readTrialWindow(JsonNode root) {
        JsonNode offset = root.path("hash_offset");
        long startMs = offset.path("start_ms").asLong(-1);
        long endMs = offset.path("end_ms").asLong(-1);
        if (startMs >= 0 && endMs > startMs) {
            return new TrialWindow(startMs, endMs, endMs - startMs);
        }
        startMs = root.path("try_begin").asLong(-1);
        endMs = root.path("try_end").asLong(-1);
        if (startMs >= 0 && endMs > startMs) return new TrialWindow(startMs, endMs, endMs - startMs);

        if (!offset.path("clip_hash").asText("").isBlank()
            || hasPurchaseRestriction(root.path("fail_process"))) return UNKNOWN_TRIAL_WINDOW;
        return null;
    }

    private static boolean hasPurchaseRestriction(JsonNode failure) {
        if (failure.isArray()) {
            for (JsonNode reason : failure) {
                if (hasPurchaseRestriction(reason)) return true;
            }
            return false;
        }
        return switch (failure.asText().trim().toLowerCase(Locale.ROOT)) {
            case "buy", "pkg", "vip" -> true;
            default -> false;
        };
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        var ref = new ResourceRef(ID, null, ResourceKind.TRACK, trackId);
        return Mono.defer(() -> {
            var known = playbackCatalog.getOrDefault(
                new PlaybackCatalogKey(ctx.identityKind(), ctx.bindingId(), trackId.toLowerCase(Locale.ROOT)), PlaybackAlbumIds.NONE);
            if (!"0".equals(known.albumAudioId()) && known.durationMs() > 0) {
                return searchCatalogLyrics(ref, trackId, known.albumAudioId(), known.durationMs());
            }
            return getTracks(ctx, List.of(trackId))
                .onErrorResume(MusicException.class, error -> switch (error.errorCode()) {
                    case NOT_FOUND, PROTOCOL_ERROR, RATE_LIMITED, UPSTREAM_UNAVAILABLE, TIMEOUT -> Mono.just(List.of());
                    default -> Mono.error(error);
                })
                .flatMap(tracks -> {
                    if (tracks.isEmpty()) return searchCatalogLyrics(ref, trackId, known.albumAudioId(), known.durationMs());
                    Track track = tracks.getFirst();
                    String albumAudioId = albumIdOrZero(track.opaqueIds().getOrDefault("albumAudioId", ""), known.albumAudioId());
                    long durationMs = track.durationMs() > 0 ? track.durationMs() : known.durationMs();
                    return searchCatalogLyrics(ref, trackId, albumAudioId, durationMs);
                });
        });
    }

    private Mono<LyricDocument> searchCatalogLyrics(ResourceRef ref, String hash, String albumAudioId, long durationMs) {
        String path = "/v1/search";
        // The lyric gateway only needs catalog matching fields, including for an already authorized cloud row.
        Map<String, String> params = new LinkedHashMap<>(Map.of(
            "appid", APP_ID, "clientver", CLIENT_VER, "hash", canonicalTrackId(hash), "album_audio_id", albumAudioId,
            "duration", Long.toString(Math.max(0, durationMs)), "keyword", "", "lrctxt", "1", "man", "no"));
        params.put("signature", KugouCrypto.signatureAndroidParams(params, "", false));
        String url = LYRICS_GATEWAY + path + "?" + encodeParams(params);
        return http.execute(SafeHttpClient.Request.get(url, baseHeaders(LYRICS_GUEST), null))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou lyric search response")))
            .map(response -> parseJson(response, LYRICS_GUEST, path))
            .flatMap(root -> {
                JsonNode candidates = root.path("candidates");
                // The gateway sends HTTP 200 with a distinct not-found envelope for a valid hash with no match.
                if (root.path("status").asInt(-1) == 404 && candidates.isArray() && candidates.isEmpty()
                    && responseFieldMatches(root, "errcode", 404) && responseFieldMatches(root, "error_code", 404)) {
                    return Mono.empty();
                }
                requireLyricSuccess(root);
                if (!candidates.isArray()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou lyric candidates");
                }
                if (candidates.isEmpty()) return Mono.empty();

                JsonNode candidate = candidates.get(0);
                JsonNode id = candidate.path("id");
                JsonNode accessKey = candidate.path("accesskey");
                if (!(id.isTextual() || id.isIntegralNumber()) || id.asText().isBlank()
                    || !accessKey.isTextual() || accessKey.asText().isBlank()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou lyric candidate");
                }
                Mono<LyricTrack> lrc = downloadLyric(id.asText(), accessKey.asText(), "lrc");
                return downloadLyric(id.asText(), accessKey.asText(), "krc")
                    .onErrorResume(MusicException.class, error -> lrc.switchIfEmpty(Mono.error(error)))
                    .switchIfEmpty(lrc);
            })
            .map(track -> new LyricDocument(ref, instrumentalNotice(track.fallbackText()), false, List.of(track)))
            .defaultIfEmpty(new LyricDocument(ref, false, false, List.of()));
    }

    private Mono<LyricTrack> downloadLyric(String id, String accessKey, String format) {
        return Mono.defer(() -> androidGet(LYRICS_GATEWAY, LYRICS_GUEST, "/download", Map.of(
            "ver", "1", "client", "android", "id", id, "accesskey", accessKey, "fmt", format, "charset", "utf8")))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou lyric download response")))
            .mapNotNull(response -> {
                requireLyricSuccess(response);
                JsonNode content = response.path("content");
                if (!content.isTextual()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou lyric content");
                }
                return KugouLyricDecoder.decode(content.asText(), "krc".equals(format));
            });
    }

    private static void requireLyricSuccess(JsonNode root) {
        if (hasLyricCode(root, 429)) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "KuGou rate limited");
        }
        if (hasLyricCode(root, 401) || hasLyricCode(root, 403)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "酷狗未允许访问该资源");
        }
        boolean success = responseFieldMatches(root, "status", 1) || responseFieldMatches(root, "status", 200);
        for (String code : List.of("error_code", "errcode")) {
            success &= responseFieldMatches(root, code, 0) || responseFieldMatches(root, code, 200);
        }
        if (!success) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou lyrics rejected (error_code=" + businessCode(root) + ")");
        }
    }

    private static boolean hasLyricCode(JsonNode root, int expected) {
        return root.path("status").asInt(-1) == expected || root.path("error_code").asInt(-1) == expected
            || root.path("errcode").asInt(-1) == expected;
    }

    @Override
    public Mono<List<ChorusRange>> getChorusRanges(CallerContext ctx, String trackId) {
        return Mono.defer(() -> {
            String hash = requireTrackHash(trackId);
            return androidGet("https://expendablekmrcdn.kugou.com", ctx, "/v1/audio_climax/audio",
                Map.of("data", MAPPER.createArrayNode().add(MAPPER.createObjectNode().put("hash", hash)).toString()));
        }).map(root -> {
            requireReadSuccess(root, "chorus ranges");
            JsonNode data = root.path("data");
            if (data.isNull() && root.path("status").asInt() == 1) return List.of();
            if (!data.isArray()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou chorus ranges");
            }
            return data.valueStream().map(row -> new ChorusRange(row.path("start_time").asLong(-1), row.path("end_time").asLong(-1)))
                .filter(range -> range.startTime() >= 0 && range.endTime() > range.startTime()).toList();
        });
    }

    @Override
    public Mono<LyricSearchAlias> getLyricSearchAlias(CallerContext ctx, String trackId) {
        return getTracks(ctx, List.of(trackId)).flatMapIterable(Function.identity())
            .filter(track -> track.metadata() != null && !track.metadata().aliases().isEmpty())
            .next().map(track -> new LyricSearchAlias(track.metadata().aliases().getFirst(),
            track.artists().stream().map(ArtistSummary::name).collect(Collectors.joining(", ")),
            track.album() == null ? null : track.album().title()));
    }

    @Override
    public Mono<Track> resolveTrackCatalogRefs(CallerContext ctx, String trackId) {
        return getTracks(ctx, List.of(trackId)).flatMapIterable(Function.identity())
            .next()
            .flatMap(track -> {
                String resolvedTrackId = track.ref().itemId();
                String lookupId = albumIdOrZero(track.opaqueIds().getOrDefault("albumAudioId", ""),
                    track.opaqueIds().getOrDefault("mixSongId", ""));
                if ("0".equals(lookupId)) {
                    var known = playbackCatalog.get(new PlaybackCatalogKey(
                        ctx.identityKind(), ctx.bindingId(), resolvedTrackId.toLowerCase(Locale.ROOT)));
                    if (known != null) lookupId = known.albumAudioId();
                }
                if ("0".equals(lookupId)) return Mono.just(track);
                var body = Map.<String, Object>of("data", List.of(Map.of("entity_id", Long.parseLong(lookupId))),
                    "fields", "album_info,authors.base,base,audio_info");
                return androidPost(ctx, "/kmr/v2/audio", Map.of(), body,
                    Map.of("x-router", List.of("openapi.kugou.com"), "kg-tid", List.of("238"))).map(root -> {
                        requireReadSuccess(root, "track catalog references");
                        JsonNode rows = arrayIn(root.path("data"), "info", "list", "audios");
                        if (!rows.isArray()) {
                            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou track catalog references");
                        }
                        for (JsonNode candidate : rows) {
                            if (!matchesCatalogHash(candidate, resolvedTrackId)) continue;
                            Track resolved = mapTrack(ctx, candidate);
                            return new Track(track.ref(), track.title(),
                                resolved.artists().isEmpty() ? track.artists() : resolved.artists(),
                                resolved.album() == null ? track.album() : resolved.album(), track.durationMs(), track.coverUrl(),
                                track.coverProxyRef(), track.explicit(), track.availabilityHint(), track.opaqueIds(), track.metadata());
                        }
                        return track;
                    });
            });
    }

    private static boolean matchesCatalogHash(JsonNode song, String expected) {
        JsonNode audio = song.path("audio_info");
        return expected.equalsIgnoreCase(audio.path("hash").asText(""))
            || expected.equalsIgnoreCase(audio.path("hash_128").asText(""));
    }

    private static boolean instrumentalNotice(String plainText) {
        if (plainText == null) return false;
        return plainText.strip().matches("(?s)^纯音乐[，,、\\s]*(请欣赏|无歌词)[。！!\\s]*$");
    }

    private static Double finiteDouble(JsonNode node) {
        double value = node.asDouble(Double.NaN);
        return Double.isFinite(value) ? value : null;
    }

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        String mid = deviceFields.getOrDefault("mid", KugouCrypto.randomMid());
        String dfid = deviceFields.getOrDefault("dfid", "-");
        CallerContext guest = CallerContext.guest(Map.of("mid", mid, "dfid", dfid));
        if ("qr".equals(flowId)) {
            Map<String, String> q = new LinkedHashMap<>();
            q.put("appid", QR_APP_ID);
            q.put("type", "1");
            q.put("plat", "4");
            q.put("qrcode_txt", "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=" + APP_ID + "&");
            q.put("srcappid", SRC_APP_ID);
            return webGet(QR_LOGIN_GATEWAY, guest, "/v2/qrcode", q)
                .map(r -> {
                    JsonNode data = requireReadData(r, "QR start");
                    String qrKey = firstNonBlank(data.path("qrcode").asText(""), data.path("qrkey").asText(""),
                        data.path("key").asText(""));
                    if (qrKey.isEmpty()) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR,
                            "KuGou QR init failed: " + r.path("errmsg").asText("empty qrcode"));
                    }
                    String qrUrl = "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=" + APP_ID + "&qrcode=" + enc(qrKey);
                    String img = data.path("qrcode_img").asText(null);
                    return new AuthStartResult("qr", qrKey, qrUrl,
                        (img != null && img.startsWith("data:image/")) ? img : null, false, false,
                        clock.now().plus(Duration.ofMinutes(3)),
                        Map.of("qrcode", qrKey, "mid", mid, "dfid", dfid), "请使用酷狗 App 扫码");
                });
        }
        if ("sms".equals(flowId)) {
            String phone = input == null ? "" : input.getOrDefault("phone", "").trim();
            if (phone.isBlank()) return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "phone is required"));
            return androidPost(SMS_SEND_GATEWAY, guest, SMS_SEND_PATH, Map.of(),
                Map.of("mobile", phone, "businessid", 5, "plat", 3), Map.of())
                .map(r -> {
                    requireSmsSuccess(r, SMS_SEND_PATH);
                    return new AuthStartResult("sms", null, null, null, true, true,
                        clock.now().plus(Duration.ofMinutes(5)),
                        Map.of("phone", phone, "mid", mid, "dfid", dfid), "验证码已发送，请输入短信验证码并点击确认绑定");
                });
        }
        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported KuGou flow: " + flowId));
    }

    @Override
    public Mono<AuthPollResult> pollAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String qrcode = sessionState.getOrDefault("qrcode", "");
        if (!"qr".equals(flowId) || qrcode.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing KuGou QR session"));
        }
        String mid = sessionState.getOrDefault("mid", deviceFields.getOrDefault("mid", KugouCrypto.randomMid()));
        String dfid = sessionState.getOrDefault("dfid", deviceFields.getOrDefault("dfid", "-"));
        Map<String, String> q = new LinkedHashMap<>();
        q.put("plat", "4");
        q.put("appid", APP_ID);
        q.put("srcappid", SRC_APP_ID);
        q.put("qrcode", qrcode);
        return webGet(QR_LOGIN_GATEWAY, CallerContext.guest(Map.of("mid", mid, "dfid", dfid)),
            "/v2/get_userinfo_qrcode", q)
            .map(r -> {
                JsonNode d = requireReadData(r, "QR status");
                int status = d.path("status").asInt(d.path("code").asInt(-1));
                String uid = firstNonBlank(d.path("userid").asText(""), d.path("user_id").asText(""));
                String token = d.path("token").asText("");
                return switch (status) {
                    case 0 -> new AuthPollResult(PollState.EXPIRED, "0", "qr_expired", "二维码已过期", "", null, null, false, Map.of(), Map.of());
                    case 1 -> new AuthPollResult(PollState.WAITING, "1", null, null, "等待扫码", null, null, false, Map.of(), Map.of());
                    case 2, 3 -> new AuthPollResult(PollState.SCANNED, String.valueOf(status), null, null, "已扫码待确认",
                        d.path("nickname").asText(null), collectionCover(d), false, Map.of(), Map.of());
                    case 4 -> {
                        if (positiveId(uid) == 0 || token.isBlank()) {
                            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou QR confirmation missing account credentials");
                        }
                        yield new AuthPollResult(PollState.CONFIRMED, "4", null, null, "已确认",
                            d.path("nickname").asText(null), collectionCover(d), false,
                            Map.of("token", token, "userid", uid, "nickname", d.path("nickname").asText("")),
                            Map.of("token", token, "userid", uid));
                    }
                    default -> new AuthPollResult(PollState.REJECTED, String.valueOf(status), "rejected", "扫码被拒", "", null, null, false, Map.of(), Map.of());
                };
            });
    }

    @Override
    public Mono<AuthConfirmResult> confirmAuth(
        String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String mid = sessionState.getOrDefault("mid", deviceFields.getOrDefault("mid", KugouCrypto.randomMid()));
        String dfid = sessionState.getOrDefault("dfid", deviceFields.getOrDefault("dfid", "-"));
        if ("sms".equals(flowId)) {
            String phone = (input != null && !input.getOrDefault("phone", "").isBlank())
                ? input.get("phone").trim()
                : sessionState.getOrDefault("phone", "").trim();
            String code = input == null ? "" : input.getOrDefault("code", "").trim();
            if (phone.isBlank() || code.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "phone and code are required"));
            }
            long nowMs = clock.now().toEpochMilli();
            final String plainJson;
            final String pkJson;
            try {
                plainJson = MAPPER.writeValueAsString(Map.of("mobile", phone, "code", code));
                KugouCrypto.AesResult aes = KugouCrypto.aesEncryptLogin(plainJson, null);
                pkJson = MAPPER.writeValueAsString(Map.of("clienttime_ms", nowMs, "key", aes.tempKey()));
                String masked = phone.length() >= 11
                    ? phone.substring(0, 2) + "*****" + phone.substring(10, 11)
                    : phone;
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("plat", 1);
                body.put("support_multi", 1);
                String userId = input.getOrDefault("userid", "").trim();
                if (!userId.isEmpty()) body.put("userid", userId);
                body.put("t1", 0);
                body.put("t2", 0);
                body.put("t3", "MCwwLDAsMCwwLDAsMCwwLDA=");
                body.put("clienttime_ms", nowMs);
                body.put("mobile", masked);
                body.put("key", KugouCrypto.signParamsKey(String.valueOf(nowMs), APP_ID, CLIENT_VER, false));
                body.put("pk", KugouCrypto.rsaEncryptLogin(pkJson).toUpperCase());
                body.put("params", aes.cipherHex());
                Map<String, List<String>> extraHeaders = Map.of(
                    "support-calm", List.of("1"),
                    "User-Agent", List.of("Android16-1070-11440-130-0-LOGIN-wifi"));
                return androidPost(SMS_LOGIN_GATEWAY, CallerContext.guest(Map.of("mid", mid, "dfid", dfid)),
                    SMS_LOGIN_PATH, Map.of(), body, extraHeaders)
                    .flatMap(r -> {
                        requireSmsSuccess(r, SMS_LOGIN_PATH);
                        JsonNode d = r.path("data");
                        String token = d.path("token").asText("");
                        String t1 = d.path("t1").asText("");
                        String secu = d.path("secu_params").asText("");
                        if (!secu.isBlank()) {
                            String decrypted = KugouCrypto.aesDecryptLogin(secu, aes.tempKey());
                            try {
                                JsonNode secNode = MAPPER.readTree(decrypted);
                                if (secNode.isObject()) {
                                    token = secNode.path("token").asText(token);
                                    t1 = secNode.path("t1").asText(t1);
                                } else {
                                    token = decrypted;
                                }
                            } catch (Exception notJson) {
                                token = decrypted;
                            }
                        }
                        String userid = d.path("userid").asText("");
                        if (token.isBlank() || userid.isBlank() || "0".equals(userid)) {
                            return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "KuGou SMS response missing token/userid"));
                        }
                        String nickname = d.path("nickname").asText("KG-" + userid);
                        String avatar = fixCover(d.path("pic").asText(null));
                        Map<String, String> creds = new LinkedHashMap<>();
                        creds.put("token", token);
                        creds.put("userid", userid);
                        if (!t1.isBlank()) creds.put("t1", t1);
                        UserProfile profile = new UserProfile(userid, nickname, avatar, d.path("vip_type").asInt(0) > 0, Map.of());
                        final String finalToken = token;
                        return resolvePerUserDeviceFields(mid, dfid, userid, finalToken)
                            .map(dev -> new AuthConfirmResult(userid, profile, creds,
                                dev, false, false, clock.now().plus(Duration.ofDays(14))));
                    });
            } catch (Exception e) {
                return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Failed to encode KuGou SMS login", e));
            }
        }
        if (!"qr".equals(flowId)) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported KuGou flow: " + flowId));
        }
        // QR 确认：严禁消费客户端 input 注入的 token/userid，仅信任服务端 pollAuth 核验写入的 sessionState
        String token = sessionState.getOrDefault("token", "");
        String userid = sessionState.getOrDefault("userid", "");
        if (token.isBlank() || userid.isBlank() || "0".equals(userid)) {
            return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "KuGou QR login not yet confirmed"));
        }
        UserProfile profile = new UserProfile(userid, sessionState.getOrDefault("nickname", "KG-" + userid), null, false, Map.of());
        return resolvePerUserDeviceFields(mid, dfid, userid, token)
            .map(dev -> new AuthConfirmResult(userid, profile,
                Map.of("token", token, "userid", userid),
                dev, false, false, clock.now().plus(Duration.ofDays(14))));
    }

    @Override
    public Mono<Void> logoutUpstream(CallerContext ctx) {
        return Mono.fromRunnable(() -> {
            if (ctx.identityKind() != IdentityKind.USER || ctx.bindingId() == null) return;
            accountRecommendationCache.keySet().removeIf(key -> Objects.equals(key.binding(), ctx.bindingId()));
            anonymousSearchQueries.keySet().removeIf(key -> Objects.equals(key.binding(), ctx.bindingId()));
            playbackCatalog.keySet().removeIf(key -> Objects.equals(key.bindingId(), ctx.bindingId()));
        });
    }

    /** 首次绑定时尽力调用 {@code /risk/v3/r_register_dev} 取得每用户独立 {@code dfid}，绝不把占位符 {@code "-"} 写入持久设备 Secret。 */
    private Mono<Map<String, String>> resolvePerUserDeviceFields(String mid, String existingDfid, String userid, String token) {
        if (existingDfid != null && !existingDfid.isBlank() && !"-".equals(existingDfid)) {
            return Mono.just(Map.of("mid", mid, "dfid", existingDfid));
        }
        final KugouCrypto.AesResult aes;
        final String pParam;
        try {
            Map<String, Object> devPayload = new LinkedHashMap<>();
            devPayload.put("brand", "Redmi");
            devPayload.put("device", "marble");
            devPayload.put("manufacturer", "Xiaomi");
            devPayload.put("imei", mid);
            devPayload.put("uuid", mid);
            devPayload.put("batteryLevel", 100);
            devPayload.put("batteryStatus", 3);
            aes = KugouCrypto.playlistAesEncrypt(MAPPER.writeValueAsString(devPayload), null);
            pParam = KugouCrypto.rsaEncryptPkcs1(MAPPER.writeValueAsString(
                Map.of("aes", aes.tempKey(), "uid", userid, "token", token)));
        } catch (Exception e) {
            return Mono.just(Map.of("mid", mid));
        }
        long ts = clock.now().getEpochSecond();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("appid", APP_ID);
        params.put("clientver", CLIENT_VER);
        params.put("clienttime", String.valueOf(ts));
        params.put("mid", mid);
        params.put("dfid", "-");
        params.put("part", "1");
        params.put("platid", "1");
        params.put("p", pParam);
        params.put("signature", KugouCrypto.signatureAndroidParams(params, aes.cipherHex(), false));
        String url = "https://userservice.kugou.com/risk/v3/r_register_dev?" + params.entrySet().stream()
            .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
            .collect(Collectors.joining("&"));
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("text/plain; charset=utf-8"),
            "mid", List.of(mid),
            "dfid", List.of("-"),
            "userid", List.of(userid));
        return http.execute(SafeHttpClient.Request.post(url, headers, aes.cipherHex().getBytes(StandardCharsets.UTF_8), null))
            .map(resp -> {
                if (resp.status() == 200 && resp.body() != null && resp.body().length > 0) {
                    String plain = KugouCrypto.playlistAesDecryptBytes(resp.body(), aes.tempKey());
                    try {
                        JsonNode root = MAPPER.readTree(plain);
                        String registered = root.path("data").path("dfid").asText(root.path("dfid").asText("")).trim();
                        if (!registered.isBlank() && !"-".equals(registered)) {
                            return Map.of("mid", mid, "dfid", registered);
                        }
                    } catch (Exception ignored) {
                        // ignore malformed register_dev response
                    }
                }
                return Map.of("mid", mid);
            })
            .onErrorReturn(Map.of("mid", mid));
    }

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        String uid = ctx.credentials().getOrDefault("userid", "");
        String token = ctx.credentials().getOrDefault("token", "");
        if (ctx.identityKind() != IdentityKind.USER || positiveId(uid) == 0 || token.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing KuGou userid or token"));
        }
        long tsSec = clock.now().getEpochSecond();
        Map<String, Object> pPayload = new LinkedHashMap<>();
        pPayload.put("token", token);
        pPayload.put("clienttime", tsSec);
        final String pk;
        try {
            pk = KugouCrypto.rsaEncryptLogin(MAPPER.writeValueAsString(pPayload)).toUpperCase(Locale.ROOT);
        } catch (Exception e) {
            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Failed to encode KuGou profile payload", e));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("visit_time", tsSec);
        body.put("usertype", 1);
        body.put("p", pk);
        body.put("userid", uid.matches("^\\d+$") ? Long.parseLong(uid) : uid);
        return androidPost(ctx, "/v3/get_my_info", Map.of("plat", "1"), body,
            Map.of("x-router", List.of("usercenter.kugou.com")))
            .map(r -> {
                JsonNode data = requireReadData(r, "profile");
                JsonNode profile = data.path("user_info").isObject() ? data.path("user_info") : data.path("profile");
                JsonNode d = profile.isObject() ? profile : data;
                String account = firstNonBlank(d.path("userid").asText(""), d.path("user_id").asText(""));
                String nick = firstNonBlank(d.path("nickname").asText(""), d.path("nick_name").asText(""),
                    d.path("username").asText(""), d.path("name").asText(""));
                if ((!account.isBlank() && !uid.equals(account)) || nick.isBlank()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou profile identity");
                }
                String pic = collectionCover(d);
                boolean vip = d.path("is_vip").asInt(0) > 0
                    || d.path("vip_type").asInt(0) > 0
                    || d.path("m_type").asInt(0) > 0
                    || d.path("y_type").asInt(0) > 0;
                return new UserProfile(uid, nick, pic, vip, Map.of());
            }).flatMap(profile -> profile.vip() ? Mono.just(profile)
                : androidGet("https://kugouvip.kugou.com", ctx, "/v1/get_union_vip", Map.of("busi_type", "concept"))
                    .map(root -> {
                        JsonNode data = requireReadData(root, "VIP status");
                        boolean vip = hasActiveVip(data) || data.path("busi_vip").valueStream().anyMatch(KugouProvider::hasActiveVip);
                        return new UserProfile(profile.accountId(), profile.nickname(), profile.avatarUrl(), vip, profile.extras());
                    }).onErrorReturn(profile).defaultIfEmpty(profile));
    }

    private static boolean hasActiveVip(JsonNode row) {
        return row.path("vip_type").asInt(row.path("vipType").asInt(0)) > 0 || row.path("is_vip").asInt(0) > 0;
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        return scanCloudList(ctx).flatMapSequential(row -> mapLibraryPlaylist(ctx, row), 4).collectList();
    }

    @Override
    public Mono<PageResult<PlaylistSummary>> getUserPlaylistPage(CallerContext ctx, int offset, int limit) {
        var page = NumberedPage.of(offset, limit, CLOUD_LIST_PAGE_SIZE);
        return readCloudListPage(ctx, page.number(), page.size()).flatMap(raw -> {
            int base = (page.number() - 1) * page.size();
            return Flux.fromIterable(raw.rows()).skip(page.offset() - base)
                .flatMapSequential(row -> mapLibraryPlaylist(ctx, row), 4)
                .collectList().map(items -> new PageResult<>(items, page.offset(), page.size(), raw.playlistCount(),
                    raw.hasMore(), raw.hasMore() ? base + page.size() : Math.max(page.offset(), base + raw.rows().size())));
        });
    }

    private Mono<PlaylistSummary> mapLibraryPlaylist(CallerContext ctx, JsonNode row) {
        if (isSavedAlbum(row)) return Mono.empty();
        String gid = firstNonBlank(globalListId(row), localListId(row));
        String name = playlistName(row);
        if (gid.isBlank() || name.isBlank()) return Mono.empty();
        String uid = ctx.credentials().getOrDefault("userid", "");
        String creator = firstNonBlank(row.path("list_create_userid").asText(""), row.path("create_userid").asText(""));
        boolean owned = isOwnedPlaylist(row, uid);
        String cover = collectionCover(row);
        Mono<String> image = Mono.justOrEmpty(cover);
        if (cover == null && owned && !globalListId(row).isBlank()) {
            image = readPlaylist(ctx, gid, 0, 1).mapNotNull(root -> {
                var latest = playlistRows(requireReadData(root, "playlist cover")).path(0);
                if (!isPlayableHash(trackHash(latest))) return null;
                return mapTrack(ctx, latest).coverUrl();
            }).onErrorResume(MusicException.class, error -> Mono.empty());
        }
        boolean builtIn = isBuiltInLikedPlaylist(row);
        boolean named = isNamedLikedPlaylist(row);
        Mono<Boolean> liked = owned ? isDefaultLikedPlaylist(ctx, gid, builtIn, named) : Mono.just(false);
        return image.defaultIfEmpty("").zipWith(liked).map(result -> {
            String pic = result.getT1().isBlank() ? null : result.getT1();
            PlaylistKind kind = result.getT2() ? PlaylistKind.LIKED : owned
                ? (named || positiveId(localListId(row)) == 0 || globalListId(row).isBlank()
                    ? PlaylistKind.OWNED_SYSTEM : PlaylistKind.OWNED_ORDINARY) : null;
            return new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST, gid), name, description(row),
                pic, coverProxyRefForUrl(pic), row.path("list_create_username").asText(""),
                owned && (creator.isBlank() || "0".equals(creator)) ? uid : creator, row.path("count").asInt(0),
                owned, row.path("is_pri").asInt(0) == 1, row.path("list_ver").asText(""), collectionMetadata(row), kind);
        });
    }

    @Override
    public Mono<List<AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
        return getSavedAlbumPage(ctx, offset, limit).map(PageResult::items);
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getSavedAlbumPage(CallerContext ctx, int offset, int limit) {
        int size = Math.max(1, Math.min(limit, CLOUD_LIST_PAGE_SIZE));
        int start = Math.max(0, offset);
        int skip = start % size;
        return readCloudListPage(ctx, start / size + 1, size).map(page -> {
            List<AlbumSummary> albums = new ArrayList<>();
            for (int i = skip; i < page.rows().size(); i++) {
                JsonNode row = page.rows().get(i);
                if (!isSavedAlbum(row)) continue;
                AlbumSummary album = mapAlbum(row, savedAlbumId(row));
                if (album != null) albums.add(album);
            }
            int rawCount = Math.max(0, page.rows().size() - skip);
            // The upstream takes page numbers, so even a short page advances to the next page boundary.
            int nextOffset = page.hasMore() ? Math.multiplyExact(page.number(), size) : start + rawCount;
            return new PageResult<>(albums, start, size, page.albumCount(), page.hasMore(), nextOffset);
        });
    }

    private record CloudListPage(int number, JsonNode rows, int albumCount, int playlistCount, boolean hasMore) {}

    private Mono<CloudListPage> readCloudListPage(CallerContext ctx, int page, int pageSize) {
        String uid = ctx.credentials().getOrDefault("userid", "");
        String token = ctx.credentials().getOrDefault("token", "");
        if (ctx.identityKind() != IdentityKind.USER || positiveId(uid) == 0 || token.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing KuGou userid or token"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userid", uid);
        body.put("token", token);
        body.put("total_ver", 979);
        body.put("type", 2);
        body.put("page", page);
        body.put("pagesize", pageSize);
        return androidPost(ctx, CLOUD_LIST_PATH, Map.of("plat", "1"), body, CLOUD_LIST_ROUTER)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou cloud list response")))
            .map(root -> {
                JsonNode data = requireReadData(root, "cloud list");
                JsonNode rows = data.path("info");
                if (!rows.isArray() || rows.size() > pageSize) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou cloud list rows");
                }
                Integer total = nonnegativeCount(data.path("total"), data.path("list_count"), data.path("total_count"));
                if (total == null && data.path("count").asInt(-1) > pageSize) total = data.path("count").asInt();
                boolean moreByCount = total == null ? rows.size() == pageSize : page * pageSize < total;
                boolean hasMore = upstreamHasMore(data, moreByCount);
                if (hasMore && rows.isEmpty()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou cloud list page did not advance");
                }
                if (total != null && moreByCount && !hasMore) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Inconsistent KuGou cloud list pagination");
                }
                return new CloudListPage(page, rows, Math.max(-1, data.path("album_count").asInt(-1)),
                    Math.max(-1, data.path("playlist_count").asInt(-1)), hasMore);
            });
    }

    private static boolean upstreamHasMore(JsonNode data, boolean fallback) {
        JsonNode more = data.has("has_more") ? data.path("has_more") : data.path("hasMore");
        return more.asBoolean(more.asInt(fallback ? 1 : 0) == 1);
    }

    private static String musicLibId(JsonNode row) {
        return firstNonBlank(row.path("musiclib_id").asText(""), row.path("musicLibId").asText(""));
    }

    private static boolean isSavedAlbum(JsonNode row) {
        return row.path("source").asInt() == 2 || ALBUM_ID.matcher(musicLibId(row)).matches();
    }

    private static String savedAlbumId(JsonNode row) {
        return albumIdOrZero(musicLibId(row), albumIdFrom(row), row.path("list_create_listid").asText(""));
    }

    @Override
    public Mono<Long> getLikedTrackCount(CallerContext ctx) {
        return findLikedPlaylistRow(ctx).mapNotNull(row -> {
            Integer count = nonnegativeCount(row.path("song_count"), row.path("count"), row.path("m_count"),
                row.path("music_num"), row.path("total"));
            return count == null ? null : count.longValue();
        });
    }

    @Override
    public Mono<Boolean> getSubscriptionStatus(CallerContext ctx, ResourceKind kind, String itemId) {
        return Mono.defer(() -> {
            accountBody(ctx);
            return switch (kind) {
                case PLAYLIST -> itemId.startsWith(RANK_REF_PREFIX) || isRecommendationRef(itemId)
                    ? Mono.just(false) : scanCloudList(ctx).any(row -> matchesPlaylist(row, itemId));
                case ALBUM -> {
                    String id = requireCatalogId(itemId);
                    yield scanCloudList(ctx).any(row -> isSavedAlbum(row) && id.equals(savedAlbumId(row)));
                }
                default -> Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Invalid KuGou subscription kind"));
            };
        });
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        return findLikedPlaylist(ctx).flatMap(playlist -> scanPlaylistRows(ctx, playlist.globalId())
            .map(PlaylistTrackRow::hash)
            .filter(KugouProvider::isPlayableHash)
            .collect(Collectors.toUnmodifiableSet()));
    }

    private Flux<PlaylistTrackRow> scanPlaylistRows(CallerContext ctx, String globalId) {
        return scanPlaylistRows(ctx, globalId, null, false);
    }

    private Flux<PlaylistTrackRow> scanPlaylistRows(CallerContext ctx, String globalId, String revision, boolean editing) {
        return Flux.defer(() -> {
            Set<Long> seenFileIds = new HashSet<>();
            return readPlaylistTrackPage(ctx, globalId, null, revision, editing).expand(page -> {
                    if (!page.hasMore()) return Mono.empty();
                    if (page.number() >= MAX_LIKED_TRACK_PAGES) {
                        return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou playlist track scan exceeded its page limit"));
                    }
                    return readPlaylistTrackPage(ctx, globalId, page, revision, editing);
                })
                .concatMapIterable(PlaylistTrackPage::rows)
                .doOnNext(row -> {
                    if (row.fileId() > 0 && !seenFileIds.add(row.fileId())) {
                        throw new MusicException(editing ? MusicErrorCode.CONFLICT : MusicErrorCode.PROTOCOL_ERROR,
                            "KuGou playlist track file id is ambiguous");
                    }
                });
        });
    }

    private record PlaylistRef(long localId, String globalId) {}

    private Mono<JsonNode> findLikedPlaylistRow(CallerContext ctx) {
        String uid = ctx.credentials().getOrDefault("userid", "");
        return scanCloudList(ctx)
            .filter(row -> isOwnedPlaylist(row, uid))
            .filter(row -> isBuiltInLikedPlaylist(row) || isNamedLikedPlaylist(row))
            .takeUntil(KugouProvider::isBuiltInLikedPlaylist)
            .collectList()
            .map(candidates -> {
                if (candidates.isEmpty() || (candidates.size() > 1 && !isBuiltInLikedPlaylist(candidates.getLast()))) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou liked playlist could not be resolved");
                }
                return candidates.getLast();
            });
    }

    private Mono<PlaylistRef> findLikedPlaylist(CallerContext ctx) {
        return findLikedPlaylistRow(ctx).map(KugouProvider::requirePlaylistRef);
    }

    private Mono<Boolean> isDefaultLikedPlaylist(CallerContext ctx, String playlistId, boolean builtIn, boolean named) {
        if (builtIn) return Mono.just(true);
        if (!named) return Mono.just(false);
        // A named fallback can coexist with the actual built-in playlist on a later page.
        return findLikedPlaylistRow(ctx).map(row -> matchesPlaylist(row, playlistId))
            .onErrorReturn(MusicException.class, false);
    }

    private Flux<JsonNode> scanCloudList(CallerContext ctx) {
        return Mono.defer(() -> readCloudListPage(ctx, 1, CLOUD_LIST_PAGE_SIZE))
            .expand(page -> {
                if (!page.hasMore()) return Mono.empty();
                if (page.number() >= MAX_LIKED_PLAYLIST_LOOKUP_PAGES) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou cloud list scan exceeded its page limit"));
                }
                return readCloudListPage(ctx, page.number() + 1, CLOUD_LIST_PAGE_SIZE);
            })
            .concatMapIterable(CloudListPage::rows);
    }

    private static PlaylistRef requirePlaylistRef(JsonNode row) {
        String globalId = globalListId(row);
        long localId = positiveId(localListId(row));
        if (globalId.isEmpty() || "0".equals(globalId) || localId == 0) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou playlist is missing its global or local id");
        }
        return new PlaylistRef(localId, globalId);
    }

    private static String globalListId(JsonNode row) {
        return firstNonBlank(row.path("global_collection_id").asText(""), row.path("globalCollectionId").asText(""));
    }

    private static long positiveId(String value) {
        try {
            return Math.max(0, Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static boolean isOwnedPlaylist(JsonNode row, String uid) {
        JsonNode type = row.path("type");
        if (isSavedAlbum(row) || (row.hasNonNull("type") && type.asInt(-1) != 0)) return false;
        String creator = firstNonBlank(row.path("list_create_userid").asText(""), row.path("create_userid").asText(""));
        return creator.isEmpty() || "0".equals(creator) || uid.equals(creator);
    }

    private static String localListId(JsonNode row) {
        return firstNonBlank(row.path("listid").asText(""), row.path("list_id").asText(""));
    }

    private static boolean isBuiltInLikedPlaylist(JsonNode row) {
        return "2".equals(localListId(row));
    }

    private static boolean isNamedLikedPlaylist(JsonNode row) {
        String name = firstNonBlank(row.path("name").asText(""), row.path("listname").asText("")).trim();
        return "我喜欢".equals(name) || "我喜欢的音乐".equals(name);
    }

    private record PlaylistTrackRow(String hash, long fileId) {}

    private record PlaylistTrackPage(
        int number, List<PlaylistTrackRow> rows, int nextOffset, int total, String revision, boolean hasMore
    ) {}

    private Mono<PlaylistTrackPage> readPlaylistTrackPage(
        CallerContext ctx, String playlistId, PlaylistTrackPage previous, String expectedRevision, boolean editing
    ) {
        int offset = previous == null ? 0 : previous.nextOffset();
        int page = previous == null ? 1 : previous.number() + 1;
        int priorTotal = previous == null ? -1 : previous.total();
        String priorRevision = previous == null ? null : previous.revision();
        var response = readPlaylist(ctx, playlistId, offset, LIKED_TRACK_PAGE_SIZE)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou playlist track response")));
        return response.map(root -> {
            JsonNode data = requireReadData(root, "playlist tracks");
            String revision = playlistRowRevision(data);
            if (editing && (!playlistResponseMatches(data, playlistId)
                || (revision != null && ((expectedRevision != null && !expectedRevision.equals(revision))
                    || (priorRevision != null && !priorRevision.equals(revision)))))) {
                throw playlistSelectionChanged();
            }
            JsonNode rows = playlistRows(data);
            if (!rows.isArray() || rows.size() > LIKED_TRACK_PAGE_SIZE || data.path("begin_idx").asInt(offset) != offset) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou playlist track page");
            }
            int total = data.path("total").asInt(data.path("total_count").asInt(playlistInfo(data).path("count").asInt(-1)));
            // Some variants put only the current page size in count.
            int count = data.path("count").asInt(-1);
            if (total < 0 && count > rows.size()) total = count;
            if (total < 0) total = priorTotal;
            int nextOffset = offset + rows.size();
            boolean moreByCount = total < 0 ? rows.size() == LIKED_TRACK_PAGE_SIZE : nextOffset < total;
            boolean hasMore = upstreamHasMore(data, moreByCount);
            if ((hasMore && rows.isEmpty()) || (total >= 0 && (nextOffset > total || hasMore != moreByCount))
                || (priorTotal >= 0 && total != priorTotal)) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Inconsistent KuGou playlist track pagination");
            }
            String observedRevision = revision != null ? revision : priorRevision;
            if (editing && !hasMore && expectedRevision != null && observedRevision == null) throw playlistSelectionChanged();
            List<PlaylistTrackRow> tracks = new ArrayList<>();
            for (JsonNode row : rows) {
                String hash = trackHash(row);
                if (!isPlayableHash(hash) && row.path("shield").asInt() != 1) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou playlist track row is missing its audio hash");
                }
                tracks.add(new PlaylistTrackRow(hash.toUpperCase(Locale.ROOT), fileId(row)));
            }
            return new PlaylistTrackPage(page, tracks, nextOffset, total, observedRevision, hasMore);
        });
    }

    private static long fileId(JsonNode row) {
        return positiveId(firstNonBlank(row.path("fileid").asText(""), row.path("FileID").asText(""),
            row.path("file_id").asText(""), row.path("fileId").asText("")));
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        return Mono.defer(() -> {
            String hash = requireTrackHash(trackId);
            return findLikedPlaylist(ctx).flatMap(playlist -> {
                Flux<PlaylistTrackRow> rows = scanPlaylistRows(ctx, playlist.globalId());
                if (liked) {
                    return rows.any(row -> row.hash().equals(hash))
                        .flatMap(present -> present ? Mono.empty() : addPlaylistTracks(ctx, playlist.localId(), List.of(hash)));
                }
                return rows.filter(row -> row.hash().equals(hash)).collectList()
                    .flatMap(selected -> deletePlaylistRows(ctx, playlist, selected));
            });
        });
    }

    private static String requireTrackHash(String trackId) {
        if (trackId == null || !isPlayableHash(trackId)) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid KuGou audio hash");
        }
        return trackId.toUpperCase(Locale.ROOT);
    }

    private Mono<Void> deletePlaylistRows(CallerContext ctx, PlaylistRef playlist, List<PlaylistTrackRow> selected) {
        if (selected.isEmpty()) return Mono.empty();
        Set<Long> fileIds = new LinkedHashSet<>();
        for (PlaylistTrackRow row : selected) {
            if (row.fileId() == 0) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou playlist track has no file id");
            }
            fileIds.add(row.fileId());
        }
        Map<String, Object> body = accountBody(ctx);
        body.put("listid", playlist.localId());
        body.put("type", 0);
        body.put("list_ver", 0);
        body.put("data", fileIds.stream().map(id -> Map.of("fileid", id)).toList());
        return requireMutationSuccess(androidPost(ctx, "/v4/delete_songs", Map.of(), body, CLOUD_LIST_ROUTER),
            "delete playlist tracks");
    }

    private Mono<Void> addPlaylistTracks(CallerContext ctx, long listId, List<String> hashes) {
        Map<String, Object> body = accountBody(ctx);
        body.put("listid", listId);
        body.put("list_ver", 0);
        body.put("type", 0);
        body.put("slow_upload", 1);
        body.put("scene", "false;null");
        body.put("data", hashes.stream().map(hash -> {
            PlaybackAlbumIds ids = playbackCatalog.getOrDefault(
                new PlaybackCatalogKey(ctx.identityKind(), ctx.bindingId(), hash.toLowerCase(Locale.ROOT)),
                PlaybackAlbumIds.NONE);
            return Map.of("number", 1, "name", "", "hash", hash, "size", 0, "sort", 0, "timelen", 0, "bitrate", 0,
                "album_id", Long.parseLong(ids.albumId()), "mixsongid", Long.parseLong(ids.mixSongId()));
        }).toList());
        return requireMutationSuccess(androidPost(ctx, "/cloudlist.service/v6/add_song",
            Map.of("last_time", String.valueOf(clock.now().getEpochSecond()), "last_area", "gztx"), body),
            "add playlist tracks");
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        return Mono.defer(() -> {
            List<String> hashes = requireTrackHashes(trackIds);
            return findEditablePlaylist(ctx, playlistId)
                .flatMap(playlist -> addPlaylistTracks(ctx, playlist.localId(), hashes));
        });
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(
        CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices
    ) {
        return removeTracksFromPlaylist(ctx, playlistId, trackIds, indices, null, List.of());
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(
        CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices, String expectedPlaylistRevision,
        List<String> expectedPlaylistRowIds
    ) {
        return Mono.defer(() -> {
            List<String> hashes = requireTrackHashes(trackIds);
            List<Integer> positions = indices == null ? List.of() : indices;
            if ((!positions.isEmpty() && (positions.size() != hashes.size() || new HashSet<>(positions).size() != positions.size()))
                || (!expectedPlaylistRowIds.isEmpty() && expectedPlaylistRowIds.size() != positions.size())) {
                throw playlistSelectionChanged();
            }
            return findEditablePlaylist(ctx, playlistId)
                .flatMap(playlist -> scanPlaylistRows(ctx, playlist.globalId(), expectedPlaylistRevision, true).collectList()
                    .flatMap(rows -> deletePlaylistRows(ctx, playlist,
                        selectPlaylistRows(ctx, playlist, rows, hashes, positions, expectedPlaylistRowIds))));
        });
    }

    private static List<PlaylistTrackRow> selectPlaylistRows(
        CallerContext ctx, PlaylistRef playlist, List<PlaylistTrackRow> rows, List<String> hashes, List<Integer> positions,
        List<String> expectedRowIds
    ) {
        if (expectedRowIds.isEmpty()) {
            Set<String> requested = new LinkedHashSet<>(hashes);
            Map<String, PlaylistTrackRow> unique = new HashMap<>();
            for (var row : rows) {
                if (requested.contains(row.hash()) && (row.fileId() == 0 || unique.putIfAbsent(row.hash(), row) != null)) {
                    throw playlistSelectionChanged();
                }
            }
            if (unique.size() != requested.size()) throw playlistSelectionChanged();
            for (int i = 0; i < positions.size(); i++) {
                int position = positions.get(i);
                if (position < 0 || position >= rows.size() || !rows.get(position).equals(unique.get(hashes.get(i)))) {
                    throw playlistSelectionChanged();
                }
            }
            return requested.stream().map(unique::get).toList();
        }
        String encodedPlaylist = ResourceRefCodec.encode(new ResourceRef(ID, null, ResourceKind.PLAYLIST, playlist.globalId()));
        List<PlaylistTrackRow> selected = new ArrayList<>();
        for (int i = 0; i < positions.size(); i++) {
            int position = positions.get(i);
            if (position < 0 || position >= rows.size()) throw playlistSelectionChanged();
            PlaylistTrackRow row = rows.get(position);
            if (row.fileId() == 0 || !row.hash().equals(hashes.get(i))
                || !playlistRowId(ctx, encodedPlaylist, row.fileId()).equals(expectedRowIds.get(i))) {
                throw playlistSelectionChanged();
            }
            selected.add(row);
        }
        return selected;
    }

    private static MusicException playlistSelectionChanged() {
        return new MusicException(MusicErrorCode.CONFLICT, "KuGou playlist selection is ambiguous or stale. Refresh and select again.");
    }

    private static List<String> requireTrackHashes(List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "KuGou playlist mutation requires track ids");
        }
        return trackIds.stream().map(KugouProvider::requireTrackHash).toList();
    }

    private Mono<PlaylistRef> findEditablePlaylist(CallerContext ctx, String playlistId) {
        return oneLibraryRow(scanCloudList(ctx).filter(row -> matchesPlaylist(row, playlistId)))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "KuGou playlist cannot be edited")))
            .map(row -> {
                if (!isOwnedPlaylist(row, ctx.credentials().get("userid"))
                    || isBuiltInLikedPlaylist(row) || isNamedLikedPlaylist(row)) {
                    throw new MusicException(MusicErrorCode.FORBIDDEN, "KuGou playlist cannot be edited");
                }
                return requirePlaylistRef(row);
            });
    }

    private static boolean matchesPlaylist(JsonNode row, String id) {
        return id != null && !id.isBlank() && !isSavedAlbum(row)
            && (id.equals(globalListId(row)) || id.equals(localListId(row))
                || id.equals(row.path("list_create_gid").asText("")));
    }

    private static Mono<JsonNode> oneLibraryRow(Flux<JsonNode> rows) {
        return rows.take(2).collectList().flatMap(matches -> {
            if (matches.size() > 1) {
                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Ambiguous KuGou library collection"));
            }
            return matches.isEmpty() ? Mono.empty() : Mono.just(matches.getFirst());
        });
    }

    @Override
    public Mono<Void> setPlaylistSubscribed(CallerContext ctx, String playlistId, boolean subscribed) {
        return Mono.defer(() -> {
            if (playlistId == null || playlistId.isBlank()
                || playlistId.startsWith(RANK_REF_PREFIX) || isRecommendationRef(playlistId)) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "KuGou playlist cannot be subscribed"));
            }
            var existing = oneLibraryRow(scanCloudList(ctx).filter(row -> matchesPlaylist(row, playlistId)));
            if (subscribed) {
                return existing.hasElement().flatMap(saved -> saved ? Mono.empty()
                    : readPlaylistMetadata(ctx, playlistId).flatMap(row -> {
                        String name = playlistName(row);
                        long creatorId = positiveId(firstNonBlank(row.path("create_userid").asText(""),
                            row.path("list_create_userid").asText(""), row.path("userid").asText("")));
                        long creatorListId = positiveId(firstNonBlank(row.path("create_listid").asText(""),
                            row.path("list_create_listid").asText(""), localListId(row)));
                        String creatorGid = firstNonBlank(row.path("list_create_gid").asText(""),
                            row.path("gid").asText(""), globalListId(row), playlistId);
                        return subscribeCollection(ctx, 1, name, creatorId, creatorListId, creatorGid);
                    }));
            }
            return existing.flatMap(row -> {
                if (row.path("type").asInt(-1) != 1) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "KuGou playlist is not a subscription"));
                }
                return deleteLibraryCollection(ctx, row);
            });
        });
    }

    @Override
    public Mono<Void> setAlbumSubscribed(CallerContext ctx, String albumId, boolean subscribed) {
        return Mono.defer(() -> {
            String id = requireCatalogId(albumId);
            var existing = oneLibraryRow(scanCloudList(ctx)
                .filter(row -> isSavedAlbum(row) && id.equals(savedAlbumId(row))));
            if (!subscribed) return existing.flatMap(row -> deleteLibraryCollection(ctx, row));
            return existing.hasElement().flatMap(saved -> saved ? Mono.empty() : readAlbumMetadata(ctx, id).flatMap(row -> {
                JsonNode author = row.path("authors").path(0);
                JsonNode base = author.path("base");
                long creator = positiveId(firstNonBlank(row.path("list_create_userid").asText(""),
                    row.path("create_userid").asText(""), row.path("author_id").asText(""),
                    row.path("authorId").asText(""), row.path("userid").asText(""),
                    base.path("author_id").asText(""), author.path("author_id").asText(""),
                    base.path("id").asText(""), author.path("id").asText("")));
                String name = firstNonBlank(row.path("album_name").asText(""), row.path("AlbumName").asText(""),
                    row.path("name").asText(""));
                return subscribeCollection(ctx, 2, name, creator, positiveId(id), "");
            }));
        });
    }

    private Mono<Void> subscribeCollection(
        CallerContext ctx, int source, String name, long creatorId, long creatorListId, String creatorGid
    ) {
        if (name.isBlank() || creatorId == 0 || creatorListId == 0) {
            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou subscription metadata"));
        }
        var body = accountBody(ctx);
        body.put("name", name);
        body.put("type", 1);
        body.put("source", source);
        body.put("total_ver", 0);
        body.put("is_pri", 0);
        body.put("from_shupinmv", 0);
        body.put("list_create_userid", creatorId);
        body.put("list_create_listid", creatorListId);
        body.put("list_create_gid", creatorGid);
        return requireMutationSuccess(androidPost(ctx, "/cloudlist.service/v5/add_list", Map.of(), body),
            "subscribe collection");
    }

    private Mono<Void> deleteLibraryCollection(CallerContext ctx, JsonNode row) {
        long listId = positiveId(localListId(row));
        if (listId == 0) {
            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing KuGou subscription row id"));
        }
        return Mono.defer(() -> {
            final EncryptedAccountPayload payload = sealAccountPayload(ctx, Map.of("listid", listId, "total_ver", 0, "type", 1));
            String now = String.valueOf(clock.now().getEpochSecond());
            String path = "/v2/delete_list";
            Map<String, String> params = baseParams(ctx, Map.of(
                "p", payload.rsa(), "clienttime", now, "last_time", now, "last_area", "gztx",
                "key", KugouCrypto.signParamsKey(now, APP_ID, CLIENT_VER, false)));
            params.put("signature", KugouCrypto.signatureAndroidParams(params, payload.aes().cipherHex(), false));
            Map<String, List<String>> headers = new LinkedHashMap<>(baseHeaders(ctx));
            headers.putAll(CLOUD_LIST_ROUTER);
            headers.put("Content-Type", List.of("application/x-www-form-urlencoded"));
            return requireMutationSuccess(http.execute(SafeHttpClient.Request.post(GATEWAY + path + "?" + encodeParams(params),
                    headers, payload.aes().cipherHex().getBytes(StandardCharsets.UTF_8), null))
                .map(resp -> decodeEncryptedResponse(ctx, path, resp, payload.aes().tempKey())), "unsubscribe collection");
        });
    }

    private record EncryptedAccountPayload(KugouCrypto.AesResult aes, String rsa) {}

    private static EncryptedAccountPayload sealAccountPayload(CallerContext ctx, Map<String, Object> body) {
        var account = accountBody(ctx);
        try {
            var aes = KugouCrypto.playlistAesEncrypt(MAPPER.writeValueAsString(body), null);
            String rsa = KugouCrypto.rsaEncryptPkcs1(MAPPER.writeValueAsString(
                Map.of("aes", aes.tempKey(), "uid", account.get("userid"), "token", account.get("token"))))
                .toUpperCase(Locale.ROOT);
            return new EncryptedAccountPayload(aes, rsa);
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Could not seal KuGou account payload", e);
        }
    }

    private static JsonNode decodeEncryptedResponse(
        CallerContext ctx, String path, SafeHttpClient.Response response, String key
    ) {
        if (response.status() < 200 || response.status() >= 300) return parseJson(response, ctx, path);
        final String plain;
        try {
            plain = KugouCrypto.playlistAesDecryptBytes(response.body(), key);
        } catch (RuntimeException e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid encrypted KuGou response", e);
        }
        return parseJson(new SafeHttpClient.Response(response.status(), response.headers(),
            plain.getBytes(StandardCharsets.UTF_8)), ctx, path);
    }

    private static Map<String, Object> accountBody(CallerContext ctx) {
        String uid = ctx.credentials().getOrDefault("userid", "");
        String token = ctx.credentials().getOrDefault("token", "");
        if (ctx.identityKind() != IdentityKind.USER || positiveId(uid) == 0 || token.isBlank()) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing KuGou userid or token");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userid", uid);
        body.put("token", token);
        return body;
    }

    private static Mono<Void> requireMutationSuccess(Mono<JsonNode> response, String operation) {
        return response.switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR,
            "Missing KuGou " + operation + " response")))
            .doOnNext(root -> requireMutationAcknowledged(root, operation)).then();
    }

    private static void requireMutationAcknowledged(JsonNode root, String operation) {
        JsonNode data = root.path("data");
        if (!(root.has("status") || data.has("status"))
            || !responseFieldMatches(root, "status", 1) || !responseFieldMatches(data, "status", 1)
            || !successfulBusinessCodes(root) || !successfulBusinessCodes(data)) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR,
                "KuGou " + operation + " rejected (error_code=" + businessCode(root) + ")");
        }
    }

    private Mono<JsonNode> androidGet(CallerContext ctx, String path, Map<String, String> extra) {
        return androidGet(GATEWAY, ctx, path, extra, Map.of());
    }

    private Mono<JsonNode> androidGet(
        CallerContext ctx, String path, Map<String, String> extra, Map<String, List<String>> extraHeaders
    ) {
        return androidGet(GATEWAY, ctx, path, extra, extraHeaders);
    }

    private Mono<JsonNode> androidGet(String baseUrl, CallerContext ctx, String path, Map<String, String> extra) {
        return androidGet(baseUrl, ctx, path, extra, Map.of());
    }

    private Mono<JsonNode> androidGet(
        String baseUrl, CallerContext ctx, String path, Map<String, String> extra, Map<String, List<String>> extraHeaders
    ) {
        Map<String, String> params = baseParams(ctx, extra);
        params.put("signature", KugouCrypto.signatureAndroidParams(params, "", false));
        String url = baseUrl + path + "?" + encodeParams(params);
        Map<String, List<String>> headers = new LinkedHashMap<>(baseHeaders(ctx));
        if (extraHeaders != null) headers.putAll(extraHeaders);
        return http.execute(SafeHttpClient.Request.get(url, headers, null)).map(resp -> parseJson(resp, ctx, path));
    }

    private Mono<JsonNode> webGet(String baseUrl, CallerContext ctx, String path, Map<String, String> extra) {
        String mid = ctx.deviceCredentials().getOrDefault("mid", "0");
        Map<String, String> params = new LinkedHashMap<>();
        params.put("dfid", ctx.deviceCredentials().getOrDefault("dfid", "-"));
        params.put("mid", mid);
        params.put("uuid", mid);
        params.put("clientver", "1000");
        params.put("clienttime", String.valueOf(clock.now().toEpochMilli()));
        if (extra != null) params.putAll(extra);
        params.put("signature", KugouCrypto.signatureWebParams(params, ""));
        String url = baseUrl + path + "?" + encodeParams(params);
        return http.execute(SafeHttpClient.Request.get(url, baseHeaders(ctx), null)).map(resp -> parseJson(resp, ctx, path));
    }

    private Mono<JsonNode> androidPost(CallerContext ctx, String path, Map<String, String> extra, Map<String, Object> body) {
        return androidPost(GATEWAY, ctx, path, extra, body, Map.of());
    }

    private Mono<JsonNode> androidPost(
        CallerContext ctx, String path, Map<String, String> extra, Map<String, Object> body,
        Map<String, List<String>> extraHeaders
    ) {
        return androidPost(GATEWAY, ctx, path, extra, body, extraHeaders);
    }

    private Mono<JsonNode> androidPost(
        String baseUrl, CallerContext ctx, String path, Map<String, String> extra,
        Map<String, Object> body, Map<String, List<String>> extraHeaders
    ) {
        final String bodyJson;
        try {
            bodyJson = MAPPER.writeValueAsString(body);
        } catch (Exception e) {
            return Mono.error(e);
        }
        Map<String, String> params = baseParams(ctx, extra);
        params.put("signature", KugouCrypto.signatureAndroidParams(params, bodyJson, false));
        String url = baseUrl + path + "?" + encodeParams(params);
        Map<String, List<String>> headers = new LinkedHashMap<>(baseHeaders(ctx));
        headers.put("Content-Type", List.of("application/json"));
        if (extraHeaders != null) headers.putAll(extraHeaders);
        return http.execute(SafeHttpClient.Request.post(url, headers, bodyJson.getBytes(StandardCharsets.UTF_8), null))
            .map(resp -> parseJson(resp, ctx, path));
    }

    private Map<String, String> baseParams(CallerContext ctx, Map<String, String> extra) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("appid", APP_ID);
        p.put("clientver", CLIENT_VER);
        p.put("clienttime", String.valueOf(clock.now().getEpochSecond()));
        p.put("mid", ctx.deviceCredentials().getOrDefault("mid", "0"));
        p.put("dfid", ctx.deviceCredentials().getOrDefault("dfid", "-"));
        if (ctx.identityKind() == IdentityKind.USER) {
            p.put("userid", ctx.credentials().getOrDefault("userid", "0"));
            p.put("token", ctx.credentials().getOrDefault("token", ""));
        }
        if (extra != null) p.putAll(extra);
        return p;
    }

    private static Map<String, List<String>> baseHeaders(CallerContext ctx) {
        return Map.of(
            "dfid", List.of(ctx.deviceCredentials().getOrDefault("dfid", "-")),
            "mid", List.of(ctx.deviceCredentials().getOrDefault("mid", "0")),
            "Accept", List.of("application/json")
        );
    }

    private static JsonNode parseJson(SafeHttpClient.Response resp, CallerContext ctx, String path) {
        if (resp.status() == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "KuGou rate limited", resp.retryAfter(), null);
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "KuGou HTTP " + resp.status(), resp.retryAfter(), null);
        }
        if (resp.status() == 401 && (PLAYBACK_PATH.equals(path) || CLOUD_URL_PATH.equals(path))) {
            var reason = ctx.identityKind() == IdentityKind.USER ? MusicErrorCode.REBIND_REQUIRED : MusicErrorCode.AUTH_REQUIRED;
            throw new MusicException(reason, "KuGou requires an active playback session");
        }
        boolean denied = resp.status() == 401 || resp.status() == 403;
        boolean accountRead = "/v3/get_my_info".equals(path) || CLOUD_LIST_PATH.equals(path);
        boolean boundRead = accountRead || CLOUD_TRACKS_PATH.equals(path) || EVERYDAY_HISTORY_PATH.equals(path);
        if (ctx.identityKind() == IdentityKind.USER && boundRead && resp.status() == 401) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "KuGou rejected the account session");
        }
        try {
            JsonNode root = MAPPER.readTree(resp.bodyUtf8());
            int err = businessCodeField(root, path).asInt(0);
            MusicErrorCode auth = ctx.identityKind() == IdentityKind.USER
                ? MusicErrorCode.REBIND_REQUIRED : MusicErrorCode.AUTH_REQUIRED;
            MusicErrorCode reason = switch (err) {
                case 152, 20017, 20018 -> auth;
                case 20028, 34139 -> MusicErrorCode.RATE_LIMITED;
                case 20010 -> MusicErrorCode.FORBIDDEN;
                case 20012 -> accountRead && ctx.identityKind() == IdentityKind.USER
                    ? MusicErrorCode.REBIND_REQUIRED : MusicErrorCode.FORBIDDEN;
                default -> null;
            };
            if (reason == null && CLOUD_URL_PATH.equals(path)) {
                reason = switch (err) {
                    case 82007, 82011 -> MusicErrorCode.NOT_FOUND;
                    case 82009 -> auth;
                    case 82004, 82005, 82008, 82010 -> MusicErrorCode.UPSTREAM_UNAVAILABLE;
                    case 82001, 82002, 82003, 82006 -> MusicErrorCode.PROTOCOL_ERROR;
                    default -> null;
                };
            }
            if (reason != null) {
                throw MusicException.upstreamRefused(reason, "KuGou rejected request (error_code=" + err + ")", err);
            }
            if (denied) throw new MusicException(MusicErrorCode.FORBIDDEN, "酷狗未允许访问该资源");
            if (resp.status() < 200 || resp.status() >= 300) {
                throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "KuGou HTTP " + resp.status());
            }
            if (!root.isObject()) throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou JSON");
            return root;
        } catch (MusicException me) {
            throw me;
        } catch (Exception e) {
            if (denied) throw new MusicException(MusicErrorCode.FORBIDDEN, "酷狗未允许访问该资源");
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou JSON", e);
        }
    }

    private static JsonNode requireReadData(JsonNode root, String resource) {
        return requireReadData(root, resource, false);
    }

    private static JsonNode requireReadData(JsonNode root, String resource, boolean collection) {
        JsonNode data = root.path("data");
        requireReadSuccess(root, resource, collection);
        if (!data.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou " + resource + " response");
        }
        return data;
    }

    private static void requireReadSuccess(JsonNode root, String resource) {
        requireReadSuccess(root, resource, false);
    }

    private static void requireReadSuccess(JsonNode root, String resource, boolean collection) {
        if (!responseFieldMatches(root, "status", 1)
            || !successfulBusinessCodes(root) || !successfulBusinessCodes(root.path("data"))) {
            JsonNode reported = businessCodeField(root);
            int code = reported.asInt(0);
            String message = "KuGou " + resource + " rejected (error_code=" + code + ")";
            boolean explicitCode = reported.isIntegralNumber() && reported.canConvertToInt()
                || reported.isTextual() && reported.textValue().matches("-?[0-9]+");
            throw collection && explicitCode ? MusicException.upstreamRefused(message, code)
                : new MusicException(MusicErrorCode.PROTOCOL_ERROR, message);
        }
    }

    private static void requireBoundReadSuccess(JsonNode root, String resource) {
        requireReadSuccess(root, resource);
        if (!responseFieldMatches(root.path("data"), "status", 1)) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "KuGou " + resource + " rejected in data");
        }
    }

    private static boolean successfulBusinessCodes(JsonNode node) {
        return responseFieldMatches(node, "error_code", 0) && responseFieldMatches(node, "errcode", 0);
    }

    private static int businessCode(JsonNode root) {
        return businessCodeField(root).asInt(0);
    }

    private static void requireSmsSuccess(JsonNode root, String path) {
        JsonNode data = root.path("data");
        if (root.has("status") && responseFieldMatches(root, "status", 1)
            && responseFieldMatches(data, "status", 1) && successfulBusinessCodes(root)
            && successfulBusinessCodes(data)) return;
        int code = businessCodeField(root, path).asInt(0);
        String suffix = " (" + code + ")";
        throw switch (code) {
            case 20020, 20021, 34182 -> MusicException.upstreamRefused(MusicErrorCode.AUTH_EXPIRED,
                "酷狗验证码错误或已过期" + suffix, code);
            case 20014, 20015, 30706, 30799 -> MusicException.upstreamRefused(MusicErrorCode.RATE_LIMITED,
                "酷狗短信操作过于频繁，请稍后再试" + suffix, code);
            case 34105, 34351, 34373 -> MusicException.upstreamRefused(MusicErrorCode.FORBIDDEN,
                "酷狗账号受限，暂时无法登录" + suffix, code);
            case 34175 -> MusicException.upstreamRefused(MusicErrorCode.INVALID_ARGUMENT,
                "手机号绑定了多个酷狗账号，请指定要登录的 userid" + suffix, code);
            default -> new MusicException(MusicErrorCode.PROTOCOL_ERROR, "酷狗未确认短信操作成功" + suffix);
        };
    }

    private static JsonNode businessCodeField(JsonNode root) {
        return businessCodeField(root, "");
    }

    private static JsonNode businessCodeField(JsonNode root, String path) {
        JsonNode selected = MissingNode.getInstance();
        int priority = 0;
        for (JsonNode node : List.of(root, root.path("data"))) {
            for (String field : List.of("error_code", "errcode")) {
                JsonNode code = node.path(field);
                Integer value = integerField(code);
                if (value == null || value == 0) continue;
                int rank = businessPriority(value, path);
                if (rank > priority) {
                    selected = code;
                    priority = rank;
                }
            }
        }
        return selected;
    }

    // Global session and risk signals take precedence over endpoint-specific refusals.
    private static int businessPriority(int code, String path) {
        if (code == 152 || code == 20017 || code == 20018) return 6;
        if (CLOUD_URL_PATH.equals(path) && code == 82009) return 5;
        if (code == 20028 || code == 34139) return 4;
        if (CLOUD_URL_PATH.equals(path) && code >= 82001 && code <= 82011) return 3;
        if (PLAYBACK_PATH.equals(path) && (code == 20030 || code >= 31205 && code <= 31207)) return 3;
        if (SMS_SEND_PATH.equals(path) || SMS_LOGIN_PATH.equals(path)) {
            switch (code) {
                case 34175, 20014, 20015, 30706, 30799, 34105, 34351, 34373, 20020, 20021, 34182 -> {
                    return 3;
                }
            }
        }
        return code == 20010 || code == 20012 ? 2 : 1;
    }

    private static boolean responseFieldMatches(JsonNode root, String field, int expected) {
        return !root.has(field) || Integer.valueOf(expected).equals(integerField(root.path(field)));
    }

    private static String trackHash(JsonNode song) {
        return firstNonBlank(song.path("FileHash").asText(""), song.path("hash").asText(""),
            song.path("fileHash").asText(""), song.path("Hash").asText(""), song.path("hash_128").asText(""),
            song.path("audio_hash").asText(""), song.path("audio_info").path("hash_128").asText(""),
            song.path("audio_info").path("hash").asText(""));
    }

    private static boolean isPlayableHash(String hash) {
        return hash != null && TRACK_HASH.matcher(hash.toLowerCase(Locale.ROOT)).matches();
    }

    private static String trackRefHash(String hash) {
        // The playlist and search APIs use uppercase hashes. Youth cards also return lowercase hex.
        return TRACK_HASH.matcher(hash).matches() ? hash.toUpperCase(Locale.ROOT) : hash;
    }

    private static String trackMixSongId(JsonNode song) {
        return firstNonBlank(song.path("MixSongID").asText(""), song.path("mixsongid").asText(""),
            song.path("mixSongId").asText(""), song.path("album_audio_id").asText(""),
            song.path("base").path("album_audio_id").asText(""));
    }

    private static String trackAlbumAudioId(JsonNode song) {
        JsonNode base = song.path("base");
        return albumIdOrZero(song.path("album_audio_id").asText(""), song.path("AlbumAudioID").asText(""),
            song.path("albumAudioId").asText(""), base.path("album_audio_id").asText(""), base.path("albumAudioId").asText(""),
            trackMixSongId(song), base.path("MixSongID").asText(""), base.path("mixsongid").asText(""),
            base.path("mixSongId").asText(""));
    }

    private static long trackDurationMs(JsonNode song) {
        JsonNode audio = song.path("audio_info");
        long duration = song.path("Duration").asLong(song.path("duration").asLong(song.path("timelen")
            .asLong(song.path("timeLength").asLong(audio.path("duration").asLong(0L)))));
        if (duration > 0) return duration < 10_000 ? duration * 1000 : duration;
        return audio.path("duration_128").asLong(song.path("timelength_128")
            .asLong(audio.path("timelength_128").asLong(audio.path("timelength")
                .asLong(song.path("timelength").asLong(song.path("time_length").asLong(0L))))));
    }

    private static String albumIdOrZero(String... candidates) {
        for (String id : candidates) {
            if (ALBUM_ID.matcher(id).matches()) return id;
        }
        return "0";
    }

    private Track mapPlayableTrack(CallerContext ctx, JsonNode row) {
        return row.path("shield").asInt() == 1 || !isPlayableHash(trackHash(row)) ? null : mapTrack(ctx, row);
    }

    private Track mapTrack(CallerContext ctx, JsonNode s) {
        String hash = trackHash(s);
        String mixSongId = trackMixSongId(s);
        String emix = s.path("EMixSongID").asText("");
        JsonNode base = s.path("base");
        JsonNode albumInfo = s.path("album_info");
        JsonNode audioInfo = s.path("audio_info");
        String rawSongName = firstNonBlank(s.path("SongName").asText(""), s.path("songname").asText(""),
            s.path("songName").asText(""), s.path("ori_audio_name").asText(""), s.path("OriSongName").asText(""));
        String rawName = s.path("name").asText("");
        String rawFilename = firstNonBlank(s.path("filename").asText(""), s.path("FileName").asText(""),
            s.path("audio_name").asText(""), audioInfo.path("ori_audio_name").asText(""),
            audioInfo.path("audio_name").asText(""), base.path("audio_name").asText(""));
        String title = firstNonBlank(rawSongName, rawName, rawFilename);
        List<ArtistSummary> artists = mapArtists(s);
        if (rawSongName.isBlank() && !artists.isEmpty()) {
            String prefix = artists.stream().map(ArtistSummary::name).collect(Collectors.joining(", ")) + " - ";
            if (title.startsWith(prefix)) title = title.substring(prefix.length()).trim();
        }
        if (artists.isEmpty()) {
            String singer = firstNonBlank(s.path("SingerName").asText(""), s.path("author_name").asText(""),
                base.path("author_name").asText(""));
            if (rawSongName.isBlank() && title.contains(" - ")) {
                int dash = title.indexOf(" - ");
                String left = title.substring(0, dash).trim();
                String right = title.substring(dash + 3).trim();
                if (!left.isEmpty() && !right.isEmpty() && (singer.isEmpty() || left.equalsIgnoreCase(singer))) {
                    singer = left;
                    title = right;
                }
            }
            if (!singer.isEmpty()) {
                String artistId = albumIdOrZero(s.path("author_id").asText(""), base.path("author_id").asText(""),
                    s.path("AuthorId").asText(""), s.path("SingerId").asText(""));
                ResourceRef artistRef = "0".equals(artistId) ? null : new ResourceRef(ID, null, ResourceKind.ARTIST, artistId);
                artists = List.of(new ArtistSummary(artistRef, singer, null, null));
            }
        }
        String albumCover = firstNonBlank(albumInfo.path("sizable_cover").asText(""),
            audioInfo.path("trans_param").path("union_cover").asText(""));
        String cover = fixCover(firstNonBlank(
            s.path("Image").asText(""),
            s.path("sizable_cover").asText(""),
            s.path("cover").asText(""),
            albumInfo.path("sizable_cover").asText(""),
            s.path("trans_param").path("union_cover").asText(""), albumCover,
            collectionCover(s)));
        int priv = s.path("Privilege").asInt(s.path("privilege").asInt(
            audioInfo.path("privilege_128").asInt(audioInfo.path("privilege").asInt(0))));
        AvailabilityHint hint = priv >= 10
            || hasPurchaseRestriction(s.path("FailProcess")) || hasPurchaseRestriction(s.path("fail_process"))
            || hasPurchaseRestriction(audioInfo.path("fail_process"))
            ? AvailabilityHint.VIP_OR_PAID : AvailabilityHint.UNKNOWN;
        Map<String, String> opaque = new LinkedHashMap<>();
        opaque.put("hash", hash);
        if (!mixSongId.isEmpty()) opaque.put("mixSongId", mixSongId);
        if (!emix.isEmpty()) opaque.put("emixsongid", emix);
        long durationMs = trackDurationMs(s);
        var playbackIds = new PlaybackAlbumIds(
            albumIdOrZero(s.path("AlbumID").asText(""), s.path("album_id").asText(""),
                s.path("albumId").asText(""), s.path("albumid").asText(""),
                albumInfo.path("album_id").asText(""), base.path("album_id").asText("")),
            trackAlbumAudioId(s),
            albumIdOrZero(s.path("MixSongID").asText(""), s.path("mixsongid").asText(""), s.path("mixSongId").asText("")),
            durationMs);
        if (!"0".equals(playbackIds.albumId())) opaque.put("albumId", playbackIds.albumId());
        if (!"0".equals(playbackIds.albumAudioId())) opaque.put("albumAudioId", playbackIds.albumAudioId());
        rememberPlaybackCatalog(ctx, hash, playbackIds);
        String albumName = firstNonBlank(s.path("AlbumName").asText(""), s.path("album_name").asText(""),
            s.path("albumname").asText(""), albumInfo.path("album_name").asText(""), base.path("album_name").asText(""));
        String nestedAlbumId = albumIdOrZero(albumInfo.path("album_id").asText(""));
        if (!"0".equals(nestedAlbumId) && nestedAlbumId.equals(playbackIds.albumId())
            && matchesCatalogHash(s, hash)) {
            opaque.put("albumCatalogVerified", "true");
        }
        String fixedAlbumCover = fixCover(firstNonBlank(albumCover, cover));
        AlbumSummary album = albumName.isBlank() || "0".equals(playbackIds.albumId()) ? null : new AlbumSummary(
            new ResourceRef(ID, null, ResourceKind.ALBUM, playbackIds.albumId()), albumName,
            fixedAlbumCover, coverProxyRefForUrl(fixedAlbumCover), null);
        String suffix = firstNonBlank(s.path("Suffix").asText(""), s.path("suffix").asText(""),
            s.path("trans_param").path("songname_suffix").asText(""), audioInfo.path("trans_param").path("songname_suffix").asText(""));
        String originalName = firstNonBlank(s.path("OriSongName").asText(""), s.path("ori_song_name").asText(""),
            base.path("OriSongName").asText(""), !suffix.isEmpty() && title.endsWith(suffix)
                ? title.substring(0, title.length() - suffix.length()) : "");
        List<String> aliases = originalName.isBlank() || originalName.equals(title) ? List.of() : List.of(originalName);
        long listenCount = s.path("listen_count").asLong(-1);
        TrackMetadata metadata = new TrackMetadata(aliases, List.of(), null, listenCount < 0 ? null : listenCount, null);
        return new Track(
            new ResourceRef(ID, null, ResourceKind.TRACK, hash.isEmpty() ? mixSongId : trackRefHash(hash)),
            title,
            artists,
            album,
            durationMs,
            cover,
            coverProxyRefForUrl(cover),
            false,
            hint,
            opaque,
            metadata);
    }

    private static List<ArtistSummary> mapArtists(JsonNode raw) {
        JsonNode authors = arrayIn(raw, "singerinfo", "authors", "singers", "Singers", "Authors");
        List<ArtistSummary> artists = new ArrayList<>();
        for (JsonNode author : authors) {
            JsonNode fields = author.path("base").isObject() ? author.path("base") : author;
            String name = firstNonBlank(fields.path("name").asText(""), fields.path("author_name").asText(""),
                fields.path("singername").asText(""), fields.path("Name").asText(""),
                fields.path("AuthorName").asText(""), fields.path("SingerName").asText(""));
            if (name.isBlank()) continue;
            String artistId = albumIdOrZero(fields.path("id").asText(""), fields.path("author_id").asText(""),
                fields.path("singerid").asText(""), fields.path("Id").asText(""),
                fields.path("AuthorId").asText(""), fields.path("SingerId").asText(""));
            ResourceRef artistRef = "0".equals(artistId) ? null : new ResourceRef(ID, null, ResourceKind.ARTIST, artistId);
            String avatar = collectionCover(fields);
            artists.add(new ArtistSummary(artistRef, name, avatar, coverProxyRefForUrl(avatar)));
        }
        return artists;
    }

    private static String albumIdFrom(JsonNode row) {
        return firstNonBlank(row.path("album_id").asText(""), row.path("AlbumID").asText(""),
            row.path("albumId").asText(""), row.path("albumid").asText(""));
    }

    private static AlbumSummary mapAlbum(JsonNode row, String id) {
        if (positiveId(id) == 0) return null;
        String title = firstNonBlank(row.path("album_name").asText(""), row.path("AlbumName").asText(""),
            row.path("albumname").asText(""), row.path("name").asText(""), row.path("listname").asText(""));
        String cover = collectionCover(row);
        return new AlbumSummary(new ResourceRef(ID, null, ResourceKind.ALBUM, id), title, cover, coverProxyRefForUrl(cover),
            timestamp(row, "publish_date", "publish_time", "release_date", "year"), collectionMetadata(row));
    }

    private static CollectionMetadata collectionMetadata(JsonNode row) {
        Integer tracks = nonnegativeCount(row.path("song_count"), row.path("track_count"), row.path("count"),
            row.path("m_count"), row.path("music_num"), row.path("songcount"), row.path("AudioCount"));
        Integer albums = nonnegativeCount(row.path("album_count"), row.path("albumCount"), row.path("AlbumCount"));
        String publisher = firstNonBlank(row.path("publish_company").asText(""), row.path("publisher").asText(""),
            row.path("company").asText(""));
        List<String> aliases = arrayIn(row, "aliases", "alias").valueStream().map(JsonNode::asText)
            .filter(alias -> !alias.isBlank()).toList();
        long playCount = row.path("play_count").asLong(row.path("total_play_count").asLong(-1));
        return new CollectionMetadata(tracks, albums, aliases, publisher.isBlank() ? null : publisher,
            playCount < 0 ? null : playCount, timestamp(row, "update_time"), timestamp(row, "track_update_time"),
            row.hasNonNull("is_liked") ? row.path("is_liked").asInt(0) == 1 : null, null);
    }

    private static Long timestamp(JsonNode row, String... fields) {
        for (String field : fields) {
            String raw = row.path(field).asText("").trim();
            if (raw.isEmpty() || "0".equals(raw)) continue;
            long number = positiveId(raw);
            if (number >= 1_000_000_000L) return number < 100_000_000_000L ? number * 1000 : number;
            try {
                String date = raw.matches("[0-9]{4}") ? raw + "-01-01" : raw;
                return LocalDate.parse(date.substring(0, Math.min(date.length(), 10)))
                    .atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
            } catch (DateTimeParseException ignored) {
                // Try another provider field if present.
            }
        }
        return null;
    }

    private static Integer nonnegativeCount(JsonNode... fields) {
        for (JsonNode field : fields) {
            int count = field.asInt(-1);
            if (count >= 0) return count;
        }
        return null;
    }

    private void rememberPlaybackCatalog(CallerContext ctx, String hash, PlaybackAlbumIds playbackIds) {
        if (playbackIds.present() && !hash.isBlank()) {
            playbackCatalog.put(new PlaybackCatalogKey(ctx.identityKind(), ctx.bindingId(), hash.toLowerCase(Locale.ROOT)),
                playbackIds);
        }
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        if (ref != null && ref.kind() == ResourceKind.MEDIA && ref.itemId().startsWith(CLOUD_TRACK_PREFIX)) {
            return resolveCloudAudio(ctx, ref.itemId(), false)
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "KuGou cloud audio unavailable")))
                .map(audio -> {
                    Map<String, List<String>> headers = new LinkedHashMap<>();
                    if (rangeHeader != null && !rangeHeader.isBlank()) headers.put("Range", List.of(rangeHeader));
                    if (ifRangeHeader != null && !ifRangeHeader.isBlank()) headers.put("If-Range", List.of(ifRangeHeader));
                    return new UpstreamMediaRequest("GET", audio.url(), headers, false, MAX_CLOUD_AUDIO_BYTES,
                        () -> invalidateCloudAudio(new CloudAudioKey(ctx.upstreamFingerprint(), ref.itemId()), audio));
                });
        }
        if (ref == null || ref.kind() != ResourceKind.COVER) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Unsupported KuGou media resource"));
        }
        return Mono.fromSupplier(() -> new UpstreamMediaRequest(
            "GET",
            CoverMediaVariants.read(ID, ref).target(sizeVariant),
            Map.of("Referer", List.of("https://www.kugou.com/")),
            true,
            MAX_COVER_BYTES));
    }

    private static ResourceRef coverProxyRefForUrl(String rawUrl) {
        return CoverMediaVariants.refForUrl(ID, fixCover(rawUrl));
    }

    private static String fixCover(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String sized = raw.trim().replace("{size}", "480");
        if (sized.matches("(?i)[0-9]{8,}\\.(jpg|jpeg|png|webp)")) {
            return "https://c1.kgimg.com/stdmusic/480/" + sized.substring(0, 8) + "/" + sized;
        }
        if (sized.startsWith("//")) return "https:" + sized;
        return sized.startsWith("http://") ? "https://" + sized.substring("http://".length()) : sized;
    }

    private static String collectionCover(JsonNode row) {
        return fixCover(firstNonBlank(row.path("sizable_cover").asText(""), row.path("sizable_avatar").asText(""),
            row.path("cover").asText(""), row.path("pic").asText(""), row.path("img").asText(""),
            row.path("avatar").asText("")));
    }

    private static String description(JsonNode row) {
        return firstNonBlank(row.path("intro").asText(""), row.path("description").asText(""),
            row.path("brief_desc").asText(""), row.path("brief_description").asText(""), row.path("desc").asText(""));
    }

    private static String playlistName(JsonNode row) {
        return firstNonBlank(row.path("name").asText(""), row.path("listname").asText(""),
            row.path("specialname").asText(""));
    }

    private static JsonNode arrayIn(JsonNode data, String... fields) {
        if (data.isArray()) return data;
        for (String field : fields) {
            JsonNode child = data.path(field);
            if (child.isArray()) return child;
        }
        return MAPPER.missingNode();
    }

    private static String encodeParams(Map<String, String> params) {
        return params.entrySet().stream()
            .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
            .collect(Collectors.joining("&"));
    }

    @Override
    public java.util.Optional<ParsedLink> parseShareLink(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return java.util.Optional.empty();
        var gcid = java.util.regex.Pattern.compile(
            "kugou\\.com/[^\\s]*?(?:global_collection_id=|special/single/)([A-Za-z0-9_\\-]{4,64})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(rawInput);
        if (gcid.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.PLAYLIST, gcid.group(1).replace(".html", "")));
        }
        var mix = java.util.regex.Pattern.compile(
            "kugou\\.com/[^\\s]*?mixsong/([A-Za-z0-9]{4,32})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(rawInput);
        if (mix.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.TRACK, mix.group(1)));
        }
        var hash = java.util.regex.Pattern.compile(
            "kugou\\.com/[^\\s]*?[?&]hash=([A-Fa-f0-9]{32})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(rawInput);
        if (hash.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.TRACK, hash.group(1).toUpperCase(java.util.Locale.ROOT)));
        }
        var album = java.util.regex.Pattern.compile(
            "kugou\\.com/[^\\s]*?album/(?:info/)?([A-Za-z0-9]{4,32})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(rawInput);
        if (album.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.ALBUM, album.group(1)));
        }
        return java.util.Optional.empty();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
