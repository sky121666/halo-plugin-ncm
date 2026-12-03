package cn.sky.ncm.endpoint;

import static cn.sky.ncm.endpoint.EndpointSupport.op;
import static cn.sky.ncm.endpoint.EndpointSupport.privateOk;
import static cn.sky.ncm.endpoint.EndpointSupport.returns;

import cn.sky.ncm.ai.MusicAiService;
import cn.sky.ncm.security.NcmRequestSecurity;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springdoc.webflux.core.fn.SpringdocRouteBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class NcmMusicAiStatusEndpoint implements CustomEndpoint {
    private static final String API_VERSION = "console.api.ncm.5ee.net/v1alpha1";
    private final MusicAiService service;

    public NcmMusicAiStatusEndpoint(MusicAiService service) {
        this.service = service;
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion(API_VERSION);
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return SpringdocRouteBuilder.route()
            .GET("music-ai-status/-", request ->
                    privateOk(service.modelReady().map(NcmMusicAiStatus::new), NcmMusicAiStatus.class),
                builder -> returns(op(builder, "GetNcmMusicAiStatus", API_VERSION + "/MusicAiStatus",
                    "检查 AI Foundation 默认语言模型是否就绪，独立于音乐 AI 开关和角色设置，不执行生成"),
                    NcmMusicAiStatus.class))
            .build()
            .filter(NcmRequestSecurity::privateEndpoint);
    }

    @Schema(requiredProperties = {"modelReady"})
    public record NcmMusicAiStatus(boolean modelReady) {}
}
