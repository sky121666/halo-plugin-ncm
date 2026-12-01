package cn.sky.ncm.security;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.infra.ExternalUrlSupplier;

/** Halo 负责认证和 RBAC。这里限制浏览器用会话访问插件的私有数据。 */
@Component
public final class NcmRequestSecurity {
    public static final String WRITE_HEADER = "X-NCM-Request";
    private static final String FETCH_SITE = "Sec-Fetch-Site";
    private static final Set<HttpMethod> WRITE_METHODS =
        Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE);
    // 现有路由使用静态校验，外部地址由 Halo 的插件上下文注入。
    private static final AtomicReference<NcmRequestSecurity> ACTIVE = new AtomicReference<>();

    private final ExternalUrlSupplier externalUrl;

    NcmRequestSecurity(ExternalUrlSupplier externalUrl) {
        this.externalUrl = externalUrl;
    }

    @PostConstruct
    void activate() {
        ACTIVE.set(this);
    }

    @PreDestroy
    void deactivate() {
        ACTIVE.compareAndSet(this, null);
    }

    public static Mono<ServerResponse> privateEndpoint(ServerRequest request, HandlerFunction<ServerResponse> handler) {
        return Mono.defer(() -> {
            requirePrivateOrigin(request);
            return handler.handle(request);
        });
    }

    public static void requirePrivateOrigin(ServerRequest request) {
        requireOrigin(request, false);
    }

    public static void requireWrite(ServerRequest request) {
        requireWrite(request, !request.cookies().isEmpty());
    }

    public static void requireBrowserWrite(ServerRequest request) {
        requireWrite(request, true);
    }

    private static void requireWrite(ServerRequest request, boolean originRequired) {
        requireOrigin(request, originRequired);
        if (!"1".equals(request.headers().firstHeader(WRITE_HEADER))) {
            throw denied();
        }
    }

    private static void requireOrigin(ServerRequest request, boolean originRequired) {
        var origins = request.headers().header(HttpHeaders.ORIGIN);
        var fetchSites = request.headers().header(FETCH_SITE);
        if (fetchSites.contains("cross-site") || fetchSites.contains("same-site")
            || ((originRequired || !origins.isEmpty()) && !sameOrigin(request, origins, fetchSites))) {
            throw denied();
        }
    }

    private static boolean sameOrigin(ServerRequest request, List<String> origins, List<String> fetchSites) {
        if (origins.size() != 1) {
            return false;
        }
        try {
            URI origin = URI.create(origins.getFirst());
            if (!origin.isAbsolute() || origin.getHost() == null || origin.getRawUserInfo() != null
                || !origin.getRawPath().isEmpty() || origin.getRawQuery() != null || origin.getRawFragment() != null) {
                return false;
            }
            URI target = request.uri();
            return matchesOrigin(origin, target)
                || (fetchSites.equals(List.of("same-origin")) && matchesProxiedOrigin(request, origin, target));
        } catch (IllegalArgumentException | URISyntaxException error) {
            return false;
        }
    }

    private static boolean matchesProxiedOrigin(ServerRequest request, URI origin, URI target)
        throws URISyntaxException {
        if (!"http".equalsIgnoreCase(target.getScheme()) || target.getHost() == null
            || !"https".equalsIgnoreCase(origin.getScheme()) || !WRITE_METHODS.contains(request.method())) {
            return false;
        }
        var active = ACTIVE.get();
        var configured = active == null ? null : active.externalUrl.getRaw();
        if (configured == null) {
            return false;
        }
        var external = configured.toURI();
        return external.getRawUserInfo() == null && matchesOrigin(origin, external);
    }

    private static boolean matchesOrigin(URI origin, URI target) {
        return origin.getScheme().equalsIgnoreCase(target.getScheme())
            && origin.getHost().equalsIgnoreCase(target.getHost()) && port(origin) == port(target);
    }

    private static int port(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "请从本站页面发起请求");
    }
}
