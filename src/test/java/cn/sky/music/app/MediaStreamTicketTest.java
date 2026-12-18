package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import cn.sky.music.core.FakeExtensionClient;
import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.PoolAdmission;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.RateLimiter;
import cn.sky.music.core.security.SecretBox;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.legacy.LegacyNcmCardAdapter;
import cn.sky.music.provider.subsonic.SubsonicProvider;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.server.WebHandler;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 伪时钟下验证：已接受的音频流跨票据过期继续，新 Range 用过期票据仍 401，
 * 撤权在轮询时限内生效，30 分钟硬上限仍然有效。
 */
class MediaStreamTicketTest {

    private static final String PLAYLIST_ID = "stream-pl";
    // NAS 曲目 ID 不透明，即使恰好与云盘媒体 ID 同形也应计入 AUDIO。
    private static final String TRACK_ID = "cloud:302:standard";
    private static final Duration POLL = MediaProxyHandler.DEFAULT_REVOCATION_POLL_INTERVAL;

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-08T12:00:00Z"));
    private final MusicProvider.MusicClock clock = now::get;
    private final FakeExtensionClient fake = new FakeExtensionClient();
    private AccountPoolService poolService;
    private V1SecretStore secretStore;
    private MusicAccessService access;
    private MediaTicketService tickets;
    private ProviderRegistry registry;
    private String serverId;
    private Sinks.Many<byte[]> chunks;
    private SafeHttpClient.StreamResponse streamResponse;
    private final ReactiveExtensionClient trafficStore = mock(ReactiveExtensionClient.class, delegatesTo(fake.client()));
    private final MediaTrafficService traffic = spy(new MediaTrafficService(clock, trafficStore));
    private WebHandler mediaHandler;
    private WebTestClient web;

    @BeforeEach
    void setUp() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secretStore = new V1SecretStore(fake.client(), SecretBox.fromMasterKeys("k1", Map.of("k1", key)));
        poolService = new AccountPoolService(fake.client(), secretStore, clock, PoolAdmission.defaults(), "node-1");

        chunks = Sinks.many().unicast().onBackpressureBuffer();
        streamResponse = new SafeHttpClient.StreamResponse(206,
            Map.of("Content-Type", List.of("audio/mpeg"), "Content-Range", List.of("bytes 0-7/100")),
            chunks.asFlux());
        SafeHttpClient http = new SafeHttpClient() {
            @Override
            public Mono<Response> execute(Request request) {
                if (request.url().contains("getPlaylist")) {
                    return Mono.just(playlist(TRACK_ID));
                }
                if (request.url().contains("getSong")) {
                    String rawId = UriComponentsBuilder.fromUriString(request.url()).build()
                        .getQueryParams().getFirst("id");
                    String id = URLDecoder.decode(rawId, StandardCharsets.UTF_8);
                    return Mono.just(jsonResponse("""
                        {"subsonic-response":{"status":"ok","song":{"id":"%s","suffix":"mp3","contentType":"audio/mpeg","bitRate":320}}}
                        """.formatted(id)));
                }
                return Mono.just(new Response(404, Map.of(), new byte[0]));
            }

            @Override
            public <T> Mono<T> executeStream(Request request, Function<StreamResponse, Mono<T>> handler) {
                return handler.apply(streamResponse);
            }
        };

        registry = new ProviderRegistry(List.of(new SubsonicProvider(http, clock)));
        tickets = new MediaTicketService(MediaTicketService.randomKey(), clock);
        access = spy(new MusicAccessService(registry, poolService, secretStore, fake.client(), tickets, clock));
        serverId = UUID.randomUUID().toString();
        registerShowcase(serverId);
        publishPlaylist(serverId);
        web = frontend(http);
    }

    @Test
    void acceptedStreamContinuesPastTicketExpiryButNewRangeStillNeedsAFreshTicket() {
        String url = playUrl();
        var exchange = range(url);
        StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange))
            .expectSubscription()
            .then(() -> emit("1234"))
            .then(() -> now.set(now.get().plus(Duration.ofMinutes(11))))
            .expectNoEvent(POLL.multipliedBy(2).plusSeconds(1))
            .then(() -> emit("5678"))
            .then(() -> chunks.tryEmitComplete())
            .expectComplete().verify(Duration.ofSeconds(3));
        verify(access, times(2)).revalidateMediaStream(any(), any(), any());
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT);
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("12345678");

        web.get().uri(url).header(HttpHeaders.RANGE, "bytes=0-3").exchange()
            .expectStatus().isUnauthorized();
        verify(traffic, times(2)).record("subsonic", "AUDIO", 4);
        verifyStreamFinished();
    }

    @Test
    void shutdownPersistsBytesDeliveredWhileTheFirstBatchIsBeingSaved() throws Exception {
        var creating = new CountDownLatch(1);
        var release = Sinks.<Void>empty();
        doAnswer(call -> {
            ConfigMap config = call.getArgument(0);
            return Mono.defer(() -> {
                creating.countDown();
                return release.asMono().then(fake.client().create(config));
            });
        }).when(trafficStore).create(any(ConfigMap.class));
        var exchange = range(playUrl());
        traffic.start();
        var written = mediaHandler.handle(exchange).toFuture();
        emit("123");
        var stopped = CompletableFuture.runAsync(traffic::stop);
        try {
            assertThat(creating.await(2, TimeUnit.SECONDS)).isTrue();
            emit("45678");
            assertThat(chunks.tryEmitComplete()).isEqualTo(Sinks.EmitResult.OK);
            written.get(1, TimeUnit.SECONDS);
            assertThat(stopped).isNotDone();
            assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("12345678");
        } finally {
            release.tryEmitEmpty();
            stopped.get(2, TimeUnit.SECONDS);
        }
        assertRestoredBytes(8);
    }

    private enum StopAt { BEFORE_REQUEST, BEFORE_FIRST_CHUNK, MID_STREAM }

    @ParameterizedTest
    @CsvSource({
        "MID_STREAM, complete",
        "BEFORE_FIRST_CHUNK, cancel",
        "BEFORE_FIRST_CHUNK, error",
        "BEFORE_REQUEST, complete"
    })
    void persistsLateBytesAfterShutdownEvenIfThereWasNoFirstChunk(StopAt stopAt, String terminal) throws Exception {
        var exchange = range(playUrl());
        if (stopAt == StopAt.BEFORE_REQUEST) traffic.stop();
        var written = mediaHandler.handle(exchange).toFuture();
        boolean started = stopAt == StopAt.MID_STREAM;
        if (started) emit("123");
        if (stopAt != StopAt.BEFORE_REQUEST) traffic.stop();
        var saved = new CountDownLatch(1);
        var lateWrite = doAnswer(call -> {
            ConfigMap config = call.getArgument(0);
            return (started ? fake.client().update(config) : fake.client().create(config))
                .doOnNext(ignored -> saved.countDown());
        }).when(trafficStore);
        if (started) lateWrite.update(any(ConfigMap.class));
        else lateWrite.create(any(ConfigMap.class));
        if (stopAt == StopAt.BEFORE_REQUEST) emit("123");
        emit("45");
        emit("678");
        switch (terminal) {
            case "complete" -> {
                assertThat(chunks.tryEmitComplete()).isEqualTo(Sinks.EmitResult.OK);
                written.get(1, TimeUnit.SECONDS);
                assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("12345678");
            }
            case "cancel" -> assertThat(written.cancel(true)).isTrue();
            case "error" -> {
                var failure = new IllegalStateException("stream interrupted");
                assertThat(chunks.tryEmitError(failure)).isEqualTo(Sinks.EmitResult.OK);
                assertThatThrownBy(written::join).hasCause(failure);
            }
            default -> throw new AssertionError(terminal);
        }
        assertThat(saved.await(2, TimeUnit.SECONDS)).isTrue();
        assertRestoredBytes(stopAt == StopAt.BEFORE_FIRST_CHUNK ? 5 : 8);
    }

    private void assertRestoredBytes(long expected) {
        var restored = new MediaTrafficService(clock, fake.client()).snapshot().block().items();
        assertThat(restored).hasSize(1);
        var row = restored.getFirst();
        assertThat(row.kind()).isEqualTo("AUDIO");
        assertThat(row.todayBytes()).isEqualTo(expected);
        assertThat(row.monthBytes()).isEqualTo(expected);
    }

    @Test
    void countsEachNonemptyChunkBeforeTheStreamCompletes() {
        streamResponse = new SafeHttpClient.StreamResponse(200, Map.of(HttpHeaders.CONTENT_LENGTH, List.of("999")),
            Flux.concat(Flux.just(new byte[] {1, 2}, new byte[0]), Flux.defer(() -> {
                verify(traffic).record("subsonic", "AUDIO", 2);
                return Flux.just(new byte[] {3, 4, 5});
            })));
        web.get().uri(playUrl()).exchange().expectStatus().isOk()
            .expectBody(byte[].class).isEqualTo(new byte[] {1, 2, 3, 4, 5});
        verify(traffic).record("subsonic", "AUDIO", 3);
        verifyStreamFinished();
    }

    @Test
    void countsOnlyTheRequestedChunkWhenTheResponseWriterCancels() {
        var cancelled = new AtomicBoolean();
        var closed = new AtomicInteger();
        streamResponse = new SafeHttpClient.StreamResponse(200,
            Map.of(HttpHeaders.CONTENT_LENGTH, List.of("999")),
            Flux.just(new byte[] {1, 2}, new byte[] {3, 4, 5}).doOnCancel(() -> cancelled.set(true)),
            closed::incrementAndGet);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(playUrl()));
        exchange.getResponse().setWriteHandler(body -> body.take(1).then());
        mediaHandler.handle(exchange).block(Duration.ofSeconds(3));

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cancelled).isTrue();
        assertThat(closed).hasValue(1);
        verify(traffic).record("subsonic", "AUDIO", 2);
        verifyStreamFinished();
    }

    @Test
    void keepsDeliveredBytesWhenTheNextChunkFails() {
        var failure = new IllegalStateException("stream interrupted");
        var closed = new AtomicInteger();
        streamResponse = new SafeHttpClient.StreamResponse(200, Map.of(),
            Flux.concat(Flux.just(new byte[] {1, 2, 3}), Flux.error(failure)), closed::incrementAndGet);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(playUrl()));
        assertThatThrownBy(() -> mediaHandler.handle(exchange).block(Duration.ofSeconds(3))).isSameAs(failure);
        assertThat(closed).hasValue(1);
        verify(traffic).record("subsonic", "AUDIO", 3);
        verifyStreamFinished();
    }

    @Test
    void headConditionalAndUnsatisfiedRangeCloseWithoutCounting() {
        String url = playUrl();
        var closed = new AtomicInteger();
        Flux<byte[]> unread = Flux.error(new AssertionError("Unexpected media subscription"));
        streamResponse = new SafeHttpClient.StreamResponse(200, Map.of(HttpHeaders.ETAG, List.of("\"v1\"")),
            unread, closed::incrementAndGet);
        var head = MockServerWebExchange.from(MockServerHttpRequest.head(url));
        mediaHandler.handle(head).block(Duration.ofSeconds(3));
        assertThat(head.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        var conditional = MockServerWebExchange.from(MockServerHttpRequest.get(url).ifNoneMatch("\"v1\""));
        mediaHandler.handle(conditional).block(Duration.ofSeconds(3));
        assertThat(conditional.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_MODIFIED);
        streamResponse = new SafeHttpClient.StreamResponse(416,
            Map.of(HttpHeaders.CONTENT_RANGE, List.of("bytes */100")), unread, closed::incrementAndGet);
        web.get().uri(url).header(HttpHeaders.RANGE, "bytes=100-").exchange().expectStatus().isEqualTo(416);
        assertThat(closed).hasValue(3);
        verifyNoInteractions(traffic);
    }

    @Test
    void revocationEndsAnAcceptedStreamWithinThePollInterval() {
        String url = playUrl();
        var exchange = range(url);
        StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange))
            .expectSubscription()
            .then(() -> emit("1234"))
            .then(() -> {
                poolService.disableShowcase("subsonic", serverId).block();
                access.clearShowcasePublishedItems(serverId);
            })
            .expectNoEvent(POLL.minusSeconds(1))
            .thenAwait(Duration.ofSeconds(1))
            .expectComplete().verify(Duration.ofSeconds(3));
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("1234");
        web.get().uri(url).header(HttpHeaders.RANGE, "bytes=0-3").exchange()
            .expectStatus().isForbidden();
        verify(traffic).record("subsonic", "AUDIO", 4);
        verifyStreamFinished();
    }

    @Test
    void stalledRevalidationTimesOutOnceAndStopsTheStreamWithoutOverflow() {
        var cancelled = stallRevalidation();
        var exchange = range(playUrl());
        StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange))
            .expectSubscription()
            .then(() -> emit("12"))
            .expectNoEvent(POLL.multipliedBy(2).minusSeconds(1))
            .then(() -> emit("34"))
            .thenAwait(Duration.ofSeconds(1))
            .expectComplete().verify(Duration.ofSeconds(3));
        verify(access).revalidateMediaStream(any(), any(), any());
        assertThat(cancelled).isTrue();
        assertThat(chunks.currentSubscriberCount()).isZero();
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("1234");
        verify(traffic, times(2)).record("subsonic", "AUDIO", 2);
        verifyStreamFinished();
    }

    @Test
    void clientDisconnectCancelsAnOutstandingRevalidationAndTheUpstream() {
        var cancelled = stallRevalidation();
        var exchange = range(playUrl());
        exchange.getResponse().setWriteHandler(Flux::then);
        StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange))
            .expectSubscription()
            .then(() -> emit("12"))
            .expectNoEvent(POLL.plusSeconds(1))
            .thenCancel().verify(Duration.ofSeconds(3));
        assertThat(cancelled).isTrue();
        assertThat(chunks.currentSubscriberCount()).isZero();
        verify(traffic).record("subsonic", "AUDIO", 2);
        verifyStreamFinished();
    }

    private void verifyStreamFinished() {
        verify(traffic).streamFinished();
        verifyNoMoreInteractions(traffic);
    }

    private AtomicBoolean stallRevalidation() {
        var cancelled = new AtomicBoolean();
        doReturn(Mono.never().doOnCancel(() -> cancelled.set(true)))
            .when(access).revalidateMediaStream(any(), any(), any());
        return cancelled;
    }

    @Test
    void publishedNasCoverCanBeRenewedUntilTheShowcaseIsWithdrawn() {
        String ref = encoded(serverId, ResourceKind.PLAYLIST, PLAYLIST_ID);
        var response = web.get().uri("/music/v1/catalog/" + ref + "?limit=1").exchange()
            .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(response).isNotNull();
        String cover = (String) ((Map<?, ?>) response.get("summary")).get("coverUrl");
        assertThat(cover).startsWith("/music/v1/media/").contains("#exp=");
        String request = cover.split("#", 2)[0] + "&renewCover=1";

        now.set(now.get().plus(Duration.ofMinutes(11)));
        web.get().uri(request).exchange().expectStatus().isOk().expectBody().jsonPath("$.coverUrl").value(value ->
            assertThat((String) value).startsWith(cover.split("\\?", 2)[0] + "?ticket=").contains("#exp="));

        poolService.disableShowcase("subsonic", serverId).block();
        web.get().uri(request).exchange().expectStatus().isForbidden();
    }

    @Test
    void stalledCoverRevalidationTimesOutAndReleasesCoverSlot() {
        byte[] pngBytes = new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0 };
        streamResponse = new SafeHttpClient.StreamResponse(200,
            Map.of(HttpHeaders.CONTENT_TYPE, List.of("image/png")),
            Flux.just(pngBytes));

        String ref = encoded(serverId, ResourceKind.PLAYLIST, PLAYLIST_ID);
        var response = web.get().uri("/music/v1/catalog/" + ref + "?limit=1").exchange()
            .expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(response).isNotNull();
        String coverUrl = ((String) ((Map<?, ?>) response.get("summary")).get("coverUrl")).split("#", 2)[0];

        var cancelled = new AtomicInteger();
        doReturn(Mono.never().doOnCancel(cancelled::incrementAndGet))
            .when(access).revalidateMediaTicket(any(), any(), any());

        // 超过默认单 IP 封面上限（16），验证每次超时都会立即归还封面并发槽位
        for (int i = 0; i < 18; i++) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(coverUrl));
            StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange))
                .expectSubscription()
                .expectNoEvent(POLL.minusSeconds(1))
                .thenAwait(Duration.ofSeconds(1))
                .expectComplete().verify(Duration.ofSeconds(3));
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        }
        assertThat(cancelled).hasValue(18);

        doReturn(Mono.empty()).when(access).revalidateMediaTicket(any(), any(), any());
        var emptyExchange = MockServerWebExchange.from(MockServerHttpRequest.get(coverUrl));
        mediaHandler.handle(emptyExchange).block(Duration.ofSeconds(3));
        assertThat(emptyExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        org.mockito.Mockito.doCallRealMethod().when(access).revalidateMediaTicket(any(), any(), any());
        streamResponse = new SafeHttpClient.StreamResponse(200,
            Map.of(HttpHeaders.CONTENT_TYPE, List.of("image/png")),
            Flux.just(pngBytes));
        web.get().uri(coverUrl).exchange().expectStatus().isOk()
            .expectBody(byte[].class).isEqualTo(pngBytes);
    }

    @Test
    void hardCapEndsTheStreamEvenWithoutAnyAuthorizationChange() {
        var exchange = range(playUrl());
        StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange))
            .expectSubscription()
            .expectNoEvent(Duration.ofMinutes(30).minusSeconds(1))
            .thenAwait(Duration.ofSeconds(1))
            .expectComplete().verify(Duration.ofSeconds(3));
        assertThat(chunks.currentSubscriberCount()).isZero();
        verifyNoInteractions(traffic);
    }

    @Test
    void disablingHaloUserEndsAnEstablishedPersonalStreamWithinThePollInterval() {
        var bound = setupPersonalUserStream(AudiencePolicy.Mode.AUTHENTICATED, Set.of());
        var exchange = range(bound.url());
        StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(bound.auth())))
            .expectSubscription()
            .then(() -> emit("1234"))
            .then(() -> {
                User updated = fake.client().fetch(User.class, "alice").block();
                assertThat(updated).isNotNull();
                updated.getSpec().setDisabled(true);
                fake.client().update(updated).block();
            })
            .expectNoEvent(POLL.minusSeconds(1))
            .thenAwait(Duration.ofSeconds(1))
            .expectComplete().verify(Duration.ofSeconds(3));
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("1234");
        assertThat(chunks.currentSubscriberCount()).isZero();
        verify(traffic).record("subsonic", "AUDIO", 4);
        verifyStreamFinished();
    }

    @Test
    void revokingRequiredRoleEndsAnEstablishedPersonalStreamWithinThePollInterval() {
        var bound = setupPersonalUserStream(AudiencePolicy.Mode.ROLE_ALLOWLIST, Set.of("music-member"));
        var exchange = range(bound.url());
        StepVerifier.withVirtualTime(() -> mediaHandler.handle(exchange)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(bound.auth())))
            .expectSubscription()
            .then(() -> emit("1234"))
            .then(() -> {
                User updated = fake.client().fetch(User.class, "alice").block();
                assertThat(updated).isNotNull();
                updated.getMetadata().setAnnotations(Map.of("rbac.authorization.halo.run/role-names", "[]"));
                fake.client().update(updated).block();
            })
            .expectNoEvent(POLL.minusSeconds(1))
            .thenAwait(Duration.ofSeconds(1))
            .expectComplete().verify(Duration.ofSeconds(3));
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("1234");
        assertThat(chunks.currentSubscriberCount()).isZero();
        verify(traffic).record("subsonic", "AUDIO", 4);
        verifyStreamFinished();
    }

    private record PersonalStreamSetup(UsernamePasswordAuthenticationToken auth, String url) {
    }

    private PersonalStreamSetup setupPersonalUserStream(AudiencePolicy.Mode bindMode, Set<String> bindRoles) {
        User user = new User();
        Metadata md = new Metadata();
        md.setName("alice");
        md.setCreationTimestamp(now.get());
        md.setAnnotations(Map.of("rbac.authorization.halo.run/role-names", "[\"music-member\"]"));
        user.setMetadata(md);
        User.UserSpec userSpec = new User.UserSpec();
        userSpec.setDisabled(false);
        user.setSpec(userSpec);
        fake.client().create(user).block();

        String owner = AccountPoolService.deriveOwnerKey(user);
        String secretName = "personal-secret-alice";
        secretStore.createImmutable(new V1SecretStore.SecretMeta(
                secretName, "subsonic", "cred", owner, serverId, now.get().plusSeconds(3600), false, "personal"),
            Map.of("authType", "apiKey", "apiKey", "user-key")).block();

        ProviderAccountPool pool = poolService.getOrCreatePool("subsonic").block();
        assertThat(pool).isNotNull();
        pool.getSpec().setEnabled(true);
        pool.getSpec().setBindMode(bindMode);
        pool.getSpec().setBindRoles(new java.util.LinkedHashSet<>(bindRoles));
        ProviderAccountPool.Binding binding = new ProviderAccountPool.Binding();
        binding.setSecretName(secretName);
        binding.setBindingId("alice-b1");
        binding.setServerId(serverId);
        binding.setAuthzEpoch(1L);
        pool.getSpec().getBindings().put(owner, binding);
        fake.client().update(pool).block();

        var authToken = new UsernamePasswordAuthenticationToken("alice", "n/a", List.of(
            new SimpleGrantedAuthority("ROLE_authenticated"),
            new SimpleGrantedAuthority("ROLE_music-member")));
        var guard = new RequestGuard(fake.client(), null);
        var resolvedAuth = guard.resolveCaller(null)
            .flatMap(caller -> access.resolvePersonal("subsonic", caller, false))
            .contextWrite(ReactiveSecurityContextHolder.withAuthentication(authToken))
            .block();
        assertThat(resolvedAuth).isNotNull();
        ResourceRef mediaRef = new ResourceRef("subsonic", serverId, ResourceKind.MEDIA, TRACK_ID);
        String url = "/music/v1/media/" + ResourceRefCodec.encode(mediaRef)
            + "?ticket=" + access.issueMediaTicket(resolvedAuth, mediaRef);
        return new PersonalStreamSetup(authToken, url);
    }

    private WebTestClient frontend(SafeHttpClient http) {
        var guard = new RequestGuard(fake.client(), null);
        var settings = new MusicSettings(null) {
            @Override public Mono<Frontstage> frontstage() { return Mono.just(Frontstage.DEFAULT); }
            @Override public Mono<Player> player() { return Mono.just(Player.DEFAULT); }
            @Override public Mono<Network> network() { return Mono.just(Network.DEFAULT); }
            @Override public Mono<Ai> ai() { return Mono.just(Ai.DEFAULT); }
        };
        var proxy = new MediaProxyHandler(access, guard, settings, http, fake.client(), traffic);
        mediaHandler = RouterFunctions.toWebHandler(RouterFunctions.route(
            RequestPredicates.path("/music/v1/media/{ref}"), proxy::handle));
        var front = new MusicFrontstageRouter(registry, poolService, access, proxy, guard, settings,
            new RateLimiter(1024, clock), fake.client());
        var legacy = new LegacyNcmCardAdapter(front);
        return WebTestClient.bindToRouterFunction(
            front.musicV1Routes().and(legacy.legacyNcmRoutes()).and(front.musicSpaRoutes())).build();
    }

    private void emit(String bytes) {
        assertThat(chunks.tryEmitNext(bytes.getBytes(StandardCharsets.US_ASCII))).isEqualTo(Sinks.EmitResult.OK);
    }

    private static MockServerWebExchange range(String url) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(url).header(HttpHeaders.RANGE, "bytes=0-7"));
    }

    private String playUrl() {
        Map<?, ?> body = web.get().uri("/music/v1/play/" + encoded(serverId, ResourceKind.TRACK, TRACK_ID))
            .exchange().expectStatus().isOk().expectBody(Map.class).returnResult().getResponseBody();
        assertThat(body).isNotNull();
        assertThat(body.get("deliveryType")).isEqualTo("proxy");
        return (String) body.get("url");
    }

    private void registerShowcase(String serverId) {
        var spec = new ServerDefinition.Spec();
        spec.setDisplayName("NAS");
        spec.setBaseUrl("https://nas.example.test");
        fake.client().create(ServerDefinition.create("subsonic", serverId, spec)).block();
        poolService.registerServer("subsonic", serverId).block();
        String op = UUID.randomUUID().toString();
        String secret = poolService.prepareShowcaseSecret("subsonic", serverId, op).block();
        secretStore.createImmutable(new V1SecretStore.SecretMeta(secret, "subsonic", "showcase", serverId, op,
            Instant.parse("2026-12-08T13:00:00Z"), true, "sc"),
            Map.of("authType", "apiKey", "apiKey", "ro-key")).block();
        poolService.commitShowcase("subsonic", serverId, op, "ro-user", "k1").block();
    }

    private void publishPlaylist(String serverId) {
        var spec = new FeaturedPlaylist.Spec();
        spec.setProviderId("subsonic");
        spec.setServerId(serverId);
        spec.setPlaylistId(PLAYLIST_ID);
        spec.setPublished(true);
        spec.setUsesShowcase(true);
        fake.client().create(FeaturedPlaylist.create(serverId, spec)).block();
    }

    private static SafeHttpClient.Response playlist(String... trackIds) {
        var tracks = new ArrayList<String>();
        for (String trackId : trackIds) {
            tracks.add("""
                {"id":"%s","title":"Song","duration":60,"coverArt":"cover-%s",
                "artists":[{"id":"artist-%s","name":"Artist","coverArt":"avatar-%s"}]}
                """.formatted(trackId, trackId, trackId, trackId));
        }
        return jsonResponse("""
            {"subsonic-response":{"status":"ok","playlist":{"id":"%s","name":"Demo","coverArt":"playlist-cover",
            "changed":"v1","songCount":%d,"entry":[%s]}}}
            """.formatted(PLAYLIST_ID, trackIds.length, String.join(",", tracks)));
    }

    private static SafeHttpClient.Response jsonResponse(String json) {
        return new SafeHttpClient.Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8));
    }

    private static String encoded(String serverId, ResourceKind kind, String id) {
        return ResourceRefCodec.encode(new ResourceRef("subsonic", serverId, kind, id));
    }
}
