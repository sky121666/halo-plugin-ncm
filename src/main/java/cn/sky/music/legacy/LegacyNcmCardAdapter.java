package cn.sky.music.legacy;

import static org.springframework.web.reactive.function.server.RequestPredicates.GET;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import cn.sky.music.app.HttpSupport;
import cn.sky.music.app.MusicFrontstageRouter;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.net.URI;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * 独立隔离的历史只读兼容适配器（{@code cn.sky.music.legacy}，严禁被 {@code spi/core/provider} 反向依赖）。
 * <p>
 * <b>固定</b>将 {@code v0.1.1} 老文章卡片接口 {@code /music/card/{song|playlist|album}/{numericId}}
 * 与旧分享链接 {@code /music/{song|playlist|album}/{numericId}} 映射为 {@code netease}（不可配置改指他源，
 * 避免历史数字 ID 被错译到其他平台）。
 */
@Configuration
public class LegacyNcmCardAdapter {

    private static final String FIXED_LEGACY_PROVIDER = "netease";

    private final MusicFrontstageRouter frontstage;

    public LegacyNcmCardAdapter(MusicFrontstageRouter frontstage) {
        this.frontstage = frontstage;
    }

    @Bean
    public RouterFunction<ServerResponse> legacyNcmRoutes() {
        return route(GET("/music/card/{type:song|playlist|album}/{id:[0-9]{1,20}}"), this::legacyCard)
            .andRoute(GET("/music/play/{id:[0-9]{1,20}}"), this::legacyAudio)
            .andRoute(GET("/music/lyric/{id:[0-9]{1,20}}"), this::legacyLyric)
            .andRoute(GET("/music/{type:song|playlist|album}/{id:[0-9]{1,20}}"), this::legacyShareRedirect);
    }

    private Mono<ServerResponse> legacyAudio(ServerRequest req) {
        return frontstage.redirectLegacyAudio(
            new ResourceRef(FIXED_LEGACY_PROVIDER, null, ResourceKind.TRACK, req.pathVariable("id")), req);
    }

    private Mono<ServerResponse> legacyLyric(ServerRequest req) {
        String id = req.pathVariable("id");
        ResourceRef ref = new ResourceRef(FIXED_LEGACY_PROVIDER, null, ResourceKind.TRACK, id);
        return frontstage.renderTimedLyricJson(ref, req)
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> legacyCard(ServerRequest req) {
        ResourceKind kind = mapKind(req.pathVariable("type"));
        String id = req.pathVariable("id");
        ResourceRef ref = new ResourceRef(FIXED_LEGACY_PROVIDER, null, kind, id);
        return frontstage.renderCardJson(ref, ResourceRefCodec.encode(ref), req)
            .onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> legacyShareRedirect(ServerRequest req) {
        ResourceKind kind = mapKind(req.pathVariable("type"));
        String id = req.pathVariable("id");
        URI target = URI.create("/music/" + FIXED_LEGACY_PROVIDER + "/" + kind.slug() + "/" + id);
        return ServerResponse.status(HttpStatus.MOVED_PERMANENTLY).location(target).build();
    }

    private static ResourceKind mapKind(String legacyType) {
        return switch (legacyType) {
            case "song" -> ResourceKind.TRACK;
            case "album" -> ResourceKind.ALBUM;
            case "playlist" -> ResourceKind.PLAYLIST;
            default -> throw new IllegalArgumentException("Unsupported legacy type: " + legacyType);
        };
    }
}
