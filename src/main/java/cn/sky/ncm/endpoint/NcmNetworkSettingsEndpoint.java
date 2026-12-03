package cn.sky.ncm.endpoint;

import static cn.sky.ncm.endpoint.EndpointSupport.jsonBody;
import static cn.sky.ncm.endpoint.EndpointSupport.op;
import static cn.sky.ncm.endpoint.EndpointSupport.privateOk;
import static cn.sky.ncm.endpoint.EndpointSupport.returns;
import static cn.sky.ncm.endpoint.EndpointSupport.writeHeader;
import static cn.sky.ncm.endpoint.EndpointSupport.writeUsername;

import cn.sky.ncm.security.NcmRequestSecurity;
import cn.sky.ncm.setting.NcmNetworkConfig;
import cn.sky.ncm.setting.NcmNetworkUpdate;
import cn.sky.ncm.setting.NetworkSettingsService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class NcmNetworkSettingsEndpoint implements CustomEndpoint {
    private static final String GROUP = "console.api.ncm.5ee.net/v1alpha1";
    private static final String TAG = GROUP + "/NetworkSettings";
    private static final String PATH = "network-settings/-";
    private final NetworkSettingsService service;

    public NcmNetworkSettingsEndpoint(NetworkSettingsService service) {
        this.service = service;
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET(PATH, r -> privateOk(service.read(), NcmNetworkConfig.class),
                b -> returns(op(b, "GetNcmNetworkSettings", TAG, "读取网络与限流设置"), NcmNetworkConfig.class))
            .PUT(PATH, r -> privateOk(writeUsername(r).then(jsonBody(r, NcmNetworkUpdate.class, 32 * 1024,
                    DeserializationFeature.ACCEPT_FLOAT_AS_INT)).flatMap(service::save), NcmNetworkConfig.class),
                b -> returns(writeHeader(jsonBody(op(b, "UpdateNcmNetworkSettings", TAG,
                    "按修订号保存网络设置，版本冲突时返回 409"), NcmNetworkUpdate.class)), NcmNetworkConfig.class))
            .build().filter(NcmRequestSecurity::privateEndpoint);
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion(GROUP);
    }
}
