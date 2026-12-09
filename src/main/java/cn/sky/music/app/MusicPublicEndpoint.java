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
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final HexFormat HEX = HexFormat.of();

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final MusicAccessService access;
    private final RequestGuard guard;
    private final ReactiveExtensionClient client;
    private final MusicSettings settings;
    private final ExtensionGetter extensionGetter;
    private final Map<String, ClientConfigPolicy> policies = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> dailyAiUsage = new ConcurrentHashMap<>();

    @Autowired
    public MusicPublicEndpoint(
        ProviderRegistry registry,
        AccountPoolService poolService,
        MusicAccessService access,
        RequestGuard guard,
        ReactiveExtensionClient client,
        MusicSettings settings,
        ObjectProvider<ExtensionGetter> extensionGetterProvider
    ) {
        this(registry, poolService, access, guard, client, settings,
            extensionGetterProvider == null ? null : extensionGetterProvider.getIfAvailable());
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
        this.registry = registry;
        this.poolService = poolService;
        this.access = access;
        this.guard = guard;
        this.client = client;
        this.settings = settings;
        this.extensionGetter = extensionGetter;
        loadBundledPolicy("folia");
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.music.5ee.net/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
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
                Map.class))
            .POST("/config-defaults/{client}/rollback", this::rollbackConfigDefaults, b -> okJson(
                writeHeader(pathParam(b.operationId("RollbackMusicConfigDefaults").tag(TAG)
                    .description("管理员将站点默认前端偏好恢复至上一版本。"),
                    "client", "客户端标识（如 folia）")),
                Map.class))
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
                writeHeader(pathParam(b.operationId("DeleteMyMusicConfig").tag(TAG)
                    .description("清除当前登录用户的云端偏好配置，回退继承站点默认。"),
                    "client", "客户端标识（如 folia）")),
                Map.class))
            .GET("/ai-status", this::aiStatus, b -> okJson(
                b.operationId("GetMusicAiStatus").tag(TAG)
                    .description("查询音乐 AI 能力开关、运行时插件状态与当日全站额度使用情况。"),
                Map.class))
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

    private Mono<ServerResponse> listProviders(ServerRequest req) {
        return guard.resolveCaller(req)
            .flatMap(caller -> Flux.fromIterable(registry.all())
                .concatMap(p -> poolService.getOrCreatePool(p.descriptor().id())
                    .map(pool -> access.describeForCaller(p, pool.getSpec(), caller)))
                .collectList()
                .flatMap(items -> HttpSupport.okJson(Map.of("items", items), HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE)))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> configDefaults(ServerRequest req) {
        return Mono.defer(() -> {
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
                    body.put("config", policy.sanitizeOrEmpty(ext.getSpec().getPayloadJson(), true));
                    return body;
                })
                .defaultIfEmpty(Map.of(
                    "client", policy.client(),
                    "schemaVersion", policy.schemaVersion(),
                    "revision", 0L,
                    "hasPrevious", false,
                    "config", MAPPER.createObjectNode()))
                .flatMap(body -> HttpSupport.okJson(body, "public, max-age=0, s-maxage=60"));
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putConfigDefaults(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String clientId = req.pathVariable("client");
            ClientConfigPolicy policy = requirePolicy(clientId);
            return guard.requireSuperAdmin(req)
                .then(req.bodyToMono(String.class).defaultIfEmpty("{}"))
                .flatMap(raw -> {
                    if (raw.getBytes(StandardCharsets.UTF_8).length > policy.maxBytes() + 1024) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Request body too large"));
                    }
                    final JsonNode envelope;
                    try {
                        envelope = MAPPER.readTree(raw);
                    } catch (Exception e) {
                        return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid JSON", e));
                    }
                    Long expectedRev = envelope.has("expectedRevision") && envelope.get("expectedRevision").isNumber()
                        ? envelope.get("expectedRevision").asLong() : null;
                    String configJson = envelope.has("config") ? envelope.get("config").toString() : raw;
                    var sanitized = policy.validateAndFilter(configJson, true);
                    String extName = ClientConfigExtension.siteDefaultsName(clientId);
                    return client.fetch(ClientConfigExtension.class, extName)
                        .flatMap(existing -> {
                            if (expectedRev != null && existing.getSpec().getRevision() != expectedRev) {
                                return Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                                    "Site default revision conflict (current=" + existing.getSpec().getRevision() + ")"));
                            }
                            existing.getSpec().setPreviousPayloadJson(existing.getSpec().getPayloadJson());
                            existing.getSpec().setRevision(existing.getSpec().getRevision() + 1);
                            existing.getSpec().setSchemaVersion(policy.schemaVersion());
                            existing.getSpec().setPayloadJson(sanitized.accepted().toString());
                            existing.getSpec().setUpdatedAt(Instant.now());
                            return client.update(existing);
                        })
                        .switchIfEmpty(Mono.defer(() -> {
                            if (expectedRev != null && expectedRev != 0L) {
                                return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Site default config does not exist yet"));
                            }
                            ClientConfigExtension fresh = ClientConfigExtension.create(extName, clientId, null);
                            fresh.getSpec().setSchemaVersion(policy.schemaVersion());
                            fresh.getSpec().setPayloadJson(sanitized.accepted().toString());
                            return client.create(fresh);
                        }))
                        .flatMap(saved -> HttpSupport.okJson(Map.of(
                            "client", clientId,
                            "schemaVersion", policy.schemaVersion(),
                            "revision", saved.getSpec().getRevision(),
                            "hasPrevious", saved.getSpec().getPreviousPayloadJson() != null
                                && !saved.getSpec().getPreviousPayloadJson().isBlank(),
                            "config", sanitized.accepted(),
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
            return guard.requireSuperAdmin(req)
                .then(client.fetch(ClientConfigExtension.class, extName))
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "No published site defaults to roll back")))
                .flatMap(existing -> {
                    String prev = existing.getSpec().getPreviousPayloadJson();
                    if (prev == null || prev.isBlank()) {
                        return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "No previous site default snapshot available"));
                    }
                    var restored = policy.sanitizeOrEmpty(prev, true);
                    existing.getSpec().setPreviousPayloadJson(existing.getSpec().getPayloadJson());
                    existing.getSpec().setPayloadJson(restored.toString());
                    existing.getSpec().setRevision(existing.getSpec().getRevision() + 1);
                    existing.getSpec().setUpdatedAt(Instant.now());
                    return client.update(existing)
                        .flatMap(saved -> HttpSupport.okJson(Map.of(
                            "client", clientId,
                            "schemaVersion", policy.schemaVersion(),
                            "revision", saved.getSpec().getRevision(),
                            "hasPrevious", true,
                            "config", restored),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> getMyConfig(ServerRequest req) {
        String clientId = req.pathVariable("client");
        ClientConfigPolicy policy = requirePolicy(clientId);
        return guard.requireAuthenticated(req)
            .flatMap(caller -> client.fetch(ClientConfigExtension.class,
                    ClientConfigExtension.userConfigName(clientId, sha256Short(caller.ownerKey())))
                .map(ext -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("client", clientId);
                    body.put("schemaVersion", policy.schemaVersion());
                    body.put("revision", ext.getSpec().getRevision());
                    body.put("config", policy.sanitizeOrEmpty(ext.getSpec().getPayloadJson(), false));
                    return body;
                })
                .defaultIfEmpty(Map.of(
                    "client", clientId,
                    "schemaVersion", policy.schemaVersion(),
                    "revision", 0L,
                    "config", MAPPER.createObjectNode())))
            .flatMap(body -> HttpSupport.okJson(body, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE))
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> putMyConfig(ServerRequest req) {
        return Mono.defer(() -> {
            guard.assertSameOriginWrite(req);
            String clientId = req.pathVariable("client");
            ClientConfigPolicy policy = requirePolicy(clientId);
            return guard.requireAuthenticated(req)
                .flatMap(caller -> req.bodyToMono(String.class).defaultIfEmpty("{}")
                    .flatMap(raw -> {
                        if (raw.getBytes(StandardCharsets.UTF_8).length > policy.maxBytes() + 1024) {
                            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Request body too large"));
                        }
                        final JsonNode envelope;
                        try {
                            envelope = MAPPER.readTree(raw);
                        } catch (Exception e) {
                            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid JSON", e));
                        }
                        Long expectedRev = envelope.has("expectedRevision") && envelope.get("expectedRevision").isNumber()
                            ? envelope.get("expectedRevision").asLong() : null;
                        String configJson = envelope.has("config") ? envelope.get("config").toString() : raw;
                        var sanitized = policy.validateAndFilter(configJson, false);
                        String extName = ClientConfigExtension.userConfigName(clientId, sha256Short(caller.ownerKey()));
                        return client.fetch(ClientConfigExtension.class, extName)
                            .flatMap(existing -> {
                                if (expectedRev != null && existing.getSpec().getRevision() != expectedRev) {
                                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT,
                                        "Config revision conflict (current=" + existing.getSpec().getRevision() + ")"));
                                }
                                existing.getSpec().setRevision(existing.getSpec().getRevision() + 1);
                                existing.getSpec().setSchemaVersion(policy.schemaVersion());
                                existing.getSpec().setPayloadJson(sanitized.accepted().toString());
                                existing.getSpec().setUpdatedAt(Instant.now());
                                return client.update(existing);
                            })
                            .switchIfEmpty(Mono.defer(() -> {
                                if (expectedRev != null && expectedRev != 0L) {
                                    return Mono.error(new MusicException(MusicErrorCode.CONFLICT, "Config does not exist yet"));
                                }
                                ClientConfigExtension fresh = ClientConfigExtension.create(extName, clientId, caller.ownerKey());
                                fresh.getSpec().setSchemaVersion(policy.schemaVersion());
                                fresh.getSpec().setPayloadJson(sanitized.accepted().toString());
                                return client.create(fresh);
                            }))
                            .flatMap(saved -> HttpSupport.okJson(Map.of(
                                "client", clientId,
                                "schemaVersion", policy.schemaVersion(),
                                "revision", saved.getSpec().getRevision(),
                                "config", sanitized.accepted(),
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
                .flatMap(caller -> {
                    String extName = ClientConfigExtension.userConfigName(clientId, sha256Short(caller.ownerKey()));
                    return client.fetch(ClientConfigExtension.class, extName)
                        .flatMap(existing -> client.delete(existing).thenReturn(true))
                        .defaultIfEmpty(false)
                        .flatMap(deleted -> HttpSupport.okJson(Map.of(
                            "client", clientId,
                            "cleared", true,
                            "existed", deleted,
                            "revision", 0L),
                            HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> aiStatus(ServerRequest req) {
        return guard.requireAuthenticated(req)
            .then(settings.ai())
            .flatMap(cfg -> {
                boolean runtime = OptionalAiFoundationBridge.isRuntimePresent();
                String dayKey = Instant.now().toString().substring(0, 10);
                AtomicInteger counter = dailyAiUsage.get(dayKey);
                int used = counter == null ? 0 : counter.get();
                boolean withinBudget = cfg.dailyCallLimit() <= 0 || used < cfg.dailyCallLimit();
                return HttpSupport.okJson(Map.of(
                    "enabled", cfg.enabled(),
                    "runtimePresent", runtime,
                    "available", cfg.enabled() && runtime && withinBudget,
                    "dailyCallLimit", cfg.dailyCallLimit(),
                    "usedToday", used),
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
                .then(settings.ai())
                .flatMap(cfg -> {
                    if (!cfg.enabled()) {
                        return Mono.<ServerResponse>error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "AI feature is disabled"));
                    }
                    String dayKey = Instant.now().toString().substring(0, 10);
                    int used = dailyAiUsage.computeIfAbsent(dayKey, k -> new AtomicInteger()).incrementAndGet();
                    if (cfg.dailyCallLimit() > 0 && used > cfg.dailyCallLimit()) {
                        return Mono.<ServerResponse>error(new MusicException(MusicErrorCode.RATE_LIMITED, "Daily AI budget exceeded"));
                    }
                    return req.bodyToMono(String.class).defaultIfEmpty("{}")
                        .flatMap(raw -> {
                            final JsonNode payload;
                            try {
                                payload = MAPPER.readTree(raw);
                            } catch (Exception e) {
                                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid JSON", e));
                            }
                            Mono<Object> call;
                            if ("theme".equals(kind)) {
                                String title = payload.path("title").asText("");
                                String snippet = payload.path("snippet").asText("");
                                boolean pureMusic = payload.path("pureMusic").asBoolean(false);
                                call = OptionalAiFoundationBridge.generateTheme(extensionGetter, title, snippet, pureMusic);
                            } else {
                                java.util.List<String> lines = new java.util.ArrayList<>();
                                for (JsonNode n : payload.path("lines")) {
                                    lines.add(n.asText(""));
                                }
                                call = OptionalAiFoundationBridge.generateSegmentation(extensionGetter, lines);
                            }
                            return call.flatMap(res -> HttpSupport.okJson(res, HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE));
                        });
                });
        }).onErrorResume(HttpSupport::handleError);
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

    private static String sha256Short(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(d).substring(0, 24);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
