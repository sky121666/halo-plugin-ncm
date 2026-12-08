package cn.sky.music.core.http;

import cn.sky.music.core.security.SafeNetworkGuard;
import cn.sky.music.core.security.SafeNetworkGuard.ServerTrustPolicy;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultNameResolver;
import io.netty.resolver.InetSocketAddressResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import reactor.core.publisher.Mono;
import reactor.netty.ByteBufFlux;
import reactor.netty.http.client.HttpClient;

/**
 * {@link MusicProvider.SafeHttpClient} 的 Reactor Netty 实现：
 * <ul>
 *   <li>在 Netty {@link AddressResolver} 连接建立阶段校验 A/AAAA 实际 IP（防 DNS Rebinding），保留原主机名作 SNI 与主机名校验；</li>
 *   <li>禁用无校验自动重定向，{@code followSameOriginRedirects=true} 时最多跟随 1 跳且逐跳校验同源/路径/IP；</li>
 *   <li>LAN 自签名服务器使用 {@link SafeNetworkGuard#createTrustManager} 双 SPKI pin。</li>
 * </ul>
 */
public class SafeHttpClientImpl implements MusicProvider.SafeHttpClient {

    public static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024; // 10 MiB
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_REDIRECT_HOPS = 1;

    private final Function<String, Mono<ServerTrustPolicy>> serverPolicyLookup;
    private final HttpClient publicClient;

    public SafeHttpClientImpl(Function<String, Mono<ServerTrustPolicy>> serverPolicyLookup) {
        this.serverPolicyLookup = serverPolicyLookup;
        ServerTrustPolicy publicOnly = new ServerTrustPolicy(
            URI.create("https://public.invalid"), false, List.of(), Set.of());
        this.publicClient = buildClient(publicOnly);
    }

    @Override
    public Mono<Response> execute(Request request) {
        URI uri = SafeNetworkGuard.validateBaseUri(request.url());
        if (request.serverId() == null || request.serverId().isEmpty()) {
            return executeWithClient(publicClient, request, uri, null, 0);
        }
        return serverPolicyLookup.apply(request.serverId())
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "Unknown or retired serverId")))
            .flatMap(policy -> {
                HttpClient client = buildClient(policy);
                return executeWithClient(client, request, uri, policy, 0);
            });
    }

    private Mono<Response> executeWithClient(
        HttpClient client,
        Request request,
        URI currentUri,
        ServerTrustPolicy policy,
        int hop
    ) {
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

        var receiver = request.body() != null && request.body().length > 0
            ? reqSender.send(ByteBufFlux.fromInbound(Mono.just(request.body())))
            : reqSender;

        return receiver.responseSingle((resp, bufMono) -> {
            int status = resp.status().code();
            Map<String, List<String>> respHeaders = new LinkedHashMap<>();
            for (String name : resp.responseHeaders().names()) {
                respHeaders.put(name, List.copyOf(resp.responseHeaders().getAll(name)));
            }
            if (status >= 300 && status < 400 && request.followSameOriginRedirects() && policy != null && hop < MAX_REDIRECT_HOPS) {
                String loc = resp.responseHeaders().get("Location");
                URI next = SafeNetworkGuard.validateSameOriginRedirect(currentUri, loc, policy);
                return bufMono.then(executeWithClient(client, request, next, policy, hop + 1));
            }
            return bufMono.asByteArray()
                .defaultIfEmpty(new byte[0])
                .map(bytes -> {
                    if (bytes.length > MAX_RESPONSE_BYTES) {
                        throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Upstream response exceeds size cap");
                    }
                    return new Response(status, Map.copyOf(respHeaders), bytes);
                });
        }).timeout(DEFAULT_TIMEOUT)
            .onErrorMap(java.util.concurrent.TimeoutException.class,
                e -> new MusicException(MusicErrorCode.TIMEOUT, "Upstream HTTP request timed out", e));
    }

    private static HttpClient buildClient(ServerTrustPolicy policy) {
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

        HttpClient base = HttpClient.create()
            .followRedirect(false)
            .responseTimeout(DEFAULT_TIMEOUT)
            .resolver(pinnedResolver);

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
}
