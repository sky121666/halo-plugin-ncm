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
            case "password" -> {
                Map<String, String> state = new LinkedHashMap<>();
                state.put("deviceId", devId);
                if (existingNmtid != null && !existingNmtid.isBlank()) {
                    state.put("nmtid", existingNmtid);
                }
                yield Mono.just(new AuthStartResult("password", null, null, null, false, true,
                    clock.now().plus(Duration.ofMinutes(5)), Map.copyOf(state), "请提交手机号与密码"));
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
                        if (cookie == null || cookie.isBlank()) {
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
            case "qr" -> {
                String c = sessionState.get("cookie");
                yield (c == null || c.isBlank())
                    ? Mono.error(new MusicException(MusicErrorCode.CONFLICT, "QR login not yet confirmed"))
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
            return getProfile(temp).map(profile -> new AuthConfirmResult(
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
        return weapi(ctx, "/weapi/w/nuser/account/get", Map.of())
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
                    String uid = profile.accountId();
                    List<PlaylistSummary> out = new ArrayList<>();
                    for (JsonNode p : root.path("playlist")) out.add(mapPlaylist(p, uid));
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
            .map(root -> {
                PlaylistSummary s = mapPlaylist(root.path("playlist"), (String) null);
                return new PlaylistSummary(s.ref(), s.title(), s.description(), s.coverUrl(), s.coverProxyRef(),
                    s.creatorName(), s.creatorId(), s.trackCount(), true, s.isPrivate(), s.revision());
            });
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
            String nmtid = ctx.deviceCredentials().get("nmtid");
            return Mono.just(buildClientCookie(c, devId, nmtid, true));
        }
        GuestSession cached = guestSession.get();
        if (cached != null && clock.now().isBefore(cached.expiresAt())) {
            return Mono.just(cached.cookie());
        }
        String devId = NeteaseCrypto.randomDeviceIdHex();
        String encoded = NeteaseCrypto.encodeAnonymousUsername(devId);
        return rawWeapi("/weapi/register/anonimous", Map.of("username", encoded), null, devId, null)
            .map(resp -> {
                String c = buildClientCookie(
                    resp.cookieHeader(),
                    devId,
                    extractCookieValue(resp.cookieHeader(), "NMTID"),
                    true);
                guestSession.set(new GuestSession(c, clock.now().plus(Duration.ofHours(6))));
                return c;
            });
    }

    private Mono<JsonNode> weapi(CallerContext ctx, String path, Map<String, Object> body) {
        return resolveCookie(ctx)
            .flatMap(cookie -> rawWeapi(
                path,
                body,
                cookie,
                ctx.deviceCredentials().get("deviceId"),
                ctx.deviceCredentials().get("nmtid")))
            .map(RawResp::json);
    }

    private Mono<RawResp> rawWeapi(String path, Map<String, Object> body, String cookie) {
        return rawWeapi(path, body, cookie, null, null);
    }

    private Mono<RawResp> rawWeapi(
        String path,
        Map<String, Object> body,
        String cookie,
        String deviceId,
        String nmtid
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
        return http.execute(SafeHttpClient.Request.post(BASE + path, headers, form, null))
            .map(resp -> parseJsonResponse(resp, false));
    }

    private Mono<RawResp> rawEapi(String apiPath, Map<String, Object> body, String deviceId) {
        return rawEapi(apiPath, body, deviceId, null);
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
        header.put("requestId", nowMs + "_" + String.format("%04d", Math.floorMod(nowMs, 1000L)));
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
            throw new MusicException(MusicErrorCode.RATE_LIMITED,
                "网易云触发风控校验 (" + code + ")，请稍后重试或改用扫码登录");
        }
        return new RawResp(root, mergeSetCookies(resp.headerValues("Set-Cookie")));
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
        return mapPlaylist(p, (String) null);
    }

    private static PlaylistSummary mapPlaylist(JsonNode p, String ownerAccountId) {
        String id = p.path("id").asText();
        JsonNode creator = p.path("creator");
        String cid = creator.path("userId").asText("");
        boolean owned = ownerAccountId != null && !ownerAccountId.isBlank()
            && !cid.isBlank() && ownerAccountId.equals(cid);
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
            owned,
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
            String msg = resp.json().path("message").asText(resp.json().path("msg").asText(""));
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

    private String buildClientCookie(String baseCookie, String deviceId, String nmtid, boolean forWeapi) {
        Map<String, String> cookies = new LinkedHashMap<>();
        if (baseCookie != null && !baseCookie.isBlank()) {
            for (String part : baseCookie.split(";")) {
                String t = part.trim();
                int eq = t.indexOf('=');
                if (eq > 0) {
                    String k = t.substring(0, eq).trim();
                    String v = t.substring(eq + 1).trim();
                    if (!k.isEmpty() && !v.isEmpty()) {
                        cookies.put(k, v);
                    }
                }
            }
        }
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
