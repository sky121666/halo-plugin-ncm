package cn.sky.music.app;

import static cn.sky.music.app.OpenApiSupport.okJson;
import static cn.sky.music.app.OpenApiSupport.pathParam;
import static cn.sky.music.app.OpenApiSupport.queryIntParam;
import static cn.sky.music.app.OpenApiSupport.queryParam;
import static org.springdoc.core.fn.builders.apiresponse.Builder.responseBuilder;

import cn.sky.music.app.dto.MusicApiDtos;
import static org.springframework.web.reactive.function.server.RequestPredicates.GET;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginContext;

/**
 * 前台统一产品 API（{@code /music/v1/**}，纳入 OpenAPI {@code musicApis} 分组供任意 Halo 主题直接消费）
 * 与 {@code /music} 独立 SPA 页面壳。
 * <p>
 * 路由兜底纪律：{@code /music/v1/**} 未命中一律返回规范 JSON {@code 404}，绝不被 SPA HTML 吞掉。
 */
@Configuration
public class MusicFrontstageRouter {

    private static final String TAG = "music/v1/Frontstage";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern LRC_TIME_TAG = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern ICON_LINK_PATTERN = Pattern.compile("<link\\s+rel=\"(?:icon|apple-touch-icon)\"[^>]*/?>\\s*");

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final MusicAccessService access;
    private final MediaProxyHandler mediaProxy;
    private final RequestGuard guard;
    private final MusicSettings settings;
    private final RateLimiter limiter;
    private final ReactiveExtensionClient client;
    private final String pluginVersion;

    public MusicFrontstageRouter(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        MediaProxyHandler mediaProxy,
        RequestGuard guard,
        MusicSettings settings,
        RateLimiter limiter,
        ReactiveExtensionClient client
    ) {
        this(registry, poolService, access, mediaProxy, guard, settings, limiter, client, null);
    }

    @Autowired
    public MusicFrontstageRouter(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        MediaProxyHandler mediaProxy,
        RequestGuard guard,
        MusicSettings settings,
        RateLimiter limiter,
        ReactiveExtensionClient client,
        ObjectProvider<PluginContext> pluginContextProvider
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.access = access;
        this.mediaProxy = mediaProxy;
        this.guard = guard;
        this.settings = settings;
        this.limiter = limiter;
        this.client = client;
        PluginContext ctx = pluginContextProvider == null ? null : pluginContextProvider.getIfAvailable();
        this.pluginVersion = (ctx != null && ctx.getVersion() != null && !ctx.getVersion().isBlank())
            ? ctx.getVersion() : "1.0.0";
    }

    @Bean
    public RouterFunction<ServerResponse> musicV1Routes() {
        return SpringdocRouteBuilder.route()
            .GET("/music/v1/providers", this::providers, b -> okJson(
                b.operationId("FrontstageListProviders").tag(TAG).description("列出前台可用音源描述符"),
                MusicApiDtos.ProviderListResponse.class))
            .GET("/music/v1/featured", this::featured, b -> okJson(
                b.operationId("FrontstageListFeatured").tag(TAG).description("列出已发布精选歌单"),
                MusicApiDtos.FeaturedPlaylistListResponse.class))
            .GET("/music/v1/explore/{provider}", this::explore, b -> okJson(
                queryIntParam(pathParam(b.operationId("FrontstageExplore").tag(TAG).description("音源发现页推荐区块"), "provider", "音源 ID"),
                    "limit", false, "区块项数上限"),
                Map.class))
            .GET("/music/v1/search/{provider}", this::search, b -> okJson(
                queryParam(queryIntParam(queryIntParam(queryParam(queryParam(
                    pathParam(b.operationId("FrontstageSearch").tag(TAG).description("音源搜索"), "provider", "音源 ID"),
                    "q", true, "关键词"), "scope", false, "TRACK|ALBUM|ARTIST|PLAYLIST"),
                    "offset", false, "分页偏移"), "limit", false, "分页大小"), "serverId", false, "NAS 服务器 UUID"),
                Map.class))
            .GET("/music/v1/suggest/{provider}", this::suggest, b -> okJson(
                queryParam(pathParam(b.operationId("FrontstageSuggest").tag(TAG).description("搜索联想建议"), "provider", "音源 ID"),
                    "q", true, "关键词"),
                Map.class))
            .GET("/music/v1/catalog/{ref}", this::catalog, b -> okJson(
                queryIntParam(queryIntParam(pathParam(b.operationId("FrontstageCatalog").tag(TAG).description("读取曲目/专辑/歌手/歌单目录"), "ref", "Base64URL ResourceRef"),
                    "offset", false, "分页偏移"), "limit", false, "分页大小"),
                Map.class))
            .GET("/music/v1/play/{ref}", this::play, b -> okJson(
                queryParam(pathParam(b.operationId("FrontstageResolvePlay").tag(TAG).description("解析曲目播放地址或代理票据"), "ref", "Base64URL ResourceRef"),
                    "quality", false, "音质标识"),
                Map.class))
            .GET("/music/v1/lyrics/{ref}", this::lyrics, b -> okJson(
                pathParam(b.operationId("FrontstageLyrics").tag(TAG).description("获取多轨道歌词"), "ref", "Base64URL ResourceRef"),
                Map.class))
            .GET("/music/v1/media/{ref}", mediaProxy::handle, b -> queryParam(queryParam(
                pathParam(b.operationId("FrontstageMediaProxy").tag(TAG).description("受控同源媒体代理（Range 音频/栅格封面）"), "ref", "Base64URL ResourceRef"),
                "ticket", true, "短寿命 HMAC 媒体票据"), "size", false, "封面尺寸")
                .response(responseBuilder().responseCode("200").description("Media stream or raster cover")))
            .GET("/music/v1/cards/{ref}", this::card, b -> okJson(
                pathParam(b.operationId("FrontstageCard").tag(TAG).description("获取文章插歌卡片元数据"), "ref", "Base64URL ResourceRef"),
                Map.class))
            .build()
            .and(route(GET("/music/v1/**"), req -> HttpSupport.errorResponse(
                new MusicException(MusicErrorCode.NOT_FOUND, "Unknown /music/v1 endpoint"))));
    }

    @Bean
    public RouterFunction<ServerResponse> musicSpaRoutes() {
        return route(GET("/music"), this::renderSpa)
            .andRoute(GET("/music/"), this::renderSpa)
            .andRoute(GET("/music/{section:library|search|explore|settings}"), this::renderSpa)
            .andRoute(GET("/music/r/{ref}"), this::renderSpa)
            .andRoute(GET("/music/lyric/{ref:(?![0-9]{1,20}$)[A-Za-z0-9_-]{4,512}}"), this::compatTimedLyric)
            .andRoute(GET("/music/{provider}/{kind:track|album|artist|playlist}/{itemId}"), this::renderSpa);
    }

    private Mono<ServerResponse> providers(ServerRequest req) {
        return withPublicRateLimit(req, "providers", () ->
            guard.resolveCaller(req).flatMap(caller -> Flux.fromIterable(registry.all())
                .concatMap(p -> poolService.getOrCreatePool(p.descriptor().id())
                    .map(pool -> access.describeForCaller(p, pool.getSpec(), caller)))
                .collectList()
                .flatMap(items -> HttpSupport.okJson(
                    Map.of("items", items, "ownerKey", caller.authenticated() && caller.ownerKey() != null ? caller.ownerKey() : "guest"),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))));
    }

    private Mono<ServerResponse> featured(ServerRequest req) {
        return withPublicRateLimit(req, "featured", () ->
            settings.network().zipWith(guard.resolveCaller(req)).flatMap(t -> {
                var net = t.getT1();
                var caller = t.getT2();
                return client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
                    .filter(f -> f.getSpec() != null && f.getSpec().isPublished())
                    .map(FeaturedPlaylist::getSpec)
                    .sort(Comparator.comparingInt(FeaturedPlaylist.Spec::getSortOrder))
                    .collectList()
                    .flatMap(rawList -> {
                        boolean hasShowcase = rawList.stream().anyMatch(FeaturedPlaylist.Spec::isUsesShowcase);
                        boolean hasCoverRef = rawList.stream().anyMatch(s -> s.getCoverRef() != null && !s.getCoverRef().isBlank());
                        String cc = (hasShowcase || hasCoverRef)
                            ? HierarchicalCache.CACHE_CONTROL_NO_STORE
                            : "public, max-age=0, s-maxage=" + net.siteContentCacheSeconds();
                        return Flux.fromIterable(rawList)
                            .concatMap(spec -> access.withFeaturedCoverUrl(caller, spec))
                            .collectList()
                            .flatMap(list -> HttpSupport.okJson(Map.of("items", list), cc));
                    });
            }));
    }

    private Mono<ServerResponse> explore(ServerRequest req) {
        return Mono.defer(() -> {
            String p = req.pathVariable("provider");
            int limit = HttpSupport.intQueryParam(req, "limit", 12, 1, 30);
            return withPublicRateLimit(req, "explore:" + p, () ->
                guard.resolveCaller(req)
                    .flatMap(caller -> access.resolvePlaybackOrRead(p, null, caller, false, false, null))
                    .flatMap(auth -> {
                        var cap = auth.provider().capability(MusicProvider.ExploreCapability.class)
                            .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no explore"));
                        return settings.network().flatMap(net ->
                            cap.homeBlocks(auth.callerContext(), limit)
                                .map(blocks -> blocks.stream().map(b -> access.withCoverUrls(auth, b)).toList())
                                .flatMap(blocks -> HttpSupport.okJson(Map.of("provider", p, "blocks", blocks),
                                    auth.cacheControl(net.publicCacheSeconds()))));
                    }));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> search(ServerRequest req) {
        return Mono.defer(() -> {
            String p = req.pathVariable("provider");
            String q = HttpSupport.singleQueryParam(req, "q");
            if (q == null || q.isBlank()) {
                return HttpSupport.errorResponse(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "q is required"));
            }
            String scopeRaw = HttpSupport.singleQueryParam(req, "scope");
            SearchScope scope = parseScope(scopeRaw);
            int offset = HttpSupport.intQueryParam(req, "offset", 0, 0, 5000);
            int limit = HttpSupport.intQueryParam(req, "limit", 20, 1, 100);
            String serverId = HttpSupport.singleQueryParam(req, "serverId");

            return settings.frontstage().zipWith(settings.network()).flatMap(cfg -> {
                String ip = MusicSettings.resolveClientIp(req, cfg.getT2());
                if (!limiter.tryAcquire("search:" + ip, cfg.getT2().searchPerMinute())) {
                    return HttpSupport.errorResponse(new MusicException(MusicErrorCode.RATE_LIMITED, "Search rate limited"));
                }
                return guard.resolveCaller(req).flatMap(caller -> {
                    if ("AUTHENTICATED".equalsIgnoreCase(cfg.getT1().publicSearchAudience()) && !caller.authenticated()) {
                        return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED,
                            "Anonymous search disabled by site setting"));
                    }
                    return access.resolvePlaybackOrRead(p, serverId, caller, caller.authenticated(), false, null)
                        .flatMap(auth -> {
                            var cap = auth.provider().capability(MusicProvider.SearchCapability.class)
                                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no search"));
                            if (cap.requiresAccountForSearch() && auth.callerContext().identityKind() == IdentityKind.GUEST) {
                                return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Search requires account binding"));
                            }
                            if (auth.callerContext().identityKind() == IdentityKind.SHOWCASE) {
                                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN,
                                    "Arbitrary search disabled in Showcase mode (published playlists only)"));
                            }
                            return cap.search(auth.callerContext(), q.trim(), scope, offset, limit)
                                .map(res -> access.withCoverUrls(auth, res))
                                .flatMap(res -> HttpSupport.okJson(res, auth.cacheControl(cfg.getT2().publicCacheSeconds())));
                        });
                });
            });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> suggest(ServerRequest req) {
        return Mono.defer(() -> {
            String p = req.pathVariable("provider");
            String q = HttpSupport.singleQueryParam(req, "q");
            if (q == null || q.isBlank()) {
                return HttpSupport.okJson(Map.of("items", List.of()), HierarchicalCache.CACHE_CONTROL_NO_STORE);
            }
            return withPublicRateLimit(req, "suggest:" + p, () ->
                guard.resolveCaller(req)
                    .flatMap(caller -> access.resolvePlaybackOrRead(p, null, caller, caller.authenticated(), false, null))
                    .flatMap(auth -> {
                        var cap = auth.provider().capability(MusicProvider.SearchCapability.class)
                            .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no suggest"));
                        return cap.suggest(auth.callerContext(), q.trim())
                            .flatMap(items -> HttpSupport.okJson(Map.of("items", items), auth.cacheControl(60)));
                    }));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> catalog(ServerRequest req) {
        return withPublicRateLimit(req, "catalog", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            int offset = HttpSupport.intQueryParam(req, "offset", 0, 0, 10_000);
            int limit = HttpSupport.intQueryParam(req, "limit", 100, 1, 500);
            return guard.resolveCaller(req)
                .flatMap(caller -> access.resolvePlaybackOrRead(ref.provider(), ref.serverId(), caller, true, true, ref))
                .flatMap(auth -> {
                    var cap = auth.provider().capability(MusicProvider.CatalogCapability.class)
                        .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no catalog"));
                    String scope = accessScopeHeader(auth);
                    return settings.network().flatMap(net -> switch (ref.kind()) {
                        case TRACK -> cap.getTracks(auth.callerContext(), List.of(ref.itemId()))
                            .flatMap(list -> list.isEmpty()
                                ? Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Track not found"))
                                : HttpSupport.okJsonWithScope(access.withCoverUrl(auth, list.get(0)), auth.cacheControl(net.publicCacheSeconds()), scope));
                        case ALBUM -> cap.getAlbum(auth.callerContext(), ref.itemId())
                            .map(al -> access.withCoverUrls(auth, al))
                            .flatMap(al -> HttpSupport.okJsonWithScope(al, auth.cacheControl(net.publicCacheSeconds()), scope));
                        case ARTIST -> cap.getArtist(auth.callerContext(), ref.itemId())
                            .map(ar -> access.withCoverUrls(auth, ar))
                            .flatMap(ar -> HttpSupport.okJsonWithScope(ar, auth.cacheControl(net.publicCacheSeconds()), scope));
                        case PLAYLIST -> cap.getPlaylist(auth.callerContext(), ref.itemId(), offset, limit)
                            .doOnNext(detail -> {
                                if (auth.callerContext().identityKind() == IdentityKind.SHOWCASE && ref.serverId() != null) {
                                    access.recordShowcasePlaylistItems(ref.serverId(), ref.itemId(), detail);
                                }
                            })
                            .map(pl -> access.withCoverUrls(auth, pl))
                            .flatMap(pl -> HttpSupport.okJsonWithScope(pl, auth.cacheControl(net.publicCacheSeconds()), scope));
                        default -> Mono.error(new MusicException(MusicErrorCode.INVALID_REF,
                            "Unsupported catalog kind: " + ref.kind()));
                    });
                });
        });
    }

    private Mono<ServerResponse> play(ServerRequest req) {
        return withPublicRateLimit(req, "play", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            if (ref.kind() != ResourceKind.TRACK) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "play requires TRACK ref"));
            }
            String quality = HttpSupport.singleQueryParam(req, "quality");
            return guard.resolveCaller(req)
                .flatMap(caller -> access.resolvePlaybackOrRead(ref.provider(), ref.serverId(), caller, true, true, ref))
                .flatMap(auth -> {
                    var cap = auth.provider().capability(MusicProvider.PlaybackCapability.class)
                        .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no playback"));
                    return cap.resolvePlay(auth.callerContext(), ref.itemId(), quality)
                        .flatMap(res -> HttpSupport.okJson(access.toPlayDto(auth, res),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        });
    }

    private Mono<ServerResponse> lyrics(ServerRequest req) {
        return withPublicRateLimit(req, "lyrics", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            if (ref.kind() != ResourceKind.TRACK && ref.kind() != ResourceKind.LYRIC) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "lyrics requires TRACK or LYRIC ref"));
            }
            if ("timed".equalsIgnoreCase(HttpSupport.singleQueryParam(req, "view"))) {
                return renderTimedLyricJson(ref, req);
            }
            return guard.resolveCaller(req)
                .flatMap(caller -> access.resolvePlaybackOrRead(ref.provider(), ref.serverId(), caller, true, true, ref))
                .flatMap(auth -> {
                    var cap = auth.provider().capability(MusicProvider.LyricsCapability.class)
                        .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no lyrics"));
                    return settings.network().flatMap(net ->
                        cap.getLyrics(auth.callerContext(), ref.itemId())
                            .flatMap(doc -> HttpSupport.okJson(doc, auth.cacheControl(net.publicCacheSeconds()))));
                });
        });
    }

    private Mono<ServerResponse> compatTimedLyric(ServerRequest req) {
        return withPublicRateLimit(req, "lyrics", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            if (ref.kind() != ResourceKind.TRACK && ref.kind() != ResourceKind.LYRIC) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "lyrics requires TRACK or LYRIC ref"));
            }
            return renderTimedLyricJson(ref, req);
        });
    }

    /** 输出主题歌词胶囊兼容的 timed 歌词 JSON（{@code instrumental / formats.yrc / lines[{t,text}]}）。 */
    public Mono<ServerResponse> renderTimedLyricJson(ResourceRef ref, ServerRequest req) {
        return guard.resolveCaller(req)
            .flatMap(caller -> access.resolvePlaybackOrRead(ref.provider(), ref.serverId(), caller, true, true, ref))
            .flatMap(auth -> {
                var cap = auth.provider().capability(MusicProvider.LyricsCapability.class)
                    .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no lyrics"));
                return settings.network().flatMap(net ->
                    cap.getLyrics(auth.callerContext(), ref.itemId())
                        .flatMap(doc -> HttpSupport.okJson(toTimedLyricPayload(doc),
                            auth.cacheControl(net.publicCacheSeconds()))));
            });
    }

    static Map<String, Object> toTimedLyricPayload(LyricDocument doc) {
        Map<String, String> formats = new LinkedHashMap<>();
        String mainLrc = null;
        for (LyricTrack t : doc.tracks()) {
            if (!"main".equalsIgnoreCase(t.role())) continue;
            String content = t.content();
            if (content == null || content.isBlank()) continue;
            if ("yrc".equalsIgnoreCase(t.format()) && !formats.containsKey("yrc")) {
                formats.put("yrc", content);
            } else if ("lrc".equalsIgnoreCase(t.format()) && mainLrc == null) {
                mainLrc = content;
                formats.put("lrc", content);
            }
        }
        List<Map<String, Object>> lines = new ArrayList<>();
        if (mainLrc != null) {
            for (String rawLine : mainLrc.split("\\r?\\n")) {
                Matcher m = LRC_TIME_TAG.matcher(rawLine);
                List<Long> stamps = new ArrayList<>();
                int lastEnd = 0;
                while (m.find()) {
                    long min = Long.parseLong(m.group(1));
                    long sec = Long.parseLong(m.group(2));
                    String frac = m.group(3);
                    long ms = 0;
                    if (frac != null) {
                        ms = switch (frac.length()) {
                            case 1 -> Long.parseLong(frac) * 100L;
                            case 2 -> Long.parseLong(frac) * 10L;
                            default -> Long.parseLong(frac.substring(0, 3));
                        };
                    }
                    stamps.add(min * 60_000L + sec * 1_000L + ms);
                    lastEnd = m.end();
                }
                if (stamps.isEmpty()) continue;
                String text = rawLine.substring(lastEnd).trim();
                if (text.isEmpty()) continue;
                for (long stamp : stamps) {
                    lines.add(Map.of("t", stamp, "text", text));
                }
            }
            lines.sort(Comparator.comparingLong(row -> ((Number) row.get("t")).longValue()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instrumental", doc.instrumental());
        out.put("formats", formats);
        out.put("lines", lines);
        return out;
    }

    private Mono<ServerResponse> card(ServerRequest req) {
        return withPublicRateLimit(req, "card", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            String encodedRef = ResourceRefCodec.encode(ref);
            return renderCardJson(ref, encodedRef, req);
        });
    }

    public Mono<ServerResponse> renderCardJson(ResourceRef ref, String encodedRef, ServerRequest req) {
        return guard.resolveCaller(req)
            .flatMap(caller -> access.resolvePlaybackOrRead(ref.provider(), ref.serverId(), caller, false, true, ref))
            .flatMap(auth -> {
                var cap = auth.provider().capability(MusicProvider.CatalogCapability.class)
                    .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no catalog"));
                String pagePath = buildSharePath(ref, encodedRef);
                String scope = accessScopeHeader(auth);
                return settings.network().flatMap(net -> switch (ref.kind()) {
                    case TRACK -> cap.getTracks(auth.callerContext(), List.of(ref.itemId()))
                        .flatMap(list -> {
                            if (list.isEmpty()) return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Track not found"));
                            var t = list.get(0);
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("ref", encodedRef);
                            out.put("provider", ref.provider());
                            out.put("type", "song");
                            out.put("id", ref.itemId());
                            out.put("title", t.title());
                            out.put("artists", t.artists().stream().map(a -> a.name()).toList());
                            out.put("coverUrl", access.resolveCoverUrl(auth, t.coverUrl(), t.coverProxyRef()));
                            out.put("durationMs", t.durationMs());
                            out.put("path", pagePath);
                            return HttpSupport.okJsonWithScope(out, auth.cacheControl(net.siteContentCacheSeconds()), scope);
                        });
                    case ALBUM -> cap.getAlbum(auth.callerContext(), ref.itemId())
                        .flatMap(al -> {
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("ref", encodedRef);
                            out.put("provider", ref.provider());
                            out.put("type", "album");
                            out.put("id", ref.itemId());
                            out.put("title", al.summary().title());
                            out.put("coverUrl", access.resolveCoverUrl(auth, al.summary().coverUrl(), al.summary().coverProxyRef()));
                            out.put("trackCount", al.tracks().size());
                            out.put("path", pagePath);
                            return HttpSupport.okJsonWithScope(out, auth.cacheControl(net.siteContentCacheSeconds()), scope);
                        });
                    case PLAYLIST -> cap.getPlaylist(auth.callerContext(), ref.itemId(), 0, 20)
                        .flatMap(pl -> {
                            if (auth.callerContext().identityKind() == IdentityKind.SHOWCASE && ref.serverId() != null) {
                                access.recordShowcasePlaylistItems(ref.serverId(), ref.itemId(), pl);
                            }
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("ref", encodedRef);
                            out.put("provider", ref.provider());
                            out.put("type", "playlist");
                            out.put("id", ref.itemId());
                            out.put("title", pl.summary().title());
                            out.put("coverUrl", access.resolveCoverUrl(auth, pl.summary().coverUrl(), pl.summary().coverProxyRef()));
                            out.put("trackCount", pl.total());
                            out.put("tracks", pl.tracks().stream().map(t -> Map.of(
                                "ref", ResourceRefCodec.encode(t.ref()),
                                "id", t.ref().itemId(),
                                "title", t.title(),
                                "durationMs", t.durationMs())).toList());
                            out.put("path", pagePath);
                            return HttpSupport.okJsonWithScope(out, auth.cacheControl(net.siteContentCacheSeconds()), scope);
                        });
                    default -> Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Unsupported card kind"));
                });
            });
    }

    private static String accessScopeHeader(MusicAccessService.AuthorizedContext auth) {
        return !auth.revocable()
            && auth.poolSpec() != null
            && auth.poolSpec().toPublicReadRule().mode() == AudiencePolicy.Mode.ALL
            ? "public"
            : "private";
    }

    public static String buildSharePath(ResourceRef ref, String encodedRef) {
        if (ref.serverId() == null && ref.itemId().matches("^[A-Za-z0-9_-]{1,128}$")) {
            return "/music/" + ref.provider() + "/" + ref.kind().slug() + "/" + ref.itemId();
        }
        return "/music/r/" + encodedRef;
    }

    private Mono<ServerResponse> renderSpa(ServerRequest req) {
        return Mono.zip(
            settings.frontstage(),
            settings.player(),
            settings.ai(),
            guard.resolveCaller(req).onErrorReturn(RequestGuard.ResolvedCaller.anonymous())
        ).flatMap(tuple -> {
            var cfg = tuple.getT1();
            var playerCfg = tuple.getT2();
            var aiCfg = tuple.getT3();
            var caller = tuple.getT4();
            if (!cfg.pageEnabled()) {
                return ServerResponse.status(404).contentType(MediaType.TEXT_PLAIN).bodyValue("Music page disabled");
            }
            boolean isAdmin = caller.authenticated()
                && AudiencePolicy.isEffectiveSuperAdmin(caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
            ClassPathResource index = new ClassPathResource("folia/index.html", getClass().getClassLoader());
            String configJson;
            try {
                Map<String, Object> runtimeCfg = new LinkedHashMap<>();
                runtimeCfg.put("apiBase", "/music/v1");
                runtimeCfg.put("ucBase", "/apis/uc.api.music.5ee.net/v1alpha1");
                runtimeCfg.put("publicApiBase", "/apis/api.music.5ee.net/v1alpha1");
                runtimeCfg.put("consoleUrl", "/console/tools/music");
                runtimeCfg.put("sourceUrl", "/plugins/plugin-ncm/assets/static/folia/source/halo-folia-source.tar.gz");
                runtimeCfg.put("repositoryUrl", "https://github.com/sky121666/halo-plugin-ncm");
                runtimeCfg.put("icon", cfg.pageIcon());
                runtimeCfg.put("version", pluginVersion);
                runtimeCfg.put("title", cfg.pageTitle());
                runtimeCfg.put("subtitle", cfg.pageSubtitle());
                runtimeCfg.put("defaultHomeTab", cfg.defaultHomeTab());
                runtimeCfg.put("showMyPlaylistsTab", cfg.showMyPlaylistsTab());
                runtimeCfg.put("showLocalTab", cfg.showLocalTab());
                runtimeCfg.put("authenticated", caller.authenticated());
                runtimeCfg.put("isAdmin", isAdmin);
                runtimeCfg.put("ownerKey", caller.authenticated() && caller.ownerKey() != null ? caller.ownerKey() : "guest");
                boolean aiPermitted = caller.authenticated() && AudiencePolicy.matches(
                    aiCfg.toAudienceRule(), AudiencePolicy.RuleAction.BIND,
                    caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
                runtimeCfg.put("aiAvailable", aiCfg.enabled() && OptionalAiFoundationBridge.isRuntimePresent() && aiPermitted);
                runtimeCfg.put("autoPlayOnEnter", playerCfg.autoPlayOnEnter());
                runtimeCfg.put("resumeAcrossPages", playerCfg.resumeAcrossPages());
                runtimeCfg.put("publicSearchAudience", cfg.publicSearchAudience());
                configJson = MAPPER.writeValueAsString(runtimeCfg).replace("</", "<\\/");
            } catch (Exception e) {
                configJson = "{}";
            }
            String html;
            if (index.exists()) {
                try (var in = index.getInputStream()) {
                    String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    html = renderFoliaShellHtml(raw, cfg, configJson);
                } catch (Exception e) {
                    return HttpSupport.handleError(e);
                }
            } else {
                String safeTitle = escapeHtml(cfg.pageTitle());
                html = "<!doctype html><html><head><meta charset=\"utf-8\">"
                    + buildHeadTags(cfg)
                    + "<title>"
                    + safeTitle
                    + "</title>"
                    + "<script id=\"halo-music-config\" type=\"application/json\">"
                    + configJson
                    + "</script></head><body><div id=\"root\">Folia Web asset not bundled (-PskipFolia build).</div></body></html>";
            }
            return ServerResponse.ok()
                .contentType(MediaType.TEXT_HTML)
                .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)
                .bodyValue(html);
        });
    }

    static String renderFoliaShellHtml(String raw, MusicSettings.Frontstage cfg, String configJson) {
        String safeTitle = escapeHtml(cfg.pageTitle());
        String headTags = buildHeadTags(cfg);
        String stripped = ICON_LINK_PATTERN.matcher(raw).replaceAll("");
        if (stripped.contains("<title>Folia</title>")) {
            stripped = stripped.replace("<title>Folia</title>", "<title>" + safeTitle + "</title>")
                .replace("<!-- __MUSIC_FOLIA_HEAD__ -->", headTags);
        } else {
            stripped = stripped.replace("<!-- __MUSIC_FOLIA_HEAD__ -->", "<title>" + safeTitle + "</title>" + headTags);
        }
        return stripped.replace("__MUSIC_FOLIA_CONFIG__", configJson);
    }

    private static String buildHeadTags(MusicSettings.Frontstage cfg) {
        String safeIcon = escapeHtml(cfg.pageIcon());
        String iconTypeAttr = cfg.pageIcon().toLowerCase(Locale.ROOT).endsWith(".svg")
            ? " type=\"image/svg+xml\""
            : "";
        String metaDesc = cfg.pageSubtitle().isBlank()
            ? ""
            : "<meta name=\"description\" content=\"" + escapeHtml(cfg.pageSubtitle()) + "\" />";
        return "<link rel=\"icon\"" + iconTypeAttr + " href=\"" + safeIcon + "\" />"
            + "<link rel=\"apple-touch-icon\" href=\"" + safeIcon + "\" />"
            + metaDesc;
    }

    private Mono<ServerResponse> withPublicRateLimit(ServerRequest req, String bucket, java.util.function.Supplier<Mono<ServerResponse>> action) {
        return settings.network().flatMap(net -> {
            String ip = MusicSettings.resolveClientIp(req, net);
            if (!limiter.tryAcquire("pub:" + bucket + ":" + ip, net.rateLimitPublicPerMinute())) {
                return HttpSupport.errorResponse(new MusicException(MusicErrorCode.RATE_LIMITED, "Rate limit exceeded"));
            }
            return Mono.defer(action);
        }).onErrorResume(HttpSupport::handleError);
    }

    private static SearchScope parseScope(String raw) {
        if (raw == null || raw.isBlank()) return SearchScope.TRACK;
        try {
            return SearchScope.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid search scope: " + raw);
        }
    }

    private static String escapeHtml(String s) {
        return s == null ? "" : s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;");
    }
}
