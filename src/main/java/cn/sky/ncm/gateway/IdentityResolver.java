package cn.sky.ncm.gateway;

import cn.sky.ncm.account.AccountService;
import cn.sky.ncm.client.NcmResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/**
 * public 接口使用游客身份。
 * personal / write 接口使用当前 Halo 用户的个人绑定。
 */
@Component
public class IdentityResolver {

    private final AccountService accounts;

    public IdentityResolver(AccountService accounts) {
        this.accounts = accounts;
    }

    public Mono<Identity> resolve(String tier) {
        return switch (tier) {
            case "public" -> Mono.just(Identity.anonymous());
            case "personal", "write" -> currentUsername()
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")))
                .flatMap(username -> accounts.binding(username)
                    .flatMap(binding -> binding.sessionExpired()
                        ? Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, AccountService.REBIND_MESSAGE))
                        : Mono.justOrEmpty(binding.credentials()))
                    .map(credentials -> Identity.bound(username, credentials))
                    .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "请先在个人中心绑定网易云账号"))));
            default -> Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "该接口不对外开放"));
        };
    }

    Mono<NcmResponse> observeResponse(Identity identity, NcmResponse response) {
        if (identity.revision() != null && AccountService.isExpiredResponse(response)) {
            return accounts.markSessionExpired(identity.username(), identity.revision()).thenReturn(response);
        }
        return Mono.just(response);
    }

    public static Mono<String> currentUsername() {
        return currentAuthentication().map(Authentication::getName);
    }

    public static Mono<Authentication> currentAuthentication() {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(a -> a.isAuthenticated()
                && !(a instanceof AnonymousAuthenticationToken)
                && !"anonymousUser".equals(a.getName()));
    }
}
