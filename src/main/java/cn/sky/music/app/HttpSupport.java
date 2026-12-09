package cn.sky.music.app;

import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** HTTP 边缘工具：严格单值查询参数校验（拒绝重复单值参数）、统一错误信封与缓存头。 */
public final class HttpSupport {

    private static final Logger LOG = LoggerFactory.getLogger(HttpSupport.class);

    private HttpSupport() {
    }

    /** 读取单值查询参数：出现同名重复值时直接返 {@code 400 invalid_argument}。 */
    public static String singleQueryParam(ServerRequest req, String name) {
        List<String> values = req.queryParams().get(name);
        if (values == null || values.isEmpty()) return null;
        if (values.size() > 1) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "Duplicate single-value query parameter: " + name);
        }
        return values.get(0);
    }

    public static int intQueryParam(ServerRequest req, String name, int defaultValue, int min, int max) {
        String raw = singleQueryParam(req, name);
        if (raw == null || raw.isBlank()) return defaultValue;
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid integer parameter: " + name);
        }
    }

    public static Mono<ServerResponse> okJson(Object body, String cacheControl) {
        return okJsonWithScope(body, cacheControl, null);
    }

    public static Mono<ServerResponse> okJsonWithScope(Object body, String cacheControl, String accessScope) {
        var builder = ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CACHE_CONTROL, cacheControl == null ? HierarchicalCache.CACHE_CONTROL_NO_STORE : cacheControl);
        if (accessScope != null && !accessScope.isBlank()) {
            builder.header("X-Music-Access-Scope", accessScope);
        }
        return builder.bodyValue(body);
    }

    public static Mono<ServerResponse> errorResponse(MusicException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.errorCode().code());
        body.put("message", ex.getMessage() == null ? ex.errorCode().code() : ex.getMessage());
        var builder = ServerResponse.status(ex.errorCode().httpStatus())
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_NO_STORE);
        if (ex.retryAfter() != null && ex.retryAfter().toSeconds() > 0) {
            long sec = ex.retryAfter().toSeconds();
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(sec));
            body.put("retryAfterSeconds", sec);
        }
        return builder.bodyValue(body);
    }

    public static Mono<ServerResponse> handleError(Throwable err) {
        if (err instanceof MusicException me) {
            return errorResponse(me);
        }
        String errType = err == null ? "null" : err.getClass().getSimpleName();
        LOG.warn("[music-v1] Unhandled request error ({})", errType);
        return errorResponse(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Internal server error"));
    }
}
