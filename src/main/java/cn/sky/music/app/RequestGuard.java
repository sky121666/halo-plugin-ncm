package cn.sky.music.app;

import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.AudiencePolicy.CallerRoles;
import cn.sky.music.core.security.AudiencePolicy.RoleContains;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;

/**
 * 同源写校验、真实 Halo {@link User} 有效代次解析与双边 PAT 角色解析。
 */
@Component
public class RequestGuard {

    public static final String WRITE_HEADER = "X-Music-Request";
    public static final String EXPECTED_OWNER_HEADER = "X-Music-Expected-Owner";
    private static final String ROLE_PREFIX = "ROLE_";

    private final ReactiveExtensionClient client;
    private final ExternalUrlSupplier externalUrl;
    private final RoleService roleService;

    public RequestGuard(ReactiveExtensionClient client, ExternalUrlSupplier externalUrl) {
        this(client, externalUrl, (RoleService) null);
    }

    @Autowired
    public RequestGuard(
        ReactiveExtensionClient client,
        ExternalUrlSupplier externalUrl,
        ObjectProvider<RoleService> roleServiceProvider
    ) {
        this(client, externalUrl, roleServiceProvider == null ? null : roleServiceProvider.getIfAvailable());
    }

    public RequestGuard(ReactiveExtensionClient client, ExternalUrlSupplier externalUrl, RoleService roleService) {
        this.client = client;
        this.externalUrl = externalUrl;
        this.roleService = roleService;
    }

    public record ResolvedCaller(
        boolean authenticated,
        String username,
        String ownerKey,
        CallerRoles roles
    ) {
        public static ResolvedCaller anonymous() {
            return new ResolvedCaller(false, null, null, CallerRoles.anonymous());
        }
    }

    /** 简单且安全的角色包含检查（可由外部测试或 Halo RoleService 桥接替换）。 */
    public static final RoleContains DEFAULT_ROLE_CONTAINS = (granted, required) ->
        granted != null && required != null && granted.containsAll(required);

    /**
     * 写请求强制同源保护（防 CSRF）：要求 {@code X-Music-Request: 1} 或合法 PAT Bearer 认证，
     * 且浏览器附带 {@code Sec-Fetch-Site} / {@code Origin} 时必须与当前站点同源。
     */
    public void assertSameOriginWrite(ServerRequest req) {
        String auth = req.headers().firstHeader(HttpHeaders.AUTHORIZATION);
        boolean bearer = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7);
        if (!bearer) {
            String marker = req.headers().firstHeader(WRITE_HEADER);
            if (!"1".equals(marker)) {
                throw new MusicException(MusicErrorCode.FORBIDDEN,
                    "Missing required header " + WRITE_HEADER + ": 1");
            }
        }
        assertSameOrigin(req, "write");
    }

    void assertSameOrigin(ServerRequest req, String operation) {
        String fetchSite = req.headers().firstHeader("Sec-Fetch-Site");
        if (fetchSite != null && !fetchSite.isBlank()
            && !fetchSite.equalsIgnoreCase("same-origin")
            && !fetchSite.equalsIgnoreCase("none")) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Cross-site " + operation + " blocked (" + fetchSite + ")");
        }
        String origin = req.headers().firstHeader(HttpHeaders.ORIGIN);
        if (origin != null && !origin.isBlank() && !isSameOrigin(req, origin)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Cross-origin " + operation + " blocked");
        }
    }

    /** 解析当前调用者；已登录时回查 Halo {@link User} 核验未删除并派生不可复用 {@code ownerKey}。 */
    public Mono<ResolvedCaller> resolveCaller(ServerRequest req) {
        String authHeader = req == null ? null : req.headers().firstHeader(HttpHeaders.AUTHORIZATION);
        boolean isPat = authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7);
        return ReactiveSecurityContextHolder.getContext()
            .mapNotNull(SecurityContext::getAuthentication)
            .filter(auth -> auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken))
            .flatMap(auth -> {
                String username = auth.getName();
                if (username == null || username.isBlank() || "anonymousUser".equals(username)) {
                    return Mono.just(ResolvedCaller.anonymous());
                }
                Set<String> authRoles = extractRoles(auth);
                return client.fetch(User.class, username)
                    .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Halo user no longer exists")))
                    .flatMap(user -> {
                        String ownerKey = AccountPoolService.deriveOwnerKey(user);
                        if (user.getSpec() != null && Boolean.TRUE.equals(user.getSpec().getDisabled())) {
                            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Halo user is disabled"));
                        }
                        Mono<Set<String>> liveRolesMono = resolveAuthoritativeRoles(username, user, authRoles);
                        Mono<Set<String>> tokenRolesMono = isPat
                            ? expandRoleDependencies(authRoles)
                            : Mono.just(Set.of());
                        return Mono.zip(liveRolesMono, tokenRolesMono).map(tuple -> {
                            CallerRoles cr = isPat
                                ? CallerRoles.pat(tuple.getT1(), tuple.getT2())
                                : CallerRoles.session(tuple.getT1());
                            return new ResolvedCaller(true, username, ownerKey, cr);
                        });
                    });
            })
            .defaultIfEmpty(ResolvedCaller.anonymous());
    }

    /**
     * 基于最初解析的身份快照实时回查 Halo {@link User} 与权威角色（不依赖 HTTP 请求或 SecurityContext），
     * 用于已建立媒体长流传输期间的周期性授权复核。
     */
    public Mono<ResolvedCaller> refreshCaller(ResolvedCaller initial) {
        if (initial == null || !initial.authenticated()) {
            return Mono.just(ResolvedCaller.anonymous());
        }
        String username = initial.username();
        if (username == null || username.isBlank() || "anonymousUser".equals(username)) {
            return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Halo user no longer exists"));
        }
        Set<String> fallbackRoles = initial.roles() == null || initial.roles().liveUserRoles() == null
            ? Set.of()
            : initial.roles().liveUserRoles();
        return client.fetch(User.class, username)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Halo user no longer exists")))
            .flatMap(user -> {
                String ownerKey = AccountPoolService.deriveOwnerKey(user);
                if (!ownerKey.equals(initial.ownerKey())) {
                    return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "Halo user generation changed"));
                }
                if (user.getSpec() != null && Boolean.TRUE.equals(user.getSpec().getDisabled())) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Halo user is disabled"));
                }
                return resolveAuthoritativeRoles(username, user, fallbackRoles).map(liveRoles -> {
                    CallerRoles cr = initial.roles() != null && initial.roles().patToken()
                        ? CallerRoles.pat(liveRoles, initial.roles().tokenRoles())
                        : CallerRoles.session(liveRoles);
                    return new ResolvedCaller(true, username, ownerKey, cr);
                });
            });
    }

    public Mono<ResolvedCaller> requireAuthenticated(ServerRequest req) {
        return resolveCaller(req).flatMap(c -> c.authenticated()
            ? Mono.just(c)
            : Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Authentication required")));
    }

    public Mono<ResolvedCaller> requireSuperAdmin(ServerRequest req) {
        return requireAuthenticated(req).flatMap(c ->
            AudiencePolicy.isEffectiveSuperAdmin(c.roles(), DEFAULT_ROLE_CONTAINS)
                ? Mono.just(c)
                : Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Effective super-role required (PAT intersection enforced)")));
    }

    /** 可选会话身份一致性校验：若客户端声明 {@code X-Music-Expected-Owner}，必须与当前 Cookie/Session 解析的用户完全一致。 */
    public void assertExpectedOwner(ServerRequest req, ResolvedCaller caller) {
        if (req == null) return;
        String expected = req.headers().firstHeader(EXPECTED_OWNER_HEADER);
        if (expected == null || expected.isBlank()) return;
        String actual = caller == null ? null : caller.ownerKey();
        if (actual == null || !actual.equals(expected.trim())) {
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "Session owner mismatch");
        }
    }

    private boolean isSameOrigin(ServerRequest req, String originHeader) {
        try {
            URI origin = URI.create(originHeader.trim());
            URI reqUri = req.uri();
            if (sameHostPortScheme(origin, reqUri)) return true;
            var rawExt = externalUrl == null ? null : externalUrl.getRaw();
            URI ext = rawExt == null ? null : rawExt.toURI();
            return ext != null && sameHostPortScheme(origin, ext);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean sameHostPortScheme(URI a, URI b) {
        if (a.getScheme() == null || b.getScheme() == null || a.getHost() == null || b.getHost() == null) {
            return false;
        }
        return a.getScheme().equalsIgnoreCase(b.getScheme())
            && a.getHost().equalsIgnoreCase(b.getHost())
            && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI u) {
        if (u.getPort() > 0) return u.getPort();
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    private static Set<String> extractRoles(Authentication auth) {
        Set<String> out = new LinkedHashSet<>();
        if (auth.getAuthorities() != null) {
            for (GrantedAuthority ga : auth.getAuthorities()) {
                String a = ga.getAuthority();
                if (a == null || a.isBlank()) continue;
                out.add(a.startsWith(ROLE_PREFIX) ? a.substring(ROLE_PREFIX.length()) : a);
            }
        }
        return out;
    }

    /** 生产环境优先通过 Halo {@link RoleService} 查询实时 RoleBinding 并展开角色依赖闭包。 */
    private Mono<Set<String>> resolveAuthoritativeRoles(String username, User user, Set<String> fallbackAuthRoles) {
        if (roleService == null) {
            return Mono.just(readLiveUserRoles(user, fallbackAuthRoles));
        }
        return roleService.getRolesByUsername(username)
            .collectList()
            .flatMap(direct -> {
                Set<String> seed = new LinkedHashSet<>(direct);
                seed.add(AudiencePolicy.ROLE_AUTHENTICATED);
                return expandRoleDependencies(seed);
            });
    }

    private Mono<Set<String>> expandRoleDependencies(Set<String> directRoles) {
        Set<String> base = new LinkedHashSet<>(directRoles == null ? Set.of() : directRoles);
        if (roleService == null || base.isEmpty()) {
            return Mono.just(base);
        }
        return roleService.listDependenciesFlux(Set.copyOf(base))
            .mapNotNull(role -> role.getMetadata() == null ? null : role.getMetadata().getName())
            .collectList()
            .map(deps -> {
                base.addAll(deps);
                return base;
            })
            .onErrorReturn(base);
    }

    private static Set<String> readLiveUserRoles(User user, Set<String> fallbackAuthRoles) {
        if (user.getMetadata() != null && user.getMetadata().getAnnotations() != null
            && user.getMetadata().getAnnotations().containsKey("rbac.authorization.halo.run/role-names")) {
            String raw = user.getMetadata().getAnnotations().get("rbac.authorization.halo.run/role-names");
            // 权威注解存在时严格以实时角色为准，绝不并入旧 session/PAT 中可能已被撤销的角色
            Set<String> live = new LinkedHashSet<>();
            live.add("authenticated");
            if (raw != null && !raw.isBlank()) {
                String cleaned = raw.replace("[", "").replace("]", "").replace("\"", "");
                for (String r : cleaned.split(",")) {
                    String t = r.trim();
                    if (!t.isEmpty()) live.add(t);
                }
            }
            return live;
        }
        return new LinkedHashSet<>(fallbackAuthRoles);
    }
}
