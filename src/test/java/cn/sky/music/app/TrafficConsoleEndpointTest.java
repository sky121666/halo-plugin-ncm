package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import cn.sky.music.app.dto.MusicApiDtos;
import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.spi.MusicProvider;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.media.Schema;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springdoc.core.fn.RouterOperation;
import org.springdoc.webflux.core.visitor.RouterFunctionVisitor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.RequestMethod;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

class TrafficConsoleEndpointTest {

    private static final String PATH = "/traffic/summary";
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private final MusicProvider.MusicClock clock = () -> Instant.parse("2026-12-13T04:00:00Z");

    @Test
    void reportsOnlyTheInjectedMetersWithFiveSecondRateAndSixtyOrderedBuckets() {
        var traffic = new MediaTrafficService(clock, fake.client());
        var web = signedIn(endpoint(traffic));
        web.get().uri(PATH).exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.items").isEmpty();

        traffic.record("netease", "CLOUD", 2_000_000_000);
        traffic.record("netease", "CLOUD", 1_000_000_000);
        web.get().uri(PATH).exchange().expectStatus().isOk()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().json("""
                {"zoneId":"%s","windowSeconds":5,"items":[
                  {"provider":"netease","kind":"CLOUD","bytesPerSecond":600000000,
                   "todayBytes":3000000000,"monthBytes":3000000000,"recentBytes":[%s3000000000]}
                ]}
                """.formatted(ZoneId.systemDefault().getId(), "0,".repeat(59)), JsonCompareMode.STRICT);
    }

    @Test
    void rejectsAnonymousRequestsBeforeReadingTraffic() {
        var traffic = mock(MediaTrafficService.class);
        WebTestClient.bindToRouterFunction(endpoint(traffic).endpoint()).build()
            .get().uri(PATH).exchange().expectStatus().isUnauthorized()
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.error").isEqualTo("auth_required");
        verifyNoInteractions(traffic);
    }

    @Test
    void snapshotFailuresReturnAnUncachedErrorWithoutInternalDetails() {
        var traffic = mock(MediaTrafficService.class);
        when(traffic.snapshot()).thenReturn(Mono.error(new IllegalStateException("private detail")));
        signedIn(endpoint(traffic)).get().uri(PATH).exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().json("""
                {"error":"upstream_unavailable","message":"Internal server error"}
                """, JsonCompareMode.STRICT);
    }

    @Test
    void legacyConstructorDoesNotReportAnIndependentEmptyMeter() {
        var legacy = new MusicConsoleEndpoint(null, null, null, fake.client(), null, null,
            new RequestGuard(fake.client(), null), clock, null);
        signedIn(legacy).get().uri(PATH).exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .expectBody().jsonPath("$.error").isEqualTo("upstream_unavailable");
    }

    @Test
    void exposesOneParameterlessConsoleGetWithRequiredSummaryFields() {
        var endpoint = endpoint(mock(MediaTrafficService.class));
        assertThat(endpoint.groupVersion().toString()).isEqualTo("console.api.music.5ee.net/v1alpha1");
        var visitor = new RouterFunctionVisitor();
        endpoint.endpoint().accept(visitor);
        assertThat(visitor.getRouterFunctionDatas()).filteredOn(route -> PATH.equals(route.getPath()))
            .singleElement().satisfies(route -> {
                assertThat(route.getMethods()).containsExactly(RequestMethod.GET);
                var operation = new RouterOperation(route).getOperation();
                assertThat(operation.operationId()).isEqualTo("GetConsoleTrafficSummary");
                assertThat(operation.tags()).containsExactly("console.api.music.5ee.net/v1alpha1/MusicConsole");
                assertThat(operation.parameters()).isEmpty();
                assertThat(operation.responses()[0].content()[0].schema().implementation())
                    .isEqualTo(MusicApiDtos.TrafficSummary.class);
            });
        var schemas = ModelConverters.getInstance().readAll(MusicApiDtos.TrafficSummary.class);
        Schema<?> summary = schemas.get("MusicTrafficSummary");
        Schema<?> row = schemas.get("MusicTrafficRow");
        assertThat(summary.getRequired()).containsExactlyInAnyOrder("zoneId", "windowSeconds", "items");
        assertThat(row.getRequired()).containsExactlyInAnyOrder("provider", "kind", "bytesPerSecond",
            "todayBytes", "monthBytes", "recentBytes");
    }

    private MusicConsoleEndpoint endpoint(MediaTrafficService traffic) {
        return new MusicConsoleEndpoint(null, null, null, fake.client(), null, null,
            new RequestGuard(fake.client(), null), clock, null, null, traffic);
    }

    private WebTestClient signedIn(MusicConsoleEndpoint endpoint) {
        var user = new User();
        var metadata = new Metadata();
        metadata.setName("operator");
        metadata.setCreationTimestamp(clock.now());
        user.setMetadata(metadata);
        user.setSpec(new User.UserSpec());
        fake.client().create(user).block();
        // 模拟 Halo 已按权限放行的聚合角色。模板权限边界由 RoleTemplatesRbacTest 验证。
        var auth = UsernamePasswordAuthenticationToken.authenticated("operator", null,
            List.of(new SimpleGrantedAuthority("ROLE_site-operator")));
        return WebTestClient.bindToRouterFunction(endpoint.endpoint())
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();
    }
}
