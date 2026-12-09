package cn.sky.music.app;

import static cn.sky.music.app.OpenApiSupport.jsonBody;
import static cn.sky.music.app.OpenApiSupport.okJson;
import static cn.sky.music.app.OpenApiSupport.pathParam;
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
import cn.sky.music.spi.model.AuthModels.PollState;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.domain.Sort;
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
 * 严格遵循 Halo v2.27.0 4 段无重叠路由规范：已移除裸 {@code GET/DELETE /providers/{p}/binding}，
 * 全部统一为 {@code /providers/{p}/binding/{status,start,poll,confirm,cancel,unbind,risk-ack,reset-device}}。
 */
@Component
public class MusicUcEndpoint implements CustomEndpoint {

    private static final String TAG = "uc.api.music.5ee.net/v1alpha1/MusicUc";
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};
    private static final HexFormat HEX = HexFormat.of();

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
            new UserLibraryService(client, registry, access, settings, clock));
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
        UserLibraryService libraryService
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.secretStore = secretStore;
        this.client = client;
        this.access = access;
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
                pathParam(b.operationId("GetUcBindingStatus").tag(TAG).description("读取当前用户在该音源的绑定与占位状态"), "p", "音源 ID"),
                MusicApiDtos.UcBindingStatusView.class))
            .POST("/providers/{p}/binding/start", this::bindingStart, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("StartUcBinding").tag(TAG).description("申请占位并发起绑号流程"), "p", "音源 ID")),
                    MusicApiDtos.UcBindingStartRequest.class, true),
                MusicApiDtos.UcBindingStartView.class))
            .GET("/providers/{p}/binding/poll", this::bindingPoll, b -> okJson(
                queryParam(pathParam(b.operationId("PollUcBinding").tag(TAG).description("只读轮询扫码状态"), "p", "音源 ID"),
                    "opId", true, "绑号操作 ID"),
                MusicApiDtos.UcBindingPollView.class))
            .POST("/providers/{p}/binding/confirm", this::bindingConfirm, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("ConfirmUcBinding").tag(TAG).description("确认并原子提交账号绑定"), "p", "音源 ID")),
                    MusicApiDtos.UcBindingConfirmRequest.class, true),
                MusicApiDtos.UcBindingConfirmView.class))
            .POST("/providers/{p}/binding/cancel", this::bindingCancel, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("CancelUcBinding").tag(TAG).description("取消当前绑号占位"), "p", "音源 ID")),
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
            .GET("/providers/{p}/me/{view}", this::meRead, b -> okJson(
                queryIntParam(queryIntParam(pathParam(pathParam(b.operationId("GetUcLibraryView").tag(TAG).description("读取个人曲库视图"),
                    "p", "音源 ID"), "view", "profile|playlists|likes|albums|recent|recommendations"),
                    "offset", false, "分页偏移"), "limit", false, "分页大小"),
                Map.class))
            .POST("/providers/{p}/me/{action}", this::meWrite, b -> okJson(
                jsonBody(writeHeader(pathParam(pathParam(b.operationId("CreateUcLibraryMutation").tag(TAG).description("个人曲库写操作（POST）"),
                    "p", "音源 ID"), "action", "写操作名")), Map.class, false),
                Map.class))
            .PUT("/providers/{p}/me/{action}", this::meWrite, b -> okJson(
                jsonBody(writeHeader(pathParam(pathParam(b.operationId("UpdateUcLibraryMutation").tag(TAG).description("个人曲库写操作（PUT）"),
                    "p", "音源 ID"), "action", "写操作名")), Map.class, false),
                Map.class))
            .DELETE("/providers/{p}/me/{action}", this::meWrite, b -> okJson(
                jsonBody(writeHeader(pathParam(pathParam(b.operationId("DeleteUcLibraryMutation").tag(TAG).description("个人曲库写操作（DELETE）"),
                    "p", "音源 ID"), "action", "写操作名")), Map.class, false),
                Map.class))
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
                writeHeader(b.operationId("DeleteUcLibraryAll").tag(TAG).description("自助清空当前用户的全部云端资料库分片（即使权限被撤回仍允许）")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .GET("/library/playlists/{id}/doc", this::getLibraryPlaylist, b -> okJson(
                pathParam(b.operationId("GetUcLibraryPlaylist").tag(TAG).description("读取单个个人歌单分片"), "id", "歌单 ID（favorites 或 [a-zA-Z0-9_-]{1,48}）"),
                MusicApiDtos.LibraryPlaylistView.class))
            .PUT("/library/playlists/{id}/doc", this::putLibraryPlaylist, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("PutUcLibraryPlaylist").tag(TAG).description("保存单个个人歌单分片并同步总清单（乐观锁 CAS）"), "id", "歌单 ID")),
                    MusicApiDtos.LibraryPlaylistPutRequest.class, true),
                MusicApiDtos.LibraryPlaylistView.class))
            .DELETE("/library/playlists/{id}/doc", this::deleteLibraryPlaylist, b -> okJson(
                writeHeader(pathParam(b.operationId("DeleteUcLibraryPlaylist").tag(TAG).description("删除单个个人歌单分片（即使权限被撤回仍允许）"), "id", "歌单 ID")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .GET("/library/scratchpad/doc", this::getLibraryScratchpad, b -> okJson(
                b.operationId("GetUcLibraryScratchpad").tag(TAG).description("读取个人暂存列表分片"),
                MusicApiDtos.LibraryScratchpadView.class))
            .PUT("/library/scratchpad/doc", this::putLibraryScratchpad, b -> okJson(
                jsonBody(writeHeader(b.operationId("PutUcLibraryScratchpad").tag(TAG).description("保存个人暂存列表分片（乐观锁 CAS）")),
                    MusicApiDtos.LibraryScratchpadPutRequest.class, true),
                MusicApiDtos.LibraryScratchpadView.class))
            .DELETE("/library/scratchpad/doc", this::deleteLibraryScratchpad, b -> okJson(
                writeHeader(b.operationId("DeleteUcLibraryScratchpad").tag(TAG).description("清空个人暂存列表分片（即使权限被撤回仍允许）")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .GET("/library/notes/{shard}/doc", this::getLibraryNotes, b -> okJson(
                pathParam(b.operationId("GetUcLibraryNotes").tag(TAG).description("读取歌曲笔记分片（0..3）"), "shard", "分片编号 0..3"),
                MusicApiDtos.LibraryNotesView.class))
            .PUT("/library/notes/{shard}/doc", this::putLibraryNotes, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("PutUcLibraryNotes").tag(TAG).description("保存歌曲笔记分片（乐观锁 CAS + FNV-1a 校验）"), "shard", "分片编号 0..3")),
                    MusicApiDtos.LibraryNotesPutRequest.class, true),
                MusicApiDtos.LibraryNotesView.class))
            .DELETE("/library/notes/{shard}/doc", this::deleteLibraryNotes, b -> okJson(
                writeHeader(pathParam(b.operationId("DeleteUcLibraryNotes").tag(TAG).description("删除歌曲笔记分片（即使权限被撤回仍允许）"), "shard", "分片编号 0..3")),
                MusicApiDtos.LibraryDeleteResponse.class))
            .build();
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
        return guard.requireAuthenticated(req)
            .flatMap(caller -> poolService.getOrCreatePool(p).map(pool -> {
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
                    bd.put("boundAt", b.getBoundAt());
                    bd.put("refreshedAt", b.getRefreshedAt());
                    out.put("binding", bd);
                }
                if (r != null && clock.now().isBefore(r.getSlotDeadline())) {
                    out.put("activeReservation", Map.of(
                        "opId", r.getOpId(),
                        "kind", r.getKind().name(),
                        "flowId", r.getFlowId(),
                        "slotDeadline", r.getSlotDeadline()));
                }
                return out;
            }))
            .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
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
                    Map<String, Object> body = t.getT2();
                    String flowId = str(body, "flowId");
                    if (flowId == null || flowId.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "flowId is required"));
                    }
                    String serverId = str(body, "serverId");
                    Map<String, String> input = toStringMap(body.get("input"));
                    return enforceUserRateLimit(caller, "bind-start:" + p)
                        .then(resolveServerBaseUrl(provider, serverId))
                        .flatMap(baseUrl -> poolService.reserve(new ReserveRequest(
                                p, caller.ownerKey(), caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS,
                                flowId, serverId, AccountPoolService.DEFAULT_RESERVATION_TTL))
                            .flatMap(res -> loadExistingDevice(p, caller.ownerKey(), res.reusedDeviceSecretName())
                                .flatMap(devFields -> auth.startAuth(flowId, serverId, baseUrl.isEmpty() ? null : baseUrl, input, devFields)
                                    .flatMap(started -> {
                                        Map<String, String> sessData = new LinkedHashMap<>(started.sessionState());
                                        // 写入归一化后的 canonical flowId（如 mobile -> qq），防止多副本误判无状态流
                                        sessData.put("_flowId", started.flowId() == null ? flowId : started.flowId());
                                        sessData.put("_ownerNodeId", musicNodeId);
                                        sessData.put("_pollState", PollState.WAITING.name());
                                        var meta = new V1SecretStore.SecretMeta(
                                            res.sessionSecretName(), p, "session", caller.ownerKey(),
                                            res.opId(), res.slotDeadline(), true, "login-session");
                                        return secretStore.upsertMutableSession(meta, sessData)
                                            .then(HttpSupport.okJson(Map.of(
                                                "opId", res.opId(),
                                                "kind", res.kind().name(),
                                                "flowId", started.flowId(),
                                                "qrKey", started.qrKey() == null ? "" : started.qrKey(),
                                                "qrUrl", started.qrUrl() == null ? "" : started.qrUrl(),
                                                "qrImageDataUrl", started.qrImageDataUrl() == null ? "" : started.qrImageDataUrl(),
                                                "smsSent", started.smsSent(),
                                                "immediateConfirmReady", started.immediateConfirmReady(),
                                                "slotDeadline", res.slotDeadline(),
                                                "message", started.message() == null ? "" : started.message()),
                                                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                                    }))
                                // startAuth 失败时自动回滚刚刚申请的占位，避免用户被卡在 activeReservation
                                .onErrorResume(err -> poolService.cancelReservation(p, caller.ownerKey(), res.opId())
                                    .onErrorReturn(false)
                                    .then(Mono.error(err)))));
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
                .flatMap(caller -> enforceUserRateLimit(caller, "bind-poll:" + p).thenReturn(caller))
                .flatMap(caller -> poolService.getOrCreatePool(p).flatMap(pool -> {
                    Reservation r = pool.getSpec().getReservations().get(caller.ownerKey());
                    if (r == null || !opId.equals(r.getOpId())) {
                        return Mono.error(new MusicException(MusicErrorCode.GONE, "Reservation not found or expired"));
                    }
                    if (!clock.now().isBefore(r.getSlotDeadline())) {
                        return HttpSupport.okJson(Map.of("opId", opId, "state", PollState.EXPIRED.name(),
                            "message", "登录会话已过期，请重新发起"), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                    }

                    return secretStore.read(r.getSessionSecretName(), p, "session", caller.ownerKey())
                        .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "Session secret unavailable")))
                        .flatMap(sec -> {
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
                                    "slotDeadline", r.getSlotDeadline()),
                                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                            }
                            return resolveServerBaseUrl(provider, r.getServerId())
                                .flatMap(baseUrl -> loadExistingDevice(p, caller.ownerKey(), r.getReusedDeviceSecretName())
                                    .flatMap(dev -> auth.pollAuth(canonicalFlow, r.getServerId(),
                                        baseUrl.isEmpty() ? null : baseUrl, sec.fields(), dev))
                                    .flatMap(polled -> {
                                        Map<String, String> merged = new LinkedHashMap<>(sec.fields());
                                        merged.put("_pollState", polled.state().name());
                                        merged.putAll(polled.updatedSessionState());
                                        merged.putAll(polled.credentialFields());
                                        Mono<Void> save = (!polled.updatedSessionState().isEmpty()
                                            || !polled.credentialFields().isEmpty()
                                            || !polled.state().name().equals(sec.fields().get("_pollState")))
                                            ? secretStore.upsertMutableSession(new V1SecretStore.SecretMeta(
                                                r.getSessionSecretName(), p, "session", caller.ownerKey(),
                                                r.getOpId(), r.getSlotDeadline(), true, "login-session"), merged)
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
                                        dto.put("slotDeadline", r.getSlotDeadline());
                                        return save.then(HttpSupport.okJson(dto, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                                    }));
                        });
                }));
        }).onErrorResume(HttpSupport::handleError);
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
                                return poolService.getOrCreatePool(p).flatMap(pool -> {
                                    Binding existing = pool.getSpec().getBindings().get(caller.ownerKey());
                                    if (existing != null) {
                                        return bindingJsonResponse(provider, pool.getSpec(), caller, existing);
                                    }
                                    return Mono.error(new MusicException(MusicErrorCode.GONE, "Committed binding no longer active"));
                                });
                            }
                            // 基于服务端可信预留判定是否必须携带已签名的外站托管风控确认令牌
                            return poolService.getOrCreatePool(p).flatMap(pool -> {
                                Reservation trustedRes = pool.getSpec().getReservations().get(caller.ownerKey());
                                if (trustedRes == null || !opId.equals(trustedRes.getOpId())) {
                                    return Mono.error(new MusicException(MusicErrorCode.GONE, "Reservation not found or expired"));
                                }
                                boolean requireRisk = provider.descriptor().authFlows().stream()
                                    .filter(f -> f.id().equalsIgnoreCase(trustedRes.getFlowId()))
                                    .findFirst()
                                    .map(MusicProvider.AuthFlowDescriptor::requiresUpstreamServer)
                                    .orElse(trustedRes.getServerId() != null && !trustedRes.getServerId().isBlank());
                                if (requireRisk && (riskToken == null || riskToken.isBlank())) {
                                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN,
                                        "Risk acknowledgement token is required for external server binding"));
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
                                            .flatMap(b -> poolService.getOrCreatePool(p)
                                                .flatMap(updatedPool -> bindingJsonResponse(provider, updatedPool.getSpec(), caller, b)));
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
            registry.require(p);
            return guard.requireAuthenticated(req)
                .zipWith(readMapBody(req))
                .flatMap(t -> {
                    String opId = str(t.getT2(), "opId");
                    if (opId == null || opId.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "opId is required"));
                    }
                    return poolService.cancelReservation(p, t.getT1().ownerKey(), opId)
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
        return Mono.defer(() -> {
            String p = req.pathVariable("p");
            String view = req.pathVariable("view");
            int offset = HttpSupport.intQueryParam(req, "offset", 0, 0, 10_000);
            int limit = HttpSupport.intQueryParam(req, "limit", 50, 1, 200);
            return guard.requireAuthenticated(req)
                .flatMap(caller -> enforceUserRateLimit(caller, "me:" + p).thenReturn(caller))
                .flatMap(caller -> access.resolvePersonal(p, caller, false))
                .flatMap(auth -> {
                    LibraryReadCapability cap = auth.provider().capability(LibraryReadCapability.class)
                        .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no library read"));
                    Mono<?> data = switch (view) {
                        case "profile" -> cap.getProfile(auth.callerContext())
                            .flatMap(prof -> {
                                ProfileSummary ps = new ProfileSummary();
                                ps.setNickname(prof.nickname());
                                ps.setAvatarUrl(prof.avatarUrl());
                                return poolService.syncBindingProfile(
                                        p, auth.callerContext().ownerKey(), auth.callerContext().bindingId(), ps)
                                    .onErrorReturn(false)
                                    .thenReturn(access.withAvatarUrl(auth, prof));
                            });
                        case "playlists" -> cap.getUserPlaylists(auth.callerContext())
                            .map(items -> Map.of("items", items.stream().map(pl -> access.withCoverUrl(auth, pl)).toList()));
                        case "likes" -> cap.getLikedTrackIds(auth.callerContext()).map(ids -> Map.of("ids", ids));
                        case "albums" -> cap.getSavedAlbums(auth.callerContext(), offset, limit)
                            .map(items -> Map.of("items", items.stream().map(al -> access.withCoverUrl(auth, al)).toList()));
                        case "recent" -> cap.getRecentTracks(auth.callerContext(), limit)
                            .map(items -> Map.of("items", items.stream().map(tr -> access.withCoverUrl(auth, tr)).toList()));
                        case "recommendations" -> cap.getRecommendedTracks(auth.callerContext())
                            .map(items -> Map.of("items", items.stream().map(tr -> access.withCoverUrl(auth, tr)).toList()));
                        default -> Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown library view: " + view));
                    };
                    return data.flatMap(d -> HttpSupport.okJson(d, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> meWrite(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String p = req.pathVariable("p");
            String action = req.pathVariable("action");
            String method = req.method().name();
            return guard.requireAuthenticated(req)
                .flatMap(caller -> enforceUserRateLimit(caller, "me-write:" + p).thenReturn(caller))
                .flatMap(caller -> access.resolvePersonal(p, caller, true))
                .zipWith(readMapBody(req))
                .flatMap(t -> {
                    var auth = t.getT1();
                    var body = t.getT2();
                    LibraryWriteCapability cap = auth.provider().capability(LibraryWriteCapability.class)
                        .orElseThrow(() -> new MusicException(MusicErrorCode.FORBIDDEN, "Provider does not support library write"));
                    Mono<?> op = switch (action) {
                        case "like" -> cap.setTrackLiked(auth.callerContext(), requireStr(body, "trackId"), !"DELETE".equals(method))
                            .thenReturn(Map.of("ok", true));
                        case "playlist" -> "DELETE".equals(method)
                            ? cap.deletePlaylist(auth.callerContext(), requireStr(body, "playlistId")).thenReturn(Map.of("ok", true))
                            : cap.createPlaylist(auth.callerContext(), requireStr(body, "title"), Boolean.TRUE.equals(body.get("isPrivate")));
                        case "playlist-tracks" -> {
                            String pid = requireStr(body, "playlistId");
                            List<String> trackIds = toStringList(body.get("trackIds"));
                            List<Integer> indices = toIntList(body.get("indices"));
                            yield ("DELETE".equals(method)
                                ? cap.removeTracksFromPlaylist(auth.callerContext(), pid, trackIds, indices)
                                : cap.addTracksToPlaylist(auth.callerContext(), pid, trackIds))
                                .thenReturn(Map.of("ok", true));
                        }
                        case "subscribe" -> cap.setPlaylistSubscribed(auth.callerContext(),
                            requireStr(body, "playlistId"), !"DELETE".equals(method)).thenReturn(Map.of("ok", true));
                        default -> Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Unknown mutation: " + action));
                    };
                    return op.flatMap(d -> HttpSupport.okJson(d, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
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

    private static List<Integer> toIntList(Object o) {
        if (!(o instanceof List<?> raw)) return List.of();
        return raw.stream().filter(Number.class::isInstance).map(n -> ((Number) n).intValue()).toList();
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
                    .then(libraryService.deleteAll(caller)))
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
                    .then(libraryService.deletePlaylist(caller, id)))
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
                    .then(libraryService.deleteScratchpad(caller)))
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
                    .then(libraryService.deleteNotes(caller, shard)))
                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> bindingJsonResponse(
        MusicProvider provider,
        ProviderAccountPool.Spec spec,
        RequestGuard.ResolvedCaller caller,
        Binding b
    ) {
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
