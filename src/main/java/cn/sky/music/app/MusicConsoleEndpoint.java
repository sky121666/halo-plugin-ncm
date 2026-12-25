package cn.sky.music.app;

import static cn.sky.music.app.OpenApiSupport.jsonBody;
import static cn.sky.music.app.OpenApiSupport.okJson;
import static cn.sky.music.app.OpenApiSupport.pathParam;
import static cn.sky.music.app.OpenApiSupport.queryParam;
import static cn.sky.music.app.OpenApiSupport.writeHeader;

import cn.sky.music.app.dto.MusicApiDtos;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.featured.PreflightJobService;
import cn.sky.music.core.http.SafeHttpClientImpl;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.AccountPoolService.PolicyUpdate;
import cn.sky.music.core.pool.ProviderAccountPool.Binding;
import cn.sky.music.core.pool.ProviderAccountPool.BindingStatus;
import cn.sky.music.core.pool.ProviderAccountPool.LibraryWriteMode;
import cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SafeNetworkGuard;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.AuthCapability;
import cn.sky.music.spi.MusicProvider.LibraryReadCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * {@code /apis/console.api.music.5ee.net/v1alpha1/**} 控制台音源策略、名额、NAS、Showcase、账号审计、
 * 黑名单与精选歌单/预检管理接口（全表 4 段无重叠，通过 Halo 2.28 JVM RBAC 核验）。
 */
@Component
public class MusicConsoleEndpoint implements CustomEndpoint {

    private static final String TAG = "console.api.music.5ee.net/v1alpha1/MusicConsole";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final V1SecretStore secretStore;
    private final ReactiveExtensionClient client;
    private final MusicAccessService access;
    private final PreflightJobService preflight;
    private final RequestGuard guard;
    private final MusicProvider.MusicClock clock;
    private final SafeHttpClientImpl safeHttpClient;
    private final MusicSettings settings;
    private final @Nullable MediaTrafficService traffic;
    private final @Nullable BindingNotificationService notifications;
    private final @Nullable RateLimiter limiter;

    public MusicConsoleEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        PreflightJobService preflight,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        org.springframework.beans.factory.ObjectProvider<SafeHttpClientImpl> safeHttpClientProvider
    ) {
        this(registry, poolService, secretStore, client, access, preflight, guard, clock,
            safeHttpClientProvider == null ? null : safeHttpClientProvider.getIfAvailable(),
            new MusicSettings(null));
    }

    public MusicConsoleEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        PreflightJobService preflight,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        org.springframework.beans.factory.ObjectProvider<SafeHttpClientImpl> safeHttpClientProvider,
        org.springframework.beans.factory.ObjectProvider<MusicSettings> settingsProvider
    ) {
        this(registry, poolService, secretStore, client, access, preflight, guard, clock,
            safeHttpClientProvider == null ? null : safeHttpClientProvider.getIfAvailable(),
            settingsProvider == null ? null : settingsProvider.getIfAvailable());
    }

    public MusicConsoleEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        PreflightJobService preflight,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        SafeHttpClientImpl safeHttpClient,
        MusicSettings settings
    ) {
        this(registry, poolService, secretStore, client, access, preflight, guard, clock,
            safeHttpClient, settings, null);
    }

    public MusicConsoleEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        PreflightJobService preflight,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        @Nullable SafeHttpClientImpl safeHttpClient,
        @Nullable MusicSettings settings,
        MediaTrafficService traffic
    ) {
        this(registry, poolService, secretStore, client, access, preflight, guard, clock,
            safeHttpClient, settings, traffic, (BindingNotificationService) null, null);
    }

    @Autowired
    public MusicConsoleEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        PreflightJobService preflight,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        @Nullable SafeHttpClientImpl safeHttpClient,
        @Nullable MusicSettings settings,
        MediaTrafficService traffic,
        org.springframework.beans.factory.ObjectProvider<BindingNotificationService> notificationServiceProvider,
        org.springframework.beans.factory.ObjectProvider<RateLimiter> limiterProvider
    ) {
        this(registry, poolService, secretStore, client, access, preflight, guard, clock,
            safeHttpClient, settings, traffic,
            notificationServiceProvider == null ? null : notificationServiceProvider.getIfAvailable(),
            limiterProvider == null ? null : limiterProvider.getIfAvailable());
    }

    MusicConsoleEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        PreflightJobService preflight,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        @Nullable SafeHttpClientImpl safeHttpClient,
        @Nullable MusicSettings settings,
        @Nullable MediaTrafficService traffic,
        @Nullable BindingNotificationService notifications,
        @Nullable RateLimiter limiter
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.secretStore = secretStore;
        this.client = client;
        this.access = access;
        this.preflight = preflight;
        this.guard = guard;
        this.clock = clock;
        this.safeHttpClient = safeHttpClient;
        this.settings = settings == null ? new MusicSettings(null) : settings;
        this.traffic = traffic;
        this.notifications = notifications;
        this.limiter = limiter;
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("console.api.music.5ee.net/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("/providers/{p}/policy", this::getPolicy, b -> okJson(
                pathParam(b.operationId("GetConsoleProviderPolicy").tag(TAG).description("读取音源开关与受众策略"), "p", "音源 ID"),
                MusicApiDtos.ProviderPolicyView.class))
            .PUT("/providers/{p}/policy", this::putPolicy, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("UpdateConsoleProviderPolicy").tag(TAG).description("更新音源开关与受众策略（乐观锁）"), "p", "音源 ID")),
                    MusicApiDtos.ProviderPolicyUpdateRequest.class, true),
                MusicApiDtos.ProviderPolicyUpdateResponse.class))
            .GET("/providers/{p}/quota", this::getQuota, b -> okJson(
                pathParam(b.operationId("GetConsoleProviderQuota").tag(TAG).description("读取账号池名额与待删队列预算"), "p", "音源 ID"),
                MusicApiDtos.ProviderQuotaView.class))
            .PUT("/providers/{p}/quota", this::putQuota, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("UpdateConsoleProviderQuota").tag(TAG).description("更新账号池有效名额上限（乐观锁）"), "p", "音源 ID")),
                    MusicApiDtos.ProviderQuotaUpdateRequest.class, true),
                MusicApiDtos.ProviderQuotaView.class))
            .GET("/providers/{p}/servers/list", this::listServers, b -> okJson(
                pathParam(b.operationId("ListConsoleNasServers").tag(TAG).description("列出托管 NAS 服务器"), "p", "音源 ID"),
                MusicApiDtos.NasServerListResponse.class))
            .POST("/providers/{p}/servers/create", this::createServer, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("CreateConsoleNasServer").tag(TAG).description("注册新的托管 NAS 服务器（baseUrl 不可变）"), "p", "音源 ID")),
                    MusicApiDtos.NasServerCreateRequest.class, true),
                MusicApiDtos.NasServerView.class))
            .PUT("/providers/{p}/servers/{serverId}", this::updateServer, b -> okJson(
                jsonBody(writeHeader(pathParam(pathParam(b.operationId("UpdateConsoleNasServer").tag(TAG).description("更新托管 NAS 非身份属性"), "p", "音源 ID"), "serverId", "服务器 UUID")),
                    MusicApiDtos.NasServerUpdateRequest.class, true),
                MusicApiDtos.NasServerView.class))
            .DELETE("/providers/{p}/servers/{serverId}", this::retireServer, b -> okJson(
                writeHeader(pathParam(pathParam(b.operationId("RetireConsoleNasServer").tag(TAG).description("永久退役托管 NAS 服务器并分批撤销关联绑定"), "p", "音源 ID"), "serverId", "服务器 UUID")),
                MusicApiDtos.NasServerRetireResponse.class))
            .GET("/providers/{p}/showcase", this::getShowcase, b -> okJson(
                pathParam(b.operationId("GetConsoleShowcase").tag(TAG).description("列出独立只读 Showcase 展柜账号"), "p", "音源 ID"),
                MusicApiDtos.ShowcaseListResponse.class))
            .PUT("/providers/{p}/showcase", this::putShowcase, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("UpdateConsoleShowcase").tag(TAG).description("配置并启用独立只读 Showcase 账号"), "p", "音源 ID")),
                    MusicApiDtos.ShowcaseSaveRequest.class, true),
                MusicApiDtos.ShowcaseView.class))
            .DELETE("/providers/{p}/showcase", this::deleteShowcase, b -> okJson(
                queryParam(writeHeader(pathParam(b.operationId("DeleteConsoleShowcase").tag(TAG).description("停用 Showcase 并使已签发媒体票据立即失效"), "p", "音源 ID")),
                    "serverId", true, "服务器 UUID"),
                MusicApiDtos.ShowcaseDisableResponse.class))
            .GET("/providers/{p}/accounts", this::listAccounts, b -> okJson(
                pathParam(b.operationId("ListConsoleProviderAccounts").tag(TAG).description("列出已绑定账号与进行中占位（脱敏审计）"), "p", "音源 ID"),
                MusicApiDtos.AccountsAuditResponse.class))
            .DELETE("/providers/{p}/accounts/{bindingId}", this::forceRevoke, b -> okJson(
                queryParam(queryParam(writeHeader(pathParam(pathParam(b.operationId("RevokeConsoleBinding").tag(TAG).description("管理员强制解绑（可选拉黑）"), "p", "音源 ID"), "bindingId", "绑定 ID")),
                    "deny", false, "是否同时拉黑（1/true）"), "reason", false, "拉黑原因"),
                MusicApiDtos.RevokeBindingResponse.class))
            .POST("/providers/{p}/accounts/cancel-reservation", this::cancelReservation, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("CancelConsoleReservation").tag(TAG).description("管理员取消指定绑号占位与本地扫码会话"), "p", "音源 ID")),
                    MusicApiDtos.AdminCancelReservationRequest.class, true),
                MusicApiDtos.CancelResultResponse.class))
            .POST("/providers/{p}/accounts/verify", this::verifyAccount, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("VerifyConsoleBinding").tag(TAG).description("管理员按需单条验活账号绑定（不暴露明文凭据）"), "p", "音源 ID")),
                    MusicApiDtos.AdminVerifyBindingRequest.class, true),
                MusicApiDtos.AdminVerifyBindingResponse.class))
            .POST("/notifications/test", this::sendTestNotification, b -> okJson(
                writeHeader(b.operationId("SendConsoleTestNotification").tag(TAG).description("向当前管理员发送一条测试失效通知")),
                MusicApiDtos.AdminTestNotificationResponse.class))
            .GET("/providers/{p}/denylist/list", this::listDenylist, b -> okJson(
                pathParam(b.operationId("ListConsoleDenylist").tag(TAG).description("列出音源绑定黑名单"), "p", "音源 ID"),
                MusicApiDtos.DenylistResponse.class))
            .POST("/providers/{p}/denylist/remove", this::removeDenylist, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("RemoveConsoleDenylist").tag(TAG).description("移出音源绑定黑名单"), "p", "音源 ID")),
                    MusicApiDtos.RemoveDenylistRequest.class, true),
                MusicApiDtos.RemoveDenylistResponse.class))
            .GET("/featured-playlists", this::listFeatured, b -> okJson(
                b.operationId("ListConsoleFeaturedPlaylists").tag(TAG).description("列出站长精选歌单"),
                MusicApiDtos.FeaturedPlaylistListResponse.class))
            .POST("/featured-playlists", this::createFeatured, b -> okJson(
                jsonBody(writeHeader(b.operationId("CreateConsoleFeaturedPlaylist").tag(TAG).description("新增站长精选歌单")),
                    MusicApiDtos.FeaturedPlaylistCreateRequest.class, true),
                MusicApiDtos.FeaturedPlaylistView.class))
            .PUT("/featured-playlists/{id}", this::updateFeatured, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("UpdateConsoleFeaturedPlaylist").tag(TAG).description("更新站长精选歌单"), "id", "精选歌单 ID")),
                    MusicApiDtos.FeaturedPlaylistUpdateRequest.class, true),
                MusicApiDtos.FeaturedPlaylistView.class))
            .POST("/featured-playlists/{id}/refresh-metadata", this::refreshFeaturedMetadata, b -> okJson(
                writeHeader(pathParam(b.operationId("RefreshConsoleFeaturedMetadata").tag(TAG).description("从音源重新同步精选歌单标题、封面、作者与曲目数"), "id", "精选歌单 ID")),
                MusicApiDtos.FeaturedPlaylistView.class))
            .DELETE("/featured-playlists/{id}", this::deleteFeatured, b -> okJson(
                writeHeader(pathParam(b.operationId("DeleteConsoleFeaturedPlaylist").tag(TAG).description("删除站长精选歌单"), "id", "精选歌单 ID")),
                MusicApiDtos.FeaturedDeleteResponse.class))
            .POST("/featured-playlists/-/reorder", this::reorderFeatured, b -> okJson(
                jsonBody(writeHeader(b.operationId("ReorderConsoleFeaturedPlaylists").tag(TAG).description("重排精选歌单顺序")),
                    MusicApiDtos.FeaturedReorderRequest.class, true),
                MusicApiDtos.FeaturedReorderResponse.class))
            .POST("/featured-playlists/{id}/preflight", this::startPreflight, b -> okJson(
                writeHeader(pathParam(b.operationId("StartConsoleFeaturedPreflight").tag(TAG).description("启动或续跑纯游客可播率后台预检任务"), "id", "精选歌单 ID")),
                MusicApiDtos.PreflightJobView.class))
            .GET("/preflight-jobs", this::listPreflight, b -> okJson(
                b.operationId("ListConsolePreflightJobs").tag(TAG).description("列出各精选歌单最近一次（含运行中）的预检任务"),
                MusicApiDtos.PreflightJobListResponse.class))
            .GET("/preflight-jobs/{jobId}", this::getPreflight, b -> okJson(
                pathParam(b.operationId("GetConsolePreflightJob").tag(TAG).description("查询预检任务进度"), "jobId", "预检任务 ID"),
                MusicApiDtos.PreflightJobView.class))
            .DELETE("/preflight-jobs/{jobId}", this::cancelPreflight, b -> okJson(
                writeHeader(pathParam(b.operationId("CancelConsolePreflightJob").tag(TAG).description("取消预检任务"), "jobId", "预检任务 ID")),
                MusicApiDtos.CancelResultResponse.class))
            .GET("/library-sync/status", this::librarySyncStatus, b -> okJson(
                b.operationId("GetConsoleLibrarySyncStatus").tag(TAG).description("读取个人资料库云端存储配置与全站用量汇总（只读）"),
                MusicApiDtos.LibrarySyncConsoleStatusResponse.class))
            .GET("/traffic/summary", this::trafficSummary, b -> okJson(
                b.operationId("GetConsoleTrafficSummary").tag(TAG).description("读取按音源和媒体类型汇总的转发流量"),
                MusicApiDtos.TrafficSummary.class))
            .build();
    }

    private Mono<ServerResponse> getPolicy(ServerRequest req) {
        String p = req.pathVariable("p");
        MusicProvider provider = registry.require(p);
        return guard.requireAuthenticated(req)
            .then(poolService.getOrCreatePool(p))
            .flatMap(pool -> {
                var s = pool.getSpec();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("provider", p);
                out.put("enabled", s.isEnabled());
                out.put("publicReadMode", s.getPublicReadMode().name());
                out.put("publicReadRoles", s.getPublicReadRoles());
                out.put("bindMode", s.getBindMode().name());
                out.put("bindRoles", s.getBindRoles());
                out.put("libraryWriteMode", s.getLibraryWriteMode().name());
                if (MusicProvider.Operation.CLOUD_PLAYBACK.supportedBy(provider)) {
                    out.put("cloudPlaybackEnabled", s.isCloudPlaybackEnabled());
                }
                out.put("policyVersion", s.getPolicyVersion());
                out.put("poolVersion", pool.getMetadata().getVersion());
                return HttpSupport.okJson(out, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
            })
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putPolicy(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            MusicProvider provider = registry.require(p);
            return guard.requireAuthenticated(req)
                .then(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(body -> {
                    if (body.containsKey("effectiveMaxBindings") || body.containsKey("maxBindings")) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "Update quota via PUT /providers/{p}/quota with expectedPoolVersion"));
                    }
                    boolean enabled = !Boolean.FALSE.equals(body.get("enabled"));
                    boolean accountOnly = provider.descriptor().accessModel() == MusicProvider.AccessModel.ACCOUNT_ONLY;
                    var pubMode = parseMode(body.get("publicReadMode"),
                        accountOnly ? AudiencePolicy.Mode.DISABLED : AudiencePolicy.Mode.ALL);
                    if (accountOnly && pubMode != AudiencePolicy.Mode.DISABLED) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "ACCOUNT_ONLY providers do not support publicReadMode other than DISABLED"));
                    }
                    var bindMode = parseMode(body.get("bindMode"), AudiencePolicy.Mode.ADMIN_ONLY);
                    if (bindMode == AudiencePolicy.Mode.ALL) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "bindMode cannot be ALL; anonymous guests cannot bind personal accounts"));
                    }
                    var writeMode = parseWriteMode(body.get("libraryWriteMode"), LibraryWriteMode.INHERIT_BIND);
                    Object version = body.get("expectedPoolVersion");
                    Long expectedVer = version instanceof Number n ? n.longValue() : null;
                    Boolean cloudPlayback = null;
                    if (body.containsKey("cloudPlaybackEnabled")) {
                        if (!MusicProvider.Operation.CLOUD_PLAYBACK.supportedBy(provider)
                            || !(body.get("cloudPlaybackEnabled") instanceof Boolean value)
                            || !(version instanceof Integer || version instanceof Long)) {
                            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                                "Cloud playback requires a supported provider, a boolean and an integer expectedPoolVersion");
                        }
                        // 单独切换云盘时不以默认值覆盖已有受众、角色和写入策略。
                        if (body.keySet().equals(Set.of("cloudPlaybackEnabled", "expectedPoolVersion"))) {
                            return poolService.updateCloudPlayback(p, value, expectedVer);
                        }
                        // A mixed update replaces the whole policy. Never fill missing fields with legacy defaults.
                        if (!(body.get("enabled") instanceof Boolean)
                            || !(body.get("publicReadMode") instanceof String)
                            || !(body.get("publicReadRoles") instanceof List<?>)
                            || !(body.get("bindMode") instanceof String)
                            || !(body.get("bindRoles") instanceof List<?>)
                            || !(body.get("libraryWriteMode") instanceof String)) {
                            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                                "Send cloudPlaybackEnabled with expectedPoolVersion alone or with a complete policy");
                        }
                        cloudPlayback = value;
                    }
                    return poolService.updatePolicy(p, new PolicyUpdate(
                        enabled, pubMode, toStringSet(body.get("publicReadRoles")),
                        bindMode, toStringSet(body.get("bindRoles")), writeMode, cloudPlayback, expectedVer));
                })
                .flatMap(pool -> HttpSupport.okJson(Map.of(
                    "provider", p,
                    "policyVersion", pool.getSpec().getPolicyVersion(),
                    "poolVersion", pool.getMetadata().getVersion(),
                    "enabled", pool.getSpec().isEnabled(),
                    "bindMode", pool.getSpec().getBindMode().name()),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getQuota(ServerRequest req) {
        String p = req.pathVariable("p");
        registry.require(p);
        return guard.requireAuthenticated(req)
            .then(poolService.readQuota(p))
            .flatMap(q -> HttpSupport.okJson(q, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putQuota(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            registry.require(p);
            return guard.requireAuthenticated(req)
                .then(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(body -> {
                    if (!(body.get("effectiveMaxBindings") instanceof Number maxNum)
                        || !(body.get("expectedPoolVersion") instanceof Number verNum)) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "effectiveMaxBindings and expectedPoolVersion are required"));
                    }
                    return poolService.updateQuota(p, maxNum.intValue(), verNum.longValue());
                })
                .flatMap(q -> HttpSupport.okJson(q, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> listServers(ServerRequest req) {
        String p = req.pathVariable("p");
        registry.require(p);
        return guard.requireAuthenticated(req)
            .thenMany(client.listAll(ServerDefinition.class, ListOptions.builder().build(), Sort.unsorted()))
            .filter(d -> d.getSpec() != null && p.equals(d.getSpec().getProviderId()))
            .map(ServerDefinition::getSpec)
            .collectList()
            .flatMap(list -> HttpSupport.okJson(Map.of("items", list), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> createServer(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            MusicProvider provider = registry.require(p);
            if (provider.descriptor().serverModel() != MusicProvider.ServerModel.ADMIN_MANAGED_SERVER) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Provider uses fixed upstream"));
            }
            return guard.requireAuthenticated(req)
                .then(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(body -> {
                    String rawUrl = String.valueOf(body.getOrDefault("baseUrl", "")).trim();
                    String fnId = body.get("fnId") == null ? "" : String.valueOf(body.get("fnId")).trim();
                    Mono<String> resolvedUrlMono;
                    if (rawUrl.isEmpty() && !fnId.isEmpty() && !provider.descriptor().allowedRelaySuffixes().isEmpty()) {
                        resolvedUrlMono = discoverFnRelayEndpoint(fnId);
                    } else {
                        resolvedUrlMono = Mono.just(rawUrl);
                    }
                    return resolvedUrlMono.flatMap(resolvedUrl -> {
                        java.net.URI baseUri = SafeNetworkGuard.validateBaseUri(resolvedUrl);
                        List<String> cidrs = toStringList(body.get("allowedLanCidrs"));
                        List<SafeNetworkGuard.Cidr> parsedCidrs = cidrs.stream()
                            .map(SafeNetworkGuard.Cidr::parse)
                            .toList();
                        boolean allowLan = Boolean.TRUE.equals(body.get("allowLan"));
                        if (allowLan && cidrs.isEmpty()) {
                            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                                "allowLan requires explicit allowedLanCidrs"));
                        }
                        Set<String> pins = new LinkedHashSet<>(toStringSet(body.get("spkiSha256Pins")));
                        SafeNetworkGuard.assertHostLiteralAllowed(
                            baseUri,
                            new SafeNetworkGuard.ServerTrustPolicy(baseUri, allowLan, parsedCidrs, pins));
                        String serverId = UUID.randomUUID().toString();
                        ServerDefinition.Spec spec = new ServerDefinition.Spec();
                        spec.setDisplayName(String.valueOf(body.getOrDefault("displayName", resolvedUrl)).trim());
                        spec.setBaseUrl(resolvedUrl);
                        spec.setAllowLan(allowLan);
                        spec.setAllowedLanCidrs(cidrs);
                        spec.setSpkiSha256Pins(pins);
                        if (body.get("maxConcurrentStreams") instanceof Number n) {
                            spec.setMaxConcurrentStreams(Math.max(1, Math.min(n.intValue(), 64)));
                        }
                        spec.setCreatedAt(clock.now());
                        return poolService.registerServer(p, serverId)
                            .then(client.create(ServerDefinition.create(p, serverId, spec)))
                            .flatMap(saved -> HttpSupport.okJson(saved.getSpec(), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                    });
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    /** 允许更新展示名、并发速率、SPKI pin 与内网放行规则；严禁原地修改 baseUrl！ */
    private Mono<ServerResponse> updateServer(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            String serverId = req.pathVariable("serverId");
            registry.require(p);
            return guard.requireAuthenticated(req)
                .then(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(body -> client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
                    .filter(d -> d.getSpec() != null && p.equals(d.getSpec().getProviderId()) && !d.getSpec().isRetired())
                    .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Active server not found")))
                    .flatMap(def -> {
                        if (body.containsKey("baseUrl") && !def.getSpec().getBaseUrl().equals(String.valueOf(body.get("baseUrl")).trim())) {
                            return Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                                "baseUrl is immutable; retire this serverId and create a new server"));
                        }
                        if (body.containsKey("displayName")) {
                            def.getSpec().setDisplayName(String.valueOf(body.get("displayName")).trim());
                        }
                        if (body.containsKey("spkiSha256Pins")) {
                            def.getSpec().setSpkiSha256Pins(new LinkedHashSet<>(toStringSet(body.get("spkiSha256Pins"))));
                        }
                        if (body.get("maxConcurrentStreams") instanceof Number n) {
                            def.getSpec().setMaxConcurrentStreams(Math.max(1, Math.min(n.intValue(), 64)));
                        }
                        if (body.containsKey("allowLan") || body.containsKey("allowedLanCidrs")) {
                            boolean nextAllowLan = body.containsKey("allowLan")
                                ? Boolean.TRUE.equals(body.get("allowLan"))
                                : def.getSpec().isAllowLan();
                            List<String> existingCidrs = def.getSpec().getAllowedLanCidrs() == null
                                ? List.of()
                                : def.getSpec().getAllowedLanCidrs();
                            List<String> nextCidrs = body.containsKey("allowedLanCidrs")
                                ? toStringList(body.get("allowedLanCidrs"))
                                : existingCidrs;
                            if (body.containsKey("allowLan") && !nextAllowLan) {
                                nextCidrs = List.of();
                            }
                            if (nextAllowLan && nextCidrs.isEmpty()) {
                                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                                    "allowLan requires explicit allowedLanCidrs"));
                            }
                            List<SafeNetworkGuard.Cidr> parsedCidrs = nextCidrs.stream()
                                .map(SafeNetworkGuard.Cidr::parse)
                                .toList();
                            java.net.URI baseUri = SafeNetworkGuard.validateBaseUri(def.getSpec().getBaseUrl());
                            Set<String> pins = def.getSpec().getSpkiSha256Pins() == null
                                ? Set.of()
                                : def.getSpec().getSpkiSha256Pins();
                            SafeNetworkGuard.assertHostLiteralAllowed(
                                baseUri,
                                new SafeNetworkGuard.ServerTrustPolicy(baseUri, nextAllowLan, parsedCidrs, pins));
                            def.getSpec().setAllowLan(nextAllowLan);
                            def.getSpec().setAllowedLanCidrs(nextCidrs);
                        }
                        return client.update(def)
                            .doOnSuccess(ignored -> {
                                if (safeHttpClient != null) safeHttpClient.evictServer(serverId);
                            });
                    }))
                .flatMap(saved -> HttpSupport.okJson(saved.getSpec(), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> retireServer(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            String serverId = req.pathVariable("serverId");
            registry.require(p);
            return guard.requireAuthenticated(req)
                // 第一步：单次 Pool CAS 标记 RETIRED + authzEpoch++（瞬时阻断全量请求与在途续期）
                .then(poolService.retireServer(p, serverId))
                .doOnSuccess(ignored -> {
                    access.clearShowcasePublishedItems(serverId);
                    if (safeHttpClient != null) safeHttpClient.evictServer(serverId);
                })
                .then(client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
                    .flatMap(def -> {
                        def.getSpec().setRetired(true);
                        def.getSpec().setRetiredAt(clock.now());
                        return client.update(def)
                            .doOnSuccess(ignored -> {
                                if (safeHttpClient != null) safeHttpClient.evictServer(serverId);
                            });
                    }).then())
                // 第二步：持续分批撤销关联绑定/预留/Showcase（单次请求最多 20 批，剩余由后台维护定时器继续排空）
                .then(drainRetiredUpTo(p, serverId, 50, 20))
                .flatMap(drained -> HttpSupport.okJson(Map.of(
                    "retired", true, "serverId", serverId, "drainedBatch", drained),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    /** 无凭据探测 FN Connect 白名单中继候选域名，仅持久化经确认可达的 HTTPS 端点。 */
    private Mono<String> discoverFnRelayEndpoint(String fnId) {
        List<java.net.URI> candidates = SafeNetworkGuard.expandFnConnectCandidates(fnId);
        if (safeHttpClient == null) {
            return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE,
                "FN Connect endpoint discovery unavailable; please supply explicit HTTPS baseUrl"));
        }
        return Flux.fromIterable(candidates)
            .concatMap(uri -> safeHttpClient.execute(
                    new MusicProvider.SafeHttpClient.Request("HEAD", uri.toString(), Map.of(), null, null, false))
                .timeout(java.time.Duration.ofSeconds(5))
                .filter(resp -> resp.status() > 0 && resp.status() < 500)
                .map(resp -> uri.toString())
                .onErrorResume(err -> Mono.empty()))
            .next()
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE,
                "No reachable FN Connect relay endpoint discovered for fnId; please specify explicit HTTPS baseUrl")));
    }

    private Mono<Integer> drainRetiredUpTo(String providerId, String serverId, int batchSize, int maxRounds) {
        if (maxRounds <= 0) return Mono.just(0);
        return poolService.drainRetiredServerBatch(providerId, serverId, batchSize)
            .flatMap(n -> n < batchSize
                ? Mono.just(n)
                : drainRetiredUpTo(providerId, serverId, batchSize, maxRounds - 1).map(rest -> n + rest));
    }

    private Mono<ServerResponse> getShowcase(ServerRequest req) {
        String p = req.pathVariable("p");
        registry.require(p);
        return guard.requireAuthenticated(req)
            .then(poolService.getOrCreatePool(p))
            .flatMap(pool -> {
                List<Map<String, Object>> items = new ArrayList<>();
                pool.getSpec().getShowcaseBindings().forEach((srvId, sc) -> items.add(Map.of(
                    "serverId", srvId,
                    "showcaseId", sc.getShowcaseId() == null ? "" : sc.getShowcaseId(),
                    "upstreamSubject", sc.getUpstreamSubject() == null ? "" : sc.getUpstreamSubject(),
                    "active", sc.isActive(),
                    "showcaseEpoch", sc.getShowcaseEpoch())));
                return HttpSupport.okJson(Map.of("items", items), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
            })
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putShowcase(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            MusicProvider provider = registry.require(p);
            if (provider.descriptor().accessModel() != MusicProvider.AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Provider does not support Showcase"));
            }
            var auth = provider.capability(MusicProvider.AuthCapability.class)
                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider missing auth"));
            return guard.requireAuthenticated(req)
                .then(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(body -> {
                    String serverId = String.valueOf(body.getOrDefault("serverId", "")).trim();
                    String flowId = String.valueOf(body.getOrDefault("flowId", "password")).trim();
                    if (serverId.isEmpty()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "serverId is required"));
                    }
                    if (!Boolean.TRUE.equals(body.get("acknowledgeCopyrightAndBandwidth"))) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "Must explicitly acknowledge copyright & bandwidth risks (acknowledgeCopyrightAndBandwidth=true)"));
                    }
                    Map<String, String> creds = new LinkedHashMap<>();
                    if (body.get("credentials") instanceof Map<?, ?> m) {
                        m.forEach((k, v) -> {
                            if (k != null && v != null) creds.put(String.valueOf(k), String.valueOf(v));
                        });
                    }
                    String opId = UUID.randomUUID().toString();
                    return client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
                        .filter(d -> d.getSpec() != null && !d.getSpec().isRetired() && p.equals(d.getSpec().getProviderId()))
                        .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "Server not active")))
                        .flatMap(def -> auth.confirmAuth(flowId, serverId, def.getSpec().getBaseUrl(), creds, Map.of(), Map.of()))
                        .flatMap(confirmed -> poolService.prepareShowcaseSecret(p, serverId, opId)
                            .flatMap(secretName -> secretStore.createImmutable(new V1SecretStore.SecretMeta(
                                    secretName, p, "showcase", serverId, opId,
                                    clock.now().plusSeconds(300), true, "showcase-readonly"),
                                confirmed.credentialFields())
                                .flatMap(writeKeyId -> poolService.commitShowcase(
                                    p, serverId, opId, confirmed.accountId(), writeKeyId))))
                        .flatMap(sc -> HttpSupport.okJson(Map.of(
                            "serverId", serverId,
                            "active", sc.isActive(),
                            "upstreamSubject", sc.getUpstreamSubject(),
                            "showcaseEpoch", sc.getShowcaseEpoch()),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> deleteShowcase(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            String serverId = HttpSupport.singleQueryParam(req, "serverId");
            if (serverId == null || serverId.isBlank()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "serverId query param is required"));
            }
            registry.require(p);
            return guard.requireAuthenticated(req)
                .then(poolService.disableShowcase(p, serverId))
                .doOnSuccess(ignored -> {
                    access.clearShowcasePublishedItems(serverId);
                    if (safeHttpClient != null) safeHttpClient.evictServer(serverId);
                })
                .then(HttpSupport.okJson(Map.of("disabled", true, "serverId", serverId),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> listAccounts(ServerRequest req) {
        String p = req.pathVariable("p");
        MusicProvider provider = registry.require(p);
        return guard.requireAuthenticated(req)
            .flatMap(caller -> poolService.getOrCreatePool(p).flatMap(pool -> {
                var spec = pool.getSpec();
                List<Map<String, Object>> bindings = new ArrayList<>();
                spec.getBindings().forEach((ownerKey, b) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ownerKey", ownerKey);
                    m.put("bindingId", b.getBindingId());
                    m.put("accountId", b.getAccountId());
                    m.put("serverId", b.getServerId());
                    m.put("status", b.getStatus().name());
                    m.put("profile", access.withProxiedProfileAvatar(
                        provider, spec, caller.ownerKey(), caller.roles(), b.getProfile()));
                    m.put("authFlowId", b.getAuthFlowId());
                    m.put("boundAt", b.getBoundAt());
                    m.put("refreshedAt", b.getRefreshedAt());
                    m.put("verifiedAt", b.getVerifiedAt());
                    bindings.add(m);
                });
                List<Map<String, Object>> reservations = new ArrayList<>();
                Instant now = clock.now();
                spec.getReservations().forEach((ownerKey, r) -> {
                    if (r.activeAt(now)) reservations.add(Map.of(
                        "ownerKey", ownerKey,
                        "opId", r.getOpId(),
                        "kind", r.getKind().name(),
                        "flowId", r.getFlowId(),
                        "slotDeadline", r.expiresAt()));
                });
                return HttpSupport.okJson(Map.of(
                    "provider", p,
                    "poolVersion", pool.getMetadata().getVersion(),
                    "bindings", bindings,
                    "reservations", reservations),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
            }))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> forceRevoke(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            String bindingId = req.pathVariable("bindingId");
            boolean deny = "1".equals(HttpSupport.singleQueryParam(req, "deny"))
                || "true".equalsIgnoreCase(HttpSupport.singleQueryParam(req, "deny"));
            String reason = HttpSupport.singleQueryParam(req, "reason");
            registry.require(p);
            return guard.requireAuthenticated(req)
                .flatMap(admin -> poolService.forceRevokeBinding(p, bindingId, deny, admin.username(), reason))
                .flatMap(ok -> HttpSupport.okJson(Map.of("revoked", ok, "bindingId", bindingId, "denied", deny),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> cancelReservation(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            var auth = registry.require(p).capability(MusicProvider.AuthCapability.class).orElse(null);
            return guard.requireAuthenticated(req)
                .zipWith(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(t -> {
                    var admin = t.getT1();
                    guard.assertExpectedOwner(req, admin);
                    if (!(t.getT2().get("ownerKey") instanceof String ownerKey) || ownerKey.isBlank()
                        || !(t.getT2().get("opId") instanceof String opId) || opId.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "ownerKey and opId required"));
                    }
                    boolean deny = Boolean.TRUE.equals(t.getT2().get("deny"));
                    String reason = t.getT2().get("reason") == null ? null : String.valueOf(t.getT2().get("reason"));
                    return poolService.adminCancelReservation(p, ownerKey, opId, deny, admin.username(), reason, auth);
                })
                .flatMap(ok -> HttpSupport.okJson(Map.of("canceled", ok), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> listDenylist(ServerRequest req) {
        String p = req.pathVariable("p");
        registry.require(p);
        return guard.requireAuthenticated(req)
            .then(poolService.getOrCreatePool(p))
            .flatMap(pool -> {
                List<Map<String, Object>> items = new ArrayList<>();
                pool.getSpec().getDeniedOwners().forEach((k, v) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ownerKey", k);
                    m.put("deniedAt", v.getDeniedAt());
                    m.put("by", v.getBy());
                    m.put("reason", v.getReason());
                    items.add(m);
                });
                return HttpSupport.okJson(Map.of("items", items), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
            })
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> removeDenylist(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            registry.require(p);
            return guard.requireAuthenticated(req)
                .then(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(body -> {
                    String ownerKey = String.valueOf(body.getOrDefault("ownerKey", "")).trim();
                    if (ownerKey.isEmpty()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "ownerKey is required"));
                    }
                    return poolService.removeDenylist(p, ownerKey);
                })
                .flatMap(removed -> HttpSupport.okJson(Map.of("removed", removed),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> listFeatured(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .flatMap(caller -> client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
                .filter(f -> f.getSpec() != null)
                .map(FeaturedPlaylist::getSpec)
                .sort(Comparator.comparingInt(FeaturedPlaylist.Spec::getSortOrder))
                .concatMap(spec -> access.withFeaturedCoverUrl(caller, spec))
                .collectList())
            .flatMap(items -> HttpSupport.okJson(Map.of("items", items), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> createFeatured(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .flatMap(caller -> req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of())
                    .flatMap(body -> {
                        String providerId = String.valueOf(body.getOrDefault("providerId", "")).trim();
                        String playlistId = String.valueOf(body.getOrDefault("playlistId", "")).trim();
                        String serverId = body.get("serverId") == null ? null : String.valueOf(body.get("serverId")).trim();
                        if (serverId != null && serverId.isEmpty()) serverId = null;
                        MusicProvider provider = registry.require(providerId);
                        if (playlistId.isEmpty()) {
                            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "playlistId is required"));
                        }
                        Mono<Void> serverCheck;
                        if (provider.descriptor().serverModel() == MusicProvider.ServerModel.ADMIN_MANAGED_SERVER) {
                            if (serverId == null) {
                                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                                    "serverId is required for managed server provider"));
                            }
                            final String requiredServerId = serverId;
                            serverCheck = client.fetch(ServerDefinition.class, ServerDefinition.extensionName(requiredServerId))
                                .filter(d -> d.getSpec() != null && !d.getSpec().isRetired()
                                    && providerId.equals(d.getSpec().getProviderId()))
                                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "Server not active")))
                                .then();
                        } else {
                            serverId = null;
                            serverCheck = Mono.empty();
                        }
                        final String resolvedServerId = serverId;
                        return serverCheck.then(Mono.defer(() -> {
                            ResourceRef ref = new ResourceRef(providerId, resolvedServerId, ResourceKind.PLAYLIST, playlistId);
                            String id = UUID.randomUUID().toString();
                            FeaturedPlaylist.Spec spec = new FeaturedPlaylist.Spec();
                            spec.setProviderId(providerId);
                            spec.setServerId(resolvedServerId);
                            spec.setPlaylistId(playlistId);
                            spec.setEncodedRef(ResourceRefCodec.encode(ref));
                            String rawTitle = body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
                            spec.setTitle(rawTitle.isEmpty() ? playlistId : rawTitle);
                            if (body.get("description") != null) {
                                String desc = String.valueOf(body.get("description")).trim();
                                if (!desc.isEmpty()) spec.setDescription(desc);
                            }
                            if (body.get("coverUrl") != null) {
                                String cov = sanitizeFeaturedCoverUrl(String.valueOf(body.get("coverUrl")));
                                if (cov != null) spec.setCoverUrl(cov);
                            }
                            if (body.get("creatorName") != null) {
                                String creator = String.valueOf(body.get("creatorName")).trim();
                                if (!creator.isEmpty()) spec.setCreatorName(creator);
                            }
                            if (body.get("trackCount") instanceof Number tc) {
                                spec.setTrackCount(Math.max(0, tc.intValue()));
                            }
                            spec.setPublished(!Boolean.FALSE.equals(body.get("published")));
                            boolean makeDefault = Boolean.TRUE.equals(body.get("guestDefaultPlayer"));
                            spec.setGuestDefaultPlayer(makeDefault);
                            spec.setUsesShowcase(provider.descriptor().accessModel() == MusicProvider.AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE);
                            spec.setSortOrder(body.get("sortOrder") instanceof Number n ? n.intValue() : 100);
                            spec.setUpdatedAt(clock.now());
                            Mono<Void> hydrateMono = needsFeaturedHydration(spec)
                                ? hydrateFeaturedSpec(caller, spec, false).onErrorResume(err -> Mono.empty())
                                : Mono.empty();
                            Mono<Void> clearOthers = makeDefault ? clearOtherGuestDefaults(id) : Mono.empty();
                            return hydrateMono
                                .then(clearOthers)
                                .then(client.create(FeaturedPlaylist.create(id, spec)))
                                .flatMap(saved -> access.withFeaturedCoverUrl(caller, saved.getSpec()));
                        }));
                    }))
                .flatMap(view -> HttpSupport.okJson(view, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<Void> clearOtherGuestDefaults(String keepId) {
        return client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(other -> other.getSpec() != null
                && !keepId.equals(other.getSpec().getId())
                && other.getSpec().isGuestDefaultPlayer())
            .concatMap(other -> {
                other.getSpec().setGuestDefaultPlayer(false);
                other.getSpec().setUpdatedAt(clock.now());
                return client.update(other);
            })
            .then();
    }

    private Mono<ServerResponse> updateFeatured(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String id = req.pathVariable("id");
            return guard.requireAuthenticated(req)
                .flatMap(caller -> req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of())
                    .flatMap(body -> client.fetch(FeaturedPlaylist.class, FeaturedPlaylist.extensionName(id))
                        .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Featured playlist not found")))
                        .flatMap(fp -> {
                            if (body.containsKey("title")) fp.getSpec().setTitle(String.valueOf(body.get("title")));
                            if (body.containsKey("description")) fp.getSpec().setDescription(String.valueOf(body.get("description")));
                            if (body.containsKey("coverUrl")) {
                                Object rawCov = body.get("coverUrl");
                                String trimmed = rawCov == null ? "" : String.valueOf(rawCov).trim();
                                if (trimmed.isEmpty()) {
                                    fp.getSpec().setCoverUrl(null);
                                    fp.getSpec().setCoverRef(null);
                                } else {
                                    String safeCov = sanitizeFeaturedCoverUrl(trimmed);
                                    if (safeCov != null) {
                                        fp.getSpec().setCoverUrl(safeCov);
                                        fp.getSpec().setCoverRef(null);
                                    }
                                }
                            }
                            if (body.containsKey("creatorName")) {
                                String creator = body.get("creatorName") == null ? "" : String.valueOf(body.get("creatorName")).trim();
                                fp.getSpec().setCreatorName(creator.isEmpty() ? null : creator);
                            }
                            if (body.get("trackCount") instanceof Number tc) {
                                fp.getSpec().setTrackCount(Math.max(0, tc.intValue()));
                            }
                            if (body.containsKey("published")) fp.getSpec().setPublished(Boolean.TRUE.equals(body.get("published")));
                            boolean makeDefault = body.containsKey("guestDefaultPlayer") && Boolean.TRUE.equals(body.get("guestDefaultPlayer"));
                            if (body.containsKey("guestDefaultPlayer")) fp.getSpec().setGuestDefaultPlayer(makeDefault);
                            fp.getSpec().setUpdatedAt(clock.now());
                            Mono<Void> clearOthers = makeDefault ? clearOtherGuestDefaults(id) : Mono.empty();
                            return clearOthers.then(client.update(fp)).doOnSuccess(updated -> {
                                if (updated.getSpec() != null && updated.getSpec().isUsesShowcase()
                                    && !updated.getSpec().isPublished()) {
                                    access.evictShowcasePlaylist(updated.getSpec().getServerId(), updated.getSpec().getPlaylistId());
                                }
                            });
                        }))
                    .flatMap(saved -> access.withFeaturedCoverUrl(caller, saved.getSpec())))
                .flatMap(view -> HttpSupport.okJson(view, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> refreshFeaturedMetadata(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String id = req.pathVariable("id");
            return guard.requireAuthenticated(req)
                .flatMap(caller -> client.fetch(FeaturedPlaylist.class, FeaturedPlaylist.extensionName(id))
                    .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Featured playlist not found")))
                    .flatMap(fp -> hydrateFeaturedSpec(caller, fp.getSpec(), true)
                        .then(Mono.defer(() -> {
                            fp.getSpec().setUpdatedAt(clock.now());
                            return client.update(fp);
                        })))
                    .flatMap(saved -> access.withFeaturedCoverUrl(caller, saved.getSpec())))
                .flatMap(view -> HttpSupport.okJson(view, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<Void> hydrateFeaturedSpec(RequestGuard.ResolvedCaller caller, FeaturedPlaylist.Spec spec, boolean overwriteExisting) {
        MusicProvider provider = registry.require(spec.getProviderId());
        var catalogOpt = provider.capability(MusicProvider.CatalogCapability.class);
        if (catalogOpt.isEmpty()) {
            return Mono.empty();
        }
        ResourceRef plRef = new ResourceRef(spec.getProviderId(), spec.getServerId(), ResourceKind.PLAYLIST, spec.getPlaylistId());
        boolean preferPersonal = provider.descriptor().accessModel() != MusicProvider.AccessModel.PUBLIC_GUEST_AND_ACCOUNT;
        return access.resolvePlaybackOrRead(spec.getProviderId(), spec.getServerId(), caller, preferPersonal, false, plRef)
            .flatMap(auth -> catalogOpt.get().getPlaylist(auth.callerContext(), spec.getPlaylistId(), 0, 1))
            .timeout(Duration.ofSeconds(6))
            .doOnNext(detail -> {
                var s = detail.summary();
                if (s == null) return;
                String upstreamTitle = s.title() == null ? "" : s.title().trim();
                boolean titlePlaceholder = spec.getTitle() == null || spec.getTitle().isBlank()
                    || spec.getTitle().trim().equals(spec.getPlaylistId());
                if (!upstreamTitle.isEmpty() && (overwriteExisting || titlePlaceholder)) {
                    spec.setTitle(upstreamTitle);
                }
                String upstreamDesc = s.description() == null ? "" : s.description().trim();
                if (!upstreamDesc.isEmpty() && (overwriteExisting || spec.getDescription() == null || spec.getDescription().isBlank())) {
                    spec.setDescription(upstreamDesc);
                }
                String upstreamCreator = s.creatorName() == null ? "" : s.creatorName().trim();
                if (!upstreamCreator.isEmpty() && (overwriteExisting || spec.getCreatorName() == null || spec.getCreatorName().isBlank())) {
                    spec.setCreatorName(upstreamCreator);
                }
                int count = detail.total() > 0 ? detail.total() : s.trackCount();
                if (count > 0 && (overwriteExisting || spec.getTrackCount() <= 0)) {
                    spec.setTrackCount(count);
                }
                if (s.coverProxyRef() != null && (overwriteExisting || spec.getCoverRef() == null || spec.getCoverRef().isBlank())) {
                    spec.setCoverRef(ResourceRefCodec.encode(s.coverProxyRef()));
                } else if (overwriteExisting && s.coverProxyRef() == null) {
                    spec.setCoverRef(null);
                }
                String safeCover = sanitizeFeaturedCoverUrl(s.coverUrl());
                if (safeCover != null && (overwriteExisting || spec.getCoverUrl() == null || spec.getCoverUrl().isBlank())) {
                    spec.setCoverUrl(safeCover);
                }
                if (s.revision() != null && !s.revision().isBlank()) {
                    spec.setRevision(s.revision());
                }
            })
            .then();
    }

    private static boolean needsFeaturedHydration(FeaturedPlaylist.Spec spec) {
        boolean missingTitle = spec.getTitle() == null || spec.getTitle().isBlank()
            || spec.getTitle().trim().equals(spec.getPlaylistId());
        boolean missingCover = (spec.getCoverUrl() == null || spec.getCoverUrl().isBlank())
            && (spec.getCoverRef() == null || spec.getCoverRef().isBlank());
        boolean missingCreator = spec.getCreatorName() == null || spec.getCreatorName().isBlank();
        return missingTitle || missingCover || missingCreator || spec.getTrackCount() <= 0;
    }

    private static String sanitizeFeaturedCoverUrl(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("/music/v1/media/")) {
            return null;
        }
        return trimmed;
    }

    private Mono<ServerResponse> deleteFeatured(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String id = req.pathVariable("id");
            return guard.requireAuthenticated(req)
                .then(client.fetch(FeaturedPlaylist.class, FeaturedPlaylist.extensionName(id)))
                .flatMap(fp -> client.delete(fp).doOnSuccess(ignored -> {
                    if (fp.getSpec() != null && fp.getSpec().isUsesShowcase()) {
                        access.evictShowcasePlaylist(fp.getSpec().getServerId(), fp.getSpec().getPlaylistId());
                    }
                }))
                .then(HttpSupport.okJson(Map.of("deleted", true, "id", id),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> reorderFeatured(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .then(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(body -> {
                    List<String> ids = toStringList(body.get("ids"));
                    return Flux.range(0, ids.size())
                        .concatMap(i -> client.fetch(FeaturedPlaylist.class, FeaturedPlaylist.extensionName(ids.get(i)))
                            .flatMap(fp -> {
                                fp.getSpec().setSortOrder(i);
                                fp.getSpec().setUpdatedAt(clock.now());
                                return client.update(fp);
                            }))
                        .then(HttpSupport.okJson(Map.of("reordered", ids.size()),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> startPreflight(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String id = req.pathVariable("id");
            return guard.requireAuthenticated(req)
                .then(client.fetch(FeaturedPlaylist.class, FeaturedPlaylist.extensionName(id)))
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Featured playlist not found")))
                .flatMap(fp -> {
                    MusicProvider provider = registry.require(fp.getSpec().getProviderId());
                    if (!provider.descriptor().supportsGuestPreflight()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "Provider does not support anonymous guest preflight"));
                    }
                    var catalog = provider.capability(MusicProvider.CatalogCapability.class)
                        .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Missing catalog capability"));
                    var playback = provider.capability(MusicProvider.PlaybackCapability.class).orElse(null);
                    // 游客预检严格固定使用纯游客身份
                    CallerContext guest = CallerContext.guest(Map.of());
                    return catalog.getPlaylist(guest, fp.getSpec().getPlaylistId(), 0, 500)
                        .map(detail -> preflight.startOrReuse(
                            id,
                            detail.summary().revision(),
                            detail.tracks(),
                            2,
                            playback == null ? null : tid -> playback.resolvePlay(guest, tid, "standard")
                                .map(cn.sky.music.spi.model.MediaModels.PlayResolution::status),
                            summary -> client.fetch(FeaturedPlaylist.class, FeaturedPlaylist.extensionName(id))
                                .flatMap(latest -> {
                                    latest.getSpec().setPreflight(summary);
                                    latest.getSpec().setTrackCount(detail.total());
                                    latest.getSpec().setRevision(detail.summary().revision());
                                    if ((latest.getSpec().getCoverUrl() == null || latest.getSpec().getCoverUrl().isBlank())
                                        && detail.summary().coverUrl() != null && !detail.summary().coverUrl().isBlank()) {
                                        latest.getSpec().setCoverUrl(detail.summary().coverUrl());
                                    }
                                    if ((latest.getSpec().getCreatorName() == null || latest.getSpec().getCreatorName().isBlank())
                                        && detail.summary().creatorName() != null && !detail.summary().creatorName().isBlank()) {
                                        latest.getSpec().setCreatorName(detail.summary().creatorName());
                                    }
                                    return client.update(latest);
                                }).then()));
                })
                .flatMap(job -> HttpSupport.okJson(job, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> listPreflight(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .flatMap(c -> HttpSupport.okJson(
                Map.of("items", preflight.listLatestByFeatured()),
                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getPreflight(ServerRequest req) {
        String jobId = req.pathVariable("jobId");
        return guard.requireAuthenticated(req)
            .flatMap(c -> preflight.get(jobId)
                .map(j -> HttpSupport.okJson(j, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
                .orElseGet(() -> HttpSupport.errorResponse(new MusicException(MusicErrorCode.NOT_FOUND, "Preflight job not found"))))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> cancelPreflight(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String jobId = req.pathVariable("jobId");
            return guard.requireAuthenticated(req)
                .flatMap(c -> HttpSupport.okJson(Map.of("canceled", preflight.cancel(jobId), "jobId", jobId),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> trafficSummary(ServerRequest req) {
        // Halo 负责校验 traffic/summary 的 get 权限，兼容聚合角色和单独授权。
        return guard.requireAuthenticated(req)
            .flatMap(ignored -> traffic == null
                ? Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Traffic unavailable"))
                : traffic.snapshot())
            .flatMap(summary -> HttpSupport.okJson(summary, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(error -> HttpSupport.handleError(error, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
    }

    private Mono<ServerResponse> librarySyncStatus(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .then(settings.librarySync())
            .flatMap(cfg -> UserLibraryService.consoleStatus(client, cfg))
            .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> verifyAccount(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            MusicProvider provider = registry.require(p);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> enforceAdminRateLimit(caller, "verify:" + p, 10))
                .zipWith(req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of()))
                .flatMap(t -> {
                    Object rawId = t.getT2().get("bindingId");
                    String bindingId = rawId == null ? "" : String.valueOf(rawId).trim();
                    if (bindingId.isEmpty()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "bindingId is required"));
                    }
                    return poolService.getOrCreatePool(p).flatMap(pool -> {
                        var entry = pool.getSpec().getBindings().entrySet().stream()
                            .filter(e -> e.getValue() != null && bindingId.equals(e.getValue().getBindingId()))
                            .findFirst()
                            .orElse(null);
                        if (entry == null) {
                            return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Binding not found"));
                        }
                        String ownerKey = entry.getKey();
                        Binding binding = entry.getValue();
                        if (!Operation.PROFILE.supportedBy(provider)) {
                            return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                bindingId, binding.getStatus(), "UNSUPPORTED", binding.getVerifiedAt(),
                                false, "该音源暂不支持资料验活"));
                        }
                        var library = provider.capability(LibraryReadCapability.class).orElse(null);
                        if (library == null) {
                            return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                bindingId, binding.getStatus(), "UNSUPPORTED", binding.getVerifiedAt(),
                                false, "该音源暂不支持资料验活"));
                        }
                        if (binding.getStatus() == BindingStatus.REBIND_REQUIRED) {
                            return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                bindingId, BindingStatus.REBIND_REQUIRED, "INVALID", binding.getVerifiedAt(),
                                false, "该绑定已处于失效状态，等待用户重新连接"));
                        }
                        boolean refreshable = provider.capability(AuthCapability.class)
                            .filter(AuthCapability::supportsCredentialRefresh)
                            .isPresent();
                        return resolveAdminVerifyServerUrl(p, binding.getServerId())
                            .flatMap(baseUrl -> secretStore.read(binding.getSecretName(), p, "cred", ownerKey)
                                .map(V1SecretStore.DecryptedSecret::fields)
                                .flatMap(credFields -> {
                                    Mono<Map<String, String>> devMono = (binding.getDeviceSecretName() == null
                                        || binding.getDeviceSecretName().isBlank())
                                        ? Mono.just(Map.of())
                                        : secretStore.read(binding.getDeviceSecretName(), p, "device", ownerKey)
                                            .map(V1SecretStore.DecryptedSecret::fields)
                                            .defaultIfEmpty(Map.of());
                                    String resolvedUrl = baseUrl.isEmpty() ? null : baseUrl;
                                    return devMono.flatMap(devFields -> {
                                        var ctx = CallerContext.user(ownerKey, bindingId, binding.getServerId(),
                                            resolvedUrl, null, credFields, devFields);
                                        return library.getProfile(ctx).timeout(Duration.ofSeconds(8));
                                    });
                                })
                                .map(java.util.Optional::of)
                                .defaultIfEmpty(java.util.Optional.empty())
                                .flatMap(optProfile -> {
                                    if (optProfile.isEmpty()) {
                                        if (refreshable) {
                                            return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                                bindingId, binding.getStatus(), "UNAVAILABLE", binding.getVerifiedAt(),
                                                false, "凭据暂不可读，请由用户在个人中心核验"));
                                        }
                                        return markInvalidAndNotify(provider, ownerKey, binding);
                                    }
                                    var profile = optProfile.get();
                                    String expected = binding.getAccountId();
                                    if (profile.accountId() == null || profile.accountId().isBlank()
                                        || expected != null && !expected.isBlank() && !expected.equals(profile.accountId())) {
                                        return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                            bindingId, binding.getStatus(), "UNAVAILABLE", binding.getVerifiedAt(),
                                            false, "上游返回的账号信息不完整，已保留当前状态"));
                                    }
                                    ProfileSummary summary = new ProfileSummary();
                                    summary.setNickname(profile.nickname());
                                    summary.setAvatarUrl(profile.avatarUrl());
                                    Instant verifiedAt = clock.now();
                                    return poolService.recordBindingVerified(p, ownerKey, bindingId, summary, Duration.ZERO)
                                        .thenReturn(new MusicApiDtos.AdminVerifyBindingResponse(
                                            bindingId, BindingStatus.ACTIVE, "VALID", verifiedAt,
                                            false, "账号登录状态有效"));
                                })
                                .onErrorResume(error -> {
                                    if (error instanceof MusicException musicError
                                        && musicError.errorCode() == MusicErrorCode.REBIND_REQUIRED) {
                                        if (refreshable) {
                                            return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                                bindingId, binding.getStatus(), "UNAVAILABLE", binding.getVerifiedAt(),
                                                false, "该音源支持自动续期，请由用户打开音乐页或个人中心复核"));
                                        }
                                        return markInvalidAndNotify(provider, ownerKey, binding);
                                    }
                                    String msg = error instanceof MusicException musicError
                                        && musicError.errorCode() == MusicErrorCode.RATE_LIMITED
                                        ? "上游触发限流（429），已保留原状态，请稍后再试"
                                        : "上游暂不可用，已保留原状态";
                                    return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                        bindingId, binding.getStatus(), "UNAVAILABLE", binding.getVerifiedAt(),
                                        false, msg));
                                }))
                            .switchIfEmpty(Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                                bindingId, binding.getStatus(), "UNAVAILABLE", binding.getVerifiedAt(),
                                false, "对应托管服务器不可用或已退役，已保留原状态")));
                    });
                })
                .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(error -> HttpSupport.handleError(error, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
    }

    private Mono<String> resolveAdminVerifyServerUrl(String providerId, String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return Mono.just("");
        }
        return client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
            .filter(def -> def.getSpec() != null && !def.getSpec().isRetired()
                && providerId.equals(def.getSpec().getProviderId())
                && def.getSpec().getBaseUrl() != null && !def.getSpec().getBaseUrl().isBlank())
            .map(def -> def.getSpec().getBaseUrl());
    }

    private Mono<MusicApiDtos.AdminVerifyBindingResponse> markInvalidAndNotify(
        MusicProvider provider,
        String ownerKey,
        Binding binding
    ) {
        String bindingId = binding.getBindingId();
        return poolService.requireRebindIfCurrent(provider.descriptor().id(), ownerKey, binding)
            .flatMap(transitioned -> {
                if (!transitioned || notifications == null) {
                    return Mono.just(new MusicApiDtos.AdminVerifyBindingResponse(
                        bindingId, BindingStatus.REBIND_REQUIRED, "INVALID", binding.getVerifiedAt(),
                        false, "登录状态已失效，已标记需重新连接"));
                }
                return notifications.isExpiryNotificationsEnabled()
                    .flatMap(enabled -> (enabled
                            ? notifications.notifyBindingExpired(provider, ownerKey, binding)
                            : Mono.<Void>empty())
                        .thenReturn(new MusicApiDtos.AdminVerifyBindingResponse(
                            bindingId, BindingStatus.REBIND_REQUIRED, "INVALID", binding.getVerifiedAt(),
                            enabled,
                            enabled ? "登录状态已失效，已标记需重连并向该用户发送 Halo 通知"
                                : "登录状态已失效，已标记需重连（失效通知开关已关闭）")));
            });
    }

    private Mono<ServerResponse> sendTestNotification(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> enforceAdminRateLimit(caller, "notify-test", 5))
                .flatMap(caller -> settings.notifications().flatMap(cfg -> {
                    if (notifications == null || !notifications.isAvailable()) {
                        return Mono.just(new MusicApiDtos.AdminTestNotificationResponse(
                            false, cfg.expiryNotificationsEnabled(), caller.username(),
                            "Halo 通知服务当前不可用"));
                    }
                    return notifications.sendTestNotification(caller.username(), caller.ownerKey())
                        .map(sent -> new MusicApiDtos.AdminTestNotificationResponse(
                            sent, cfg.expiryNotificationsEnabled(), caller.username(),
                            sent
                                ? "已向你的账号发送测试通知，请前往个人中心「消息」或邮箱查看"
                                : "测试通知发送失败，请检查 Halo 通知配置与日志"));
                }))
                .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(error -> HttpSupport.handleError(error, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
    }

    private void enforceAdminRateLimit(RequestGuard.ResolvedCaller caller, String bucket, int maxPerMinute) {
        if (limiter == null) return;
        String key = "console:" + bucket + ":" + caller.ownerKey();
        if (!limiter.tryAcquire(key, maxPerMinute)) {
            throw new MusicException(MusicErrorCode.RATE_LIMITED, "操作过于频繁，请稍后再试");
        }
    }

    private static AudiencePolicy.Mode parseMode(Object raw, AudiencePolicy.Mode def) {
        if (raw == null) return def;
        try {
            return AudiencePolicy.Mode.valueOf(String.valueOf(raw).trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid audience mode: " + raw);
        }
    }

    private static LibraryWriteMode parseWriteMode(Object raw, LibraryWriteMode def) {
        if (raw == null) return def;
        try {
            return LibraryWriteMode.valueOf(String.valueOf(raw).trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid libraryWriteMode: " + raw);
        }
    }

    private static Set<String> toStringSet(Object o) {
        return new LinkedHashSet<>(toStringList(o));
    }

    private static List<String> toStringList(Object o) {
        if (!(o instanceof List<?> raw)) return List.of();
        return raw.stream().filter(java.util.Objects::nonNull).map(String::valueOf).map(String::trim)
            .filter(s -> !s.isEmpty()).toList();
    }
}
