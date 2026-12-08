package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.AuthModels;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.Metadata;

/**
 * 针对 v1.0.0 全量自审修复的 P0/P1 回归测试：
 * <ul>
 *   <li>Halo {@link User} 实时角色注解吊销旧 {@code super-role} 不再与过期 session 权限并集；</li>
 *   <li>NAS（Subsonic）歌单曲目自动签发 {@code /music/v1/media/{ref}?ticket=...} 封面 URL；</li>
 *   <li>{@code /music/v1/providers} 输出与前端 TS 对齐的 {@code AuthFlowDescriptor} 字段；</li>
 *   <li>UC 绑号 HMAC {@code riskToken} 防伪造、{@code startAuth} 失败自动回滚预留、重复 query 参数返回 JSON 400；</li>
 *   <li>媒体代理流式透传（{@code executeStream}）与单服务器 {@code maxConcurrentStreams} 并发上限；</li>
 *   <li>{@code SecretBox} HKDF 子密钥派生确定性与用途隔离。</li>
 * </ul>
 */
class SelfReviewRegressionTest {

    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");

    private FakeExtensionClient fake;
    private SecretBox secretBox;
    private V1SecretStore secretStore;
    private AccountPoolService poolService;
    private MusicAccessService access;
    private RequestGuard guard;
    private MusicSettings settings;
    private MusicProvider.MusicClock clock;

    @BeforeEach
    void setUp() {
        fake = new FakeExtensionClient();
        clock = () -> NOW;
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secretBox = SecretBox.fromMasterKeys("k1", Map.of("k1", key));
        secretStore = new V1SecretStore(fake.client(), secretBox);
        poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");
        guard = new RequestGuard(fake.client(), null);
        settings = new MusicSettings(null) {
            @Override public Mono<Frontstage> frontstage() { return Mono.just(Frontstage.DEFAULT); }
            @Override public Mono<Player> player() { return Mono.just(Player.DEFAULT); }
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
            @Override public Mono<Ai> ai() { return Mono.just(Ai.DEFAULT); }
        };
    }

    @Test
    void secretBoxDerivesDeterministicDistinctSubKeys() {
        byte[] a1 = secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1");
        byte[] a2 = secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1");
        byte[] b1 = secretBox.deriveSubKeyOrNull("risk-token-hmac-v1");
        assertThat(a1).hasSize(32).isEqualTo(a2);
        assertThat(b1).hasSize(32).isNotEqualTo(a1);
    }

    @Test
    void requestGuardDropsRevokedSessionSuperRoleWhenUserAnnotationPresent() {
        User u = new User();
        Metadata m = new Metadata();
        m.setName("alice");
        m.setCreationTimestamp(NOW);
        m.setAnnotations(Map.of("rbac.authorization.halo.run/role-names", "[\"editor\"]"));
        u.setMetadata(m);
        User.UserSpec spec = new User.UserSpec();
        spec.setDisabled(false);
        u.setSpec(spec);
        fake.client().create(u).block();

        var staleAuth = new UsernamePasswordAuthenticationToken("alice", "n/a", List.of(
            new SimpleGrantedAuthority("ROLE_super-role"),
            new SimpleGrantedAuthority("ROLE_authenticated")
        ));

        var resolved = guard.resolveCaller(null)
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(staleAuth))
            .block();
        assertThat(resolved).isNotNull();
        assertThat(resolved.authenticated()).isTrue();
        assertThat(resolved.roles().liveUserRoles()).contains("editor", "authenticated");
        assertThat(resolved.roles().liveUserRoles()).doesNotContain("super-role");
    }

    @Test
    @SuppressWarnings("unchecked")
    void providersDescriptorMatchesFrontendContractAndSubsonicCatalogSignsCoverUrl() {
        SafeHttpClient stubHttp = req -> {
            if (req.url().contains("getPlaylist")) {
                String json = "{\"subsonic-response\":{\"status\":\"ok\",\"playlist\":{\"id\":\"pl1\",\"name\":\"Demo\",\"coverArt\":\"pl-cov\","
                    + "\"entry\":[{\"id\":\"tr1\",\"title\":\"Song\",\"duration\":60,\"coverArt\":\"tr-cov\"}]}}}";
                return Mono.just(new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };
        var subsonic = new SubsonicProvider(stubHttp, clock);
        var registry = new ProviderRegistry(List.of(subsonic));
        var tickets = new MediaTicketService(secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1"), clock);
        access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);
        var proxy = new MediaProxyHandler(access, guard, settings, stubHttp, fake.client());
        var front = new MusicFrontstageRouter(registry, poolService, access, proxy, guard, settings, new RateLimiter(1024, clock), fake.client());

        WebTestClient web = WebTestClient.bindToRouterFunction(front.musicV1Routes()).build();

        // 1. AuthFlowDescriptor 精确字段名（id / multiReplicaStateless / requiresUpstreamServer / fields）
        web.get().uri("/music/v1/providers")
            .exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.items[0].id").isEqualTo("subsonic")
            .jsonPath("$.items[0].authFlows[0].id").isEqualTo("password")
            .jsonPath("$.items[0].authFlows[0].multiReplicaStateless").isEqualTo(true)
            .jsonPath("$.items[0].authFlows[0].requiresUpstreamServer").isEqualTo(true)
            .jsonPath("$.items[0].authFlows[0].fields[0]").isEqualTo("username")
            .jsonPath("$.items[0].authFlows[1].id").isEqualTo("apikey");

        // 2. NAS 歌单目录自动签发带 ticket 的同源封面代理 URL
        String srvId = UUID.randomUUID().toString();
        ServerDefinition.Spec ss = new ServerDefinition.Spec();
        ss.setDisplayName("NAS");
        ss.setBaseUrl("https://nas.example.com");
        fake.client().create(ServerDefinition.create("subsonic", srvId, ss)).block();
        poolService.registerServer("subsonic", srvId).block();

        String op = UUID.randomUUID().toString();
        String scSecret = poolService.prepareShowcaseSecret("subsonic", srvId, op).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            scSecret, "subsonic", "showcase", srvId, op, NOW.plusSeconds(3600), true, "sc"),
            Map.of("authType", "apiKey", "apiKey", "ro-key")).block();
        poolService.commitShowcase("subsonic", srvId, op, "ro-user", "k1").block();

        FeaturedPlaylist.Spec fs = new FeaturedPlaylist.Spec();
        fs.setProviderId("subsonic");
        fs.setServerId(srvId);
        fs.setPlaylistId("pl1");
        fs.setPublished(true);
        fs.setUsesShowcase(true);
        fake.client().create(FeaturedPlaylist.create("f1", fs)).block();

        String plRef = ResourceRefCodec.encode(new ResourceRef("subsonic", srvId, ResourceKind.PLAYLIST, "pl1"));
        Map<String, Object> body = web.get().uri("/music/v1/catalog/" + plRef)
            .exchange().expectStatus().isOk()
            .expectBody(Map.class).returnResult().getResponseBody();
        assertThat(body).isNotNull();
        Map<String, Object> pl = (Map<String, Object>) body.get("summary");
        assertThat((String) pl.get("coverUrl")).startsWith("/music/v1/media/").contains("?ticket=");
        List<Map<String, Object>> tracks = (List<Map<String, Object>>) body.get("tracks");
        assertThat((String) tracks.get(0).get("coverUrl")).startsWith("/music/v1/media/").contains("?ticket=");
    }

    @Test
    void ucEndpointRejectsForgedRiskTokenRollsBackFailedStartAndRejectsDuplicateOpId() {
        User u = new User();
        Metadata m = new Metadata();
        m.setName("bob");
        m.setCreationTimestamp(NOW);
        m.setAnnotations(Map.of("rbac.authorization.halo.run/role-names", "[\"super-role\"]"));
        u.setMetadata(m);
        User.UserSpec spec = new User.UserSpec();
        spec.setDisabled(false);
        u.setSpec(spec);
        fake.client().create(u).block();
        String bobOwnerKey = AccountPoolService.deriveOwnerKey(u);

        AtomicBoolean failStart = new AtomicBoolean(true);
        SubsonicProvider flakySubsonic = new SubsonicProvider(req -> Mono.error(new AssertionError("no http")), clock) {
            @Override
            public Mono<AuthModels.AuthStartResult> startAuth(
                String flowId, String serverId, String serverBaseUrl, Map<String, String> input, Map<String, String> deviceFields
            ) {
                if (failStart.get()) {
                    return Mono.error(new MusicException(MusicErrorCode.UPSTREAM_UNAVAILABLE, "simulated start boom"));
                }
                return super.startAuth(flowId, serverId, serverBaseUrl, input, deviceFields);
            }
        };

        String srvId = UUID.randomUUID().toString();
        ServerDefinition.Spec ss = new ServerDefinition.Spec();
        ss.setDisplayName("NAS");
        ss.setBaseUrl("https://nas.example.com");
        fake.client().create(ServerDefinition.create("subsonic", srvId, ss)).block();
        poolService.registerServer("subsonic", srvId).block();

        var registry = new ProviderRegistry(List.of(flakySubsonic));
        var tickets = new MediaTicketService(secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1"), clock);
        access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);
        byte[] riskKey = secretBox.deriveSubKeyOrNull("risk-token-hmac-v1");
        var uc = new MusicUcEndpoint(registry, poolService, secretStore, fake.client(), access, guard,
            clock, "node-1", settings, new RateLimiter(1024, clock), riskKey);

        var auth = new UsernamePasswordAuthenticationToken("bob", "n/a",
            List.of(new SimpleGrantedAuthority("ROLE_super-role"), new SimpleGrantedAuthority("ROLE_authenticated")));
        WebTestClient web = WebTestClient.bindToRouterFunction(uc.endpoint())
            .webFilter((exchange, chain) -> chain.filter(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)))
            .build();

        // 1. startAuth 失败必须自动回滚 reservation，避免占死绑号名额
        web.post().uri("/providers/subsonic/binding/start")
            .header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("flowId", "apikey", "serverId", srvId))
            .exchange()
            .expectStatus().isEqualTo(503);
        var poolAfterFail = poolService.getOrCreatePool("subsonic").block();
        assertThat(poolAfterFail.getSpec().getReservations()).doesNotContainKey(bobOwnerKey);

        // 2. NAS 外站绑定省略 riskToken 必须被后端强制拒绝 403；伪造 riskToken 同样拒绝 403
        failStart.set(false);
        @SuppressWarnings("unchecked")
        Map<String, Object> started = web.post().uri("/providers/subsonic/binding/start")
            .header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("flowId", "apikey", "serverId", srvId))
            .exchange()
            .expectStatus().isOk()
            .expectBody(Map.class).returnResult().getResponseBody();
        String opId = (String) started.get("opId");

        web.post().uri("/providers/subsonic/binding/confirm")
            .header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("opId", opId, "input", Map.of("apiKey", "k")))
            .exchange()
            .expectStatus().isForbidden();

        web.post().uri("/providers/subsonic/binding/confirm")
            .header(RequestGuard.WRITE_HEADER, "1")
            .bodyValue(Map.of("opId", opId, "riskToken", "forged-random-uuid", "input", Map.of("apiKey", "k")))
            .exchange()
            .expectStatus().isForbidden();

        // 3. 重复 ?opId=a&opId=b 返回 JSON 400（而非未捕获异常 500）
        web.get().uri("/providers/subsonic/binding/poll?opId=a&opId=b")
            .exchange()
            .expectStatus().isBadRequest()
            .expectBody().jsonPath("$.error").isEqualTo("invalid_argument");
    }

    @Test
    void gptAuditRegressionsSessionUpsertCidrEqualityIpLiteralRedirectAnd416Closer() {
        // 1. V1SecretStore.upsertMutableSession 更新已有 Secret 时不得重复 create 抛冲突
        var meta = new V1SecretStore.SecretMeta("music-v1-sess-test1", "qq", "session", "u1", "op1",
            NOW.plusSeconds(300), true, "qr");
        secretStore.upsertMutableSession(meta, Map.of("step", "1")).block();
        secretStore.upsertMutableSession(meta, Map.of("step", "2")).block();
        var readBack = secretStore.read("music-v1-sess-test1", "qq", "session", "u1").block();
        assertThat(readBack).isNotNull();
        assertThat(readBack.fields()).containsEntry("step", "2");

        // 2. SafeNetworkGuard.Cidr 按字节内容相等（避免 Netty 连接池反复重建驱逐）
        var c1 = cn.sky.music.core.security.SafeNetworkGuard.Cidr.parse("192.168.1.0/24");
        var c2 = cn.sky.music.core.security.SafeNetworkGuard.Cidr.parse("192.168.1.0/24");
        assertThat(c1).isEqualTo(c2).hasSameHashCodeAs(c2);

        // 3. IP 字面量与编码路径穿越被拦截
        var pubPolicy = new cn.sky.music.core.security.SafeNetworkGuard.ServerTrustPolicy(
            java.net.URI.create("https://nas.example.com/music"), false, List.of(), Set.of());
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            cn.sky.music.core.security.SafeNetworkGuard.assertHostLiteralAllowed(
                java.net.URI.create("http://127.0.0.1:8080/x"), pubPolicy))
            .isInstanceOf(MusicException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            cn.sky.music.core.security.SafeNetworkGuard.validateSameOriginRedirect(
                java.net.URI.create("https://nas.example.com/music/a"),
                "https://nas.example.com/music/%2e%2e/admin", pubPolicy))
            .isInstanceOf(MusicException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            cn.sky.music.core.security.SafeNetworkGuard.validateSameOriginRedirect(
                java.net.URI.create("https://nas.example.com/music/a"),
                "https://nas.example.com/music/../admin", pubPolicy))
            .isInstanceOf(MusicException.class);

        // 4. 受角色限制的公开源目录必须输出 private, no-store（严禁 public s-maxage）
        var restrictedSpec = new cn.sky.music.core.pool.ProviderAccountPool.Spec();
        restrictedSpec.setPublicReadMode(cn.sky.music.core.security.AudiencePolicy.Mode.ROLE_ALLOWLIST);
        var authCtx = new MusicAccessService.AuthorizedContext(
            null, restrictedSpec, cn.sky.music.spi.model.CallerContext.guest(Map.of()), 1L, 0L, false);
        assertThat(authCtx.cacheControl(120)).isEqualTo("private, no-store");

        // 5. MediaProxyHandler 在上游 416 时必须显式调用 StreamResponse.close() 释放底层连接
        AtomicBoolean closedOn416 = new AtomicBoolean(false);
        SafeHttpClient http416 = new SafeHttpClient() {
            @Override public Mono<Response> execute(Request r) { return Mono.error(new AssertionError()); }
            @Override
            public <T> Mono<T> executeStream(Request r, Function<StreamResponse, Mono<T>> h) {
                return h.apply(new StreamResponse(416, Map.of("Content-Range", List.of("bytes */100")),
                    Flux.never(), () -> closedOn416.set(true)));
            }
        };
        var sub = new SubsonicProvider(http416, clock);
        var reg = new ProviderRegistry(List.of(sub));
        var tks = new MediaTicketService(secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1"), clock);
        var acc = new MusicAccessService(reg, poolService, secretStore, fake.client(), tks, clock);
        String srv = UUID.randomUUID().toString();
        ServerDefinition.Spec sds = new ServerDefinition.Spec();
        sds.setDisplayName("S"); sds.setBaseUrl("https://nas.example.com");
        fake.client().create(ServerDefinition.create("subsonic", srv, sds)).block();
        poolService.registerServer("subsonic", srv).block();
        String op = UUID.randomUUID().toString();
        String scSec = poolService.prepareShowcaseSecret("subsonic", srv, op).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(scSec, "subsonic", "showcase", srv, op, NOW.plusSeconds(3600), true, "sc"),
            Map.of("authType", "apiKey", "apiKey", "k")).block();
        poolService.commitShowcase("subsonic", srv, op, "ro", "k1").block();
        ResourceRef ref = new ResourceRef("subsonic", srv, ResourceKind.TRACK, "t416");
        acc.recordShowcasePublishedItems(srv, Set.of("track:t416"));
        var resCtx = acc.resolvePlaybackOrRead("subsonic", srv, RequestGuard.ResolvedCaller.anonymous(), false, true, ref).block();
        String tk = acc.issueMediaTicket(resCtx, ref);
        var prx = new MediaProxyHandler(acc, guard, settings, http416, fake.client());
        var frt = new MusicFrontstageRouter(reg, poolService, acc, prx, guard, settings, new RateLimiter(1024, clock), fake.client());
        WebTestClient.bindToRouterFunction(frt.musicV1Routes()).build()
            .get().uri("/music/v1/media/" + ResourceRefCodec.encode(ref) + "?ticket=" + tk)
            .header(HttpHeaders.RANGE, "bytes=200-300")
            .exchange()
            .expectStatus().isEqualTo(416);
        assertThat(closedOn416.get()).isTrue();

        // 6. 策略推进 pool authzEpoch 后，旧 Showcase 媒体票据立即失效（403）
        var pool = poolService.getOrCreatePool("subsonic").block();
        poolService.updatePolicy("subsonic", new AccountPoolService.PolicyUpdate(
            true, cn.sky.music.core.security.AudiencePolicy.Mode.ALL, Set.of(),
            cn.sky.music.core.security.AudiencePolicy.Mode.ADMIN_ONLY, Set.of(),
            cn.sky.music.core.pool.ProviderAccountPool.LibraryWriteMode.INHERIT_BIND,
            pool.getMetadata().getVersion())).block();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            acc.revalidateMediaTicket(tk, ref, RequestGuard.ResolvedCaller.anonymous()).block())
            .isInstanceOf(MusicException.class);
    }

    @Test
    void mediaProxyStreamsChunksAndEnforcesPerServerConcurrencyCap() {
        Sinks.Many<byte[]> chunkSink = Sinks.many().unicast().onBackpressureBuffer();
        var firstEntered = new java.util.concurrent.CountDownLatch(1);
        var streamCounter = new java.util.concurrent.atomic.AtomicInteger();
        SafeHttpClient streamingHttp = new SafeHttpClient() {
            @Override
            public Mono<Response> execute(Request request) {
                return Mono.error(new AssertionError("Audio should stream via executeStream"));
            }

            @Override
            public <T> Mono<T> executeStream(Request request, Function<StreamResponse, Mono<T>> handler) {
                int n = streamCounter.incrementAndGet();
                Flux<byte[]> flux = n == 1
                    ? chunkSink.asFlux().doOnSubscribe(s -> firstEntered.countDown())
                    : Flux.just(new byte[] {9, 8});
                return handler.apply(new StreamResponse(
                    206,
                    Map.of("Content-Type", List.of("audio/flac"), "Content-Range", List.of("bytes 0-5/100")),
                    flux));
            }
        };

        var subsonic = new SubsonicProvider(streamingHttp, clock);
        var registry = new ProviderRegistry(List.of(subsonic));
        var tickets = new MediaTicketService(secretBox.deriveSubKeyOrNull("media-ticket-hmac-v1"), clock);
        access = new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock);

        String srvId = UUID.randomUUID().toString();
        ServerDefinition.Spec ss = new ServerDefinition.Spec();
        ss.setDisplayName("NAS-1");
        ss.setBaseUrl("https://nas.example.com");
        ss.setMaxConcurrentStreams(1);
        fake.client().create(ServerDefinition.create("subsonic", srvId, ss)).block();
        poolService.registerServer("subsonic", srvId).block();

        String op = UUID.randomUUID().toString();
        String scSecret = poolService.prepareShowcaseSecret("subsonic", srvId, op).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
            scSecret, "subsonic", "showcase", srvId, op, NOW.plusSeconds(3600), true, "sc"),
            Map.of("authType", "apiKey", "apiKey", "ro-key")).block();
        poolService.commitShowcase("subsonic", srvId, op, "ro-user", "k1").block();

        ResourceRef trRef = new ResourceRef("subsonic", srvId, ResourceKind.TRACK, "t-flac");
        access.recordShowcasePublishedItems(srvId, Set.of(trRef.itemId()));
        var resolved = access.resolvePlaybackOrRead("subsonic", srvId, RequestGuard.ResolvedCaller.anonymous(), false, true, trRef).block();
        String ticket = access.issueMediaTicket(resolved, trRef);
        String url = "/music/v1/media/" + ResourceRefCodec.encode(trRef) + "?ticket=" + ticket;

        var proxy = new MediaProxyHandler(access, guard, settings, streamingHttp, fake.client());
        var front = new MusicFrontstageRouter(registry, poolService, access, proxy, guard, settings, new RateLimiter(1024, clock), fake.client());
        WebTestClient web = WebTestClient.bindToRouterFunction(front.musicV1Routes()).build();

        // 在后台线程打开第一条流并等待上游订阅后，并发发起第二条，必须命中单服务器上限 429
        var firstFuture = java.util.concurrent.CompletableFuture.supplyAsync(() ->
            web.get().uri(url)
                .header(HttpHeaders.RANGE, "bytes=0-5")
                .exchange()
                .expectStatus().isEqualTo(206)
                .expectBody(byte[].class)
                .returnResult()
                .getResponseBody());
        try {
            assertThat(firstEntered.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            web.get().uri(url)
                .header(HttpHeaders.RANGE, "bytes=0-5")
                .exchange()
                .expectStatus().isEqualTo(429);

            chunkSink.tryEmitNext(new byte[] {1, 2, 3});
            chunkSink.tryEmitNext(new byte[] {4, 5, 6});
            chunkSink.tryEmitComplete();
            assertThat(firstFuture.get(3, java.util.concurrent.TimeUnit.SECONDS)).containsExactly(1, 2, 3, 4, 5, 6);

            // 第一条流结束后槽位必须已释放，第三条请求恢复 206
            web.get().uri(url)
                .header(HttpHeaders.RANGE, "bytes=0-1")
                .exchange()
                .expectStatus().isEqualTo(206)
                .expectBody(byte[].class).isEqualTo(new byte[] {9, 8});
        } catch (Exception e) {
            chunkSink.tryEmitComplete();
            throw new AssertionError(e);
        }
    }
}
