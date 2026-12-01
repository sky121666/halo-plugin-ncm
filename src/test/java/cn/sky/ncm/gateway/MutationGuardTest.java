package cn.sky.ncm.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import cn.sky.ncm.account.AccountService;
import cn.sky.ncm.account.NcmAccount;
import cn.sky.ncm.api.ApiDef;
import cn.sky.ncm.api.ApiExecutor;
import cn.sky.ncm.api.ApiRegistry;
import cn.sky.ncm.bootstrap.NcmBootstrap;
import cn.sky.ncm.client.NcmResponse;
import cn.sky.ncm.client.RequestOptions;
import cn.sky.ncm.endpoint.NcmApiEndpoint;
import cn.sky.ncm.endpoint.NcmConsoleEndpoint;
import cn.sky.ncm.me.MeService;
import cn.sky.ncm.security.RateLimiter;
import cn.sky.ncm.setting.AdvancedSetting;
import cn.sky.ncm.setting.SettingService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

class MutationGuardTest {

    @Test
    void readTiersAllowAnyMethod() {
        assertNull(NcmGateway.mutationGuard(HttpMethod.GET, null, "public"));
        assertNull(NcmGateway.mutationGuard(HttpMethod.GET, null, "personal"));
        assertNull(NcmGateway.mutationGuard(HttpMethod.POST, null, "personal"));
    }

    @Test
    void mutatingTiersNeedPostAndHeader() {
        for (String tier : new String[] {"write", "auth", "admin"}) {
            assertEquals(405, NcmGateway.mutationGuard(HttpMethod.GET, "1", tier).status(), tier);
            assertEquals(403, NcmGateway.mutationGuard(HttpMethod.POST, null, tier).status(), tier);
            assertEquals(403, NcmGateway.mutationGuard(HttpMethod.POST, "true", tier).status(), tier);
            assertNull(NcmGateway.mutationGuard(HttpMethod.POST, " 1 ", tier), tier);
        }
        assertEquals(405, NcmGateway.mutationGuard(HttpMethod.PUT, "1", "write").status());
    }

    @Nested
    class GatewayRoutes {
        private final ApiRegistry registry = new ApiRegistry();
        private final ApiExecutor executor = mock(ApiExecutor.class);
        private final AccountService accounts = mock(AccountService.class);
        private final SettingService settings = mock(SettingService.class);
        private final NcmBootstrap bootstrap = mock(NcmBootstrap.class);
        private final RateLimiter limiter = mock(RateLimiter.class);
        private final NcmGateway gateway = new NcmGateway(registry, executor, new IdentityResolver(accounts),
            settings, new ResponseCache(), bootstrap, limiter, mock(MeService.class));
        private final RouterFunction<ServerResponse> api = new NcmApiEndpoint(gateway, registry).endpoint();
        private final WebTestClient web = WebTestClient.bindToRouterFunction(api).build();
        private final AccountService.Credentials credentials =
            new AccountService.Credentials(Map.of("MUSIC_U", "test-credential"), "test-revision");
        private final AccountService.Binding binding =
            new AccountService.Binding(new NcmAccount(), Optional.of(credentials));

        @BeforeEach
        void setUp() {
            when(settings.advanced()).thenReturn(Mono.just(AdvancedSetting.DEFAULT));
            when(bootstrap.ready()).thenReturn(Mono.empty());
            when(executor.execute(any(ApiDef.class), anyMap(), any(RequestOptions.class)))
                .thenReturn(Mono.just(NcmResponse.ok(JsonNodeFactory.instance.objectNode().put("code", 200), List.of())));
        }

        @Test
        void aRegisteredPublicReadUsesGuestAndConsumesItsQuota() {
            int ipLimit = AdvancedSetting.DEFAULT.publicLimit();
            when(limiter.tryAcquire(startsWith("ip:"), eq(ipLimit))).thenReturn(true, false, true);
            when(limiter.tryAcquire("ncm:public-total", 600)).thenReturn(true, false);

            web.get().uri("/public/album_list").exchange().expectStatus().isOk()
                .expectHeader().valueMatches("Cache-Control", ".*no-store.*")
                .expectBody().jsonPath("$.code").isEqualTo(200);
            // 同一资源已缓存，第二次请求耗尽 IP 额度，第三次耗尽公共总额度。
            web.get().uri("/public/album_list").exchange().expectStatus().isEqualTo(429);
            web.get().uri("/public/album_list").exchange().expectStatus().isEqualTo(429);

            verify(limiter, times(3)).tryAcquire(startsWith("ip:"), eq(ipLimit));
            verify(limiter, times(2)).tryAcquire("ncm:public-total", 600);
            var options = ArgumentCaptor.forClass(RequestOptions.class);
            verify(executor).execute(eq(registry.find("album_list").orElseThrow()), eq(Map.of()), options.capture());
            assertEquals(Map.of(), options.getValue().cookie());
            verifyNoMoreInteractions(limiter, executor);
            verifyNoInteractions(accounts);
        }

        @Test
        void aRegisteredWriteRequiresThePersonalPostRouteAndRequestHeader() {
            var owner = signedIn(api, "owner", "ROLE_authenticated");
            web.get().uri("/public/like").exchange().expectStatus().isForbidden();
            owner.post().uri("/public/like").header(NcmGateway.REQUEST_HEADER, "1")
                .exchange().expectStatus().isForbidden();
            owner.get().uri("/personal/like").exchange().expectStatus().isForbidden();
            owner.post().uri("/personal/like").exchange().expectStatus().isForbidden();
            web.post().uri("/personal/like").header(NcmGateway.REQUEST_HEADER, "1")
                .exchange().expectStatus().isUnauthorized();
            verifyNoInteractions(accounts, executor, bootstrap, limiter);
        }

        @Test
        void anAuthorizedWriteUsesTheResolvedPersonalBinding() {
            var owner = signedIn(api, "owner", "ROLE_authenticated");
            when(limiter.tryAcquire("user:owner", AdvancedSetting.DEFAULT.userLimit())).thenReturn(true);
            when(accounts.binding("owner")).thenReturn(Mono.empty()).thenReturn(Mono.just(binding));

            owner.post().uri("/personal/like?id=42").header(NcmGateway.REQUEST_HEADER, "1")
                .exchange().expectStatus().isForbidden();
            verifyNoInteractions(executor);
            owner.post().uri("/personal/like?id=42").header(NcmGateway.REQUEST_HEADER, "1")
                .exchange().expectStatus().isOk();

            var options = ArgumentCaptor.forClass(RequestOptions.class);
            verify(accounts, times(2)).binding("owner");
            verify(executor).execute(eq(registry.find("like").orElseThrow()), eq(Map.of("id", "42")),
                options.capture());
            assertEquals(credentials.cookie(), options.getValue().cookie());
            verifyNoMoreInteractions(executor);
        }

        @Test
        void authenticatedPersonalTrafficDoesNotConsumeTheSharedIpBucket() {
            var reader = signedIn(api, "reader", "ROLE_authenticated");
            int userLimit = AdvancedSetting.DEFAULT.userLimit();
            when(limiter.tryAcquire("user:reader", userLimit)).thenReturn(true, false);
            when(accounts.binding("reader")).thenReturn(Mono.just(binding));

            reader.get().uri("/personal/album_sublist").exchange().expectStatus().isOk();
            reader.get().uri("/personal/album_sublist").exchange().expectStatus().isEqualTo(429);

            verify(limiter, times(2)).tryAcquire("user:reader", userLimit);
            verifyNoMoreInteractions(limiter);
        }

        @Test
        void removedDebugRoutesAreUnreachable() {
            var console = signedIn(new NcmConsoleEndpoint(bootstrap).endpoint(), "operator", "ROLE_super-role");
            console.get().uri("/calls/album_list").exchange().expectStatus().isNotFound();
            console.get().uri("/calls/register_anonimous").exchange().expectStatus().isNotFound();
            console.post().uri("/calls/album").header(NcmGateway.REQUEST_HEADER, "1")
                .exchange().expectStatus().isNotFound();
            web.get().uri("/debug/album_list").exchange().expectStatus().isNotFound();
            web.post().uri("/debug/album").exchange().expectStatus().isNotFound();
            verifyNoInteractions(accounts, executor, bootstrap, limiter, settings);
        }

        private static WebTestClient signedIn(RouterFunction<ServerResponse> routes, String username, String authority) {
            var auth = new TestingAuthenticationToken(username, null, authority);
            return WebTestClient.bindToRouterFunction(routes)
                .webFilter((exchange, chain) -> chain.filter(exchange)
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
                .build();
        }
    }
}
