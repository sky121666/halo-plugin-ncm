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
import cn.sky.music.spi.model.MediaModels.UpstreamMediaRequest;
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
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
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
    static final Duration DEFAULT_MAX_AUDIO_STREAM_LIFETIME = Duration.ofMinutes(30);
    static final Duration DEFAULT_REVOCATION_POLL_INTERVAL = Duration.ofSeconds(15);

    private final MusicAccessService access;
    private final RequestGuard guard;
    private final MusicSettings settings;
    private final MusicProvider.SafeHttpClient http;
    private final ReactiveExtensionClient client;
    private final MediaTrafficService traffic;
    private final Duration maxAudioStreamLifetime;
    private final Duration revocationPollInterval;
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

    public MediaProxyHandler(
        MusicAccessService access,
        RequestGuard guard,
        MusicSettings settings,
        MusicProvider.SafeHttpClient http,
        ReactiveExtensionClient client
    ) {
        this(access, guard, settings, http, client, null);
    }

    @Autowired
    public MediaProxyHandler(
        MusicAccessService access,
        RequestGuard guard,
        MusicSettings settings,
        MusicProvider.SafeHttpClient http,
        ReactiveExtensionClient client,
        MediaTrafficService traffic
    ) {
        this(access, guard, settings, http, client, traffic,
            DEFAULT_REVOCATION_POLL_INTERVAL, DEFAULT_MAX_AUDIO_STREAM_LIFETIME);
    }

    MediaProxyHandler(
        MusicAccessService access,
        RequestGuard guard,
        MusicSettings settings,
        MusicProvider.SafeHttpClient http,
        ReactiveExtensionClient client,
        MediaTrafficService traffic,
        Duration revocationPollInterval,
        Duration maxAudioStreamLifetime
    ) {
        if (revocationPollInterval == null || revocationPollInterval.isZero() || revocationPollInterval.isNegative()) {
            throw new IllegalArgumentException("revocationPollInterval must be positive");
        }
        if (maxAudioStreamLifetime == null || maxAudioStreamLifetime.isZero() || maxAudioStreamLifetime.isNegative()) {
            throw new IllegalArgumentException("maxAudioStreamLifetime must be positive");
        }
        this.access = access;
        this.guard = guard;
        this.settings = settings;
        this.http = http;
        this.client = client;
        this.traffic = traffic;
        this.revocationPollInterval = revocationPollInterval;
        this.maxAudioStreamLifetime = maxAudioStreamLifetime;
    }

    public Mono<ServerResponse> handle(ServerRequest req) {
        return Mono.defer(() -> {
            ResourceRef ref = ResourceRefCodec.decode(req.pathVariable("ref"));
            String ticket = HttpSupport.singleQueryParam(req, "ticket");
            String size = HttpSupport.singleQueryParam(req, "size");
            String renewCover = HttpSupport.singleQueryParam(req, "renewCover");
            String rangeHeader = MediaProxyValidator.validateClientRangeHeader(req.headers().firstHeader(HttpHeaders.RANGE));
            String ifRange = req.headers().firstHeader(HttpHeaders.IF_RANGE);

            String serverId = ref.serverId();
            boolean isCover = ref.kind() == ResourceKind.COVER;
            // 封面使用独立并发池，不读取 NAS 的音频流上限。票据和资源授权仍逐次复核。
            var streamLimit = isCover ? Mono.just(DEFAULT_MAX_SERVER_STREAMS) : resolveMaxServerStreams(serverId);
            return settings.network().zipWith(streamLimit).flatMap(cfg -> {
                var net = cfg.getT1();
                int maxServer = cfg.getT2();
                String ip = MusicSettings.resolveClientIp(req, net);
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
                if (renewCover != null) {
                    return renewCoverResponse(req, ref, ticket, renewCover, rangeHeader, ifRange)
                        .doFinally(signal -> releaseOnce.run());
                }
                return guard.resolveCaller(req)
                    .flatMap(caller -> access.authorizeMediaRequest(ticket, ref, caller)
                        .flatMap(authorized -> {
                            var auth = authorized.auth();
                            var cap = auth.provider().capability(MusicProvider.MediaProxyCapability.class)
                                .orElseThrow(() -> new MusicException(MusicErrorCode.NOT_FOUND, "Provider has no media proxy"));
                            // 旧 TRACK 票据依原资源种类验签和授权，再按媒体 SPI 的音频种类派发。
                            ResourceRef nativeRef = authorized.ref();
                            ResourceRef mediaRef = nativeRef.kind() == ResourceKind.TRACK
                                ? new ResourceRef(nativeRef.provider(), nativeRef.serverId(), ResourceKind.MEDIA, nativeRef.itemId())
                                : nativeRef;
                            return cap.buildMediaRequest(auth.callerContext(), mediaRef, rangeHeader, ifRange, size)
                                .flatMap(up -> {
                                    var httpReq = new MusicProvider.SafeHttpClient.Request(
                                        up.method(), up.url(), up.headers(), null, serverId, true);
                                    if (up.expectImage()) {
                                        return http.executeStream(httpReq, streamResp ->
                                            buildBoundedImageResponse(up.maxBytes(), streamResp, nativeRef.provider()))
                                            .flatMap(response -> auth.revocable()
                                                ? guard.refreshCaller(caller)
                                                    .flatMap(liveCaller -> access.revalidateMediaTicket(ticket, ref, liveCaller))
                                                    .switchIfEmpty(Mono.error(new MusicException(
                                                        MusicErrorCode.FORBIDDEN, "Cover authorization revalidation returned empty")))
                                                    .timeout(revocationPollInterval, Mono.error(new MusicException(
                                                        MusicErrorCode.TIMEOUT, "Cover authorization revalidation timed out")))
                                                    .thenReturn(response)
                                                : Mono.just(response))
                                            .doFinally(sig -> releaseOnce.run());
                                    }
                                    // 云盘播放票据签发为 MEDIA。NAS 的原生 ID 也可以含 cloud: 前缀。
                                    boolean cloud = nativeRef.kind() == ResourceKind.MEDIA
                                        && nativeRef.serverId() == null && nativeRef.itemId().startsWith("cloud:")
                                        && MusicProvider.Operation.CLOUD_PLAYBACK.supportedBy(auth.provider());
                                    return http.executeStream(httpReq, streamResp ->
                                        buildStreamingAudioResponse(up, streamResp, ticket, nativeRef, caller,
                                            releaseOnce, cloud ? "CLOUD" : "AUDIO"));
                                });
                        }))
                    .switchIfEmpty(Mono.defer(() -> {
                        releaseOnce.run();
                        return Mono.empty();
                    }))
                    .doOnError(err -> releaseOnce.run())
                    .doOnCancel(releaseOnce);
            });
        }).onErrorResume(HttpSupport::handleError);
    }

    /**
     * 封面地址按需续签：只接受有效签名且匹配的 COVER 票据，在有限窗口内重新执行完整授权，
     * 返回新的展示地址；不读取上游字节，也不能续签音频或任意 URL。
     */
    private Mono<ServerResponse> renewCoverResponse(
        ServerRequest req,
        ResourceRef ref,
        String ticket,
        String renewCover,
        String rangeHeader,
        String ifRange
    ) {
        if (!"1".equals(renewCover)) {
            return HttpSupport.errorResponse(new MusicException(
                MusicErrorCode.INVALID_ARGUMENT, "renewCover must be 1"));
        }
        if (ref.kind() != ResourceKind.COVER) {
            return HttpSupport.errorResponse(new MusicException(
                MusicErrorCode.FORBIDDEN, "Only covers can be renewed"));
        }
        if (rangeHeader != null || (ifRange != null && !ifRange.isBlank())) {
            return HttpSupport.errorResponse(new MusicException(
                MusicErrorCode.INVALID_ARGUMENT, "Cover renewal does not accept Range"));
        }
        return guard.resolveCaller(req)
            .flatMap(caller -> access.renewCoverUrl(ticket, ref, caller))
            .flatMap(url -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_NO_STORE)
                .header("X-Content-Type-Options", "nosniff")
                .bodyValue(Map.of("coverUrl", url)));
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

    private Mono<ServerResponse> buildBoundedImageResponse(
        long maxBytes, MusicProvider.SafeHttpClient.StreamResponse resp, String provider
    ) {
        int status = resp.status();
        Mono<ServerResponse> err = mapErrorStatus(resp);
        if (err != null) {
            resp.close();
            return err;
        }
        long limit = Math.min(maxBytes, MediaProxyValidator.MAX_COVER_BYTES);
        int initialCapacity = 8192;
        String cl = firstHeader(resp.headerValues(HttpHeaders.CONTENT_LENGTH));
        if (cl != null) {
            try {
                long parsed = Long.parseLong(cl.trim());
                if (parsed > limit) {
                    resp.close();
                    return Mono.error(new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Cover exceeds 5 MiB limit"));
                }
                if (parsed > 0) {
                    initialCapacity = (int) Math.min(parsed, 256 * 1024);
                }
            } catch (NumberFormatException ignored) {
                // fall back to chunk counting
            }
        }
        return resp.bodyChunks()
            .reduce(new DirectByteArrayOutputStream(initialCapacity), (buf, chunk) -> {
                if (buf.size() + chunk.length > limit) {
                    throw new MusicException(MusicErrorCode.UNSUPPORTED_FORMAT, "Cover exceeds 5 MiB limit");
                }
                buf.writeBytes(chunk);
                return buf;
            })
            .doFinally(sig -> resp.close())
            .flatMap(buf -> {
                byte[] body = buf.toByteArrayZeroCopyIfExact();
                String safeType = MediaProxyValidator.verifyRasterImage(firstHeader(resp.headerValues(HttpHeaders.CONTENT_TYPE)), body);
                var out = ServerResponse.status(status)
                    .header(HttpHeaders.CONTENT_TYPE, safeType)
                    .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(body.length))
                    .header(HttpHeaders.CACHE_CONTROL, HierarchicalCache.CACHE_CONTROL_NO_STORE)
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                    .header("Content-Security-Policy", MediaProxyValidator.COVER_CSP);
                return mediaResponse(out, Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(body)), provider, "COVER");
            });
    }

    private Mono<ServerResponse> buildStreamingAudioResponse(
        UpstreamMediaRequest up,
        MusicProvider.SafeHttpClient.StreamResponse resp,
        String ticket,
        ResourceRef ref,
        RequestGuard.ResolvedCaller caller,
        Runnable releaseOnce,
        String kind
    ) {
        // 正文和 writeTo 均可能收到终止信号，同一条上游流只关闭一次。
        var closed = new AtomicBoolean();
        Runnable closeAndRelease = () -> {
            if (closed.compareAndSet(false, true)) {
                try {
                    resp.close();
                } finally {
                    releaseOnce.run();
                }
            }
        };
        int status = resp.status();
        Mono<ServerResponse> err = mapErrorStatus(resp);
        if (err != null) {
            closeAndRelease.run();
            if (status == 403 || status == 410) {
                up.invalidateRejectedUrl().run();
            }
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

        // 已接受的流忽略票据到期。复核完成后再安排下次计时，慢请求不积压；
        // 单次复核超时、出错或未返回授权均终止正文，独立的硬时限始终生效。
        Flux<Boolean> revocationWatcher = Mono.delay(revocationPollInterval)
            .flatMap(tick -> guard.refreshCaller(caller)
                .flatMap(liveCaller -> access.revalidateMediaStream(ticket, ref, liveCaller))
                .timeout(revocationPollInterval))
            .hasElement()
            .repeat()
            .onErrorReturn(false)
            .filter(authorized -> !authorized);
        Mono<Long> maxLifetime = Mono.delay(maxAudioStreamLifetime);

        long maxBytes = up.maxBytes();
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
            .doFinally(sig -> {
                try {
                    closeAndRelease.run();
                } finally {
                    if (traffic != null && transferred.get() > 0) traffic.streamFinished();
                }
            });

        // 包装 writeTo：即便 WebFlux 因条件 304 / HEAD / 早期取消跳过正文订阅，也必定释放上游连接与并发槽位
        return mediaResponse(out, bodyFlux, ref.provider(), kind)
            .map(delegate -> new ReleasingServerResponse(delegate, closeAndRelease));
    }

    // 仅 200/206 进入此处。WebFlux 在条件请求判定后才调用正文写入器，封面此时也已通过最终复核。
    private Mono<ServerResponse> mediaResponse(
        ServerResponse.BodyBuilder out, Flux<DataBuffer> body, String provider, String kind
    ) {
        return out.build((exchange, context) -> {
            var response = exchange.getResponse();
            if (HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
                return response.setComplete();
            }
            return response.writeWith(traffic == null ? body : body.doOnNext(buffer -> {
                int bytes = buffer.readableByteCount();
                if (bytes > 0) {
                    traffic.record(provider, kind, bytes);
                }
            }));
        });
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

    private static Mono<ServerResponse> mapErrorStatus(MusicProvider.SafeHttpClient.StreamResponse resp) {
        int status = resp.status();
        if (status == 401) {
            return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Upstream media unauthorized"));
        }
        if (status == 403) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Upstream refused media access"));
        }
        if (status == 429) {
            return Mono.error(new MusicException(MusicErrorCode.RATE_LIMITED, "Upstream media rate limited",
                resp.retryAfter(), null));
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
            String contentRange = firstHeader(resp.headerValues(HttpHeaders.CONTENT_RANGE));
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

    private static final class DirectByteArrayOutputStream extends ByteArrayOutputStream {
        DirectByteArrayOutputStream(int size) {
            super(size);
        }

        byte[] toByteArrayZeroCopyIfExact() {
            return count == buf.length ? buf : toByteArray();
        }
    }
}
