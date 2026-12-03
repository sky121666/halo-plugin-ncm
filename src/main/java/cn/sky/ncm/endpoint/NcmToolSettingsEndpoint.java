package cn.sky.ncm.endpoint;

import cn.sky.ncm.security.NcmRequestSecurity;
import static cn.sky.ncm.endpoint.EndpointSupport.jsonBody;
import static cn.sky.ncm.endpoint.EndpointSupport.op;
import static cn.sky.ncm.endpoint.EndpointSupport.privateOk;
import static cn.sky.ncm.endpoint.EndpointSupport.returns;
import static cn.sky.ncm.endpoint.EndpointSupport.writeHeader;
import static cn.sky.ncm.endpoint.EndpointSupport.writeUsername;
import static org.springdoc.core.fn.builders.apiresponse.Builder.responseBuilder;

import cn.sky.ncm.setting.NcmPlaybackSettings;
import cn.sky.ncm.setting.NcmToolConfig;
import cn.sky.ncm.setting.ToolSettingsService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class NcmToolSettingsEndpoint implements CustomEndpoint {
    private static final String PATH = "tool-settings/-";
    private static final String TAG = "console.api.ncm.5ee.net/v1alpha1/ToolSettings";
    private final ToolSettingsService service;

    public NcmToolSettingsEndpoint(ToolSettingsService service) {
        this.service = service;
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET(PATH, request -> privateOk(service.read(), NcmToolConfig.class),
                b -> returns(op(b, "GetNcmToolSettings", TAG, "读取网抑云工具设置"), NcmToolConfig.class))
            .PUT(PATH, request -> privateOk(writeUsername(request)
                    .then(EndpointSupport.jsonBody(request, NcmToolConfig.class, 128 * 1024,
                        DeserializationFeature.ACCEPT_FLOAT_AS_INT))
                    .flatMap(service::save), NcmToolConfig.class),
                b -> returns(writeHeader(jsonBody(op(b, "UpdateNcmToolSettings", TAG,
                    "保存网抑云工具设置，版本冲突时返回 409"), NcmToolConfig.class)), NcmToolConfig.class))
            .GET(PATH + "/playback", request -> privateOk(service.readPlayback(), NcmPlaybackSettings.class),
                b -> returns(op(b, "GetNcmPlaybackSettings", TAG, "读取主题播放器、播放开关和游客默认歌单的可用状态"),
                    NcmPlaybackSettings.class))
            .PUT(PATH + "/playback", request -> privateOk(writeUsername(request)
                    .then(EndpointSupport.jsonBody(request, NcmPlaybackSettings.Write.class, 4096,
                        DeserializationFeature.ACCEPT_FLOAT_AS_INT))
                    .flatMap(service::savePlayback), NcmPlaybackSettings.class),
                b -> returns(writeHeader(jsonBody(op(b, "UpdateNcmPlaybackSettings", TAG, "按配置版本一次保存播放器和跨页自动续播"),
                    NcmPlaybackSettings.Write.class)), NcmPlaybackSettings.class)
                    .response(responseBuilder().responseCode("409").description("设置已更新，请重新载入"))
                    .response(responseBuilder().responseCode("413").description("请求体超过 4096 字节")))
            .build()
            .filter(NcmRequestSecurity::privateEndpoint);
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("console.api.ncm.5ee.net/v1alpha1");
    }
}
