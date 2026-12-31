package cn.sky.music.app;

import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** HTTP 边缘工具：严格单值查询参数校验（拒绝重复单值参数）、统一错误信封与缓存头。 */
public final class HttpSupport {

    private static final Logger LOG = LoggerFactory.getLogger(HttpSupport.class);
    private static final HexFormat HEX = HexFormat.of();

    private HttpSupport() {
    }

    static String sha256Hex(String input) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Mono<Void> enforceUserRateLimit(
        MusicSettings settings,
        RateLimiter limiter,
        RequestGuard.ResolvedCaller caller,
        String bucketPrefix,
        boolean capWriteLimit
    ) {
        if (settings == null || limiter == null) return Mono.empty();
        return settings.network().flatMap(net -> {
            int limit = capWriteLimit ? Math.min(60, net.rateLimitUserPerMinute()) : net.rateLimitUserPerMinute();
            if (!limiter.tryAcquire(bucketPrefix + caller.ownerKey(), limit)) {
                return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "User rate limit exceeded"));
            }
            return Mono.empty();
        });
    }

    static long expectedRevision(ServerRequest req) {
        var values = req.headers().header("X-Music-Expected-Revision");
        if (values.size() == 1 && values.get(0).matches("[0-9]{1,19}")) {
            try {
                return Long.parseLong(values.get(0));
            } catch (NumberFormatException ignored) {
                // Outside the supported revision range.
            }
        }
        throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "请刷新后重新确认");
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

    public static boolean booleanQueryParam(ServerRequest req, String name) {
        String value = singleQueryParam(req, name);
        if (value == null || "false".equals(value)) return false;
        if ("true".equals(value)) return true;
        throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid boolean parameter: " + name);
    }

    public static String textQueryParam(ServerRequest req, String name, int maxBytes, boolean required) {
        String value = singleQueryParam(req, name);
        return value == null && !required ? null : requireText(value, name, maxBytes);
    }

    public static List<String> idQueryParams(ServerRequest req, String name, int limit) {
        List<String> values = req.queryParams().get(name);
        if (values == null || values.isEmpty() || values.size() > limit) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                name + " requires between 1 and " + limit + " values");
        }
        return values.stream().map(value -> requireText(value, name, 400)).toList();
    }

    public static String requireText(String value, String name, int maxBytes) {
        if (value == null || value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > maxBytes
            || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid or missing value: " + name);
        }
        return value;
    }

    public static <T> Mono<T> requireResponse(Mono<T> result) {
        return result.switchIfEmpty(Mono.error(
            new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Provider returned no result")));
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
        return errorResponse(ex, HierarchicalCache.CACHE_CONTROL_NO_STORE);
    }

    private static Mono<ServerResponse> errorResponse(MusicException ex, String cacheControl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.errorCode().code());
        body.put("message", ex.getMessage() == null ? ex.errorCode().code() : ex.getMessage());
        if (ex.upstreamCode() != null) body.put("upstreamCode", ex.upstreamCode());
        var builder = ServerResponse.status(ex.errorCode().httpStatus())
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CACHE_CONTROL, cacheControl);
        if (ex.retryAfter() != null && ex.retryAfter().isPositive()) {
            long sec = ex.retryAfter().toSeconds();
            if (ex.retryAfter().getNano() > 0 && sec < Long.MAX_VALUE) sec++;
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(sec));
            body.put("retryAfterSeconds", sec);
        }
        return builder.bodyValue(body);
    }

    public static Mono<ServerResponse> handleError(Throwable err) {
        return handleError(err, HierarchicalCache.CACHE_CONTROL_NO_STORE);
    }

    static Mono<ServerResponse> handleError(Throwable err, String cacheControl) {
        if (err instanceof MusicException me) {
            return errorResponse(me, cacheControl);
        }
        if (err instanceof ServerWebInputException) {
            return errorResponse(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid request body"), cacheControl);
        }
        String errType = err == null ? "null" : err.getClass().getSimpleName();
        LOG.warn("[music-v1] Unhandled request error ({})", errType);
        return errorResponse(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Internal server error"), cacheControl);
    }
}
