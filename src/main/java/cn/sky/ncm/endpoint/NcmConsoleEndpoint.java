package cn.sky.ncm.endpoint;

import static cn.sky.ncm.endpoint.EndpointSupport.op;
import static cn.sky.ncm.endpoint.EndpointSupport.privateOk;
import static cn.sky.ncm.endpoint.EndpointSupport.returns;
import static cn.sky.ncm.endpoint.EndpointSupport.writeHeader;
import static cn.sky.ncm.endpoint.EndpointSupport.writeUsername;

import cn.sky.ncm.bootstrap.NcmBootstrap;
import cn.sky.ncm.endpoint.dto.NcmDeviceStatus;
import cn.sky.ncm.endpoint.dto.NcmGuestStatus;
import cn.sky.ncm.security.NcmRequestSecurity;
import java.time.Instant;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/**
 * 后台游客摘要与维护接口分别授权。
 * <pre>
 * GET      /apis/console.api.ncm.5ee.net/v1alpha1/guest-status/-              游客状态摘要
 * GET      /apis/console.api.ncm.5ee.net/v1alpha1/device                      设备状态
 * POST     /apis/console.api.ncm.5ee.net/v1alpha1/device/refresh              重新获取 xeapi 公钥并注册游客
 * POST     /apis/console.api.ncm.5ee.net/v1alpha1/device/reset                换一个全新的设备身份
 * </pre>
 */
@Component
public class NcmConsoleEndpoint implements CustomEndpoint {

    static final String TAG_GUEST = "console.api.ncm.5ee.net/v1alpha1/GuestStatus";
    static final String TAG_DEVICE = "console.api.ncm.5ee.net/v1alpha1/Device";
    private final NcmBootstrap bootstrap;

    public NcmConsoleEndpoint(NcmBootstrap bootstrap) {
        this.bootstrap = bootstrap;
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            // ---------- 设备 ----------
            .GET("guest-status/-", this::guestStatus, b -> returns(
                op(b, "GetNcmGuestStatus", TAG_GUEST, "读取游客会话摘要"), NcmGuestStatus.class))
            .GET("device", r -> privateOk(Mono.fromSupplier(bootstrap::status), NcmDeviceStatus.class),
                b -> returns(op(b, "GetNcmDeviceStatus", TAG_DEVICE, "获取设备身份与运行状态"), NcmDeviceStatus.class))
            .POST("device/refresh", r -> privateOk(writeUsername(r).then(Mono.defer(bootstrap::refresh)), NcmDeviceStatus.class),
                b -> returns(writeHeader(op(b, "RefreshNcmDevice", TAG_DEVICE, "刷新游客设备")), NcmDeviceStatus.class))
            .POST("device/reset", r -> privateOk(writeUsername(r).then(Mono.defer(bootstrap::reset)), NcmDeviceStatus.class),
                b -> returns(writeHeader(op(b, "ResetNcmDevice", TAG_DEVICE, "重新生成游客设备")), NcmDeviceStatus.class))
            .build()
            .filter(NcmRequestSecurity::privateEndpoint);
    }

    Mono<ServerResponse> guestStatus(ServerRequest r) {
        return privateOk(Mono.fromSupplier(() -> {
            var status = bootstrap.status();
            String state = status.path("anonymousReady").asBoolean() ? "registered"
                : status.path("lastError").asText("").isBlank() && status.path("storeError").asText("").isBlank()
                    ? "pending" : "failed";
            String attempt = status.path("lastAttempt").asText(Instant.EPOCH.toString());
            return new NcmGuestStatus(state, Instant.EPOCH.toString().equals(attempt) ? null : attempt);
        }), NcmGuestStatus.class);
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("console.api.ncm.5ee.net/v1alpha1");
    }
}
