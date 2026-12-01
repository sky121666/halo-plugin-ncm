package cn.sky.ncm.endpoint;

import cn.sky.ncm.ai.MusicAiEndpoint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/** 原地址沿用现有业务处理与鉴权，新接入使用 ncm.5ee.net。 */
@Configuration(proxyBeanMethods = false)
class NcmLegacyEndpoints {

    @Bean
    CustomEndpoint legacyNcmPublic(NcmApiEndpoint api, NcmConfigEndpoint config) {
        return legacy("api.ncm.halo.run", api.endpoint().and(config.endpoint()));
    }

    @Bean
    CustomEndpoint legacyNcmConsole(NcmConsoleEndpoint console, NcmFeaturedEndpoint featured,
                                    NcmFrontstageSettingsEndpoint frontstage, NcmToolSettingsEndpoint tools) {
        return legacy("console.api.ncm.halo.run", console.endpoint().and(featured.endpoint())
            .and(frontstage.endpoint()).and(tools.endpoint()));
    }

    @Bean
    CustomEndpoint legacyNcmUc(NcmUcEndpoint binding, NcmUcMeEndpoint me) {
        return legacy("uc.api.ncm.halo.run", binding.endpoint().and(me.endpoint()));
    }

    @Bean
    @Order(-1)
    CustomEndpoint legacyNcmAi(MusicAiEndpoint ai) {
        return legacy("api.ncm-ai.halo.run", ai.endpoint());
    }

    private static CustomEndpoint legacy(String group, RouterFunction<ServerResponse> routes) {
        // Route through the original handlers without repeating their OpenAPI operation IDs.
        return new CustomEndpoint() {
            @Override
            public GroupVersion groupVersion() {
                return new GroupVersion(group, "v1alpha1");
            }

            @Override
            public RouterFunction<ServerResponse> endpoint() {
                return routes::route;
            }
        };
    }
}
