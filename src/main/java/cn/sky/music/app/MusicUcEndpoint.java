package cn.sky.music.app;

import static cn.sky.music.app.OpenApiSupport.expectedOwnerHeader;
import static cn.sky.music.app.OpenApiSupport.jsonBody;
import static cn.sky.music.app.OpenApiSupport.jsonObjectBody;
import static cn.sky.music.app.OpenApiSupport.okJson;
import static cn.sky.music.app.OpenApiSupport.okJsonObject;
import static cn.sky.music.app.OpenApiSupport.pathParam;
import static cn.sky.music.app.OpenApiSupport.queryBooleanParam;
import static cn.sky.music.app.OpenApiSupport.queryIds;
import static cn.sky.music.app.OpenApiSupport.queryIntParam;
import static cn.sky.music.app.OpenApiSupport.queryParam;
import static cn.sky.music.app.OpenApiSupport.writeHeader;

import cn.sky.music.app.dto.MusicApiDtos;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.AccountPoolService.ClaimConfirmRequest;
import cn.sky.music.core.pool.AccountPoolService.CommitRequest;
import cn.sky.music.core.pool.AccountPoolService.ReserveRequest;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.pool.ProviderAccountPool.Binding;
import cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary;
import cn.sky.music.core.pool.ProviderAccountPool.Reservation;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.AuthCapability;
import cn.sky.music.spi.MusicProvider.LibraryReadCapability;
import cn.sky.music.spi.MusicProvider.LibraryWriteCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.RecommendationCapability;
import cn.sky.music.spi.MusicProvider.TrackEnrichmentCapability;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.AuthModels.PollState;
import cn.sky.music.spi.model.MusicModels.DailyDislikeResult;
import cn.sky.music.spi.model.MusicModels.DailyStyleSelection;
import cn.sky.music.spi.model.MusicModels.DailyStyleTracks;
import cn.sky.music.spi.model.MusicModels.ListeningRankRange;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PersonalFmRequest;
import cn.sky.music.spi.model.MusicModels.PlaybackReport;
import cn.sky.music.spi.model.MusicModels.RecommendationPreferenceChanges;
import cn.sky.music.spi.model.MusicModels.Track;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springdoc.core.fn.builders.operation.Builder;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * {@code /apis/uc.api.music.5ee.net/v1alpha1/**} 个人中心绑号与个人曲库接口。
 * <p>
 * 严格遵循 Halo v2.28.0 4 段无重叠路由规范：已移除裸 {@code GET/DELETE /providers/{p}/binding}，
 * 全部统一为 {@code /providers/{p}/binding/{status,start,poll,confirm,cancel,unbind,risk-ack,reset-device}}。
 */
@Component
public class MusicUcEndpoint implements CustomEndpoint {

    private static final String TAG = "uc.api.music.5ee.net/v1alpha1/MusicUc";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};
    private static final HexFormat HEX = HexFormat.of();
    private static final Set<String> BOUND_SERVER_VIEWS = Set.of(
        "bound-server", "bound-albums", "bound-artists", "bound-random-tracks");
    /** 个人曲库写操作的全部动作；{@code POST}/{@code PUT} 共用一份，未知动作保持 404。 */
    private static final Set<String> WRITE_MUTATIONS = Set.of(
        "like", "playlist", "playlist-rename", "playlist-tracks", "subscribe", "subscribe-album",
        "dislike-daily-track", "daily-style", "recommendation-preferences", "playback-report");
    /** 保留早期客户端的 PUT 写法。 */
    private static final Set<String> PUT_COMPATIBLE_MUTATIONS = Set.of("like", "playlist", "playlist-tracks", "subscribe");
    /** 只允许 POST 的动作。 */
    private static final Set<String> POST_ONLY_MUTATIONS = Set.of(
        "playlist-rename", "dislike-daily-track", "daily-style", "recommendation-preferences", "playback-report");

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final V1SecretStore secretStore;
    private final ReactiveExtensionClient client;
    private final MusicAccessService access;
    private final RequestGuard guard;
    private final MusicProvider.MusicClock clock;
    private final String musicNodeId;
    private final MusicSettings settings;
    private final RateLimiter limiter;
    private final byte[] riskTokenHmacKey;
    private final UserLibraryService libraryService;
    private final BindingNotificationService notifications;
    private final BindingProfileService profiles;

    public MusicUcEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        String musicNodeId,
        MusicSettings settings,
        RateLimiter limiter,
        byte[] riskTokenHmacKey
    ) {
        this(registry, poolService, secretStore, client, access, guard, clock,
            musicNodeId, settings, limiter, riskTokenHmacKey,
            new UserLibraryService(client, registry, access, settings, clock), (BindingNotificationService) null);
    }

    public MusicUcEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        String musicNodeId,
        MusicSettings settings,
        RateLimiter limiter,
        byte[] riskTokenHmacKey,
        UserLibraryService libraryService
    ) {
        this(registry, poolService, secretStore, client, access, guard, clock,
            musicNodeId, settings, limiter, riskTokenHmacKey, libraryService, (BindingNotificationService) null);
    }

    @Autowired
    public MusicUcEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        @Qualifier("musicNodeId") String musicNodeId,
        MusicSettings settings,
        RateLimiter limiter,
        @Qualifier("riskTokenHmacKey") byte[] riskTokenHmacKey,
        UserLibraryService libraryService,
        ObjectProvider<BindingNotificationService> notificationServiceProvider
    ) {
        this(registry, poolService, secretStore, client, access, guard, clock,
            musicNodeId, settings, limiter, riskTokenHmacKey, libraryService,
            notificationServiceProvider == null ? null : notificationServiceProvider.getIfAvailable());
    }

    MusicUcEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MusicAccessService access,
        RequestGuard guard,
        MusicProvider.MusicClock clock,
        String musicNodeId,
        MusicSettings settings,
        RateLimiter limiter,
        byte[] riskTokenHmacKey,
        UserLibraryService libraryService,
        BindingNotificationService notifications
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.secretStore = secretStore;
        this.client = client;
        this.access = access;
        this.notifications = notifications;
        this.profiles = new BindingProfileService(poolService, secretStore, access, guard, notifications);
        this.guard = guard;
        this.clock = clock;
        this.musicNodeId = musicNodeId;
        this.settings = settings;
        this.limiter = limiter;
        this.riskTokenHmacKey = riskTokenHmacKey == null ? new byte[32] : riskTokenHmacKey.clone();
        this.libraryService = libraryService != null
            ? libraryService
            : new UserLibraryService(client, registry, access, settings, clock);
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("uc.api.music.5ee.net/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("/providers/{p}/servers/list", this::listAvailableServers, b -> okJson(
                pathParam(b.operationId("ListUcAvailableServers").tag(TAG).description("列出该托管音源当前可用（未退役）的服务器脱敏摘要"), "p", "音源 ID"),
                MusicApiDtos.UcNasServerListResponse.class))
            .GET("/providers/{p}/binding/status", this::bindingStatus, b -> okJson(
                expectedOwnerHeader(queryBooleanParam(pathParam(b.operationId("GetUcBindingStatus").tag(TAG)
                    .description("读取当前用户在该音源的绑定与占位状态"), "p", "音源 ID"),
                    "refreshProfile", "仅对当前可读的绑定核对资料，默认只读本地摘要")),
                MusicApiDtos.UcBindingStatusView.class))
            .POST("/providers/{p}/binding/start", this::bindingStart, b -> okJson(
                jsonBody(expectedOwnerHeader(writeHeader(pathParam(
                    b.operationId("StartUcBinding").tag(TAG).description("申请占位并发起绑号流程"), "p", "音源 ID"))),
                    MusicApiDtos.UcBindingStartRequest.class, true),
                MusicApiDtos.UcBindingStartView.class))
            .GET("/providers/{p}/binding/poll", this::bindingPoll, b -> okJson(
                expectedOwnerHeader(queryParam(
                    pathParam(b.operationId("PollUcBinding").tag(TAG).description("只读轮询扫码状态"), "p", "音源 ID"),
                    "opId", true, "绑号操作 ID")),
                MusicApiDtos.UcBindingPollView.class))
            .POST("/providers/{p}/binding/confirm", this::bindingConfirm, b -> okJson(
                jsonBody(expectedOwnerHeader(writeHeader(pathParam(
                    b.operationId("ConfirmUcBinding").tag(TAG).description("确认并原子提交账号绑定"), "p", "音源 ID"))),
                    MusicApiDtos.UcBindingConfirmRequest.class, true),
                MusicApiDtos.UcBindingConfirmView.class))
            .POST("/providers/{p}/binding/cancel", this::bindingCancel, b -> okJson(
                jsonBody(expectedOwnerHeader(writeHeader(pathParam(
                    b.operationId("CancelUcBinding").tag(TAG).description("取消本人指定轮次的绑定占位与本地扫码会话"), "p", "音源 ID"))),
                    MusicApiDtos.UcBindingCancelRequest.class, true),
                MusicApiDtos.CancelResultResponse.class))
            .POST("/providers/{p}/binding/unbind", this::bindingUnbind, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("UnbindUcAccount").tag(TAG).description("解绑本人账号并销毁加密凭据"), "p", "音源 ID")),
                    MusicApiDtos.UcUnbindRequest.class, true),
                MusicApiDtos.UcUnbindResponse.class))
            .POST("/providers/{p}/binding/risk-ack", this::bindingRiskAck, b -> okJson(
                writeHeader(pathParam(b.operationId("IssueUcRiskAck").tag(TAG).description("签发一次性 HMAC 外站托管风控确认令牌"), "p", "音源 ID")),
                MusicApiDtos.UcRiskAckView.class))
            .POST("/providers/{p}/binding/reset-device", this::resetDevice, b -> okJson(
                writeHeader(pathParam(b.operationId("ResetUcDevice").tag(TAG).description("清除本人保留的独立设备标识"), "p", "音源 ID")),
                MusicApiDtos.UcResetDeviceResponse.class))
            .GET("/providers/{p}/me/{view}", this::meRead, MusicUcEndpoint::describeLibraryRead)
            .POST("/providers/{p}/me/{action}", this::meWrite, b -> okJsonObject(
                libraryMutationParams(
                    b.operationId("CreateUcLibraryMutation").tag(TAG).description(
                        "个人曲库写操作（POST）：支持全部已声明的写动作"))))
            .PUT("/providers/{p}/me/{action}", this::meWrite, b -> okJsonObject(
                libraryMutationParams(
                    b.operationId("UpdateUcLibraryMutation").tag(TAG).description(
                        "个人曲库兼容写操作（PUT）：仅支持 like、playlist、playlist-tracks、subscribe"))))
            .DELETE("/providers/{p}/me/{action}", this::meWrite, b -> okJsonObject(
                libraryMutationParams(
                    b.operationId("DeleteUcLibraryMutation").tag(TAG).description(
                        "个人曲库写操作（DELETE）：仅支持 like、playlist、playlist-tracks、subscribe、subscribe-album；"
                            + "其它动作返回 405 method_not_allowed"))))
            // ---------- 个人资料库云端分片存储 ----------
            .GET("/library/status/me", this::libraryStatus, b -> okJson(
                b.operationId("GetUcLibrarySyncStatus").tag(TAG).description("查询当前用户个人资料库云端存储开关、受众资格、配额与各分片 revision"),
                MusicApiDtos.LibraryStatusResponse.class))
            .GET("/library/manifest/doc", this::getLibraryManifest, b -> okJson(
                b.operationId("GetUcLibraryManifest").tag(TAG).description("读取当前用户个人资料库总清单"),
                MusicApiDtos.LibraryManifestView.class))
            .PUT("/library/manifest/doc", this::putLibraryManifest, b -> okJson(
                jsonBody(writeHeader(b.operationId("PutUcLibraryManifest").tag(TAG).description("保存个人资料库总清单（乐观锁 CAS）")),
                    MusicApiDtos.LibraryManifestPutRequest.class, true),
                MusicApiDtos.LibraryManifestView.class))
            .DELETE("/library/manifest/doc", this::deleteLibraryManifest, b -> okJson(
                OpenApiSupport.libraryDeleteHeaders(b.operationId("DeleteUcLibraryAll").tag(TAG).description("自助清空当前用户的全部云端资料库分片（即使权限被撤回仍允许）")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .GET("/library/playlists/{id}/doc", this::getLibraryPlaylist, b -> okJson(
                pathParam(b.operationId("GetUcLibraryPlaylist").tag(TAG).description("读取单个个人歌单分片"), "id", "歌单 ID（favorites 或 [a-zA-Z0-9_-]{1,48}）"),
                MusicApiDtos.LibraryPlaylistView.class))
            .PUT("/library/playlists/{id}/doc", this::putLibraryPlaylist, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("PutUcLibraryPlaylist").tag(TAG).description("保存单个个人歌单分片并同步总清单（乐观锁 CAS）"), "id", "歌单 ID")),
                    MusicApiDtos.LibraryPlaylistPutRequest.class, true),
                MusicApiDtos.LibraryPlaylistView.class))
            .DELETE("/library/playlists/{id}/doc", this::deleteLibraryPlaylist, b -> okJson(
                OpenApiSupport.libraryDeleteHeaders(pathParam(b.operationId("DeleteUcLibraryPlaylist").tag(TAG).description("删除单个个人歌单分片（即使权限被撤回仍允许）"), "id", "歌单 ID")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .GET("/library/scratchpad/doc", this::getLibraryScratchpad, b -> okJson(
                b.operationId("GetUcLibraryScratchpad").tag(TAG).description("读取个人暂存列表分片"),
                MusicApiDtos.LibraryScratchpadView.class))
            .PUT("/library/scratchpad/doc", this::putLibraryScratchpad, b -> okJson(
                jsonBody(writeHeader(b.operationId("PutUcLibraryScratchpad").tag(TAG).description("保存个人暂存列表分片（乐观锁 CAS）")),
                    MusicApiDtos.LibraryScratchpadPutRequest.class, true),
                MusicApiDtos.LibraryScratchpadView.class))
            .DELETE("/library/scratchpad/doc", this::deleteLibraryScratchpad, b -> okJson(
                OpenApiSupport.libraryDeleteHeaders(b.operationId("DeleteUcLibraryScratchpad").tag(TAG).description("清空个人暂存列表分片（即使权限被撤回仍允许）")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .GET("/library/notes/{shard}/doc", this::getLibraryNotes, b -> okJson(
                pathParam(b.operationId("GetUcLibraryNotes").tag(TAG).description("读取歌曲笔记分片（0..3）"), "shard", "分片编号 0..3"),
                MusicApiDtos.LibraryNotesView.class))
            .PUT("/library/notes/{shard}/doc", this::putLibraryNotes, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("PutUcLibraryNotes").tag(TAG).description("保存歌曲笔记分片（乐观锁 CAS + FNV-1a 校验）"), "shard", "分片编号 0..3")),
                    MusicApiDtos.LibraryNotesPutRequest.class, true),
                MusicApiDtos.LibraryNotesView.class))
            .DELETE("/library/notes/{shard}/doc", this::deleteLibraryNotes, b -> okJson(
                OpenApiSupport.libraryDeleteHeaders(pathParam(b.operationId("DeleteUcLibraryNotes").tag(TAG).description("删除歌曲笔记分片（即使权限被撤回仍允许）"), "shard", "分片编号 0..3")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .build();
    }

    private static Builder describeLibraryRead(Builder b) {
        b.operationId("GetUcLibraryView").tag(TAG).description("读取个人曲库视图");
        pathParam(b, "p", "音源 ID");
        pathParam(b, "view", "个人曲库、收藏、云盘、排行、推荐、FM 或推荐偏好视图");
        queryIntParam(b, "offset", false, "分页偏移，playlists 指定 offset 或 limit 时返回分页结果");
        queryIntParam(b, "limit", false, "分页大小，默认 50，上限 200");
        queryParam(b, "serverId", false, "NAS 服务器 UUID，bound-* 视图必填");
        queryParam(b, "expectedBindingId", false, "当前绑定 ID，bound-* 视图必填");
        expectedOwnerHeader(b);
        queryIds(b, false, 100, "曲目 ID，可重复传入 id。like-status 必填");
        queryParam(b, "kind", false, "album|playlist，subscription-status 必填");
        queryParam(b, "itemId", false, "专辑或歌单 ID，subscription-status 必填");
        queryParam(b, "range", false, "week|all，listening-rank-tracks 必填");
        queryParam(b, "entryId", false, "条目 ID，history-tracks 必填");
        queryBooleanParam(b, "refresh", "刷新 recommendations 的每日推荐");
        queryParam(b, "mode", false, "personal-fm 模式");
        queryParam(b, "submode", false, "personal-fm 子模式");
        queryParam(b, "station", false, "personal-fm 或 personal-fm-catalog 电台");
        return okJsonObject(b);
    }

    private static Builder libraryMutationParams(Builder b) {
        pathParam(b, "p", "音源 ID");
        pathParam(b, "action", "写操作名：like、playlist、playlist-rename、playlist-tracks、subscribe、"
            + "subscribe-album、dislike-daily-track、daily-style、recommendation-preferences、playback-report；"
            + "未知动作返回 404 not_found");
        writeHeader(b);
        queryParam(b, "serverId", false,
            "NAS 服务器 UUID（条件必填，非固定值）：playlist-rename，以及 NAS 音源 playlist-tracks 按位置删歌"
                + "（请求体含 indices）必填；其余动作可省略");
        queryParam(b, "expectedBindingId", false,
            "当前绑定 ID（条件必填，非固定值）：playlist-rename、NAS 音源按位置删歌、以及带 expectedPlaylistRowIds 的"
                + "按条目 ID 删歌必填；其余动作可省略。生成客户端无法按动作区分，需调用方按上述条件传入");
        expectedOwnerHeader(b);
        return jsonObjectBody(b, false);
    }

    private Mono<ServerResponse> listAvailableServers(ServerRequest req) {
        String p = req.pathVariable("p");
        MusicProvider provider = registry.require(p);
        return guard.requireAuthenticated(req)
            .flatMap(caller -> {
                if (provider.descriptor().serverModel() != MusicProvider.ServerModel.ADMIN_MANAGED_SERVER) {
                    return HttpSupport.okJson(new MusicApiDtos.UcNasServerListResponse(List.of()),
                        HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                }
                return client.listAll(ServerDefinition.class, ListOptions.builder().build(), Sort.unsorted())
                    .filter(d -> d.getSpec() != null
                        && p.equals(d.getSpec().getProviderId())
                        && !d.getSpec().isRetired())
                    .map(d -> new MusicApiDtos.UcNasServerView(
                        d.getSpec().getServerId(),
                        d.getSpec().getDisplayName() != null && !d.getSpec().getDisplayName().isBlank()
                            ? d.getSpec().getDisplayName()
                            : redactHostHint(d.getSpec().getBaseUrl()),
                        redactHostHint(d.getSpec().getBaseUrl())))
                    .collectList()
                    .flatMap(items -> HttpSupport.okJson(new MusicApiDtos.UcNasServerListResponse(items),
                        HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
            })
            .onErrorResume(HttpSupport::handleError);
    }

    private static String redactHostHint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return "";
        try {
            java.net.URI u = java.net.URI.create(baseUrl);
            String host = u.getHost();
            if (host == null || host.isBlank()) return "";
            int port = u.getPort();
            return port > 0 ? host + ":" + port : host;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private Mono<ServerResponse> bindingStatus(ServerRequest req) {
        String p = req.pathVariable("p");
        MusicProvider provider = registry.require(p);
        return guard.requireAuthenticated(req).flatMap(caller -> {
            guard.assertExpectedOwner(req, caller);
            boolean refresh = HttpSupport.booleanQueryParam(req, "refreshProfile");
            if (refresh) guard.assertSameOrigin(req, "profile check");
            return poolService.getOrCreatePool(p).flatMap(pool -> {
                var spec = pool.getSpec();
                var binding = spec.getBindings().get(caller.ownerKey());
                if (!refresh || binding == null || binding.getStatus() != ProviderAccountPool.BindingStatus.ACTIVE
                    || !Operation.PROFILE.supportedBy(provider)
                    || !MusicAccessService.canReadLibrary(spec, caller)) {
                    // 调用方请求了验活但本次无权或无法执行，不能把本地 ACTIVE 摘要当作成功。
                    return Mono.just(bindingSummary(provider, caller, pool, refresh));
                }
                // The status still describes a binding if the upstream is unavailable. Never use
                // saved profile fields to authenticate a personal library read.
                return enforceUserRateLimit(caller, "me:" + p)
                    .then(access.resolvePersonal(p, binding.getServerId(), binding.getBindingId(), caller, false))
                    .onErrorResume(MusicException.class, error -> {
                        // A missing stored credential fails before the provider can check the profile.
                        if (error.errorCode() != MusicErrorCode.REBIND_REQUIRED) return Mono.error(error);
                        return poolService.requireRebindIfCurrent(p, caller.ownerKey(), binding)
                            .flatMap(transitioned -> transitioned && notifications != null
                                ? notifications.notifyBindingExpired(provider, caller.ownerKey(), binding)
                                : Mono.empty())
                            .then(Mono.empty());
                    })
                    .flatMap(auth -> profiles.read(req, auth, true))
                    .map(profile -> true).defaultIfEmpty(false)
                    .onErrorReturn(MusicException.class, false)
                    .flatMap(verified -> poolService.getOrCreatePool(p).map(current -> {
                        // 本次结果只适用于发起请求时的绑定，不能沿用到后来换绑的账号。
                        var latest = current.getSpec().getBindings().get(caller.ownerKey());
                        boolean unavailable = !verified || latest == null
                            || !Objects.equals(binding.getBindingId(), latest.getBindingId())
                            || !MusicAccessService.canReadLibrary(current.getSpec(), caller);
                        return bindingSummary(provider, caller, current, unavailable);
                    }));
            });
        }).flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(error -> HttpSupport.handleError(error, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
    }

    private Map<String, Object> bindingSummary(
        MusicProvider provider, RequestGuard.ResolvedCaller caller, ProviderAccountPool pool, boolean profileUnavailable
    ) {
        String p = provider.descriptor().id();
        var spec = pool.getSpec();
        Binding b = spec.getBindings().get(caller.ownerKey());
        Reservation r = spec.getReservations().get(caller.ownerKey());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", p);
        out.put("bound", b != null);
        out.put("denied", spec.getDeniedOwners().containsKey(caller.ownerKey()));
        if (b != null) {
            Map<String, Object> bd = new LinkedHashMap<>();
            bd.put("bindingId", b.getBindingId());
            bd.put("accountId", b.getAccountId());
            bd.put("serverId", b.getServerId());
            bd.put("status", b.getStatus().name());
            bd.put("profile", access.withProxiedProfileAvatar(
                provider, spec, caller.ownerKey(), caller.roles(), b.getProfile()));
            bd.put("authFlowId", b.getAuthFlowId());
            bd.put("boundAt", b.getBoundAt());
            bd.put("refreshedAt", b.getRefreshedAt());
            bd.put("verifiedAt", b.getVerifiedAt());
            out.put("binding", bd);
        }
        if (r != null && r.activeAt(clock.now())) {
            out.put("activeReservation", Map.of(
                "opId", r.getOpId(),
                "kind", r.getKind().name(),
                "flowId", r.getFlowId(),
                "slotDeadline", r.expiresAt()));
        }
        if (profileUnavailable && b != null && b.getStatus() == ProviderAccountPool.BindingStatus.ACTIVE) {
            out.put("profileUnavailable", true);
        }
        return out;
    }

    private Mono<ServerResponse> bindingStart(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            MusicProvider provider = registry.require(p);
            AuthCapability auth = provider.capability(AuthCapability.class)
                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider does not support binding"));
            return guard.requireAuthenticated(req)
                .zipWith(readMapBody(req))
                .flatMap(t -> {
                    var caller = t.getT1();
                    guard.assertExpectedOwner(req, caller);
                    Map<String, Object> body = t.getT2();
                    String flowId = str(body, "flowId");
                    if (flowId == null || flowId.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "flowId is required"));
                    }
                    var flowKind = provider.descriptor().authFlows().stream()
                        .filter(flow -> flow.id().equalsIgnoreCase(flowId))
                        .map(MusicProvider.AuthFlowDescriptor::kind)
                        .findFirst().orElse(null);
                    if (body.containsKey("expectedBindingId") && (flowKind != MusicProvider.AuthFlowKind.COOKIE
                        || !(body.get("expectedBindingId") instanceof String id) || id.isBlank())) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "expectedBindingId must identify an active binding for a Cookie update"));
                    }
                    String serverId = str(body, "serverId");
                    Map<String, String> input = toStringMap(body.get("input"));
                    return enforceUserRateLimit(caller, "bind-start:" + p)
                        .then(resolveServerBaseUrl(provider, serverId))
                        .flatMap(baseUrl -> poolService.reserve(new ReserveRequest(
                                p, caller.ownerKey(), caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS,
                                flowId, serverId, AccountPoolService.DEFAULT_RESERVATION_TTL,
                                flowKind, str(body, "expectedBindingId")), auth)
                            .flatMap(res -> loadExistingDevice(p, caller.ownerKey(), res.reusedDeviceSecretName())
                                .flatMap(devFields -> auth.startReservedAuth(res.opId(), res.slotDeadline(), flowId,
                                    serverId, baseUrl.isEmpty() ? null : baseUrl, input, devFields)
                                    .flatMap(started -> {
                                        String canonicalFlow = started.flowId() == null ? flowId : started.flowId();
                                        Instant upstreamExpiry = started.upstreamExpiresAt();
                                        boolean shorterQr = upstreamExpiry != null && upstreamExpiry.isBefore(res.slotDeadline())
                                            && provider.descriptor().authFlows().stream().anyMatch(flow ->
                                                flow.kind() == MusicProvider.AuthFlowKind.QR && flow.id().equals(canonicalFlow));
                                        Instant deadline = shorterQr ? upstreamExpiry : res.slotDeadline();
                                        Mono<Void> publishExpiry = shorterQr
                                            ? poolService.publishQrExpiry(p, caller.ownerKey(), res.opId(), deadline)
                                            : Mono.empty();
                                        Map<String, String> sessData = new LinkedHashMap<>(started.sessionState());
                                        // 写入归一化后的 canonical flowId（如 mobile -> qq），防止多副本误判无状态流
                                        sessData.put("_flowId", canonicalFlow);
                                        sessData.put("_ownerNodeId", musicNodeId);
                                        sessData.put("_pollState", PollState.WAITING.name());
                                        var meta = new V1SecretStore.SecretMeta(
                                            res.sessionSecretName(), p, "session", caller.ownerKey(),
                                            res.opId(), deadline, true, "login-session");
                                        return secretStore.upsertMutableSession(meta, sessData)
                                            .then(publishExpiry)
                                            .then(poolService.requireActiveReservation(p, caller.ownerKey(), res.opId()))
                                            .then(HttpSupport.okJson(Map.of(
                                                "opId", res.opId(),
                                                "kind", res.kind().name(),
                                                "flowId", canonicalFlow,
                                                "qrKey", started.qrKey() == null ? "" : started.qrKey(),
                                                "qrUrl", started.qrUrl() == null ? "" : started.qrUrl(),
                                                "qrImageDataUrl", started.qrImageDataUrl() == null ? "" : started.qrImageDataUrl(),
                                                "smsSent", started.smsSent(),
                                                "immediateConfirmReady", started.immediateConfirmReady(),
                                                "slotDeadline", deadline,
                                                "message", started.message() == null ? "" : started.message()),
                                                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                                    }))
                                .doOnCancel(() -> AccountPoolService.closeLocalAuthSession(auth, res.opId()))
                                .onErrorResume(err -> {
                                    AccountPoolService.closeLocalAuthSession(auth, res.opId());
                                    return poolService.cancelReservation(p, caller.ownerKey(), res.opId())
                                        .onErrorReturn(false).then(Mono.error(err));
                                })));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    /** 只读轮询（绝不写 Pool；多副本非持有节点仅读共享临时会话进度，不误切流）。 */
    private Mono<ServerResponse> bindingPoll(ServerRequest req) {
        return Mono.defer(() -> {
            String p = req.pathVariable("p");
            MusicProvider provider = registry.require(p);
            AuthCapability auth = provider.capability(AuthCapability.class)
                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider does not support binding"));
            String opId = HttpSupport.singleQueryParam(req, "opId");
            if (opId == null || opId.isBlank()) {
                return HttpSupport.errorResponse(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "opId is required"));
            }
            return guard.requireAuthenticated(req)
                .flatMap(caller -> {
                    guard.assertExpectedOwner(req, caller);
                    return enforceUserRateLimit(caller, "bind-poll:" + p).thenReturn(caller);
                })
                .flatMap(caller -> poolService.getOrCreatePool(p).flatMap(pool -> {
                    Reservation r = pool.getSpec().getReservations().get(caller.ownerKey());
                    if (r == null || !opId.equals(r.getOpId())) {
                        return Mono.error(new MusicException(MusicErrorCode.GONE, "Reservation not found or expired"));
                    }
                    if (!r.activeAt(clock.now())) return expiredBindingPoll(r, auth);

                    return secretStore.read(r.getSessionSecretName(), p, "session", caller.ownerKey())
                        .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "Session secret unavailable")))
                        .flatMap(sec -> {
                            if (!r.activeAt(clock.now())) return expiredBindingPoll(r, auth);
                            String canonicalFlow = sec.fields().getOrDefault("_flowId", r.getFlowId());
                            boolean isStatelessFlow = provider.descriptor().authFlows().stream()
                                .filter(f -> f.id().equals(canonicalFlow))
                                .findFirst().map(MusicProvider.AuthFlowDescriptor::multiReplicaStateless).orElse(false);
                            // 非无状态流（如 QQ MQTT-over-WS）若请求落在非持有副本，仅只读共享进度，绝不中止或切流！
                            if (!isStatelessFlow && r.getOwnerNodeId() != null && !r.getOwnerNodeId().equals(musicNodeId)) {
                                String sharedState = sec.fields().getOrDefault("_pollState", PollState.WAITING.name());
                                return HttpSupport.okJson(Map.of(
                                    "opId", opId,
                                    "flowId", canonicalFlow,
                                    "state", sharedState,
                                    "sharedReplicaRead", true,
                                    "slotDeadline", r.expiresAt()),
                                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                            }
                            return resolveServerBaseUrl(provider, r.getServerId())
                                .flatMap(baseUrl -> loadExistingDevice(p, caller.ownerKey(), r.getReusedDeviceSecretName())
                                    .flatMap(dev -> auth.pollAuth(canonicalFlow, r.getServerId(),
                                        baseUrl.isEmpty() ? null : baseUrl, sec.fields(), dev))
                                    .flatMap(polled -> {
                                        if (!r.activeAt(clock.now())) return expiredBindingPoll(r, auth);
                                        Map<String, String> merged = new LinkedHashMap<>(sec.fields());
                                        merged.put("_pollState", polled.state().name());
                                        merged.putAll(polled.updatedSessionState());
                                        merged.putAll(polled.credentialFields());
                                        Mono<Void> save = (!polled.updatedSessionState().isEmpty()
                                            || !polled.credentialFields().isEmpty()
                                            || !polled.state().name().equals(sec.fields().get("_pollState")))
                                            ? secretStore.upsertMutableSession(new V1SecretStore.SecretMeta(
                                                r.getSessionSecretName(), p, "session", caller.ownerKey(),
                                                r.getOpId(), r.expiresAt(), true, "login-session"), merged)
                                            : Mono.empty();
                                        Map<String, Object> dto = new LinkedHashMap<>();
                                        dto.put("opId", opId);
                                        dto.put("flowId", canonicalFlow);
                                        dto.put("state", polled.state().name());
                                        dto.put("upstreamCode", polled.upstreamCode());
                                        dto.put("upstreamErrorKey", polled.upstreamErrorKey());
                                        dto.put("failureHint", polled.failureHint());
                                        dto.put("message", polled.message());
                                        dto.put("nickname", polled.nickname());
                                        dto.put("avatarUrl", polled.avatarUrl());
                                        dto.put("switchChannelSuggested", polled.switchChannelSuggested());
                                        dto.put("slotDeadline", r.expiresAt());
                                        return save.then(Mono.defer(() -> r.activeAt(clock.now())
                                            ? HttpSupport.okJson(dto, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)
                                            : expiredBindingPoll(r, auth)));
                                    }));
                        });
                }));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> expiredBindingPoll(Reservation reservation, AuthCapability auth) {
        if (musicNodeId.equals(reservation.getOwnerNodeId())) {
            AccountPoolService.closeLocalAuthSession(auth, reservation.getOpId());
        }
        return HttpSupport.okJson(Map.of("opId", reservation.getOpId(), "state", PollState.EXPIRED.name(),
            "slotDeadline", reservation.expiresAt(), "message", "登录会话已过期，请重新发起"),
            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
    }

    private Mono<ServerResponse> bindingConfirm(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            MusicProvider provider = registry.require(p);
            AuthCapability auth = provider.capability(AuthCapability.class)
                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider does not support binding"));
            return guard.requireAuthenticated(req)
                .zipWith(readMapBody(req))
                .flatMap(t -> {
                    var caller = t.getT1();
                    guard.assertExpectedOwner(req, caller);
                    Map<String, Object> body = t.getT2();
                    String opId = str(body, "opId");
                    if (opId == null || opId.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "opId is required"));
                    }
                    Map<String, String> input = toStringMap(body.get("input"));
                    String riskToken = str(body, "riskToken");

                    return enforceUserRateLimit(caller, "bind-confirm:" + p)
                        // Step 0: 若前一次 confirm 已提交但响应丢失，按 opId 幂等回读已提交绑定而非误报 GONE
                        .then(poolService.inspectCommitOutcome(p, caller.ownerKey(), opId, null))
                        .flatMap(outcome -> {
                            if (outcome == AccountPoolService.RecoveryOutcome.ALREADY_COMMITTED) {
                                return poolService.getOrCreatePool(p)
                                    .flatMap(pool -> bindingJsonResponse(provider, pool.getSpec(), caller, opId));
                            }
                            // 按服务端预留的通道判断托管风险，不能由确认请求自行选择或降级。
                            return poolService.getOrCreatePool(p).flatMap(pool -> {
                                Reservation trustedRes = pool.getSpec().getReservations().get(caller.ownerKey());
                                if (trustedRes == null || !opId.equals(trustedRes.getOpId())) {
                                    return Mono.error(new MusicException(MusicErrorCode.GONE, "Reservation not found or expired"));
                                }
                                boolean requireRisk = provider.descriptor().authFlows().stream()
                                    .filter(f -> f.id().equalsIgnoreCase(trustedRes.getFlowId()))
                                    .findFirst()
                                    .map(flow -> flow.requiresUpstreamServer() || flow.kind() == MusicProvider.AuthFlowKind.COOKIE)
                                    .orElse(trustedRes.getServerId() != null && !trustedRes.getServerId().isBlank());
                                if (requireRisk && (riskToken == null || riskToken.isBlank())) {
                                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN,
                                        "Risk acknowledgement token is required for this binding method"));
                                }
                                VerifiedRiskToken verified = (riskToken != null && !riskToken.isBlank())
                                    ? verifyRiskToken(riskToken, p, caller.ownerKey())
                                    : null;
                                // 以已验签 nonce 作为一次性风控令牌去重键（避免原始文本编码变体绕过）
                                String riskHash = verified == null
                                    ? null
                                    : sha256Hex("risk:" + p + ":" + caller.ownerKey() + ":" + verified.nonce());
                                Instant finalRiskExp = verified != null
                                    ? verified.expiresAt()
                                    : clock.now().plus(Duration.ofMinutes(15));

                                // Step 1: 外调前先 CAS 认领 DISPATCHED + attemptId（与一次性风控令牌 nonce 同次认领）
                                return poolService.claimConfirmDispatch(new ClaimConfirmRequest(
                                    p, caller.ownerKey(), opId, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS,
                                    p, riskHash, finalRiskExp, Duration.ofSeconds(45)))
                                    .flatMap(attemptId -> poolService.getOrCreatePool(p).flatMap(freshPool -> {
                                        Reservation res = freshPool.getSpec().getReservations().get(caller.ownerKey());
                                        if (res == null || !opId.equals(res.getOpId())) {
                                            return Mono.error(new MusicException(MusicErrorCode.GONE, "Reservation disappeared"));
                                        }
                                        return secretStore.read(res.getSessionSecretName(), p, "session", caller.ownerKey())
                                            .map(V1SecretStore.DecryptedSecret::fields)
                                            .defaultIfEmpty(Map.of())
                                            .flatMap(sessFields -> loadExistingDevice(p, caller.ownerKey(), res.getReusedDeviceSecretName())
                                                .flatMap(devFields -> resolveServerBaseUrl(provider, res.getServerId())
                                                    .flatMap(baseUrl -> auth.confirmAuth(res.getFlowId(), res.getServerId(),
                                                        baseUrl.isEmpty() ? null : baseUrl, input, sessFields, devFields))))
                                            .flatMap(confirmed -> {
                                                AccountPoolService.checkCredentialUpdate(res,
                                                    freshPool.getSpec().getBindings().get(caller.ownerKey()), confirmed.accountId());
                                                // Step 2: 写入已登记名称的不可变加密 Secret（含 cred 与首次 device）
                                                var credMeta = new V1SecretStore.SecretMeta(
                                                    res.getCandidateCredSecretName(), p, "cred", caller.ownerKey(),
                                                    opId, res.getSlotDeadline(), true, "binding-cred");
                                                Mono<String> writeCred = secretStore.createImmutable(credMeta, confirmed.credentialFields());
                                                Mono<Void> writeDev = (res.getCandidateDeviceSecretName() != null
                                                    && !confirmed.deviceFields().isEmpty())
                                                    ? secretStore.createImmutable(new V1SecretStore.SecretMeta(
                                                        res.getCandidateDeviceSecretName(), p, "device", caller.ownerKey(),
                                                        opId, res.getSlotDeadline(), true, "binding-device"), confirmed.deviceFields()).then()
                                                    : Mono.empty();
                                                return writeCred.flatMap(writeKeyId -> writeDev
                                                    // Step 3 前实时重读用户状态与角色，禁止复用外调前的过期权限快照
                                                    .then(guard.requireAuthenticated(req))
                                                    .flatMap(liveCaller -> {
                                                        if (!caller.ownerKey().equals(liveCaller.ownerKey())) {
                                                            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Caller identity changed"));
                                                        }
                                                        ProfileSummary ps = new ProfileSummary();
                                                        ps.setNickname(confirmed.profile().nickname());
                                                        ps.setAvatarUrl(confirmed.profile().avatarUrl());
                                                        return poolService.commit(new CommitRequest(
                                                            p, liveCaller.ownerKey(), opId, attemptId, writeKeyId,
                                                            liveCaller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS,
                                                            confirmed.accountId(), ps));
                                                    }));
                                            })
                                            .flatMap(committed -> (notifications == null
                                                    ? Mono.empty()
                                                    : notifications.ensureSubscribed(caller.username()).onErrorComplete())
                                                .then(poolService.getOrCreatePool(p))
                                                .flatMap(updatedPool -> bindingJsonResponse(provider, updatedPool.getSpec(), caller, opId)));
                                    }));
                            });
                        });
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> bindingCancel(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            var auth = registry.require(p).capability(AuthCapability.class).orElse(null);
            return guard.requireAuthenticated(req)
                .zipWith(readMapBody(req))
                .flatMap(t -> {
                    var caller = t.getT1();
                    guard.assertExpectedOwner(req, caller);
                    if (!(t.getT2().get("opId") instanceof String opId) || opId.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "opId is required"));
                    }
                    return poolService.cancelReservation(p, caller.ownerKey(), opId, auth)
                        .flatMap(ok -> HttpSupport.okJson(Map.of("canceled", ok, "opId", opId),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    /** 普通 UC 解绑：body 必填 {@code expectedBindingId}，防止旧重试误删后来换绑的新账号。 */
    private Mono<ServerResponse> bindingUnbind(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            registry.require(p);
            return guard.requireAuthenticated(req)
                .zipWith(readMapBody(req))
                .flatMap(t -> {
                    String expectedBindingId = str(t.getT2(), "expectedBindingId");
                    if (expectedBindingId == null || expectedBindingId.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                            "expectedBindingId is required"));
                    }
                    boolean retainDevice = !Boolean.FALSE.equals(t.getT2().get("retainDevice"));
                    var caller = t.getT1();
                    // 解绑前尽力通知上游登出（如 fnOS /user/logout），失败不阻断本地撤权销毁
                    Mono<Void> bestEffortLogout = access.resolvePersonal(p, caller, false)
                        .filter(auth -> expectedBindingId.equals(auth.callerContext().bindingId()))
                        .flatMap(auth -> auth.provider().capability(AuthCapability.class)
                            .map(cap -> cap.logoutUpstream(auth.callerContext()).timeout(Duration.ofSeconds(3)))
                            .orElseGet(Mono::empty))
                        .onErrorComplete();
                    return bestEffortLogout
                        .then(poolService.unbindSelf(p, caller.ownerKey(), expectedBindingId, retainDevice))
                        .flatMap(ok -> ok
                            ? HttpSupport.okJson(Map.of("unbound", true, "bindingId", expectedBindingId),
                                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)
                            : Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                                "expectedBindingId does not match current binding")));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> bindingRiskAck(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            registry.require(p);
            return guard.requireAuthenticated(req)
                .flatMap(c -> {
                    Instant exp = clock.now().plus(Duration.ofMinutes(10));
                    String signedToken = issueRiskToken(p, c.ownerKey(), exp);
                    return HttpSupport.okJson(Map.of(
                        "provider", p,
                        "riskToken", signedToken,
                        "expiresAt", exp),
                        HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> resetDevice(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            registry.require(p);
            return guard.requireAuthenticated(req)
                .flatMap(c -> poolService.clearRetainedDevice(p, c.ownerKey()))
                .flatMap(cleared -> HttpSupport.okJson(Map.of("cleared", cleared),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> meRead(ServerRequest req) {
        String view = req.pathVariable("view");
        boolean boundServerView = BOUND_SERVER_VIEWS.contains(view);
        return Mono.defer(() -> {
            String p = req.pathVariable("p");
            return resolveLibraryCaller(req, p, false, boundServerView, boundServerView)
                .flatMap(auth -> personalJson(readLibraryView(req, p, auth)
                    .onErrorResume(MusicException.class, error -> {
                        if (error.errorCode() != MusicErrorCode.REBIND_REQUIRED || "profile".equals(view)) {
                            return Mono.error(error);
                        }
                        return profiles.markRejectedIfNonRefreshable(auth).onErrorComplete()
                            .then(Mono.error(error));
                    })));
        }).onErrorResume(error -> libraryError(error, boundServerView));
    }

    private Mono<?> readLibraryView(ServerRequest req, String provider, MusicAccessService.AuthorizedContext auth) {
        var ctx = auth.callerContext();
        int offset = HttpSupport.intQueryParam(req, "offset", 0, 0, 10_000);
        int limit = HttpSupport.intQueryParam(req, "limit", 50, 1, 200);
        boolean paginationRequested = req.queryParams().containsKey("offset") || req.queryParams().containsKey("limit");
        return switch (req.pathVariable("view")) {
            case "profile" -> profiles.read(req, auth);
            case "playlists" -> paginationRequested
                ? auth.operation(Operation.USER_PLAYLIST_PAGE, LibraryReadCapability.class).getUserPlaylistPage(ctx, offset, limit)
                    .map(page -> pageBody(page.map(playlist -> access.withCoverUrl(auth, playlist))))
                : auth.operation(Operation.USER_PLAYLISTS, LibraryReadCapability.class).getUserPlaylists(ctx)
                    .map(items -> Map.of("items", items.stream().map(playlist -> access.withCoverUrl(auth, playlist)).toList()));
            case "likes" -> auth.operation(Operation.LIKED_TRACK_IDS, LibraryReadCapability.class).getLikedTracks(ctx);
            case "liked-count" -> auth.operation(Operation.LIKED_TRACK_COUNT, LibraryReadCapability.class)
                .getLikedTrackCount(ctx).map(count -> Map.of("count", count));
            case "like-status" -> auth.operation(Operation.TRACK_LIKE_STATUS, LibraryReadCapability.class)
                .areTracksLiked(ctx, HttpSupport.idQueryParams(req, "id", 100)).map(states -> Map.of("states", states));
            case "albums" -> auth.operation(Operation.SAVED_ALBUMS, LibraryReadCapability.class).getSavedAlbumPage(ctx, offset, limit)
                .map(page -> pageBody(page.map(album -> access.withCoverUrl(auth, album))));
            case "bound-server" -> auth.operation(Operation.BOUND_SERVER_PROFILE, LibraryReadCapability.class)
                .getBoundServerProfile(ctx);
            case "bound-albums" -> auth.operation(Operation.BOUND_ALBUMS, LibraryReadCapability.class)
                .getBoundAlbums(ctx, offset, limit).map(page -> pageBody(page.map(album -> access.withCoverUrl(auth, album))));
            case "bound-artists" -> auth.operation(Operation.BOUND_ARTISTS, LibraryReadCapability.class)
                .getBoundArtists(ctx, offset, limit).map(page -> pageBody(page.map(artist -> access.withCoverUrl(auth, artist))));
            case "bound-random-tracks" -> auth.operation(Operation.BOUND_RANDOM_TRACKS, LibraryReadCapability.class)
                .getBoundRandomTracks(ctx, limit).map(items -> trackItems(auth, items));
            case "subscription-status" -> subscriptionStatus(req, auth);
            case "recent" -> auth.operation(Operation.RECENT_TRACKS, LibraryReadCapability.class)
                .getRecentTracks(ctx, limit).map(items -> trackItems(auth, items));
            case "cloud" -> auth.operation(Operation.CLOUD_COLLECTION, LibraryReadCapability.class).getCloudCollection(ctx)
                .map(item -> Map.of("item", access.withCoverUrl(auth, item))).defaultIfEmpty(Map.of());
            case "cloud-tracks" -> auth.operation(Operation.CLOUD_TRACKS, LibraryReadCapability.class)
                .getCloudTracks(ctx, offset, limit)
                .map(page -> pageBody(page.map(track -> cloudTrack(auth, track))));
            case "listening-ranks" -> auth.operation(Operation.LISTENING_RANK_COLLECTIONS, LibraryReadCapability.class)
                .getListeningRankCollections(ctx).map(items -> Map.of("items",
                    items.stream().map(item -> access.withCoverUrl(auth, item)).toList()));
            case "listening-rank-tracks" -> auth.operation(Operation.LISTENING_RANK_TRACKS, LibraryReadCapability.class)
                .getListeningRankTracks(ctx, listeningRankRange(req), offset, limit)
                .map(page -> pageBody(page.map(track -> access.withCoverUrl(auth, track))));
            case "recommendations" -> auth.operation(Operation.DAILY_TRACKS, RecommendationCapability.class)
                .getDailyTracks(ctx, HttpSupport.booleanQueryParam(req, "refresh")).map(items -> trackItems(auth, items));
            case "recommended-collections" -> auth.operation(Operation.RECOMMENDED_COLLECTIONS, RecommendationCapability.class)
                .getRecommendedCollections(ctx, limit)
                .map(items -> Map.of("items", items.stream().map(playlist -> access.withCoverUrl(auth, playlist)).toList()));
            case "history-entries" -> auth.operation(Operation.HISTORY_ENTRIES, RecommendationCapability.class)
                .getHistoryEntries(ctx).map(items -> Map.of("items", items));
            case "history-tracks" -> auth.operation(Operation.HISTORY_TRACKS, RecommendationCapability.class)
                .getHistoryTracks(ctx, HttpSupport.textQueryParam(req, "entryId", 400, true)).map(items -> trackItems(auth, items));
            case "personal-fm" -> auth.operation(Operation.PERSONAL_FM, RecommendationCapability.class)
                .getPersonalFm(ctx, new PersonalFmRequest(HttpSupport.textQueryParam(req, "mode", 100, false),
                    HttpSupport.textQueryParam(req, "submode", 100, false),
                    HttpSupport.textQueryParam(req, "station", 100, false)))
                .map(items -> trackItems(auth, items));
            case "personal-fm-catalog" -> auth.operation(Operation.PERSONAL_FM_CATALOG, RecommendationCapability.class)
                .getPersonalFmCatalog(ctx, HttpSupport.textQueryParam(req, "station", 100, false));
            case "daily-style-groups" -> auth.operation(Operation.DAILY_STYLE_GROUPS, RecommendationCapability.class)
                .getDailyStyleGroups(ctx).map(items -> Map.of("items", items));
            case "daily-style-tracks" -> auth.operation(Operation.DAILY_STYLE_TRACKS, RecommendationCapability.class)
                .getDailyStyleTracks(ctx)
                .map(result -> new DailyStyleTracks(result.songs().stream().map(track -> access.withCoverUrl(auth, track)).toList(),
                    result.selection()));
            case "recommendation-preferences" -> auth.operation(Operation.RECOMMENDATION_PREFERENCES, RecommendationCapability.class)
                .getRecommendationPreferences(ctx);
            default -> Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown library view"));
        };
    }

    private Mono<Map<String, Boolean>> subscriptionStatus(ServerRequest req, MusicAccessService.AuthorizedContext auth) {
        String value = HttpSupport.textQueryParam(req, "kind", 10, true);
        ResourceKind kind = switch (value) {
            case "album" -> ResourceKind.ALBUM;
            case "playlist" -> ResourceKind.PLAYLIST;
            default -> throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "kind must be album or playlist");
        };
        Operation op = kind == ResourceKind.ALBUM ? Operation.ALBUM_SUBSCRIPTION_STATUS : Operation.PLAYLIST_SUBSCRIPTION_STATUS;
        return auth.operation(op, LibraryReadCapability.class)
            .getSubscriptionStatus(auth.callerContext(), kind, HttpSupport.textQueryParam(req, "itemId", 400, true))
            .map(subscribed -> Map.of("subscribed", subscribed));
    }

    private static ListeningRankRange listeningRankRange(ServerRequest req) {
        return switch (HttpSupport.textQueryParam(req, "range", 4, true)) {
            case "week" -> ListeningRankRange.WEEK;
            case "all" -> ListeningRankRange.ALL;
            default -> throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "range must be week or all");
        };
    }

    private Track cloudTrack(MusicAccessService.AuthorizedContext auth, Track track) {
        var ref = track.ref();
        if (ref == null || ref.kind() != ResourceKind.CLOUD_TRACK && ref.kind() != ResourceKind.TRACK
            || !auth.provider().descriptor().id().equals(ref.provider())
            || !Objects.equals(auth.callerContext().serverId(), ref.serverId())) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Provider returned an invalid cloud track reference");
        }
        return access.withCoverUrl(auth, track);
    }

    private Map<String, List<Track>> trackItems(MusicAccessService.AuthorizedContext auth, List<Track> items) {
        return Map.of("items", items.stream().map(track -> access.withCoverUrl(auth, track)).toList());
    }

    private static Map<String, Object> pageBody(PageResult<?> page) {
        var result = new LinkedHashMap<String, Object>();
        result.put("items", page.items());
        result.put("offset", page.offset());
        result.put("limit", page.limit());
        result.put("hasMore", page.hasMore());
        Integer next = page.nextOffset();
        if (page.hasMore()) {
            if (next == null) next = page.offset() + page.items().size();
            if (next <= page.offset()) {
                throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Provider returned a non-advancing page");
            }
        }
        if (next != null) result.put("nextOffset", next);
        if (page.total() >= 0) result.put("total", page.total());
        return result;
    }

    private Mono<ServerResponse> meWrite(ServerRequest req) {
        String action = req.pathVariable("action");
        HttpMethod method = req.method();
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            if (!WRITE_MUTATIONS.contains(action)) {
                return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown library mutation"));
            }
            if ((HttpMethod.PUT.equals(method) && !PUT_COMPATIBLE_MUTATIONS.contains(action))
                || (HttpMethod.DELETE.equals(method) && POST_ONLY_MUTATIONS.contains(action))) {
                return methodNotAllowed(action);
            }
            String p = req.pathVariable("p");
            return readMapBody(req).flatMap(body -> {
                LibraryWrite write = libraryWrite(action, method, body, registry.require(p));
                return resolveLibraryCaller(req, p, true, write.serverRequired(), write.bindingRequired())
                    .flatMap(auth -> personalJson(writeLibrary(auth, write)
                        .onErrorResume(MusicException.class, error -> {
                            if (error.errorCode() != MusicErrorCode.REBIND_REQUIRED) {
                                return Mono.error(error);
                            }
                            return profiles.markRejectedIfNonRefreshable(auth).onErrorComplete()
                                .then(Mono.error(error));
                        })));
            });
        }).onErrorResume(error -> libraryError(error, true));
    }

    /**
     * 按“实际动作”一次性确定必填参数与位置删除所需的原行版本信息，供入口校验和写分支共用；
     * 校验先于身份与限流，因此缺少 {@code serverId}/{@code expectedBindingId} 时不会因登录状态不同而改变错误优先级。
     */
    private static LibraryWrite libraryWrite(String action, HttpMethod method, Map<String, Object> body, MusicProvider provider) {
        boolean deleting = HttpMethod.DELETE.equals(method);
        boolean nas = provider.descriptor().serverModel() == MusicProvider.ServerModel.ADMIN_MANAGED_SERVER;
        boolean serverRequired = false;
        boolean bindingRequired = false;
        List<Integer> indices = List.of();
        List<String> rowIds = List.of();
        String revision = null;
        if ("playlist-rename".equals(action)) {
            serverRequired = nas;
            bindingRequired = nas;
        } else if ("playlist-tracks".equals(action) && deleting) {
            List<String> trackIds = toStringList(body.get("trackIds"));
            indices = playlistIndices(body, trackIds.size());
            rowIds = playlistRowIds(body, indices);
            revision = body.containsKey("expectedPlaylistRevision") ? bodyText(body, "expectedPlaylistRevision", 400) : null;
            if (revision != null && indices.isEmpty()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "expectedPlaylistRevision requires playlist indices");
            }
            serverRequired = nas && !indices.isEmpty();
            bindingRequired = serverRequired || !rowIds.isEmpty();
        }
        return new LibraryWrite(action, method, body, serverRequired, bindingRequired, indices, rowIds, revision);
    }

    private Mono<?> writeLibrary(MusicAccessService.AuthorizedContext auth, LibraryWrite write) {
        var ctx = auth.callerContext();
        Map<String, Object> body = write.body();
        String action = write.action();
        boolean deleting = write.deleting();
        return switch (action) {
            case "like" -> done(auth.operation(Operation.TRACK_LIKE, LibraryWriteCapability.class)
                .setTrackLiked(ctx, requireStr(body, "trackId"), !deleting));
            case "playlist" -> deleting
                ? done(auth.operation(Operation.PLAYLIST_DELETE, LibraryWriteCapability.class)
                    .deletePlaylist(ctx, requireStr(body, "playlistId")))
                : auth.operation(Operation.PLAYLIST_CREATE, LibraryWriteCapability.class)
                    .createPlaylist(ctx, requireStr(body, "title"), Boolean.TRUE.equals(body.get("isPrivate")))
                    .map(playlist -> access.withCoverUrl(auth, playlist));
            case "playlist-rename" -> {
                var ref = ResourceRefCodec.decode(bodyText(body, "playlistRef", ResourceRefCodec.MAX_ENCODED_CHARS));
                if (ref.kind() != ResourceKind.PLAYLIST || !ref.provider().equals(auth.provider().descriptor().id())
                    || !Objects.equals(ctx.serverId(), ref.serverId())) {
                    throw new MusicException(MusicErrorCode.FORBIDDEN, "Playlist must belong to the bound server");
                }
                yield auth.operation(Operation.PLAYLIST_RENAME, LibraryWriteCapability.class)
                    .renamePlaylist(ctx, ref.itemId(), bodyText(body, "title", 400))
                    .map(playlist -> access.withCoverUrl(auth, playlist));
            }
            case "playlist-tracks" -> {
                String pid = requireStr(body, "playlistId");
                List<String> trackIds = toStringList(body.get("trackIds"));
                if (!deleting) {
                    yield done(auth.operation(Operation.PLAYLIST_ADD_TRACKS, LibraryWriteCapability.class)
                        .addTracksToPlaylist(ctx, pid, trackIds));
                }
                yield done(auth.operation(Operation.PLAYLIST_REMOVE_TRACKS, LibraryWriteCapability.class)
                    .removeTracksFromPlaylist(ctx, pid, trackIds, write.indices(), write.revision(), write.rowIds()));
            }
            case "subscribe" -> done(auth.operation(Operation.PLAYLIST_SUBSCRIBE, LibraryWriteCapability.class)
                .setPlaylistSubscribed(ctx, requireStr(body, "playlistId"), !deleting));
            case "subscribe-album" -> done(auth.operation(Operation.ALBUM_SUBSCRIBE, LibraryWriteCapability.class)
                .setAlbumSubscribed(ctx, bodyText(body, "albumId", 400), !deleting));
            case "dislike-daily-track" -> auth.operation(Operation.DAILY_DISLIKE, RecommendationCapability.class)
                .dislikeDailyTrack(ctx, bodyText(body, "trackId", 400))
                .map(result -> new DailyDislikeResult(access.withCoverUrl(auth, result.replacement()),
                    result.limitReached(), result.removed()));
            case "daily-style" -> done(auth.operation(Operation.DAILY_STYLE_SAVE, RecommendationCapability.class)
                .setDailyStyle(ctx, dailyStyleSelection(body)));
            case "recommendation-preferences" -> auth.operation(Operation.RECOMMENDATION_PREFERENCES_SAVE, RecommendationCapability.class)
                .saveRecommendationPreferences(ctx, preferenceChanges(body));
            case "playback-report" -> done(auth.operation(Operation.PLAYBACK_REPORT, TrackEnrichmentCapability.class)
                .reportPlayback(ctx, bodyText(body, "trackId", 400), playbackReport(body)));
            default -> Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown library mutation"));
        };
    }

    /** 一次写入的动作范围：入口按它声明必填参数，写分支直接复用解析结果，避免重复解析和丢弃校验。 */
    private record LibraryWrite(
        String action,
        HttpMethod method,
        Map<String, Object> body,
        boolean serverRequired,
        boolean bindingRequired,
        List<Integer> indices,
        List<String> rowIds,
        String revision
    ) {
        boolean deleting() {
            return HttpMethod.DELETE.equals(method);
        }
    }

    private static Mono<ServerResponse> methodNotAllowed(String action) {
        String allowed = POST_ONLY_MUTATIONS.contains(action) ? "POST" : "POST, DELETE";
        return ServerResponse.status(HttpStatus.METHOD_NOT_ALLOWED)
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.ALLOW, allowed)
            .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)
            .bodyValue(Map.of("error", "method_not_allowed", "message", "Allowed methods for " + action + ": " + allowed));
    }

    private Mono<MusicAccessService.AuthorizedContext> resolveLibraryCaller(
        ServerRequest req, String provider, boolean write, boolean serverRequired, boolean bindingRequired
    ) {
        String serverId = HttpSupport.textQueryParam(req, "serverId", 100, serverRequired);
        String expectedBindingId = HttpSupport.textQueryParam(req, "expectedBindingId", 200, bindingRequired);
        return guard.requireAuthenticated(req)
            .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
            .flatMap(caller -> enforceUserRateLimit(caller, (write ? "me-write:" : "me:") + provider).thenReturn(caller))
            .flatMap(caller -> access.resolvePersonal(provider, serverId, expectedBindingId, caller, write));
    }

    private static Mono<ServerResponse> libraryError(Throwable error, boolean boundServer) {
        return boundServer ? HttpSupport.handleError(error, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)
            : HttpSupport.handleError(error);
    }

    private static Mono<ServerResponse> personalJson(Mono<?> data) {
        return HttpSupport.requireResponse(data).flatMap(result ->
            HttpSupport.okJson(result, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
    }

    private static Mono<Map<String, Boolean>> done(Mono<Void> operation) {
        return operation.thenReturn(Map.of("ok", true));
    }

    private static String bodyText(Map<String, Object> body, String field, int maxBytes) {
        return HttpSupport.requireText(body.get(field) instanceof String value ? value : null, field, maxBytes);
    }

    private static DailyStyleSelection dailyStyleSelection(Map<String, Object> body) {
        if (!(body.get("tagIds") instanceof List<?> tags) || tags.size() > 50) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid tagIds list");
        }
        return new DailyStyleSelection(bodyText(body, "groupId", 100), tags.stream()
            .map(tag -> HttpSupport.requireText(tag instanceof String id ? id : null, "tagId", 100))
            .toList());
    }

    private static RecommendationPreferenceChanges preferenceChanges(Map<String, Object> body) {
        if (body.isEmpty() || body.size() > 50) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid preference changes");
        }
        Map<String, String> choices = new LinkedHashMap<>();
        Map<String, Double> ratios = new LinkedHashMap<>();
        body.forEach((key, value) -> {
            HttpSupport.requireText(key, "preference key", 100);
            if (value instanceof String text) {
                choices.put(key, HttpSupport.requireText(text, "preference choice", 200));
            } else if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
                ratios.put(key, number.doubleValue());
            } else {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Preference values must be strings or finite numbers");
            }
        });
        return new RecommendationPreferenceChanges(choices, ratios);
    }

    private static PlaybackReport playbackReport(Map<String, Object> body) {
        double played = positiveSeconds(body.get("playedSeconds"), "playedSeconds");
        Double total = body.get("totalSeconds") == null ? null : positiveSeconds(body.get("totalSeconds"), "totalSeconds");
        if (total != null && played > total) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "playedSeconds exceeds totalSeconds");
        }
        return new PlaybackReport(played, total, body.get("quality") == null ? null : bodyText(body, "quality", 30));
    }

    private static double positiveSeconds(Object value, String field) {
        if (value instanceof Number number) {
            double seconds = number.doubleValue();
            if (Double.isFinite(seconds) && seconds > 0) return seconds;
        }
        throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, field + " must be a positive number");
    }

    private Mono<String> resolveServerBaseUrl(MusicProvider provider, String serverId) {
        if (provider.descriptor().serverModel() == MusicProvider.ServerModel.FIXED_UPSTREAM) {
            return Mono.just("");
        }
        if (serverId == null || serverId.isBlank()) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "serverId is required for NAS provider"));
        }
        return client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
            .filter(d -> d.getSpec() != null && !d.getSpec().isRetired()
                && provider.descriptor().id().equals(d.getSpec().getProviderId()))
            .map(d -> d.getSpec().getBaseUrl())
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "Unknown or retired serverId")));
    }

    private Mono<Map<String, String>> loadExistingDevice(String providerId, String ownerKey, String deviceSecretName) {
        if (deviceSecretName == null || deviceSecretName.isBlank()) return Mono.just(Map.of());
        return secretStore.read(deviceSecretName, providerId, "device", ownerKey)
            .map(V1SecretStore.DecryptedSecret::fields)
            .defaultIfEmpty(Map.of());
    }

    private static Mono<Map<String, Object>> readMapBody(ServerRequest req) {
        return req.bodyToMono(MAP_TYPE).defaultIfEmpty(Map.of());
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static String requireStr(Map<String, Object> m, String k) {
        String v = str(m, k);
        if (v == null || v.isBlank()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Missing required field: " + k);
        }
        return v.trim();
    }

    private static Map<String, String> toStringMap(Object o) {
        if (!(o instanceof Map<?, ?> raw)) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> {
            if (k != null && v != null) out.put(String.valueOf(k), String.valueOf(v));
        });
        return out;
    }

    private static List<String> toStringList(Object o) {
        if (!(o instanceof List<?> raw)) return List.of();
        return raw.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList();
    }

    private static List<Integer> playlistIndices(Map<String, Object> body, int trackIdCount) {
        if (!body.containsKey("indices")) return List.of();
        if (!(body.get("indices") instanceof List<?> indices)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "indices must be an array");
        }
        if (!(body.get("trackIds") instanceof List<?> ids) || indices.size() != ids.size() || indices.size() != trackIdCount) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist track IDs and indices must have the same number of rows");
        }
        return indices.stream().map(value -> {
            if (!(value instanceof Integer index) || index < 0) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist indices must be non-negative 32-bit integers");
            }
            return index;
        }).toList();
    }

    private static List<String> playlistRowIds(Map<String, Object> body, List<Integer> indices) {
        if (!body.containsKey("expectedPlaylistRowIds")) return List.of();
        if (!(body.get("expectedPlaylistRowIds") instanceof List<?> ids) || indices.isEmpty() || ids.size() != indices.size()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Playlist row IDs must match the selected indices");
        }
        return ids.stream().map(id -> HttpSupport.requireText(id instanceof String value ? value : null,
            "expectedPlaylistRowId", 128)).toList();
    }

    private Mono<Void> enforceUserRateLimit(RequestGuard.ResolvedCaller caller, String bucket) {
        if (settings == null || limiter == null) return Mono.empty();
        return settings.network().flatMap(net -> {
            if (!limiter.tryAcquire("uc:" + bucket + ":" + caller.ownerKey(), net.rateLimitUserPerMinute())) {
                return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "User rate limit exceeded"));
            }
            return Mono.empty();
        });
    }

    private Mono<Void> enforceLibraryRateLimit(RequestGuard.ResolvedCaller caller, boolean write) {
        if (settings == null || limiter == null) return Mono.empty();
        return settings.network().flatMap(net -> {
            int limit = write ? Math.min(60, net.rateLimitUserPerMinute()) : net.rateLimitUserPerMinute();
            String key = (write ? "uc:lib-write:" : "uc:lib-read:") + caller.ownerKey();
            if (!limiter.tryAcquire(key, limit)) {
                return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "User rate limit exceeded"));
            }
            return Mono.empty();
        });
    }

    // ---------- 个人资料库云端分片路由处理 ----------

    private Mono<ServerResponse> libraryStatus(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
            .flatMap(caller -> enforceLibraryRateLimit(caller, false)
                .then(libraryService.getStatus(caller)))
            .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getLibraryManifest(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
            .flatMap(caller -> enforceLibraryRateLimit(caller, false)
                .then(libraryService.getManifest(caller)))
            .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putLibraryManifest(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(UserLibraryService.readBoundedJsonObject(req, UserLibraryService.MAX_BODY_BYTES))
                    .flatMap(body -> libraryService.putManifest(caller, body)))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> deleteLibraryManifest(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(libraryService.deleteAll(caller, HttpSupport.expectedRevision(req))))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getLibraryPlaylist(ServerRequest req) {
        return Mono.defer(() -> {
            String id = req.pathVariable("id");
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, false)
                    .then(libraryService.getPlaylist(caller, id)))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putLibraryPlaylist(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String id = req.pathVariable("id");
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(UserLibraryService.readBoundedJsonObject(req, UserLibraryService.MAX_BODY_BYTES))
                    .flatMap(body -> libraryService.putPlaylist(caller, id, body)))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> deleteLibraryPlaylist(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String id = req.pathVariable("id");
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(libraryService.deletePlaylist(caller, id, HttpSupport.expectedRevision(req))))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getLibraryScratchpad(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
            .flatMap(caller -> enforceLibraryRateLimit(caller, false)
                .then(libraryService.getScratchpad(caller)))
            .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putLibraryScratchpad(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(UserLibraryService.readBoundedJsonObject(req, UserLibraryService.MAX_BODY_BYTES))
                    .flatMap(body -> libraryService.putScratchpad(caller, body)))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> deleteLibraryScratchpad(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(libraryService.deleteScratchpad(caller, HttpSupport.expectedRevision(req))))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getLibraryNotes(ServerRequest req) {
        return Mono.defer(() -> {
            String shard = req.pathVariable("shard");
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, false)
                    .then(libraryService.getNotes(caller, shard)))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putLibraryNotes(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String shard = req.pathVariable("shard");
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(UserLibraryService.readBoundedJsonObject(req, UserLibraryService.MAX_BODY_BYTES))
                    .flatMap(body -> libraryService.putNotes(caller, shard, body)))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> deleteLibraryNotes(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String shard = req.pathVariable("shard");
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceLibraryRateLimit(caller, true)
                    .then(libraryService.deleteNotes(caller, shard, HttpSupport.expectedRevision(req))))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> bindingJsonResponse(
        MusicProvider provider,
        ProviderAccountPool.Spec spec,
        RequestGuard.ResolvedCaller caller,
        String opId
    ) {
        // 旧操作仍可能留在提交记录中。初次确认和超时重试都只能返回本次操作创建的绑定。
        Binding b = spec.getBindings().get(caller.ownerKey());
        if (b == null) {
            return Mono.error(new MusicException(MusicErrorCode.GONE, "Committed binding no longer active"));
        }
        if (!opId.equals(b.getLastCommitOpId())) {
            return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Committed binding has been replaced"));
        }
        return HttpSupport.okJson(Map.of(
            "bindingId", b.getBindingId(),
            "provider", provider.descriptor().id(),
            "accountId", b.getAccountId(),
            "serverId", b.getServerId() == null ? "" : b.getServerId(),
            "status", b.getStatus().name(),
            "profile", access.withProxiedProfileAvatar(
                provider, spec, caller.ownerKey(), caller.roles(), b.getProfile()),
            "boundAt", b.getBoundAt()),
            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
    }

    private record VerifiedRiskToken(String nonce, Instant expiresAt) {
    }

    private String issueRiskToken(String providerId, String ownerKey, Instant expiresAt) {
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String body = providerId + "|" + ownerKey + "|" + expiresAt.getEpochSecond() + "|" + nonce;
        String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(StandardCharsets.UTF_8));
        String sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(hmacSha256(payloadB64));
        return payloadB64 + "." + sigB64;
    }

    private VerifiedRiskToken verifyRiskToken(String token, String expectedProvider, String expectedOwnerKey) {
        int dot = token.indexOf('.');
        if (dot <= 0 || dot != token.lastIndexOf('.') || dot == token.length() - 1) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid risk acknowledgement token");
        }
        String payloadB64 = token.substring(0, dot);
        String sigB64 = token.substring(dot + 1);
        byte[] expectedSig = hmacSha256(payloadB64);
        final byte[] actualSig;
        try {
            actualSig = Base64.getUrlDecoder().decode(sigB64);
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Malformed risk token signature", e);
        }
        if (!MessageDigest.isEqual(expectedSig, actualSig)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Risk token signature mismatch");
        }
        String body = new String(Base64.getUrlDecoder().decode(payloadB64), StandardCharsets.UTF_8);
        String[] parts = body.split("\\|", 4);
        if (parts.length != 4 || !expectedProvider.equals(parts[0]) || !expectedOwnerKey.equals(parts[1])
            || !parts[3].matches("^[0-9a-f]{32}$")) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Risk token scope mismatch");
        }
        long expSec;
        try {
            expSec = Long.parseLong(parts[2]);
        } catch (NumberFormatException e) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid risk token expiry", e);
        }
        Instant exp = Instant.ofEpochSecond(expSec);
        if (!clock.now().isBefore(exp)) {
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "Risk token expired; please confirm again");
        }
        return new VerifiedRiskToken(parts[3], exp);
    }

    private byte[] hmacSha256(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(riskTokenHmacKey, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256Hex(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
