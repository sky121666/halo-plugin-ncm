package cn.sky.ncm.gateway;

import cn.sky.ncm.api.ApiDef;
import cn.sky.ncm.api.ApiExecutor;
import cn.sky.ncm.api.ApiRegistry;
import cn.sky.ncm.api.PublicPlaylistReads;
import cn.sky.ncm.bootstrap.NcmBootstrap;
import cn.sky.ncm.client.NcmClient;
import cn.sky.ncm.client.NcmResponse;
import cn.sky.ncm.client.RequestOptions;
import cn.sky.ncm.me.MeIdentity;
import cn.sky.ncm.me.MeParams;
import cn.sky.ncm.me.MeService;
import cn.sky.ncm.security.ClientIp;
import cn.sky.ncm.security.RateLimiter;
import cn.sky.ncm.setting.AdvancedSetting;
import cn.sky.ncm.setting.SettingService;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.FormHttpMessageReader;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

/** 所有接口调用的统一入口：查描述 → 校验等级 → 解析身份 → 缓存 → 执行。 */
@Slf4j
@Component
public class NcmGateway {

    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final ResolvableType FORM_TYPE =
        ResolvableType.forClassWithGenerics(MultiValueMap.class, String.class, String.class);
    private static final FormHttpMessageReader FORM_READER = new FormHttpMessageReader();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> OWN_UID_OPERATIONS =
        Set.of("user_binding", "likelist", "user_record", "msg_comments", "song_like");
    private static final Set<String> CLOUD_TRACK_OPERATIONS = Set.of("cloud_match", "cloud_lyric_get");
    private final ApiRegistry registry;
    private final ApiExecutor executor;
    private final PublicPlaylistReads publicPlaylists;
    private final IdentityResolver resolver;
    private final SettingService settings;
    private final ResponseCache cache;
    private final NcmBootstrap bootstrap;
    private final RateLimiter limiter;
    private final MeService me;

    static {
        FORM_READER.setMaxInMemorySize(MAX_BODY_BYTES);
    }

    public NcmGateway(ApiRegistry registry, ApiExecutor executor, IdentityResolver resolver,
                      SettingService settings, ResponseCache cache, NcmBootstrap bootstrap, RateLimiter limiter,
                      MeService me) {
        this.limiter = limiter;
        this.registry = registry;
        this.executor = executor;
        this.publicPlaylists = new PublicPlaylistReads(registry, executor);
        this.resolver = resolver;
        this.settings = settings;
        this.cache = cache;
        this.bootstrap = bootstrap;
        this.me = me;
    }

    public Mono<ServerResponse> invoke(ServerRequest request, Set<String> allowedTiers) {
        String name = request.pathVariable("name");
        ApiDef def = registry.find(name).orElse(null);
        if (def == null) {
            return respond(NcmResponse.error(404, "没有这个接口: " + name));
        }
        if (!allowedTiers.contains(def.tier())) {
            return respond(NcmResponse.error(403, "接口 " + name + " 属于 " + def.tier() + " 等级，不能从这个路径调用"));
        }
        if (def.disabled()) {
            return respond(NcmResponse.error(403, "经 Halo 转发文件的上传接口已停用"));
        }
        if (!def.executable()) {
            return respond(NcmResponse.error(501, "接口 " + name + " 尚未移植（" + def.status() + "）"));
        }
        NcmResponse denied = mutationGuard(request.method(), request.headers().firstHeader(REQUEST_HEADER), def.tier());
        if (denied != null) {
            return respond(denied);
        }
        if (request.method() == HttpMethod.POST) {
            if (request.headers().contentType().filter(type -> "multipart".equalsIgnoreCase(type.getType())).isPresent()) {
                return respond(NcmResponse.error(415, "请提交 JSON 或 URL 编码表单"));
            }
            if (request.headers().contentLength().orElse(0) > MAX_BODY_BYTES) {
                return respond(NcmResponse.error(413, "请求体不能超过 64 KiB"));
            }
        }
        return publicPostAllowed(request, def).flatMap(publicAllowed -> !publicAllowed
            ? respond(NcmResponse.error(401, "公开接口的 POST 调用需要 Halo 登录"))
            : adminAllowed(def)
            .flatMap(allowed -> allowed ? invokeAllowed(request, def)
                : respond(NcmResponse.error(403, "该操作仅允许 Halo 超级管理员调用"))));
    }

    private Mono<Boolean> publicPostAllowed(ServerRequest request, ApiDef def) {
        if (!"public".equals(def.tier()) || request.method() != HttpMethod.POST) {
            return Mono.just(true);
        }
        return IdentityResolver.currentAuthentication().hasElement();
    }

    private Mono<Boolean> adminAllowed(ApiDef def) {
        if (!AdminOperationPolicy.adminOnly(def)) {
            return Mono.just(true);
        }
        return IdentityResolver.currentAuthentication()
            .map(AdminOperationPolicy::isAdmin)
            .defaultIfEmpty(false);
    }

    private Mono<ServerResponse> invokeAllowed(ServerRequest request, ApiDef def) {
        return settings.advanced().flatMap(adv -> rateLimit(request, def, adv)
            .flatMap(allowed -> !allowed
                ? respond(NcmResponse.error(429, "请求太频繁，请稍后再试"))
                : execute(request, def, adv)
                .map(response -> "user_binding".equals(def.name()) ? bindingStatus(response) : response)
                .flatMap(this::respond)
                .onErrorResume(e -> !(e instanceof ResponseStatusException), e -> unexpected(def.name(), e))));
    }

    private Mono<NcmResponse> execute(ServerRequest request, ApiDef def, AdvancedSetting adv) {
        boolean isGet = request.method() == HttpMethod.GET;
        return readParams(request)
            .flatMap(query -> {
                query.remove("cookie");
                return resolveIdentity(def).flatMap(identity -> bootstrap.ready()
                    .then(Mono.defer(() -> authorizeOperation(def, query, identity)))
                    .flatMap(id -> call(def, query, id, adv, isGet)
                        .flatMap(response -> resolver.observeResponse(id, response))));
            });
    }

    private record OperationIdentity(Identity upstream, MeIdentity owner) {
    }

    private Mono<OperationIdentity> resolveIdentity(ApiDef def) {
        if (playlistParameter(def) == null && !CLOUD_TRACK_OPERATIONS.contains(def.name())
            && !OWN_UID_OPERATIONS.contains(def.name())) {
            return resolver.resolve(def.tier()).map(id -> new OperationIdentity(id, null));
        }
        return IdentityResolver.currentUsername()
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")))
            .flatMap(me::identity)
            .map(owner -> new OperationIdentity(Identity.bound(owner.username(), owner.credentials()), owner));
    }

    private static String playlistParameter(ApiDef def) {
        return switch (def.name()) {
            case "playlist_delete", "playlist_desc_update", "playlist_name_update", "playlist_tags_update",
                "playlist_update", "playlist_privacy", "playlist_track_delete" -> "id";
            case "playlist_tracks", "playlist_track_add", "song_order_update", "playmode_intelligence_list" -> "pid";
            default -> null;
        };
    }

    private Mono<Identity> authorizeOperation(ApiDef def, Map<String, String> query, OperationIdentity identity) {
        MeIdentity owner = identity.owner();
        if (owner == null) {
            return Mono.just(identity.upstream());
        }
        if (OWN_UID_OPERATIONS.contains(def.name())) {
            return me.authorizeOwnUid(owner, query.get("uid")).map(uid -> {
                query.put("uid", uid);
                return identity.upstream();
            });
        }
        if (CLOUD_TRACK_OPERATIONS.contains(def.name())) {
            String song = MeParams.id(query.get("sid"), "云盘曲目 ID");
            query.put("sid", song);
            return me.authorizeCloudTrack(owner, song, query.get("uid")).map(uid -> {
                query.put("uid", uid);
                return identity.upstream();
            });
        }
        String parameter = playlistParameter(def);
        String playlist = MeParams.id(query.get(parameter), "歌单 ID");
        query.put(parameter, playlist);
        if ("playmode_intelligence_list".equals(def.name())) {
            return me.authorizePlaylistRead(owner, playlist).thenReturn(identity.upstream());
        }
        return me.authorizePlaylistChange(owner, playlist, "playlist_delete".equals(def.name()))
            .thenReturn(identity.upstream());
    }

    static NcmResponse bindingStatus(NcmResponse response) {
        if (!response.ok()) {
            return NcmResponse.error(response.status(), "读取网易云绑定状态失败");
        }
        var source = response.bodyObject().path("bindings");
        if (!source.isArray()) {
            return NcmResponse.error(502, "网易云返回的绑定状态无效");
        }
        var safe = JsonNodeFactory.instance.objectNode().put("code", 200);
        var bindings = safe.putArray("bindings");
        for (var binding : source) {
            var type = binding.path("type");
            if (type.isIntegralNumber() && type.canConvertToInt()) {
                var item = bindings.addObject().put("type", type.asInt());
                var expired = binding.path("expired");
                if (expired.isBoolean()) {
                    item.put("expired", expired.asBoolean());
                }
            }
        }
        return NcmResponse.ok(safe, List.of());
    }

    Mono<ServerResponse> unexpected(String api, Throwable e) {
        log.error("[ncm] 调用接口 {} 时插件内部出错（{}）", api, e.getClass().getSimpleName());
        return respond(NcmResponse.error(500, "插件内部错误，详情见 Halo 日志"));
    }

    /** 会修改数据或登录状态的等级：只能用 POST，并且要带 {@link #REQUEST_HEADER}。 */
    public static final Set<String> MUTATING_TIERS = Set.of("write", "auth", "admin");
    /**
     * 防跨站请求伪造：跨站的链接、图片、表单都没法带自定义请求头，跨站脚本带自定义请求头会先触发 CORS 预检并被拒绝。
     * Halo 对 /apis/** 不做 CSRF 校验，所以由插件自己检查。
     */
    public static final String REQUEST_HEADER = "X-NCM-Request";

    /**
     * write / auth / admin 等级的接口：不是 POST 时 405，没带 X-NCM-Request: 1 时 403；其他情况返回 null（放行）。
     */
    public static NcmResponse mutationGuard(HttpMethod method, String header, String tier) {
        if (!MUTATING_TIERS.contains(tier)) {
            return null;
        }
        if (method != HttpMethod.POST) {
            return NcmResponse.error(405, "这个接口会修改数据或登录状态，只能用 POST 调用，并带上请求头 " + REQUEST_HEADER + ": 1");
        }
        if (!"1".equals(header == null ? null : header.trim())) {
            return NcmResponse.error(403, "缺少请求头 " + REQUEST_HEADER + ": 1（防止跨站请求伪造）");
        }
        return null;
    }

    /** 公开接口按 IP 限流，个人和写操作按 Halo 用户名限流。 */
    Mono<Boolean> rateLimit(ServerRequest request, ApiDef def, AdvancedSetting adv) {
        if ("public".equals(def.tier())) {
            return Mono.fromSupplier(() -> allowPublic(request, adv, limiter));
        }
        String ip = clientIp(request, adv);
        return IdentityResolver.currentUsername()
            .map(u -> limiter.tryAcquire("user:" + u, adv.userLimit()))
            .switchIfEmpty(Mono.fromSupplier(() -> limiter.tryAcquire("ip:" + ip, adv.publicLimit())));
    }

    public static boolean allowPublic(ServerRequest request, AdvancedSetting advanced, RateLimiter limiter) {
        String ip = clientIp(request, advanced);
        return limiter.tryAcquire("ip:" + ip, advanced.publicLimit())
            && limiter.tryAcquire("ncm:public-total", 600);
    }

    /** 访客 IP：只有请求来自可信代理时才看 X-Forwarded-For（从右往左取）/ X-Real-IP，见 {@link ClientIp}。 */
    public static String clientIp(ServerRequest request, AdvancedSetting adv) {
        return ClientIp.resolve(request, adv);
    }

    private Mono<NcmResponse> call(ApiDef def, Map<String, String> query, Identity id, AdvancedSetting setting,
                                   boolean isGet) {
        RequestOptions options = new RequestOptions(def.crypto(), id.cookie(), null, setting.realIp(),
            setting.useRandomCnIp());
        if (PublicPlaylistReads.NAMES.contains(def.name())) {
            return publicPlaylists.read(def, query, options);
        }
        boolean cacheable = isGet && "public".equals(def.tier()) && !def.name().startsWith("song_url")
            && setting.apiCacheTtl() > 0;
        if (!cacheable) {
            return executor.execute(def, query, options);
        }
        var key = new ResponseCache.Key("gateway:" + id.kind(), def.name(), registry.cacheQuery(def, query));
        return cache.getOrLoad(key, setting.apiCacheTtl(), () -> executor.execute(def, query, options));
    }

    /** 合并 query string 与 POST 的 JSON / URL 编码表单参数。 */
    static Mono<Map<String, String>> readParams(ServerRequest request) {
        Map<String, String> q = new TreeMap<>(request.queryParams().toSingleValueMap());
        if (request.method() != HttpMethod.POST) {
            return Mono.just(q);
        }
        MediaType ct = request.headers().contentType().orElse(MediaType.APPLICATION_JSON);
        if (MediaType.APPLICATION_FORM_URLENCODED.isCompatibleWith(ct)) {
            return FORM_READER.readMono(FORM_TYPE, request.exchange().getRequest(), Map.of())
                .onErrorMap(DataBufferLimitException.class, error -> bodyTooLarge())
                .onErrorMap(IllegalArgumentException.class, error -> new ServerWebInputException("表单格式无效"))
                .map(form -> {
                    q.putAll(form.toSingleValueMap());
                    return q;
                }).defaultIfEmpty(q);
        }
        return DataBufferUtils.join(request.body(BodyExtractors.toDataBuffers()), MAX_BODY_BYTES)
            .onErrorMap(DataBufferLimitException.class, error -> bodyTooLarge())
            .map(buffer -> {
                try {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    Map<String, Object> body = JSON.readValue(bytes, new TypeReference<Map<String, Object>>() {
                    });
                    if (body == null) throw new ServerWebInputException("缺少请求体");
                    return body;
                } catch (IOException e) {
                    throw new ServerWebInputException("请求体不是有效的 JSON");
                } finally {
                    DataBufferUtils.release(buffer);
                }
            })
            .map(body -> {
                body.forEach((k, v) -> {
                    if (v != null) {
                        q.put(k, v instanceof String s ? s : NcmClient.toJson(v));
                    }
                });
                return q;
            })
            .defaultIfEmpty(q);
    }

    private static ResponseStatusException bodyTooLarge() {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "请求体不能超过 64 KiB");
    }

    Mono<ServerResponse> respond(NcmResponse r) {
        if (r.redirect() != null) {
            // 音频地址二十分钟左右就会过期，不能让浏览器缓存这次跳转
            return ServerResponse.status(302).location(URI.create(r.redirect()))
                .header("Cache-Control", "no-store").build();
        }
        // 自己序列化成字符串：Halo 2.23+（Spring Boot 4）默认用 Jackson 3 编码，不认 Jackson 2 的 JsonNode
        return ServerResponse.status(r.status()).cacheControl(CacheControl.noStore().cachePrivate())
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(NcmClient.toJson(r.body()));
    }

}
