package cn.sky.music.core.http;

import cn.sky.music.core.security.SafeNetworkGuard;
import cn.sky.music.core.security.SafeNetworkGuard.ServerTrustPolicy;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.Operation;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultNameResolver;
import io.netty.resolver.InetSocketAddressResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.ByteBufFlux;
import reactor.netty.channel.AbortedException;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.PrematureCloseException;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.transport.ProxyProvider;

/**
 * {@link MusicProvider.SafeHttpClient} 的 Reactor Netty 实现：
 * <ul>
 *   <li>在 Netty {@link AddressResolver} 连接建立阶段校验 A/AAAA 实际 IP（防 DNS Rebinding），保留原主机名作 SNI 与主机名校验；</li>
 *   <li>私有 NAS 服务器按 {@code (serverId, ServerTrustPolicy)} 缓存复用连接池（绝不逐请求泄漏 {@link HttpClient}），
 *       并校验初始 URI 必须位于 {@code policy.baseUri()} 同源与基础路径内；</li>
 *   <li>支持公共固定上游源的可选出站 HTTP/SOCKS5 代理（按配置变化缓存复用，私有 NAS 直连不绕过内网 CIDR 守卫）；</li>
 *   <li>禁用无校验自动重定向，{@code followSameOriginRedirects=true} 时最多跟随 1 跳且逐跳校验同源/路径/IP；</li>
 *   <li>{@link #executeStream} 按块流式透传大体积音频（FLAC/MP3），不将整首歌缓冲到 JVM 堆内存。</li>
 * </ul>
 */
public class SafeHttpClientImpl implements MusicProvider.SafeHttpClient {

    public static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024; // 10 MiB (JSON / cover)
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(18);
    public static final Duration STREAM_RESPONSE_TIMEOUT = Duration.ofSeconds(30);
    private static final Logger LOG = LoggerFactory.getLogger(SafeHttpClientImpl.class);
    private static final int MAX_REDIRECT_HOPS = 1;
    private static final int MAX_CACHED_SERVER_CLIENTS = 128;
    private static final String CONNECT_GUARD_HANDLER = "halo-ssrf-connect-guard";

    private record CachedClient(ServerTrustPolicy policy, ConnectionProvider pool, HttpClient client) {
        void disposeLater() {
            pool.disposeLater().subscribe(null, err -> { /* ignore */ });
        }
    }

    /** 出站代理配置：地址与凭据分离，凭据由 Halo Secret 注入，避免明文写入 ConfigMap。 */
    public record OutboundProxy(String url, String username, String password) {
        public static final OutboundProxy NONE = new OutboundProxy("", "", "");

        public OutboundProxy {
            url = url == null ? "" : url.trim();
            username = username == null ? "" : username;
            password = password == null ? "" : password;
        }

        public boolean isBlank() {
            return url.isBlank();
        }
    }

    private record CachedPublicClient(OutboundProxy proxySpec, ConnectionProvider pool, HttpClient client) {
        void disposeLater() {
            pool.disposeLater().subscribe(null, err -> { /* ignore */ });
        }
    }

    private static final ServerTrustPolicy PUBLIC_ONLY = new ServerTrustPolicy(
        URI.create("https://public.invalid"), false, List.of(), Set.of());

    private final Function<String, Mono<ServerTrustPolicy>> serverPolicyLookup;
    private final Supplier<Mono<OutboundProxy>> outboundProxySupplier;
    private final Map<String, CachedClient> serverClients = new ConcurrentHashMap<>();
    private volatile CachedPublicClient publicClient;

    public SafeHttpClientImpl(Function<String, Mono<ServerTrustPolicy>> serverPolicyLookup) {
        this(serverPolicyLookup, () -> Mono.just(""));
    }

    public SafeHttpClientImpl(
        Function<String, Mono<ServerTrustPolicy>> serverPolicyLookup,
        Supplier<Mono<String>> outboundProxySupplier
    ) {
        this.serverPolicyLookup = serverPolicyLookup;
        this.outboundProxySupplier = outboundProxySupplier == null
            ? () -> Mono.just(OutboundProxy.NONE)
            : () -> outboundProxySupplier.get()
                .defaultIfEmpty("")
                .map(raw -> new OutboundProxy(raw, "", ""));
        this.publicClient = createPublicClient(OutboundProxy.NONE);
    }

    public static SafeHttpClientImpl withProxyConfig(
        Function<String, Mono<ServerTrustPolicy>> serverPolicyLookup,
        Supplier<Mono<OutboundProxy>> proxyConfigSupplier
    ) {
        return new SafeHttpClientImpl(serverPolicyLookup, proxyConfigSupplier, true);
    }

    private SafeHttpClientImpl(
        Function<String, Mono<ServerTrustPolicy>> serverPolicyLookup,
        Supplier<Mono<OutboundProxy>> proxyConfigSupplier,
        boolean typed
    ) {
        this.serverPolicyLookup = serverPolicyLookup;
        this.outboundProxySupplier = proxyConfigSupplier == null
            ? () -> Mono.just(OutboundProxy.NONE)
            : proxyConfigSupplier;
        this.publicClient = createPublicClient(OutboundProxy.NONE);
    }

    @Override
    public Mono<ProxySpec> outboundProxy() {
        return outboundProxySupplier.get()
            .onErrorReturn(OutboundProxy.NONE)
            .filter(p -> p != null && !p.isBlank())
            .map(p -> new ProxySpec(p.url(), p.username(), p.password()));
    }

    @PreDestroy
    public void shutdown() {
        CachedPublicClient pub = publicClient;
        if (pub != null) pub.disposeLater();
        serverClients.values().forEach(CachedClient::disposeLater);
        serverClients.clear();
    }

    public void evictServer(String serverId) {
        if (serverId == null) return;
        CachedClient removed;
        synchronized (serverClients) {
            removed = serverClients.remove(serverId);
        }
        if (removed != null) removed.disposeLater();
    }

    @Override
    public Mono<Response> execute(Request request) {
        URI uri = SafeNetworkGuard.validateBaseUri(request.url());
        if (request.serverId() == null || request.serverId().isEmpty()) {
            SafeNetworkGuard.assertHostLiteralAllowed(uri, PUBLIC_ONLY);
            return resolvePublicClient().flatMap(client -> executeWithClient(client, request, uri, null, 0));
        }
        return serverPolicyLookup.apply(request.serverId())
            .switchIfEmpty(Mono.defer(() -> {
                evictServer(request.serverId());
                return Mono.error(new MusicException(MusicErrorCode.GONE, "Unknown or retired serverId"));
            }))
            .flatMap(policy -> {
                URI checked = SafeNetworkGuard.validateSameOriginRedirect(policy.baseUri(), uri.toString(), policy);
                SafeNetworkGuard.assertHostLiteralAllowed(checked, policy);
                return executeWithClient(resolveServerClient(request.serverId(), policy), request, checked, policy, 0);
            });
    }

    @Override
    public <T> Mono<T> executeStream(Request request, Function<StreamResponse, Mono<T>> handler) {
        URI uri = SafeNetworkGuard.validateBaseUri(request.url());
        if (request.serverId() == null || request.serverId().isEmpty()) {
            SafeNetworkGuard.assertHostLiteralAllowed(uri, PUBLIC_ONLY);
            return resolvePublicClient().flatMap(client -> executeStreamWithClient(client, request, uri, null, 0, handler));
        }
        return serverPolicyLookup.apply(request.serverId())
            .switchIfEmpty(Mono.defer(() -> {
                evictServer(request.serverId());
                return Mono.error(new MusicException(MusicErrorCode.GONE, "Unknown or retired serverId"));
            }))
            .flatMap(policy -> {
                URI checked = SafeNetworkGuard.validateSameOriginRedirect(policy.baseUri(), uri.toString(), policy);
                SafeNetworkGuard.assertHostLiteralAllowed(checked, policy);
                return executeStreamWithClient(resolveServerClient(request.serverId(), policy), request, checked, policy, 0, handler);
            });
    }

    private Mono<HttpClient> resolvePublicClient() {
        return outboundProxySupplier.get()
            .defaultIfEmpty(OutboundProxy.NONE)
            .onErrorReturn(OutboundProxy.NONE)
            .map(raw -> {
                OutboundProxy normalized = raw == null ? OutboundProxy.NONE : raw;
                CachedPublicClient cur = this.publicClient;
                if (cur != null && Objects.equals(cur.proxySpec(), normalized)) {
                    return cur.client();
                }
                synchronized (this) {
                    cur = this.publicClient;
                    if (cur != null && Objects.equals(cur.proxySpec(), normalized)) {
                        return cur.client();
                    }
                    CachedPublicClient next = createPublicClient(normalized);
                    this.publicClient = next;
                    if (cur != null) cur.disposeLater();
                    return next.client();
                }
            });
    }

    private HttpClient resolveServerClient(String serverId, ServerTrustPolicy policy) {
        CachedClient existing = serverClients.get(serverId);
        if (existing != null && existing.policy().equals(policy)) {
            return existing.client();
        }
        CachedClient evicted = null;
        CachedClient prev;
        CachedClient created;
        synchronized (serverClients) {
            existing = serverClients.get(serverId);
            if (existing != null && existing.policy().equals(policy)) {
                return existing.client();
            }
            if (serverClients.size() >= MAX_CACHED_SERVER_CLIENTS && !serverClients.containsKey(serverId)) {
                String firstKey = serverClients.keySet().iterator().next();
                evicted = serverClients.remove(firstKey);
            }
            ConnectionProvider pool = ConnectionProvider.builder("music-nas-" + serverId.substring(0, Math.min(8, serverId.length())))
                .maxConnections(64)
                .maxIdleTime(Duration.ofSeconds(60))
                .maxLifeTime(Duration.ofMinutes(5))
                .build();
            created = new CachedClient(policy, pool, buildClient(pool, policy, null));
            prev = serverClients.put(serverId, created);
        }
        if (evicted != null) evicted.disposeLater();
        if (prev != null) prev.disposeLater();
        return created.client();
    }

    private CachedPublicClient createPublicClient(OutboundProxy proxySpec) {
        ConnectionProvider pool = ConnectionProvider.builder("music-public")
            .maxConnections(128)
            .maxIdleTime(Duration.ofSeconds(60))
            .maxLifeTime(Duration.ofMinutes(5))
            .build();
        return new CachedPublicClient(proxySpec, pool, buildClient(pool, PUBLIC_ONLY, proxySpec));
    }

    @Override
    public Mono<Response> executeRead(Request request, Operation operation) {
        if (request.serverId() != null || operation == null) return execute(request);
        URI uri = SafeNetworkGuard.validateBaseUri(request.url());
        SafeNetworkGuard.assertHostLiteralAllowed(uri, PUBLIC_ONLY);
        return resolvePublicClient().flatMap(client -> readWithRecovery(client, request, uri, operation));
    }

    private static boolean connectionInterrupted(Throwable failure) {
        return failure instanceof PrematureCloseException || AbortedException.isConnectionReset(failure)
            || (failure instanceof SocketException && "Connection reset".equals(failure.getMessage()));
    }

    // 只补偿响应头到达前的断连。两次共享原超时预算，关闭 Netty 隐式重试，避免重试叠加。
    static Mono<Response> readWithRecovery(HttpClient client, Request request, URI uri, Operation operation) {
        return Mono.defer(() -> {
            var received = new AtomicBoolean();
            var transport = client.disableRetry(true).doOnResponse((response, connection) -> received.set(true));
            return executeWithClient(transport, request, uri, null, 0)
                .onErrorResume(SafeHttpClientImpl::connectionInterrupted, failure -> {
                    if (received.get()) return Mono.error(failure);
                    LOG.debug("[music-v1] Retrying interrupted read before response ({})", operation);
                    return executeWithClient(transport, request, uri, null, 0);
                })
                .onErrorMap(SafeHttpClientImpl::connectionInterrupted, failure -> {
                    LOG.warn("[music-v1] Upstream closed connection (operation={}, responseStarted={})",
                        operation, received.get());
                    return new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "音源连接中断，请稍后再试", failure);
                });
        }).timeout(DEFAULT_TIMEOUT, Mono.error(new MusicException(MusicErrorCode.TIMEOUT, "Upstream HTTP request timed out")));
    }

    private static Mono<Response> executeWithClient(
        HttpClient client,
        Request request,
        URI currentUri,
        ServerTrustPolicy policy,
        int hop
    ) {
        var receiver = prepareSender(client, request, currentUri);
        return receiver.responseConnection((resp, conn) -> {
            int status = resp.status().code();
            Map<String, List<String>> respHeaders = copyHeaders(resp.responseHeaders());
            if (status >= 300 && status < 400 && request.followSameOriginRedirects() && policy != null && hop < MAX_REDIRECT_HOPS) {
                String loc = resp.responseHeaders().get("Location");
                URI next = SafeNetworkGuard.validateSameOriginRedirect(currentUri, loc, policy);
                SafeNetworkGuard.assertHostLiteralAllowed(next, policy);
                if (!conn.isDisposed()) conn.dispose();
                return executeWithClient(client, request, next, policy, hop + 1);
            }
            String cl = resp.responseHeaders().get("Content-Length");
            if (cl != null) {
                try {
                    if (Long.parseLong(cl.trim()) > MAX_RESPONSE_BYTES) {
                        if (!conn.isDisposed()) conn.dispose();
                        return Mono.error(new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Upstream response exceeds size cap"));
                    }
                } catch (NumberFormatException ignored) {
                    // fall back to incremental chunk cap
                }
            }
            var out = new java.io.ByteArrayOutputStream();
            return conn.inbound().receive().asByteArray()
                .reduce(out, (buf, chunk) -> {
                    if (buf.size() + chunk.length > MAX_RESPONSE_BYTES) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Upstream response exceeds size cap");
                    }
                    buf.writeBytes(chunk);
                    return buf;
                })
                .map(buf -> new Response(status, respHeaders, buf.toByteArray()))
                .doFinally(sig -> {
                    if (!conn.isDisposed()) conn.dispose();
                });
        }).singleOrEmpty()
            .timeout(DEFAULT_TIMEOUT)
            .onErrorMap(java.util.concurrent.TimeoutException.class,
                e -> new MusicException(MusicErrorCode.TIMEOUT, "Upstream HTTP request timed out", e));
    }

    private <T> Mono<T> executeStreamWithClient(
        HttpClient client,
        Request request,
        URI currentUri,
        ServerTrustPolicy policy,
        int hop,
        Function<StreamResponse, Mono<T>> handler
    ) {
        var receiver = prepareSender(client.responseTimeout(STREAM_RESPONSE_TIMEOUT), request, currentUri);
        return receiver.responseConnection((resp, conn) -> {
            int status = resp.status().code();
            Map<String, List<String>> respHeaders = copyHeaders(resp.responseHeaders());
            if (status >= 300 && status < 400 && request.followSameOriginRedirects() && policy != null && hop < MAX_REDIRECT_HOPS) {
                String loc = resp.responseHeaders().get("Location");
                URI next = SafeNetworkGuard.validateSameOriginRedirect(currentUri, loc, policy);
                SafeNetworkGuard.assertHostLiteralAllowed(next, policy);
                if (!conn.isDisposed()) conn.dispose();
                return executeStreamWithClient(client, request, next, policy, hop + 1, handler);
            }
            Runnable closer = () -> {
                if (!conn.isDisposed()) conn.dispose();
            };
            Flux<byte[]> chunks = conn.inbound().receive().asByteArray()
                .doFinally(sig -> closer.run());
            final Mono<T> handled;
            try {
                handled = handler.apply(new StreamResponse(status, respHeaders, chunks, closer));
            } catch (Throwable ex) {
                closer.run();
                return Mono.error(ex);
            }
            return handled
                .doOnError(err -> closer.run())
                .doOnCancel(closer);
        }).singleOrEmpty()
            .onErrorMap(java.util.concurrent.TimeoutException.class,
                e -> new MusicException(MusicErrorCode.TIMEOUT, "Upstream media stream timed out", e));
    }

    private static HttpClient.ResponseReceiver<?> prepareSender(HttpClient client, Request request, URI currentUri) {
        var reqSender = client.headers(h -> {
            if (request.headers() != null) {
                request.headers().forEach((k, vals) -> {
                    if (k != null && vals != null && !vals.isEmpty()) {
                        h.set(k, vals);
                    }
                });
            }
        }).request(io.netty.handler.codec.http.HttpMethod.valueOf(request.method()))
            .uri(currentUri.toString());
        return request.body() != null && request.body().length > 0
            ? reqSender.send(ByteBufFlux.fromInbound(Mono.just(request.body())))
            : reqSender;
    }

    private static Map<String, List<String>> copyHeaders(io.netty.handler.codec.http.HttpHeaders source) {
        Map<String, List<String>> respHeaders = new LinkedHashMap<>();
        for (String name : source.names()) {
            respHeaders.put(name, List.copyOf(source.getAll(name)));
        }
        return Map.copyOf(respHeaders);
    }

    private static HttpClient buildClient(ConnectionProvider pool, ServerTrustPolicy policy, OutboundProxy proxySpec) {
        AddressResolverGroup<InetSocketAddress> pinnedResolver = new AddressResolverGroup<>() {
            @Override
            protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                DefaultNameResolver raw = new DefaultNameResolver(executor);
                return new InetSocketAddressResolver(executor, new io.netty.resolver.InetNameResolver(executor) {
                    @Override
                    protected void doResolve(String inetHost, Promise<InetAddress> promise) {
                        raw.resolve(inetHost).addListener(f -> {
                            if (!f.isSuccess()) {
                                promise.setFailure(f.cause());
                                return;
                            }
                            InetAddress addr = (InetAddress) f.getNow();
                            try {
                                SafeNetworkGuard.assertConnectAddressAllowed(addr, policy);
                                promise.setSuccess(addr);
                            } catch (RuntimeException ex) {
                                promise.setFailure(ex);
                            }
                        });
                    }

                    @Override
                    protected void doResolveAll(String inetHost, Promise<List<InetAddress>> promise) {
                        raw.resolveAll(inetHost).addListener(f -> {
                            if (!f.isSuccess()) {
                                promise.setFailure(f.cause());
                                return;
                            }
                            @SuppressWarnings("unchecked")
                            List<InetAddress> addrs = (List<InetAddress>) f.getNow();
                            try {
                                for (InetAddress addr : addrs) {
                                    SafeNetworkGuard.assertConnectAddressAllowed(addr, policy);
                                }
                                promise.setSuccess(addrs);
                            } catch (RuntimeException ex) {
                                promise.setFailure(ex);
                            }
                        });
                    }
                });
            }
        };

        HttpClient base = HttpClient.create(pool)
            .followRedirect(false)
            .responseTimeout(DEFAULT_TIMEOUT);

        if (proxySpec != null && !proxySpec.isBlank()) {
            base = applyOutboundProxy(base, proxySpec);
        } else {
            // Do NOT inspect cfg.remoteAddress() in doOnConnect(): Reactor Netty initializes
            // HttpClientConfig.remoteAddress to resolved 127.0.0.1:80 before per-request .uri(...)
            // overrides the destination inside HttpClientHandler. Enforce the final IP check at
            // the Netty pipeline connect() boundary right before HeadContext issues socket connect.
            base = base.resolver(pinnedResolver)
                .doOnChannelInit((observer, channel, remoteAddress) -> {
                    if (channel.pipeline().get(CONNECT_GUARD_HANDLER) == null) {
                        channel.pipeline().addFirst(CONNECT_GUARD_HANDLER, createConnectGuard(policy));
                    }
                });
        }

        if (policy.spkiSha256Pins() != null && !policy.spkiSha256Pins().isEmpty()) {
            try {
                SslContext ssl = SslContextBuilder.forClient()
                    .trustManager(SafeNetworkGuard.createTrustManager(policy.spkiSha256Pins()))
                    .endpointIdentificationAlgorithm("HTTPS")
                    .build();
                base = base.secure(spec -> spec.sslContext(ssl).handlerConfigurator(handler -> {
                    SSLEngine engine = handler.engine();
                    SSLParameters params = engine.getSSLParameters();
                    params.setEndpointIdentificationAlgorithm("HTTPS");
                    engine.setSSLParameters(params);
                }));
            } catch (Exception e) {
                throw new IllegalStateException("Failed to configure pinned SSL context", e);
            }
        }
        return base;
    }

    static ChannelOutboundHandlerAdapter createConnectGuard(ServerTrustPolicy policy) {
        return new ChannelOutboundHandlerAdapter() {
            @Override
            public void connect(
                ChannelHandlerContext ctx,
                SocketAddress remote,
                SocketAddress local,
                ChannelPromise promise
            ) throws Exception {
                if (remote instanceof InetSocketAddress isa) {
                    InetAddress resolved = isa.getAddress();
                    if (resolved == null) {
                        promise.setFailure(new MusicException(
                            MusicErrorCode.FORBIDDEN,
                            "Blocked unresolved remote connect address"));
                        return;
                    }
                    try {
                        SafeNetworkGuard.assertConnectAddressAllowed(resolved, policy);
                    } catch (RuntimeException ex) {
                        promise.setFailure(ex);
                        return;
                    }
                }
                super.connect(ctx, remote, local, promise);
            }
        };
    }

    private static HttpClient applyOutboundProxy(HttpClient base, OutboundProxy proxySpec) {
        final URI p;
        try {
            p = URI.create(proxySpec.url().trim());
        } catch (RuntimeException e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid outbound proxy URL", e);
        }
        String scheme = p.getScheme() == null ? "" : p.getScheme().toLowerCase(Locale.ROOT);
        String host = p.getHost();
        if (host == null || host.isBlank()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Outbound proxy URL must include host");
        }
        int port = p.getPort() > 0 ? p.getPort() : (scheme.startsWith("socks") ? 1080 : 8080);
        if (port <= 0 || port > 65535) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid outbound proxy port");
        }
        ProxyProvider.Proxy type = switch (scheme) {
            case "http" -> ProxyProvider.Proxy.HTTP;
            case "https" -> throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "HTTPS proxy tunnel is not supported yet; configure http://, socks5://, or socks4://");
            case "socks5" -> ProxyProvider.Proxy.SOCKS5;
            case "socks4" -> ProxyProvider.Proxy.SOCKS4;
            default -> throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "Unsupported outbound proxy scheme: " + scheme);
        };
        if (p.getRawUserInfo() != null && !p.getRawUserInfo().isEmpty()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT,
                "Do not embed credentials in outboundProxy URL; configure outboundProxySecret instead");
        }
        String username = proxySpec.username();
        String password = proxySpec.password();
        return base.proxy(spec -> {
            var b = spec.type(type).host(host).port(port);
            if (!username.isEmpty()) {
                b.username(username);
                if (!password.isEmpty()) {
                    b.password(u -> password);
                }
            }
        });
    }
}
