package cn.sky.music.provider.qq;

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
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.TrialWindow;
import cn.sky.music.spi.model.MediaModels.UpstreamMediaRequest;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.AvailabilityHint;
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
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
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 *   <li>底层统一走 {@code https://u.y.qq.com/cgi-bin/musicu.fcg} RPC；</li>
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
    MusicProvider.MediaProxyCapability {

    public static final String ID = "qq";
    private static final String MUSICU_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final String DEFAULT_STREAM_HOST = "https://ws.stream.qqmusic.qq.com/";
    private static final String COVER_TEMPLATE = "https://y.gtimg.cn/music/photo_new/T002R500x500M000%s.jpg";
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final int MAX_COVER_URL_BYTES = 360;
    private static final Pattern VALID_ALBUM_MID = Pattern.compile("^[A-Za-z0-9]{1,32}$");
    private static final Base64.Encoder B64_URL_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();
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

    private static final ProviderDescriptor DESCRIPTOR = new ProviderDescriptor(
        ID,
        "QQ 音乐",
        new Badge("Q", "#16A34A"),
        40,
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
            new AuthFlowDescriptor("wechat", AuthFlowKind.QR, "微信扫码（纯 HTTP 无状态）", true, false, List.of()),
            new AuthFlowDescriptor("ptlogin", AuthFlowKind.QR, "手机 QQ 网页扫码（纯 HTTP 无状态）", true, false, List.of()),
            new AuthFlowDescriptor("qq", AuthFlowKind.QR, "手机 QQ 扫码（MQTT 5.0，支持二次验证）", false, false, List.of()),
            new AuthFlowDescriptor("qqmusic", AuthFlowKind.QR, "QQ 音乐 App 扫码（MQTT 5.0）", false, false, List.of())
        ),
        Set.of("lrc", "qrc"),
        true,
        List.of()
    );

    private final SafeHttpClient http;
    private final MusicClock clock;
    private final QqMqttSessionManager mqttSessions;
    private final QqMqttClient mqttClient;

    @Autowired
    public QqProvider(SafeHttpClient http, MusicClock clock) {
        this(http, clock, QqMqttClient.jdkTransport());
    }

    /** 测试专用构造函数，可注入内存级 MQTT-over-WS 传输桩（{@code null} 表示仅本地注册状态机）。 */
    public QqProvider(SafeHttpClient http, MusicClock clock, QqMqttClient.MqttTransport mqttTransport) {
        this.http = http;
        this.clock = clock;
        this.mqttSessions = new QqMqttSessionManager(clock);
        this.mqttClient = mqttTransport == null ? null : new QqMqttClient(mqttTransport);
    }

    @PreDestroy
    void shutdown() {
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
        return DESCRIPTOR;
    }

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        return musicu(ctx, "req", "music.pf_song_detail_svr", "get_song_detail_yqq",
            Map.of("song_mid", trackIds.get(0)))
            .map(data -> {
                JsonNode info = data.path("track_info");
                return info.isObject() && !info.isEmpty() ? List.of(mapTrack(info)) : List.<Track>of();
            });
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return musicu(ctx, "req", "music.musichallAlbum.AlbumInfoServer", "GetAlbumDetail",
            Map.of("albumMid", albumId))
            .map(data -> {
                JsonNode basic = data.path("basicInfo");
                String mid = basic.path("albumMid").asText(albumId);
                AlbumSummary summary = new AlbumSummary(
                    new ResourceRef(ID, null, ResourceKind.ALBUM, mid),
                    basic.path("albumName").asText(""),
                    String.format(COVER_TEMPLATE, mid), coverProxyRefForAlbumMid(mid), null);
                List<Track> tracks = new ArrayList<>();
                for (JsonNode s : data.path("songList")) {
                    tracks.add(mapTrack(s.has("songInfo") ? s.path("songInfo") : s));
                }
                return new AlbumDetail(summary, List.of(), basic.path("desc").asText(""), tracks);
            });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return musicu(ctx, "req", "music.musichallSinger.SingerInfoInter", "GetSingerDetail",
            Map.of("singer_mids", List.of(artistId), "ex_singer", 1))
            .map(data -> {
                JsonNode s = data.path("singer_list").path(0).path("basic_info");
                ArtistSummary summary = new ArtistSummary(
                    new ResourceRef(ID, null, ResourceKind.ARTIST, artistId),
                    s.path("name").asText(""), null, null);
                return new ArtistDetail(summary, "", List.of(), List.of());
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        long disstid;
        try {
            disstid = Long.parseLong(playlistId);
        } catch (NumberFormatException e) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "QQ playlist disstid must be numeric"));
        }
        return musicu(ctx, "req", "music.srfDissInfo.aiDissInfo", "uniform_get_Dissinfo", Map.of(
            "disstid", disstid,
            "userinfo", 1,
            "tag", 1,
            "song_begin", safeOffset,
            "song_num", safeLimit))
            .map(data -> {
                JsonNode dir = data.path("dirinfo");
                if (dir.isMissingNode() || dir.isNull()) {
                    throw new MusicException(MusicErrorCode.NOT_FOUND, "QQ playlist not found");
                }
                int total = dir.path("songnum").asInt(0);
                String picUrl = upgradeHttps(dir.path("picurl").asText(null));
                PlaylistSummary summary = new PlaylistSummary(
                    new ResourceRef(ID, null, ResourceKind.PLAYLIST, playlistId),
                    dir.path("title").asText(""),
                    dir.path("desc").asText(""),
                    picUrl,
                    coverProxyRefForUrl(picUrl),
                    dir.path("creator").path("nick").asText(""),
                    dir.path("creator").path("uin").asText(""),
                    total,
                    false,
                    dir.path("dir_show").asInt(1) == 0,
                    String.valueOf(dir.path("mtime").asLong(0L)));
                List<Track> tracks = new ArrayList<>();
                for (JsonNode s : data.path("songlist")) tracks.add(mapTrack(s));
                return new PlaylistDetail(summary, tracks, safeOffset + tracks.size() < total, total);
            });
    }

    @Override
    public boolean requiresAccountForSearch() {
        return false;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 60));
        int pageNum = (Math.max(0, offset) / safeLimit) + 1;
        int searchType = switch (scope) {
            case TRACK -> 0;
            case ALBUM -> 2;
            case PLAYLIST -> 3;
            case ARTIST -> 9;
        };
        Mono<JsonNode> call = ctx.identityKind() == IdentityKind.GUEST
            ? musicuLiteAnonymous("req", "music.search.SearchCgiService", "DoSearchForQQMusicDesktop", Map.of(
                "query", query, "page_num", pageNum, "num_per_page", safeLimit, "search_type", searchType))
            : musicu(ctx, "req", "music.search.SearchCgiService", "DoSearchForQQMusicDesktop", Map.of(
                "query", query, "page_num", pageNum, "num_per_page", safeLimit, "search_type", searchType));
        return call
            .map(data -> {
                JsonNode body = data.path("body");
                int total = data.path("meta").path("sum").asInt(0);
                return switch (scope) {
                    case TRACK -> {
                        List<Track> items = new ArrayList<>();
                        for (JsonNode s : body.path("song").path("list")) items.add(mapTrack(s));
                        yield new SearchResult(scope, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total), null, null, null);
                    }
                    case ALBUM -> {
                        List<AlbumSummary> items = new ArrayList<>();
                        for (JsonNode a : body.path("album").path("list")) {
                            String mid = a.path("albumMID").asText();
                            items.add(new AlbumSummary(new ResourceRef(ID, null, ResourceKind.ALBUM, mid),
                                a.path("albumName").asText(""), String.format(COVER_TEMPLATE, mid), coverProxyRefForAlbumMid(mid), null));
                        }
                        yield new SearchResult(scope, null, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total), null, null);
                    }
                    case ARTIST -> {
                        List<ArtistSummary> items = new ArrayList<>();
                        for (JsonNode ar : body.path("singer").path("list")) {
                            String pic = upgradeHttps(ar.path("singerPic").asText(null));
                            items.add(new ArtistSummary(new ResourceRef(ID, null, ResourceKind.ARTIST, ar.path("singerMID").asText()),
                                ar.path("singerName").asText(""), pic, coverProxyRefForUrl(pic)));
                        }
                        yield new SearchResult(scope, null, null, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total), null);
                    }
                    case PLAYLIST -> {
                        List<PlaylistSummary> items = new ArrayList<>();
                        for (JsonNode p : body.path("songlist").path("list")) {
                            String pic = upgradeHttps(p.path("imgurl").asText(null));
                            items.add(new PlaylistSummary(
                                new ResourceRef(ID, null, ResourceKind.PLAYLIST, p.path("dissid").asText()),
                                p.path("dissname").asText(""), p.path("introduction").asText(""),
                                pic, coverProxyRefForUrl(pic),
                                p.path("creator").path("name").asText(""), "", p.path("song_count").asInt(0),
                                false, false, ""));
                        }
                        yield new SearchResult(scope, null, null, null, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total));
                    }
                };
            });
    }

    @Override
    public Mono<List<ExploreBlock>> homeBlocks(CallerContext ctx, int limit) {
        return charts(ctx).map(list -> List.of(
            new ExploreBlock("qq-charts", "QQ 音乐排行榜", "charts",
                list.subList(0, Math.min(list.size(), Math.max(1, limit))), List.of(), List.of())));
    }

    @Override
    public Mono<List<PlaylistSummary>> charts(CallerContext ctx) {
        return musicu(ctx, "req", "musicToplist.ToplistInfoServer", "GetAll", Map.of())
            .map(data -> {
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode group : data.path("group")) {
                    for (JsonNode top : group.path("toplist")) {
                        String pic = upgradeHttps(top.path("frontPicUrl").asText(null));
                        out.add(new PlaylistSummary(
                            new ResourceRef(ID, null, ResourceKind.PLAYLIST, top.path("topId").asText()),
                            top.path("title").asText(""), top.path("intro").asText(""),
                            pic, coverProxyRefForUrl(pic), "QQ 音乐", "",
                            top.path("totalNum").asInt(0), false, false, top.path("period").asText("")));
                    }
                }
                return out;
            });
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        String quality = (requestedQuality == null || requestedQuality.isBlank()) ? "standard" : requestedQuality;
        List<String> ladder = switch (quality.toLowerCase(Locale.ROOT)) {
            case "lossless", "hires" -> List.of("F000", "M800", "M500", "C400");
            case "exhigh", "higher" -> List.of("M800", "M500", "C400");
            default -> List.of("M500", "C400");
        };
        String uin = ctx.identityKind() == IdentityKind.USER ? ctx.credentials().getOrDefault("uin", "0") : "0";
        return Flux.fromIterable(ladder)
            .concatMap(prefix -> requestPlayForPrefix(ctx, trackId, quality, prefix, uin))
            .takeUntil(res -> res.status() == PlayStatus.FULL)
            .collectList()
            .map(candidates -> {
                for (PlayResolution r : candidates) {
                    if (r.status() == PlayStatus.FULL) return r;
                }
                if (!candidates.isEmpty()) {
                    return candidates.get(0);
                }
                return PlayResolution.unavailable(quality, ctx.identityKind(), "QQ track unavailable or requires VIP");
            });
    }

    private Mono<PlayResolution> requestPlayForPrefix(
        CallerContext ctx, String trackId, String requestedQuality, String prefix, String uin
    ) {
        String ext = switch (prefix) {
            case "F000" -> ".flac";
            case "C400" -> ".m4a";
            default -> ".mp3";
        };
        String filename = prefix + trackId + trackId + ext;
        return musicu(ctx, "req", "music.vkey.GetVkey", "UrlGetVkey", Map.of(
            "guid", ctx.deviceCredentials().getOrDefault("guid", "10000"),
            "songmid", List.of(trackId),
            "filename", List.of(filename),
            "songtype", List.of(0),
            "uin", uin,
            "loginflag", ctx.identityKind() == IdentityKind.USER ? 1 : 0,
            "platform", "20"))
            .flatMap(data -> {
                JsonNode midInfo = data.path("midurlinfo").path(0);
                String purl = midInfo.path("purl").asText("");
                if (purl.isBlank()) {
                    return Mono.empty();
                }
                String sip = data.path("sip").isArray() && !data.path("sip").isEmpty()
                    ? upgradeHttps(data.path("sip").get(0).asText(DEFAULT_STREAM_HOST))
                    : DEFAULT_STREAM_HOST;
                String fullUrl = purl.startsWith("http") ? upgradeHttps(purl) : (sip.endsWith("/") ? sip + purl : sip + "/" + purl);
                boolean isTrial = midInfo.path("wififromtag").asText("").contains("try")
                    || purl.contains("RS02") || midInfo.path("auth_switch").asInt(0) == 16842753;
                // 试听原曲起点未知时严格填 null，绝不伪造成 0
                TrialWindow trial = isTrial
                    ? new TrialWindow(null, null, midInfo.has("try_duration") ? midInfo.get("try_duration").asLong() * 1000L : 60_000L)
                    : null;
                String actualQuality = switch (prefix) {
                    case "F000" -> "lossless";
                    case "M800" -> "exhigh";
                    default -> "standard";
                };
                String codec = switch (prefix) {
                    case "F000" -> "flac";
                    case "C400" -> "aac";
                    default -> "mp3";
                };
                String container = switch (prefix) {
                    case "F000" -> "flac";
                    case "C400" -> "m4a";
                    default -> "mp3";
                };
                long bitrate = switch (prefix) {
                    case "F000" -> 900_000L;
                    case "M800" -> 320_000L;
                    case "C400" -> 96_000L;
                    default -> 128_000L;
                };
                return Mono.just(new PlayResolution(
                    isTrial ? PlayStatus.TRIAL : PlayStatus.FULL,
                    new DirectHttpsUrl(fullUrl, false),
                    trial,
                    requestedQuality,
                    actualQuality,
                    codec,
                    container,
                    bitrate,
                    null,
                    clock.now().plus(Duration.ofMinutes(15)),
                    ctx.identityKind(),
                    isTrial ? "仅支持试听片段" : null));
            });
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        return musicu(ctx, "req", "music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo", Map.of(
            "songMID", trackId, "crypt", 0, "lrc_t", 0, "trans", 1, "roma", 1))
            .map(data -> {
                List<LyricTrack> tracks = new ArrayList<>();
                decodeBase64Lyric(tracks, data.path("lyric").asText(""), "orig", "main");
                decodeBase64Lyric(tracks, data.path("trans").asText(""), "zh-CN", "translation");
                decodeBase64Lyric(tracks, data.path("roma").asText(""), "und", "romanization");
                return new LyricDocument(new ResourceRef(ID, null, ResourceKind.TRACK, trackId), false, false, tracks);
            });
    }

    @Override
    public int purgeExpiredSessions() {
        return mqttSessions.purgeExpired();
    }

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        String channel = normalizeChannel(flowId);
        String qimei = deviceFields.getOrDefault("qimei", randomHex(36));
        String guid = deviceFields.getOrDefault("guid", String.valueOf(100_000_000L + RANDOM.nextInt(800_000_000)));
        var deadline = clock.now().plus(Duration.ofSeconds(120));
        return switch (channel) {
            case "wechat" -> startWechatQr(qimei, guid, deadline);
            case "ptlogin" -> startPtloginQr(qimei, guid, deadline);
            case "qq", "qqmusic" -> startMqttQr(channel, qimei, guid, deadline);
            default -> Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported QQ auth flow: " + flowId));
        };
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

    private Mono<AuthStartResult> startMqttQr(String channel, String qimei, String guid, java.time.Instant deadline) {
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
                long expSec = data.path("expiresIn").asLong(120L);
                var realDeadline = clock.now().plusSeconds(Math.max(30L, Math.min(expSec, 300L)));
                AtomicReference<Runnable> stopperRef = new AtomicReference<>();
                var session = mqttSessions.register(qrcodeId, channel, realDeadline, () -> {
                    Runnable s = stopperRef.get();
                    if (s != null) s.run();
                });
                AuthStartResult startResult = new AuthStartResult(
                    channel, qrcodeId, null, dataUrl, false, false, realDeadline,
                    Map.of("channel", channel, "qrKey", qrcodeId, "qimei", qimei, "guid", guid),
                    "qqmusic".equals(channel) ? "请使用 QQ 音乐 App 扫码（MQTT 5.0）" : "请使用手机 QQ 扫码（MQTT 5.0）");
                if (mqttClient == null) {
                    return Mono.just(startResult);
                }
                String clientId = clock.now().toEpochMilli() + String.format("%04d", RANDOM.nextInt(10_000));
                return Mono.fromFuture(mqttClient.startListener(qrcodeId, clientId, session, realDeadline))
                    .doOnNext(stopperRef::set)
                    .thenReturn(startResult)
                    .onErrorMap(err -> {
                        mqttSessions.closeSession(qrcodeId);
                        return new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE,
                            "QQ MQTT 扫码通道握手失败，请改选 wechat / ptlogin 通道重试（不会自动跨通道切换非等价身份）: " + err.getMessage(), err);
                    });
            });
    }

    @Override
    public Mono<AuthPollResult> pollAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String channel = normalizeChannel(flowId);
        if ("qq".equals(channel) || "qqmusic".equals(channel)) {
            String qrKey = sessionState.getOrDefault("qrKey", "");
            return Mono.just(mqttSessions.find(qrKey)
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
                sessionState.get("nickname"), sessionState.get("avatarUrl"), qimei, guid);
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
                .map(d -> parseExchangedCredential("wechat", d, qimei, guid));
        }

        if ("ptlogin".equals(channel)) {
            String checkSigUrl = sessionState.getOrDefault("checkSigUrl", "");
            if (checkSigUrl.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "QQ ptlogin QR not yet confirmed"));
            }
            return exchangePtloginCredential(checkSigUrl, qimei, guid);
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
                return getProfile(probeCtx)
                    .map(prof -> buildConfirmResult(channel, musicid, mqttToken, "",
                        prof.nickname() != null ? prof.nickname() : hintNick,
                        prof.avatarUrl() != null ? prof.avatarUrl() : hintAvatar,
                        accountLoginType, qimei, guid))
                    .onErrorMap(verifyErr -> exchangeErr instanceof MusicException me ? me
                        : new MusicException(MusicErrorCode.AUTH_EXPIRED, "QQ MQTT credential exchange failed", exchangeErr));
            });
    }

    private AuthConfirmResult parseExchangedCredential(String channel, JsonNode d, String qimei, String guid) {
        int defaultLoginType = "wechat".equals(channel) ? 1 : 6;
        return parseExchangedCredential(channel, d, defaultLoginType, null, null, qimei, guid);
    }

    private AuthConfirmResult parseExchangedCredential(
        String channel, JsonNode d, int defaultLoginType, String hintNick, String hintAvatar, String qimei, String guid
    ) {
        String musickey = d.path("musickey").asText("");
        String uin = d.path("str_musicid").asText(d.path("musicid").asText(d.path("uin").asText("")));
        if (musickey.isBlank() || uin.isBlank() || "0".equals(uin)) {
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "QQ credential exchange returned empty uin/musickey");
        }
        int loginType = d.has("loginType") && d.get("loginType").canConvertToInt()
            ? d.get("loginType").asInt(defaultLoginType)
            : defaultLoginType;
        String refreshKey = d.path("refresh_key").asText("");
        String nick = d.path("nick").asText(d.path("nickname").asText(hintNick != null ? hintNick : "QQ-" + uin));
        String avatar = d.path("headimgurl").asText(d.path("avatarUrl").asText(hintAvatar));
        return buildConfirmResult(channel, uin, musickey, refreshKey, nick, avatar, loginType, qimei, guid);
    }

    private AuthConfirmResult buildConfirmResult(
        String channel, String uin, String musickey, String refreshKey,
        String nickname, String avatarUrl, int loginType, String qimei, String guid
    ) {
        Map<String, String> creds = new LinkedHashMap<>();
        creds.put("uin", uin);
        creds.put("musickey", musickey);
        creds.put("channel", channel);
        creds.put("loginType", String.valueOf(loginType));
        if (refreshKey != null && !refreshKey.isBlank()) creds.put("refresh_key", refreshKey);
        UserProfile profile = new UserProfile(uin, nickname == null || nickname.isBlank() ? "QQ-" + uin : nickname,
            upgradeHttps(avatarUrl), false, Map.of("channel", channel, "loginType", String.valueOf(loginType)));
        return new AuthConfirmResult(
            uin, profile, creds, Map.of("qimei", qimei, "guid", guid),
            true, false, clock.now().plus(Duration.ofDays(3)));
    }

    @Override
    public Mono<RefreshResult> refreshCredentials(CallerContext ctx) {
        String refreshKey = ctx.credentials().getOrDefault("refresh_key", "");
        String uin = ctx.credentials().getOrDefault("uin", "");
        if (refreshKey.isBlank() || uin.isBlank()) {
            return Mono.just(new RefreshResult(false, true, Map.of(), null, "Missing refresh_key; rebind required"));
        }
        return musicu(ctx, "req", "music.login.LoginServer", "Login", Map.of(
            "str_musicid", uin, "refresh_key", refreshKey, "musickey", ctx.credentials().getOrDefault("musickey", "")))
            .map(data -> {
                String nextKey = data.path("musickey").asText("");
                if (nextKey.isBlank()) {
                    return new RefreshResult(false, true, Map.of(), null, "Refresh rejected by QQ upstream");
                }
                Map<String, String> updated = new LinkedHashMap<>(ctx.credentials());
                updated.put("musickey", nextKey);
                if (data.has("refresh_key") && !data.path("refresh_key").asText().isBlank()) {
                    updated.put("refresh_key", data.path("refresh_key").asText());
                }
                return new RefreshResult(true, false, updated, clock.now().plus(Duration.ofDays(3)), "Refreshed");
            });
    }

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        String uin = ctx.credentials().getOrDefault("uin", "");
        if (uin.isBlank()) return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing QQ uin"));
        Mono<UserProfile> primary = musicu(ctx, "req", "music.UserInfo.userInfoServer", "GetLoginUserInfo", Map.of())
            .map(d -> {
                JsonNode info = d.path("info");
                String nick = firstNonBlank(
                    info.path("nick").asText(""),
                    info.path("nickname").asText(""),
                    d.path("nick").asText(""),
                    d.path("nickname").asText(""));
                String avatar = upgradeHttps(firstNonBlankOrNull(
                    info.path("logo").asText(""),
                    info.path("headurl").asText(""),
                    info.path("headpic").asText(""),
                    d.path("logo").asText(""),
                    d.path("headurl").asText(""),
                    d.path("headpic").asText("")));
                boolean vip = info.path("vip").asInt(0) > 0
                    || info.path("is_vip").asInt(0) > 0
                    || d.path("vip").asInt(0) > 0
                    || d.path("is_vip").asInt(0) > 0;
                return new UserProfile(uin, nick, avatar, vip, Map.of());
            })
            .onErrorResume(err -> {
                if (err instanceof MusicException me && me.errorCode() == MusicErrorCode.REBIND_REQUIRED) {
                    return Mono.error(me);
                }
                return Mono.just(new UserProfile(uin, "", null, false, Map.of()));
            });

        return primary.flatMap(p -> {
            if (!p.nickname().isBlank() && p.avatarUrl() != null && !p.avatarUrl().isBlank()) {
                return Mono.just(p);
            }
            return fetchProfileHomepage(ctx, uin)
                .map(hp -> {
                    String mergedNick = firstNonBlank(p.nickname(), hp.nickname(), "QQ-" + uin);
                    String mergedAvatar = (p.avatarUrl() != null && !p.avatarUrl().isBlank())
                        ? p.avatarUrl()
                        : hp.avatarUrl();
                    boolean mergedVip = p.vip() || hp.vip();
                    return new UserProfile(uin, mergedNick, mergedAvatar, mergedVip, p.extras());
                })
                .onErrorResume(err -> {
                    if (err instanceof MusicException me && me.errorCode() == MusicErrorCode.REBIND_REQUIRED) {
                        return Mono.error(me);
                    }
                    String fallbackNick = p.nickname().isBlank() ? "QQ-" + uin : p.nickname();
                    return Mono.just(new UserProfile(uin, fallbackNick, p.avatarUrl(), p.vip(), p.extras()));
                });
        });
    }

    private Mono<UserProfile> fetchProfileHomepage(CallerContext ctx, String uin) {
        String musickey = ctx.credentials().getOrDefault("musickey", "");
        String url = "https://c6.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg"
            + "?g_tk=" + hash33(musickey, 5381)
            + "&format=json&inCharset=utf-8&outCharset=utf-8&notice=0&cid=205360838&needNewCode=0"
            + "&loginUin=" + enc(uin)
            + "&hostUin=0&userid=" + enc(uin)
            + "&reqfrom=1&reqtype=0";
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Referer", List.of("https://y.qq.com/"));
        headers.put("User-Agent", List.of(USER_AGENT));
        if (!musickey.isBlank()) {
            headers.put("Cookie", List.of(
                "uin=" + uin + "; qqmusic_uin=" + uin + "; qm_keyst=" + musickey + "; qqmusic_key=" + musickey));
        }
        return http.execute(SafeHttpClient.Request.get(url, headers, null))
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
                    String nick = creator.path("nick").asText("").trim();
                    String avatar = upgradeHttps(creator.path("headpic").asText(null));
                    boolean vip = creator.path("vip").asInt(0) > 0
                        || creator.path("is_vip").asInt(0) > 0
                        || creator.path("vipinfo").path("is_vip").asInt(0) > 0;
                    return new UserProfile(uin, nick, avatar, vip, Map.of());
                } catch (Exception e) {
                    return new UserProfile(uin, "", null, false, Map.of());
                }
            });
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        String uin = ctx.credentials().getOrDefault("uin", "0");
        return musicu(ctx, "req", "music.musicasset.PlaylistBaseRead", "GetPlaylistByUin", Map.of("uin", uin))
            .map(d -> {
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode p : d.path("v_playlist")) {
                    String pic = upgradeHttps(p.path("picUrl").asText(null));
                    out.add(new PlaylistSummary(
                        new ResourceRef(ID, null, ResourceKind.PLAYLIST, p.path("tid").asText(p.path("dirId").asText())),
                        p.path("dirName").asText(""), p.path("desc").asText(""),
                        pic, coverProxyRefForUrl(pic), "", uin,
                        p.path("songNum").asInt(0), true, p.path("dirShow").asInt(1) == 0,
                        String.valueOf(p.path("updateTime").asLong(0L))));
                }
                return out;
            });
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        String method = liked ? "AddSongToPlaylist" : "DelSongFromPlaylist";
        return musicu(ctx, "req", "music.musicasset.PlaylistDetailWrite", method,
            Map.of("dirId", 201, "v_songInfo", List.of(Map.of("songMid", trackId)))).then();
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        return musicu(ctx, "req", "music.musicasset.PlaylistBaseWrite", "AddPlaylist",
            Map.of("dirName", title, "dirShow", isPrivate ? 0 : 1))
            .map(d -> new PlaylistSummary(
                new ResourceRef(ID, null, ResourceKind.PLAYLIST, d.path("tid").asText(d.path("dirId").asText("0"))),
                title, "", null, null, "", ctx.credentials().getOrDefault("uin", ""), 0, true, isPrivate, ""));
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        return musicu(ctx, "req", "music.musicasset.PlaylistBaseWrite", "DelPlaylist",
            Map.of("dirId", playlistId)).then();
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        List<Map<String, String>> list = trackIds.stream().map(m -> Map.of("songMid", m)).toList();
        return musicu(ctx, "req", "music.musicasset.PlaylistDetailWrite", "AddSongToPlaylist",
            Map.of("dirId", playlistId, "v_songInfo", list)).then();
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        List<Map<String, String>> list = trackIds.stream().map(m -> Map.of("songMid", m)).toList();
        return musicu(ctx, "req", "music.musicasset.PlaylistDetailWrite", "DelSongFromPlaylist",
            Map.of("dirId", playlistId, "v_songInfo", list)).then();
    }

    /** 精简版匿名客户端身份（上游仅对该 Profile 开放未登录搜歌）。 */
    private Mono<JsonNode> musicuLiteAnonymous(String key, String module, String method, Map<String, Object> param) {
        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("ct", 11);
        comm.put("cv", "1003006");
        comm.put("v", "1003006");
        comm.put("tmeAppID", "qqmusiclight");
        comm.put("nettype", "NETWORK_WIFI");
        comm.put("udid", "0");
        comm.put("uid", "0");
        comm.put("format", "json");
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/json; charset=utf-8"),
            "Cookie", List.of("tmeLoginType=-1"),
            "User-Agent", List.of("okhttp/3.14.9"));
        return musicuCustom(comm, headers, key, module, method, param);
    }

    private Mono<JsonNode> musicuCustom(
        Map<String, Object> comm,
        Map<String, List<String>> extraHeaders,
        String key, String module, String method, Map<String, Object> param
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("comm", comm);
        payload.put(key, Map.of("module", module, "method", method, "param", param));
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Content-Type", List.of("application/json; charset=utf-8"));
        headers.put("Referer", List.of("https://y.qq.com/"));
        headers.put("User-Agent", List.of(USER_AGENT));
        if (extraHeaders != null) headers.putAll(extraHeaders);
        final byte[] bodyBytes;
        try {
            bodyBytes = MAPPER.writeValueAsBytes(payload);
        } catch (Exception e) {
            return Mono.error(e);
        }
        return http.execute(SafeHttpClient.Request.post(MUSICU_URL, headers, bodyBytes, null))
            .map(resp -> parseMusicuResponse(resp, key));
    }

    private static JsonNode parseMusicuResponse(SafeHttpClient.Response resp, String key) {
        if (resp.status() == 429) throw new MusicException(MusicErrorCode.RATE_LIMITED, "QQ Music rate limited");
        if (resp.status() >= 500) throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "QQ HTTP " + resp.status());
        try {
            JsonNode root = MAPPER.readTree(resp.bodyUtf8());
            JsonNode node = root.path(key);
            int code = node.path("code").asInt(root.path("code").asInt(0));
            if (code == 1000 || code == 200501) {
                throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "QQ credential expired (" + code + ")");
            }
            if (code != 0) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "QQ musicu error code " + code);
            }
            return node.path("data");
        } catch (MusicException me) {
            throw me;
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid QQ musicu JSON", e);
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
        Map<String, Object> comm = new LinkedHashMap<>();
        comm.put("cv", 4747474);
        comm.put("ct", 24);
        comm.put("format", "json");
        comm.put("inCharset", "utf-8");
        comm.put("outCharset", "utf-8");
        comm.put("platform", "yqq.json");
        comm.put("uin", ctx.identityKind() == IdentityKind.USER ? ctx.credentials().getOrDefault("uin", "0") : "0");
        if (ctx.deviceCredentials().containsKey("qimei")) {
            comm.put("QIMEI36", ctx.deviceCredentials().get("qimei"));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("comm", comm);
        payload.put(key, Map.of("module", module, "method", method, "param", param));

        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Content-Type", List.of("application/json; charset=utf-8"));
        headers.put("Referer", List.of("https://y.qq.com/"));
        headers.put("User-Agent", List.of(USER_AGENT));
        if (ctx.identityKind() == IdentityKind.USER) {
            String cookieUin = ctx.credentials().getOrDefault("uin", "");
            String musickey = ctx.credentials().getOrDefault("musickey", "");
            headers.put("Cookie", List.of(
                "uin=" + cookieUin
                    + "; qqmusic_uin=" + cookieUin
                    + "; qm_keyst=" + musickey
                    + "; qqmusic_key=" + musickey));
        }
        final byte[] bodyBytes;
        try {
            bodyBytes = MAPPER.writeValueAsBytes(payload);
        } catch (Exception e) {
            return Mono.error(e);
        }
        return http.execute(SafeHttpClient.Request.post(MUSICU_URL, headers, bodyBytes, null))
            .map(resp -> parseMusicuResponse(resp, key));
    }

    private static Track mapTrack(JsonNode s) {
        String mid = s.path("mid").asText(s.path("songmid").asText(""));
        String id = s.path("id").asText(s.path("songid").asText(""));
        String mediaMid = s.path("file").path("media_mid").asText(mid);
        JsonNode al = s.path("album");
        String albumMid = al.path("mid").asText(s.path("albummid").asText(""));
        String cover = albumMid.isEmpty() ? null : String.format(COVER_TEMPLATE, albumMid);
        List<ArtistSummary> artists = new ArrayList<>();
        for (JsonNode sg : s.path("singer")) {
            artists.add(new ArtistSummary(
                new ResourceRef(ID, null, ResourceKind.ARTIST, sg.path("mid").asText(sg.path("id").asText("0"))),
                sg.path("name").asText(""), null, null));
        }
        int payPlay = s.path("pay").path("pay_play").asInt(s.path("pay").path("payplay").asInt(0));
        AvailabilityHint hint = payPlay == 1 ? AvailabilityHint.VIP_OR_PAID : AvailabilityHint.FREE_FULL;
        Map<String, String> opaque = new LinkedHashMap<>();
        opaque.put("songmid", mid);
        if (!id.isEmpty()) opaque.put("songid", id);
        if (!mediaMid.isEmpty()) opaque.put("mediaMid", mediaMid);
        ResourceRef coverProxy = coverProxyRefForAlbumMid(albumMid);
        return new Track(
            new ResourceRef(ID, null, ResourceKind.TRACK, mid.isEmpty() ? id : mid),
            s.path("name").asText(s.path("title").asText("")),
            artists,
            albumMid.isEmpty() ? null : new AlbumSummary(new ResourceRef(ID, null, ResourceKind.ALBUM, albumMid),
                al.path("name").asText(al.path("title").asText("")), cover, coverProxy, null),
            s.path("interval").asLong(0L) * 1000L,
            cover,
            coverProxy,
            false,
            hint,
            opaque);
    }

    private static void decodeBase64Lyric(List<LyricTrack> target, String b64, String lang, String role) {
        if (b64 == null || b64.isBlank()) return;
        try {
            String decoded = new String(Base64.getDecoder().decode(b64.trim()), StandardCharsets.UTF_8);
            if (!decoded.isBlank()) {
                String plain = decoded.replaceAll("\\[[^\\]]*\\]", "").trim();
                target.add(new LyricTrack(lang, role, "lrc", "1", "ms", decoded, plain));
            }
        } catch (IllegalArgumentException ignored) {
            target.add(new LyricTrack(lang, role, "lrc", "1", "ms", b64, b64));
        }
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

    @Override
    public java.util.Optional<ParsedLink> parseShareLink(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return java.util.Optional.empty();
        var lower = rawInput;
        var song = java.util.regex.Pattern.compile(
            "y\\.qq\\.com/[^\\s]*?(?:songDetail/|song/)([A-Za-z0-9]{6,32})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(lower);
        if (song.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.TRACK, song.group(1)));
        }
        var songParam = java.util.regex.Pattern.compile(
            "y\\.qq\\.com/[^\\s]*?[?&]songmid=([A-Za-z0-9]{6,32})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(lower);
        if (songParam.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.TRACK, songParam.group(1)));
        }
        var playlist = java.util.regex.Pattern.compile(
            "y\\.qq\\.com/[^\\s]*?(?:playlist/|playsquare/|details\\.html\\?[^\\s]*?(?:id|tid)=|taoge\\.html\\?[^\\s]*?id=)([0-9]{4,20})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(lower);
        if (playlist.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.PLAYLIST, playlist.group(1)));
        }
        var album = java.util.regex.Pattern.compile(
            "y\\.qq\\.com/[^\\s]*?(?:albumDetail/|album/)([A-Za-z0-9]{6,32})",
            java.util.regex.Pattern.CASE_INSENSITIVE
        ).matcher(lower);
        if (album.find()) {
            return java.util.Optional.of(new ParsedLink(cn.sky.music.spi.ResourceKind.ALBUM, album.group(1)));
        }
        return java.util.Optional.empty();
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        if (ref == null || ref.kind() != ResourceKind.COVER) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "QQ media proxy only supports cover resources"));
        }
        String itemId = ref.itemId();
        String targetUrl;
        if (itemId.startsWith("a:")) {
            String albumMid = itemId.substring(2);
            if (!VALID_ALBUM_MID.matcher(albumMid).matches()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Invalid QQ albumMid cover ref"));
            }
            targetUrl = String.format(COVER_TEMPLATE, albumMid);
        } else if (itemId.startsWith("u:")) {
            try {
                byte[] bytes = B64_URL_DEC.decode(itemId.substring(2));
                String decoded = new String(bytes, StandardCharsets.UTF_8);
                targetUrl = validateAllowedCoverUrl(decoded);
            } catch (IllegalArgumentException e) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Malformed QQ cover proxy URL"));
            }
        } else {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Unsupported QQ cover proxy ref"));
        }
        if (targetUrl == null) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Disallowed QQ cover host or URL"));
        }
        return Mono.just(new UpstreamMediaRequest(
            "GET",
            targetUrl,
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

    private static ResourceRef coverProxyRefForUrl(String rawUrl) {
        String valid = validateAllowedCoverUrl(rawUrl);
        if (valid == null || valid.getBytes(StandardCharsets.UTF_8).length > MAX_COVER_URL_BYTES) {
            return null;
        }
        return new ResourceRef(ID, null, ResourceKind.COVER,
            "u:" + B64_URL_ENC.encodeToString(valid.getBytes(StandardCharsets.UTF_8)));
    }

    private static String validateAllowedCoverUrl(String rawUrl) {
        String norm = upgradeHttps(rawUrl == null ? null : rawUrl.trim());
        if (norm == null || norm.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(norm);
            if (!"https".equalsIgnoreCase(uri.getScheme())) return null;
            if (uri.getRawUserInfo() != null) return null;
            int port = uri.getPort();
            if (port != -1 && port != 443) return null;
            String host = uri.getHost();
            if (host == null) return null;
            String lower = host.toLowerCase(Locale.ROOT);
            boolean allowed = "y.gtimg.cn".equals(lower)
                || lower.endsWith(".gtimg.cn")
                || lower.endsWith(".qpic.cn")
                || "q.qlogo.cn".equals(lower)
                || lower.endsWith(".qlogo.cn");
            return allowed ? uri.toString() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String randomHex(int chars) {
        byte[] b = new byte[(chars + 1) / 2];
        RANDOM.nextBytes(b);
        return HEX.formatHex(b).substring(0, chars);
    }
}
