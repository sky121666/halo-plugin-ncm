package cn.sky.ncm.endpoint;

import cn.sky.ncm.security.NcmRequestSecurity;
import static cn.sky.ncm.endpoint.EndpointSupport.anyBody;
import static cn.sky.ncm.endpoint.EndpointSupport.apiName;
import static cn.sky.ncm.endpoint.EndpointSupport.apiNameParam;
import static cn.sky.ncm.endpoint.EndpointSupport.ok;
import static cn.sky.ncm.endpoint.EndpointSupport.op;
import static cn.sky.ncm.endpoint.EndpointSupport.returns;
import static cn.sky.ncm.endpoint.EndpointSupport.returnsAny;

import cn.sky.ncm.api.ApiRegistry;
import cn.sky.ncm.endpoint.dto.NcmApiMeta;
import cn.sky.ncm.endpoint.dto.NcmApiMetaList;
import cn.sky.ncm.gateway.NcmGateway;
import cn.sky.ncm.gateway.AdminOperationPolicy;
import java.util.List;
import java.util.Set;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/**
 * 前台接口：
 * <pre>
 * GET|POST /apis/api.ncm.5ee.net/v1alpha1/public/{name}     公开接口（匿名可用）
 * GET|POST /apis/api.ncm.5ee.net/v1alpha1/personal/{name}   个人 / 写操作接口（需登录 Halo）；
 *                                                             写操作只能 POST，并带请求头 X-NCM-Request: 1
 * GET      /apis/api.ncm.5ee.net/v1alpha1/meta/apis         接口清单与移植状态
 * </pre>
 */
@Component
public class NcmApiEndpoint implements CustomEndpoint {

    static final String TAG = "api.ncm.5ee.net/v1alpha1/Ncm";
    private static final Set<String> PUBLIC = Set.of("public");
    private static final Set<String> PERSONAL_READ = Set.of("personal");
    private static final Set<String> PERSONAL = Set.of("personal", "write");

    private final NcmGateway gateway;
    private final ApiRegistry registry;

    public NcmApiEndpoint(NcmGateway gateway, ApiRegistry registry) {
        this.gateway = gateway;
        this.registry = registry;
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("public/{name}", r -> invoke(r, PUBLIC), b -> returnsAny(apiNameParam(
                op(b, "InvokePublicNcmApi", TAG, "使用网易云游客身份读取公开数据。接口名、用途和已核实的参数见 GET /meta/apis。"))))
            .POST("public/{name}", r -> NcmRequestSecurity.privateEndpoint(r, request -> invoke(request, PUBLIC)), b -> returnsAny(anyBody(apiNameParam(
                op(b, "InvokePublicNcmApiByPost", TAG, "用 POST 调用公开能力，需要相应 Halo 权限")))))
            .GET("personal/{name}", r -> NcmRequestSecurity.privateEndpoint(r, request -> invoke(request, PERSONAL_READ)), b -> returnsAny(apiNameParam(
                op(b, "InvokePersonalNcmApi", TAG, "使用当前 Halo 用户绑定的网易云账号读取数据。接口名、用途和已核实的参数见 GET /meta/apis。"))))
            .POST("personal/{name}", r -> EndpointSupport.writeUsername(r).then(Mono.defer(() -> invoke(r, PERSONAL))),
                b -> returnsAny(anyBody(apiNameParam(
                op(b, "InvokePersonalNcmApiByPost", TAG,
                    "调用本人账号的读写能力，需 Halo 授权并通过本站写入校验。"
                        + "请求体支持 JSON 和 URL 编码表单，上限 64 KiB。接口用途和访问条件见 GET /meta/apis。")))))
            .GET("meta/apis", this::listApis, b -> returns(
                op(b, "ListNcmApis", TAG, "查询网易云接口目录，返回每项的用途、已核实的参数说明、调用路径和访问条件。"), NcmApiMetaList.class))
            .build();
    }

    Mono<ServerResponse> invoke(ServerRequest r, Set<String> tiers) {
        apiName(r);
        return gateway.invoke(r, tiers);
    }

    Mono<ServerResponse> listApis(ServerRequest request) {
        return ok(Mono.fromSupplier(() -> {
            var catalog = new NcmApiMetaList();
            var list = registry.all().stream().map(d -> {
                var n = new NcmApiMeta();
                n.setName(d.name());
                n.setTier(d.tier());
                n.setStatus(d.status());
                boolean publicRead = PUBLIC.contains(d.tier());
                boolean callable = d.executable() && (publicRead || PERSONAL.contains(d.tier()));
                boolean adminOnly = AdminOperationPolicy.adminOnly(d);
                n.setPath(callable ? (publicRead ? "/public/" : "/personal/") + d.name() : "");
                n.setOpen(callable);
                n.setDebuggable(false);
                n.setAdminOnly(adminOnly);
                n.setDescription(registry.description(d.name()));
                n.setParameters(registry.parameters(d.name()));
                n.setAccess(callable ? accessFor(d.tier(), adminOnly) : List.of());
                return n;
            }).toList();
            catalog.setItems(list);
            catalog.setTotal(list.size());
            return catalog;
        }), NcmApiMetaList.class);
    }

    private static List<NcmApiMeta.Access> accessFor(String tier, boolean adminOnly) {
        if (PUBLIC.contains(tier)) {
            return List.of(new NcmApiMeta.Access("GET", "anonymous", "guest", false),
                new NcmApiMeta.Access("POST", "authenticated", "guest", false));
        }
        String requiredIdentity = adminOnly ? "super-admin" : "authenticated";
        var post = new NcmApiMeta.Access("POST", requiredIdentity, "own-binding", true);
        if (PERSONAL_READ.contains(tier)) {
            return List.of(new NcmApiMeta.Access("GET", requiredIdentity, "own-binding", false), post);
        }
        return List.of(post);
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.ncm.5ee.net/v1alpha1");
    }
}
