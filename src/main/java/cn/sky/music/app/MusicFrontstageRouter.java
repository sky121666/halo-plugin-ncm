package cn.sky.music.app;

import static cn.sky.music.app.OpenApiSupport.expectedOwnerHeader;
import static cn.sky.music.app.OpenApiSupport.headerParam;
import static cn.sky.music.app.OpenApiSupport.okJson;
import static cn.sky.music.app.OpenApiSupport.okJsonObject;
import static cn.sky.music.app.OpenApiSupport.pathParam;
import static cn.sky.music.app.OpenApiSupport.queryIds;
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
import cn.sky.music.spi.MusicProvider.CatalogCapability;
import cn.sky.music.spi.MusicProvider.ExploreCapability;
import cn.sky.music.spi.MusicProvider.LyricsCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.SearchCapability;
import cn.sky.music.spi.MusicProvider.TrackEnrichmentCapability;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.DirectHttpsUrl;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.PlayStatus;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MusicModels;
import cn.sky.music.spi.model.MusicModels.LyricDocument;
import cn.sky.music.spi.model.MusicModels.LyricTrack;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.TrackReplacement;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springdoc.core.fn.builders.operation.Builder;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.util.HtmlUtils;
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
    private static final Pattern LRC_WORD_TIME = Pattern.compile("<\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?>");
    private static final Pattern WORD_TIMED_LINE = Pattern.compile("^\\[(\\d{1,12}),\\d{1,12}](.*)$");
    private static final Pattern YRC_WORD_TIME = Pattern.compile("\\(-?\\d+,\\d+,\\d+\\)");
    private static final Pattern QRC_WORD_TIME = Pattern.compile("\\(-?\\d+,\\d+\\)");
    private static final Pattern KRC_WORD_TIME = Pattern.compile("<-?\\d+,\\d+,\\d+>");
    private static final Pattern QRC_LYRIC_CONTENT = Pattern.compile("\\bLyricContent=\"([^\"]*)\"");
    private static final Set<String> TIMED_LYRIC_FORMATS = Set.of("lrc", "enhanced-lrc", "yrc", "qrc", "krc");
    private static final int LEGACY_CARD_TRACK_LIMIT = 50;
    private static final Pattern ICON_LINK_PATTERN = Pattern.compile("<link\\s+rel=\"(?:icon|apple-touch-icon)\"[^>]*/?>\\s*");
    private static final Pattern META_DESCRIPTION_PATTERN = Pattern.compile(
        "<meta\\s+(?:[^>]*?\\s)?name=[\"']description[\"'][^>]*/?>\\s*",
        Pattern.CASE_INSENSITIVE);
    /** QQ 歌单的全局公开目录 ID（tid）；个人歌单目录（dirId）只出现在绑定上下文内。 */
    private static final Pattern PUBLIC_QQ_PLAYLIST_TID = Pattern.compile("[1-9][0-9]{0,18}");

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final MusicAccessService access;
    private final MediaProxyHandler mediaProxy;
    private final RequestGuard guard;
    private final MusicSettings settings;
    private final RateLimiter limiter;
    private final ReactiveExtensionClient client;
    private final String pluginVersion;
    private final @Nullable BindingNotificationService notifications;
    private final @Nullable String cachedFoliaIndexHtml;
    private final ExploreWebRequests exploreWeb = new ExploreWebRequests(System::nanoTime);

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
        this(registry, poolService, access, mediaProxy, guard, settings, limiter, client, (PluginContext) null, null);
    }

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
        this(registry, poolService, access, mediaProxy, guard, settings, limiter, client,
            pluginContextProvider == null ? null : pluginContextProvider.getIfAvailable(), null);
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
        ObjectProvider<PluginContext> pluginContextProvider,
        ObjectProvider<BindingNotificationService> notificationServiceProvider
    ) {
        this(registry, poolService, access, mediaProxy, guard, settings, limiter, client,
            pluginContextProvider == null ? null : pluginContextProvider.getIfAvailable(),
            notificationServiceProvider == null ? null : notificationServiceProvider.getIfAvailable());
    }

    MusicFrontstageRouter(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        MediaProxyHandler mediaProxy,
        RequestGuard guard,
        MusicSettings settings,
        RateLimiter limiter,
        ReactiveExtensionClient client,
        @Nullable PluginContext pluginContext,
        @Nullable BindingNotificationService notifications
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.access = access;
        this.mediaProxy = mediaProxy;
        this.guard = guard;
        this.settings = settings;
        this.limiter = limiter;
        this.client = client;
        this.pluginVersion = (pluginContext != null && pluginContext.getVersion() != null
            && !pluginContext.getVersion().isBlank())
            ? pluginContext.getVersion() : "1.0.0";
        this.notifications = notifications;
        this.cachedFoliaIndexHtml = loadBundledFoliaIndexHtml();
    }

    private @Nullable String loadBundledFoliaIndexHtml() {
        ClassPathResource index = new ClassPathResource("folia/index.html", getClass().getClassLoader());
        if (!index.exists()) {
            return null;
        }
        try (var in = index.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load bundled folia/index.html", e);
        }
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
            .GET("/music/v1/explore/{provider}/{view}", this::exploreView, MusicFrontstageRouter::describeExploreView)
            .GET("/music/v1/search/{provider}", this::search, b -> okJson(
                providerReadParams(queryIntParam(queryIntParam(queryParam(queryParam(
                    pathParam(b.operationId("FrontstageSearch").tag(TAG).description("音源搜索"), "provider", "音源 ID"),
                    "q", true, "关键词"), "scope", false, "TRACK|ALBUM|ARTIST|PLAYLIST"),
                    "offset", false, "分页偏移"), "limit", false, "分页大小")),
                Map.class))
            .GET("/music/v1/suggest/{provider}", this::suggest, b -> okJson(
                providerReadParams(queryParam(
                    pathParam(b.operationId("FrontstageSuggest").tag(TAG).description(
                        "搜索联想建议；音源未声明 SEARCH_SUGGEST 时返回 404 unsupported_operation（保留兼容路由）"),
                        "provider", "音源 ID"),
                    "q", true, "关键词")),
                Map.class))
            .GET("/music/v1/hot-keywords/{provider}", this::hotKeywords, b -> okJsonObject(
                providerReadParams(pathParam(b.operationId("FrontstageHotKeywords").tag(TAG).description(
                    "音源热门搜索词；需音源声明 SEARCH_HOT_KEYWORDS，当前没有音源声明，"
                        + "因此固定返回 404 unsupported_operation（保留兼容路由，待有前端消费者后再接入）"),
                    "provider", "音源 ID"))))
            .GET("/music/v1/catalog/{ref}", this::catalog, b -> okJson(
                bindingReadParams(queryIntParam(queryIntParam(
                    pathParam(b.operationId("FrontstageCatalog").tag(TAG).description("读取曲目/专辑/歌手/歌单目录"), "ref", "Base64URL ResourceRef"),
                    "offset", false, "分页偏移"), "limit", false, "分页大小")),
                Map.class))
            .GET("/music/v1/catalog/{ref}/{view}", this::catalogPage, b -> okJson(
                bindingReadParams(queryIntParam(queryIntParam(pathParam(pathParam(
                    b.operationId("FrontstageCatalogPage").tag(TAG).description("专辑或歌手目录分页"),
                    "ref", "Base64URL ResourceRef"), "view", "tracks（专辑或歌手）|albums（仅歌手）"),
                    "offset", false, "分页偏移，默认 0"), "limit", false, "分页大小，默认 100，上限 200")),
                PageResult.class))
            .GET("/music/v1/tracks/{provider}", this::tracks, b -> okJsonObject(
                providerReadParams(queryIds(
                    pathParam(b.operationId("FrontstageTrackDetails").tag(TAG).description("按输入次序批量读取曲目"),
                        "provider", "音源 ID"),
                    true, 50, "曲目 ID，可重复传入 id。音源实际批量上限见 trackDetailsPerRequest"))))
            .GET("/music/v1/tracks/{ref}/{view}", this::trackEnrichment, b -> okJsonObject(
                bindingReadParams(pathParam(pathParam(
                    b.operationId("FrontstageTrackEnrichment").tag(TAG).description("曲目与歌词增强信息"),
                    "ref", "Base64URL TRACK ResourceRef"), "view", "replacement|catalog-refs|lyric-alias|chorus|alternate-artist"))))
            .GET("/music/v1/play/{ref}", this::play, b -> okJson(
                bindingReadParams(queryParam(
                    pathParam(b.operationId("FrontstageResolvePlay").tag(TAG).description("解析曲目播放地址或代理票据"), "ref", "Base64URL ResourceRef"),
                    "quality", false, "音质标识")),
                Map.class))
            .GET("/music/v1/lyrics/{ref}", this::lyrics, b -> okJson(
                bindingReadParams(queryParam(
                    pathParam(b.operationId("FrontstageLyrics").tag(TAG).description("获取多轨道歌词"), "ref", "Base64URL ResourceRef"),
                    "view", false, "timed 返回逐行时间轴")),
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

    private static Builder describeExploreView(Builder b) {
        b.operationId("FrontstageExploreView").tag(TAG).description(
            "音源探索分页与榜单；feed 与 section 的会话层按音源声明的 EXPLORE_FEED / EXPLORE_SECTION_ITEMS "
                + "操作准入，未声明对应操作的音源返回 404 unsupported_operation");
        pathParam(b, "provider", "音源 ID");
        pathParam(b, "view", "feed|section|charts|category-playlists");
        queryParam(b, "cursor", false, "探索分页游标，section 必填，feed 后续页使用");
        queryParam(b, "category", false, "分类标识，category-playlists 必填");
        queryIntParam(b, "offset", false, "分类歌单分页偏移");
        queryIntParam(b, "limit", false, "分类歌单分页大小");
        providerReadParams(b);
        headerParam(b, ExploreWebRequests.SESSION_HEADER, "Web 探索轮次标识，使用种子或继续该轮次时必填");
        headerParam(b, ExploreWebRequests.SEEDS_HEADER, "逗号分隔的 Base64URL ResourceRef，仅接受于 feed 首次请求");
        return okJsonObject(b);
    }

    private static Builder providerReadParams(Builder b) {
        return bindingReadParams(queryParam(b, "serverId", false,
            "NAS 服务器 UUID；NAS 音源读取绑定资源时必填，固定上游音源可省略"));
    }

    private static Builder bindingReadParams(Builder b) {
        return expectedOwnerHeader(queryParam(b, "expectedBindingId", false,
            "显式个人绑定 ID，与当前会话的真实绑定比对。QQ 纯数字 tid 省略本参数时读公开目录，"
                + "私密数字歌单需指定绑定。QQ 的 liked 引用表示当前会话的本人喜欢目录"));
    }

    @Bean
    public RouterFunction<ServerResponse> musicSpaRoutes() {
        return route(GET("/music"), this::renderSpa)
            .andRoute(GET("/music/"), this::renderSpa)
            .andRoute(GET("/music/{section:library|search|explore|settings}"), this::renderSpa)
            .andRoute(GET("/music/r/{ref}"), this::renderSpa)
            .andRoute(GET("/music/lyric/{ref:(?![0-9]{1,20}$)[A-Za-z0-9_-]{4,512}}"), this::compatTimedLyric)
            .andRoute(GET("/music/{provider}/{kind:track|album|artist|playlist}/{itemId}")
                .and(req -> !req.path().startsWith("/music/card/")), this::renderSpa);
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
                        var cap = auth.operation(Operation.EXPLORE_HOME, ExploreCapability.class);
                        return settings.network().flatMap(net ->
                            HttpSupport.requireResponse(cap.homeBlocks(auth.callerContext(), limit))
                                .map(blocks -> blocks.stream().map(b -> access.withCoverUrls(auth, b)).toList())
                                .flatMap(blocks -> HttpSupport.okJson(Map.of("provider", p, "blocks", blocks),
                                    auth.cacheControl(net.publicCacheSeconds()))));
                    }));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> exploreView(ServerRequest req) {
        String view = req.pathVariable("view");
        if (("feed".equals(view) || "section".equals(view)) && ExploreWebRequests.requested(req)) {
            return withPublicRateLimit(req, "explore:" + req.pathVariable("provider"), () ->
                guard.resolveCaller(req).flatMap(caller -> resolvePublicProvider(req, caller)
                    .flatMap(auth -> exploreWeb.read(req, caller, auth, access))));
        }
        return withPublicProviderRead(req, "explore", auth -> {
            var ctx = auth.callerContext();
            Mono<?> data = switch (req.pathVariable("view")) {
                case "feed" -> auth.operation(Operation.EXPLORE_FEED, ExploreCapability.class)
                    .getExploreFeed(ctx, HttpSupport.textQueryParam(req, "cursor", 2048, false))
                    .map(page -> access.withCoverUrls(auth, page));
                case "section" -> auth.operation(Operation.EXPLORE_SECTION_ITEMS, ExploreCapability.class)
                    .getExploreSectionItems(ctx, HttpSupport.textQueryParam(req, "cursor", 2048, true))
                    .map(page -> access.withCoverUrls(auth, page));
                case "charts" -> auth.operation(Operation.EXPLORE_CHARTS, ExploreCapability.class).charts(ctx)
                    .map(items -> Map.of("items", items.stream().map(pl -> access.withCoverUrl(auth, pl)).toList()));
                case "category-playlists" -> auth.operation(Operation.EXPLORE_CATEGORY_PLAYLISTS, ExploreCapability.class)
                    .categoryPlaylists(ctx, HttpSupport.textQueryParam(req, "category", 200, true),
                        HttpSupport.intQueryParam(req, "offset", 0, 0, 10_000),
                        HttpSupport.intQueryParam(req, "limit", 30, 1, 100))
                    .map(page -> page.map(pl -> access.withCoverUrl(auth, pl)));
                default -> Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown explore view"));
            };
            return HttpSupport.requireResponse(data).flatMap(result ->
                HttpSupport.okJsonWithScope(result, auth.cacheControl(0), accessScopeHeader(auth)));
        });
    }

    private Mono<ServerResponse> search(ServerRequest req) {
        return Mono.defer(() -> {
            String q = HttpSupport.singleQueryParam(req, "q");
            if (q == null || q.isBlank()) {
                return HttpSupport.errorResponse(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "q is required"));
            }
            String scopeRaw = HttpSupport.singleQueryParam(req, "scope");
            SearchScope scope = parseScope(scopeRaw);
            int offset = HttpSupport.intQueryParam(req, "offset", 0, 0, 5000);
            int limit = HttpSupport.intQueryParam(req, "limit", 20, 1, 100);
            return settings.frontstage().zipWith(settings.network()).flatMap(cfg -> {
                String ip = MusicSettings.resolveClientIp(req, cfg.getT2());
                if (!limiter.tryAcquire("search:" + ip, cfg.getT2().searchPerMinute())) {
                    return HttpSupport.errorResponse(new MusicException(MusicErrorCode.RATE_LIMITED, "Search rate limited"));
                }
                return guard.resolveCaller(req).flatMap(caller -> {
                    boolean restricted = "AUTHENTICATED".equalsIgnoreCase(cfg.getT1().publicSearchAudience());
                    if (restricted && !caller.authenticated()) {
                        return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED,
                            "Anonymous search disabled by site setting"));
                    }
                    return resolvePublicProvider(req, caller)
                        .flatMap(auth -> {
                            var cap = auth.operation(searchOperation(scope), SearchCapability.class);
                            if (cap.requiresAccountForSearch() && auth.callerContext().identityKind() == IdentityKind.GUEST) {
                                return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Search requires account binding"));
                            }
                            return HttpSupport.requireResponse(cap.search(auth.callerContext(), q.trim(), scope, offset, limit))
                                .map(res -> access.withCoverUrls(auth, res))
                                .flatMap(res -> HttpSupport.okJson(res, auth.cacheControl(restricted ? 0 : cfg.getT2().publicCacheSeconds())));
                        });
                });
            });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> suggest(ServerRequest req) {
        return Mono.defer(() -> {
            String q = HttpSupport.singleQueryParam(req, "q");
            boolean empty = q == null || q.isBlank();
            return withSearchDiscovery(req, "suggest", Operation.SEARCH_SUGGEST, empty ? 0 : 60,
                (cap, ctx) -> empty ? Mono.just(List.of()) : cap.suggest(ctx, q.trim()));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> hotKeywords(ServerRequest req) {
        return withSearchDiscovery(req, "hot-keywords", Operation.SEARCH_HOT_KEYWORDS, 60, SearchCapability::hotKeywords);
    }

    private Mono<ServerResponse> withSearchDiscovery(
        ServerRequest req, String bucket, Operation operation, int cacheSeconds,
        BiFunction<SearchCapability, CallerContext, Mono<?>> read
    ) {
        return withPublicRateLimit(req, bucket + ":" + req.pathVariable("provider"), () ->
            settings.frontstage().zipWith(guard.resolveCaller(req)).flatMap(authorized -> {
                boolean restricted = "AUTHENTICATED".equalsIgnoreCase(authorized.getT1().publicSearchAudience());
                if (restricted && !authorized.getT2().authenticated()) {
                    return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Anonymous search disabled by site setting"));
                }
                return resolvePublicProvider(req, authorized.getT2()).flatMap(auth -> {
                    var cap = auth.operation(operation, SearchCapability.class);
                    if (cap.requiresAccountForSearch() && auth.callerContext().identityKind() == IdentityKind.GUEST) {
                        return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Search requires account binding"));
                    }
                    return HttpSupport.requireResponse(read.apply(cap, auth.callerContext()))
                        .flatMap(items -> HttpSupport.okJson(Map.of("items", items), auth.cacheControl(restricted ? 0 : cacheSeconds)));
                });
            }));
    }

    private Mono<ServerResponse> withPublicProviderRead(
        ServerRequest req, String bucket, Function<MusicAccessService.AuthorizedContext, Mono<ServerResponse>> read
    ) {
        String provider = req.pathVariable("provider");
        return withPublicRateLimit(req, bucket + ":" + provider, () ->
            guard.resolveCaller(req).flatMap(caller -> resolvePublicProvider(req, caller)).flatMap(read));
    }

    private Mono<MusicAccessService.AuthorizedContext> resolvePublicProvider(
        ServerRequest req, RequestGuard.ResolvedCaller caller
    ) {
        guard.assertExpectedOwner(req, caller);
        String provider = req.pathVariable("provider");
        String serverId = HttpSupport.singleQueryParam(req, "serverId");
        if (req.queryParams().containsKey("expectedBindingId")) {
            return access.resolvePersonal(provider, serverId,
                HttpSupport.textQueryParam(req, "expectedBindingId", 200, true), caller, false);
        }
        return access.resolveDiscovery(provider, serverId, caller);
    }

    private Mono<ServerResponse> catalog(ServerRequest req) {
        return withPublicRateLimit(req, "catalog", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            int offset = HttpSupport.intQueryParam(req, "offset", 0, 0, MusicAccessService.MAX_PLAYLIST_OFFSET);
            int limit = HttpSupport.intQueryParam(req, "limit", 100, 1, MusicAccessService.MAX_PLAYLIST_PAGE_SIZE);
            return resolveResource(req, ref)
                .flatMap(auth -> {
                    var ctx = auth.callerContext();
                    String id = ref.itemId();
                    Mono<?> data = switch (ref.kind()) {
                        case TRACK -> auth.operation(Operation.TRACK_DETAIL, CatalogCapability.class).getTracks(ctx, List.of(id))
                            .filter(tracks -> !tracks.isEmpty())
                            .map(tracks -> access.withCoverUrl(auth, tracks.getFirst()));
                        case CLOUD_TRACK -> auth.operation(Operation.CLOUD_TRACK_DETAIL, CatalogCapability.class)
                            .getCloudTrack(ctx, id).map(track -> access.withCoverUrl(auth, track));
                        case ALBUM -> auth.operation(Operation.ALBUM_DETAIL, CatalogCapability.class)
                            .getAlbum(ctx, id).map(album -> access.withCoverUrls(auth, album));
                        case ARTIST -> auth.operation(Operation.ARTIST_DETAIL, CatalogCapability.class)
                            .getArtist(ctx, id).map(artist -> access.withCoverUrls(auth, artist));
                        case PLAYLIST -> access.readPlaylist(auth, ref,
                            auth.operation(Operation.PLAYLIST_DETAIL, CatalogCapability.class), offset, limit)
                            .map(playlist -> access.withCoverUrls(auth, playlist));
                        default -> Mono.error(new MusicException(MusicErrorCode.INVALID_REF,
                            "Unsupported catalog kind: " + ref.kind()));
                    };
                    return resourceJson(auth, trackPersonalRebindRejection(auth, data).switchIfEmpty(Mono.error(
                        new MusicException(MusicErrorCode.NOT_FOUND, "Catalog resource not found"))));
                });
        });
    }

    private Mono<ServerResponse> catalogPage(ServerRequest req) {
        return withPublicRateLimit(req, "catalog", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            int offset = HttpSupport.intQueryParam(req, "offset", 0, 0, 10_000);
            int limit = HttpSupport.intQueryParam(req, "limit", 100, 1, 200);
            String view = req.pathVariable("view");
            return resolveResource(req, ref).flatMap(auth -> {
                var ctx = auth.callerContext();
                String id = ref.itemId();
                Mono<?> page = switch (view) {
                    case "tracks" -> switch (ref.kind()) {
                        case ALBUM -> auth.operation(Operation.ALBUM_TRACKS, CatalogCapability.class)
                            .getAlbumTracks(ctx, id, offset, limit)
                            .map(result -> result.map(track -> access.withCoverUrl(auth, track)));
                        case ARTIST -> auth.operation(Operation.ARTIST_TRACKS, CatalogCapability.class)
                            .getArtistTracks(ctx, id, offset, limit)
                            .map(result -> result.map(track -> access.withCoverUrl(auth, track)));
                        default -> Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Tracks page requires ALBUM or ARTIST ref"));
                    };
                    case "albums" -> {
                        if (ref.kind() != ResourceKind.ARTIST) {
                            yield Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Albums page requires ARTIST ref"));
                        }
                        yield auth.operation(Operation.ARTIST_ALBUMS, CatalogCapability.class)
                            .getArtistAlbums(ctx, id, offset, limit)
                            .map(result -> result.map(album -> access.withCoverUrl(auth, album)));
                    }
                    default -> Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown catalog page"));
                };
                return resourceJson(auth, trackPersonalRebindRejection(auth, page));
            });
        });
    }

    private Mono<ServerResponse> tracks(ServerRequest req) {
        return withPublicProviderRead(req, "tracks", auth -> {
            var cap = auth.operation(Operation.TRACK_DETAILS, CatalogCapability.class);
            int capLimit = Math.max(1, Math.min(50, cap.trackDetailsPerRequest()));
            List<String> ids = HttpSupport.idQueryParams(req, "id", capLimit);
            return resourceJson(auth, cap.getTrackDetails(auth.callerContext(), ids).map(tracks -> {
                if (tracks.size() != ids.size()) {
                    throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Batch result does not match the requested ids");
                }
                return Map.of("items", tracks.stream().map(track -> access.withCoverUrl(auth, track)).toList());
            }));
        });
    }

    private Mono<ServerResponse> trackEnrichment(ServerRequest req) {
        return withPublicRateLimit(req, "tracks", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            if (ref.kind() != ResourceKind.TRACK) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Track enrichment requires TRACK ref"));
            }
            return resolveResource(req, ref).flatMap(auth -> {
                var ctx = auth.callerContext();
                String id = ref.itemId();
                Mono<?> data = switch (req.pathVariable("view")) {
                    case "replacement" -> auth.operation(Operation.TRACK_REPLACEMENT, TrackEnrichmentCapability.class)
                        .getTrackReplacement(ctx, id)
                        .map(item -> Map.of("item", new TrackReplacement(access.withCoverUrl(auth, item.song()), item.label())))
                        .defaultIfEmpty(Map.of());
                    case "catalog-refs" -> auth.operation(Operation.TRACK_CATALOG_REFS, TrackEnrichmentCapability.class)
                        .resolveTrackCatalogRefs(ctx, id)
                        .map(item -> Map.of("item", access.withCoverUrl(auth, item))).defaultIfEmpty(Map.of());
                    case "lyric-alias" -> auth.operation(Operation.LYRIC_SEARCH_ALIAS, TrackEnrichmentCapability.class)
                        .getLyricSearchAlias(ctx, id).map(item -> Map.of("item", item)).defaultIfEmpty(Map.of());
                    case "chorus" -> auth.operation(Operation.LYRIC_CHORUS, TrackEnrichmentCapability.class)
                        .getChorusRanges(ctx, id).map(items -> Map.of("items", items));
                    case "alternate-artist" -> auth.operation(Operation.LYRIC_ALTERNATE_ARTIST, TrackEnrichmentCapability.class)
                        .getAlternateArtistName(ctx, id).map(item -> Map.of("item", item)).defaultIfEmpty(Map.of());
                    default -> Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown track information view"));
                };
                return resourceJson(auth, trackPersonalRebindRejection(auth, data));
            });
        });
    }

    /**
     * 解析资源访问上下文。QQ 歌单的“公开 tid / 个人 dirId”公私契约在这里收口（见 docs/开发与接口.md）：
     * <ul>
     *   <li>带 {@code expectedBindingId} 的请求一律按“显式个人绑定”读取，并与当前会话的真实绑定比对；
     *       游客或伪造值只会得到 401（{@code auth_required}）或 401（{@code auth_expired}），
     *       不会因为客户端自报标记就拿到个人资料；</li>
     *   <li>不带绑定提示时，QQ 的纯数字 {@code tid} 是公开目录 ID，按匿名公开目录读取，
     *       既不携带个人凭证，也不会被悄悄升级成个人读取；</li>
     *   <li>私密数字歌单必须显式带上绑定提示。“喜欢”的专用引用表示当前会话的本人目录，
     *       游客仍需先登录绑定。</li>
     * </ul>
     */
    private Mono<MusicAccessService.AuthorizedContext> resolveResource(ServerRequest req, ResourceRef ref) {
        String expectedBindingId = HttpSupport.textQueryParam(req, "expectedBindingId", 200, false);
        if (ref.kind() == ResourceKind.CLOUD_TRACK || expectedBindingId != null) {
            return guard.requireAuthenticated(req).doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> access.resolveBoundResource(ref, expectedBindingId, caller));
        }
        return guard.resolveCaller(req)
            .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
            .flatMap(caller -> access.resolvePlaybackOrRead(ref.provider(), ref.serverId(), caller,
                preferPersonal(ref), true, ref));
    }

    /**
     * 有绑定且有权时是否优先读调用方自己的个人视图。仅 QQ 的纯数字歌单 {@code tid} 是全局公开目录条目，
     * 因此不优先个人绑定；数值形状只用于把请求判为“公开”，绝不会据此提升为个人读取。
     */
    private static boolean preferPersonal(ResourceRef ref) {
        return !(ref.kind() == ResourceKind.PLAYLIST && "qq".equals(ref.provider())
            && PUBLIC_QQ_PLAYLIST_TID.matcher(ref.itemId()).matches());
    }

    private Mono<ServerResponse> resourceJson(MusicAccessService.AuthorizedContext auth, Mono<?> data) {
        return HttpSupport.requireResponse(data).flatMap(result -> settings.network()
            .flatMap(net -> HttpSupport.okJsonWithScope(result, auth.cacheControl(net.publicCacheSeconds()), accessScopeHeader(auth))));
    }

    private Mono<ServerResponse> play(ServerRequest req) {
        return withPublicRateLimit(req, "play", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            boolean cloud = ref.kind() == ResourceKind.CLOUD_TRACK;
            if (ref.kind() != ResourceKind.TRACK && !cloud) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "play requires TRACK or CLOUD_TRACK ref"));
            }
            String quality = HttpSupport.singleQueryParam(req, "quality");
            return resolveResource(req, ref)
                .flatMap(auth -> {
                    var cap = auth.operation(cloud ? Operation.CLOUD_PLAYBACK : Operation.PLAYBACK, MusicProvider.PlaybackCapability.class);
                    var playback = cloud ? cap.resolveCloudPlay(auth.callerContext(), ref.itemId(), quality)
                        : cap.resolvePlay(auth.callerContext(), ref.itemId(), quality);
                    return trackPersonalRebindRejection(auth, HttpSupport.requireResponse(playback))
                        .doOnNext(resolution -> {
                            if (cloud && resolution.delivery() != null
                                && (!(resolution.delivery() instanceof SameOriginMediaRef delivery)
                                    || !delivery.revocable()
                                    || !ref.provider().equals(delivery.mediaRef().provider())
                                    || !Objects.equals(ref.serverId(), delivery.mediaRef().serverId())
                                    || delivery.mediaRef().kind() != ResourceKind.MEDIA)) {
                                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Cloud playback requires a revocable media reference");
                            }
                        })
                        .flatMap(res -> res.status() == PlayStatus.REBIND_REQUIRED
                            ? markNonRefreshableBindingExpired(auth).onErrorComplete().thenReturn(res)
                            : Mono.just(res))
                        .flatMap(res -> HttpSupport.okJson(access.toPlayDto(auth, res),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        });
    }

    /** 旧文章音频只有在播放器实际取件时才解析，卡片读取无需逐曲取播放地址。 */
    public Mono<ServerResponse> redirectLegacyAudio(ResourceRef ref, ServerRequest req) {
        return withPublicRateLimit(req, "play", () -> {
            guard.assertSameOrigin(req, "legacy playback");
            String quality = HttpSupport.singleQueryParam(req, "level");
            return resolveResource(req, ref)
                .flatMap(auth -> trackPersonalRebindRejection(auth, HttpSupport.requireResponse(auth.operation(Operation.PLAYBACK,
                    MusicProvider.PlaybackCapability.class).resolvePlay(auth.callerContext(), ref.itemId(), quality))))
                .flatMap(result -> {
                    if (!(result.delivery() instanceof DirectHttpsUrl direct)
                        || (result.status() != PlayStatus.FULL && result.status() != PlayStatus.TRIAL)) {
                        return HttpSupport.errorResponse(new MusicException(MusicErrorCode.NOT_FOUND, "No playable stream"));
                    }
                    URI target = URI.create(direct.url());
                    if (!"https".equalsIgnoreCase(target.getScheme()) || target.getHost() == null
                        || target.getRawUserInfo() != null) {
                        return HttpSupport.errorResponse(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Invalid playback URL"));
                    }
                    return ServerResponse.status(HttpStatus.FOUND).location(target)
                        .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)
                        .header("X-Robots-Tag", "noindex")
                        .build();
                });
        });
    }

    private Mono<ServerResponse> lyrics(ServerRequest req) {
        return withPublicRateLimit(req, "lyrics", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            if (ref.kind() != ResourceKind.TRACK && ref.kind() != ResourceKind.LYRIC && ref.kind() != ResourceKind.CLOUD_TRACK) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "lyrics requires TRACK, CLOUD_TRACK or LYRIC ref"));
            }
            if ("timed".equalsIgnoreCase(HttpSupport.singleQueryParam(req, "view"))) {
                return renderTimedLyricJson(ref, req);
            }
            return resolveResource(req, ref).flatMap(auth -> resourceJson(auth,
                trackPersonalRebindRejection(auth, lyricDocument(auth, ref))));
        });
    }

    private <T> Mono<T> trackPersonalRebindRejection(MusicAccessService.AuthorizedContext auth, Mono<T> source) {
        if (auth == null || auth.callerContext() == null
            || auth.callerContext().identityKind() != IdentityKind.USER) {
            return source;
        }
        return source.onErrorResume(MusicException.class, error ->
            error.errorCode() == MusicErrorCode.REBIND_REQUIRED
                ? markNonRefreshableBindingExpired(auth).onErrorComplete().then(Mono.error(error))
                : Mono.error(error));
    }

    private Mono<Void> markNonRefreshableBindingExpired(MusicAccessService.AuthorizedContext auth) {
        if (auth == null || auth.callerContext() == null
            || auth.callerContext().identityKind() != IdentityKind.USER) {
            return Mono.empty();
        }
        boolean refreshable = auth.provider().capability(MusicProvider.AuthCapability.class)
            .filter(MusicProvider.AuthCapability::supportsCredentialRefresh)
            .isPresent();
        if (refreshable) {
            return Mono.empty();
        }
        String owner = auth.callerContext().ownerKey();
        if (owner == null) {
            return Mono.empty();
        }
        var binding = auth.poolSpec().getBindings().get(owner);
        if (binding == null) {
            return Mono.empty();
        }
        return poolService.requireRebindIfCurrent(auth.provider().descriptor().id(), owner, binding)
            .flatMap(transitioned -> transitioned && notifications != null
                ? notifications.notifyBindingExpired(auth.provider(), owner, binding)
                : Mono.empty());
    }

    private Mono<LyricDocument> lyricDocument(MusicAccessService.AuthorizedContext auth, ResourceRef ref) {
        if (ref.kind() == ResourceKind.CLOUD_TRACK) {
            return auth.operation(Operation.CLOUD_LYRICS, LyricsCapability.class)
                .getCloudLyrics(auth.callerContext(), ref.itemId());
        }
        return auth.operation(Operation.LYRICS, LyricsCapability.class)
            .getLyrics(auth.callerContext(), ref.itemId());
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

    /** 供历史歌词兼容路由 {@code /music/lyric/{id}} 复用统一公开限流。 */
    public Mono<ServerResponse> renderLegacyTimedLyric(ResourceRef ref, ServerRequest req) {
        return withPublicRateLimit(req, "lyrics", () -> renderTimedLyricJson(ref, req));
    }

    /** 输出主题歌词胶囊兼容的 timed 歌词 JSON，包括原始歌词格式和逐行时间轴。 */
    public Mono<ServerResponse> renderTimedLyricJson(ResourceRef ref, ServerRequest req) {
        return resolveResource(req, ref)
            .flatMap(auth -> {
                return settings.network().flatMap(net ->
                    HttpSupport.requireResponse(lyricDocument(auth, ref))
                        .flatMap(doc -> HttpSupport.okJson(toTimedLyricPayload(doc),
                            auth.cacheControl(net.publicCacheSeconds()))));
            });
    }

    static Map<String, Object> toTimedLyricPayload(LyricDocument doc) {
        Map<String, String> formats = new LinkedHashMap<>();
        for (LyricTrack t : doc.tracks()) {
            if (!"main".equalsIgnoreCase(t.role()) || t.format() == null) continue;
            String content = t.content();
            if (content == null || content.isBlank()) continue;
            String format = t.format().toLowerCase(Locale.ROOT);
            if (TIMED_LYRIC_FORMATS.contains(format)) {
                formats.putIfAbsent(format, content);
            }
        }
        List<Map<String, Object>> lines = new ArrayList<>();
        String mainLrc = formats.getOrDefault("lrc", formats.get("enhanced-lrc"));
        if (mainLrc != null) {
            for (String rawLine : mainLrc.split("\\r?\\n")) {
                Matcher m = LRC_TIME_TAG.matcher(rawLine);
                List<Long> stamps = new ArrayList<>();
                int lastEnd = 0;
                while (m.find()) {
                    // Consecutive leading tags repeat a line. After text begins they time words.
                    if (lastEnd > 0 && !rawLine.substring(lastEnd, m.start()).isBlank()) break;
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
                String text = LRC_TIME_TAG.matcher(rawLine.substring(lastEnd)).replaceAll("");
                text = LRC_WORD_TIME.matcher(text).replaceAll("").strip();
                if (text.isEmpty()) continue;
                for (long stamp : stamps) {
                    lines.add(Map.of("t", stamp, "text", text));
                }
            }
        }
        if (lines.isEmpty() && formats.containsKey("yrc")) {
            appendWordTimedLines(lines, formats.get("yrc"), YRC_WORD_TIME);
        }
        if (lines.isEmpty() && formats.containsKey("qrc")) {
            String qrc = formats.get("qrc");
            Matcher content = QRC_LYRIC_CONTENT.matcher(qrc);
            appendWordTimedLines(lines,
                content.find() ? HtmlUtils.htmlUnescape(content.group(1)) : qrc,
                QRC_WORD_TIME);
        }
        if (lines.isEmpty() && formats.containsKey("krc")) {
            appendWordTimedLines(lines, formats.get("krc"), KRC_WORD_TIME);
        }
        lines.sort(Comparator.comparingLong(row -> ((Number) row.get("t")).longValue()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instrumental", doc.instrumental());
        out.put("formats", formats);
        out.put("lines", lines);
        return out;
    }

    private static void appendWordTimedLines(List<Map<String, Object>> lines, String content, Pattern wordTime) {
        for (String rawLine : content.split("\\R")) {
            Matcher line = WORD_TIMED_LINE.matcher(rawLine.strip());
            if (!line.matches()) continue;
            String text = wordTime.matcher(line.group(2)).replaceAll("").trim();
            if (!text.isEmpty()) {
                lines.add(Map.of("t", Long.parseLong(line.group(1)), "text", text));
            }
        }
    }

    private Mono<ServerResponse> card(ServerRequest req) {
        return withPublicRateLimit(req, "card", () -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            String encodedRef = ResourceRefCodec.encode(ref);
            return renderCardJson(ref, encodedRef, req);
        });
    }

    /** 供历史卡片兼容路由 {@code /music/card/{type}/{id}} 复用统一公开限流。 */
    public Mono<ServerResponse> renderLegacyCard(ResourceRef ref, String encodedRef, ServerRequest req) {
        return withPublicRateLimit(req, "card", () -> renderCardJson(ref, encodedRef, req));
    }

    public Mono<ServerResponse> renderCardJson(ResourceRef ref, String encodedRef, ServerRequest req) {
        boolean legacy = legacyCardRequest(req);
        boolean bindingAware = !legacy && (ref.kind() == ResourceKind.CLOUD_TRACK || ref.serverId() != null
            || req.queryParam("expectedBindingId").isPresent());
        Mono<MusicAccessService.AuthorizedContext> context = bindingAware ? resolveResource(req, ref)
            : guard.resolveCaller(req).doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> access.resolvePlaybackOrRead(ref.provider(), ref.serverId(), caller, false, true, ref));
        return context.flatMap(auth -> {
                var cap = auth.provider().capability(MusicProvider.CatalogCapability.class)
                    .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no catalog"));
                String pagePath = buildSharePath(ref, encodedRef);
                String scope = accessScopeHeader(auth);
                return settings.network().flatMap(net -> switch (ref.kind()) {
                    case TRACK, CLOUD_TRACK -> trackPersonalRebindRejection(auth, cardTrack(auth, cap, ref))
                        .flatMap(t -> {
                            String cover = access.resolveCoverUrl(auth, t.coverUrl(), t.coverProxyRef());
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("ref", encodedRef);
                            out.put("provider", ref.provider());
                            out.put("type", "song");
                            out.put("id", ref.itemId());
                            out.put("title", t.title());
                            out.put("artists", t.artists().stream().map(a -> a.name()).toList());
                            out.put("coverUrl", cover);
                            out.put("durationMs", t.durationMs());
                            if (legacy) {
                                out.put("sub", legacySub(t.artists(), t.album() == null ? null : t.album().title()));
                                out.put("cover", cover);
                                out.put("tracks", List.of(legacyTrack(auth, t)));
                                out.put("path", legacySharePath("song", ref.itemId()));
                            } else {
                                out.put("path", pagePath);
                            }
                            return HttpSupport.okJsonWithScope(out, auth.cacheControl(net.siteContentCacheSeconds()), scope);
                        });
                    case ALBUM -> trackPersonalRebindRejection(auth, cap.getAlbum(auth.callerContext(), ref.itemId()))
                        .flatMap(al -> {
                            String cover = access.resolveCoverUrl(auth, al.summary().coverUrl(), al.summary().coverProxyRef());
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("ref", encodedRef);
                            out.put("provider", ref.provider());
                            out.put("type", "album");
                            out.put("id", ref.itemId());
                            out.put("title", al.summary().title());
                            out.put("coverUrl", cover);
                            out.put("trackCount", al.tracks().size());
                            if (legacy) {
                                out.put("sub", legacySub(al.artists(), publishDate(al.summary().publishTimeMs())));
                                out.put("cover", cover);
                                out.put("total", al.tracks().size());
                                out.put("tracks", legacyTracks(auth, al.tracks()));
                                out.put("path", legacySharePath("album", ref.itemId()));
                            } else {
                                out.put("path", pagePath);
                            }
                            return HttpSupport.okJsonWithScope(out, auth.cacheControl(net.siteContentCacheSeconds()), scope);
                        });
                    case PLAYLIST -> trackPersonalRebindRejection(auth, access.readPlaylist(auth, ref, cap, 0, legacy ? LEGACY_CARD_TRACK_LIMIT : 20))
                        .flatMap(pl -> {
                            String cover = access.resolveCoverUrl(auth, pl.summary().coverUrl(), pl.summary().coverProxyRef());
                            Map<String, Object> out = new LinkedHashMap<>();
                            out.put("ref", encodedRef);
                            out.put("provider", ref.provider());
                            out.put("type", "playlist");
                            out.put("id", ref.itemId());
                            out.put("title", pl.summary().title());
                            out.put("coverUrl", cover);
                            out.put("trackCount", pl.total());
                            if (legacy) {
                                out.put("sub", legacySub(pl.summary().creatorName(), pl.total() + " 首"));
                                out.put("cover", cover);
                                out.put("total", pl.total());
                                out.put("tracks", legacyTracks(auth, pl.tracks()));
                                out.put("path", legacySharePath("playlist", ref.itemId()));
                            } else {
                                out.put("tracks", pl.tracks().stream().map(t -> Map.of(
                                    "ref", ResourceRefCodec.encode(t.ref()),
                                    "id", t.ref().itemId(),
                                    "title", t.title(),
                                    "durationMs", t.durationMs())).toList());
                                out.put("path", pagePath);
                            }
                            return HttpSupport.okJsonWithScope(out, auth.cacheControl(net.siteContentCacheSeconds()), scope);
                        });
                    default -> Mono.error(new MusicException(MusicErrorCode.INVALID_REF, "Unsupported card kind"));
                });
            });
    }

    private Mono<MusicModels.Track> cardTrack(
        MusicAccessService.AuthorizedContext auth, CatalogCapability catalog, ResourceRef ref
    ) {
        Mono<MusicModels.Track> track = ref.kind() == ResourceKind.CLOUD_TRACK
            ? auth.operation(Operation.CLOUD_TRACK_DETAIL, CatalogCapability.class)
                .getCloudTrack(auth.callerContext(), ref.itemId())
            : catalog.getTracks(auth.callerContext(), List.of(ref.itemId())).flatMapIterable(Function.identity()).next();
        return track.switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Track not found")));
    }

    /**
     * 旧版 {@code /music/card/{song|playlist|album}/{id}}（见 {@code LegacyNcmCardAdapter}）需要同时返回
     * v0.1.1 的 JSON 字段，站外已发布的卡片渲染器才不会失效；站内 {@code card.js} 两个入口都读新字段，
     * 因此旧路径采用“新字段 + 旧字段双写”，新路径 {@code /music/v1/cards/{ref}} 维持单一多源契约。
     */
    private static boolean legacyCardRequest(ServerRequest req) {
        return req.path().startsWith("/music/card/");
    }

    /** v0.1.1 的 {@code sub}：歌手 · 专辑 / 歌手 · 发行日期 / 创建者 · N 首；空片段跳过。 */
    private static String legacySub(List<MusicModels.ArtistSummary> artists, String extra) {
        List<String> parts = new ArrayList<>();
        if (artists != null) {
            artists.stream().map(MusicModels.ArtistSummary::name).filter(Objects::nonNull)
                .filter(name -> !name.isBlank()).forEach(parts::add);
        }
        if (extra != null && !extra.isBlank()) parts.add(extra);
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    private static String legacySub(String creator, String extra) {
        List<String> parts = new ArrayList<>();
        if (creator != null && !creator.isBlank()) parts.add(creator);
        if (extra != null && !extra.isBlank()) parts.add(extra);
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    private List<Map<String, Object>> legacyTracks(
        MusicAccessService.AuthorizedContext auth, List<MusicModels.Track> tracks) {
        return tracks.stream().limit(LEGACY_CARD_TRACK_LIMIT).map(track -> legacyTrack(auth, track)).toList();
    }

    /** v0.1.1 的单曲卡片行：{@code id/src/title/artist/cover/availability}，并额外双写新字段 ref/durationMs。 */
    private Map<String, Object> legacyTrack(MusicAccessService.AuthorizedContext auth, MusicModels.Track track) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ref", ResourceRefCodec.encode(track.ref()));
        row.put("id", track.ref().itemId());
        if (track.ref().itemId().matches("[0-9]{1,20}")) {
            row.put("src", "/music/play/" + track.ref().itemId() + "?level=standard");
        }
        row.put("title", track.title() == null ? "" : track.title());
        row.put("artist", String.join(" / ", track.artists().stream().map(MusicModels.ArtistSummary::name)
            .filter(Objects::nonNull).toList()));
        row.put("cover", access.resolveCoverUrl(auth, track.coverUrl(), track.coverProxyRef()));
        row.put("availability", legacyAvailability(track));
        row.put("durationMs", track.durationMs());
        return row;
    }

    /** v0.1.1 的 availability 取值：full / trial / unavailable；未知或可播放情况不明时省略。 */
    private static String legacyAvailability(MusicModels.Track track) {
        MusicModels.AvailabilityHint hint = track.availabilityHint();
        if (hint == null) return null;
        return switch (hint) {
            case FREE_FULL -> "full";
            case TRIAL_ONLY, VIP_OR_PAID -> "trial";
            case UNAVAILABLE, TAKEN_DOWN -> "unavailable";
            case UNKNOWN -> null;
        };
    }

    private static String legacySharePath(String type, String id) {
        return "/music/" + type + "/" + id;
    }

    private static String publishDate(Long publishTimeMs) {
        return publishTimeMs == null ? null
            : Instant.ofEpochMilli(publishTimeMs).atZone(ZoneOffset.UTC).toLocalDate().toString();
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
            guard.resolveCaller(req).onErrorReturn(RequestGuard.ResolvedCaller.anonymous()),
            settings.siteDarkLogo()
        ).flatMap(tuple -> {
            var cfg = tuple.getT1();
            var playerCfg = tuple.getT2();
            var aiCfg = tuple.getT3();
            var caller = tuple.getT4();
            String siteDarkLogo = tuple.getT5();
            if (!cfg.pageEnabled()) {
                return ServerResponse.status(404).contentType(MediaType.TEXT_PLAIN).bodyValue("Music page disabled");
            }
            boolean isAdmin = caller.authenticated()
                && AudiencePolicy.isEffectiveSuperAdmin(caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
            String darkIcon = resolveDarkIcon(cfg, siteDarkLogo);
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
                if (darkIcon != null && !darkIcon.isBlank()) {
                    runtimeCfg.put("darkIcon", darkIcon);
                }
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
            if (cachedFoliaIndexHtml != null) {
                html = renderFoliaShellHtml(cachedFoliaIndexHtml, cfg, darkIcon, configJson);
            } else {
                String safeTitle = escapeHtml(cfg.pageTitle());
                html = "<!doctype html><html><head><meta charset=\"utf-8\">"
                    + buildHeadTags(cfg, darkIcon)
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

    static @Nullable String resolveDarkIcon(MusicSettings.Frontstage cfg, @Nullable String siteDarkLogo) {
        if (siteDarkLogo == null || siteDarkLogo.isBlank()) {
            return null;
        }
        return siteDarkLogo.equals(cfg.pageIcon()) ? null : siteDarkLogo;
    }

    static String renderFoliaShellHtml(String raw, MusicSettings.Frontstage cfg, String configJson) {
        return renderFoliaShellHtml(raw, cfg, null, configJson);
    }

    static String renderFoliaShellHtml(String raw, MusicSettings.Frontstage cfg, @Nullable String darkIcon, String configJson) {
        String safeTitle = escapeHtml(cfg.pageTitle());
        String headTags = buildHeadTags(cfg, darkIcon);
        String stripped = ICON_LINK_PATTERN.matcher(raw).replaceAll("");
        if (!cfg.pageSubtitle().isBlank()) {
            stripped = META_DESCRIPTION_PATTERN.matcher(stripped).replaceAll("");
        }
        if (stripped.contains("<title>Folia</title>")) {
            stripped = stripped.replace("<title>Folia</title>", "<title>" + safeTitle + "</title>")
                .replace("<!-- __MUSIC_FOLIA_HEAD__ -->", headTags);
        } else {
            stripped = stripped.replace("<!-- __MUSIC_FOLIA_HEAD__ -->", "<title>" + safeTitle + "</title>" + headTags);
        }
        return stripped.replace("__MUSIC_FOLIA_CONFIG__", configJson);
    }

    private static String buildHeadTags(MusicSettings.Frontstage cfg, @Nullable String darkIcon) {
        String safeIcon = escapeHtml(cfg.pageIcon());
        String iconTypeAttr = cfg.pageIcon().toLowerCase(Locale.ROOT).endsWith(".svg")
            ? " type=\"image/svg+xml\""
            : "";
        String darkLink = "";
        if (darkIcon != null && !darkIcon.isBlank()) {
            String safeDarkIcon = escapeHtml(darkIcon);
            String darkTypeAttr = darkIcon.toLowerCase(Locale.ROOT).endsWith(".svg")
                ? " type=\"image/svg+xml\""
                : "";
            darkLink = "<link rel=\"icon\" media=\"(prefers-color-scheme: dark)\"" + darkTypeAttr + " href=\"" + safeDarkIcon + "\" />";
        }
        String metaDesc = cfg.pageSubtitle().isBlank()
            ? ""
            : "<meta name=\"description\" content=\"" + escapeHtml(cfg.pageSubtitle()) + "\" />";
        return "<link rel=\"icon\"" + iconTypeAttr + " href=\"" + safeIcon + "\" />"
            + darkLink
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
            return SearchScope.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid search scope: " + raw);
        }
    }

    private static Operation searchOperation(SearchScope scope) {
        return switch (scope) {
            case TRACK -> Operation.SEARCH_TRACKS;
            case ALBUM -> Operation.SEARCH_ALBUMS;
            case ARTIST -> Operation.SEARCH_ARTISTS;
            case PLAYLIST -> Operation.SEARCH_PLAYLISTS;
        };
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
