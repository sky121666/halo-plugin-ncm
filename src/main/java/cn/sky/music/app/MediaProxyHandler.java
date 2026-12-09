package cn.sky.music.app;

import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.media.MediaProxyValidator;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 同源受控媒体代理处理器（{@code GET /music/v1/media/{ref}?ticket=...}）：
 * <ul>
 *   <li>每次 HTTP {@code Range}、封面与歌词请求均实时复核票据 + Pool / Server / Showcase / User 权威状态；</li>
 *   <li>强制全站 + 每 IP + 每服务器（{@code ServerDefinition.maxConcurrentStreams}）并发流预算（原子增减、{@code doFinally} 释放）；</li>
 *   <li>封面执行被动栅格白名单与魔数字节嗅探（禁 SVG + {@code CSP: sandbox; default-src 'none'} + 5 MiB）；</li>
 *   <li>音频使用 {@link MusicProvider.SafeHttpClient#executeStream} 逐块流式透传（避免大 FLAC 整块占堆），
 *       执行 RFC 9110 §14.4 单 Range 校验，剥离上游 {@code Set-Cookie}/{@code Authorization}，
 *       一律返回 {@code Cache-Control: no-store} 与 {@code X-Content-Type-Options: nosniff}。</li>
 * </ul>
 */
@Component
public class MediaProxyHandler {

    private static final int DEFAULT_MAX_SERVER_STREAMS = 16;
    private static final Duration MAX_AUDIO_STREAM_LIFETIME = Duration.ofMinutes(30);
    private static final Duration REVOCATION_POLL_INTERVAL = Duration.ofSeconds(15);

    private final MusicAccessService access;
    private final RequestGuard guard;
    private final MusicSettings settings;
    private final MusicProvider.SafeHttpClient http;
    private final ReactiveExtensionClient client;
    private final AtomicInteger siteInFlight = new AtomicInteger();
    private final Map<String, Integer> ipInFlight = new ConcurrentHashMap<>();
    private final Map<String, Integer> serverInFlight = new ConcurrentHashMap<>();
    private final AtomicInteger coverSiteInFlight = new AtomicInteger();
    private final Map<String, Integer> coverIpInFlight = new ConcurrentHashMap<>();

    public MediaProxyHandler(
        MusicAccessService access,
        RequestGuard guard,
        MusicSettings settings,
        MusicProvider.SafeHttpClient http
    ) {
        this(access, guard, settings, http, null);
    }

    @Autowired
    public MediaProxyHandler(
        MusicAccessService access,
        RequestGuard guard,
        MusicSettings settings,
        MusicProvider.SafeHttpClient http,
        ReactiveExtensionClient client
    ) {
        this.access = access;
        this.guard = guard;
        this.settings = settings;
        this.http = http;
        this.client = client;
    }

    public Mono<ServerResponse> handle(ServerRequest req) {
        return Mono.defer(() -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            String ticket = HttpSupport.singleQueryParam(req, "ticket");
            String size = HttpSupport.singleQueryParam(req, "size");
            String rangeHeader = MediaProxyValidator.validateClientRangeHeader(req.headers().firstHeader(HttpHeaders.RANGE));
            String ifRange = req.headers().firstHeader(HttpHeaders.IF_RANGE);

            return settings.network().zipWith(resolveMaxServerStreams(ref.serverId())).flatMap(cfg -> {
                var net = cfg.getT1();
                int maxServer = cfg.getT2();
                String ip = MusicSettings.resolveClientIp(req, net);
                String serverId = ref.serverId();
                boolean isCover = ref.kind() == ResourceKind.COVER;
                int coverMaxSite = Math.max(64, net.proxyMaxConcurrentSite() * 4);
                int coverMaxPerIp = Math.max(16, net.proxyMaxConcurrentPerIp() * 8);
                boolean acquired = isCover
                    ? tryAcquireCoverSlot(ip, coverMaxSite, coverMaxPerIp)
                    : tryAcquireSlot(ip, serverId, net.proxyMaxConcurrentSite(), net.proxyMaxConcurrentPerIp(), maxServer);
                if (!acquired) {
                    return HttpSupport.errorResponse(new MusicException(MusicErrorCode.RATE_LIMITED,
                        "Too many concurrent media proxy streams"));
                }
                AtomicBoolean released = new AtomicBoolean(false);
                Runnable releaseOnce = () -> {
                    if (released.compareAndSet(false, true)) {
                        if (isCover) {
                            releaseCoverSlot(ip);
                        } else {
                            releaseSlot(ip, serverId);
                        }
                    }
                };
                return guard.resolveCaller(req)
                    .flatMap(caller -> access.revalidateMediaTicket(ticket, ref, caller)
                        .flatMap(auth -> {
                            var cap = auth.provider().capability(MusicProvider.MediaProxyCapability.class)
                                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no media proxy"));
                            return cap.buildMediaRequest(auth.callerContext(), ref, rangeHeader, ifRange, size)
                                .flatMap(up -> {
                                    var httpReq = new MusicProvider.SafeHttpClient.Request(
                                        up.method(), up.url(), up.headers(), null, serverId, true);
                                    if (up.expectImage()) {
                                        return http.executeStream(httpReq, streamResp ->
                                            buildBoundedImageResponse(up.maxBytes(), streamResp))
                                            .doFinally(sig -> releaseOnce.run());
                                    }
                                    return http.executeStream(httpReq, streamResp ->
                                        buildStreamingAudioResponse(up.maxBytes(), streamResp, ticket, ref, caller, releaseOnce));
                                });
                        }))
                    .doOnError(err -> releaseOnce.run())
                    .doOnCancel(releaseOnce);
            });
        }).onErrorResume(HttpSupport::handleError);
    }

    private Mono<Integer> resolveMaxServerStreams(String serverId) {
        if (serverId == null || serverId.isBlank() || client == null) {
            return Mono.just(DEFAULT_MAX_SERVER_STREAMS);
        }
        return client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
            .map(d -> d.getSpec() != null && d.getSpec().getMaxConcurrentStreams() > 0
                ? d.getSpec().getMaxConcurrentStreams() : DEFAULT_MAX_SERVER_STREAMS)
            .defaultIfEmpty(DEFAULT_MAX_SERVER_STREAMS)
            .onErrorReturn(DEFAULT_MAX_SERVER_STREAMS);
    }

    private Mono<ServerResponse> buildBoundedImageResponse(long maxBytes, MusicProvider.SafeHttpClient.StreamResponse resp) {
        int status = resp.status();
        Mono<ServerResponse> err = mapErrorStatus(status, firstHeader(resp.headerValues(HttpHeaders.CONTENT_RANGE)));
        if (err != null) {
            resp.close();
            return err;
        }
        long limit = Math.min(maxBytes, MediaProxyValidator.MAX_COVER_BYTES);
        String cl = firstHeader(resp.headerValues(HttpHeaders.CONTENT_LENGTH));
        if (cl != null) {
            try {
                if (Long.parseLong(cl.trim()) > limit) {
                    resp.close();
                    return Mono.error(new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Cover exceeds 5 MiB limit"));
                }
            } catch (NumberFormatException ignored) {
                // fall back to chunk counting
            }
        }
        return resp.bodyChunks()
            .reduce(new ByteArrayOutputStream(), (buf, chunk) -> {
                if (buf.size() + chunk.length > limit) {
                    throw new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Cover exceeds 5 MiB limit");
                }
                buf.writeBytes(chunk);
                return buf;
            })
            .doFinally(sig -> resp.close())
            .flatMap(buf -> {
                byte[] body = buf.toByteArray();
                String safeType = MediaProxyValidator.verifyRasterImage(firstHeader(resp.headerValues(HttpHeaders.CONTENT_TYPE)), body);
                return ServerResponse.status(status)
                    .header(HttpHeaders.CONTENT_TYPE, safeType)
                    .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(body.length))
                    .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_NO_STORE)
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                    .header("Content-Security-Policy", MediaProxyValidator.COVER_CSP)
                    .bodyValue(body);
            });
    }

    private Mono<ServerResponse> buildStreamingAudioResponse(
        long maxBytes,
        MusicProvider.SafeHttpClient.StreamResponse resp,
        String ticket,
        ResourceRef ref,
        RequestGuard.ResolvedCaller caller,
        Runnable releaseOnce
    ) {
        Runnable closeAndRelease = () -> {
            resp.close();
            releaseOnce.run();
        };
        int status = resp.status();
        Mono<ServerResponse> err = mapErrorStatus(status, firstHeader(resp.headerValues(HttpHeaders.CONTENT_RANGE)));
        if (err != null) {
            closeAndRelease.run();
            return err;
        }
        String safeType = MediaProxyValidator.validateAudioContentType(firstHeader(resp.headerValues(HttpHeaders.CONTENT_TYPE)));
        if (status == 206) {
            MediaProxyValidator.assertValidContentRange(firstHeader(resp.headerValues(HttpHeaders.CONTENT_RANGE)));
        }
        ServerResponse.BodyBuilder out = ServerResponse.status(status)
            .header(HttpHeaders.CONTENT_TYPE, safeType)
            .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_NO_STORE)
            .header("X-Content-Type-Options", "nosniff");
        copyIfPresent(resp.headerValues(HttpHeaders.CONTENT_LENGTH), out, HttpHeaders.CONTENT_LENGTH);
        copyIfPresent(resp.headerValues(HttpHeaders.CONTENT_RANGE), out, HttpHeaders.CONTENT_RANGE);
        copyIfPresent(resp.headerValues(HttpHeaders.ACCEPT_RANGES), out, HttpHeaders.ACCEPT_RANGES);
        copyIfPresent(resp.headerValues(HttpHeaders.ETAG), out, HttpHeaders.ETAG);
        copyIfPresent(resp.headerValues(HttpHeaders.LAST_MODIFIED), out, HttpHeaders.LAST_MODIFIED);

        // 在途流周期性复核撤权/到期 + 最大总时长硬顶，确保撤权后中断长流
        Flux<Boolean> revocationWatcher = Flux.interval(REVOCATION_POLL_INTERVAL, REVOCATION_POLL_INTERVAL)
            .concatMap(tick -> access.revalidateMediaTicket(ticket, ref, caller)
                .thenReturn(false)
                .onErrorReturn(true))
            .filter(Boolean::booleanValue);
        Mono<Long> maxLifetime = Mono.delay(MAX_AUDIO_STREAM_LIFETIME);

        AtomicLong transferred = new AtomicLong();
        Flux<DataBuffer> bodyFlux = resp.bodyChunks()
            .takeUntilOther(Flux.merge(revocationWatcher, maxLifetime))
            .<DataBuffer>handle((bytes, sink) -> {
                if (transferred.addAndGet(bytes.length) > maxBytes) {
                    sink.error(new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Upstream media exceeds max bytes"));
                    return;
                }
                sink.next(DefaultDataBufferFactory.sharedInstance.wrap(bytes));
            })
            .doFinally(sig -> closeAndRelease.run());

        // 包装 writeTo：即便 WebFlux 因条件 304 / HEAD / 早期取消跳过正文订阅，也必定释放上游连接与并发槽位
        return out.body(BodyInserters.fromDataBuffers(bodyFlux))
            .map(delegate -> new ReleasingServerResponse(delegate, closeAndRelease));
    }

    private record ReleasingServerResponse(ServerResponse delegate, Runnable onComplete) implements ServerResponse {
        @Override public HttpStatusCode statusCode() { return delegate.statusCode(); }
        @Override public HttpHeaders headers() { return delegate.headers(); }
        @Override public MultiValueMap<String, ResponseCookie> cookies() { return delegate.cookies(); }
        @Override
        public Mono<Void> writeTo(ServerWebExchange exchange, Context context) {
            return delegate.writeTo(exchange, context).doFinally(sig -> onComplete.run());
        }
    }

    private static Mono<ServerResponse> mapErrorStatus(int status, String contentRange) {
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
            if (contentRange != null) b.header(HttpHeaders.CONTENT_RANGE, contentRange);
            return b.build();
        }
        if (status != 200 && status != 206) {
            return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "Upstream media HTTP " + status));
        }
        return null;
    }

    private boolean tryAcquireSlot(String ip, String serverId, int maxSite, int maxPerIp, int maxServer) {
        if (siteInFlight.incrementAndGet() > maxSite) {
            siteInFlight.decrementAndGet();
            return false;
        }
        if (!tryIncrementKey(ipInFlight, ip, maxPerIp)) {
            siteInFlight.decrementAndGet();
            return false;
        }
        if (serverId != null && !serverId.isBlank() && !tryIncrementKey(serverInFlight, serverId, maxServer)) {
            decrementKey(ipInFlight, ip);
            siteInFlight.decrementAndGet();
            return false;
        }
        return true;
    }

    private void releaseSlot(String ip, String serverId) {
        siteInFlight.decrementAndGet();
        decrementKey(ipInFlight, ip);
        if (serverId != null && !serverId.isBlank()) {
            decrementKey(serverInFlight, serverId);
        }
    }

    private boolean tryAcquireCoverSlot(String ip, int maxSite, int maxPerIp) {
        if (coverSiteInFlight.incrementAndGet() > maxSite) {
            coverSiteInFlight.decrementAndGet();
            return false;
        }
        if (!tryIncrementKey(coverIpInFlight, ip, maxPerIp)) {
            coverSiteInFlight.decrementAndGet();
            return false;
        }
        return true;
    }

    private void releaseCoverSlot(String ip) {
        coverSiteInFlight.decrementAndGet();
        decrementKey(coverIpInFlight, ip);
    }

    private static boolean tryIncrementKey(Map<String, Integer> map, String key, int max) {
        AtomicBoolean ok = new AtomicBoolean(false);
        map.compute(key, (k, cur) -> {
            int n = cur == null ? 0 : cur;
            if (n >= max) return cur;
            ok.set(true);
            return n + 1;
        });
        return ok.get();
    }

    private static void decrementKey(Map<String, Integer> map, String key) {
        map.computeIfPresent(key, (k, cur) -> cur <= 1 ? null : cur - 1);
    }

    private static String firstHeader(java.util.List<String> vals) {
        return (vals == null || vals.isEmpty()) ? null : vals.get(0);
    }

    private static void copyIfPresent(java.util.List<String> vals, ServerResponse.BodyBuilder out, String name) {
        String v = firstHeader(vals);
        if (v != null && !v.isBlank()) {
            out.header(name, v);
        }
    }
}
