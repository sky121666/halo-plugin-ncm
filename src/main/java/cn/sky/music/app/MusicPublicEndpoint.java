package cn.sky.music.app;

import static cn.sky.music.app.OpenApiSupport.jsonBody;
import static cn.sky.music.app.OpenApiSupport.okJson;
import static cn.sky.music.app.OpenApiSupport.pathParam;
import static cn.sky.music.app.OpenApiSupport.queryParam;
import static cn.sky.music.app.OpenApiSupport.writeHeader;

import cn.sky.music.app.dto.MusicApiDtos;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.config.ClientConfigPolicy;
import cn.sky.music.core.model.ClientConfigExtension;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

/**
 * {@code /apis/api.music.5ee.net/v1alpha1/**} 公开描述符、客户端偏好白名单同步与可选 AI 端点。
 */
@Component
public class MusicPublicEndpoint implements CustomEndpoint {

    private static final String TAG = "api.music.5ee.net/v1alpha1/Music";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectReader CONFIG_READER = MAPPER.reader().with(
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final HexFormat HEX = HexFormat.of();
    private static final int MAX_AI_CACHE_ENTRIES = 256;
    private static final Duration AI_CACHE_TTL = Duration.ofHours(24);
    private static final int AI_PER_USER_PER_MINUTE = 12;
    private static final int MAX_AI_BODY_BYTES = 65_536;
    private static final int MAX_LINK_RESOLVE_BODY_BYTES = 16_384;

    private record CachedAiEntry(Object result, Instant expiresAt) {
    }

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final MusicAccessService access;
    private final RequestGuard guard;
    private final ReactiveExtensionClient client;
    private final MusicSettings settings;
    private final ExtensionGetter extensionGetter;
    private final RateLimiter limiter;
    private final MusicProvider.MusicClock clock;
    private final Map<String, ClientConfigPolicy> policies = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> dailyAiUsage = new ConcurrentHashMap<>();
    private final Map<String, CachedAiEntry> aiResultCache = Collections.synchronizedMap(
        new LinkedHashMap<>(MAX_AI_CACHE_ENTRIES + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CachedAiEntry> eldest) {
                return size() > MAX_AI_CACHE_ENTRIES;
            }
        });

    @Autowired
    public MusicPublicEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        RequestGuard guard,
        ReactiveExtensionClient client,
        MusicSettings settings,
        ObjectProvider<ExtensionGetter> extensionGetterProvider,
        ObjectProvider<RateLimiter> limiterProvider,
        ObjectProvider<MusicProvider.MusicClock> clockProvider
    ) {
        this(registry, poolService, access, guard, client, settings,
            extensionGetterProvider == null ? null : extensionGetterProvider.getIfAvailable(),
            limiterProvider == null ? null : limiterProvider.getIfAvailable(),
            clockProvider == null ? null : clockProvider.getIfAvailable());
    }

    public MusicPublicEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        RequestGuard guard,
        ReactiveExtensionClient client,
        MusicSettings settings,
        ExtensionGetter extensionGetter
    ) {
        this(registry, poolService, access, guard, client, settings, extensionGetter, null, null);
    }

    public MusicPublicEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        RequestGuard guard,
        ReactiveExtensionClient client,
        MusicSettings settings,
        ExtensionGetter extensionGetter,
        RateLimiter limiter
    ) {
        this(registry, poolService, access, guard, client, settings, extensionGetter, limiter, null);
    }

    public MusicPublicEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        RequestGuard guard,
        ReactiveExtensionClient client,
        MusicSettings settings,
        ExtensionGetter extensionGetter,
        RateLimiter limiter,
        MusicProvider.MusicClock clock
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.access = access;
        this.guard = guard;
        this.client = client;
        this.settings = settings;
        this.extensionGetter = extensionGetter;
        this.limiter = limiter;
        this.clock = clock == null ? Instant::now : clock;
        loadBundledPolicy("folia");
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.music.5ee.net/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("/branding", this::branding, b -> okJson(b.operationId("GetMusicBranding").tag(TAG)
                .description("读取站点音乐页品牌标题、图标与首页展示策略。"),
                MusicApiDtos.BrandingResponse.class))
            .GET("/providers", this::listProviders, b -> okJson(b.operationId("ListMusicProviders").tag(TAG)
                .description("列出已注册音源的自描述元数据与当前访问者运行时有效能力。"),
                MusicApiDtos.ProviderListResponse.class))
            .GET("/config-defaults", this::configDefaults, b -> okJson(
                queryParam(b.operationId("GetMusicConfigDefaults").tag(TAG)
                    .description("读取按客户端白名单清洗后的站点默认前端偏好。"),
                    "client", false, "客户端标识（默认 folia）"),
                MusicApiDtos.ConfigDefaultsView.class))
            .PUT("/config-defaults/{client}", this::putConfigDefaults, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("UpdateMusicConfigDefaults").tag(TAG)
                    .description("管理员发布站点默认前端偏好（仅保留非 personalOnly 字段，支持乐观锁与一键回滚）。"),
                    "client", "客户端标识（如 folia）")),
                    MusicApiDtos.UserConfigUpdateRequest.class, true),
                MusicApiDtos.ConfigDefaultsView.class))
            .POST("/config-defaults/{client}/rollback", this::rollbackConfigDefaults, b -> okJson(
                OpenApiSupport.revisionHeaders(pathParam(b.operationId("RollbackMusicConfigDefaults").tag(TAG)
                    .description("管理员将站点默认前端偏好恢复至上一版本。"),
                    "client", "客户端标识（如 folia）"), "确认时的站点默认配置修订"),
                MusicApiDtos.ConfigDefaultsView.class))
            .GET("/my-configs/{client}", this::getMyConfig, b -> okJson(
                pathParam(b.operationId("GetMyMusicConfig").tag(TAG)
                    .description("读取当前登录用户的客户端偏好配置（含 revision 与 schemaVersion）。"),
                    "client", "客户端标识（如 folia）"),
                MusicApiDtos.UserConfigView.class))
            .PUT("/my-configs/{client}", this::putMyConfig, b -> okJson(
                jsonBody(writeHeader(pathParam(b.operationId("UpdateMyMusicConfig").tag(TAG)
                    .description("保存当前登录用户的客户端偏好配置（强类型白名单 + 64 KiB 上限 + 乐观锁 revision + 未知键优雅忽略）。"),
                    "client", "客户端标识（如 folia）")),
                    MusicApiDtos.UserConfigUpdateRequest.class, true),
                MusicApiDtos.UserConfigView.class))
            .DELETE("/my-configs/{client}", this::deleteMyConfig, b -> okJson(
                OpenApiSupport.revisionHeaders(pathParam(b.operationId("DeleteMyMusicConfig").tag(TAG)
                    .description("清除当前登录用户的云端偏好配置，回退继承站点默认。"),
                    "client", "客户端标识（如 folia）"), "确认时的个人配置修订"),
                MusicApiDtos.DeleteConfigResponse.class))
            .POST("/link-resolve", this::resolveLink, b -> okJson(
                jsonBody(writeHeader(b.operationId("ResolveMusicLink").tag(TAG)
                    .description("由已注册音源解析分享链接/文案或原生 ID，并尽力拉取公开预览元数据。")),
                    MusicApiDtos.ResolveLinkRequest.class, true),
                MusicApiDtos.ResolveLinkResponse.class))
            .GET("/ai-status", this::aiStatus, b -> okJson(
                b.operationId("GetMusicAiStatus").tag(TAG)
                    .description("查询音乐 AI 能力开关、运行时插件状态、已选模型、受众范围与当日全站额度使用情况。"),
                MusicApiDtos.AiStatusResponse.class))
            .POST("/ai-themes", this::aiTheme, b -> okJson(
                jsonBody(writeHeader(b.operationId("GenerateMusicAiTheme").tag(TAG)
                    .description("可选 AI 主题配色生成（依赖 ai-foundation，未启用或未安装时优雅降级返回 503）。")),
                    Map.class, false),
                MusicApiDtos.AiActionResponse.class))
            .POST("/ai-segmentations", this::aiSegmentation, b -> okJson(
                jsonBody(writeHeader(b.operationId("GenerateMusicAiSegmentation").tag(TAG)
                    .description("可选 AI 歌词结构分段（依赖 ai-foundation，未启用或未安装时优雅降级返回 503）。")),
                    Map.class, false),
                MusicApiDtos.AiActionResponse.class))
            .build();
    }

    private Mono<ServerResponse> branding(ServerRequest req) {
        return enforcePublicReadRateLimit(req, "branding")
            .then(Mono.defer(() -> {
                Mono<MusicSettings.Frontstage> cfgMono = settings == null
                    ? Mono.just(MusicSettings.Frontstage.DEFAULT)
                    : settings.frontstage();
                Mono<String> darkLogoMono = settings == null
                    ? Mono.just("")
                    : settings.siteDarkLogo();
                return Mono.zip(cfgMono, darkLogoMono).flatMap(tuple -> {
                    var cfg = tuple.getT1();
                    String darkIcon = MusicFrontstageRouter.resolveDarkIcon(cfg, tuple.getT2());
                    return HttpSupport.okJson(
                        new MusicApiDtos.BrandingResponse(
                            cfg.pageTitle(),
                            cfg.pageSubtitle(),
                            cfg.pageIcon(),
                            cfg.pageEnabled(),
                            cfg.defaultHomeTab(),
                            cfg.showMyPlaylistsTab(),
                            cfg.showLocalTab(),
                            darkIcon),
                        "public, max-age=0, s-maxage=30");
                });
            }))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> listProviders(ServerRequest req) {
        return enforcePublicReadRateLimit(req, "api-providers")
            .then(Mono.defer(() -> guard.resolveCaller(req)
                .flatMap(caller -> Flux.fromIterable(registry.all())
                    .concatMap(p -> poolService.getOrCreatePool(p.descriptor().id())
                        .map(pool -> access.describeForCaller(p, pool.getSpec(), caller)))
                    .collectList()
                    .flatMap(items -> HttpSupport.okJson(
                        Map.of("items", items, "ownerKey", caller.authenticated() && caller.ownerKey() != null ? caller.ownerKey() : "guest"),
                        HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)))))
            .onErrorResume(HttpSupport::handleError);
    }

    // WebFlux may use another Jackson generation. Send plain values, never a JsonNode bean.
    private static Map<String, Object> configValues(JsonNode config) {
        return MAPPER.convertValue(config, new com.fasterxml.jackson.core.type.TypeReference<>() {});
    }

    private Mono<ServerResponse> configDefaults(ServerRequest req) {
        return Mono.defer(() -> enforcePublicReadRateLimit(req, "config-defaults")
            .then(Mono.defer(() -> {
                String clientId = HttpSupport.singleQueryParam(req, "client");
                String target = (clientId == null || clientId.isBlank()) ? "folia" : clientId.trim();
                ClientConfigPolicy policy = requirePolicy(target);
                return client.fetch(ClientConfigExtension.class, ClientConfigExtension.siteDefaultsName(target))
                    .map(ext -> {
                        Map<String, Object> body = new LinkedHashMap<>();
                        body.put("client", policy.client());
                        body.put("schemaVersion", policy.schemaVersion());
                        body.put("revision", ext.getSpec().getRevision());
                        body.put("hasPrevious", ext.getSpec().getPreviousPayloadJson() != null
                            && !ext.getSpec().getPreviousPayloadJson().isBlank());
                        body.put("config", configValues(policy.sanitizeOrEmpty(ext.getSpec().getPayloadJson(), true)));
                        return body;
                    })
                    .defaultIfEmpty(Map.of(
                        "client", policy.client(),
                        "schemaVersion", policy.schemaVersion(),
                        "revision", 0L,
                        "hasPrevious", false,
                        "config", Map.of()))
                    .flatMap(body -> HttpSupport.okJson(body, "public, max-age=0, s-maxage=60"));
            }))).onErrorResume(HttpSupport::handleError);
    }

    private record ConfigUpdate(long expectedRevision, ClientConfigPolicy.SanitizedResult sanitized) {
    }

    private static Mono<ConfigUpdate> readConfigUpdate(ServerRequest req, ClientConfigPolicy policy, boolean siteDefaults) {
        return UserLibraryService.readBoundedJsonObject(req, policy.maxBytes() + 1024, CONFIG_READER)
            .map(body -> {
                long revision = UserLibraryService.requireExpectedRevision(body);
                JsonNode config = body.path("config");
                if (!config.isObject()) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "config must be a JSON object");
                }
                return new ConfigUpdate(revision, policy.validateAndFilter(config.toString(), siteDefaults));
            });
    }

    private Mono<ServerResponse> putConfigDefaults(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String clientId = req.pathVariable("client");
            ClientConfigPolicy policy = requirePolicy(clientId);
            return guard.requireAuthenticated(req)
                .flatMap(caller -> readConfigUpdate(req, policy, true))
                .flatMap(update -> {
                    long expectedRev = update.expectedRevision();
                    var sanitized = update.sanitized();
                    String extName = ClientConfigExtension.siteDefaultsName(clientId);
                    return client.fetch(ClientConfigExtension.class, extName)
                        .flatMap(existing -> {
                            if (existing.getSpec().getRevision() != expectedRev) {
                                return Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                                    "Site default revision conflict (current=" + existing.getSpec().getRevision() + ")"));
                            }
                            existing.getSpec().setPreviousPayloadJson(existing.getSpec().getPayloadJson());
                            existing.getSpec().setRevision(existing.getSpec().getRevision() + 1);
                            existing.getSpec().setSchemaVersion(policy.schemaVersion());
                            existing.getSpec().setPayloadJson(sanitized.accepted().toString());
                            existing.getSpec().setUpdatedAt(clock.now());
                            return client.update(existing);
                        })
                        .switchIfEmpty(Mono.defer(() -> {
                            if (expectedRev != 0L) {
                                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Site default config does not exist yet"));
                            }
                            ClientConfigExtension fresh = ClientConfigExtension.create(extName, clientId, null);
                            fresh.getSpec().setSchemaVersion(policy.schemaVersion());
                            fresh.getSpec().setPayloadJson(sanitized.accepted().toString());
                            return client.create(fresh);
                        }))
                        .onErrorMap(UserLibraryService::isConcurrencyConflict,
                            e -> new MusicException(MusicErrorCode.CONFLICT, "Config revision conflict"))
                        .flatMap(saved -> HttpSupport.okJson(Map.of(
                            "client", clientId,
                            "schemaVersion", policy.schemaVersion(),
                            "revision", saved.getSpec().getRevision(),
                            "hasPrevious", saved.getSpec().getPreviousPayloadJson() != null
                                && !saved.getSpec().getPreviousPayloadJson().isBlank(),
                            "config", configValues(sanitized.accepted()),
                            "ignoredUnknownKeys", sanitized.ignoredUnknownKeys()),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> rollbackConfigDefaults(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String clientId = req.pathVariable("client");
            ClientConfigPolicy policy = requirePolicy(clientId);
            String extName = ClientConfigExtension.siteDefaultsName(clientId);
            return guard.requireAuthenticated(req)
                .then(client.fetch(ClientConfigExtension.class, extName))
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "No published site defaults to roll back")))
                .flatMap(existing -> {
                    if (HttpSupport.expectedRevision(req) != existing.getSpec().getRevision()) {
                        return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Site default revision conflict"));
                    }
                    String prev = existing.getSpec().getPreviousPayloadJson();
                    if (prev == null || prev.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "No previous site default snapshot available"));
                    }
                    var restored = policy.sanitizeOrEmpty(prev, true);
                    existing.getSpec().setPreviousPayloadJson(existing.getSpec().getPayloadJson());
                    existing.getSpec().setPayloadJson(restored.toString());
                    existing.getSpec().setRevision(existing.getSpec().getRevision() + 1);
                    existing.getSpec().setUpdatedAt(clock.now());
                    return client.update(existing)
                        .onErrorMap(UserLibraryService::isConcurrencyConflict,
                            e -> new MusicException(MusicErrorCode.CONFLICT, "Config revision conflict"))
                        .flatMap(saved -> HttpSupport.okJson(Map.of(
                            "client", clientId,
                            "schemaVersion", policy.schemaVersion(),
                            "revision", saved.getSpec().getRevision(),
                            "hasPrevious", true,
                            "config", configValues(restored)),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getMyConfig(ServerRequest req) {
        String clientId = req.pathVariable("client");
        ClientConfigPolicy policy = requirePolicy(clientId);
        return guard.requireAuthenticated(req)
            .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
            .flatMap(caller -> enforceUserConfigRateLimit(caller, false).thenReturn(caller))
            .flatMap(caller -> client.fetch(ClientConfigExtension.class,
                    ClientConfigExtension.userConfigName(clientId, sha256Short(caller.ownerKey())))
                .flatMap(ext -> verifyConfigOwnership(ext, caller.ownerKey()))
                .filter(ext -> !ext.getSpec().isCleared())
                .map(ext -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("client", clientId);
                    body.put("schemaVersion", policy.schemaVersion());
                    body.put("revision", ext.getSpec().getRevision());
                    body.put("config", configValues(policy.sanitizeOrEmpty(ext.getSpec().getPayloadJson(), false)));
                    return body;
                })
                .defaultIfEmpty(Map.of(
                    "client", clientId,
                    "schemaVersion", policy.schemaVersion(),
                    "revision", 0L,
                    "config", Map.of())))
            .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putMyConfig(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String clientId = req.pathVariable("client");
            ClientConfigPolicy policy = requirePolicy(clientId);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceUserConfigRateLimit(caller, true).thenReturn(caller))
                .flatMap(caller -> readConfigUpdate(req, policy, false)
                    .flatMap(update -> {
                        long expectedRev = update.expectedRevision();
                        var sanitized = update.sanitized();
                        String extName = ClientConfigExtension.userConfigName(clientId, sha256Short(caller.ownerKey()));
                        return client.fetch(ClientConfigExtension.class, extName)
                            .flatMap(existing -> verifyConfigOwnership(existing, caller.ownerKey()))
                            .flatMap(existing -> {
                                long current = existing.getSpec().isCleared() ? 0 : existing.getSpec().getRevision();
                                if (current != expectedRev) {
                                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                                        "Config revision conflict (current=" + current + ")"));
                                }
                                existing.getSpec().setCleared(false);
                                existing.getSpec().setRevision(existing.getSpec().getRevision() + 1);
                                existing.getSpec().setSchemaVersion(policy.schemaVersion());
                                existing.getSpec().setPayloadJson(sanitized.accepted().toString());
                                existing.getSpec().setUpdatedAt(clock.now());
                                return client.update(existing);
                            })
                            .switchIfEmpty(Mono.defer(() -> {
                                if (expectedRev != 0L) {
                                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Config does not exist yet"));
                                }
                                ClientConfigExtension fresh = ClientConfigExtension.create(extName, clientId, caller.ownerKey());
                                fresh.getSpec().setSchemaVersion(policy.schemaVersion());
                                fresh.getSpec().setPayloadJson(sanitized.accepted().toString());
                                return client.create(fresh);
                            }))
                            .onErrorMap(UserLibraryService::isConcurrencyConflict,
                                e -> new MusicException(MusicErrorCode.CONFLICT, "Config revision conflict"))
                            .flatMap(saved -> HttpSupport.okJson(Map.of(
                                "client", clientId,
                                "schemaVersion", policy.schemaVersion(),
                                "revision", saved.getSpec().getRevision(),
                                "config", configValues(sanitized.accepted()),
                                "ignoredUnknownKeys", sanitized.ignoredUnknownKeys()),
                                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                    }));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> deleteMyConfig(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String clientId = req.pathVariable("client");
            requirePolicy(clientId);
            return guard.requireAuthenticated(req)
                .doOnNext(caller -> guard.assertExpectedOwner(req, caller))
                .flatMap(caller -> enforceUserConfigRateLimit(caller, true).thenReturn(caller))
                .flatMap(caller -> {
                    long reviewed = HttpSupport.expectedRevision(req);
                    String extName = ClientConfigExtension.userConfigName(clientId, sha256Short(caller.ownerKey()));
                    return client.fetch(ClientConfigExtension.class, extName)
                        .flatMap(existing -> verifyConfigOwnership(existing, caller.ownerKey()))
                        .filter(existing -> !existing.getSpec().isCleared())
                        .flatMap(existing -> {
                            var spec = existing.getSpec();
                            if (spec.getRevision() != reviewed) {
                                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Config revision conflict"));
                            }
                            // A versioned update erases both payloads and keeps old confirmations
                            // from matching the first revision of a later re-created preference.
                            spec.setCleared(true);
                            spec.setPayloadJson("{}");
                            spec.setPreviousPayloadJson(null);
                            spec.setUpdatedAt(clock.now());
                            return client.update(existing).thenReturn(true);
                        })
                        .defaultIfEmpty(false)
                        .onErrorMap(UserLibraryService::isConcurrencyConflict,
                            e -> new MusicException(MusicErrorCode.CONFLICT, "Config revision conflict"))
                        .flatMap(deleted -> HttpSupport.okJson(Map.of(
                            "client", clientId,
                            "cleared", true,
                            "existed", deleted,
                            "revision", 0L),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> resolveLink(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .flatMap(caller -> enforceLinkResolveRateLimit(req, caller).thenReturn(caller))
                .flatMap(caller -> UserLibraryService.readBoundedJsonObject(req, MAX_LINK_RESOLVE_BODY_BYTES)
                    .flatMap(payload -> {
                        String text = payload.path("text").asText("").trim();
                        String hintProvider = payload.path("providerId").asText("").trim();
                        String serverId = payload.path("serverId").asText("").trim();
                        String preferredKindRaw = payload.path("preferredKind").asText("").trim();
                        if (text.isEmpty()) {
                            return HttpSupport.okJson(new MusicApiDtos.ResolveLinkResponse(
                                false, null, null, null, null, null, null, null, null, null, "请输入分享链接或资源 ID"),
                                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                        }
                        if (text.length() > 2048) {
                            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Input text too long"));
                        }

                        // 1. 数据驱动调用各已注册音源自身的 parseShareLink（严禁在 app 层写 providerId 分支）
                        MusicProvider matchedProvider = null;
                        MusicProvider.ParsedLink parsed = null;
                        String resolvedServerId = serverId.isEmpty() ? null : serverId;

                        java.util.List<MusicProvider> candidates = new java.util.ArrayList<>();
                        if (!hintProvider.isEmpty()) {
                            registry.find(hintProvider).ifPresent(candidates::add);
                        }
                        for (MusicProvider p : registry.all()) {
                            if (candidates.stream().noneMatch(c -> c.descriptor().id().equals(p.descriptor().id()))) {
                                candidates.add(p);
                            }
                        }
                        for (MusicProvider p : candidates) {
                            var hit = p.parseShareLink(text);
                            if (hit.isPresent()) {
                                matchedProvider = p;
                                parsed = hit.get();
                                break;
                            }
                        }

                        // 3. 若未命中 URL，但调用方指定了音源且输入是干净原生 ID，则按 preferredKind 组装
                        if (parsed == null && !hintProvider.isEmpty()
                            && text.matches("^[A-Za-z0-9_\\-:.]{1,128}$")
                            && !text.contains("://")) {
                            var opt = registry.find(hintProvider);
                            if (opt.isPresent()) {
                                matchedProvider = opt.get();
                                ResourceKind kind = parsePreferredKind(preferredKindRaw);
                                parsed = new MusicProvider.ParsedLink(kind, text);
                            }
                        }

                        if (matchedProvider == null || parsed == null) {
                            return HttpSupport.okJson(new MusicApiDtos.ResolveLinkResponse(
                                false, null, null, null, null, null, null, null, null, null,
                                "未能识别该链接，请粘贴完整分享链接或先选择音源后填写原生 ID"),
                                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                        }

                        final MusicProvider provider = matchedProvider;
                        final MusicProvider.ParsedLink link = parsed;
                        final String pid = provider.descriptor().id();
                        if (provider.descriptor().serverModel() == MusicProvider.ServerModel.FIXED_UPSTREAM) {
                            resolvedServerId = null;
                        }
                        final String finalServerId = resolvedServerId;
                        String encodedRef = (provider.descriptor().serverModel() == MusicProvider.ServerModel.ADMIN_MANAGED_SERVER
                            && finalServerId == null)
                            ? null
                            : ResourceRefCodec.encode(new ResourceRef(pid, finalServerId, link.kind(), link.itemId()));

                        // 尽力走统一授权裁决拉取公开预览（仅放行已启用、publicRead 允许、且返回纯游客上下文的场景；拒绝时不透传目录）
                        var catalogOpt = provider.capability(MusicProvider.CatalogCapability.class);
                        if (catalogOpt.isEmpty()
                            || provider.descriptor().accessModel() != MusicProvider.AccessModel.PUBLIC_GUEST_AND_ACCOUNT) {
                            return HttpSupport.okJson(new MusicApiDtos.ResolveLinkResponse(
                                true, pid, finalServerId, link.kind().name(), link.itemId(), encodedRef,
                                null, null, null, null, null),
                                HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                        }
                        ResourceRef linkRef = new ResourceRef(pid, finalServerId, link.kind(), link.itemId());
                        var catalog = catalogOpt.get();
                        return access.resolvePlaybackOrRead(pid, finalServerId, caller, false, false, linkRef)
                            .flatMap(auth -> {
                                if (auth.callerContext().identityKind() != IdentityKind.GUEST) {
                                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Public preview disallowed"));
                                }
                                CallerContext guest = auth.callerContext();
                                return switch (link.kind()) {
                                    case PLAYLIST -> catalog.getPlaylist(guest, link.itemId(), 0, 1)
                                        .map(detail -> {
                                            var summary = access.withCoverUrl(auth, detail.summary());
                                            int tc = Math.max(detail.total(), summary == null ? 0 : summary.trackCount());
                                            return new MusicApiDtos.ResolveLinkResponse(
                                                true, pid, finalServerId, link.kind().name(), link.itemId(), encodedRef,
                                                summary == null ? null : summary.title(),
                                                summary == null ? null : summary.creatorName(),
                                                summary == null ? null : summary.coverUrl(),
                                                tc > 0 ? tc : detail.total(),
                                                null);
                                        });
                                    case TRACK -> catalog.getTracks(guest, java.util.List.of(link.itemId()))
                                        .map(list -> {
                                            var rawTrack = list == null || list.isEmpty() ? null : list.get(0);
                                            var track = rawTrack == null ? null : access.withCoverUrl(auth, rawTrack);
                                            if (track == null) {
                                                return new MusicApiDtos.ResolveLinkResponse(
                                                    true, pid, finalServerId, link.kind().name(), link.itemId(), encodedRef,
                                                    null, null, null, null, "已识别 ID，未查到公开曲目信息");
                                            }
                                            String artists = track.artists() == null ? null : String.join(" / ",
                                                track.artists().stream().map(a -> a.name()).filter(n -> n != null && !n.isBlank()).toList());
                                            return new MusicApiDtos.ResolveLinkResponse(
                                                true, pid, finalServerId, link.kind().name(), link.itemId(), encodedRef,
                                                track.title(), artists, track.coverUrl(), null, null);
                                        });
                                    case ALBUM -> catalog.getAlbum(guest, link.itemId())
                                        .map(rawAlbum -> {
                                            var album = access.withCoverUrls(auth, rawAlbum);
                                            String artistHint = (album.tracks() == null || album.tracks().isEmpty()
                                                || album.tracks().get(0).artists() == null)
                                                ? null
                                                : String.join(" / ", album.tracks().get(0).artists().stream()
                                                    .map(a -> a.name()).filter(n -> n != null && !n.isBlank()).toList());
                                            return new MusicApiDtos.ResolveLinkResponse(
                                                true, pid, finalServerId, link.kind().name(), link.itemId(), encodedRef,
                                                album.summary().title(),
                                                artistHint,
                                                album.summary().coverUrl(),
                                                album.tracks() == null ? null : album.tracks().size(),
                                                null);
                                        });
                                    default -> Mono.just(new MusicApiDtos.ResolveLinkResponse(
                                        true, pid, finalServerId, link.kind().name(), link.itemId(), encodedRef,
                                        null, null, null, null, null));
                                };
                            })
                            .timeout(java.time.Duration.ofSeconds(6))
                            .onErrorReturn(new MusicApiDtos.ResolveLinkResponse(
                                true, pid, finalServerId, link.kind().name(), link.itemId(), encodedRef,
                                null, null, null, null, "已识别 ID，公开预览暂不可用"))
                            .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                    }));
        }).onErrorResume(HttpSupport::handleError);
    }

    private static ResourceKind parsePreferredKind(String raw) {
        if (raw == null || raw.isBlank()) return ResourceKind.PLAYLIST;
        return switch (raw.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "TRACK", "SONG" -> ResourceKind.TRACK;
            case "ALBUM" -> ResourceKind.ALBUM;
            case "ARTIST" -> ResourceKind.ARTIST;
            default -> ResourceKind.PLAYLIST;
        };
    }

    private Mono<ServerResponse> aiStatus(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .zipWith(settings.ai())
            .flatMap(tuple -> {
                var caller = tuple.getT1();
                var cfg = tuple.getT2();
                boolean runtime = OptionalAiFoundationBridge.isRuntimePresent();
                boolean allowed = AudiencePolicy.matches(
                    cfg.toAudienceRule(), AudiencePolicy.RuleAction.BIND,
                    caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
                String dayKey = clock.now().toString().substring(0, 10);
                AtomicInteger counter = dailyAiUsage.get(dayKey);
                int used = counter == null ? 0 : counter.get();
                boolean withinBudget = cfg.dailyCallLimit() <= 0 || used < cfg.dailyCallLimit();
                return HttpSupport.okJson(new MusicApiDtos.AiStatusResponse(
                    cfg.enabled(),
                    runtime,
                    cfg.enabled() && runtime && allowed && withinBudget,
                    cfg.modelName(),
                    cfg.audience(),
                    cfg.allowedRoles(),
                    cfg.dailyCallLimit(),
                    used),
                    HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
            })
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> aiTheme(ServerRequest req) {
        return handleOptionalAi(req, "theme");
    }

    private Mono<ServerResponse> aiSegmentation(ServerRequest req) {
        return handleOptionalAi(req, "segmentation");
    }

    private Mono<ServerResponse> handleOptionalAi(ServerRequest req, String kind) {
        return Mono.<ServerResponse>defer(() -> {
            guard.assertSameOriginWrite(req);
            return guard.requireAuthenticated(req)
                .zipWith(settings.ai())
                .flatMap(tuple -> {
                    var caller = tuple.getT1();
                    var cfg = tuple.getT2();
                    if (!cfg.enabled()) {
                        return Mono.<ServerResponse>error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "AI feature is disabled"));
                    }
                    if (!AudiencePolicy.matches(cfg.toAudienceRule(), AudiencePolicy.RuleAction.BIND,
                        caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)) {
                        return Mono.<ServerResponse>error(new MusicException(MusicErrorCode.FORBIDDEN, "Current account is not allowed to use AI features"));
                    }
                    if (!isAiRuntimeAvailable()) {
                        return Mono.<ServerResponse>error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Optional ai-foundation plugin is not installed"));
                    }
                    if (limiter != null && !limiter.tryAcquire("pub:ai:" + caller.ownerKey(), AI_PER_USER_PER_MINUTE)) {
                        return Mono.<ServerResponse>error(new MusicException(MusicErrorCode.RATE_LIMITED,
                            "AI requests are limited to " + AI_PER_USER_PER_MINUTE + " per minute"));
                    }
                    return UserLibraryService.readBoundedJsonObject(req, MAX_AI_BODY_BYTES)
                        .flatMap(payload -> {
                            final String safeTitle;
                            final String safeSnippet;
                            final boolean pureMusic;
                            final List<String> segLines;
                            final String cacheKey;
                            if ("theme".equals(kind)) {
                                String title = payload.path("title").asText("").trim();
                                String snippet = payload.path("snippet").asText("").trim();
                                pureMusic = payload.path("pureMusic").asBoolean(false);
                                if (title.isEmpty() && snippet.isEmpty()) {
                                    return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "title or snippet is required"));
                                }
                                safeTitle = title.substring(0, Math.min(title.length(), 120));
                                safeSnippet = snippet.substring(0, Math.min(snippet.length(), 3000));
                                segLines = List.of();
                                cacheKey = "theme|" + cfg.modelName() + "|"
                                    + sha256Full(safeTitle + "\u0000" + safeSnippet + "\u0000" + pureMusic);
                            } else {
                                safeTitle = "";
                                safeSnippet = "";
                                pureMusic = false;
                                JsonNode linesNode = payload.path("lines");
                                if (!linesNode.isArray()) {
                                    return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "lines array is required"));
                                }
                                List<String> collected = new ArrayList<>();
                                boolean anyNonBlank = false;
                                for (JsonNode n : linesNode) {
                                    String line = n.asText("");
                                    if (!line.isBlank()) anyNonBlank = true;
                                    collected.add(line);
                                }
                                if (collected.isEmpty() || collected.size() > 240 || !anyNonBlank) {
                                    return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                                        "lines must contain 1..240 non-empty items"));
                                }
                                segLines = List.copyOf(collected);
                                cacheKey = "seg|" + cfg.modelName() + "|" + sha256Full(String.join("\u0000", segLines));
                            }

                            Instant now = clock.now();
                            CachedAiEntry hit = aiResultCache.get(cacheKey);
                            if (hit != null && hit.expiresAt().isAfter(now)) {
                                return HttpSupport.okJson(hit.result(), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE);
                            }

                            String dayKey = now.toString().substring(0, 10);
                            dailyAiUsage.keySet().removeIf(k -> !dayKey.equals(k));
                            AtomicInteger counter = dailyAiUsage.computeIfAbsent(dayKey, k -> new AtomicInteger());
                            if (cfg.dailyCallLimit() > 0) {
                                if (!tryReserveDailySlot(counter, cfg.dailyCallLimit())) {
                                    return Mono.<ServerResponse>error(new MusicException(MusicErrorCode.RATE_LIMITED, "Daily AI budget exceeded"));
                                }
                            } else {
                                counter.incrementAndGet();
                            }

                            AtomicBoolean finalized = new AtomicBoolean(false);
                            return invokeOptionalAi(kind, cfg.modelName(), safeTitle, safeSnippet, pureMusic, segLines)
                                .doOnSuccess(res -> {
                                    finalized.set(true);
                                    if (res != null) {
                                        aiResultCache.put(cacheKey, new CachedAiEntry(res, clock.now().plus(AI_CACHE_TTL)));
                                    }
                                })
                                .doOnError(err -> {
                                    if (finalized.compareAndSet(false, true)) {
                                        counter.updateAndGet(v -> Math.max(0, v - 1));
                                    }
                                })
                                .doOnCancel(() -> {
                                    if (finalized.compareAndSet(false, true)) {
                                        counter.updateAndGet(v -> Math.max(0, v - 1));
                                    }
                                })
                                .flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                        });
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    boolean isAiRuntimeAvailable() {
        return OptionalAiFoundationBridge.isRuntimePresent();
    }

    Mono<Object> invokeOptionalAi(
        String kind, String modelName, String title, String snippet, boolean pureMusic, List<String> lines
    ) {
        if ("theme".equals(kind)) {
            return OptionalAiFoundationBridge.generateTheme(extensionGetter, modelName, title, snippet, pureMusic);
        }
        return OptionalAiFoundationBridge.generateSegmentation(extensionGetter, modelName, lines);
    }

    private static boolean tryReserveDailySlot(AtomicInteger counter, int limit) {
        while (true) {
            int cur = counter.get();
            if (cur >= limit) return false;
            if (counter.compareAndSet(cur, cur + 1)) return true;
        }
    }

    private static String sha256Full(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ClientConfigPolicy requirePolicy(String clientId) {
        ClientConfigPolicy p = policies.get(clientId);
        if (p == null) {
            throw new MusicException(MusicErrorCode.NOT_FOUND, "Unknown config client: " + clientId);
        }
        return p;
    }

    private void loadBundledPolicy(String clientId) {
        ClassPathResource res = new ClassPathResource("config-clients/" + clientId + ".json", getClass().getClassLoader());
        if (!res.exists()) {
            policies.put(clientId, new ClientConfigPolicy(clientId, 1, ClientConfigPolicy.DEFAULT_MAX_BYTES,
                ClientConfigPolicy.DEFAULT_MAX_DEPTH, Map.of()));
            return;
        }
        try (InputStream in = res.getInputStream()) {
            policies.put(clientId, ClientConfigPolicy.load(in));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load config policy for " + clientId, e);
        }
    }

    private Mono<Void> enforcePublicReadRateLimit(ServerRequest req, String bucket) {
        if (settings == null || limiter == null) return Mono.empty();
        return settings.network().flatMap(net -> {
            String ip = MusicSettings.resolveClientIp(req, net);
            if (!limiter.tryAcquire("pub:" + bucket + ":" + ip, net.rateLimitPublicPerMinute())) {
                return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "Rate limit exceeded"));
            }
            return Mono.empty();
        });
    }

    private Mono<Void> enforceUserConfigRateLimit(RequestGuard.ResolvedCaller caller, boolean write) {
        if (settings == null || limiter == null) return Mono.empty();
        return settings.network().flatMap(net -> {
            int limit = write ? Math.min(60, net.rateLimitUserPerMinute()) : net.rateLimitUserPerMinute();
            String bucket = (write ? "pub:cfg-write:" : "pub:cfg-read:") + caller.ownerKey();
            if (!limiter.tryAcquire(bucket, limit)) {
                return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "User rate limit exceeded"));
            }
            return Mono.empty();
        });
    }

    private Mono<Void> enforceLinkResolveRateLimit(ServerRequest req, RequestGuard.ResolvedCaller caller) {
        if (settings == null || limiter == null) return Mono.empty();
        return settings.network().flatMap(net -> {
            String ip = MusicSettings.resolveClientIp(req, net);
            if (!limiter.tryAcquire("pub:link-ip:" + ip, net.rateLimitPublicPerMinute())) {
                return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "IP rate limit exceeded"));
            }
            if (!limiter.tryAcquire("pub:link-user:" + caller.ownerKey(), net.rateLimitUserPerMinute())) {
                return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "User rate limit exceeded"));
            }
            return Mono.empty();
        });
    }

    private static Mono<ClientConfigExtension> verifyConfigOwnership(ClientConfigExtension ext, String callerOwnerKey) {
        String storedOwner = ext.getSpec() == null ? null : ext.getSpec().getOwnerKey();
        if (storedOwner != null && !storedOwner.equals(callerOwnerKey)) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Config ownership mismatch"));
        }
        return Mono.just(ext);
    }

    private static String sha256Short(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(d).substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
