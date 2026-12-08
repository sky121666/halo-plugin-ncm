package cn.sky.music.app;

import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.media.MediaProxyValidator;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * 同源受控媒体代理处理器（{@code GET /music/v1/media/{ref}?ticket=...}）：
 * <ul>
 *   <li>每次 HTTP {@code Range}、封面与歌词请求均实时复核票据 + Pool / Server / Showcase / User 权威状态；</li>
 *   <li>强制全站 + 每 IP + 每服务器并发流预算（{@code doFinally} 释放，防连接泄漏）；</li>
 *   <li>封面执行被动栅格白名单与魔数字节嗅探（禁 SVG + {@code CSP: sandbox; default-src 'none'} + 5 MiB）；</li>
 *   <li>音频执行 RFC 9110 §14.4 单 Range 校验，绝不伪造 {@code 206}，剥离上游 {@code Set-Cookie}/{@code Authorization}，
 *       一律返回 {@code Cache-Control: no-store} 与 {@code X-Content-Type-Options: nosniff}。</li>
 * </ul>
 */
@Component
public class MediaProxyHandler {

    private final MusicAccessService access;
    private final RequestGuard guard;
    private final MusicSettings settings;
    private final MusicProvider.SafeHttpClient http;
    private final AtomicInteger siteInFlight = new AtomicInteger();
    private final Map<String, AtomicInteger> ipInFlight = new ConcurrentHashMap<>();

    public MediaProxyHandler(
        MusicAccessService access,
        RequestGuard guard,
        MusicSettings settings,
        MusicProvider.SafeHttpClient http
    ) {
        this.access = access;
        this.guard = guard;
        this.settings = settings;
        this.http = http;
    }

    public Mono<ServerResponse> handle(ServerRequest req) {
        return Mono.defer(() -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            String ticket = HttpSupport.singleQueryParam(req, "ticket");
            String size = HttpSupport.singleQueryParam(req, "size");
            String rangeHeader = MediaProxyValidator.validateClientRangeHeader(req.headers().firstHeader(HttpHeaders.RANGE));
            String ifRange = req.headers().firstHeader(HttpHeaders.IF_RANGE);

            return settings.network().flatMap(net -> {
                String ip = MusicSettings.resolveClientIp(req, net);
                if (!tryAcquireSlot(ip, net.proxyMaxConcurrentSite(), net.proxyMaxConcurrentPerIp())) {
                    return HttpSupport.errorResponse(new MusicException(MusicErrorCode.RATE_LIMITED,
                        "Too many concurrent media proxy streams"));
                }
                return guard.resolveCaller(req)
                    .flatMap(caller -> access.revalidateMediaTicket(ticket, ref, caller))
                    .flatMap(auth -> {
                        var cap = auth.provider().capability(MusicProvider.MediaProxyCapability.class)
                            .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no media proxy"));
                        return cap.buildMediaRequest(auth.callerContext(), ref, rangeHeader, ifRange, size)
                            .flatMap(up -> http.execute(new MusicProvider.SafeHttpClient.Request(
                                up.method(), up.url(), up.headers(), null, ref.serverId(), true))
                                .flatMap(resp -> buildProxiedResponse(up.expectImage(), up.maxBytes(), resp)));
                    })
                    .doFinally(sig -> releaseSlot(ip));
            });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<ServerResponse> buildProxiedResponse(boolean expectImage, long maxBytes, MusicProvider.SafeHttpClient.Response resp) {
        int status = resp.status();
        if (status == 401) {
            return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Upstream media unauthorized"));
        }
        if (status == 404) {
            return Mono.error(new MusicException(MusicErrorCode.NOT_FOUND, "Upstream media not found"));
        }
        if (status == 410) {
            return Mono.error(new MusicException(MusicErrorCode.GONE, "Upstream media gone"));
        }
        if (status == 416) {
            ServerResponse.BodyBuilder b = ServerResponse.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_NO_STORE)
                .header("X-Content-Type-Options", "nosniff");
            String cr = firstHeader(resp, HttpHeaders.CONTENT_RANGE);
            if (cr != null) b.header(HttpHeaders.CONTENT_RANGE, cr);
            return b.build();
        }
        if (status != 200 && status != 206) {
            return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Upstream media HTTP " + status));
        }

        byte[] body = resp.body() == null ? new byte[0] : resp.body();
        if (body.length > maxBytes) {
            return Mono.error(new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Upstream media exceeds max bytes"));
        }

        String declaredType = firstHeader(resp, HttpHeaders.CONTENT_TYPE);
        final String safeType;
        if (expectImage) {
            if (body.length > MediaProxyValidator.MAX_COVER_BYTES) {
                return Mono.error(new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Cover exceeds 5 MiB limit"));
            }
            safeType = MediaProxyValidator.verifyRasterImage(declaredType, body);
        } else {
            safeType = MediaProxyValidator.validateAudioContentType(declaredType);
            if (status == 206) {
                MediaProxyValidator.assertValidContentRange(firstHeader(resp, HttpHeaders.CONTENT_RANGE));
            }
        }

        ServerResponse.BodyBuilder out = ServerResponse.status(status)
            .header(HttpHeaders.CONTENT_TYPE, safeType)
            .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(body.length))
            .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_NO_STORE)
            .header("X-Content-Type-Options", "nosniff");

        if (expectImage) {
            out.header(HttpHeaders.CONTENT_DISPOSITION, "inline");
            out.header("Content-Security-Policy", MediaProxyValidator.COVER_CSP);
        } else {
            copyIfPresent(resp, out, HttpHeaders.CONTENT_RANGE);
            copyIfPresent(resp, out, HttpHeaders.ACCEPT_RANGES);
            copyIfPresent(resp, out, HttpHeaders.ETAG);
            copyIfPresent(resp, out, HttpHeaders.LAST_MODIFIED);
        }
        return out.bodyValue(body);
    }

    private boolean tryAcquireSlot(String ip, int maxSite, int maxPerIp) {
        if (siteInFlight.incrementAndGet() > maxSite) {
            siteInFlight.decrementAndGet();
            return false;
        }
        AtomicInteger ipCounter = ipInFlight.computeIfAbsent(ip, k -> new AtomicInteger());
        if (ipCounter.incrementAndGet() > maxPerIp) {
            ipCounter.decrementAndGet();
            siteInFlight.decrementAndGet();
            return false;
        }
        return true;
    }

    private void releaseSlot(String ip) {
        siteInFlight.decrementAndGet();
        AtomicInteger ipCounter = ipInFlight.get(ip);
        if (ipCounter != null && ipCounter.decrementAndGet() <= 0) {
            ipInFlight.remove(ip, ipCounter);
        }
    }

    private static String firstHeader(MusicProvider.SafeHttpClient.Response resp, String name) {
        var vals = resp.headerValues(name);
        return vals.isEmpty() ? null : vals.get(0);
    }

    private static void copyIfPresent(MusicProvider.SafeHttpClient.Response resp, ServerResponse.BodyBuilder out, String name) {
        String v = firstHeader(resp, name);
        if (v != null && !v.isBlank()) {
            out.header(name, v);
        }
    }
}
