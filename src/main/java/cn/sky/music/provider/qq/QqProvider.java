package cn.sky.music.provider.qq;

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
import cn.sky.music.spi.model.AuthModels.RefreshResult;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.LikelyCause;
import cn.sky.music.spi.model.MediaModels.PlayFailure;
import cn.sky.music.spi.model.MediaModels.PlayFailureReason;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.TrialWindow;
import cn.sky.music.spi.model.MediaModels.UpstreamMediaRequest;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.CloudCollection;
import cn.sky.music.spi.model.MusicModels.CollectionMetadata;
import cn.sky.music.spi.model.MusicModels.DailyDislikeResult;
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
import cn.sky.music.spi.model.MusicModels.ExploreItemsPage;
import cn.sky.music.spi.model.MusicModels.ExplorePage;
import cn.sky.music.spi.model.MusicModels.FmCategory;
import cn.sky.music.spi.model.MusicModels.FmMode;
import cn.sky.music.spi.model.MusicModels.FmScene;
import cn.sky.music.spi.model.MusicModels.HistoryEntry;
import cn.sky.music.spi.model.MusicModels.LikedTracks;
import cn.sky.music.spi.model.MusicModels.ListeningRankCollection;
import cn.sky.music.spi.model.MusicModels.ListeningRankRange;
import cn.sky.music.spi.model.MusicModels.LyricSearchAlias;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PersonalFmCatalog;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistKind;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceChanges;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferences;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferencesSaveResult;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.TrackMetadata;
import cn.sky.music.spi.model.MusicModels.TrackReplacement;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * QQ 音乐产品级音源实现（MIT，仅依赖 {@code cn.sky.music.spi}，参考 {@code qq-music-api@v3.3.9}）。
 * <ul>
 *   <li>主要使用 musicu RPC，已收藏专辑通过 QQ 的账户收藏 CGI 读取；</li>
 *   <li>{@code mobile -> qq} 通道别名归一化；区分非等价通道：{@code wechat}（HTTP）、{@code ptlogin}（HTTP 手机 QQ）、
 *       {@code qq}（MQTT-over-WS 含二次验证）与 {@code qqmusic}（MQTT-over-WS QQ 音乐 App 扫码）；</li>
 *   <li>保留 {@code opaqueIds(songmid, songid, mediaMid)}；试听起点未知时严格填 {@code null}（绝不伪造 {@code 0}）；</li>
 *   <li>已知默认 HTTP 流域名按配置升级或标记待实测验证。</li>
 * </ul>
 */
@Component
public class QqProvider implements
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

    public static final String ID = "qq";
    private static final String MUSICU_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final String ALBUM_INFO_URL = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_album_info_cp.fcg";
    private static final String PUBLIC_PLAYLIST_URL = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg";
    private static final String FAVORITE_ASSET_URL = "https://c.y.qq.com/fav/fcgi-bin/fcg_get_profile_order_asset.fcg";
    private static final int LIBRARY_PAGE_SIZE = 100;
    private static final int LIBRARY_PLAYLIST_LIMIT = 10_000;
    private static final int LIKED_TRACK_LIMIT = 10_000;
    private static final int LIKED_DIRECTORY = 201;
    private static final String LIKED_PLAYLIST_REF = "liked";
    private static final String PLAYLIST_DISS_MODULE = "music.srfDissInfo.aiDissInfo";
    private static final String PLAYLIST_DISS_METHOD = "uniform_get_Dissinfo";
    private static final String PLAYLIST_FAVORITE_READ = "music.musicasset.PlaylistFavRead";
    private static final String PLAYLIST_BASE_WRITE = "music.musicasset.PlaylistBaseWrite";
    private static final String PLAYLIST_TRACK_WRITE = "music.musicasset.PlaylistDetailWrite";
    private static final String LIBRARY_RPC_KEY = "req_0";
    private static final int CLOUD_UPSTREAM_PAGE_SIZE = 2000;
    private static final int CLOUD_MAX_PAGES = 10;
    private static final String GUESS_STATION = "guess-you-like";
    private static final int RADIO_MAX_PAGE = 100;
    private static final int FM_BINDING_LIMIT = 1024;
    private static final PersonalFmCatalog DEFAULT_FM_CATALOG =
        new PersonalFmCatalog(List.of(new FmMode("DEFAULT", "默认", false)), List.of(), List.of());
    private static final int SONG_NUMBER_CACHE_SIZE = 4096;
    private static final int SONG_DETAILS_PER_REQUEST = 25;
    private static final int MAX_GUEST_TRACK_SEARCH_PAGE_SIZE = 20;
    private static final int MAX_GUEST_TRACK_SEARCH_QUERY_LENGTH = 60;
    // Folia 匿名直连搜歌和查歌词使用的精简版客户端身份。
    private static final Map<String, Object> LITE_MUSICU_COMM = Map.of(
        "ct", 11,
        "cv", "1003006",
        "v", "1003006",
        "os_ver", "15",
        "phonetype", "24122RKC7C",
        "rom", "Redmi/miro/miro:15/AE3A.240806.005/OS2.0.102.0.VOMCNXM:user/release-keys",
        "tmeAppID", "qqmusiclight",
        "nettype", "NETWORK_WIFI",
        "udid", "0",
        "uid", "0");
    private static final Map<String, Object> LITE_CATALOG_COMM = Map.of(
        "ct", 11, "cv", "1003006", "v", "1003006", "tmeAppID", "qqmusiclight",
        "nettype", "NETWORK_WIFI", "udid", "0", "uid", "0");
    private static final Map<String, List<String>> LITE_CATALOG_HEADERS = Map.of(
        "Cookie", List.of("tmeLoginType=-1"), "User-Agent", List.of("okhttp/3.14.9"));
    private static final String DEFAULT_STREAM_HOST = "https://ws.stream.qqmusic.qq.com/";
    private static final String LYRIC_MODULE = "music.musichallSong.PlayLyricInfo";
    private static final String LYRIC_METHOD = "GetPlayLyricInfo";
    private static final Pattern SONG_NUMBER = Pattern.compile("[1-9][0-9]{0,9}");
    private static final Pattern TRACK_ID = Pattern.compile("[A-Za-z0-9]{1,64}");
    private static final String SONG_DETAIL_MODULE = "music.pf_song_detail_svr";
    private static final String SONG_DETAIL_METHOD = "get_song_detail_yqq";
    private static final Pattern QRC_XML_CONTENT = Pattern.compile("\\bLyricContent=\"(.*?)\"\\s*/?>", Pattern.DOTALL);
    private static final Pattern QRC_LINE = Pattern.compile("(?m)^\\[(\\d{1,10}),\\d{1,10}\\]([^\\r\\n]*)");
    private static final Pattern QRC_WORD_TIME = Pattern.compile("\\(\\d+,\\d+(?:,\\d+)?\\)");
    private static final Pattern LRC_TIME = Pattern.compile("(?m)^\\s*\\[\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?\\]");
    private static final Pattern LYRIC_HEX = Pattern.compile("[0-9A-Fa-f]+");
    private static final Pattern LYRIC_BASE64 = Pattern.compile("[A-Za-z0-9+/]+={0,2}");
    private static final List<String> LYRIC_ROLES = List.of("main", "translation", "romanization");
    private static final String PLAYBACK_RPC_KEY = "req_0";
    private static final String BOUND_VKEY_MODULE = "music.vkey.GetVkey";
    private static final String ANONYMOUS_PLAYBACK_GUID = "1429839143";
    private static final int FULL_VKEY_REFUSED = 104003;
    private static final Pattern PLAYBACK_MEDIA_MID = Pattern.compile("[A-Za-z0-9]{14}");
    private static final Pattern PLAYBACK_FILENAME = Pattern.compile("([A-Z0-9]{4})[A-Za-z0-9]{1,64}\\.([a-z0-9]{2,4})");
    private static final String COVER_TEMPLATE = CoverMediaVariants.QQ_ALBUM_TEMPLATE;
    private static final String SINGER_COVER_TEMPLATE = "https://y.gtimg.cn/music/photo_new/T001R300x300M000%s.jpg";
    private static final String TOPLIST_MODULE = "musicToplist.ToplistInfoServer";
    private static final String TOPLIST_REF_PREFIX = "toplist-";
    private static final Pattern TOPLIST_PERIOD = Pattern.compile("[0-9_-]{1,20}");
    private static final Pattern TOPLIST_REF = Pattern.compile(
        TOPLIST_REF_PREFIX + "([1-9][0-9]{0,17})(?:-(" + TOPLIST_PERIOD.pattern() + "))?");
    private static final Pattern DESCRIPTION_BR = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern DESCRIPTION_ENTITY = Pattern.compile(
        "&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|nbsp|quot|apos|lt|gt|amp);");
    private static final Pattern DESCRIPTION_MULTI_BLANK = Pattern.compile("\\n(?:[ \\t]*\\n)+");
    private static final int MAX_TOPLIST_PAGE_SIZE = 100;
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final Pattern VALID_ALBUM_MID = Pattern.compile("^[A-Za-z0-9]{1,32}$");
    private static final String WECHAT_APP_ID = "wx48db31d50e334801";
    private static final String WECHAT_CONNECT_URL = "https://open.weixin.qq.com/connect/qrconnect";
    private static final String WECHAT_QR_IMG_PREFIX = "https://open.weixin.qq.com/connect/qrcode/";
    private static final String WECHAT_POLL_URL = "https://lp.open.weixin.qq.com/connect/l/qrconnect";
    private static final String WECHAT_REDIRECT_URI = "https://y.qq.com/portal/wx_redirect.html?login_type=2&surl=https://y.qq.com/";
    private static final String WECHAT_STYLE_HREF = "https://y.qq.com/mediastyle/music_v17/src/css/popup_wechat.css#wechat_redirect";
    private static final Pattern WECHAT_UUID_RE = Pattern.compile("uuid=(.+?)\"");
    private static final Pattern WECHAT_STATUS_RE = Pattern.compile("window\\.wx_errcode=(\\d+);window\\.wx_code='([^']*)'");

    private static final String PTLOGIN_HOST = "https://xui.ptlogin2.qq.com";
    private static final String PTLOGIN_APP_ID = "716027609";
    private static final String CONNECT_CLIENT_ID = "100497308";
    private static final String LOGIN_JUMP_URL = "https://graph.qq.com/oauth2.0/login_jump";
    private static final String AUTHORIZE_URL = "https://graph.qq.com/oauth2.0/authorize";
    private static final String PT_REDIRECT_URL = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=" + URLEncoder.encode("https://y.qq.com/", StandardCharsets.UTF_8);
    private static final Pattern PT_COOKIE_VAL = Pattern.compile("^[\\x21\\x23-\\x2b\\x2d-\\x3a\\x3c-\\x5b\\x5d-\\x7e]{1,512}$");
    private static final Pattern PTUI_OUTER = Pattern.compile("^\\s*ptuiCB\\((.*)\\);?\\s*$", Pattern.DOTALL);
    private static final Pattern PTUI_ARG = Pattern.compile("^'((?:[^'\\\\\\r\\n]|\\\\(?:['\\\\nrt]|x[0-9a-fA-F]{2}|u[0-9a-fA-F]{4}))*)'\\s*");
    private static final int ANDROID_CT = 11;
    private static final int ANDROID_CV = 14090008;
    private static final String USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private static final Duration QR_TTL = Duration.ofSeconds(120);

    private static ProviderDescriptor describe(boolean mqttAvailable) {
        List<AuthFlowDescriptor> flows = new ArrayList<>();
        // 公告首项是默认通道。有 MQTT 时优先给 Folia 的聚合扫码，保留可手选的 HTTP 通道。
        if (mqttAvailable) {
            flows.add(new AuthFlowDescriptor("qqmusic", AuthFlowKind.QR, "QQ 音乐 App 扫码（MQTT 5.0）", false, false, List.of()));
            flows.add(new AuthFlowDescriptor("qq", AuthFlowKind.QR, "手机 QQ 扫码（MQTT 5.0，支持二次验证）", false, false, List.of()));
        }
        flows.add(new AuthFlowDescriptor("wechat", AuthFlowKind.QR, "微信扫码（纯 HTTP 无状态）", true, false, List.of()));
        flows.add(new AuthFlowDescriptor("ptlogin", AuthFlowKind.QR, "手机 QQ 网页扫码（纯 HTTP 无状态）", true, false, List.of()));
        return new ProviderDescriptor(
            ID, "QQ 音乐", new Badge("Q", "#16A34A"), 40, ProviderDescriptor.SURFACE_AUDIO,
            AccessModel.PUBLIC_GUEST_AND_ACCOUNT, ServerModel.FIXED_UPSTREAM,
            Set.of(CapabilityFamily.CATALOG, CapabilityFamily.SEARCH, CapabilityFamily.EXPLORE,
                CapabilityFamily.PLAYBACK, CapabilityFamily.LYRICS, CapabilityFamily.AUTH, CapabilityFamily.LIBRARY_READ,
                CapabilityFamily.LIBRARY_WRITE, CapabilityFamily.MEDIA_PROXY),
            flows, Set.of("lrc", "qrc"), true, List.of());
    }

    private final SafeHttpClient http;
    private final MusicClock clock;
    private final ProviderDescriptor descriptor;
    private final QqMqttSessionManager mqttSessions;
    private final QqMqttClient mqttClient;
    private final QqAccountWrites accountWrites = new QqAccountWrites();
    private final QqRecommendationPreferences preferences;
    private final QqExplore explore;
    // Only public catalog IDs are kept here. Library credentials and reads are always binding-scoped.
    private final Map<String, Integer> songNumbers = new LinkedHashMap<>(128, 0.75f, true);
    private final Map<FmBinding, FmPage> fmPages = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, ReservedQr> reservedQrs = new LinkedHashMap<>();

    @Autowired
    public QqProvider(SafeHttpClient http, MusicClock clock) {
        this(http, clock, QqMqttClient.jdkTransport(http));
    }

    /** 测试专用构造函数，可注入内存级 MQTT-over-WS 传输桩（{@code null} 表示仅本地注册状态机）。 */
    public QqProvider(SafeHttpClient http, MusicClock clock, QqMqttClient.MqttTransport mqttTransport) {
        this.http = http;
        this.clock = clock;
        this.mqttSessions = new QqMqttSessionManager(clock);
        this.mqttClient = mqttTransport == null ? null : new QqMqttClient(mqttTransport, clock);
        this.descriptor = describe(mqttClient != null);
        this.preferences = new QqRecommendationPreferences(http, this, accountWrites);
        this.explore = new QqExplore(this, clock);
    }

    @PreDestroy
    void shutdown() {
        synchronized (reservedQrs) {
            reservedQrs.clear();
        }
        mqttSessions.closeAll();
        if (mqttClient != null) {
            mqttClient.shutdown();
        }
    }

    public QqMqttSessionManager mqttSessions() {
        return mqttSessions;
    }

    /** 归一化历史别名 {@code mobile -> qq}。 */
    public static String normalizeChannel(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "QQ auth flowId is required");
        }
        String c = raw.trim().toLowerCase(Locale.ROOT);
        return "mobile".equals(c) ? "qq" : c;
    }

    @Override
    public ProviderDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public Set<Operation> operations() {
        return Set.of(
            Operation.TRACK_DETAILS, Operation.ALBUM_TRACKS, Operation.ARTIST_TRACKS, Operation.ARTIST_ALBUMS,
            Operation.SEARCH_ALBUMS, Operation.SEARCH_ARTISTS, Operation.SEARCH_PLAYLISTS,
            Operation.EXPLORE_CHARTS, Operation.EXPLORE_CATEGORY_PLAYLISTS,
            Operation.EXPLORE_FEED, Operation.EXPLORE_SECTION_ITEMS,
            Operation.USER_PLAYLIST_PAGE, Operation.LIKED_TRACK_IDS, Operation.LIKED_TRACK_COUNT, Operation.TRACK_LIKE_STATUS,
            Operation.SAVED_ALBUMS, Operation.PLAYLIST_SUBSCRIPTION_STATUS, Operation.ALBUM_SUBSCRIPTION_STATUS,
            Operation.RECENT_TRACKS, Operation.CLOUD_COLLECTION, Operation.CLOUD_TRACKS,
            Operation.LISTENING_RANK_COLLECTIONS, Operation.LISTENING_RANK_TRACKS,
            Operation.PLAYLIST_CREATE, Operation.PLAYLIST_DELETE, Operation.PLAYLIST_ADD_TRACKS,
            Operation.PLAYLIST_REMOVE_TRACKS, Operation.PLAYLIST_SUBSCRIBE, Operation.ALBUM_SUBSCRIBE,
            Operation.DAILY_TRACKS, Operation.RECOMMENDED_COLLECTIONS, Operation.HISTORY_ENTRIES, Operation.HISTORY_TRACKS,
            Operation.PERSONAL_FM, Operation.PERSONAL_FM_STATION_MODES, Operation.PERSONAL_FM_CATALOG, Operation.DAILY_DISLIKE,
            Operation.RECOMMENDATION_PREFERENCES, Operation.RECOMMENDATION_PREFERENCES_SAVE,
            Operation.TRACK_REPLACEMENT, Operation.TRACK_CATALOG_REFS, Operation.LYRIC_SEARCH_ALIAS);
    }

    @Override
    public List<String> recommendationPreferenceEntries() {
        return QqRecommendationPreferences.ENTRIES;
    }

    @Override
    public Mono<RecommendationPreferences> getRecommendationPreferences(CallerContext ctx) {
        return preferences.get(ctx);
    }

    @Override
    public Mono<RecommendationPreferencesSaveResult> saveRecommendationPreferences(
        CallerContext ctx, RecommendationPreferenceChanges changes
    ) {
        return preferences.save(ctx, changes);
    }

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        // Folia keeps the single-song endpoint for a MID and sends numeric aliases through batch detail.
        Mono<List<Track>> details = trackIds.size() == 1 && songNumber(trackIds.getFirst()) == 0
            ? Mono.defer(() -> readTrackDetails(ctx, trackIds, true)) : getTrackDetails(ctx, trackIds);
        return details.map(items -> items.stream().filter(java.util.Objects::nonNull).toList());
    }

    @Override
    public int trackDetailsPerRequest() {
        return SONG_DETAILS_PER_REQUEST;
    }

    @Override
    public Mono<List<Track>> getTrackDetails(CallerContext ctx, List<String> trackIds) {
        return Flux.fromIterable(trackIds)
            .buffer(SONG_DETAILS_PER_REQUEST)
            .concatMap(ids -> readTrackDetails(ctx, ids, false))
            .collect(ArrayList<Track>::new, List::addAll)
            .map(Collections::unmodifiableList);
    }

    private Mono<List<Track>> readTrackDetails(CallerContext ctx, List<String> ids, boolean singleMid) {
        // The account RPC profile and the anonymous web profile each apply to the entire request.
        boolean personal = ctx.identityKind() == IdentityKind.USER;
        var comm = personal ? androidMusicuComm(ctx, requireLibraryBinding(ctx)) : Map.<String, Object>of("ct", 24, "cv", 0);
        var headers = personal ? androidMusicuHeaders(ctx) : Map.<String, List<String>>of();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("comm", comm);
        for (int i = 0; i < ids.size(); i++) {
            String key = singleMid ? "req" : "q" + i;
            payload.put(key, musicuCall(SONG_DETAIL_MODULE, SONG_DETAIL_METHOD, songDetailParams(ids.get(i))));
        }
        return sendMusicu(payload, headers).map(response -> {
            JsonNode root = readQqObject(response);
            checkMusicuCode(root, "code", !singleMid, false);
            checkMusicuCode(root, "subcode", false, false);
            List<Track> tracks = new ArrayList<>();
            for (int i = 0; i < ids.size(); i++) {
                String key = singleMid ? "req" : "q" + i;
                tracks.add(mapCatalogTrack(readSongDetail(root, key, ids.get(i))));
            }
            return tracks;
        });
    }

    private static JsonNode readSongDetail(JsonNode root, String key, String requested) {
        JsonNode answer = root.path(key);
        if (countOf(answer.path("code")) == 404) {
            checkMusicuCode(answer, "subcode", false, false);
            requireLibrarySuccess(answer.path("data"), false);
            return MAPPER.missingNode();
        }
        checkMusicuCode(answer, "code", true, false);
        JsonNode data = musicuItemData(root, key);
        requireLibrarySuccess(data, false);
        JsonNode track = data.path("track_info");
        if (track.isNull() || isZero(track.path("id")) && "".equals(track.path("mid").textValue())) {
            return MAPPER.missingNode();
        }
        String mid = trackMid(track);
        if (mid.isEmpty()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ song detail is missing its MID");
        }
        int numeric = songNumber(requested);
        if (numeric != 0 ? songNumber(track) != numeric : !requested.equals(mid)) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different catalog song");
        }
        return track;
    }

    private Mono<JsonNode> getSongDetail(CallerContext ctx, String trackId) {
        String key = "req";
        return Mono.defer(() -> {
            if (ctx.identityKind() == IdentityKind.USER) requireLibraryBinding(ctx);
            return requestWebMusicu(ctx, key, SONG_DETAIL_MODULE, SONG_DETAIL_METHOD, songDetailParams(trackId));
        }).map(response -> {
            JsonNode root = readQqObject(response);
            requireLibrarySuccess(root, false);
            return readSongDetail(root, key, trackId);
        }).doOnNext(track -> {
            if (!track.isMissingNode()) {
                rememberSongNumber(trackMid(track), songNumber(track));
            }
        });
    }

    private Track mapCatalogTrack(JsonNode track) {
        if (track.isMissingNode()) return null;
        if (songNumber(track) == 0) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ song detail is missing its numeric ID");
        }
        return mapTrack(track);
    }

    private static Map<String, Object> songDetailParams(String trackId) {
        if (trackId == null || !TRACK_ID.matcher(trackId).matches()) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid QQ track ID");
        }
        int numericId = songNumber(trackId);
        return numericId == 0 ? Map.of("song_mid", trackId, "song_type", 0)
            : Map.of("song_id", numericId, "song_type", 0);
    }

    @Override
    public Mono<Track> resolveTrackCatalogRefs(CallerContext ctx, String trackId) {
        return getSongDetail(CallerContext.guest(Map.of()), trackId).mapNotNull(this::mapTrack);
    }

    @Override
    public Mono<LyricSearchAlias> getLyricSearchAlias(CallerContext ctx, String trackId) {
        return resolveTrackCatalogRefs(ctx, trackId).mapNotNull(track -> {
            List<String> aliases = track.metadata().aliases();
            if (aliases.isEmpty()) return null;
            String artists = String.join(", ", track.artists().stream().map(ArtistSummary::name).toList());
            return new LyricSearchAlias(aliases.getFirst(), artists, track.album() == null ? null : track.album().title());
        });
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return readAlbum(albumId).map(data -> {
            AlbumSummary summary = mapAlbum(data);
            return new AlbumDetail(summary, albumArtists(data), cleanQqDescription(data.path("desc").asText("")),
                albumTracks(data, summary, 0, data.path("list").size()).items());
        });
    }

    @Override
    public Mono<PageResult<Track>> getAlbumTracks(CallerContext ctx, String albumId, int offset, int limit) {
        return readAlbum(albumId).map(data -> albumTracks(data, mapAlbum(data),
            Math.max(0, offset), Math.max(1, Math.min(500, limit))));
    }

    private Mono<JsonNode> readAlbum(String albumId) {
        return Mono.defer(() -> http.execute(SafeHttpClient.Request.get(ALBUM_INFO_URL
                + "?format=json&outCharset=utf-8&albummid=" + enc(requireCatalogMid(albumId)), publicWebHeaders(), null)))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Empty QQ album response")))
            .map(response -> {
                JsonNode root = readQqObject(response);
                if (countOf(root.path("code")) == 1101) throw new MusicException(MusicErrorCode.NOT_FOUND, "QQ album not found");
                checkMusicuCode(root, "code", true, false);
                checkMusicuCode(root, "subcode", false, false);
                JsonNode data = root.path("data");
                if (!albumId.equals(albumMid(data)) || mapAlbum(data) == null) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different or incomplete album");
                }
                return data;
            }).onErrorMap(QqMusicuException.class, QqProvider::collectionRefusal);
    }

    private PageResult<Track> albumTracks(JsonNode data, AlbumSummary album, int offset, int limit) {
        JsonNode rows = requireArray(data, "list");
        int total = firstCount(data.path("total_song_num"), data.path("total"));
        int start = Math.min(offset, rows.size());
        int consumed = Math.min(limit, rows.size() - start);
        List<Track> tracks = new ArrayList<>();
        for (int i = start; i < start + consumed; i++) {
            Track track = mapTrack(rows.path(i));
            if (track != null) {
                tracks.add(new Track(track.ref(), track.title(), track.artists(), album, track.durationMs(),
                    album.coverUrl(), album.coverProxyRef(), track.explicit(), track.availabilityHint(),
                    track.opaqueIds(), track.metadata()));
            }
        }
        return new PageResult<>(tracks, offset, limit, total < 0 ? rows.size() : total,
            start + consumed < rows.size(), nextOffset(offset, consumed));
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return readArtistSongs(artistId, 0, 10).map(data -> {
            JsonNode info = data.path("singer_info");
            String mid = firstNonBlank(info.path("mid").asText(""), info.path("singermid").asText(""),
                info.path("singerMID").asText(""), info.path("singer_mid").asText(""));
            String name = firstNonBlank(info.path("name").asText(""), info.path("singer_name").asText(""),
                info.path("singername").asText(""), info.path("singerName").asText(""));
            if (!mid.isEmpty() && !artistId.equals(mid)) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different artist");
            }
            if (name.isEmpty()) throw new MusicException(MusicErrorCode.NOT_FOUND, "QQ artist not found");
            String avatar = singerCover(artistId, info.path("singerPic").asText(null));
            ArtistSummary artist = new ArtistSummary(new ResourceRef(ID, null, ResourceKind.ARTIST, artistId),
                name, avatar, coverProxyRefForUrl(avatar),
                new CollectionMetadata(nullableCount(data.path("total_song")), nullableCount(data.path("total_album")),
                    List.of(), null, null, null, null, null, null));
            return new ArtistDetail(artist, cleanQqDescription(data.path("singer_brief").asText("")),
                tracksFromRows(requireArray(data, "songlist"), 10), List.of());
        });
    }

    @Override
    public Mono<PageResult<Track>> getArtistTracks(CallerContext ctx, String artistId, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.max(1, Math.min(50, limit));
        return readArtistSongs(artistId, start, size).map(data -> {
            JsonNode rows = requireArray(data, "songlist");
            int total = countOf(data.path("total_song"));
            int consumed = Math.min(size, rows.size());
            int next = nextOffset(start, consumed);
            return new PageResult<>(tracksFromRows(rows, consumed), start, size, total,
                consumed > 0 && (total >= 0 ? next < total : consumed >= size), next);
        });
    }

    private Mono<JsonNode> readArtistSongs(String artistId, int offset, int limit) {
        return Mono.defer(() -> publicMusicu("singer", "music.web_singer_info_svr", "get_singer_detail_info",
            Map.of("sort", 5, "singermid", requireCatalogMid(artistId), "sin", offset, "num", limit)))
            .onErrorMap(QqMusicuException.class, error -> error.code == 400
                ? new MusicException(MusicErrorCode.NOT_FOUND, "QQ artist not found") : error);
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getArtistAlbums(CallerContext ctx, String artistId, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.max(1, Math.min(50, limit));
        return Mono.defer(() -> publicMusicu("singer", "music.musichallAlbum.AlbumListServer", "GetAlbumList",
            Map.of("sort", 5, "singermid", requireCatalogMid(artistId), "begin", start, "num", size)))
            .map(data -> {
                JsonNode rows = requireArray(data, "albumList");
                int consumed = Math.min(rows.size(), size);
                int total = countOf(data.path("total"));
                List<AlbumSummary> albums = new ArrayList<>();
                for (int i = 0; i < consumed; i++) {
                    AlbumSummary album = mapAlbum(rows.path(i));
                    if (album != null) albums.add(album);
                }
                int next = nextOffset(start, consumed);
                return new PageResult<>(albums, start, size, total,
                    consumed > 0 && (total >= 0 ? next < total : consumed >= size), next);
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        if (playlistId.startsWith(TOPLIST_REF_PREFIX)) {
            return getToplist(playlistId, safeOffset, Math.min(safeLimit, MAX_TOPLIST_PAGE_SIZE));
        }
        if (playlistId.startsWith("radio-")) return explore.radio(ctx, playlistId, safeOffset, safeLimit);
        return Mono.defer(() -> {
            long tid = LIKED_PLAYLIST_REF.equals(playlistId) ? 0 : requirePlaylistTid(playlistId);
            if (ctx.identityKind() != IdentityKind.USER) {
                if (tid == 0) return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "QQ liked playlist requires a binding"));
                return readPublicPlaylist(ctx, tid, safeOffset, safeLimit);
            }
            String uin = requireLibraryBinding(ctx);
            return readOwnedPlaylists(ctx, uin).flatMap(rows -> {
                JsonNode owned = findOwnedPlaylist(rows, tid, uin);
                if (owned != null) {
                    return readOwnedPlaylist(ctx, uin, owned, tid, safeOffset, Math.min(safeLimit, LIBRARY_PAGE_SIZE));
                }
                if (tid == 0) return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "QQ liked playlist not found"));
                return readFavoritePlaylist(ctx, uin, tid, safeOffset, safeLimit);
            });
        }).onErrorMap(QqMusicuException.class, QqProvider::collectionRefusal);
    }

    private Mono<PlaylistDetail> readPublicPlaylist(CallerContext ctx, long tid, int offset, int limit) {
        String url = PUBLIC_PLAYLIST_URL + "?format=json&outCharset=utf-8&type=1&json=1&utf8=1&onlysong=0&new_format=1&disstid=" + tid;
        return http.execute(SafeHttpClient.Request.get(url, publicWebHeaders(), null))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Empty QQ public playlist response")))
            .map(QqProvider::readQqObject)
            .flatMap(root -> {
                int code = countOf(root.path("code"));
                JsonNode raw = root.path("cdlist").path(0);
                String title = firstText(raw, "dissname");
                if (code == 0 && countOf(root.path("subcode")) == 4000 && title.isEmpty()) {
                    int size = Math.min(150, limit);
                    var anonymous = readPublicPlaylistByOffset(ctx, tid, offset, size, false);
                    if (ctx.identityKind() != IdentityKind.USER) return anonymous;
                    return anonymous.onErrorResume(MusicException.class, error -> switch (error.errorCode()) {
                        case NOT_FOUND, PROTOCOL_ERROR, TIMEOUT, UPSTREAM_UNAVAILABLE ->
                            readPublicPlaylistByOffset(ctx, tid, offset, size, true);
                        default -> Mono.error(error);
                    });
                }
                if (code == 10) return Mono.error(publicPlaylistNotFound());
                checkMusicuCode(root, "code", true, false);
                checkMusicuCode(root, "subcode", false, false);
                if (title.isEmpty() || raw.has("dir_show") && countOf(raw.path("dir_show")) != 1) {
                    return Mono.error(publicPlaylistNotFound());
                }
                if (positivePlaylistId(raw.path("disstid").asText()) != tid) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different public playlist"));
                }
                JsonNode rows = requireArray(raw, "songlist");
                int total = firstCount(raw.path("total_song_num"), raw.path("songnum"));
                if (total > rows.size()) return readPublicPlaylistByOffset(ctx, tid, offset, Math.min(150, limit), false);
                var data = MAPPER.createObjectNode();
                var dir = data.putObject("dirinfo");
                dir.put("id", tid);
                dir.put("title", title);
                dir.put("desc", firstText(raw, "desc"));
                dir.put("picurl", firstText(raw, "logo"));
                dir.put("host_nick", firstText(raw, "nickname", "nick"));
                dir.set("host_uin", raw.path("uin"));
                dir.set("dir_show", raw.path("dir_show"));
                dir.set("listennum", raw.path("visitnum"));
                data.put("total_song_num", total);
                data.set("songlist", rows);
                return Mono.just(playlistDetail(tid, data, offset, limit, null, true));
            });
    }

    private Mono<PlaylistDetail> readPublicPlaylistByOffset(
        CallerContext ctx, long tid, int offset, int limit, boolean authenticated
    ) {
        var params = playlistDetailParams(tid, offset, limit);
        var page = authenticated
            ? accountMusicu(ctx, requireLibraryBinding(ctx), PLAYLIST_DISS_MODULE, PLAYLIST_DISS_METHOD, params)
            : publicMusicu("req", PLAYLIST_DISS_MODULE, PLAYLIST_DISS_METHOD, params);
        return page
            .map(data -> {
                if (data.hasNonNull("code")) checkMusicuCode(data, "code", false, false);
                if (data.hasNonNull("subcode")) checkMusicuCode(data, "subcode", false, false);
                JsonNode dir = data.path("dirinfo");
                if (countOf(dir.path("dir_show")) != 1) throw publicPlaylistNotFound();
                if (positivePlaylistId(dir.path("id").asText()) != tid) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different public playlist");
                }
                JsonNode rows = requireArray(data, "songlist");
                JsonNode count = data.hasNonNull("total_song_num") ? data.path("total_song_num") : dir.path("songnum");
                int total = countOf(count);
                boolean unknownTotal = count.isMissingNode() || count.isNull();
                boolean validSize = unknownTotal
                    ? !upstreamFlag(data.path("hasmore")) && rows.size() <= limit
                    : total >= 0 && rows.size() == Math.min(limit, Math.max(0, total - offset));
                if (!validSize) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid QQ public playlist page size");
                }
                var result = playlistDetail(tid, data, offset, limit, null, false);
                checkPublicPage(new PublicList(tid, ctx.bindingId(), dir.path("mtime").asText(""), total), offset, rows);
                return result;
            }).onErrorMap(QqMusicuException.class, error -> error.code == 80120 || error.code == 404 || error.code == 4000
                ? publicPlaylistNotFound() : error);
    }

    private record PublicList(long tid, String binding, String revision, int total) {}
    private record PublicProgress(int next, Set<String> seen) {}
    private final LinkedHashMap<PublicList, PublicProgress> publicPages = new LinkedHashMap<>(16, 0.75f, true);

    // The provider serves one offset per call. Only compare contiguous pages of the same revision.
    private void checkPublicPage(PublicList list, int offset, JsonNode rows) {
        if (list.total() < 0 || rows.isEmpty()) return;
        Set<String> ids = new HashSet<>();
        boolean identifiable = true;
        for (JsonNode row : rows) {
            String id = trackMid(row);
            if (id.isEmpty()) id = Integer.toString(songNumber(row));
            if (id.equals("0")) identifiable = false;
            else ids.add(id);
        }
        synchronized (publicPages) {
            var previous = publicPages.get(list);
            Set<String> seen = previous != null && previous.next() == offset ? previous.seen() : new HashSet<>();
            if (identifiable && seen.containsAll(ids)) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Repeated QQ public playlist page");
            }
            if (offset + rows.size() < list.total()) {
                if (seen.size() + ids.size() > 1500) seen.clear();
                seen.addAll(ids);
                publicPages.put(list, new PublicProgress(offset + rows.size(), seen));
                if (publicPages.size() > 64) publicPages.pollFirstEntry();
            }
        }
    }

    private static MusicException publicPlaylistNotFound() {
        return new MusicException(MusicErrorCode.NOT_FOUND, "QQ playlist not found or not public");
    }

    private static MusicException collectionRefusal(QqMusicuException error) {
        return error.errorCode() == MusicErrorCode.PROTOCOL_ERROR ? error.withUpstreamCode() : error;
    }

    private Mono<PlaylistDetail> readOwnedPlaylist(
        CallerContext ctx, String uin, JsonNode owned, long tid, int offset, int limit
    ) {
        int dirId = countOf(owned.path("dirId"));
        if (dirId <= 0) {
            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ owned playlist lacks its directory"));
        }
        PlaylistSummary summary = accountPlaylist(owned, uin, true);
        if (summary == null) {
            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ owned playlist lacks its metadata"));
        }
        long disstid = dirId == LIKED_DIRECTORY ? 0 : tid;
        return ownEncryptedUin(ctx, uin)
            .flatMap(encryptedUin -> readAccountDiss(ctx, uin, encryptedUin, disstid, dirId, offset, limit))
            .map(data -> {
                int returnedDir = countOf(data.path("dirinfo").path("dirid"));
                long returnedTid = positivePlaylistId(data.path("dirinfo").path("id").asText());
                if ((returnedDir > 0 && returnedDir != dirId) || (tid > 0 && returnedTid > 0 && returnedTid != tid)) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different owned playlist");
                }
                return playlistDetail(tid, data, offset, limit, summary, false);
            });
    }

    private Mono<PlaylistDetail> readFavoritePlaylist(CallerContext ctx, String uin, long tid, int offset, int limit) {
        return favoritePlaylistPages(ctx, uin)
            .concatMapIterable(RawPlaylistPage::rows)
            .filter(row -> playlistTid(row) == tid)
            .next()
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "QQ playlist is not in this binding's library")))
            .flatMap(row -> {
                if (!isOfficialFavorite(row)) {
                    int visibility = firstCount(row.path("dirShow"), row.path("dir_show"));
                    if (visibility >= 0 && visibility != 1) {
                        // This row was returned by the current binding's authenticated favorites index.
                        return Mono.error(new MusicException(MusicErrorCode.NOT_PUBLIC, "QQ 歌单未公开"));
                    }
                    return readPublicPlaylist(ctx, tid, offset, limit);
                }
                return accountMusicu(ctx, uin, PLAYLIST_DISS_MODULE, PLAYLIST_DISS_METHOD, playlistDetailParams(tid, 0, 1000))
                    .map(data -> {
                        if (positivePlaylistId(data.path("dirinfo").path("id").asText()) != tid) {
                            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different favorite playlist");
                        }
                        return playlistDetail(tid, data, offset, limit, accountPlaylist(row, uin, false), true);
                    });
            });
    }

    private static Map<String, Object> playlistDetailParams(long tid, int offset, int limit) {
        return Map.of("disstid", tid, "userinfo", 1, "tag", 1, "orderlist", 1,
            "song_begin", offset, "song_num", limit, "onlysonglist", 0, "enc_host_uin", "");
    }

    private PlaylistDetail playlistDetail(
        long tid, JsonNode data, int offset, int limit, PlaylistSummary known, boolean sliceLocally
    ) {
        JsonNode dir = data.path("dirinfo");
        long returnedTid = positivePlaylistId(dir.path("id").asText());
        String title = dir.path("title").asText("").trim();
        if (known == null && title.isEmpty() && (returnedTid != tid || countOf(dir.path("dir_show")) != 1)) {
            throw new MusicException(MusicErrorCode.NOT_FOUND, "QQ playlist not found or not public");
        }
        if (tid > 0 && returnedTid > 0 && tid != returnedTid) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different playlist");
        }
        JsonNode rows = requireArray(data, "songlist");
        int total = firstCount(data.path("total_song_num"), dir.path("songnum"));
        if (total < 0 && known != null && known.trackCount() >= 0) total = known.trackCount();
        boolean upstreamMore = upstreamFlag(data.path("hasmore"));
        int start = sliceLocally ? Math.min(offset, rows.size()) : 0;
        int length = Math.min(limit, rows.size() - start);
        int nextOffset = nextOffset(offset, length);
        boolean hasMore = length > 0 && (sliceLocally ? start + length < rows.size()
            : (upstreamMore && (known != null || total < 0)) || rows.size() > length || (total >= 0 && nextOffset < total));
        if (sliceLocally && !hasMore && (total >= 0 ? total > rows.size() : upstreamMore)) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ official playlist response is incomplete");
        }
        String cover = upgradeHttps(firstNonBlankOrNull(dir.path("picurl").asText(null), known == null ? null : known.coverUrl()));
        CollectionMetadata knownMetadata = known == null ? null : known.metadata();
        Long playCount = firstLongCount(dir.path("listennum"), dir.path("visitnum"), data.path("play_cnt"));
        if (playCount == null && knownMetadata != null) playCount = knownMetadata.playCount();
        PlaylistSummary summary = new PlaylistSummary(
            known == null ? new ResourceRef(ID, null, ResourceKind.PLAYLIST, Long.toString(tid)) : known.ref(),
            firstNonBlank(title, known == null ? null : known.title()),
            firstNonBlank(cleanQqDescription(dir.path("desc").asText("")),
                known == null ? null : cleanQqDescription(known.description())),
            cover, coverProxyRefForUrl(cover),
            firstNonBlank(dir.path("host_nick").asText(""), dir.path("creator").path("nick").asText(""),
                known == null ? null : known.creatorName()),
            known != null && known.ownedByCaller() ? known.creatorId()
                : firstNonBlank(dir.path("host_uin").asText(""), dir.path("creator").path("uin").asText(""),
                    known == null ? null : known.creatorId()),
            total, known != null && known.ownedByCaller(),
            dir.hasNonNull("dir_show") ? dir.path("dir_show").asInt(1) != 1 : known != null && known.isPrivate(),
            dir.path("mtime").asText(known == null ? "" : known.revision()),
            new CollectionMetadata(total < 0 ? null : total, null, List.of(), null, playCount,
                knownMetadata == null ? epochMillis(dir.path("mtime")) : knownMetadata.updatedAt(),
                null, knownMetadata == null ? null : knownMetadata.liked(), null), known == null ? null : known.playlistKind());
        List<Track> tracks = new ArrayList<>();
        for (int i = start; i < start + length; i++) {
            Track track = mapTrack(rows.path(i));
            if (track != null) tracks.add(track);
        }
        return new PlaylistDetail(summary, tracks, hasMore, total, nextOffset);
    }

    @Override
    public boolean requiresAccountForSearch() {
        return false;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        return Mono.defer(() -> {
            int start = Math.max(0, offset);
            int size = Math.max(1, Math.min(limit, MAX_GUEST_TRACK_SEARCH_PAGE_SIZE));
            String trimmed = query.trim();
            String keyword = trimmed.substring(0, Math.min(trimmed.length(), MAX_GUEST_TRACK_SEARCH_QUERY_LENGTH));
            if (keyword.isEmpty()) return Mono.just(searchPage(scope, start, size, MAPPER.createArrayNode(), 0, null));
            boolean bound = ctx.identityKind() == IdentityKind.USER;
            int type = switch (scope) {
                case TRACK -> bound ? 0 : 7;
                case ARTIST -> 1;
                case ALBUM -> 2;
                case PLAYLIST -> 3;
            };
            String field = switch (scope) {
                case TRACK -> "item_song";
                case ALBUM -> "item_album";
                case ARTIST -> "singer";
                case PLAYLIST -> "item_songlist";
            };
            int page = start / size + 1;
            String searchId = Long.toString(RANDOM.nextLong(100_000_000_000_000L)
                + clock.now().toEpochMilli() % 86_400_000L);
            Map<String, Object> param = Map.of(
                "search_id", searchId, "remoteplace", "search.android.keyboard", "query", keyword, "search_type", type,
                "num_per_page", size, "page_num", page, "highlight", 0, "nqc_flag", 0, "page_id", 1, "grp", 1);
            String module = "music.search.SearchCgiService";
            String method = "DoSearchForQQMusicLite";
            Mono<JsonNode> response;
            if (bound) {
                response = accountMusicu(ctx, requireLibraryBinding(ctx), module, method, param);
            } else if (scope == SearchScope.TRACK) {
                response = musicuCustom(LITE_MUSICU_COMM, Map.of(), "request", module, method, param);
            } else {
                response = musicuCustom(LITE_CATALOG_COMM, LITE_CATALOG_HEADERS, "request", module, method, param);
            }
            return response.map(data -> {
                requireLibrarySuccess(data, false);
                JsonNode meta = data.path("meta");
                if (!meta.isObject()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ search response is missing pagination metadata");
                }
                JsonNode rows = requireArray(data.path("body"), field);
                long next = (meta.path("nextpage").asInt(0) - 1L) * size;
                Integer nextOffset = next > start && next <= Integer.MAX_VALUE ? (int) next : null;
                return searchPage(scope, start, size, rows, countOf(meta.path("sum")), nextOffset);
            }).flatMap(result -> {
                if (bound && scope == SearchScope.TRACK && start == 0
                    && result.tracks().items().isEmpty() && !result.tracks().hasMore()) {
                    // QQ can answer with an empty first bound page while its anonymous song search has matches.
                    return search(CallerContext.guest(Map.of()), keyword, scope, start, size)
                        .onErrorReturn(result);
                }
                return Mono.just(result);
            });
        });
    }

    private SearchResult searchPage(SearchScope scope, int offset, int size, JsonNode rows, int total, Integer nextOffset) {
        int start = Math.min(rows.size(), offset % size);
        int end = Math.min(rows.size(), size);
        return switch (scope) {
            case TRACK -> new SearchResult(scope, searchItems(rows, start, end, offset, size, total, nextOffset,
                this::mapGuestSearchTrack), null, null, null);
            case ALBUM -> new SearchResult(scope, null, searchItems(rows, start, end, offset, size, total, nextOffset,
                QqProvider::mapAlbum), null, null);
            case ARTIST -> new SearchResult(scope, null, null, searchItems(rows, start, end, offset, size, total, nextOffset,
                row -> firstMid(row, VALID_ALBUM_MID, "mid", "singermid", "singerMID", "singer_mid").isEmpty()
                    ? null : mapArtistSummary(row)), null);
            case PLAYLIST -> new SearchResult(scope, null, null, null, searchItems(rows, start, end,
                offset, size, total, nextOffset, row -> accountPlaylist(row, "", false)));
        };
    }

    private static <T> PageResult<T> searchItems(JsonNode rows, int start, int end, int offset, int size, int total,
        Integer next, java.util.function.Function<JsonNode, T> mapper) {
        List<T> items = new ArrayList<>();
        for (int i = start; i < end; i++) {
            T item = mapper.apply(rows.path(i));
            if (item != null) items.add(item);
        }
        return new PageResult<>(items, offset, size, total, next != null, next);
    }

    @Override
    public Mono<List<ExploreBlock>> homeBlocks(CallerContext ctx, int limit) {
        return charts(ctx).map(list -> List.of(
            new ExploreBlock("qq-charts", "QQ 音乐排行榜", "charts",
                list.subList(0, Math.min(list.size(), Math.max(1, limit))), List.of(), List.of())));
    }

    @Override
    public Mono<ExplorePage> getExploreFeed(CallerContext ctx, String cursor) {
        return explore.feed(ctx, cursor);
    }

    @Override
    public Mono<ExplorePage> startExploreFeed(CallerContext ctx, List<ResourceRef> seeds) {
        return explore.start(ctx, seeds);
    }

    @Override
    public Mono<ExploreItemsPage> getExploreSectionItems(CallerContext ctx, String cursor) {
        return explore.section(ctx, cursor);
    }

    @Override
    public Mono<PageResult<PlaylistSummary>> categoryPlaylists(CallerContext ctx, String category, int offset, int limit) {
        return explore.category(ctx, category, offset, limit);
    }

    @Override
    public Mono<List<PlaylistSummary>> charts(CallerContext ctx) {
        return musicu(CallerContext.guest(Map.of()), "req", TOPLIST_MODULE, "GetAll", Map.of())
            .map(data -> {
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode group : optionalRows(data, "group")) {
                    for (JsonNode top : group.path("toplist")) {
                        long topId = top.path("topId").asLong();
                        if (topId <= 0 || top.path("title").asText().isBlank()) continue;
                        String period = top.path("period").asText("");
                        String ref = TOPLIST_REF_PREFIX + topId;
                        if (TOPLIST_PERIOD.matcher(period).matches()) ref += "-" + period;
                        out.add(toplistSummary(ref, top, top.path("totalNum").asInt(0)));
                    }
                }
                return out;
            });
    }

    private Mono<PlaylistDetail> getToplist(String ref, int offset, int limit) {
        Matcher match = TOPLIST_REF.matcher(ref);
        if (!match.matches()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "无效的 QQ 音乐榜单标识"));
        }
        long topId = Long.parseLong(match.group(1));
        String period = match.group(2) == null ? "" : match.group(2);
        return musicu(CallerContext.guest(Map.of()), "req", TOPLIST_MODULE, "GetDetail", Map.of(
            "topid", topId, "offset", offset, "num", limit, "period", period))
            .map(answer -> {
                JsonNode top = answer.path("data");
                if (top.path("topId").asLong() != topId || top.path("title").asText().isBlank()) {
                    throw new MusicException(MusicErrorCode.NOT_FOUND, "QQ 音乐榜单不存在或榜期不可用");
                }
                JsonNode rows = optionalRows(answer, "songInfoList");
                List<Track> tracks = new ArrayList<>();
                for (JsonNode row : rows) {
                    if (!firstNonBlank(row.path("mid").asText(""), row.path("songmid").asText("")).isBlank()) {
                        Track track = mapTrack(row);
                        if (track != null) tracks.add(track);
                    }
                }
                int nextOffset = offset + rows.size();
                int total = top.path("totalNum").asInt(nextOffset);
                return new PlaylistDetail(toplistSummary(ref, top, total), tracks,
                    nextOffset > offset && nextOffset < total, total, nextOffset);
            });
    }

    private static PlaylistSummary toplistSummary(String ref, JsonNode top, int total) {
        String cover = upgradeHttps(firstNonBlankOrNull(top.path("frontPicUrl").asText(""), top.path("headPicUrl").asText("")));
        String description = cleanQqDescription(top.path("intro").asText(""));
        return new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST, ref),
            top.path("title").asText(), description, cover, coverProxyRefForUrl(cover),
            "QQ 音乐", "", total, false, false, top.path("period").asText(""), null, PlaylistKind.TOPLIST);
    }

    static String cleanQqDescription(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        normalized = DESCRIPTION_BR.matcher(normalized).replaceAll("\n");
        var matcher = DESCRIPTION_ENTITY.matcher(normalized);
        var sb = new StringBuilder(normalized.length());
        while (matcher.find()) {
            String token = matcher.group(1);
            String replacement = switch (token) {
                case "nbsp" -> " ";
                case "quot" -> "\"";
                case "apos" -> "'";
                case "lt" -> "<";
                case "gt" -> ">";
                case "amp" -> "&";
                default -> {
                    if (token.startsWith("#")) {
                        boolean hex = token.length() > 1 && (token.charAt(1) == 'x' || token.charAt(1) == 'X');
                        try {
                            int cp = Integer.parseInt(token.substring(hex ? 2 : 1), hex ? 16 : 10);
                            if (cp > 0 && cp <= Character.MAX_CODE_POINT
                                && (cp < Character.MIN_SURROGATE || cp > Character.MAX_SURROGATE)) {
                                yield new String(Character.toChars(cp));
                            }
                        } catch (NumberFormatException ignored) {
                            // Keep malformed numeric reference literal.
                        }
                    }
                    yield matcher.group(0);
                }
            };
            matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        String decoded = sb.toString().replace('\u00A0', ' ');
        return DESCRIPTION_MULTI_BLANK.matcher(decoded).replaceAll("\n\n").trim();
    }

    @Override
    public Optional<AudioDelivery> trackDelivery() {
        return Optional.of(AudioDelivery.DIRECT);
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        return Mono.defer(() -> {
            if (ctx.identityKind() == IdentityKind.USER) requireLibraryBinding(ctx);
            return getSongDetail(ctx, trackId).flatMap(detail -> resolvePlayback(ctx, detail, requestedQuality, true));
        });
    }

    @Override
    public List<String> audioQualityLevels() {
        return List.of("standard", "exhigh", "lossless");
    }

    private Mono<PlayResolution> resolvePlayback(CallerContext ctx, JsonNode detail, String requestedQuality, boolean allowPreview) {
        String quality = (requestedQuality == null || requestedQuality.isBlank()) ? "standard" : requestedQuality;
        String songMid = trackMid(detail);
        if (songMid.isEmpty()) {
            return Mono.just(PlayResolution.unavailable(quality, ctx.identityKind(), "QQ 音乐未找到该曲目", PlayFailureReason.UNKNOWN));
        }
        List<PlaybackFile> ladder = switch (quality.toLowerCase(Locale.ROOT)) {
            case "lossless", "hires" -> List.of(PlaybackFile.FLAC, PlaybackFile.HIGH_MP3, PlaybackFile.MP3, PlaybackFile.AAC);
            case "exhigh", "higher", "high", "ultra" -> List.of(PlaybackFile.HIGH_MP3, PlaybackFile.MP3, PlaybackFile.AAC);
            default -> List.of(PlaybackFile.MP3, PlaybackFile.AAC);
        };
        boolean bound = ctx.identityKind() == IdentityKind.USER;
        JsonNode file = detail.path("file");
        String mediaMid = firstText(file, "media_mid", "mediaMid");
        boolean hasMediaMid = PLAYBACK_MEDIA_MID.matcher(mediaMid).matches();
        String fullMediaMid = hasMediaMid ? mediaMid : songMid;
        Long trialDuration = previewDuration(file);
        boolean restricted = hasRestrictedTrackTraits(detail);
        Mono<PlayResolution> full = Flux.fromIterable(ladder)
            .concatMap(format -> requestFullPlayback(ctx, songMid, fullMediaMid, quality, format, trialDuration, restricted))
            .takeUntil(res -> res.status() == PlayStatus.FULL)
            .reduce((first, next) -> next.status() == PlayStatus.FULL ? next : first);
        if (allowPreview && bound && hasMediaMid && playbackInteger(file.path("size_try")) > 0) {
            // Only request the verified preview file after all full-quality requests have returned without a usable link.
            full = full.switchIfEmpty(Mono.defer(() -> requestVkey(ctx, songMid, "RS02" + mediaMid + ".mp3", false)
                .filter(reply -> reply.format() == PlaybackFile.PREVIEW)
                .flatMap(reply -> toPlayResolution(ctx, quality, trialDuration, reply))));
        }
        if (takenDown(detail)) {
            return full.defaultIfEmpty(PlayResolution.unavailable(quality, ctx.identityKind(), "该曲目已下架", PlayFailureReason.TAKEN_DOWN));
        }
        String message = bound ? "QQ 音乐未提供此曲目的播放链接" : "QQ 音乐未提供此曲目的播放链接，绑定 QQ 音乐后可重试";
        var cause = !bound && allowPreview && hasMediaMid && playbackInteger(file.path("size_try")) > 0
            ? LikelyCause.SIGN_IN : null;
        return full.defaultIfEmpty(PlayResolution.unavailable(quality, ctx.identityKind(), message,
            new PlayFailure(PlayFailureReason.NO_AUDIO, cause, null)));
    }

    @Override
    public Mono<TrackReplacement> getTrackReplacement(CallerContext ctx, String trackId) {
        if (ctx.identityKind() != IdentityKind.USER) return Mono.empty();
        return Mono.defer(() -> {
            requireLibraryBinding(ctx);
            return getSongDetail(ctx, trackId).flatMap(original -> {
                String mid = trackMid(original);
                if (mid.isEmpty() || !hasRestrictedTrackTraits(original)) return Mono.empty();
                return resolvePlayback(ctx, original, "standard", false).flatMap(result -> {
                    if (result.status() == PlayStatus.FULL) return Mono.empty();
                    return publicMusicu("req", "music.musichallSong.OtherVersionServer", "GetOtherVersionSongs", Map.of("songmid", mid))
                        .flatMapMany(data -> Flux.fromIterable(optionalRows(data, "versionList")))
                        .filter(candidate -> !trackMid(candidate).isEmpty() && !trackMid(candidate).equals(mid))
                        .sort(java.util.Comparator.comparing(QqProvider::hasRestrictedTrackTraits))
                        .take(3)
                        .concatMap(candidate -> resolvePlayback(ctx, candidate, "standard", false)
                            .filter(play -> play.status() == PlayStatus.FULL)
                            .map(play -> new TrackReplacement(mapTrack(candidate), firstNonBlankOrNull(firstText(candidate, "subtitle")))))
                        .next();
                });
            });
        });
    }

    private static boolean hasRestrictedTrackTraits(JsonNode song) {
        JsonNode action = song.path("action");
        long bits = playbackInteger(action.path("switch"));
        int msg = countOf(action.path("msgid"));
        int alert = countOf(action.path("alert"));
        int pay = countOf(song.path("pay").path("pay_play"));
        return takenDown(song) || (bits == 1 && msg == 23 && alert == 0 && pay == 0)
            || (bits == 769 && msg == 0 && alert == 35 && (pay == 0 || pay == 1))
            || (pay == 1 && msg == 13 && (bits == 0x101d701L && (alert == 21 || alert == 41)
                || bits == 0x1019701L && alert == 41));
    }

    private Mono<PlayResolution> requestFullPlayback(
        CallerContext ctx, String trackId, String mediaMid, String quality, PlaybackFile format, Long trialDuration, boolean restricted
    ) {
        String filename = format.prefix + trackId + mediaMid + "." + format.container;
        return requestVkey(ctx, trackId, filename, false).flatMap(first -> {
            if (ctx.identityKind() != IdentityKind.USER || !first.purl().isEmpty()
                || (format != PlaybackFile.MP3 && format != PlaybackFile.AAC)
                || (restricted && first.entry().path("result").asInt() == FULL_VKEY_REFUSED
                    && first.entry().path("subcode").asInt() == 1)) {
                return Mono.just(first);
            }
            return Mono.defer(() -> requestVkey(ctx, trackId, filename, false))
                .filter(retry -> !retry.purl().isEmpty())
                .map(retry -> retry.response().path("sip").isEmpty()
                    ? new VkeyReply(first.response(), retry.entry()) : retry)
                .onErrorResume(MusicException.class, error -> switch (error.errorCode()) {
                    case PROTOCOL_ERROR, TIMEOUT, UPSTREAM_UNAVAILABLE, NOT_FOUND -> Mono.empty();
                    default -> Mono.error(error);
                })
                .defaultIfEmpty(first);
        }).flatMap(reply -> {
            if (ctx.identityKind() == IdentityKind.USER && reply.purl().isEmpty()
                && reply.entry().path("result").asInt(-1) == FULL_VKEY_REFUSED) {
                return requestVkey(ctx, trackId, filename, true)
                    .filter(webReply -> webReply.format() == format)
                    .flatMap(webReply -> toPlayResolution(ctx, quality, trialDuration, webReply));
            }
            return toPlayResolution(ctx, quality, trialDuration, reply);
        });
    }

    private Mono<VkeyReply> requestVkey(CallerContext ctx, String trackId, String filename, boolean webFallback) {
        boolean bound = ctx.identityKind() == IdentityKind.USER;
        String uin = bound ? ctx.credentials().get("uin") : "0";
        Map<String, Object> param = new LinkedHashMap<>(Map.of(
            "guid", bound ? ctx.deviceCredentials().getOrDefault("guid", "10000") : ANONYMOUS_PLAYBACK_GUID,
            "songmid", List.of(trackId), "filename", List.of(filename), "songtype", List.of(0), "uin", uin));
        Mono<JsonNode> data;
        if (bound && !webFallback) {
            param.put("ctx", 0);
            data = requestAndroidVkey(ctx, uin, param);
        } else {
            param.put("loginflag", 1);
            param.put("platform", "20");
            data = bound ? requestWebPlayerVkey(ctx, uin, param) : requestAnonymousVkey(param);
        }
        return data.onErrorMap(QqMusicuException.class, QqMusicuException::withUpstreamCode).map(response -> {
            for (JsonNode entry : response.path("midurlinfo")) {
                if (trackId.equals(entry.path("songmid").asText(""))) {
                    return new VkeyReply(response, entry);
                }
            }
            return new VkeyReply(response, MAPPER.createObjectNode());
        });
    }

    private Mono<JsonNode> requestAnonymousVkey(Map<String, Object> param) {
        var payload = Map.of(
            "comm", Map.of("ct", 24, "cv", 0, "format", "json", "uin", "0"),
            "loginUin", "0",
            PLAYBACK_RPC_KEY, Map.of("module", "vkey.GetVkeyServer", "method", "CgiGetVkey", "param", param));
        final String data;
        try {
            data = MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            return Mono.error(e);
        }
        return http.execute(SafeHttpClient.Request.get(MUSICU_URL + "?format=json&data=" + enc(data),
                Map.of("Referer", List.of("https://y.qq.com/"), "User-Agent", List.of(USER_AGENT)), null))
            .map(response -> parseMusicuResponse(response, PLAYBACK_RPC_KEY));
    }

    private Mono<JsonNode> requestAndroidVkey(CallerContext ctx, String uin, Map<String, Object> param) {
        return musicuCustom(androidMusicuComm(ctx, uin), androidMusicuHeaders(ctx),
            PLAYBACK_RPC_KEY, BOUND_VKEY_MODULE, "UrlGetVkey", param);
    }

    private static Map<String, Object> androidMusicuComm(CallerContext ctx, String uin) {
        int loginType = MAPPER.getNodeFactory().textNode(ctx.credentials().getOrDefault("loginType", "6")).asInt(6);
        Map<String, Object> comm = new LinkedHashMap<>(Map.of(
            "ct", ANDROID_CT, "cv", ANDROID_CV, "v", ANDROID_CV, "chid", "10003505", "tmeAppID", "qqmusic",
            "qq", uin, "authst", ctx.credentials().get("musickey"), "tmeLoginType", loginType));
        if (ctx.deviceCredentials().containsKey("qimei")) {
            comm.put("QIMEI36", ctx.deviceCredentials().get("qimei"));
        }
        return comm;
    }

    private static Map<String, List<String>> androidMusicuHeaders(CallerContext ctx) {
        return Map.of("Cookie", List.of(credentialCookie(ctx)), "User-Agent", List.of("QQMusic " + ANDROID_CV + "(android 14)"));
    }

    private Mono<JsonNode> requestWebPlayerVkey(CallerContext ctx, String uin, Map<String, Object> param) {
        Map<String, Object> comm = webMusicuComm(uin);
        int gtk = hash33(ctx.credentials().get("musickey"), 5381);
        comm.put("g_tk", gtk);
        comm.put("g_tk_new_20200303", gtk);
        comm.put("notice", 0);
        comm.put("needNewCode", 1);
        return musicuCustom(comm, Map.of("Cookie", List.of(credentialCookie(ctx))),
            PLAYBACK_RPC_KEY, BOUND_VKEY_MODULE, "UrlGetVkey", param);
    }

    private Mono<PlayResolution> toPlayResolution(CallerContext ctx, String quality, Long trialDuration, VkeyReply reply) {
        String purl = reply.purl();
        if (purl.isEmpty()) {
            return Mono.empty();
        }
        PlaybackFile delivered = reply.format();
        if (delivered == null || (reply.entry().has("result") && countOf(reply.entry().path("result")) != 0)) {
            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned an unsupported playback file"));
        }
        String url = playbackUrl(purl, reply.streamBase());
        boolean trial = delivered == PlaybackFile.PREVIEW || reply.entry().path("wififromtag").asText("").contains("try")
            || reply.entry().path("auth_switch").asInt(0) == 16842753;
        if (trial && trialDuration == null) {
            long seconds = playbackInteger(reply.entry().path("try_duration"));
            if (seconds > 0 && seconds <= Long.MAX_VALUE / 1000) {
                trialDuration = seconds * 1000;
            }
        }
        return Mono.just(new PlayResolution(trial ? PlayStatus.TRIAL : PlayStatus.FULL,
            new DirectHttpsUrl(url, false), trial ? new TrialWindow(null, null, trialDuration) : null,
            quality, delivered.quality, delivered.codec, delivered.container, delivered.bitrate,
            null, clock.now().plus(Duration.ofMinutes(15)), ctx.identityKind(), trial ? "仅支持试听片段" : null));
    }

    private static String playbackUrl(String purl, String base) {
        try {
            URI resolved = URI.create(base).resolve(purl);
            String url = upgradeHttps(resolved.toString());
            if (isQqStreamUrl(url)) return url;
        } catch (IllegalArgumentException ignored) {
            // Return a protocol error below for malformed upstream URLs.
        }
        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned an invalid playback URL");
    }

    private static boolean isQqStreamUrl(String raw) {
        try {
            URI uri = URI.create(raw);
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                || !"https".equalsIgnoreCase(uri.getScheme())) return false;
            String domain = host.toLowerCase(Locale.ROOT);
            return domain.endsWith(".qqmusic.qq.com") || domain.endsWith(".tc.qq.com");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static Long previewDuration(JsonNode file) {
        long end = playbackInteger(file.path("e_30s"));
        long start = file.hasNonNull("b_30s") ? playbackInteger(file.path("b_30s")) : 0;
        // b_30s 只用于计算长度，RS02 的原曲起点未知。
        return start >= 0 && end > start ? end - start : null;
    }

    private static long playbackInteger(JsonNode value) {
        try {
            return Long.parseLong(value.asText());
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private record VkeyReply(JsonNode response, JsonNode entry) {
        String purl() {
            return entry.path("purl").asText("").trim();
        }

        PlaybackFile format() {
            String path = purl().split("\\?", 2)[0];
            Matcher filename = PLAYBACK_FILENAME.matcher(path.substring(path.lastIndexOf('/') + 1));
            if (!filename.matches()) return null;
            for (PlaybackFile file : PlaybackFile.values()) {
                if (filename.group(1).equals(file.prefix) && filename.group(2).equals(file.container)) {
                    return file;
                }
            }
            return null;
        }

        String streamBase() {
            String first = null;
            for (JsonNode address : response.path("sip")) {
                String base = address.asText("").trim();
                if (base.isEmpty()) continue;
                base = base.endsWith("/") ? base : base + "/";
                if (!isQqStreamUrl(upgradeHttps(base))) continue;
                if (!base.startsWith("http://ws")) return base;
                if (first == null) first = base;
            }
            return first == null ? DEFAULT_STREAM_HOST : first;
        }
    }

    private enum PlaybackFile {
        FLAC("F000", "lossless", "flac", "flac", 900_000),
        HIGH_MP3("M800", "exhigh", "mp3", "mp3", 320_000),
        MP3("M500", "standard", "mp3", "mp3", 128_000),
        AAC("C400", "standard", "aac", "m4a", 96_000),
        PREVIEW("RS02", "standard", "mp3", "mp3", 128_000);

        private final String prefix;
        private final String quality;
        private final String codec;
        private final String container;
        private final long bitrate;

        PlaybackFile(String prefix, String quality, String codec, String container, long bitrate) {
            this.prefix = prefix;
            this.quality = quality;
            this.codec = codec;
            this.container = container;
            this.bitrate = bitrate;
        }
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        return resolveLyricSongNumber(trackId)
            .flatMap(this::requestWordTimedLyrics)
            .onErrorResume(Exception.class, ignored -> Mono.empty())
            .defaultIfEmpty(MAPPER.missingNode())
            .flatMap(data -> {
                List<LyricTrack> primary = lyricTracks(data);
                boolean hasMain = hasLyricRole(primary, "main");
                boolean lostAuxiliary = (!data.path("trans").asText("").isBlank() && !hasLyricRole(primary, "translation"))
                    || (!data.path("roma").asText("").isBlank() && !hasLyricRole(primary, "romanization"));
                if (hasMain && !lostAuxiliary) return Mono.just(primary);

                return requestPlainLyrics(ctx, trackId).defaultIfEmpty(MAPPER.missingNode())
                    .map(fallback -> mergeLyrics(primary, lyricTracks(fallback)))
                    .onErrorResume(Exception.class, err -> hasMain ? Mono.just(primary) : Mono.error(err));
            })
            .map(tracks -> new LyricDocument(new ResourceRef(ID, null, ResourceKind.TRACK, trackId), false, false, tracks));
    }

    private Mono<Integer> resolveLyricSongNumber(String trackId) {
        return Mono.defer(() -> {
            int number = songNumber(trackId);
            if (number != 0) return Mono.just(number);
            synchronized (songNumbers) {
                Integer cached = songNumbers.get(trackId);
                if (cached != null) return Mono.just(cached);
            }
            return getSongDetail(CallerContext.guest(Map.of()), trackId)
                .filter(track -> trackId.equals(trackMid(track)))
                .map(QqProvider::songNumber)
                .filter(id -> id > 0);
        });
    }

    private Mono<JsonNode> requestWordTimedLyrics(int songId) {
        // A numeric songID is sufficient. The descriptive fields are optional for a known catalog ID.
        return musicuCustom(LITE_MUSICU_COMM, Map.of(), "request", LYRIC_MODULE, LYRIC_METHOD, Map.ofEntries(
            Map.entry("songID", songId), Map.entry("crypt", 1), Map.entry("ct", 19), Map.entry("cv", 2111),
            Map.entry("qrc", 1), Map.entry("qrc_t", 0), Map.entry("lrc_t", 0),
            Map.entry("trans", 1), Map.entry("trans_t", 0), Map.entry("roma", 1), Map.entry("roma_t", 0),
            Map.entry("type", 0), Map.entry("interval", 0),
            Map.entry("albumName", ""), Map.entry("singerName", ""), Map.entry("songName", "")));
    }

    private Mono<JsonNode> requestPlainLyrics(CallerContext ctx, String trackId) {
        int numericId = songNumber(trackId);
        Map<String, Object> param = new LinkedHashMap<>(Map.of("crypt", 0, "lrc_t", 0, "trans", 1, "roma", 1));
        if (numericId != 0) param.put("songID", numericId);
        else param.put("songMID", trackId);
        return musicu(ctx, "req", LYRIC_MODULE, LYRIC_METHOD, param);
    }

    private static List<LyricTrack> lyricTracks(JsonNode data) {
        List<LyricTrack> tracks = new ArrayList<>();
        appendLyric(tracks, data.path("lyric").textValue(), "orig", "main");
        appendLyric(tracks, data.path("trans").textValue(), "zh-CN", "translation");
        appendLyric(tracks, data.path("roma").textValue(), "und", "romanization");
        return tracks;
    }

    private static List<LyricTrack> mergeLyrics(List<LyricTrack> primary, List<LyricTrack> fallback) {
        List<LyricTrack> merged = new ArrayList<>();
        for (String role : LYRIC_ROLES) {
            List<LyricTrack> source = hasLyricRole(primary, role) ? primary : fallback;
            for (LyricTrack track : source) {
                if (role.equals(track.role())) merged.add(track);
            }
        }
        return merged;
    }

    private static boolean hasLyricRole(List<LyricTrack> tracks, String role) {
        return tracks.stream().anyMatch(track -> role.equals(track.role()));
    }

    @Override
    public int purgeExpiredSessions() {
        synchronized (reservedQrs) {
            Instant now = clock.now();
            reservedQrs.values().removeIf(qr -> !now.isBefore(qr.deadline()));
        }
        return mqttSessions.purgeExpired();
    }

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        return startAuthAt(normalizeChannel(flowId), deviceFields, clock.now().plus(QR_TTL), null);
    }

    @Override
    public Mono<AuthStartResult> startReservedAuth(
        String opId, Instant slotDeadline, String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> deviceFields
    ) {
        return Mono.defer(() -> {
            String channel = normalizeChannel(flowId);
            Instant now = clock.now();
            if (opId == null || opId.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing QQ QR reservation"));
            }
            if (!now.isBefore(slotDeadline)) return Mono.error(goneQr());
            Instant deadline = earlier(now.plus(QR_TTL), slotDeadline);
            if (!channel.equals("qq") && !channel.equals("qqmusic")) {
                return startAuthAt(channel, deviceFields, deadline, null);
            }
            if (mqttClient == null) {
                return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "QQ MQTT login channel is unavailable"));
            }
            synchronized (reservedQrs) {
                ReservedQr current = reservedQrs.get(opId);
                if (current != null) {
                    if (current.canceled()) return Mono.error(goneQr());
                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "QQ QR login already started for this reservation"));
                }
                reservedQrs.put(opId, new ReservedQr(deadline, null, false));
            }
            return startAuthAt(channel, deviceFields, deadline, opId)
                .doOnCancel(() -> cancelAuth(opId))
                .doOnError(err -> releaseFailedReservedQr(opId));
        });
    }

    private void releaseFailedReservedQr(String opId) {
        if (opId == null) return;
        ReservedQr removed = null;
        synchronized (reservedQrs) {
            ReservedQr current = reservedQrs.get(opId);
            if (current != null && !current.canceled()) {
                removed = reservedQrs.remove(opId);
            }
        }
        if (removed != null && removed.session() != null) {
            mqttSessions.closeSession(removed.session());
        }
    }

    @Override
    public Set<String> localAuthReservationIds() {
        synchronized (reservedQrs) {
            Set<String> active = new HashSet<>();
            reservedQrs.forEach((opId, qr) -> {
                if (!qr.canceled()) active.add(opId);
            });
            return active;
        }
    }

    @Override
    public void cancelAuth(String opId) {
        if (opId == null) return;
        ReservedQr active;
        synchronized (reservedQrs) {
            active = reservedQrs.get(opId);
            if (active != null && active.canceled()) return;
            // A cancellation can arrive before the QR request starts or before it returns.
            reservedQrs.put(opId, new ReservedQr(clock.now().plus(Duration.ofMinutes(5)), null, true));
        }
        if (active != null && active.session() != null) mqttSessions.closeSession(active.session());
    }

    private Mono<AuthStartResult> startAuthAt(String channel, Map<String, String> deviceFields, Instant deadline, String opId) {
        String qimei = deviceFields.getOrDefault("qimei", randomHex(36));
        String guid = deviceFields.getOrDefault("guid", String.valueOf(100_000_000L + RANDOM.nextInt(800_000_000)));
        return switch (channel) {
            case "wechat" -> startWechatQr(qimei, guid, deadline);
            case "ptlogin" -> startPtloginQr(qimei, guid, deadline);
            case "qq", "qqmusic" -> startMqttQr(channel, qimei, guid, deadline, opId);
            default -> Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported QQ auth flow: " + channel));
        };
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private static MusicException goneQr() {
        return new MusicException(MusicErrorCode.GONE, "QQ QR reservation was canceled or expired");
    }

    private record ReservedQr(Instant deadline, QqMqttSessionManager.LiveSession session, boolean canceled) {
    }

    private Mono<AuthStartResult> startWechatQr(String qimei, String guid, java.time.Instant deadline) {
        String connectUrl = WECHAT_CONNECT_URL
            + "?appid=" + enc(WECHAT_APP_ID)
            + "&redirect_uri=" + enc(WECHAT_REDIRECT_URI)
            + "&response_type=code&scope=snsapi_login&state=STATE&href=" + enc(WECHAT_STYLE_HREF);
        return http.execute(SafeHttpClient.Request.get(connectUrl, Map.of("User-Agent", List.of(USER_AGENT)), null))
            .flatMap(page -> {
                if (page.status() != 200) {
                    return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "WeChat qrconnect HTTP " + page.status()));
                }
                Matcher m = WECHAT_UUID_RE.matcher(page.bodyUtf8());
                if (!m.find() || m.group(1).isBlank()) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "WeChat qrconnect missing uuid"));
                }
                String uuid = m.group(1).trim();
                return http.execute(SafeHttpClient.Request.get(WECHAT_QR_IMG_PREFIX + enc(uuid),
                    Map.of("Referer", List.of(WECHAT_CONNECT_URL), "User-Agent", List.of(USER_AGENT)), null))
                    .map(img -> {
                        String dataUrl = toVerifiedQrDataUrl(img.body(), true);
                        return new AuthStartResult("wechat", uuid, null, dataUrl, false, false, deadline,
                            Map.of("channel", "wechat", "uuid", uuid, "qimei", qimei, "guid", guid),
                            "请使用微信扫码确认登录");
                    });
            });
    }

    private Mono<AuthStartResult> startPtloginQr(String qimei, String guid, java.time.Instant deadline) {
        String qrUrl = PTLOGIN_HOST + "/ssl/ptqrshow?appid=" + PTLOGIN_APP_ID
            + "&e=2&l=M&s=3&d=72&v=4&t=" + RANDOM.nextDouble()
            + "&daid=383&pt_3rd_aid=" + CONNECT_CLIENT_ID
            + "&u1=" + enc(LOGIN_JUMP_URL);
        return http.execute(SafeHttpClient.Request.get(qrUrl, Map.of("User-Agent", List.of(USER_AGENT)), null))
            .map(resp -> {
                if (resp.status() != 200) {
                    throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "QQ ptqrshow HTTP " + resp.status());
                }
                String qrsig = extractCookie(resp, "qrsig");
                if (qrsig == null || !PT_COOKIE_VAL.matcher(qrsig).matches()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ ptqrshow missing valid qrsig");
                }
                String dataUrl = toVerifiedQrDataUrl(resp.body(), false);
                return new AuthStartResult("ptlogin", qrsig, null, dataUrl, false, false, deadline,
                    Map.of("channel", "ptlogin", "qrsig", qrsig, "qimei", qimei, "guid", guid),
                    "请使用手机 QQ 扫码（网页互联通道）");
            });
    }

    private Mono<AuthStartResult> startMqttQr(String channel, String qimei, String guid, Instant deadline, String opId) {
        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("ct", 23);
        comm.put("cv", 0);
        comm.put("format", "json");
        comm.put("inCharset", "utf-8");
        comm.put("outCharset", "utf-8");
        comm.put("QIMEI36", qimei);
        Map<String, Object> param = Map.of("tmeAppID", QqMqttCodec.DEFAULT_APP_ID, "ct", ANDROID_CT, "cv", ANDROID_CV);
        return musicuCustom(comm, Map.of("User-Agent", List.of("QQMusic " + ANDROID_CV + "(android 14)")),
            "req", "music.login.LoginServer", "CreateQRCode", param)
            .flatMap(data -> {
                String qrcodeId = data.path("qrcodeID").asText("");
                String rawB64 = data.path("qrcode").asText("");
                int comma = rawB64.lastIndexOf(',');
                String b64 = comma >= 0 ? rawB64.substring(comma + 1) : rawB64;
                if (qrcodeId.isBlank() || b64.isBlank()) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR,
                        "QQ CreateQRCode response missing qrcodeID/qrcode"));
                }
                byte[] pngBytes = Base64.getDecoder().decode(b64.trim());
                String dataUrl = toVerifiedQrDataUrl(pngBytes, false);
                long expSec = data.path("expiresIn").asLong(QR_TTL.toSeconds());
                Instant realDeadline = earlier(deadline,
                    clock.now().plusSeconds(Math.clamp(expSec, 0, QR_TTL.toSeconds())));
                AtomicReference<Runnable> stopperRef = new AtomicReference<>();
                var session = registerMqttSession(opId, qrcodeId, channel, realDeadline, () -> {
                    Runnable s = stopperRef.get();
                    if (s != null) s.run();
                });
                Map<String, String> state = new LinkedHashMap<>(Map.of("channel", channel, "qrKey", qrcodeId, "qimei", qimei, "guid", guid));
                if (opId != null) state.put("reservationId", opId);
                AuthStartResult startResult = new AuthStartResult(
                    channel, qrcodeId, null, dataUrl, false, false, realDeadline, state,
                    "qqmusic".equals(channel) ? "请使用 QQ 音乐 App 扫码（MQTT 5.0）" : "请使用手机 QQ 扫码（MQTT 5.0）");
                if (mqttClient == null) {
                    return Mono.just(startResult);
                }
                String clientId = clock.now().toEpochMilli() + String.format("%04d", RANDOM.nextInt(10_000));
                return Mono.fromFuture(mqttClient.startListener(qrcodeId, clientId, session, realDeadline, stopperRef::set), true)
                    .timeout(Duration.between(clock.now(), realDeadline))
                    .map(stopper -> {
                        stopperRef.set(stopper);
                        if (!clock.now().isBefore(realDeadline) || !activeReservedQr(opId, session)) {
                            stopper.run();
                            throw goneQr();
                        }
                        return startResult;
                    })
                    .doOnCancel(() -> mqttSessions.closeSession(session))
                    .onErrorMap(err -> {
                        mqttSessions.closeSession(session);
                        if (!clock.now().isBefore(realDeadline) || !activeReservedQr(opId, session)) return goneQr();
                        return new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE,
                            "QQ MQTT 扫码通道握手失败，请手动选择登录通道后重试", err);
                    });
            });
    }

    private QqMqttSessionManager.LiveSession registerMqttSession(
        String opId, String qrcodeId, String channel, Instant deadline, Runnable onClose
    ) {
        synchronized (reservedQrs) {
            if (!clock.now().isBefore(deadline)) throw goneQr();
            ReservedQr reserved = opId == null ? null : reservedQrs.get(opId);
            if (opId != null && (reserved == null || reserved.canceled())) throw goneQr();
            var session = mqttSessions.register(opId, qrcodeId, channel, deadline, onClose);
            if (opId != null) reservedQrs.put(opId, new ReservedQr(deadline, session, false));
            return session;
        }
    }

    private boolean activeReservedQr(String opId, QqMqttSessionManager.LiveSession session) {
        if (opId == null) return true;
        synchronized (reservedQrs) {
            ReservedQr reserved = reservedQrs.get(opId);
            return reserved != null && !reserved.canceled() && reserved.session() == session;
        }
    }

    @Override
    public Mono<AuthPollResult> pollAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String channel = normalizeChannel(flowId);
        if ("qq".equals(channel) || "qqmusic".equals(channel)) {
            String reservationId = sessionState.get("reservationId");
            String qrKey = sessionState.getOrDefault("qrKey", "");
            return Mono.just(mqttSessions.find(reservationId, qrKey)
                .filter(s -> channel.equals(s.flowId()) && activeReservedQr(reservationId, s))
                .map(s -> s.snapshot(clock.now()))
                .orElseGet(() -> new AuthPollResult(PollState.CHANNEL_UNAVAILABLE, "no_live_socket", "mqtt_session_missing",
                    "MQTT 扫码会话已结束，请重新选择通道并刷新二维码（qqmusic 与 ptlogin/wechat 非等价通道，不会自动切换）",
                    "Missing local MQTT session", null, null, true, Map.of(), Map.of())));
        }
        if ("wechat".equals(channel)) {
            String uuid = sessionState.getOrDefault("uuid", "");
            if (uuid.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.GONE, "Missing WeChat QR uuid"));
            }
            String last = sessionState.get("lastCode");
            String url = WECHAT_POLL_URL + "?uuid=" + enc(uuid)
                + (last != null && !last.isBlank() ? "&last=" + enc(last) : "")
                + "&_=" + clock.now().toEpochMilli();
            return http.execute(SafeHttpClient.Request.get(url,
                Map.of("Referer", List.of("https://open.weixin.qq.com/"), "User-Agent", List.of(USER_AGENT)), null))
                .map(resp -> {
                    Matcher m = WECHAT_STATUS_RE.matcher(resp.bodyUtf8());
                    if (!m.find()) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "WeChat poll missing wx_errcode");
                    }
                    int code = Integer.parseInt(m.group(1));
                    String wxCode = m.group(2);
                    return switch (code) {
                        case 408 -> new AuthPollResult(PollState.WAITING, "408", null, null, "等待微信扫码", null, null, false, Map.of(), Map.of());
                        case 404 -> new AuthPollResult(PollState.SCANNED, "404", null, null, "已扫码，请在微信端确认",
                            null, null, false, Map.of("lastCode", "404"), Map.of());
                        case 405 -> new AuthPollResult(PollState.CONFIRMED, "405", null, null, "微信已授权，正在换取凭据",
                            null, null, false, Map.of("wxCode", wxCode), Map.of());
                        case 402 -> new AuthPollResult(PollState.EXPIRED, "402", "qr_expired", "微信二维码已过期，请刷新",
                            "Expired", null, null, false, Map.of(), Map.of());
                        case 403 -> new AuthPollResult(PollState.REJECTED, "403", "refused", "已取消微信授权",
                            "Refused", null, null, false, Map.of(), Map.of());
                        default -> new AuthPollResult(PollState.TRANSIENT_ERROR, String.valueOf(code), "wx_unknown",
                            "微信扫码返回未知状态 (" + code + ")", "Unknown wx_errcode", null, null, true, Map.of(), Map.of());
                    };
                })
                .onErrorResume(MusicException.class, e -> e.errorCode() == MusicErrorCode.TIMEOUT
                    ? Mono.just(new AuthPollResult(PollState.WAITING, "408", null, null, "等待微信扫码", null, null, false, Map.of(), Map.of()))
                    : Mono.error(e));
        }
        if ("ptlogin".equals(channel)) {
            String qrsig = sessionState.getOrDefault("qrsig", "");
            if (!PT_COOKIE_VAL.matcher(qrsig).matches()) {
                return Mono.error(new MusicException(MusicErrorCode.GONE, "Missing or invalid ptlogin qrsig"));
            }
            String url = PTLOGIN_HOST + "/ssl/ptqrlogin?u1=" + enc(LOGIN_JUMP_URL)
                + "&from_ui=1&aid=" + PTLOGIN_APP_ID + "&daid=383&pt_3rd_aid=" + CONNECT_CLIENT_ID
                + "&ptqrtoken=" + hash33(qrsig, 0);
            return http.execute(SafeHttpClient.Request.get(url,
                Map.of("Cookie", List.of("qrsig=" + qrsig), "User-Agent", List.of(USER_AGENT)), null))
                .map(resp -> {
                    List<String> args = parsePtuiCallback(resp.bodyUtf8());
                    int code = Integer.parseInt(args.get(0));
                    return switch (code) {
                        case 66 -> new AuthPollResult(PollState.WAITING, "66", null, null, "等待手机 QQ 扫码", null, null, false, Map.of(), Map.of());
                        case 67 -> new AuthPollResult(PollState.SCANNED, "67", null, null, "已扫码，请在手机 QQ 确认", null, null, false, Map.of(), Map.of());
                        case 65 -> new AuthPollResult(PollState.EXPIRED, "65", "qr_expired", "二维码已过期，请刷新", "Expired", null, null, false, Map.of(), Map.of());
                        case 0 -> {
                            URI sigUri = requireTrustedUrl(args.get(2), "ssl.ptlogin2.graph.qq.com", "/check_sig");
                            yield new AuthPollResult(PollState.CONFIRMED, "0", null, null, "手机 QQ 已确认，正在换取凭据",
                                args.size() > 5 && !args.get(5).isBlank() ? args.get(5) : null, null, false,
                                Map.of("checkSigUrl", sigUri.toString()), Map.of());
                        }
                        default -> new AuthPollResult(PollState.REJECTED, String.valueOf(code), "ptlogin_rejected",
                            "手机 QQ 扫码未通过 (" + code + ")", args.get(4), null, null, true, Map.of(), Map.of());
                    };
                });
        }
        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported QQ auth flow: " + flowId));
    }

    @Override
    public Mono<AuthConfirmResult> confirmAuth(
        String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String channel = normalizeChannel(flowId);
        String qimei = sessionState.getOrDefault("qimei", deviceFields.getOrDefault("qimei", randomHex(36)));
        String guid = sessionState.getOrDefault("guid", deviceFields.getOrDefault("guid", "10000"));

        // 仅消费服务端已核验写入的 sessionState，严禁接受客户端 input 注入任意 uin/musickey
        if ("qq".equals(channel) || "qqmusic".equals(channel)) {
            String mqttUin = sessionState.getOrDefault("mqttUin", "").trim();
            String mqttToken = sessionState.getOrDefault("mqttToken", "").trim();
            String qrKey = sessionState.getOrDefault("qrKey", "").trim();
            if (mqttUin.isBlank() || mqttToken.isBlank() || qrKey.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "QQ MQTT QR login not yet confirmed"));
            }
            int accountLoginType = ("qqmusic".equals(channel) && "1".equals(sessionState.get("mqttLoginType"))) ? 1 : 6;
            return exchangeMqttCredential(channel, qrKey, mqttUin, mqttToken, accountLoginType,
                sessionState.get("nickname"), sessionState.get("avatarUrl"), qimei, guid)
                .onErrorMap(QqMusicuException.class, QqMusicuException::withUpstreamCode);
        }

        if ("wechat".equals(channel)) {
            String wxCode = sessionState.getOrDefault("wxCode", "");
            if (wxCode.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "WeChat QR login not yet confirmed"));
            }
            Map<String, Object> comm = new LinkedHashMap<>();
            comm.put("ct", ANDROID_CT);
            comm.put("cv", ANDROID_CV);
            comm.put("tmeLoginType", 1);
            comm.put("QIMEI36", qimei);
            comm.put("format", "json");
            return musicuCustom(comm, Map.of("User-Agent", List.of("QQMusic " + ANDROID_CV + "(android 14)")),
                "req", "music.login.LoginServer", "Login", Map.of("code", wxCode, "strAppid", WECHAT_APP_ID))
                .map(d -> parseExchangedCredential("wechat", d, qimei, guid))
                .flatMap(this::validateWechatCredential)
                .onErrorMap(QqMusicuException.class, QqMusicuException::withUpstreamCode);
        }

        if ("ptlogin".equals(channel)) {
            String checkSigUrl = sessionState.getOrDefault("checkSigUrl", "");
            if (checkSigUrl.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "QQ ptlogin QR not yet confirmed"));
            }
            return exchangePtloginCredential(checkSigUrl, qimei, guid)
                .onErrorMap(QqMusicuException.class, QqMusicuException::withUpstreamCode);
        }

        return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "QQ login not yet confirmed"));
    }

    private Mono<AuthConfirmResult> exchangePtloginCredential(String checkSigUrl, String qimei, String guid) {
        URI sigUri = requireTrustedUrl(checkSigUrl, "ssl.ptlogin2.graph.qq.com", "/check_sig");
        return http.execute(SafeHttpClient.Request.get(sigUri.toString(), Map.of("User-Agent", List.of(USER_AGENT)), null))
            .flatMap(checked -> {
                if (checked.status() != 302) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "ptlogin check_sig did not redirect"));
                }
                String loc = firstHeader(checked, "Location");
                URI jumpUri = requireTrustedUrl(loc, "graph.qq.com", "/oauth2.0/login_jump");
                String pUin = extractCookie(checked, "p_uin");
                String pSkey = extractCookie(checked, "p_skey");
                String ptOauth = extractCookie(checked, "pt_oauth_token");
                if (pUin == null || pSkey == null || ptOauth == null) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "ptlogin missing graph.qq.com cookies"));
                }
                // 中间 QQ 全局 Cookie 仅限本次内存交换，用完即丢，绝不落库！
                String graphCookie = "p_uin=" + pUin + "; p_skey=" + pSkey + "; pt_oauth_token=" + ptOauth;
                return http.execute(SafeHttpClient.Request.get(jumpUri.toString(), Map.of("User-Agent", List.of(USER_AGENT)), null))
                    .flatMap(jumped -> {
                        if (jumped.status() != 200) {
                            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "ptlogin login_jump HTTP " + jumped.status()));
                        }
                        String state = randomHex(32);
                        String form = "response_type=code&client_id=" + CONNECT_CLIENT_ID
                            + "&redirect_uri=" + enc(PT_REDIRECT_URL)
                            + "&scope=" + enc("get_user_info,get_app_friends")
                            + "&state=" + state
                            + "&switch=&from_ptlogin=1&src=1&update_auth=1&openapi=1010_1030"
                            + "&g_tk=" + hash33(pSkey, 5381)
                            + "&auth_time=" + clock.now().toEpochMilli()
                            + "&ui=" + UUID.randomUUID();
                        Map<String, List<String>> authHeaders = Map.of(
                            "Cookie", List.of(graphCookie),
                            "Content-Type", List.of("application/x-www-form-urlencoded"),
                            "User-Agent", List.of(USER_AGENT));
                        return http.execute(SafeHttpClient.Request.post(AUTHORIZE_URL, authHeaders,
                            form.getBytes(StandardCharsets.UTF_8), null))
                            .flatMap(authResp -> {
                                if (authResp.status() != 302) {
                                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "ptlogin authorize did not redirect"));
                                }
                                URI back = requireTrustedUrl(firstHeader(authResp, "Location"), "y.qq.com", "/portal/wx_redirect.html");
                                Map<String, String> qp = parseQuerySingle(back.getRawQuery());
                                String code = qp.getOrDefault("code", "");
                                String retState = qp.getOrDefault("state", "");
                                if (!code.matches("^[A-F0-9]{32}$") || !state.equals(retState)) {
                                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "ptlogin invalid authorization code or state"));
                                }
                                Map<String, Object> comm = Map.of("g_tk", 5381, "platform", "yqq", "ct", 24, "cv", 0);
                                return musicuCustom(comm, Map.of("Content-Type", List.of("application/x-www-form-urlencoded"),
                                    "User-Agent", List.of(USER_AGENT)),
                                    "req", "QQConnectLogin.LoginServer", "QQLogin", Map.of("code", code))
                                    .map(d -> parseExchangedCredential("ptlogin", d, qimei, guid));
                            });
                    });
            });
    }

    /**
     * 对齐 {@code qq-music-api@3.3.9} {@code qrService.ts:345} / {@code credentialWire.ts:65}：
     * MQTT cookies 事件携带的是中间换票 token，按通道完成 {@code music.login.LoginServer.Login} 换票；
     * {@code qqmusic} 通道用 {@link java.math.BigInteger} 保持 19 位微信账号整数字面量不失真；
     * 若换票 RPC 失败，仅在直连 {@code getProfile} 校验通过后才回退直用，绝不落库未经上游证明的凭据。
     */
    private Mono<AuthConfirmResult> exchangeMqttCredential(
        String channel, String qrcodeId, String musicid, String mqttToken, int accountLoginType,
        String hintNick, String hintAvatar, String qimei, String guid
    ) {
        Object idLiteral;
        if (musicid.matches("^\\d{1,19}$")) {
            idLiteral = "qqmusic".equals(channel)
                ? new java.math.BigInteger(musicid)
                : Long.parseLong(musicid.length() > 15 ? String.valueOf((long) Double.parseDouble(musicid)) : musicid);
        } else {
            idLiteral = musicid;
        }
        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("ct", ANDROID_CT);
        comm.put("cv", ANDROID_CV);
        comm.put("tmeLoginType", 6);
        comm.put("QIMEI36", qimei);
        comm.put("format", "json");
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("musicid", idLiteral);
        param.put("qrCodeID", qrcodeId);
        param.put("token", mqttToken);
        return musicuCustom(comm, Map.of("User-Agent", List.of("QQMusic " + ANDROID_CV + "(android 14)")),
            "req", "music.login.LoginServer", "Login", param)
            .map(d -> parseExchangedCredential(channel, d, accountLoginType, hintNick, hintAvatar, qimei, guid))
            .onErrorResume(exchangeErr -> {
                Map<String, String> candidateCreds = Map.of(
                    "uin", musicid, "musickey", mqttToken, "loginType", String.valueOf(accountLoginType));
                CallerContext probeCtx = CallerContext.user("pending", "pending", null, null, null,
                    candidateCreds, Map.of("qimei", qimei, "guid", guid));
                return readVerifiedProfile(probeCtx, musicid)
                    .map(prof -> buildConfirmResult(channel, musicid, mqttToken,
                        firstNonBlank(prof.nickname(), hintNick),
                        firstNonBlankOrNull(prof.avatarUrl(), hintAvatar),
                        accountLoginType, qimei, guid))
                    .onErrorMap(verifyErr -> exchangeErr instanceof MusicException me ? me
                        : new MusicException(MusicErrorCode.AUTH_EXPIRED, "QQ MQTT credential exchange failed", exchangeErr));
            });
    }

    private Mono<AuthConfirmResult> validateWechatCredential(AuthConfirmResult result) {
        CallerContext ctx = CallerContext.user(null, null, null, null, null,
            result.credentialFields(), result.deviceFields());
        return readVerifiedProfile(ctx, result.accountId()).thenReturn(result)
            .onErrorResume(MusicException.class, error -> {
                if (error.errorCode() != MusicErrorCode.REBIND_REQUIRED) return Mono.error(error);
                return refreshCredentials(ctx).flatMap(refresh -> {
                    if (!refresh.refreshed()) return Mono.error(error);
                    return Mono.just(new AuthConfirmResult(result.accountId(), result.profile(), refresh.updatedCredentialFields(),
                        result.deviceFields(), result.oneTimeRefreshToken(), result.supportsUpstreamRecovery(), refresh.nextExpiresAt()));
                });
            });
    }

    private AuthConfirmResult parseExchangedCredential(String channel, JsonNode d, String qimei, String guid) {
        int defaultLoginType = "wechat".equals(channel) ? 1 : 6;
        return parseExchangedCredential(channel, d, defaultLoginType, null, null, qimei, guid);
    }

    private AuthConfirmResult parseExchangedCredential(
        String channel, JsonNode d, int defaultLoginType, String hintNick, String hintAvatar, String qimei, String guid
    ) {
        requireLibrarySuccess(d, false);
        String musickey = firstText(d, "musickey");
        String uin = credentialAccountId(d);
        if (musickey.isEmpty() || uin.isEmpty()) {
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "QQ credential exchange returned empty uin/musickey");
        }
        int loginType = d.path("loginType").asInt(defaultLoginType);
        String nick = firstNonBlank(firstText(d, "nick", "nickname"), hintNick, "QQ-" + uin);
        String avatar = firstNonBlankOrNull(firstText(d, "headimgurl", "avatarUrl"), hintAvatar);
        AuthConfirmResult confirmed = buildConfirmResult(channel, uin, musickey, nick, avatar, loginType, qimei, guid);
        Map<String, String> fields = new LinkedHashMap<>(confirmed.credentialFields());
        copyCredentialFields(d, fields);
        return new AuthConfirmResult(uin, confirmed.profile(), fields, confirmed.deviceFields(), true, false, credentialExpiry(d));
    }

    private static void copyCredentialFields(JsonNode data, Map<String, String> fields) {
        for (String field : List.of("refresh_key", "encryptUin", "openid", "unionid", "refresh_token")) {
            String value = firstText(data, field);
            if (!value.isEmpty()) fields.put(field, value);
        }
    }

    private static String credentialAccountId(JsonNode data) {
        for (String field : List.of("str_musicid", "musicid", "uin")) {
            String id = data.path(field).asText("").trim();
            if (isAccountId(id)) return id;
        }
        return "";
    }

    private static boolean isAccountId(String id) {
        return id.matches("[1-9][0-9]{0,18}");
    }

    private AuthConfirmResult buildConfirmResult(
        String channel, String uin, String musickey,
        String nickname, String avatarUrl, int loginType, String qimei, String guid
    ) {
        Map<String, String> creds = new LinkedHashMap<>();
        creds.put("uin", uin);
        creds.put("musickey", musickey);
        creds.put("channel", channel);
        creds.put("loginType", String.valueOf(loginType));
        UserProfile profile = new UserProfile(uin, nickname == null || nickname.isBlank() ? "QQ-" + uin : nickname,
            upgradeHttps(avatarUrl), false, Map.of("channel", channel, "loginType", String.valueOf(loginType)));
        return new AuthConfirmResult(
            uin, profile, creds, Map.of("qimei", qimei, "guid", guid),
            true, false, clock.now().plus(Duration.ofDays(3)));
    }

    @Override
    public boolean supportsCredentialRefresh() {
        return true;
    }

    @Override
    public Mono<RefreshResult> refreshCredentials(CallerContext ctx) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            String refreshKey = ctx.credentials().getOrDefault("refresh_key", "");
            if (refreshKey.isBlank()) return Mono.just(refreshRequiresBinding("Missing QQ refresh key"));
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("str_musicid", uin);
            input.put("musickey", ctx.credentials().get("musickey"));
            input.put("refresh_key", refreshKey);
            input.put("loginMode", 2);
            for (String field : List.of("openid", "unionid", "refresh_token")) {
                input.put(field, ctx.credentials().getOrDefault(field, ""));
            }
            return accountMusicu(ctx, uin, "music.login.LoginServer", "Login", input).map(data -> {
                String nextKey = firstText(data, "musickey");
                String account = credentialAccountId(data);
                if (nextKey.isEmpty()) return refreshRequiresBinding("QQ credential refresh was rejected");
                if (!account.isEmpty() && !account.equals(uin)) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ credential refresh returned a different account");
                }
                Map<String, String> updated = new LinkedHashMap<>(ctx.credentials());
                updated.put("musickey", nextKey);
                copyCredentialFields(data, updated);
                return new RefreshResult(true, false, updated, credentialExpiry(data), "Refreshed");
            });
        }).onErrorResume(MusicException.class, error -> error.errorCode() == MusicErrorCode.REBIND_REQUIRED
            ? Mono.just(refreshRequiresBinding("QQ credential was rejected")) : Mono.error(error));
    }

    private static RefreshResult refreshRequiresBinding(String message) {
        return new RefreshResult(false, true, Map.of(), null, message);
    }

    private java.time.Instant credentialExpiry(JsonNode data) {
        var now = clock.now();
        long created = playbackInteger(data.path("musickeyCreateTime"));
        long lifetime = playbackInteger(data.path("keyExpiresIn"));
        if (created <= 0 || lifetime <= 0 || created > Long.MAX_VALUE - lifetime) return now.plus(Duration.ofDays(1));
        long ttl = created + lifetime - now.getEpochSecond();
        return now.plusSeconds(Math.max(3600, Math.min(7 * 86400, ttl)));
    }

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return readVerifiedProfile(ctx, uin)
                .flatMap(profile -> fillPublicProfileFields(ctx, uin, profile))
                .flatMap(profile -> enrichVip(ctx, uin, profile));
        });
    }

    private Mono<UserProfile> readVerifiedProfile(CallerContext ctx, String uin) {
        return musicuCustom(androidMusicuComm(ctx, uin), androidMusicuHeaders(ctx), "req",
            "music.UserInfo.userInfoServer", "GetLoginUserInfo", Map.of())
            .map(data -> verifiedProfile(uin, data));
    }

    private static UserProfile verifiedProfile(String uin, JsonNode data) {
        requireLibrarySuccess(data, false);
        JsonNode info = data.path("info");
        if (!info.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ did not return an authenticated profile");
        }
        String returned = firstNonBlank(credentialAccountId(info), credentialAccountId(data));
        if (!returned.isEmpty() && !uin.equals(returned)) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different account profile");
        }
        String nick = firstNonBlank(firstText(info, "nick", "nickname", "name", "userName"),
            firstText(data, "nick", "nickname", "name", "userName"));
        String avatar = upgradeHttps(firstNonBlankOrNull(firstText(info, "logo", "headurl", "headpic"),
            firstText(data, "logo", "headurl", "headpic", "avatarUrl")));
        boolean vip = firstCount(info.path("vip"), info.path("is_vip"), data.path("vip"), data.path("is_vip")) > 0;
        return new UserProfile(uin, nick, avatar, vip, Map.of());
    }

    private Mono<UserProfile> fillPublicProfileFields(CallerContext ctx, String uin, UserProfile profile) {
        if (!profile.nickname().isBlank() && profile.avatarUrl() != null) return Mono.just(profile);
        return fetchProfileHomepage(ctx, uin)
            .defaultIfEmpty(new UserProfile(uin, "", null, false, Map.of()))
            .onErrorReturn(err -> !(err instanceof MusicException me && me.errorCode() == MusicErrorCode.PROTOCOL_ERROR),
                new UserProfile(uin, "", null, false, Map.of()))
            .map(home -> new UserProfile(uin, firstNonBlank(profile.nickname(), home.nickname(), "QQ-" + uin),
                firstNonBlankOrNull(profile.avatarUrl(), home.avatarUrl()), profile.vip() || home.vip(), profile.extras()));
    }

    private Mono<UserProfile> enrichVip(CallerContext ctx, String uin, UserProfile profile) {
        return Mono.defer(() -> accountMusicu(ctx, uin, "userInfo.VipQueryServer", "SRFVipQuery_V2",
                Map.of("uin_list", List.of(uin))))
            .map(data -> {
                JsonNode flags = data.path("infoMap").path(uin);
                int huge = countOf(flags.path("HugeVip"));
                int green = countOf(flags.path("iVipFlag"));
                int level = huge == 1 ? 2 : huge == 0 && (green == 0 || green == 1) ? green : -1;
                return level < 0 ? profile : new UserProfile(profile.accountId(), profile.nickname(), profile.avatarUrl(),
                    level > 0, Map.of("vipType", Integer.toString(level)));
            })
            .timeout(Duration.ofSeconds(3))
            .onErrorReturn(profile);
    }

    @Override
    public Mono<Void> logoutUpstream(CallerContext ctx) {
        return Mono.fromRunnable(() -> {
            synchronized (fmPages) {
                fmPages.remove(new FmBinding(ctx.ownerKey(), ctx.bindingId(), ctx.credentials().get("uin")));
            }
            explore.clearBinding(ctx);
        });
    }

    private Mono<UserProfile> fetchProfileHomepage(CallerContext ctx, String uin) {
        return requestProfileHomepage(ctx, uin)
            .map(resp -> {
                if (resp.status() != 200) {
                    return new UserProfile(uin, "", null, false, Map.of());
                }
                try {
                    JsonNode root = MAPPER.readTree(resp.bodyUtf8());
                    if (root.path("code").asInt(-1) != 0) {
                        return new UserProfile(uin, "", null, false, Map.of());
                    }
                    JsonNode creator = root.path("data").path("creator");
                    String returned = credentialAccountId(creator);
                    if ((!returned.isEmpty() && !returned.equals(uin))
                        || creator.hasNonNull("ishost") && !upstreamFlag(creator.path("ishost"))) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ homepage belongs to a different account");
                    }
                    String nick = creator.path("nick").asText("").trim();
                    String avatar = upgradeHttps(creator.path("headpic").asText(null));
                    boolean vip = creator.path("vip").asInt(0) > 0
                        || creator.path("is_vip").asInt(0) > 0
                        || creator.path("vipinfo").path("is_vip").asInt(0) > 0;
                    return new UserProfile(uin, nick, avatar, vip, Map.of());
                } catch (IOException e) {
                    return new UserProfile(uin, "", null, false, Map.of());
                }
            });
    }

    private Mono<SafeHttpClient.Response> requestProfileHomepage(CallerContext ctx, String uin) {
        String musickey = ctx.credentials().getOrDefault("musickey", "");
        int gtk = hash33(musickey, 5381);
        String url = "https://c6.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg"
            + "?g_tk=" + gtk + "&g_tk_new_20200303=" + gtk
            + "&format=json&inCharset=utf-8&outCharset=utf-8&notice=0&cid=205360838&needNewCode=0"
            + "&ct=20&cv=2276&platform=yqq.json&uin=" + enc(uin) + "&loginUin=" + enc(uin)
            + "&hostUin=0&userid=" + enc(uin)
            + "&reqfrom=1&reqtype=0";
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Referer", List.of("https://y.qq.com/"));
        headers.put("User-Agent", List.of(USER_AGENT));
        if (!musickey.isBlank()) {
            headers.put("Cookie", List.of(credentialCookie(ctx)));
        }
        return http.execute(SafeHttpClient.Request.get(url, headers, null));
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return readOwnedPlaylists(ctx, uin).flatMap(rows -> {
                var playlists = new LinkedHashMap<String, PlaylistSummary>();
                appendAccountPlaylists(playlists, rows, uin, true);
                return favoritePlaylistPages(ctx, uin)
                    .doOnNext(page -> appendAccountPlaylists(playlists, page.rows(), uin, false))
                    .then(Mono.fromSupplier(() -> List.copyOf(playlists.values())));
            });
        });
    }

    @Override
    public Mono<PageResult<PlaylistSummary>> getUserPlaylistPage(CallerContext ctx, int offset, int limit) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            int safeOffset = Math.max(0, offset);
            int pageSize = Math.max(1, Math.min(LIBRARY_PAGE_SIZE, limit));
            return readOwnedPlaylists(ctx, uin).flatMap(rows -> {
                int ownedEnd = Math.min(rows.size(), nextOffset(safeOffset, pageSize));
                var page = new LinkedHashMap<String, PlaylistSummary>();
                for (int i = safeOffset; i < ownedEnd; i++) {
                    appendAccountPlaylist(page, rows.path(i), uin, true);
                }
                if (ownedEnd < rows.size()) {
                    return Mono.just(new PageResult<>(List.copyOf(page.values()), safeOffset, pageSize, -1, true, ownedEnd));
                }
                int ownedConsumed = Math.max(0, ownedEnd - safeOffset);
                int favoriteOffset = Math.max(0, safeOffset - rows.size());
                int remaining = pageSize - ownedConsumed;
                var ownedIds = new LinkedHashSet<Long>();
                rows.forEach(row -> ownedIds.add(playlistTid(row)));
                return ownEncryptedUin(ctx, uin)
                    .flatMap(encryptedUin -> readFavoritePlaylists(ctx, uin, encryptedUin, favoriteOffset, Math.max(1, remaining)))
                    .map(favorites -> {
                        boolean hasMore = favorites.hasMore() || (remaining == 0 && !favorites.rows().isEmpty());
                        int consumed = ownedConsumed;
                        if (remaining > 0) {
                            consumed += favorites.rows().size();
                            for (JsonNode row : favorites.rows()) {
                                if (!ownedIds.contains(playlistTid(row))) appendAccountPlaylist(page, row, uin, false);
                            }
                        }
                        int total = favorites.total() >= 0 ? nextOffset(rows.size(), favorites.total()) : -1;
                        return new PageResult<>(List.copyOf(page.values()), safeOffset, pageSize, total,
                            hasMore, nextOffset(safeOffset, consumed));
                    });
            });
        });
    }

    private Mono<JsonNode> readOwnedPlaylists(CallerContext ctx, String uin) {
        return accountMusicu(ctx, uin, "music.musicasset.PlaylistBaseRead", "GetPlaylistByUin", Map.of("uin", uin))
            .map(data -> requireArray(data, "v_playlist"));
    }

    private Flux<RawPlaylistPage> favoritePlaylistPages(CallerContext ctx, String uin) {
        return ownEncryptedUin(ctx, uin).flatMapMany(encryptedUin -> Flux.defer(() -> {
            Set<Long> seen = new LinkedHashSet<>();
            return readFavoritePlaylists(ctx, uin, encryptedUin, 0, LIBRARY_PAGE_SIZE)
                .expand(page -> {
                    if (!page.hasMore()) return Mono.empty();
                    if (page.nextOffset() >= LIBRARY_PLAYLIST_LIMIT) {
                        return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ favorite playlist read reached its limit"));
                    }
                    return readFavoritePlaylists(ctx, uin, encryptedUin, page.nextOffset(), LIBRARY_PAGE_SIZE);
                })
                .doOnNext(page -> {
                    boolean fresh = false;
                    for (JsonNode row : page.rows()) {
                        long tid = playlistTid(row);
                        if (tid == 0 || seen.add(tid)) fresh = true;
                    }
                    if (!page.rows().isEmpty() && !fresh) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ repeated a favorite playlist page");
                    }
                });
        }));
    }

    private Mono<RawPlaylistPage> readFavoritePlaylists(
        CallerContext ctx, String uin, String encryptedUin, int offset, int limit
    ) {
        return accountMusicu(ctx, uin, PLAYLIST_FAVORITE_READ, "CgiGetPlaylistFavInfo",
            Map.of("uin", encryptedUin, "offset", offset, "size", limit))
            .map(data -> {
                JsonNode rows = data.path("v_list");
                int total = countOf(data.path("total"));
                boolean indicated = upstreamFlag(data.path("hasmore"));
                if (!rows.isArray()) {
                    if ((rows.isMissingNode() || rows.isNull()) && total == 0 && !indicated) {
                        rows = MAPPER.createArrayNode();
                    } else {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ favorite playlists are missing");
                    }
                }
                JsonNode failed = data.path("v_failTids");
                if (!failed.isMissingNode() && !failed.isNull() && (!failed.isArray() || !failed.isEmpty())) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ could not read some favorite playlists");
                }
                if (rows.size() > limit) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ favorite playlist page exceeds the requested size");
                }
                int next = nextOffset(offset, rows.size());
                boolean more = indicated || (total >= 0 && next < total);
                if (more && rows.isEmpty()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ favorite playlist page did not advance");
                }
                return new RawPlaylistPage(rows, next, total, more);
            });
    }

    private record RawPlaylistPage(JsonNode rows, int nextOffset, int total, boolean hasMore) {
    }

    private static void appendAccountPlaylists(
        Map<String, PlaylistSummary> playlists, JsonNode rows, String uin, boolean owned
    ) {
        rows.forEach(row -> appendAccountPlaylist(playlists, row, uin, owned));
    }

    private static void appendAccountPlaylist(
        Map<String, PlaylistSummary> playlists, JsonNode row, String uin, boolean owned
    ) {
        PlaylistSummary summary = accountPlaylist(row, uin, owned);
        if (summary != null) playlists.putIfAbsent(summary.ref().itemId(), summary);
    }

    static PlaylistSummary accountPlaylist(JsonNode row, String uin, boolean owned) {
        if (owned && !isPlaylistOwner(row, uin)) return null;
        long tid = owned ? positivePlaylistId(row.path("tid").asText()) : playlistTid(row);
        boolean liked = owned && countOf(row.path("dirId")) == LIKED_DIRECTORY;
        if (tid == 0 && !liked) return null;
        String title = firstNonBlank(row.path("dirName").asText(""), row.path("title").asText(""),
            row.path("dissname").asText(""), row.path("name").asText(""), row.path("dissName").asText(""));
        if (title.isEmpty() && !liked) return null;
        String cover = upgradeHttps(firstNonBlankOrNull(row.path("picUrl").asText(null), row.path("logo").asText(null),
            row.path("picurl").asText(null), row.path("albumPicUrl").asText(null),
            row.path("imgurl").asText(null), row.path("coverUrl").asText(null), row.path("cover").asText(null)));
        int visibility = firstCount(row.path("dirShow"), row.path("dir_show"));
        int trackCount = firstCount(row.path("songNum"), row.path("songnum"), row.path("song_count"), row.path("song_cnt"));
        Long updatedAt = owned && (!liked || trackCount > 0) ? epochMillis(row.path("updateTime")) : null;
        PlaylistKind kind;
        if (liked) kind = PlaylistKind.LIKED;
        else if (owned) kind = ordinaryDirectory(row) > 0 ? PlaylistKind.OWNED_ORDINARY : PlaylistKind.OWNED_SYSTEM;
        else kind = isOfficialFavorite(row) ? PlaylistKind.ALGORITHMIC : null;
        return new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST,
            tid != 0 ? Long.toString(tid) : LIKED_PLAYLIST_REF),
            title.isEmpty() ? "我喜欢" : title, cleanQqDescription(firstText(row, "desc", "description", "subtitle")),
            cover, coverProxyRefForUrl(cover),
            firstNonBlank(row.path("nickname").asText(""), row.path("creator").path("nick").asText(""),
                row.path("creator").path("name").asText("")),
            owned ? uin : firstNonBlank(row.path("hostUin").asText(""), row.path("creator").path("uin").asText(""),
                row.path("uin").asText("")),
            trackCount, owned, liked || (visibility >= 0 && visibility != 1),
            updatedAt == null ? "" : row.path("updateTime").asText(""),
            new CollectionMetadata(trackCount < 0 ? null : trackCount, null, List.of(), null,
                firstLongCount(row.path("play_cnt"), row.path("listennum"), row.path("visitnum")), updatedAt, null,
                liked ? true : null, null), kind);
    }

    private static JsonNode findOwnedPlaylist(JsonNode rows, long tid, String uin) {
        JsonNode match = null;
        for (JsonNode row : rows) {
            boolean matches = tid == 0 ? countOf(row.path("dirId")) == LIKED_DIRECTORY
                : positivePlaylistId(row.path("tid").asText()) == tid;
            if (!matches) continue;
            if (match != null || !isPlaylistOwner(row, uin)) {
                throw new MusicException(MusicErrorCode.FORBIDDEN, "QQ could not establish playlist ownership");
            }
            match = row;
        }
        return match;
    }

    private static boolean isPlaylistOwner(JsonNode row, String uin) {
        return !row.has("uin") || uin.equals(row.path("uin").asText());
    }

    private static boolean isOfficialFavorite(JsonNode row) {
        int type = countOf(row.path("dirType"));
        return type == 2 || type == 3;
    }

    private static long playlistTid(JsonNode row) {
        for (String field : List.of("tid", "dissid", "disstid", "id")) {
            long tid = positivePlaylistId(row.path(field).asText());
            if (tid > 0) return tid;
        }
        return 0;
    }

    private static long requirePlaylistTid(String id) {
        long tid = positivePlaylistId(id);
        if (tid == 0) throw new MusicException(MusicErrorCode.INVALID_REF, "QQ playlist requires a global numeric tid");
        return tid;
    }

    static long positivePlaylistId(String id) {
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) return 0;
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        return getLikedTracks(ctx).map(LikedTracks::ids);
    }

    @Override
    public Mono<LikedTracks> getLikedTracks(CallerContext ctx) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return ownEncryptedUin(ctx, uin).flatMapMany(encryptedUin ->
                readLikedTrackPage(ctx, uin, encryptedUin, 0).expand(page -> {
                    if (!page.hasMore() || page.nextOffset() >= LIKED_TRACK_LIMIT) return Mono.empty();
                    return readLikedTrackPage(ctx, uin, encryptedUin, page.nextOffset())
                        .map(next -> {
                            if (!next.rows().isEmpty() && next.rows().equals(page.rows())) {
                                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ repeated a liked-song page");
                            }
                            return next;
                        });
                }))
                .collect(LikedTrackScan::new, (scan, page) -> {
                    for (JsonNode row : page.rows()) {
                        String mid = firstValidMid(row, "mid", "songmid", "qqMid");
                        if (!mid.isEmpty()) {
                            scan.ids.add(mid);
                            rememberSongNumber(mid, songNumber(row));
                        } else {
                            scan.missingMid = true;
                        }
                    }
                    scan.complete = !page.hasMore()
                        && (page.total() >= 0 || page.rows().size() < LIBRARY_PAGE_SIZE);
                })
                .map(scan -> new LikedTracks(scan.ids, scan.complete && !scan.missingMid));
        });
    }

    private static final class LikedTrackScan {
        private final Set<String> ids = new LinkedHashSet<>();
        private boolean missingMid;
        private boolean complete;
    }

    private Mono<String> ownEncryptedUin(CallerContext ctx, String uin) {
        String stored = ctx.credentials().getOrDefault("encryptUin", "");
        if (!stored.isBlank()) return Mono.just(stored);

        return requestProfileHomepage(ctx, uin)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Empty QQ account homepage response")))
            .map(response -> {
                JsonNode creator = libraryResponseData(response, null).path("creator");
                String encryptedUin = creator.path("encrypt_uin").asText("");
                String returned = credentialAccountId(creator);
                if (encryptedUin.isBlank() || (!returned.isEmpty() && !returned.equals(uin))
                    || (creator.hasNonNull("ishost") && !upstreamFlag(creator.path("ishost")))) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ account homepage is missing its encrypted UIN");
                }
                return encryptedUin;
            });
    }

    private Mono<LikedTrackPage> readLikedTrackPage(CallerContext ctx, String uin, String encryptedUin, int offset) {
        return readAccountDiss(ctx, uin, encryptedUin, 0, LIKED_DIRECTORY, offset,
            Math.min(LIBRARY_PAGE_SIZE, LIKED_TRACK_LIMIT - offset))
            .map(data -> {
                JsonNode rows = requireArray(data, "songlist");
                int nextOffset = nextOffset(offset, rows.size());
                int total = countOf(data.path("total_song_num"));
                boolean more = upstreamFlag(data.path("hasmore")) || nextOffset < total;
                if (more && rows.isEmpty()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ liked-song page did not advance");
                }
                return new LikedTrackPage(rows, nextOffset, total, more);
            });
    }

    @Override
    public Mono<Long> getLikedTrackCount(CallerContext ctx) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return ownEncryptedUin(ctx, uin).flatMap(encryptedUin -> readLikedTrackPage(ctx, uin, encryptedUin, 0))
                .map(page -> (long) page.total());
        });
    }

    @Override
    public Mono<Map<String, Boolean>> areTracksLiked(CallerContext ctx, List<String> trackIds) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return Flux.fromIterable(trackIds)
                .filter(mid -> TRACK_ID.matcher(mid).matches() && !mid.chars().allMatch(Character::isDigit))
                .distinct()
                .buffer(LIBRARY_PAGE_SIZE)
                .concatMap(mids -> readTrackLikeStates(ctx, uin, mids).map(states -> {
                    if (!states.isObject()) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ response is missing track like states");
                    }
                    var known = new LinkedHashMap<String, Boolean>();
                    for (String mid : mids) {
                        JsonNode state = states.path(mid);
                        if (state.isBoolean()) known.put(mid, state.booleanValue());
                    }
                    return known;
                }))
                .collect(LinkedHashMap<String, Boolean>::new, Map::putAll)
                .map(Map::copyOf);
        });
    }

    private Mono<JsonNode> readAccountDiss(
        CallerContext ctx, String uin, String encryptedUin, long tid, int dirId, int offset, int limit
    ) {
        return accountMusicu(ctx, uin, "music.srfDissInfo.DissInfo", "CgiGetDiss", Map.of(
            "disstid", tid, "dirid", dirId, "tag", true, "song_begin", offset, "song_num", limit,
            "userinfo", true, "orderlist", true, "enc_host_uin", encryptedUin));
    }

    Mono<JsonNode> accountMusicu(
        CallerContext ctx, String uin, String module, String method, Map<String, Object> param
    ) {
        return requestMusicu(androidMusicuComm(ctx, uin), androidMusicuHeaders(ctx), LIBRARY_RPC_KEY, module, method, param)
            .map(response -> libraryResponseData(response, LIBRARY_RPC_KEY));
    }

    static JsonNode requireArray(JsonNode data, String field) {
        JsonNode value = data.path(field);
        if (!value.isArray()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ response is missing array " + field);
        }
        return value;
    }

    static JsonNode optionalRows(JsonNode data, String field) {
        JsonNode value = data.path(field);
        return value.isNull() ? MAPPER.createArrayNode() : requireArray(data, field);
    }

    private static int firstCount(JsonNode... fields) {
        for (JsonNode field : fields) {
            int count = countOf(field);
            if (count >= 0) return count;
        }
        return -1;
    }

    private static int nextOffset(int offset, int count) {
        if (count > Integer.MAX_VALUE - offset) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "QQ page offset exceeds the supported range");
        }
        return offset + count;
    }

    private record LikedTrackPage(JsonNode rows, int nextOffset, int total, boolean hasMore) {
    }

    @Override
    public Mono<List<AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
        return getSavedAlbumPage(ctx, offset, limit).map(PageResult::items);
    }

    @Override
    public Mono<PageResult<AlbumSummary>> getSavedAlbumPage(CallerContext ctx, int offset, int limit) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            int safeOffset = Math.max(0, offset);
            int pageSize = Math.min(LIBRARY_PAGE_SIZE, limit == 0 ? 20 : Math.max(1, limit));
            // The profile-asset CGI takes an inclusive range and reqtype 2 selects collected albums.
            String url = FAVORITE_ASSET_URL + "?ct=20&cid=205360956&userid=" + enc(uin)
                + "&reqtype=2&sin=" + safeOffset + "&ein=" + ((long) safeOffset + pageSize - 1) + "&format=json";
            var headers = Map.of("Referer", List.of("https://y.qq.com/"), "User-Agent", List.of(USER_AGENT),
                "Cookie", List.of(credentialCookie(ctx)));
            return http.execute(SafeHttpClient.Request.get(url, headers, null))
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Empty QQ saved-album response")))
                .map(response -> {
                    JsonNode data = libraryResponseData(response, null);
                    JsonNode rows = data.path("albumlist");
                    int total = countOf(data.path("totalalbum"));
                    boolean upstreamHasMore = upstreamFlag(data.path("has_more"));
                    if (!rows.isArray()) {
                        if ((rows.isMissingNode() || rows.isNull()) && total <= safeOffset && !upstreamHasMore) {
                            return new PageResult<>(List.of(), safeOffset, pageSize, total, false, safeOffset);
                        }
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ saved-album response is missing albumlist");
                    }
                    int nextOffset = Math.addExact(safeOffset, rows.size());
                    boolean hasMore = !rows.isEmpty() && (upstreamHasMore || nextOffset < total);
                    List<AlbumSummary> albums = new ArrayList<>();
                    for (JsonNode row : rows) {
                        AlbumSummary album = mapSavedAlbum(row);
                        if (album != null) albums.add(album);
                    }
                    return new PageResult<>(albums, safeOffset, pageSize, total, hasMore, nextOffset);
                });
        });
    }

    private static AlbumSummary mapSavedAlbum(JsonNode row) {
        if ("playlist".equalsIgnoreCase(row.path("type").textValue()) || row.hasNonNull("tid")
            || row.hasNonNull("songmid")) return null;
        String mid = firstNonBlank(row.path("albumMID").textValue(), row.path("albummid").textValue(),
            row.path("albumMid").textValue(), row.path("mid").textValue()).trim();
        if (!VALID_ALBUM_MID.matcher(mid).matches() || mid.chars().allMatch(Character::isDigit)) return null;

        String cover = validateAllowedCoverUrl(firstNonBlank(row.path("coverUrl").textValue(),
            row.path("picUrl").textValue(), row.path("albumPic").textValue(), row.path("pic").textValue()));
        ResourceRef coverProxy = coverProxyRefForUrl(cover);
        if (coverProxy == null) {
            cover = String.format(COVER_TEMPLATE, mid);
            coverProxy = coverProxyRefForAlbumMid(mid);
        }
        String title = firstNonBlank(row.path("albumName").textValue(), row.path("albumname").textValue(),
            row.path("name").textValue(), row.path("title").textValue());
        return new AlbumSummary(new ResourceRef(ID, null, ResourceKind.ALBUM, mid), title, cover, coverProxy,
            albumPublishTime(row));
    }

    private static Long albumPublishTime(JsonNode row) {
        String date = firstNonBlank(row.path("publishDate").textValue(), row.path("publictime").textValue(),
            row.path("publish_date").textValue(), row.path("publish_time").textValue(), row.path("aDate").textValue(), row.path("release_time").textValue(),
            row.path("publishedAt").textValue());
        if (!date.isEmpty()) {
            try {
                return LocalDate.parse(date.trim()).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
            } catch (DateTimeParseException ignored) {
                // pubtime can still carry the release date.
            }
        }
        long seconds = playbackInteger(row.path("pubtime"));
        return seconds > 0 && seconds <= Long.MAX_VALUE / 1000 ? seconds * 1000 : null;
    }

    static String requireLibraryBinding(CallerContext ctx) {
        if (ctx.identityKind() != IdentityKind.USER) {
            throw new MusicException(MusicErrorCode.AUTH_REQUIRED, "QQ library requires an account binding");
        }
        String uin = ctx.credentials().getOrDefault("uin", "");
        if (!isAccountId(uin) || ctx.credentials().getOrDefault("musickey", "").isBlank()) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "QQ account binding is incomplete");
        }
        return uin;
    }

    private static JsonNode libraryResponseData(SafeHttpClient.Response response, String rpcKey) {
        JsonNode root = readQqObject(response);
        if (rpcKey != null) {
            checkMusicuCode(root, "code", false, false);
        }
        JsonNode result = rpcKey == null ? root : root.path(rpcKey);
        if (!result.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ library response is missing its RPC result");
        }
        requireLibrarySuccess(result, rpcKey == null);
        JsonNode data = result.path("data");
        if (!data.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ library response is missing data");
        }
        if (rpcKey != null && (data.hasNonNull("code") || data.hasNonNull("subcode"))) {
            requireLibrarySuccess(data, false);
        }
        return data;
    }

    private static void requireLibrarySuccess(JsonNode result, boolean cgi) {
        checkMusicuCode(result, "code", cgi, cgi);
        checkMusicuCode(result, "subcode", false, cgi);
    }

    static int countOf(JsonNode value) {
        long count = playbackInteger(value);
        return count >= 0 && count <= Integer.MAX_VALUE ? (int) count : -1;
    }

    private static boolean upstreamFlag(JsonNode value) {
        return "1".equals(value.asText()) || "true".equals(value.asText());
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return accountWrites.run(uin, () -> resolveCatalogSong(ctx, trackId).flatMap(song ->
                readTrackLikeStates(ctx, uin, List.of(song.mid())).flatMap(states -> {
                    if (requireSubscriptionState(states, song.mid()) == liked) return Mono.empty();
                    return writePlaylistTracks(ctx, uin, LIKED_DIRECTORY, List.of(song.id()), liked)
                        .flatMap(result -> {
                            int dirId = countOf(result.path("dirId"));
                            String tid = result.path("tid").asText("");
                            if (!(dirId == LIKED_DIRECTORY && positivePlaylistId(tid) > 0) && !unchangedPlaylistResult(result)) {
                                return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ liked-song write returned a different directory"));
                            }
                            return readTrackLikeStates(ctx, uin, List.of(song.mid()))
                                .flatMap(after -> confirmSubscription(after, song.mid(), liked));
                        });
                })));
        });
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            if (title == null || title.isBlank() || title.codePointCount(0, title.length()) > 20
                || title.codePoints().anyMatch(c -> c < 32 || c == 127)) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "QQ playlist titles need 1 to 20 characters"));
            }
            if (isPrivate) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "QQ playlist creation cannot confirm an explicit privacy setting"));
            }
            return accountWrites.run(uin, () -> accountMusicu(ctx, uin, PLAYLIST_BASE_WRITE, "AddPlaylist", Map.of("dirName", title))
                .map(QqProvider::playlistWriteResult)
                .flatMap(result -> {
                    long tid = positivePlaylistId(result.path("tid").asText());
                    int dirId = ordinaryDirectory(result);
                    if (tid == 0 || dirId == 0) {
                        return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ did not identify the created playlist"));
                    }
                    return readOwnedPlaylists(ctx, uin).map(rows -> {
                        JsonNode row = findOwnedPlaylist(rows, tid, uin);
                        PlaylistSummary created = row == null ? null : accountPlaylist(row, uin, true);
                        if (created == null || dirId != ordinaryDirectory(row) || !row.path("dirName").isTextual()) {
                            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ playlist creation could not be verified");
                        }
                        return created;
                    });
                }));
        });
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            long tid = requirePlaylistTid(playlistId);
            return accountWrites.run(uin, () -> requireEditablePlaylist(ctx, uin, tid).flatMap(dirId ->
                accountMusicu(ctx, uin, PLAYLIST_BASE_WRITE, "DelPlaylist", Map.of("dirId", dirId))
                    .map(QqProvider::playlistWriteResult)
                    .flatMap(result -> {
                        if (!samePlaylistResult(result, tid, dirId) || countOf(result.path("updateTime")) != 0) {
                            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ did not confirm playlist deletion"));
                        }
                        return readOwnedPlaylists(ctx, uin).doOnNext(rows -> {
                            for (JsonNode row : rows) {
                                if (positivePlaylistId(row.path("tid").asText()) == tid
                                    || countOf(row.path("dirId")) == dirId) {
                                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ playlist deletion could not be verified");
                                }
                            }
                        }).then();
                    })));
        });
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        return changePlaylistTracks(ctx, playlistId, trackIds, true);
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        return changePlaylistTracks(ctx, playlistId, trackIds, false);
    }

    private Mono<Void> changePlaylistTracks(CallerContext ctx, String playlistId, List<String> trackIds, boolean add) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            long tid = requirePlaylistTid(playlistId);
            if (trackIds == null || trackIds.isEmpty()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "QQ playlist changes require track IDs"));
            }
            return accountWrites.run(uin, () -> requireEditablePlaylist(ctx, uin, tid).flatMap(dirId ->
                Flux.fromIterable(new LinkedHashSet<>(trackIds))
                    .concatMap(id -> {
                        int numeric = songNumber(id);
                        return numeric != 0 ? Mono.just(numeric) : resolveCatalogSong(ctx, id).map(CatalogSong::id);
                    })
                    .distinct()
                    .collectList()
                    .flatMapMany(ids -> Flux.fromIterable(ids).buffer(LIBRARY_PAGE_SIZE))
                    .concatMap(ids -> writePlaylistTracks(ctx, uin, dirId, ids, add).flatMap(result -> {
                        if (samePlaylistResult(result, tid, dirId)) return Mono.empty();
                        if (!unchangedPlaylistResult(result)) {
                            return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned a different playlist after the write"));
                        }
                        return verifyTrackChange(ctx, uin, tid, dirId, ids, add);
                    }))
                    .then()));
        });
    }

    private Mono<Integer> requireEditablePlaylist(CallerContext ctx, String uin, long tid) {
        return readOwnedPlaylists(ctx, uin).map(rows -> {
            JsonNode row = findOwnedPlaylist(rows, tid, uin);
            int dirId = ordinaryDirectory(row);
            if (dirId == 0) {
                throw new MusicException(MusicErrorCode.FORBIDDEN, "Only owned ordinary QQ playlists can be changed");
            }
            for (JsonNode candidate : rows) {
                if (candidate != row && countOf(candidate.path("dirId")) == dirId) {
                    throw new MusicException(MusicErrorCode.FORBIDDEN, "QQ playlist directory was ambiguous");
                }
            }
            return dirId;
        });
    }

    private static int ordinaryDirectory(JsonNode row) {
        if (row == null) return 0;
        int dirId = countOf(row.path("dirId"));
        JsonNode type = row.path("dirType");
        return dirId > 0 && dirId < 200 && (type.isMissingNode() || (type.isIntegralNumber() && type.asInt() == 0))
            ? dirId : 0;
    }

    private Mono<CatalogSong> resolveCatalogSong(CallerContext ctx, String trackId) {
        return getSongDetail(ctx, trackId).map(track -> {
            String mid = trackMid(track);
            int id = songNumber(track);
            if (id == 0 || mid.isEmpty() || (!trackId.equals(mid) && songNumber(trackId) != id)) {
                throw new MusicException(MusicErrorCode.NOT_FOUND, "QQ could not identify the requested catalog song");
            }
            return new CatalogSong(id, mid);
        });
    }

    private record CatalogSong(int id, String mid) {
    }

    private Mono<JsonNode> writePlaylistTracks(CallerContext ctx, String uin, int dirId, List<Integer> ids, boolean add) {
        List<Map<String, Integer>> songs = ids.stream().map(id -> Map.of("songId", id, "songType", 0)).toList();
        return accountMusicu(ctx, uin, PLAYLIST_TRACK_WRITE, add ? "AddSonglist" : "DelSonglist",
            Map.of("dirId", dirId, "v_songInfo", songs)).map(QqProvider::playlistWriteResult);
    }

    private Mono<Void> verifyTrackChange(CallerContext ctx, String uin, long tid, int dirId, List<Integer> ids, boolean add) {
        return ownEncryptedUin(ctx, uin)
            .flatMap(encryptedUin -> readAccountDiss(ctx, uin, encryptedUin, tid, dirId, 0, LIBRARY_PAGE_SIZE))
            .flatMap(data -> {
                JsonNode rows = requireArray(data, "songlist");
                Set<Integer> found = new LinkedHashSet<>();
                for (JsonNode row : rows) {
                    int trackId = songNumber(row);
                    if (trackId > 0 && (!row.hasNonNull("songid") || songNumber(row.path("songid").asText()) == trackId)
                        && (!row.hasNonNull("id") || songNumber(row.path("id").asText()) == trackId)) {
                        found.add(trackId);
                    }
                }
                boolean verified = add ? found.containsAll(ids)
                    : countOf(data.path("total_song_num")) == rows.size() && found.size() == rows.size()
                        && (countOf(data.path("hasmore")) == 0 || data.path("hasmore").isBoolean() && !data.path("hasmore").booleanValue())
                        && ids.stream().noneMatch(found::contains);
                return verified ? Mono.empty()
                    : Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ playlist track change could not be verified"));
            });
    }

    private static boolean samePlaylistResult(JsonNode result, long tid, int dirId) {
        return countOf(result.path("dirId")) == dirId && positivePlaylistId(result.path("tid").asText()) == tid;
    }

    private static boolean unchangedPlaylistResult(JsonNode result) {
        return countOf(result.path("dirId")) == 0 && countOf(result.path("tid")) == 0;
    }

    private static JsonNode playlistWriteResult(JsonNode data) {
        JsonNode result = data.path("result");
        if (!isZero(data.path("retCode")) || !result.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ rejected the playlist write or omitted its result");
        }
        return result;
    }

    @Override
    public Mono<Void> setPlaylistSubscribed(CallerContext ctx, String playlistId, boolean subscribed) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            long tid = requirePlaylistTid(playlistId);
            return accountWrites.run(uin, () -> accountMusicu(ctx, uin, "music.musicasset.PlaylistFavWrite",
                subscribed ? "FavPlaylist" : "CancelFavPlaylist", Map.of("uin", uin, "v_playlistId", List.of(tid)))
                .doOnNext(data -> confirmFavoriteWrite(data, "v_failedPlaylistId")).then());
        });
    }

    @Override
    public Mono<Boolean> getSubscriptionStatus(CallerContext ctx, ResourceKind kind, String itemId) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return switch (kind) {
                case PLAYLIST -> {
                    long tid = requirePlaylistTid(itemId);
                    yield accountMusicu(ctx, uin, PLAYLIST_FAVORITE_READ, "IsPlaylistFan", Map.of("v_tid", List.of(tid)))
                        .map(data -> requireSubscriptionState(data.path("m_fan"), Long.toString(tid)));
                }
                case ALBUM -> readAlbumSubscribed(ctx, uin, requireCatalogMid(itemId));
                default -> Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "QQ subscription type is unsupported"));
            };
        });
    }

    @Override
    public Mono<Void> setAlbumSubscribed(CallerContext ctx, String albumId, boolean subscribed) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            String mid = requireCatalogMid(albumId);
            return accountWrites.run(uin, () -> readAlbumSubscribed(ctx, uin, mid).flatMap(before -> {
                if (before == subscribed) return Mono.empty();
                return accountMusicu(ctx, uin, "music.musicasset.AlbumFavWrite", subscribed ? "FavAlbum" : "CancelFavAlbum",
                    Map.of("uin", uin, "v_albumMid", List.of(mid)))
                    .doOnNext(data -> confirmFavoriteWrite(data, "v_failedAlbumId", "v_failedAlbumMid"))
                    .then(Mono.defer(() -> readAlbumSubscribed(ctx, uin, mid)))
                    .flatMap(after -> after == subscribed ? Mono.empty() : Mono.error(unconfirmedSubscription()));
            }));
        });
    }

    private Mono<Boolean> readAlbumSubscribed(CallerContext ctx, String uin, String mid) {
        long numeric = positivePlaylistId(uin);
        // The album-status RPC has only been verified with numeric IDs in the exact JS range.
        Object statusUin = numeric > 0 && numeric <= 9_007_199_254_740_991L ? numeric : uin;
        return accountMusicu(ctx, uin, "music.musicasset.AlbumFavRead", "IsAlbumFan",
            Map.of("uin", statusUin, "v_albumMid", List.of(mid)))
            .map(data -> requireSubscriptionState(data.path("m_fan"), mid));
    }

    private Mono<JsonNode> readTrackLikeStates(CallerContext ctx, String uin, List<String> mids) {
        return accountMusicu(ctx, uin, "music.musicasset.SongFavRead", "IsSongFanByMid", Map.of("v_songMid", mids))
            .map(data -> data.path("m_fan"));
    }

    private static boolean requireSubscriptionState(JsonNode states, String id) {
        JsonNode value = states.path(id);
        if (!value.isBoolean()) throw unconfirmedSubscription();
        return value.booleanValue();
    }

    private static Mono<Void> confirmSubscription(JsonNode states, String id, boolean expected) {
        return requireSubscriptionState(states, id) == expected ? Mono.empty() : Mono.error(unconfirmedSubscription());
    }

    private static MusicException unconfirmedSubscription() {
        return new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ subscription state could not be confirmed");
    }

    private static void confirmFavoriteWrite(JsonNode data, String... failedFields) {
        if (!isZero(data.path("result"))) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ rejected the subscription change");
        }
        for (String field : failedFields) {
            if (!requireArray(data, field).isEmpty()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ did not acknowledge the requested subscription change");
            }
        }
    }

    static boolean isZero(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == 0;
    }

    private static String requireCatalogMid(String mid) {
        if (mid == null || !VALID_ALBUM_MID.matcher(mid).matches()) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Invalid QQ catalog mid");
        }
        return mid;
    }

    @Override
    public Mono<List<Track>> getRecommendedTracks(CallerContext ctx) {
        return getDailyTracks(ctx, false);
    }

    @Override
    public Mono<List<Track>> getDailyTracks(CallerContext ctx, boolean refresh) {
        return Mono.defer(() -> accountMusicu(ctx, requireLibraryBinding(ctx), PLAYLIST_DISS_MODULE, PLAYLIST_DISS_METHOD,
            Map.of("dirid", 202, "optype", 3, "tag", 1, "userinfo", 0, "pic_dpi", 300))
            .map(data -> readRecommendationTracks(optionalRows(data, "songlist"), Integer.MAX_VALUE)));
    }

    @Override
    public Mono<List<HistoryEntry>> getHistoryEntries(CallerContext ctx) {
        return readDailyHistory(ctx, Map.of()).map(data -> {
            Set<String> dates = new LinkedHashSet<>();
            for (JsonNode row : requireArray(data, "items")) {
                try {
                    LocalDate day = LocalDate.of(countOf(row.path("year")), countOf(row.path("month")), countOf(row.path("day")));
                    if (day.getYear() < 1 || day.getYear() > 9999) throw new java.time.DateTimeException("Invalid history year");
                    dates.add(day.toString());
                } catch (java.time.DateTimeException ignored) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned an invalid history date");
                }
            }
            return dates.stream().map(date -> new HistoryEntry(date, date)).toList();
        });
    }

    @Override
    public Mono<List<Track>> getHistoryTracks(CallerContext ctx, String entryId) {
        return Mono.defer(() -> {
            LocalDate date;
            try {
                if (entryId == null || !entryId.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                    throw new java.time.DateTimeException("Invalid history ID");
                }
                date = LocalDate.parse(entryId);
                if (date.getYear() == 0) throw new java.time.DateTimeException("Invalid history year");
            } catch (java.time.DateTimeException ignored) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid QQ history date"));
            }
            return readDailyHistory(ctx, Map.of("year", date.getYear(), "month", date.getMonthValue(),
                "day", date.getDayOfMonth(), "bSet", true, "optime", 0))
                .map(data -> readRecommendationTracks(requireArray(data, "songlist"), Integer.MAX_VALUE));
        });
    }

    private Mono<JsonNode> readDailyHistory(CallerContext ctx, Map<String, Object> spec) {
        return Mono.defer(() -> accountMusicu(ctx, requireLibraryBinding(ctx), "music.srfDissInfo.aiHistory",
            "get_aiHistoryinfo", Map.of("tid", 0, "dirid", 202, "spec", spec)));
    }

    @Override
    public Mono<List<Track>> getRecentTracks(CallerContext ctx, int limit) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            return musicuCustom(androidMusicuComm(ctx, uin), androidMusicuHeaders(ctx), LIBRARY_RPC_KEY,
                "music.musicasset.PlayRecentlyRead", "GetPlayRecentlyInfo", Map.of("type", 2, "updateTime", 0)).map(data -> {
                    JsonNode list = data.path("data").path("songList");
                    if (data.path("code").asInt() == -300 && (list.isMissingNode() || list.isNull() || list.isArray() && list.isEmpty())) {
                        return List.<Track>of();
                    }
                    requireLibrarySuccess(data, false);
                    if (!data.path("data").isObject()) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ response is missing recent plays");
                    }
                    if (list.isMissingNode() || list.isNull()) return List.<Track>of();
                    return readRecommendationTracks(requireArray(data.path("data"), "songList"), Math.max(1, Math.min(500, limit)));
                });
        });
    }

    private Mono<List<Track>> readListeningRank(CallerContext ctx, ListeningRankRange range) {
        return Mono.defer(() -> accountMusicu(ctx, requireLibraryBinding(ctx), "music.individuation.ListenReportSvr", "GetRank",
            Map.of("type", range == ListeningRankRange.WEEK ? 2 : 4, "uin", "", "version", "v2", "token", "")))
            .map(data -> {
                JsonNode rows = optionalRows(data, "rank");
                List<Track> tracks = new ArrayList<>();
                for (JsonNode row : rows) {
                    Track track = mapTrack(row.path("track"));
                    if (track == null) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned an invalid listening rank row");
                    }
                    double rawCount = row.path("listenCnt").asDouble(Double.NaN);
                    Long count = rawCount >= 0 && rawCount < Long.MAX_VALUE ? (long) rawCount : null;
                    TrackMetadata metadata = track.metadata();
                    tracks.add(new Track(track.ref(), track.title(), track.artists(), track.album(), track.durationMs(),
                        track.coverUrl(), track.coverProxyRef(), track.explicit(), track.availabilityHint(), track.opaqueIds(),
                        new TrackMetadata(metadata.aliases(), metadata.translatedTitles(), metadata.alternateArtistName(), count, metadata.pageUrl())));
                }
                return tracks;
            });
    }

    @Override
    public Mono<List<ListeningRankCollection>> getListeningRankCollections(CallerContext ctx) {
        return Flux.fromArray(ListeningRankRange.values())
            .concatMap(range -> readListeningRank(ctx, range).filter(tracks -> !tracks.isEmpty()).map(tracks -> {
                boolean week = range == ListeningRankRange.WEEK;
                return new ListeningRankCollection(range, week ? "本周听歌排行" : "今年听歌排行",
                    week ? "QQ 音乐周榜" : "QQ 音乐年榜", tracks.stream().map(Track::coverUrl)
                        .filter(java.util.Objects::nonNull).findFirst().orElse(null), tracks.size());
            })).collectList();
    }

    @Override
    public Mono<PageResult<Track>> getListeningRankTracks(CallerContext ctx, ListeningRankRange range, int offset, int limit) {
        int start = Math.max(0, offset);
        int size = Math.max(1, Math.min(500, limit));
        return readListeningRank(ctx, range).map(items -> slicePage(items, start, size));
    }

    private static <T> PageResult<T> slicePage(List<T> items, int offset, int limit) {
        int start = Math.min(offset, items.size());
        int end = Math.min(nextOffset(start, limit), items.size());
        return new PageResult<>(items.subList(start, end), offset, limit, items.size(), end < items.size(),
            nextOffset(offset, end - start));
    }

    @Override
    public Mono<CloudCollection> getCloudCollection(CallerContext ctx) {
        return getCloudTracks(ctx, 0, 1).mapNotNull(page -> {
            if (page.total() == 0) return null;
            String cover = page.items().isEmpty() ? null : page.items().getFirst().coverUrl();
            return new CloudCollection("cloud", "音乐云盘", "QQ 音乐微云网盘", cover, page.total());
        });
    }

    @Override
    public Mono<PageResult<Track>> getCloudTracks(CallerContext ctx, int offset, int limit) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            int start = Math.max(0, offset);
            int size = Math.max(1, Math.min(1000, limit));
            if (start >= CLOUD_UPSTREAM_PAGE_SIZE * CLOUD_MAX_PAGES) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "QQ cloud page exceeds the supported range"));
            }
            return readCloudWindow(ctx, uin, start, nextOffset(start, size), 1, 0, -1, null, new ArrayList<>())
                .map(window -> new PageResult<>(window.tracks(), start, size, window.total(), window.hasMore(), window.nextOffset()));
        });
    }

    private Mono<CloudWindow> readCloudWindow(CallerContext ctx, String uin, int start, int end,
        int page, int upstreamStart, int knownTotal, JsonNode previous, List<Track> selected) {
        return accountMusicu(ctx, uin, "music.WeiyunMusic.WeiyunMusicRead", "GetMatchAudio",
            Map.of("uin", uin, "file_id", "", "page_no", page, "page_size", CLOUD_UPSTREAM_PAGE_SIZE))
            .flatMap(data -> {
                JsonNode rows = optionalRows(data, "info_list");
                int next = nextOffset(upstreamStart, rows.size());
                int total = knownTotal < 0 ? countOf(data.path("total")) : knownTotal;
                boolean more = upstreamFlag(data.path("has_more"));
                if ((more && rows.isEmpty()) || (!more && total > next) || (!rows.isEmpty() && rows.equals(previous))) {
                    return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ cloud page did not advance"));
                }
                for (int i = Math.max(start, upstreamStart); i < Math.min(next, end); i++) {
                    JsonNode row = rows.path(i - upstreamStart);
                    JsonNode song = row.path("song_info");
                    // QQ's API provides only metadata for unmatched uploads. Matched songs use the ordinary catalog.
                    if (countOf(row.path("matched")) != 2 && !trackMid(song).isEmpty()) {
                        selected.add(mapTrack(song));
                    }
                }
                if (next < end && more) {
                    if (page == CLOUD_MAX_PAGES) {
                        return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ cloud read reached its page limit"));
                    }
                    return readCloudWindow(ctx, uin, start, end, page + 1, next, total, rows, selected);
                }
                int position = Math.max(start, Math.min(end, next));
                int count = total < 0 && more ? -1 : Math.max(total, next);
                return Mono.just(new CloudWindow(List.copyOf(selected), count, next > end || more, position));
            });
    }

    private record CloudWindow(List<Track> tracks, int total, boolean hasMore, int nextOffset) {
    }

    @Override
    public Mono<DailyDislikeResult> dislikeDailyTrack(CallerContext ctx, String trackId) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            int numeric = songNumber(trackId);
            Mono<Integer> song = numeric > 0 ? Mono.just(numeric) : resolveCatalogSong(ctx, trackId).map(CatalogSong::id);
            return song.flatMap(id -> accountMusicu(ctx, uin, "music.feedback.FeedbackBlack", "AddDislike",
                Map.of("Songs", List.of(Map.of("ID", id.toString()))))).map(data -> {
                    if (!isZero(data.path("Retcode"))) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ did not accept the song dislike");
                    }
                    return new DailyDislikeResult(null, false, true);
                });
        });
    }

    List<Track> readRecommendationTracks(JsonNode rows, int limit) {
        List<Track> tracks = new ArrayList<>();
        for (JsonNode row : rows) {
            JsonNode song = trackNode(row);
            if (!trackMid(song).isEmpty()) tracks.add(mapTrack(song));
            if (tracks.size() == limit) break;
        }
        if (!rows.isEmpty() && tracks.isEmpty()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ returned no usable recommendation tracks");
        }
        return tracks;
    }

    private static Long firstLongCount(JsonNode... fields) {
        for (JsonNode field : fields) {
            long count = playbackInteger(field);
            if (count >= 0) return count;
        }
        return null;
    }

    private static Long epochMillis(JsonNode field) {
        long seconds = playbackInteger(field);
        return seconds > 0 && seconds <= Long.MAX_VALUE / 1000 ? seconds * 1000 : null;
    }

    @Override
    public Mono<List<PlaylistSummary>> getRecommendedCollections(CallerContext ctx, int limit) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            int size = Math.max(1, Math.min(60, limit));
            Mono<String> cover = readGuessCatalog(ctx, uin).map(GuessCatalog::cover)
                .onErrorResume(MusicException.class, error -> error.errorCode() == MusicErrorCode.REBIND_REQUIRED
                    ? Mono.error(error) : Mono.just(""));
            return Mono.zip(readRecommendedPlaylists(ctx, size), cover, (playlists, image) -> {
                List<PlaylistSummary> result = new ArrayList<>();
                String poster = validateAllowedCoverUrl(image);
                result.add(new PlaylistSummary(new ResourceRef(ID, null, ResourceKind.PLAYLIST, "station-" + GUESS_STATION),
                    "猜你喜欢", "QQ 音乐的个性化电台", poster, coverProxyRefForUrl(poster), "QQ 音乐", "", -1, false, false, "",
                    new CollectionMetadata(null, null, List.of(), null, null, null, null, null,
                        new PersonalFmRequest("DEFAULT", null, GUESS_STATION))));
                result.addAll(playlists.subList(0, Math.min(size - 1, playlists.size())));
                return result;
            });
        });
    }

    Mono<List<PlaylistSummary>> readRecommendedPlaylists(CallerContext ctx, int limit) {
        return discoverMusicu(ctx, "music.playlist.PlaylistSquare", "GetRecommendFeed", Map.of("From", 0, "Size", limit))
            .map(data -> {
                JsonNode rows = optionalRows(data, "List");
                List<PlaylistSummary> playlists = new ArrayList<>();
                for (JsonNode row : rows) {
                    PlaylistSummary playlist = mapDiscoveryPlaylist(row.path("Playlist").path("basic"));
                    if (playlist != null) playlists.add(playlist);
                    if (playlists.size() == limit) break;
                }
                if (!rows.isEmpty() && playlists.isEmpty()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ recommendation list contained no usable playlists");
                }
                return playlists;
            });
    }

    static PlaylistSummary mapDiscoveryPlaylist(JsonNode basic) {
        if (!basic.isObject()) return null;
        var copy = MAPPER.createObjectNode();
        copy.setAll((com.fasterxml.jackson.databind.node.ObjectNode) basic);
        copy.put("picurl", firstText(basic.path("cover"), "default_url", "big_url", "medium_url", "small_url"));
        return accountPlaylist(copy, "", false);
    }

    private Mono<JsonNode> discoverMusicu(CallerContext ctx, String module, String method, Map<String, Object> input) {
        return ctx.identityKind() == IdentityKind.USER
            ? accountMusicu(ctx, requireLibraryBinding(ctx), module, method, input)
            : publicMusicu("req", module, method, input);
    }

    @Override
    public Mono<List<Track>> getPersonalFm(CallerContext ctx, PersonalFmRequest options) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            String station = options == null ? "" : firstNonBlank(options.station());
            if (station.isEmpty()) return nextPersonalFmBatch(ctx, uin);
            if (!GUESS_STATION.equals(station)) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unknown QQ FM station"));
            }
            String mode = firstNonBlank(options.mode(), "DEFAULT");
            Mono<String> pool = mode.equals("DEFAULT") ? Mono.just("1000") : readGuessCatalog(ctx, uin).map(catalog -> {
                if (mode.equals("SCENE_RCMD") && catalog.catalog().scenes().stream().anyMatch(scene -> scene.id().equals(options.submode()))) {
                    return options.submode();
                }
                return catalog.pools().getOrDefault(mode, "");
            });
            return pool.flatMap(id -> {
                var defaultParam = Map.<String, Object>of("id", 99, "firstplay", 1, "num", 15);
                Mono<List<Track>> fallback = Mono.defer(() -> readGuessBatch(ctx, uin, defaultParam));
                if (id.isEmpty()) return fallback;
                return readGuessBatch(ctx, uin, Map.of("id", 99, "num", 5, "ext", Map.of("scene_id", id)))
                    .filter(tracks -> !tracks.isEmpty()).switchIfEmpty(fallback);
            });
        });
    }

    private Mono<List<Track>> readGuessBatch(CallerContext ctx, String uin, Map<String, Object> param) {
        return accountMusicu(ctx, uin, "music.radioProxy.MbTrackRadioSvr", "get_radio_track", param)
            .map(data -> distinctTracks(readRecommendationTracks(optionalRows(data, "tracks"), Integer.MAX_VALUE)));
    }

    private Mono<List<Track>> nextPersonalFmBatch(CallerContext ctx, String uin) {
        var key = new FmBinding(ctx.ownerKey(), ctx.bindingId(), uin);
        synchronized (fmPages) {
            FmPage state = fmPages.computeIfAbsent(key, ignored -> new FmPage());
            if (fmPages.size() > FM_BINDING_LIMIT) fmPages.remove(fmPages.keySet().iterator().next());
            if (state.pending != null) return state.pending;
            state.pending = readRadar(ctx, state.page).map(RadarBatch::tracks)
                .doOnSuccess(tracks -> settleFmPage(state, !tracks.isEmpty()))
                .doOnError(error -> settleFmPage(state, false)).cache();
            return state.pending;
        }
    }

    private void settleFmPage(FmPage state, boolean advance) {
        synchronized (fmPages) {
            if (advance) state.page = state.page == RADIO_MAX_PAGE ? 1 : state.page + 1;
            state.pending = null;
        }
    }

    Mono<RadarBatch> readRadar(CallerContext ctx, int page) {
        return discoverMusicu(ctx, "music.recommend.TrackRelationServer", "GetRadarSong",
            Map.of("Page", page, "ReqType", 0, "FavSongs", List.of(), "EntranceSongs", List.of()))
            .map(data -> new RadarBatch(distinctTracks(readRecommendationTracks(optionalRows(data, "VecSongs"), Integer.MAX_VALUE)),
                data.path("HasMore").isBoolean() && data.path("HasMore").booleanValue()));
    }

    private static List<Track> distinctTracks(List<Track> tracks) {
        var byMid = new LinkedHashMap<String, Track>();
        tracks.forEach(track -> byMid.putIfAbsent(track.ref().itemId(), track));
        return List.copyOf(byMid.values());
    }

    record RadarBatch(List<Track> tracks, boolean hasMore) {
    }

    private record FmBinding(String ownerKey, String bindingId, String upstreamAccount) {
    }

    private static final class FmPage {
        private int page = 1;
        private Mono<List<Track>> pending;
    }

    @Override
    public Mono<PersonalFmCatalog> getPersonalFmCatalog(CallerContext ctx, String station) {
        return Mono.defer(() -> {
            String uin = requireLibraryBinding(ctx);
            if (station == null || station.isBlank()) return Mono.just(DEFAULT_FM_CATALOG);
            if (!GUESS_STATION.equals(station)) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unknown QQ FM station"));
            }
            return readGuessCatalog(ctx, uin).map(GuessCatalog::catalog);
        });
    }

    private Mono<GuessCatalog> readGuessCatalog(CallerContext ctx, String uin) {
        return accountMusicu(ctx, uin, "music.startup.RadioConfig", "GetRadioSceneConfigs", Map.of())
            .map(data -> {
                JsonNode primary = requireArray(data, "TopConfigList");
                JsonNode configured = requireArray(data, "ConfigList");
                List<FmMode> modes = new ArrayList<>(DEFAULT_FM_CATALOG.modes());
                Map<String, String> pools = new LinkedHashMap<>();
                Set<String> seen = new LinkedHashSet<>();
                String cover = "";
                for (JsonNode entry : primary) {
                    String name = modeName(entry);
                    String pool = entry.path("Ext").path("pool_id").asText("");
                    if (cover.isEmpty() || name.equals("默认")) cover = firstNonBlank(firstText(entry, "Pic"), cover);
                    if (!pool.matches("[1-9][0-9]{0,9}")) continue;
                    if (name.equals("熟悉") && pools.putIfAbsent("FAMILIAR", pool) == null) seen.add(pool);
                    if (name.equals("探索") && pools.putIfAbsent("EXPLORE", pool) == null) seen.add(pool);
                }
                seen.add("1000");
                if (pools.containsKey("FAMILIAR")) modes.add(new FmMode("FAMILIAR", "熟悉", false));
                if (pools.containsKey("EXPLORE")) modes.add(new FmMode("EXPLORE", "探索", false));
                Map<String, List<FmScene>> groups = new LinkedHashMap<>();
                addGuessScenes(configured, seen, groups, false);
                addGuessScenes(primary, seen, groups, false);
                if (data.has("RecConfigList")) addGuessScenes(requireArray(data, "RecConfigList"), seen, groups, true);
                List<FmScene> scenes = new ArrayList<>();
                List<FmCategory> categories = new ArrayList<>();
                for (FmCategory category : List.of(new FmCategory("mood", "心情"), new FmCategory("activity", "场景"),
                    new FmCategory("genre", "曲风"), new FmCategory("language", "语种"), new FmCategory("qq-other", "其他"),
                    new FmCategory("qq-suggested", "推荐"))) {
                    List<FmScene> group = groups.get(category.id());
                    if (group == null) continue;
                    categories.add(category);
                    scenes.addAll(group);
                }
                if (!scenes.isEmpty()) modes.add(new FmMode("SCENE_RCMD", "场景", true));
                return new GuessCatalog(new PersonalFmCatalog(modes, scenes, categories,
                    new cn.sky.music.spi.model.MusicModels.RecommendationPreferenceLabel(null, "猜你喜欢")), Map.copyOf(pools), cover);
            });
    }

    private static String modeName(JsonNode entry) {
        String name = firstText(entry, "Name");
        return name.endsWith("模式") ? name.substring(0, name.length() - 2) : name;
    }

    private static void addGuessScenes(JsonNode rows, Set<String> seen, Map<String, List<FmScene>> groups, boolean suggested) {
        for (JsonNode row : rows) {
            String name = modeName(row);
            String pool = row.path("Ext").path("pool_id").asText("");
            if (name.isEmpty() || name.equals("默认") || !pool.matches("[1-9][0-9]{0,9}") || !seen.add(pool)) continue;
            String category = suggested ? "qq-suggested" : guessSceneCategory(name);
            groups.computeIfAbsent(category, ignored -> new ArrayList<>()).add(new FmScene(pool, category, name, List.of(name, pool)));
        }
    }

    private static String guessSceneCategory(String name) {
        return switch (name.toLowerCase(Locale.ROOT).replace(" ", "")) {
            case "深夜emo", "放松", "提神" -> "mood";
            case "宅家", "助眠", "暴汗时刻", "专注", "放假", "散步", "旅行", "起床", "通勤" -> "activity";
            case "动感dj", "r&b", "kpop", "lo-fi音乐", "年代金曲", "ai尝鲜" -> "genre";
            case "粤语" -> "language";
            default -> "qq-other";
        };
    }

    private record GuessCatalog(PersonalFmCatalog catalog, Map<String, String> pools, String cover) {
    }

    private Mono<JsonNode> musicuCustom(
        Map<String, Object> comm,
        Map<String, List<String>> extraHeaders,
        String key, String module, String method, Map<String, Object> param
    ) {
        return requestMusicu(comm, extraHeaders, key, module, method, param)
            .map(resp -> parseMusicuResponse(resp, key));
    }

    private Mono<SafeHttpClient.Response> requestMusicu(
        Map<String, Object> comm,
        Map<String, List<String>> extraHeaders,
        String key, String module, String method, Map<String, Object> param
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("comm", comm);
        payload.put(key, musicuCall(module, method, param));
        return sendMusicu(payload, extraHeaders);
    }

    private static Map<String, Object> musicuCall(String module, String method, Map<String, Object> param) {
        return Map.of("module", module, "method", method, "param", param);
    }

    private Mono<SafeHttpClient.Response> sendMusicu(Map<String, Object> payload, Map<String, List<String>> extraHeaders) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Content-Type", List.of("application/json; charset=utf-8"));
        headers.putAll(publicWebHeaders());
        if (extraHeaders != null) headers.putAll(extraHeaders);
        final byte[] bodyBytes;
        try {
            bodyBytes = MAPPER.writeValueAsBytes(payload);
        } catch (Exception e) {
            return Mono.error(e);
        }
        return http.execute(SafeHttpClient.Request.post(MUSICU_URL, headers, bodyBytes, null))
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Empty QQ musicu response")));
    }

    private static Map<String, List<String>> publicWebHeaders() {
        return Map.of("Referer", List.of("https://y.qq.com/"), "User-Agent", List.of(USER_AGENT));
    }

    Mono<JsonNode> publicMusicu(String key, String module, String method, Map<String, Object> param) {
        return musicuCustom(Map.of("ct", 24, "cv", 0), Map.of(), key, module, method, param)
            .doOnNext(data -> requireLibrarySuccess(data, false));
    }

    Mono<JsonNode> anonymousMusicuWithUin(String key, String module, String method, Map<String, Object> param) {
        return musicuCustom(Map.of("ct", 24, "cv", 0, "uin", 0), Map.of(), key, module, method, param)
            .doOnNext(data -> requireLibrarySuccess(data, false));
    }

    private static JsonNode readQqObject(SafeHttpClient.Response resp) {
        if (resp.status() == 401) throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "QQ credential rejected");
        if (resp.status() == 403) throw new MusicException(MusicErrorCode.FORBIDDEN, "QQ refused access to the resource");
        if (resp.status() == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "QQ Music rate limited", resp.retryAfter(), null);
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "QQ HTTP " + resp.status(), resp.retryAfter(), null);
        }
        if (resp.status() < 200 || resp.status() >= 300) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ HTTP " + resp.status());
        }
        try {
            JsonNode root = MAPPER.readTree(resp.bodyUtf8());
            if (root != null && root.isObject()) return root;
        } catch (IOException e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid QQ JSON", e);
        }
        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid QQ response");
    }

    private static JsonNode parseMusicuResponse(SafeHttpClient.Response resp, String key) {
        JsonNode root = readQqObject(resp);
        checkMusicuCode(root, "code", false, false);
        return musicuItemData(root, key);
    }

    private static JsonNode musicuItemData(JsonNode root, String key) {
        JsonNode node = root.path(key);
        if (!node.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ musicu response is missing the requested RPC result");
        }
        checkMusicuCode(node, "code", false, false);
        checkMusicuCode(node, "subcode", false, false);
        JsonNode data = node.path("data");
        if (!data.isObject()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ musicu response is missing data");
        }
        return data;
    }

    private static void checkMusicuCode(JsonNode node, String field, boolean required, boolean cgi) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() && !required) return;
        int code;
        try {
            code = Integer.parseInt(value.asText());
        } catch (NumberFormatException ignored) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid QQ business code");
        }
        if (code == 0) return;
        if (code == 1000 || code == 104400 || code == 104401 || code == 200501 || (cgi && code == 4000)) {
            throw new QqMusicuException(MusicErrorCode.REBIND_REQUIRED, "QQ credential rejected (" + code + ")", code);
        }
        throw new QqMusicuException(MusicErrorCode.PROTOCOL_ERROR, "QQ musicu error code " + code, code);
    }

    private static final class QqMusicuException extends MusicException {
        private final int code;

        private QqMusicuException(MusicErrorCode errorCode, String message, int code) {
            super(errorCode, message);
            this.code = code;
        }

        private MusicException withUpstreamCode() {
            return MusicException.upstreamRefused(errorCode(), getMessage(), code);
        }
    }

    static int hash33(String value, int initial) {
        int result = initial;
        for (int i = 0; i < value.length(); i++) {
            result += (result << 5) + value.charAt(i);
        }
        return result & 0x7FFFFFFF;
    }

    static List<String> parsePtuiCallback(String body) {
        Matcher outer = PTUI_OUTER.matcher(body == null ? "" : body);
        if (!outer.matches()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Malformed ptuiCB response");
        }
        String rest = outer.group(1).trim();
        List<String> out = new ArrayList<>();
        while (!rest.isEmpty()) {
            Matcher m = PTUI_ARG.matcher(rest);
            if (!m.find()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Malformed ptuiCB argument");
            }
            out.add(m.group(1));
            rest = rest.substring(m.end());
            if (rest.isEmpty()) break;
            if (!rest.startsWith(",") || out.size() >= 7) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Malformed ptuiCB separator");
            }
            rest = rest.substring(1).trim();
        }
        if (out.size() < 6 || !out.get(0).matches("^\\d{1,9}$")) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Unexpected ptuiCB argument count");
        }
        return out;
    }

    private static URI requireTrustedUrl(String raw, String expectedHost, String expectedPath) {
        if (raw == null || raw.isBlank()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Missing redirect URL for " + expectedHost);
        }
        URI u;
        try {
            u = URI.create(raw.trim());
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Malformed redirect URL", e);
        }
        if (!"https".equalsIgnoreCase(u.getScheme())
            || !expectedHost.equalsIgnoreCase(u.getHost())
            || (u.getPort() != -1 && u.getPort() != 443)
            || !expectedPath.equals(u.getPath())) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Untrusted QQ auth redirect target blocked");
        }
        return u;
    }

    private static String toVerifiedQrDataUrl(byte[] bytes, boolean allowJpeg) {
        if (bytes == null || bytes.length < 16 || bytes.length > 512 * 1024) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid QR image size");
        }
        boolean isPng = bytes[0] == (byte) 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
            && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A;
        boolean isJpeg = allowJpeg && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF;
        if (!isPng && !isJpeg) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Upstream QR payload is not a PNG/JPEG image");
        }
        String mime = isPng ? "image/png" : "image/jpeg";
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    private static String extractCookie(SafeHttpClient.Response resp, String name) {
        String prefix = name + "=";
        for (String sc : resp.headerValues("Set-Cookie")) {
            String first = sc.split(";", 2)[0].trim();
            if (first.startsWith(prefix)) {
                String val = first.substring(prefix.length());
                if (!val.isEmpty()) return val;
            }
        }
        return null;
    }

    private static String firstHeader(SafeHttpClient.Response resp, String name) {
        List<String> vals = resp.headerValues(name);
        return vals.isEmpty() ? null : vals.get(0);
    }

    private static Map<String, String> parseQuerySingle(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) return map;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            if (map.containsKey(k)) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Duplicate OAuth callback parameter: " + k);
            }
            map.put(k, v);
        }
        return map;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private Mono<JsonNode> musicu(CallerContext ctx, String key, String module, String method, Map<String, Object> param) {
        return requestWebMusicu(ctx, key, module, method, param).map(resp -> parseMusicuResponse(resp, key));
    }

    private Mono<SafeHttpClient.Response> requestWebMusicu(
        CallerContext ctx, String key, String module, String method, Map<String, Object> param
    ) {
        boolean bound = ctx.identityKind() == IdentityKind.USER;
        Map<String, Object> comm = webMusicuComm(bound ? ctx.credentials().getOrDefault("uin", "0") : "0");
        if (ctx.deviceCredentials().containsKey("qimei")) {
            comm.put("QIMEI36", ctx.deviceCredentials().get("qimei"));
        }
        return requestMusicu(comm, bound ? Map.of("Cookie", List.of(credentialCookie(ctx))) : Map.of(), key, module, method, param);
    }

    private static Map<String, Object> webMusicuComm(String uin) {
        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("cv", 4747474);
        comm.put("ct", 24);
        comm.put("format", "json");
        comm.put("inCharset", "utf-8");
        comm.put("outCharset", "utf-8");
        comm.put("platform", "yqq.json");
        comm.put("uin", uin);
        return comm;
    }

    static String credentialCookie(CallerContext ctx) {
        String uin = ctx.credentials().getOrDefault("uin", "");
        String key = ctx.credentials().getOrDefault("musickey", "");
        return "uin=" + uin + "; qqmusic_uin=" + uin + "; qm_keyst=" + key + "; qqmusic_key=" + key;
    }

    private static String trackMid(JsonNode track) {
        return firstMid(track, TRACK_ID, "mid", "songmid", "qqMid");
    }

    private List<Track> tracksFromRows(JsonNode rows, int limit) {
        List<Track> tracks = new ArrayList<>();
        for (int i = 0; i < Math.min(rows.size(), limit); i++) {
            Track track = mapTrack(rows.path(i));
            if (track != null) tracks.add(track);
        }
        return tracks;
    }

    Track mapTrack(JsonNode row) {
        return mapTrack(trackNode(row), null);
    }

    private static JsonNode trackNode(JsonNode row) {
        for (String key : List.of("songInfo", "track", "Track", "song", "musicData")) {
            JsonNode child = row.path(key);
            if (child.isObject()) return child;
        }
        return row;
    }

    private Track mapGuestSearchTrack(JsonNode song) {
        String mid = firstValidMid(song, "mid", "songmid", "qqMid");
        return mid.isEmpty() ? null : mapTrack(song, mid);
    }

    private static String firstValidMid(JsonNode row, String... fields) {
        return firstMid(row, PLAYBACK_MEDIA_MID, fields);
    }

    private static String firstMid(JsonNode row, Pattern pattern, String... fields) {
        for (String field : fields) {
            JsonNode value = row.path(field);
            if (!value.isTextual()) continue;
            String mid = value.textValue().trim();
            if (pattern.matcher(mid).matches()) return mid;
        }
        return "";
    }

    private Track mapTrack(JsonNode song, String knownMid) {
        String mid = knownMid == null ? trackMid(song) : knownMid;
        int numericId = songNumber(song);
        if (mid.isEmpty() && numericId == 0) return null;
        String title = firstText(song, "title", "name", "songname");
        String original = firstText(song, "name");
        List<String> aliases = !original.isEmpty() && !original.equals(title) ? List.of(original) : List.of();
        String mediaMid = firstNonBlank(firstText(song.path("file"), "media_mid", "mediaMid"), firstText(song, "mediaMid"));
        JsonNode album = song.path("album");
        String albumMid = firstNonBlank(albumMid(album),
            firstMid(song, VALID_ALBUM_MID, "albummid", "albumMid", "albumMID"));
        String albumTitle = firstNonBlank(firstText(album, "name", "title", "albumname"),
            firstText(song, "albumname", "albumName"));
        String suppliedCover = validateAllowedCoverUrl(firstText(album, "coverUrl", "picUrl"));
        String cover = albumCover(albumMid, suppliedCover);
        ResourceRef coverProxy = suppliedCover == null ? coverProxyRefForAlbumMid(albumMid) : coverProxyRefForUrl(cover);
        JsonNode pay = song.path("pay");
        int payPlay = pay.path("pay_play").asInt(pay.path("payplay").asInt(0));
        AvailabilityHint hint = takenDown(song) ? AvailabilityHint.TAKEN_DOWN
            : payPlay == 1 ? AvailabilityHint.VIP_OR_PAID : AvailabilityHint.UNKNOWN;
        Map<String, String> opaque = new LinkedHashMap<>();
        if (!mid.isEmpty()) opaque.put("songmid", mid);
        if (numericId != 0) opaque.put("songid", Integer.toString(numericId));
        if (!mediaMid.isEmpty()) opaque.put("mediaMid", mediaMid);
        rememberSongNumber(mid, numericId);
        AlbumSummary albumSummary = albumMid.isEmpty() && albumTitle.isEmpty() ? null : new AlbumSummary(
            albumMid.isEmpty() ? null : new ResourceRef(ID, null, ResourceKind.ALBUM, albumMid),
            albumTitle, cover, coverProxy, albumPublishTime(album));
        long seconds = playbackInteger(song.path("interval"));
        if (seconds < 0) seconds = playbackInteger(song.path("duration"));
        return new Track(
            new ResourceRef(ID, null, ResourceKind.TRACK, mid.isEmpty() ? Integer.toString(numericId) : mid),
            title, albumArtists(song), albumSummary, seconds > 0 && seconds <= Long.MAX_VALUE / 1000 ? seconds * 1000 : 0,
            cover, coverProxy, false, hint, opaque, new TrackMetadata(aliases, List.of(), null, null,
                mid.isEmpty() ? null : "https://y.qq.com/n/ryqq/songDetail/" + mid));
    }

    private static boolean takenDown(JsonNode song) {
        long switchBits = playbackInteger(song.path("action").path("switch"));
        return switchBits >= 0 && (switchBits & 0x8000000L) != 0;
    }

    static AlbumSummary mapAlbum(JsonNode row) {
        String mid = albumMid(row);
        if (mid.isEmpty()) return null;
        String suppliedCover = validateAllowedCoverUrl(firstText(row, "coverUrl", "picUrl", "albumPic", "pic"));
        String cover = albumCover(mid, suppliedCover);
        int count = firstCount(row.path("total_song_num"), row.path("totalSongNum"), row.path("song_num"),
            row.path("songNum"), row.path("songnum"), row.path("total"), row.path("trackCount"), row.path("ex").path("track_nums"));
        return new AlbumSummary(new ResourceRef(ID, null, ResourceKind.ALBUM, mid),
            firstText(row, "albumName", "albumname", "name", "title"), cover,
            suppliedCover == null ? coverProxyRefForAlbumMid(mid) : coverProxyRefForUrl(cover), albumPublishTime(row),
            new CollectionMetadata(count < 0 ? null : count, null, List.of(),
                firstNonBlankOrNull(firstText(row, "company", "publisher"), firstText(row.path("company"), "name")),
                null, null, null, null, null));
    }

    private static String albumMid(JsonNode row) {
        return firstMid(row, VALID_ALBUM_MID, "albumMID", "albummid", "albumMid", "mid");
    }

    private static List<ArtistSummary> albumArtists(JsonNode row) {
        for (String field : List.of("singer", "singers", "artists")) {
            JsonNode list = row.path(field);
            if (!list.isArray()) continue;
            List<ArtistSummary> artists = new ArrayList<>();
            for (JsonNode singer : list) {
                ArtistSummary artist = mapArtistSummary(singer);
                if (artist != null) artists.add(artist);
            }
            return artists;
        }
        String name = firstText(row, "singerName", "singername", "singer_name");
        String mid = firstMid(row, VALID_ALBUM_MID, "singermid", "singerMID", "singerMid", "singer_mid");
        return name.isEmpty() ? List.of() : List.of(artistSummary(mid, name, null));
    }

    private static ArtistSummary mapArtistSummary(JsonNode singer) {
        String name = firstText(singer, "name", "title", "singername", "singerName", "singer_name");
        if (name.isEmpty()) return null;
        String mid = firstMid(singer, VALID_ALBUM_MID, "mid", "singermid", "singerMID", "singerMid", "singer_mid");
        return artistSummary(mid, name, firstText(singer, "singerPic", "singerpic", "picUrl", "coverUrl"));
    }

    private static ArtistSummary artistSummary(String mid, String name, String rawCover) {
        String cover = singerCover(mid, rawCover);
        return new ArtistSummary(mid.isEmpty() ? null : new ResourceRef(ID, null, ResourceKind.ARTIST, mid),
            name, cover, coverProxyRefForUrl(cover));
    }

    private static String albumCover(String mid, String cover) {
        return cover != null || mid.isEmpty() ? cover : String.format(COVER_TEMPLATE, mid);
    }

    private static String singerCover(String mid, String rawCover) {
        String cover = validateAllowedCoverUrl(rawCover);
        return cover != null || mid.isEmpty() ? cover : String.format(SINGER_COVER_TEMPLATE, mid);
    }

    static String firstText(JsonNode row, String... fields) {
        for (String field : fields) {
            String value = row.path(field).textValue();
            if (value != null && !value.isBlank()) return value.trim();
        }
        return "";
    }

    private static Integer nullableCount(JsonNode value) {
        int count = countOf(value);
        return count < 0 ? null : count;
    }

    private static int songNumber(JsonNode track) {
        for (String name : List.of("songid", "songId", "id")) {
            int number = songNumber(track.path(name).asText("").trim());
            if (number != 0) return number;
        }
        return 0;
    }

    private static int songNumber(String id) {
        if (id == null || !SONG_NUMBER.matcher(id).matches()) return 0;
        try {
            return Integer.parseInt(id);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private void rememberSongNumber(String mid, int number) {
        if (number == 0 || !PLAYBACK_MEDIA_MID.matcher(mid).matches()) return;
        synchronized (songNumbers) {
            songNumbers.put(mid, number);
            if (songNumbers.size() > SONG_NUMBER_CACHE_SIZE) {
                songNumbers.remove(songNumbers.keySet().iterator().next());
            }
        }
    }

    private static void appendLyric(List<LyricTrack> tracks, String raw, String language, String role) {
        String text = decodeLyricText(raw);
        if (text == null) return;
        String lineTimed = qrcLineFallback(text);
        if (!lineTimed.isEmpty()) {
            String plain = stripLrcTags(lineTimed);
            tracks.add(new LyricTrack(language, role, "qrc", "1", "ms", text, plain));
            if (role.equals("main")) {
                // The theme's timed-lyrics route also consumes a main LRC track.
                tracks.add(new LyricTrack(language, role, "lrc", "1", "ms", lineTimed, plain));
            }
        } else if (LRC_TIME.matcher(text).find()) {
            tracks.add(new LyricTrack(language, role, "lrc", "1", "ms", text, stripLrcTags(text)));
        } else if (!text.startsWith("<") && !QRC_LINE.matcher(text).find()) {
            tracks.add(new LyricTrack(language, role, "plain", "1", "line", text, text));
        }
    }

    private static String decodeLyricText(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.strip();
        if (LYRIC_HEX.matcher(value).matches()) {
            value = QqQrcDecoder.decode(value);
        } else if (LYRIC_BASE64.matcher(value).matches()) {
            try {
                byte[] bytes = Base64.getDecoder().decode(value);
                value = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (IllegalArgumentException | CharacterCodingException ignored) {
                return null;
            }
        }
        if (value == null) return null;
        if (value.startsWith("\uFEFF")) value = value.substring(1);
        value = value.strip();
        if (value.startsWith("<")) {
            Matcher content = QRC_XML_CONTENT.matcher(value);
            if (content.find()) {
                value = content.group(1).replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&").strip();
            }
        }
        return value.isEmpty() || value.chars().anyMatch(c -> Character.isISOControl(c)
            && c != '\n' && c != '\r' && c != '\t') ? null : value;
    }

    private static String qrcLineFallback(String qrc) {
        StringBuilder lrc = new StringBuilder();
        Matcher lines = QRC_LINE.matcher(qrc);
        while (lines.find()) {
            Matcher words = QRC_WORD_TIME.matcher(lines.group(2));
            if (!words.find()) continue;
            String text = words.replaceAll("").strip();
            if (text.isEmpty()) continue;
            long start = Long.parseLong(lines.group(1));
            if (!lrc.isEmpty()) lrc.append('\n');
            lrc.append(String.format(Locale.ROOT, "[%02d:%02d.%03d]", start / 60000, start / 1000 % 60, start % 1000));
            lrc.append(text);
        }
        return lrc.toString();
    }

    private static String stripLrcTags(String lrc) {
        return lrc.replaceAll("\\[[^\\]\\r\\n]*\\]", "").strip();
    }

    static String upgradeHttps(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.startsWith("//")) {
            return "https:" + trimmed;
        }
        if (trimmed.startsWith("http://")) {
            return "https://" + trimmed.substring("http://".length());
        }
        return trimmed;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }

    private static String firstNonBlankOrNull(String... candidates) {
        String val = firstNonBlank(candidates);
        return val.isEmpty() ? null : val;
    }

    private record ShareLinkRule(Pattern pattern, ResourceKind kind) {
    }

    private static final List<ShareLinkRule> SHARE_LINK_RULES = List.of(
        new ShareLinkRule(Pattern.compile("y\\.qq\\.com/[^\\s]*?(?:songDetail/|song/)([A-Za-z0-9]{6,32})", Pattern.CASE_INSENSITIVE), ResourceKind.TRACK),
        new ShareLinkRule(Pattern.compile("y\\.qq\\.com/[^\\s]*?[?&]songmid=([A-Za-z0-9]{6,32})", Pattern.CASE_INSENSITIVE), ResourceKind.TRACK),
        new ShareLinkRule(Pattern.compile("y\\.qq\\.com/[^\\s]*?(?:playlist/|playsquare/|details\\.html\\?[^\\s]*?(?:id|tid)=|taoge\\.html\\?[^\\s]*?id=)([0-9]{4,20})", Pattern.CASE_INSENSITIVE), ResourceKind.PLAYLIST),
        new ShareLinkRule(Pattern.compile("y\\.qq\\.com/[^\\s]*?(?:albumDetail/|album/)([A-Za-z0-9]{6,32})", Pattern.CASE_INSENSITIVE), ResourceKind.ALBUM)
    );

    @Override
    public Optional<ParsedLink> parseShareLink(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return Optional.empty();
        for (ShareLinkRule rule : SHARE_LINK_RULES) {
            Matcher matcher = rule.pattern().matcher(rawInput);
            if (matcher.find()) {
                return Optional.of(new ParsedLink(rule.kind(), matcher.group(1)));
            }
        }
        return Optional.empty();
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        if (ref == null || ref.kind() != ResourceKind.COVER) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "QQ media proxy only supports cover resources"));
        }
        return Mono.fromSupplier(() -> new UpstreamMediaRequest(
            "GET",
            CoverMediaVariants.read(ID, ref).target(sizeVariant),
            Map.of("Referer", List.of("https://y.qq.com/"), "User-Agent", List.of(USER_AGENT)),
            true,
            MAX_COVER_BYTES));
    }

    private static ResourceRef coverProxyRefForAlbumMid(String albumMid) {
        if (albumMid == null || !VALID_ALBUM_MID.matcher(albumMid).matches()) {
            return null;
        }
        return new ResourceRef(ID, null, ResourceKind.COVER, "a:" + albumMid);
    }

    static ResourceRef coverProxyRefForUrl(String rawUrl) {
        return CoverMediaVariants.refForUrl(ID, rawUrl);
    }

    private static String validateAllowedCoverUrl(String rawUrl) {
        return coverProxyRefForUrl(rawUrl) == null ? null : upgradeHttps(rawUrl);
    }

    private static String randomHex(int chars) {
        byte[] b = new byte[(chars + 1) / 2];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b).substring(0, chars);
    }
}
