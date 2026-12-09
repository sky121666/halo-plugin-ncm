package cn.sky.music.provider.kugou;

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
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 酷狗音乐产品级音源实现（MIT，仅依赖 {@code cn.sky.music.spi}，参考 {@code MakcRe/KuGouMusicApi@v1.6.3}）。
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
    MusicProvider.MediaProxyCapability {

    public static final String ID = "kugou";
    private static final long MAX_COVER_BYTES = 5L * 1024 * 1024;
    private static final int MAX_COVER_URL_BYTES = 360;
    private static final Base64.Encoder B64_URL_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();
    private static final String GATEWAY = "https://gateway.kugou.com";
    private static final String LYRICS_GATEWAY = "https://lyrics.kugou.com";
    private static final String QR_LOGIN_GATEWAY = "https://login-user.kugou.com";
    private static final String SMS_SEND_GATEWAY = "https://login.user.kugou.com";
    private static final String SMS_LOGIN_GATEWAY = "https://loginserviceretry.kugou.com";
    private static final String APP_ID = "1005";
    private static final String SRC_APP_ID = "2919";
    private static final String QR_APP_ID = "1001";
    private static final String CLIENT_VER = "20489";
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
            new AuthFlowDescriptor("sms", AuthFlowKind.SMS, "手机验证码登录", true, false, List.of("phone", "code"))
        ),
        Set.of("lrc", "krc"),
        true,
        List.of()
    );

    private final SafeHttpClient http;
    private final MusicClock clock;

    public KugouProvider(SafeHttpClient http, MusicClock clock) {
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
        List<Map<String, String>> data = trackIds.stream().map(h -> Map.of("hash", h)).toList();
        return androidPost(ctx, "/v3/album_audio/audio", Map.of(), Map.of("data", data))
            .map(root -> {
                List<Track> out = new ArrayList<>();
                for (JsonNode item : root.path("data")) {
                    JsonNode base = item.isArray() && !item.isEmpty() ? item.get(0) : item;
                    out.add(mapTrack(base));
                }
                return out;
            });
    }

    @Override
    public Mono<AlbumDetail> getAlbum(CallerContext ctx, String albumId) {
        return androidPost(ctx, "/v1/album_audio/lite", Map.of(),
            Map.of("album_id", albumId, "page", 1, "pagesize", 200),
            Map.of("x-router", List.of("openapi.kugou.com"), "kg-tid", List.of("255")))
            .map(root -> {
                JsonNode songs = root.path("data").path("songs");
                List<Track> tracks = new ArrayList<>();
                for (JsonNode s : songs) tracks.add(mapTrack(s));
                AlbumSummary summary = new AlbumSummary(
                    new ResourceRef(ID, null, ResourceKind.ALBUM, albumId),
                    root.path("data").path("album_name").asText(""), null, null, null);
                return new AlbumDetail(summary, List.of(), "", tracks);
            });
    }

    @Override
    public Mono<ArtistDetail> getArtist(CallerContext ctx, String artistId) {
        return androidGet(ctx, "/kmr/v3/author", Map.of("author_id", artistId),
            Map.of("x-router", List.of("openapi.kugou.com"), "kg-tid", List.of("36")))
            .map(root -> {
                JsonNode d = root.path("data");
                String avatar = fixCover(d.path("sizable_avatar").asText(null));
                ArtistSummary summary = new ArtistSummary(
                    new ResourceRef(ID, null, ResourceKind.ARTIST, artistId),
                    d.path("author_name").asText(""), avatar, coverProxyRefForUrl(avatar));
                return new ArtistDetail(summary, d.path("intro").asText(""), List.of(), List.of());
            });
    }

    @Override
    public Mono<PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit) {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 200));
        Map<String, String> params = new LinkedHashMap<>();
        params.put("area_code", "1");
        params.put("begin_idx", String.valueOf(safeOffset));
        params.put("plat", "1");
        params.put("type", "1");
        params.put("mode", "1");
        params.put("personal_switch", "1");
        params.put("extend_fields", "abtags,hot_cmt,popularization");
        params.put("pagesize", String.valueOf(safeLimit));
        params.put("global_collection_id", playlistId);
        return androidGet(ctx, "/pubsongs/v2/get_other_list_file_nofilt", params)
            .map(root -> {
                JsonNode d = root.path("data");
                JsonNode trackArr = d.has("songs") && d.path("songs").isArray() ? d.path("songs") : d.path("list");
                List<Track> tracks = new ArrayList<>();
                for (JsonNode s : trackArr) tracks.add(mapTrack(s));
                int total = d.path("count").asInt(d.path("total").asInt(tracks.size()));
                String pic = fixCover(firstNonBlank(d.path("pic").asText(""), d.path("info").path("pic").asText("")));
                PlaylistSummary summary = new PlaylistSummary(
                    new ResourceRef(ID, null, ResourceKind.PLAYLIST, playlistId),
                    firstNonBlank(d.path("name").asText(""), d.path("info").path("name").asText(""), playlistId),
                    "", pic, coverProxyRefForUrl(pic),
                    "", "", total, false, false, String.valueOf(d.path("list_ver").asLong(0L)));
                return new PlaylistDetail(summary, tracks, safeOffset + tracks.size() < total, total);
            });
    }

    @Override
    public boolean requiresAccountForSearch() {
        return false;
    }

    @Override
    public Mono<SearchResult> search(CallerContext ctx, String query, SearchScope scope, int offset, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        int page = (Math.max(0, offset) / safeLimit) + 1;
        String path = switch (scope) {
            case TRACK -> "/v3/search/song";
            case ALBUM -> "/v1/search/album";
            case ARTIST -> "/v1/search/author";
            case PLAYLIST -> "/v1/search/special";
        };
        Map<String, String> params = new LinkedHashMap<>();
        params.put("keyword", query);
        params.put("page", String.valueOf(page));
        params.put("pagesize", String.valueOf(safeLimit));
        params.put("platform", "AndroidFilter");
        params.put("iscorrection", "1");
        params.put("albumhide", "0");
        params.put("nocollect", "0");
        return androidGet(ctx, path, params, Map.of("x-router", List.of("complexsearch.kugou.com")))
            .map(root -> {
                JsonNode d = root.path("data");
                int total = d.path("total").asInt(0);
                JsonNode arr = d.has("lists") ? d.path("lists") : d.path("info");
                return switch (scope) {
                    case TRACK -> {
                        List<Track> items = new ArrayList<>();
                        for (JsonNode s : arr) items.add(mapTrack(s));
                        yield new SearchResult(scope, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total), null, null, null);
                    }
                    case ALBUM -> {
                        List<AlbumSummary> items = new ArrayList<>();
                        for (JsonNode a : arr) {
                            String cov = fixCover(a.path("img").asText(null));
                            items.add(new AlbumSummary(new ResourceRef(ID, null, ResourceKind.ALBUM, a.path("albumid").asText()),
                                a.path("albumname").asText(""), cov, coverProxyRefForUrl(cov), null));
                        }
                        yield new SearchResult(scope, null, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total), null, null);
                    }
                    case ARTIST -> {
                        List<ArtistSummary> items = new ArrayList<>();
                        for (JsonNode ar : arr) {
                            String av = fixCover(ar.path("Avatar").asText(null));
                            items.add(new ArtistSummary(new ResourceRef(ID, null, ResourceKind.ARTIST, ar.path("AuthorId").asText()),
                                ar.path("AuthorName").asText(""), av, coverProxyRefForUrl(av)));
                        }
                        yield new SearchResult(scope, null, null, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total), null);
                    }
                    case PLAYLIST -> {
                        List<PlaylistSummary> items = new ArrayList<>();
                        for (JsonNode p : arr) {
                            String cov = fixCover(p.path("img").asText(null));
                            items.add(new PlaylistSummary(
                                new ResourceRef(ID, null, ResourceKind.PLAYLIST, p.path("gid").asText(p.path("specialid").asText())),
                                p.path("specialname").asText(""), p.path("intro").asText(""),
                                cov, coverProxyRefForUrl(cov), p.path("nickname").asText(""), "",
                                p.path("song_count").asInt(0), false, false, ""));
                        }
                        yield new SearchResult(scope, null, null, null, new PageResult<>(items, offset, safeLimit, total, offset + items.size() < total));
                    }
                };
            });
    }

    @Override
    public Mono<List<ExploreBlock>> homeBlocks(CallerContext ctx, int limit) {
        return charts(ctx).map(list -> List.of(
            new ExploreBlock("kg-charts", "酷狗排行榜", "charts",
                list.subList(0, Math.min(list.size(), Math.max(1, limit))), List.of(), List.of())));
    }

    @Override
    public Mono<List<PlaylistSummary>> charts(CallerContext ctx) {
        return androidGet(ctx, "/api/v3/rank/list", Map.of("withsong", "0", "plat", "0"))
            .map(root -> {
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode r : root.path("data").path("info")) {
                    String cov = fixCover(r.path("imgurl").asText(null));
                    out.add(new PlaylistSummary(
                        new ResourceRef(ID, null, ResourceKind.PLAYLIST, r.path("rankid").asText()),
                        r.path("rankname").asText(""), r.path("intro").asText(""),
                        cov, coverProxyRefForUrl(cov), "酷狗音乐", "", 0, false, false, ""));
                }
                return out;
            });
    }

    @Override
    public Mono<PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality) {
        String quality = (requestedQuality == null || requestedQuality.isBlank()) ? "128" : requestedQuality;
        String lowerHash = trackId.toLowerCase(Locale.ROOT);
        String mid = ctx.deviceCredentials().getOrDefault("mid", KugouCrypto.randomMid());
        String uid = ctx.identityKind() == IdentityKind.USER ? ctx.credentials().getOrDefault("userid", "0") : "0";
        String key = KugouCrypto.md5Hex(lowerHash + "57ae12eb6890223e355ccfcb74edf70d" + APP_ID + mid + uid);
        Map<String, String> params = new LinkedHashMap<>();
        params.put("hash", lowerHash);
        params.put("key", key);
        params.put("quality", quality);
        params.put("free_part", "1");
        params.put("pid", "2");
        params.put("behavior", "play");
        params.put("area_code", "1");
        params.put("version", "11040");
        params.put("cmd", "26");
        params.put("pidversion", "3001");
        params.put("cdnBackup", "1");
        params.put("kcard", "0");
        return androidGet(ctx, "/v5/url", params, Map.of("x-router", List.of("trackercdn.kugou.com")))
            .map(root -> {
                JsonNode urls = root.path("url");
                String raw = urls.isArray() && !urls.isEmpty() ? urls.get(0).asText("") : root.path("backupUrl").path(0).asText("");
                if (raw.isBlank()) {
                    return PlayResolution.unavailable(quality, ctx.identityKind(), "KuGou stream unavailable");
                }
                String url = raw.startsWith("http://") ? "https://" + raw.substring("http://".length()) : raw;
                boolean isTrial = root.path("priv_status").asInt(0) == 1 || root.path("auth_type").asInt(0) == 1;
                Long startMs = root.has("try_begin") ? root.get("try_begin").asLong() : null;
                Long endMs = root.has("try_end") ? root.get("try_end").asLong() : null;
                TrialWindow trial = isTrial ? new TrialWindow(startMs, endMs, root.path("timeLength").asLong(60_000L)) : null;
                String ext = root.path("extName").asText("mp3").toLowerCase();
                return new PlayResolution(
                    isTrial ? PlayStatus.TRIAL : PlayStatus.FULL,
                    new DirectHttpsUrl(url, false),
                    trial,
                    quality,
                    quality,
                    ext,
                    ext,
                    root.path("bitRate").asLong(128_000L),
                    null,
                    clock.now().plus(Duration.ofMinutes(15)),
                    ctx.identityKind(),
                    isTrial ? "仅支持试听片段" : null);
            });
    }

    @Override
    public Mono<LyricDocument> getLyrics(CallerContext ctx, String trackId) {
        return androidGet(LYRICS_GATEWAY, ctx, "/v1/search", Map.of("ver", "1", "man", "yes", "client", "mobi", "hash", trackId))
            .flatMap(searchRoot -> {
                JsonNode cand = searchRoot.path("candidates").path(0);
                String id = cand.path("id").asText("");
                String accessKey = cand.path("accesskey").asText("");
                if (id.isEmpty() || accessKey.isEmpty()) {
                    return Mono.just(new LyricDocument(new ResourceRef(ID, null, ResourceKind.TRACK, trackId), false, false, List.of()));
                }
                return androidGet(LYRICS_GATEWAY, ctx, "/download", Map.of("ver", "1", "client", "pc", "id", id, "accesskey", accessKey, "fmt", "lrc", "charset", "utf8"))
                    .map(dl -> {
                        String b64 = dl.path("content").asText("");
                        List<LyricTrack> tracks = new ArrayList<>();
                        if (!b64.isBlank()) {
                            String text = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
                            tracks.add(new LyricTrack("orig", "main", "lrc", "1", "ms", text, text.replaceAll("\\[[^\\]]*\\]", "").trim()));
                        }
                        return new LyricDocument(new ResourceRef(ID, null, ResourceKind.TRACK, trackId), false, false, tracks);
                    });
            });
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
                    String qrKey = r.path("data").path("qrcode").asText("");
                    if (qrKey.isEmpty()) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR,
                            "KuGou QR init failed: " + r.path("errmsg").asText("empty qrcode"));
                    }
                    String qrUrl = "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=" + APP_ID + "&qrcode=" + enc(qrKey);
                    String img = r.path("data").path("qrcode_img").asText(null);
                    return new AuthStartResult("qr", qrKey, qrUrl,
                        (img != null && img.startsWith("data:image/")) ? img : null, false, false,
                        clock.now().plus(Duration.ofMinutes(3)),
                        Map.of("qrcode", qrKey, "mid", mid, "dfid", dfid), "请使用酷狗 App 扫码");
                });
        }
        if ("sms".equals(flowId)) {
            String phone = input == null ? "" : input.getOrDefault("phone", "").trim();
            if (phone.isBlank()) return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "phone is required"));
            return androidPost(SMS_SEND_GATEWAY, guest, "/v7/send_mobile_code", Map.of(),
                Map.of("mobile", phone, "businessid", 5, "plat", 3), Map.of())
                .map(r -> {
                    if (r.has("status") && r.path("status").asInt(1) != 1) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR,
                            "KuGou SMS send failed: " + r.path("data").asText(r.path("error_code").asText("error")));
                    }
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
                JsonNode d = r.path("data");
                int status = d.path("status").asInt(0);
                return switch (status) {
                    case 0 -> new AuthPollResult(PollState.EXPIRED, "0", "qr_expired", "二维码已过期", "", null, null, false, Map.of(), Map.of());
                    case 1 -> new AuthPollResult(PollState.WAITING, "1", null, null, "等待扫码", null, null, false, Map.of(), Map.of());
                    case 2 -> new AuthPollResult(PollState.SCANNED, "2", null, null, "已扫码待确认", d.path("nickname").asText(null), fixCover(d.path("pic").asText(null)), false, Map.of(), Map.of());
                    case 4 -> new AuthPollResult(PollState.CONFIRMED, "4", null, null, "已确认",
                        d.path("nickname").asText(null), fixCover(d.path("pic").asText(null)), false,
                        Map.of("token", d.path("token").asText(""), "userid", d.path("userid").asText(""), "nickname", d.path("nickname").asText("")),
                        Map.of("token", d.path("token").asText(""), "userid", d.path("userid").asText("")));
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
                    "/v7/login_by_verifycode", Map.of(), body, extraHeaders)
                    .flatMap(r -> {
                        if (r.path("status").asInt(0) != 1) {
                            return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED,
                                "KuGou SMS login rejected (" + r.path("error_code").asInt(-1) + "): "
                                    + r.path("data").asText(r.path("error_msg").asText("failed"))));
                        }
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
        if (uid.isBlank() || token.isBlank()) {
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
                JsonNode d = r.path("data");
                String nick = firstNonBlank(d.path("nickname").asText(""), d.path("username").asText(""), "KG-" + uid);
                String pic = fixCover(d.path("pic").asText(null));
                boolean vip = d.path("is_vip").asInt(0) > 0
                    || d.path("vip_type").asInt(0) > 0
                    || d.path("m_type").asInt(0) > 0
                    || d.path("y_type").asInt(0) > 0;
                return new UserProfile(uid, nick, pic, vip, Map.of());
            });
    }

    @Override
    public Mono<List<PlaylistSummary>> getUserPlaylists(CallerContext ctx) {
        String uid = ctx.credentials().getOrDefault("userid", "");
        String token = ctx.credentials().getOrDefault("token", "");
        if (uid.isBlank() || token.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Missing KuGou userid or token"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userid", uid);
        body.put("token", token);
        body.put("total_ver", 979);
        body.put("type", 2);
        body.put("page", 1);
        body.put("pagesize", 200);
        return androidPost(ctx, "/v7/get_all_list", Map.of("plat", "1"), body,
            Map.of("x-router", List.of("cloudlist.service.kugou.com")))
            .map(r -> {
                List<PlaylistSummary> out = new ArrayList<>();
                for (JsonNode p : r.path("data").path("info")) {
                    String gid = firstNonBlank(p.path("global_collection_id").asText(""), p.path("listid").asText(""));
                    String name = p.path("name").asText("");
                    if (gid.isBlank() || name.isBlank()) {
                        continue;
                    }
                    String creatorUid = p.path("list_create_userid").asText("");
                    boolean owned = creatorUid.isBlank() || "0".equals(creatorUid) || creatorUid.equals(uid);
                    String pic = fixCover(p.path("pic").asText(null));
                    out.add(new PlaylistSummary(
                        new ResourceRef(ID, null, ResourceKind.PLAYLIST, gid),
                        name, p.path("intro").asText(""), pic, coverProxyRefForUrl(pic),
                        p.path("list_create_username").asText(""),
                        creatorUid.isBlank() ? uid : creatorUid,
                        p.path("count").asInt(0),
                        owned, p.path("is_pri").asInt(0) == 1,
                        String.valueOf(p.path("list_ver").asLong(0L))));
                }
                return out;
            });
    }

    @Override
    public Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked) {
        String path = liked ? "/v4/add_song" : "/v4/delete_songs";
        return androidPost(ctx, path, Map.of(), Map.of("listid", 2, "data", List.of(Map.of("hash", trackId))),
            Map.of("x-router", List.of("cloudlist.service.kugou.com"))).then();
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
        return http.execute(SafeHttpClient.Request.get(url, headers, null)).map(KugouProvider::parseJson);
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
        return http.execute(SafeHttpClient.Request.get(url, baseHeaders(ctx), null)).map(KugouProvider::parseJson);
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
            .map(KugouProvider::parseJson);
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

    private static JsonNode parseJson(SafeHttpClient.Response resp) {
        if (resp.status() == 429) throw new MusicException(MusicErrorCode.RATE_LIMITED, "KuGou rate limited");
        if (resp.status() >= 500) throw new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "KuGou HTTP " + resp.status());
        try {
            JsonNode root = MAPPER.readTree(resp.bodyUtf8());
            int err = root.path("errcode").asInt(root.path("error_code").asInt(0));
            if (err == 20010 || err == 20012) {
                throw new MusicException(MusicErrorCode.REBIND_REQUIRED, "KuGou token expired (" + err + ")");
            }
            return root;
        } catch (MusicException me) {
            throw me;
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid KuGou JSON", e);
        }
    }

    private static Track mapTrack(JsonNode s) {
        String hash = firstNonBlank(s.path("FileHash").asText(""), s.path("hash").asText(""));
        String mixSongId = firstNonBlank(s.path("MixSongID").asText(""), s.path("album_audio_id").asText(""));
        String emix = s.path("EMixSongID").asText("");
        String rawSongName = s.path("SongName").asText("");
        String rawName = s.path("name").asText("");
        String rawFilename = s.path("filename").asText("");
        String title = firstNonBlank(rawSongName, rawName, rawFilename);
        List<ArtistSummary> artists = new ArrayList<>();
        JsonNode singerInfo = s.path("singerinfo");
        if (singerInfo.isArray() && !singerInfo.isEmpty()) {
            for (JsonNode sg : singerInfo) {
                String sName = sg.path("name").asText("").trim();
                if (!sName.isEmpty()) {
                    artists.add(new ArtistSummary(
                        new ResourceRef(ID, null, ResourceKind.ARTIST, sg.path("id").asText("0")),
                        sName, null, null));
                }
            }
        }
        if (artists.isEmpty()) {
            String singer = firstNonBlank(s.path("SingerName").asText(""), s.path("author_name").asText(""));
            if (singer.isEmpty() && rawSongName.isBlank() && title.contains(" - ")) {
                int dash = title.indexOf(" - ");
                String left = title.substring(0, dash).trim();
                String right = title.substring(dash + 3).trim();
                if (!left.isEmpty() && !right.isEmpty()) {
                    singer = left;
                    title = right;
                }
            }
            if (!singer.isEmpty()) {
                artists.add(new ArtistSummary(new ResourceRef(ID, null, ResourceKind.ARTIST, "0"), singer, null, null));
            }
        }
        String rawCover = firstNonBlank(
            s.path("Image").asText(""),
            s.path("sizable_cover").asText(""),
            s.path("cover").asText(""),
            s.path("trans_param").path("union_cover").asText(""));
        String cover = fixCover(rawCover.isBlank() ? null : rawCover);
        long durSec = s.path("Duration").asLong(s.path("duration").asLong(s.path("timelen").asLong(0L)));
        long durMs = durSec > 10_000L ? durSec : durSec * 1000L;
        int priv = s.path("Privilege").asInt(s.path("privilege").asInt(0));
        AvailabilityHint hint = priv >= 10 ? AvailabilityHint.VIP_OR_PAID : AvailabilityHint.FREE_FULL;
        Map<String, String> opaque = new LinkedHashMap<>();
        opaque.put("hash", hash);
        if (!mixSongId.isEmpty()) opaque.put("mixSongId", mixSongId);
        if (!emix.isEmpty()) opaque.put("emixsongid", emix);
        return new Track(
            new ResourceRef(ID, null, ResourceKind.TRACK, hash.isEmpty() ? mixSongId : hash),
            title,
            artists,
            null,
            durMs,
            cover,
            coverProxyRefForUrl(cover),
            false,
            hint,
            opaque);
    }

    @Override
    public Mono<UpstreamMediaRequest> buildMediaRequest(
        CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant
    ) {
        if (ref == null || ref.kind() != ResourceKind.COVER) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Kugou media proxy only supports cover resources"));
        }
        String itemId = ref.itemId();
        if (!itemId.startsWith("u:")) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Unsupported Kugou cover proxy ref"));
        }
        String targetUrl;
        try {
            String decoded = new String(B64_URL_DEC.decode(itemId.substring(2)), StandardCharsets.UTF_8);
            targetUrl = validateAllowedCoverUrl(decoded);
        } catch (IllegalArgumentException e) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Malformed Kugou cover proxy URL"));
        }
        if (targetUrl == null) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Disallowed Kugou cover host or URL"));
        }
        return Mono.just(new UpstreamMediaRequest(
            "GET",
            targetUrl,
            Map.of("Referer", List.of("https://www.kugou.com/")),
            true,
            MAX_COVER_BYTES));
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
        String norm = fixCover(rawUrl);
        if (norm == null || norm.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(norm.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return null;
            if (uri.getRawUserInfo() != null) return null;
            int port = uri.getPort();
            if (port != -1 && port != 443) return null;
            String host = uri.getHost();
            if (host == null) return null;
            String lower = host.toLowerCase(Locale.ROOT);
            boolean allowed = lower.endsWith(".kugou.com")
                || lower.endsWith(".kgimg.com")
                || lower.endsWith(".kugou.net")
                || "imge.kugou.com".equals(lower)
                || "singerimg.kugou.com".equals(lower);
            return allowed ? uri.toString() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String fixCover(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String sized = raw.replace("{size}", "480");
        return sized.startsWith("http://") ? "https://" + sized.substring("http://".length()) : sized;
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
