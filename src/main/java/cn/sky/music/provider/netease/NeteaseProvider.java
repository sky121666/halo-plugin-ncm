package cn.sky.music.provider.netease;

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
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.TrialWindow;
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
import cn.sky.music.spi.model.MusicModels.SuggestItem;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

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
    MusicProvider.LibraryWriteCapability {

    public static final String ID = "netease";
    private static final String BASE = "https://music.163.com";
    private static final String USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final Set<String> VALID_LEVELS = Set.of(
        "standard", "higher", "exhigh", "lossless", "hires", "jyeffect", "sky", "jymaster");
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
            CapabilityFamily.LIBRARY_WRITE
        ),
        List.of(
            new AuthFlowDescriptor("qr", AuthFlowKind.QR, "网易云 App 扫码", true, false, List.of()),
            new AuthFlowDescriptor("sms", AuthFlowKind.SMS, "手机短信验证码", true, false, List.of("phone", "countryCode", "captcha")),
            new AuthFlowDescriptor("password", AuthFlowKind.PASSWORD, "手机号密码", true, false, List.of("phone", "countryCode", "password"))
        ),
        Set.of("lrc", "yrc"),
        true,
        List.of()
    );

    private final SafeHttpClient http;
    private final MusicClock clock;
    private final AtomicReference<GuestSession> guestSession = new AtomicReference<>();

    private record GuestSession(String cookie, Instant expiresAt) {
    }

    public NeteaseProvider(SafeHttpClient http, MusicClock clock) {
        this.http = http;
        this.clock = clock;
    }

    @Override
    public ProviderDescriptor descriptor() {
        return DESCRIPTOR;
    }

    // ---- Catalog ----

    @Override
    public Mono<List<Track>> getTracks(CallerContext ctx, List<String> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return Mono.just(List.of());
        List<Map<String, String>> c = trackIds.stream().map(id -> Map.of("id", id)).toList();
        return weapi(ctx, "/weapi/v3/song/detail", Map.of("c", toJson(c)))
            .map(root -> {
                Map<String, JsonNode> privById = new LinkedHashMap<>();
                for (JsonNode p : root.path("privileges")) {
                    privById.put(p.path("id").asText(), p);
                }
                List<Track> out = new ArrayList<>();
                for (JsonNode s : root.path("songs")) {
                    out.add(mapTrack(s, privById.get(s.path("id").asText())));
                }
                return out;
            });
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return weapi(ctx, "/weapi/v1/album/" + urlEncode(albumId), Map.of())
            .map(root -> {
                JsonNode a = root.path("album");
                AlbumSummary summary = mapAlbum(a);
                List<ArtistSummary> artists = mapArtists(a.path("artists"));
                List<Track> tracks = new ArrayList<>();
                for (JsonNode s : root.path("songs")) {
                    tracks.add(mapTrack(s, s.path("privilege")));
                }
                return new AlbumDetail(summary, artists, a.path("description").asText(""), tracks);
            });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return weapi(ctx, "/weapi/v1/artist/" + urlEncode(artistId), Map.of())
            .map(root -> {
                JsonNode ar = root.path("artist");
                ArtistSummary summary = new ArtistSummary(
                    new ResourceRef(ID, null, ResourceKind.ARTIST, ar.path("id").asText(artistId)),
                    ar.path("name").asText(""),
                    NeteaseCrypto.upgradeKnownCdnToHttps(ar.path("picUrl").asText(null)),
                    null);
                List<Track> hot = new ArrayList<>();
                for (JsonNode s : root.path("hotSongs")) {
                    hot.add(mapTrack(s, s.path("privilege")));
                }
                return new ArtistDetail(summary, ar.path("briefDesc").asText(""), hot, List.of());
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 500));
        return weapi(ctx, "/weapi/v6/playlist/detail", Map.of("id", playlistId, "n", 100000, "s", 0))
            .flatMap(root -> {
                JsonNode pl = root.path("playlist");
                if (pl.isMissingNode() || pl.isNull()) {
                    return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Playlist not found"));
                }
                boolean isPrivate = pl.path("privacy").asInt(0) == 10;
                if (isPrivate && ctx.identityKind() == IdentityKind.GUEST) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Private playlist requires binding"));
                }
                PlaylistSummary summary = mapPlaylist(pl, ctx);
                List<String> allIds = new ArrayList<>();
                for (JsonNode tid : pl.path("trackIds")) {
                    allIds.add(tid.path("id").asText());
                }
                int total = allIds.isEmpty() ? pl.path("tracks").size() : allIds.size();
                if (allIds.isEmpty()) {
                    List<Track> inline = new ArrayList<>();
                    JsonNode arr = pl.path("tracks");
                    for (int i = safeOffset; i < Math.min(arr.size(), safeOffset + safeLimit); i++) {
                        inline.add(mapTrack(arr.get(i), null));
                    }
                    return Mono.just(new PlaylistDetail(summary, inline, safeOffset + inline.size() < total, total));
                }
                int end = Math.min(allIds.size(), safeOffset + safeLimit);
                if (safeOffset >= end) {
                    return Mono.just(new PlaylistDetail(summary, List.of(), false, total));
                }
                return getTracks(ctx, allIds.subList(safeOffset, end))
                    .map(tracks -> new PlaylistDetail(summary, tracks, end < total, total));
            });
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
        return weapi(ctx, "/weapi/cloudsearch/get/web", Map.of(
            "s", query, "type", type, "offset", safeOffset, "limit", safeLimit, "total", true))
            .map(root -> {
                JsonNode res = root.path("result");
                return switch (scope) {
                    case TRACK -> {
                        List<Track> items = new ArrayList<>();
                        for (JsonNode s : res.path("songs")) items.add(mapTrack(s, s.path("privilege")));
                        int total = res.path("songCount").asInt(items.size());
                        yield new SearchResult(scope, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total), null, null, null);
                    }
                    case ALBUM -> {
                        List<AlbumSummary> items = new ArrayList<>();
                        for (JsonNode a : res.path("albums")) items.add(mapAlbum(a));
                        int total = res.path("albumCount").asInt(items.size());
                        yield new SearchResult(scope, null, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total), null, null);
                    }
                    case ARTIST -> {
                        List<ArtistSummary> items = mapArtists(res.path("artists"));
                        int total = res.path("artistCount").asInt(items.size());
                        yield new SearchResult(scope, null, null, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total), null);
                    }
                    case PLAYLIST -> {
                        List<PlaylistSummary> items = new ArrayList<>();
                        for (JsonNode p : res.path("playlists")) items.add(mapPlaylist(p, ctx));
                        int total = res.path("playlistCount").asInt(items.size());
                        yield new SearchResult(scope, null, null, null, new PageResult<>(items, safeOffset, safeLimit, total, safeOffset + items.size() < total));
                    }
                };
            });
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
            .map(root -> {
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode p : root.path("list")) out.add(mapPlaylist(p, ctx));
                return out;
            });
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
                List<PlaylistSummary> items = new ArrayList<>();
                for (JsonNode p : root.path("playlists")) items.add(mapPlaylist(p, ctx));
                int total = root.path("total").asInt(items.size());
                return new PageResult<>(items, safeOffset, safeLimit, total, root.path("more").asBoolean(safeOffset + items.size() < total));
            });
    }

    // ---- Playback ----

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        String level = (requestedQuality != null && VALID_LEVELS.contains(requestedQuality)) ? requestedQuality : "standard";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ids", toJson(List.of(trackId)));
        payload.put("level", level);
        payload.put("encodeType", "flac");
        return eapi(ctx, "/api/song/enhance/player/url/v1", payload)
            .map(root -> {
                JsonNode item = root.path("data").path(0);
                String rawUrl = item.path("url").isTextual() ? item.path("url").asText() : null;
                if (rawUrl == null || rawUrl.isBlank() || "null".equals(rawUrl)) {
                    return PlayResolution.unavailable(level, ctx.identityKind(), "No playable stream available");
                }
                String url = NeteaseCrypto.upgradeKnownCdnToHttps(rawUrl);
                JsonNode trialNode = item.path("freeTrialInfo");
                boolean isTrial = trialNode.isObject() && !trialNode.isEmpty();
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
                long expiSec = item.path("expi").asLong(1200L);
                Double gain = item.has("gain") && item.get("gain").isNumber() ? item.get("gain").asDouble() : null;
                String type = item.path("type").asText("mp3").toLowerCase();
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
                    clock.now().plusSeconds(Math.max(60L, Math.min(expiSec, 1200L))),
                    ctx.identityKind(),
                    isTrial ? "仅支持试听片段" : null);
            });
    }

    // ---- Lyrics ----

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        Map<String, Object> body = Map.of(
            "id", trackId, "cp", false, "tv", 0, "lv", 0, "rv", 0, "kv", 0, "yv", 0, "ytv", 0, "yrv", 0);
        return eapi(ctx, "/api/song/lyric/v1", body)
            .map(root -> {
                List<LyricTrack> tracks = new ArrayList<>();
                addLyricIfPresent(tracks, root.path("yrc").path("lyric").asText(""), "orig", "main", "yrc", "ms");
                addLyricIfPresent(tracks, root.path("lrc").path("lyric").asText(""), "orig", "main", "lrc", "ms");
                addLyricIfPresent(tracks, root.path("tlyric").path("lyric").asText(""), "zh-CN", "translation", "lrc", "ms");
                addLyricIfPresent(tracks, root.path("romalrc").path("lyric").asText(""), "und", "romanization", "lrc", "ms");
                boolean instrumental = root.path("pureMusic").asBoolean(false);
                return new LyricDocument(new ResourceRef(ID, null, ResourceKind.TRACK, trackId), instrumental, false, tracks);
            });
    }

    // ---- Auth ----

    @Override
    public Mono<AuthStartResult> startAuth(
        String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
    ) {
        String devId = deviceFields.getOrDefault("deviceId", NeteaseCrypto.randomDeviceIdHex());
        return switch (flowId) {
            case "qr" -> rawEapi("/api/login/qrcode/unikey", Map.of("type", 3), devId)
                .map(resp -> {
                    String key = resp.json().path("unikey").asText("");
                    if (key.isEmpty()) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Failed to obtain NetEase QR unikey");
                    }
                    String qrUrl = "https://music.163.com/login?codekey=" + urlEncode(key);
                    return new AuthStartResult("qr", key, qrUrl, null, false, false,
                        clock.now().plus(Duration.ofMinutes(3)),
                        Map.of("unikey", key, "deviceId", devId), "请使用网易云音乐 App 扫码");
                });
            case "sms" -> {
                String phone = requireField(input, "phone");
                String ctcode = input.getOrDefault("countryCode", "86");
                yield rawWeapi("/weapi/sms/captcha/sent", Map.of("cellphone", phone, "ctcode", ctcode), "os=pc; deviceId=" + devId)
                    .map(resp -> new AuthStartResult("sms", null, null, null, true, true,
                        clock.now().plus(Duration.ofMinutes(5)),
                        Map.of("phone", phone, "countryCode", ctcode, "deviceId", devId), "验证码已发送"));
            }
            case "password" -> Mono.just(new AuthStartResult("password", null, null, null, false, true,
                clock.now().plus(Duration.ofMinutes(5)), Map.of("deviceId", devId), "请提交手机号与密码"));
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
        return rawEapi("/api/login/qrcode/client/login", Map.of("key", key, "type", 3), devId)
            .map(resp -> {
                int code = resp.json().path("code").asInt(0);
                String msg = resp.json().path("message").asText("");
                return switch (code) {
                    case 800 -> new AuthPollResult(PollState.EXPIRED, "800", "qr_expired", "二维码已过期，请刷新", msg, null, null, false, Map.of(), Map.of());
                    case 801 -> new AuthPollResult(PollState.WAITING, "801", null, null, msg, null, null, false, Map.of(), Map.of());
                    case 802 -> new AuthPollResult(PollState.SCANNED, "802", null, null, msg,
                        resp.json().path("nickname").asText(null),
                        NeteaseCrypto.upgradeKnownCdnToHttps(resp.json().path("avatarUrl").asText(null)),
                        false, Map.of(), Map.of());
                    case 803 -> new AuthPollResult(PollState.CONFIRMED, "803", null, null, msg, null, null, false,
                        Map.of("cookie", resp.cookieHeader(), "deviceId", devId),
                        Map.of("cookie", resp.cookieHeader()));
                    default -> new AuthPollResult(PollState.REJECTED, String.valueOf(code), "upstream_rejected",
                        "扫码确认被拒绝", msg, null, null, false, Map.of(), Map.of());
                };
            });
    }

    @Override
    public Mono<AuthConfirmResult> confirmAuth(
        String flowId, String serverId, String serverBaseUrl,
        Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields
    ) {
        String devId = sessionState.getOrDefault("deviceId",
            deviceFields.getOrDefault("deviceId", NeteaseCrypto.randomDeviceIdHex()));
        Mono<String> cookieMono = switch (flowId) {
            case "qr" -> {
                String c = sessionState.get("cookie");
                yield (c == null || c.isBlank())
                    ? Mono.error(new MusicException(MusicErrorCode.CONFLICT, "QR login not yet confirmed"))
                    : Mono.just(c);
            }
            case "sms" -> {
                String phone = input.getOrDefault("phone", sessionState.getOrDefault("phone", ""));
                String ctcode = input.getOrDefault("countryCode", sessionState.getOrDefault("countryCode", "86"));
                String captcha = requireField(input, "captcha");
                yield rawWeapi("/weapi/login/cellphone",
                    Map.of("phone", phone, "countrycode", ctcode, "captcha", captcha, "rememberLogin", "true"),
                    "os=pc; deviceId=" + devId)
                    .map(NeteaseProvider::requireLoginOkCookie);
            }
            case "password" -> {
                String phone = requireField(input, "phone");
                String ctcode = input.getOrDefault("countryCode", "86");
                String pwd = requireField(input, "password");
                yield rawWeapi("/weapi/login/cellphone",
                    Map.of("phone", phone, "countrycode", ctcode, "password", NeteaseCrypto.md5Hex(pwd), "rememberLogin", "true"),
                    "os=pc; deviceId=" + devId)
                    .map(NeteaseProvider::requireLoginOkCookie);
            }
            default -> Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Unsupported flow: " + flowId));
        };
        return cookieMono.flatMap(cookie -> {
            if (cookie == null || cookie.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "Upstream did not issue session cookie"));
            }
            CallerContext temp = CallerContext.user("pending", "pending", null, null, null,
                Map.of("cookie", cookie), Map.of("deviceId", devId));
            return getProfile(temp).map(profile -> new AuthConfirmResult(
                profile.accountId(),
                profile,
                Map.of("cookie", cookie),
                Map.of("deviceId", devId),
                false,
                false,
                clock.now().plus(Duration.ofDays(14))));
        });
    }

    // ---- Library Read / Write ----

    @Override
    public Mono<UserProfile> getProfile(CallerContext ctx) {
        return weapi(ctx, "/weapi/nuser/account/get", Map.of())
            .map(root -> {
                JsonNode acc = root.path("account");
                JsonNode p = root.path("profile");
                String uid = acc.path("id").asText("");
                if (uid.isEmpty() || "0".equals(uid)) {
                    throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "NetEase account session invalid or expired");
                }
                return new UserProfile(
                    uid,
                    p.path("nickname").asText(acc.path("userName").asText("user-" + uid)),
                    NeteaseCrypto.upgradeKnownCdnToHttps(p.path("avatarUrl").asText(null)),
                    acc.path("vipType").asInt(0) > 0,
                    Map.of("vipType", String.valueOf(acc.path("vipType").asInt(0))));
            });
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        return getProfile(ctx).flatMap(profile ->
            weapi(ctx, "/weapi/user/playlist", Map.of("uid", profile.accountId(), "limit", 200, "offset", 0, "includeVideo", true))
                .map(root -> {
                    List<PlaylistSummary> out = new ArrayList<>();
                    for (JsonNode p : root.path("playlist")) out.add(mapPlaylist(p, ctx));
                    return out;
                }));
    }

    @Override
    public Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
        return getProfile(ctx).flatMap(profile ->
            weapi(ctx, "/weapi/song/like/get", Map.of("uid", profile.accountId()))
                .map(root -> {
                    Set<String> ids = new LinkedHashSet<>();
                    for (JsonNode id : root.path("ids")) ids.add(id.asText());
                    return Set.copyOf(ids);
                }));
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        return weapi(ctx, "/weapi/radio/like", Map.of("alg", "itembased", "trackId", trackId, "like", liked, "time", "3")).then();
    }

    @Override
    public Mono<PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
        return weapi(ctx, "/weapi/playlist/create", Map.of("name", title, "privacy", isPrivate ? 10 : 0, "type", "NORMAL"))
            .map(root -> mapPlaylist(root.path("playlist"), ctx));
    }

    @Override
    public Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
        return weapi(ctx, "/weapi/playlist/remove", Map.of("ids", toJson(List.of(playlistId)))).then();
    }

    @Override
    public Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
        return weapi(ctx, "/weapi/playlist/manipulate/tracks",
            Map.of("op", "add", "pid", playlistId, "trackIds", toJson(trackIds), "imme", "true")).then();
    }

    @Override
    public Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
        return weapi(ctx, "/weapi/playlist/manipulate/tracks",
            Map.of("op", "del", "pid", playlistId, "trackIds", toJson(trackIds), "imme", "true")).then();
    }

    @Override
    public Mono<Void> setPlaylistSubscribed(CallerContext ctx, String playlistId, boolean subscribed) {
        String path = subscribed ? "/weapi/playlist/subscribe" : "/weapi/playlist/unsubscribe";
        return weapi(ctx, path, Map.of("id", playlistId)).then();
    }

    // ---- Internal HTTP helpers ----

    private record RawResp(JsonNode json, String cookieHeader) {
    }

    private Mono<String> resolveCookie(CallerContext ctx) {
        if (ctx.identityKind() == IdentityKind.USER) {
            String c = ctx.credentials().get("cookie");
            if (c == null || c.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing NetEase user cookie"));
            }
            String devId = ctx.deviceCredentials().getOrDefault("deviceId", "");
            return Mono.just(devId.isEmpty() ? c : c + "; deviceId=" + devId);
        }
        GuestSession cached = guestSession.get();
        if (cached != null && clock.now().isBefore(cached.expiresAt())) {
            return Mono.just(cached.cookie());
        }
        String devId = NeteaseCrypto.randomDeviceIdHex();
        String encoded = NeteaseCrypto.encodeAnonymousUsername(devId);
        return rawWeapi("/weapi/register/anonimous", Map.of("username", encoded), "os=pc; deviceId=" + devId)
            .map(resp -> {
                String c = resp.cookieHeader().isBlank() ? "os=pc; deviceId=" + devId : resp.cookieHeader() + "; deviceId=" + devId;
                guestSession.set(new GuestSession(c, clock.now().plus(Duration.ofHours(6))));
                return c;
            });
    }

    private Mono<JsonNode> weapi(CallerContext ctx, String path, Map<String, Object> body) {
        return resolveCookie(ctx).flatMap(cookie -> rawWeapi(path, body, cookie)).map(RawResp::json);
    }

    private Mono<RawResp> rawWeapi(String path, Map<String, Object> body, String cookie) {
        Map<String, Object> mutable = new LinkedHashMap<>(body);
        mutable.putIfAbsent("csrf_token", extractCsrf(cookie));
        Map<String, String> enc = NeteaseCrypto.weapi(toJson(mutable));
        byte[] form = formEncode(enc).getBytes(StandardCharsets.UTF_8);
        Map<String, List<String>> headers = Map.of(
            "Content-Type", List.of("application/x-www-form-urlencoded"),
            "User-Agent", List.of(USER_AGENT),
            "Referer", List.of(BASE),
            "Cookie", List.of(cookie == null ? "" : cookie)
        );
        return http.execute(SafeHttpClient.Request.post(BASE + path, headers, form, null))
            .map(resp -> parseJsonResponse(resp, false));
    }

    private Mono<RawResp> rawEapi(String apiPath, Map<String, Object> body, String deviceId) {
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
        header.put("requestId", nowMs + "_" + String.format("%04d", Math.floorMod(nowMs, 1000L)));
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

    private Mono<JsonNode> eapi(CallerContext ctx, String apiPath, Map<String, Object> body) {
        return resolveCookie(ctx).flatMap(cookie -> {
            Map<String, Object> mutable = new LinkedHashMap<>(body);
            mutable.put("header", toJson(Map.of("os", "pc", "appver", "3.0.18.203152", "channel", "netease")));
            Map<String, String> enc = NeteaseCrypto.eapi(apiPath, toJson(mutable));
            byte[] form = formEncode(enc).getBytes(StandardCharsets.UTF_8);
            String url = "https://interface.music.163.com" + apiPath.replaceFirst("^/api/", "/eapi/");
            Map<String, List<String>> headers = Map.of(
                "Content-Type", List.of("application/x-www-form-urlencoded"),
                "User-Agent", List.of(USER_AGENT),
                "Referer", List.of(BASE),
                "Cookie", List.of(cookie)
            );
            return http.execute(SafeHttpClient.Request.post(url, headers, form, null))
                .map(resp -> parseJsonResponse(resp, true).json());
        });
    }

    private static RawResp parseJsonResponse(SafeHttpClient.Response resp, boolean allowEapiDecrypt) {
        if (resp.status() == 429) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "NetEase rate limited");
        }
        if (resp.status() >= 500) {
            throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "NetEase upstream HTTP " + resp.status());
        }
        byte[] bytes = resp.body();
        String text = new String(bytes, StandardCharsets.UTF_8);
        JsonNode root;
        try {
            root = MAPPER.readTree(text);
        } catch (Exception first) {
            if (allowEapiDecrypt && bytes.length > 0) {
                try {
                    root = MAPPER.readTree(NeteaseCrypto.eapiResDecrypt(bytes, false));
                } catch (Exception second) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid NetEase encrypted payload", second);
                }
            } else {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid NetEase JSON response", first);
            }
        }
        int code = root.path("code").asInt(200);
        if (code == 301) {
            throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "NetEase login required (301)");
        }
        if (code == 460 || code == -460 || code == -462) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "NetEase risk control (" + code + ")");
        }
        List<String> setCookies = resp.headerValues("Set-Cookie");
        String joinedCookie = setCookies.stream()
            .map(s -> s.split(";", 2)[0].trim())
            .filter(s -> !s.isEmpty())
            .reduce((a, b) -> a + "; " + b)
            .orElse("");
        return new RawResp(root, joinedCookie);
    }

    private static Track mapTrack(JsonNode s, JsonNode priv) {
        String id = s.path("id").asText();
        JsonNode al = s.has("al") ? s.path("al") : s.path("album");
        JsonNode ars = s.has("ar") ? s.path("ar") : s.path("artists");
        long dt = s.has("dt") ? s.path("dt").asLong(0L) : s.path("duration").asLong(0L);
        String cover = NeteaseCrypto.upgradeKnownCdnToHttps(al.path("picUrl").asText(null));
        AvailabilityHint hint = classifyAvailability(s, priv);
        return new Track(
            new ResourceRef(ID, null, ResourceKind.TRACK, id),
            s.path("name").asText(""),
            mapArtists(ars),
            mapAlbum(al),
            dt,
            cover,
            null,
            false,
            hint,
            Map.of("fee", String.valueOf(s.path("fee").asInt(0))));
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

    private static AlbumSummary mapAlbum(JsonNode al) {
        String id = al.path("id").asText("0");
        Long pt = al.has("publishTime") && al.get("publishTime").isNumber() ? al.get("publishTime").asLong() : null;
        return new AlbumSummary(
            new ResourceRef(ID, null, ResourceKind.ALBUM, id),
            al.path("name").asText(""),
            NeteaseCrypto.upgradeKnownCdnToHttps(al.path("picUrl").asText(null)),
            null,
            pt);
    }

    private static List<ArtistSummary> mapArtists(JsonNode arr) {
        List<ArtistSummary> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode a : arr) {
                out.add(new ArtistSummary(
                    new ResourceRef(ID, null, ResourceKind.ARTIST, a.path("id").asText("0")),
                    a.path("name").asText(""),
                    NeteaseCrypto.upgradeKnownCdnToHttps(a.path("picUrl").asText(null)),
                    null));
            }
        }
        return out;
    }

    private static PlaylistSummary mapPlaylist(JsonNode p, CallerContext ctx) {
        String id = p.path("id").asText();
        JsonNode creator = p.path("creator");
        String cid = creator.path("userId").asText("");
        String cover = NeteaseCrypto.upgradeKnownCdnToHttps(p.path("coverImgUrl").asText(null));
        return new PlaylistSummary(
            new ResourceRef(ID, null, ResourceKind.PLAYLIST, id),
            p.path("name").asText(""),
            p.path("description").asText(""),
            cover,
            null,
            creator.path("nickname").asText(""),
            cid,
            p.path("trackCount").asInt(0),
            false,
            p.path("privacy").asInt(0) == 10,
            String.valueOf(p.path("trackUpdateTime").asLong(p.path("updateTime").asLong(0L))));
    }

    private static void addLyricIfPresent(List<LyricTrack> target, String content, String lang, String role, String fmt, String timeBase) {
        if (content != null && !content.isBlank()) {
            String plain = content.replaceAll("\\[[^\\]]*\\]", "").trim();
            target.add(new LyricTrack(lang, role, fmt, "1", timeBase, content, plain));
        }
    }

    private static String requireLoginOkCookie(RawResp resp) {
        if (resp.json() == null || !resp.json().has("code")) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "NetEase login response missing code");
        }
        int code = resp.json().path("code").asInt(-1);
        if (code != 200) {
            String msg = resp.json().path("message").asText(resp.json().path("msg").asText("NetEase login failed"));
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "NetEase login rejected (" + code + "): " + msg);
        }
        return resp.cookieHeader();
    }

    private static String extractCsrf(String cookie) {
        if (cookie == null) return "";
        for (String part : cookie.split(";")) {
            String t = part.trim();
            if (t.startsWith("__csrf=")) return t.substring("__csrf=".length());
        }
        return "";
    }

    private static String requireField(Map<String, String> input, String key) {
        String v = input == null ? null : input.get(key);
        if (v == null || v.isBlank()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing required field: " + key);
        }
        return v.trim();
    }

    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String formEncode(Map<String, String> params) {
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
