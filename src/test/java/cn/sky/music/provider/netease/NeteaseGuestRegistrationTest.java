package cn.sky.music.provider.netease;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class NeteaseGuestRegistrationTest {
    private static final CallerContext GUEST = CallerContext.guest(Map.of());
    private static final String REGISTER = "/weapi/register/anonimous";
    private static final String COMPATIBLE = "%052X".formatted(2);
    private static final SafeHttpClient.Response REGISTERED = response(200, "{\"code\":200,\"musicA\":\"guest\"}");
    private static final SafeHttpClient.Response CHARTS = response(200, "{\"code\":200,\"list\":[]}");

    private static String innerDigest(String deviceId) {
        String encoded = NeteaseCrypto.encodeAnonymousUsername(deviceId);
        String decoded = new String(Base64.getDecoder().decode(encoded), UTF_8);
        assertThat(decoded).startsWith(deviceId + " ");
        return decoded.substring(deviceId.length() + 1);
    }

    @ParameterizedTest
    @CsvSource({"1, true, false", "3, false, true", "30, true, true"})
    void incompatibleInnerDigestNeverReachesTheNetwork(int sample, boolean plus, boolean slash) {
        String incompatible = "%052X".formatted(sample);
        assertThat(innerDigest(incompatible).contains("+")).isEqualTo(plus);
        assertThat(innerDigest(incompatible).contains("/")).isEqualTo(slash);
        assertThat(innerDigest(COMPATIBLE)).matches("[A-Za-z0-9]{22}==");
        var registrations = new ArrayList<String>();
        var now = new AtomicReference<>(Instant.parse("2026-12-13T00:00:00Z"));
        var provider = new NeteaseProvider(request -> {
            String cookie = request.headers().get("Cookie").getFirst();
            String id = NeteaseProvider.extractCookieValue(cookie, "deviceId");
            assertThat(cookie).doesNotContain("MUSIC_U=");
            if (request.url().endsWith(REGISTER)) {
                registrations.add(id);
                if (innerDigest(id).matches(".*[+/].*")) return reply(200, 400);
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("MUSIC_A=guest; Path=/", "MUSIC_U=ignored; Path=/")),
                    "{\"code\":200}".getBytes(UTF_8)));
            }
            assertThat(id).isEqualTo(COMPATIBLE);
            assertThat(cookie).contains("MUSIC_A=guest");
            assertThat(request.url()).endsWith("/weapi/toplist");
            return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":200,\"list\":[]}".getBytes(UTF_8)));
        }, now::get);
        try (var crypto = mockStatic(NeteaseCrypto.class, CALLS_REAL_METHODS)) {
            crypto.when(NeteaseCrypto::randomDeviceIdHex).thenReturn(incompatible, COMPATIBLE);
            assertThat(provider.charts(GUEST).block()).isEmpty();
            assertThat(provider.charts(GUEST).block()).isEmpty();
            assertThat(registrations).containsExactly(COMPATIBLE);
            now.updateAndGet(time -> time.plus(Duration.ofHours(6)));
            crypto.when(NeteaseCrypto::randomDeviceIdHex).thenReturn(incompatible, COMPATIBLE);
            assertThat(provider.charts(GUEST).block()).isEmpty();
            assertThat(registrations).containsExactly(COMPATIBLE, COMPATIBLE);
        }
    }

    @Test
    void unusableLocalRandomSourceTerminatesWithoutSendingAnyRegistration() {
        var requests = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            requests.incrementAndGet();
            return reply(200, 400);
        }, Instant::now);
        try (var crypto = mockStatic(NeteaseCrypto.class, CALLS_REAL_METHODS)) {
            var draws = new AtomicInteger();
            crypto.when(NeteaseCrypto::randomDeviceIdHex).thenAnswer(invocation -> {
                assertThat(draws.incrementAndGet()).isLessThanOrEqualTo(64);
                return "%052X".formatted(1);
            });
            assertThatThrownBy(() -> provider.charts(GUEST).block()).isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
            assertThat(requests.get()).isZero();
        }
    }

    @ParameterizedTest
    @CsvSource({"200, 400, PROTOCOL_ERROR", "400, 400, PROTOCOL_ERROR", "403, 403, FORBIDDEN",
        "429, 429, RATE_LIMITED", "200, 460, RATE_LIMITED", "503, 503, UPSTREAM_UNAVAILABLE"})
    void upstreamErrorsDoNotTriggerAnotherRegistration(int status, int code, MusicErrorCode expected) {
        var registrations = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            assertThat(request.url()).endsWith(REGISTER);
            registrations.incrementAndGet();
            return reply(status, code);
        }, Instant::now);
        assertThatThrownBy(() -> provider.charts(GUEST).block()).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(expected));
        assertThat(registrations.get()).isOne();
    }

    @Test
    void emptyRegistrationFailsOnceAndNextReadCanStartFresh() {
        var registrations = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith(REGISTER)) {
                if (registrations.incrementAndGet() == 1) return Mono.empty();
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":200,\"musicA\":\"guest\"}".getBytes(UTF_8)));
            }
            assertThat(request.headers().get("Cookie").getFirst()).contains("MUSIC_A=guest");
            return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":200,\"list\":[]}".getBytes(UTF_8)));
        }, Instant::now);
        assertThatThrownBy(() -> provider.charts(GUEST).block()).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR));
        assertThat(registrations.get()).isOne();
        assertThat(provider.charts(GUEST).block()).isEmpty();
        assertThat(registrations.get()).isEqualTo(2);
    }

    @Test
    void guestLoginRequiredFailsOnceThenConcurrentReadsShareOneNewRegistration() {
        var registrations = new AtomicInteger();
        var reads = new AtomicInteger();
        var late = Sinks.<SafeHttpClient.Response>one();
        var renewal = Sinks.<SafeHttpClient.Response>one();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith(REGISTER)) {
                return registrations.incrementAndGet() == 1 ? Mono.just(REGISTERED) : renewal.asMono();
            }
            return switch (reads.incrementAndGet()) {
                case 2 -> late.asMono();
                case 3 -> reply(200, 301);
                default -> Mono.just(CHARTS);
            };
        }, () -> Instant.EPOCH);

        assertThat(provider.charts(GUEST).block()).isEmpty();
        var oldRead = provider.charts(GUEST).materialize().toFuture();
        assertThatThrownBy(() -> provider.charts(GUEST).block(Duration.ofSeconds(2))).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
        assertThat(reads.get()).isEqualTo(3);
        assertThat(registrations.get()).isOne();

        var next = Mono.zip(provider.charts(GUEST), provider.charts(GUEST)).toFuture();
        assertThat(registrations.get()).isEqualTo(2);
        assertThat(reads.get()).isEqualTo(3);
        assertThat(renewal.tryEmitValue(REGISTERED)).isEqualTo(Sinks.EmitResult.OK);
        assertThat(next).succeedsWithin(Duration.ofSeconds(2));
        assertThat(late.tryEmitValue(response(200, "{\"code\":301}"))).isEqualTo(Sinks.EmitResult.OK);
        assertThat(oldRead.resultNow().getThrowable()).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
        assertThat(provider.charts(GUEST).block()).isEmpty();
        assertThat(registrations.get()).isEqualTo(2);
        assertThat(reads.get()).isEqualTo(6);
    }

    @ParameterizedTest
    @CsvSource({"200, 301, REBIND_REQUIRED, 2", "301, 200, REBIND_REQUIRED, 1", "401, 401, REBIND_REQUIRED, 1",
        "200, 401, REBIND_REQUIRED, 1", "200, 403, FORBIDDEN, 1", "200, 460, RATE_LIMITED, 1",
        "429, 301, RATE_LIMITED, 1", "503, 301, UPSTREAM_UNAVAILABLE, 1"})
    void immediateSubscriberOnlyRenewsAfterBusiness301(int status, int code, MusicErrorCode expected, int count) {
        var registrations = new AtomicInteger();
        var reads = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith(REGISTER)) {
                registrations.incrementAndGet();
                return Mono.just(REGISTERED);
            }
            return reads.incrementAndGet() == 2 ? reply(status, code) : Mono.just(CHARTS);
        }, () -> Instant.EPOCH);

        var query = provider.charts(GUEST);
        var failure = query.then(query.materialize()).delayUntil(signal -> query).block();
        assertThat(failure.getThrowable()).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(expected));
        assertThat(registrations.get()).isEqualTo(count);
        assertThat(reads.get()).isEqualTo(3);
    }

    @Test
    void onlyAPreviouslySuccessfulGuestReadCanInvalidateItsSession() {
        var registrations = new AtomicInteger();
        var searches = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith(REGISTER)) {
                registrations.incrementAndGet();
                return Mono.just(REGISTERED);
            }
            if (request.url().endsWith("/weapi/toplist")) {
                return request.headers().get("Cookie").getFirst().contains("MUSIC_U=")
                    ? reply(200, 301) : Mono.just(CHARTS);
            }
            assertThat(request.url()).endsWith("/eapi/cloudsearch/pc");
            return switch (searches.incrementAndGet()) {
                case 1 -> reply(200, 301);
                case 2 -> Mono.just(response(200, "{\"code\":200,\"result\":{\"songs\":[]}}"));
                default -> Mono.just(response(200, "{\"code\":200,\"body\":{\"code\":\"301\"}}"));
            };
        }, () -> Instant.EPOCH);
        var user = CallerContext.user("tester", "fixture", null, null, null,
            Map.of("cookie", "MUSIC_U=fixture"), Map.of());
        assertThat(provider.charts(GUEST).block()).isEmpty();
        assertThatThrownBy(() -> provider.charts(user).block()).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
        var search = provider.search(GUEST, "歌曲", SearchScope.TRACK, 0, 5);
        assertThatThrownBy(search::block).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
        assertThat(search.block().tracks().items()).isEmpty();
        assertThatThrownBy(search::block).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
        assertThat(registrations.get()).isOne();
        // 新会话首次搜索也被拒绝时，不得沿用上一会话的成功记录反复注册。
        assertThatThrownBy(search::block).isInstanceOfSatisfying(MusicException.class,
            error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
        assertThat(registrations.get()).isEqualTo(2);
        assertThat(provider.charts(GUEST).block()).isEmpty();
        assertThat(registrations.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/weapi/v1/discovery/new/songs", "/weapi/album/new", "/weapi/v1/discovery/simiSong"})
    void guestDiscoveryReadsOnlyRenewAfterSuccessOnTheSameEndpoint(String path) {
        var registrations = new AtomicInteger();
        var reads = new AtomicInteger();
        var provider = new NeteaseProvider(request -> {
            if (request.url().endsWith(REGISTER)) {
                registrations.incrementAndGet();
                return Mono.just(REGISTERED);
            }
            if (request.url().endsWith("/weapi/homepage/block/page")) return reply(200, 200);
            assertThat(request.url()).endsWith(path);
            return reply(200, reads.incrementAndGet() % 2 == 0 ? 200 : 301);
        }, () -> Instant.EPOCH);

        provider.weapi(GUEST, "/weapi/homepage/block/page", Map.of()).block();
        var query = provider.weapi(GUEST, path, Map.of());
        for (int expectedRegistrations : List.of(1, 2)) {
            assertThatThrownBy(query::block).isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.REBIND_REQUIRED));
            assertThat(registrations.get()).isOne();
            assertThat(query.block().path("code").asInt()).isEqualTo(200);
            assertThat(registrations.get()).isEqualTo(expectedRegistrations);
        }
        assertThat(reads.get()).isEqualTo(4);
    }

    @Test
    void invalidPlaylistIdIsStillACallerErrorAndDoesNotRegister() {
        var provider = new NeteaseProvider(request -> {
            throw new AssertionError("Invalid playlist ID must be rejected locally");
        }, Instant::now);
        assertThatThrownBy(() -> provider.getPlaylist(GUEST, "invalid", 0, 20).block())
            .isInstanceOfSatisfying(MusicException.class,
                error -> assertThat(error.errorCode()).isEqualTo(MusicErrorCode.INVALID_ARGUMENT));
    }

    @Test
    void existingPersonalDeviceDoesNotGoThroughGuestSelection() {
        String id = "%052X".formatted(30);
        assertThat(innerDigest(id)).contains("+", "/");
        var user = CallerContext.user("tester", "fixture", null, null, null,
            Map.of("cookie", "MUSIC_U=fixture"), Map.of("deviceId", id));
        var provider = new NeteaseProvider(request -> {
            assertThat(request.url()).endsWith("/weapi/toplist");
            String cookie = request.headers().get("Cookie").getFirst();
            assertThat(NeteaseProvider.extractCookieValue(cookie, "deviceId")).isEqualTo(id);
            assertThat(cookie).contains("MUSIC_U=fixture").doesNotContain("MUSIC_A=");
            return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":200,\"list\":[]}".getBytes(UTF_8)));
        }, Instant::now);
        assertThat(provider.charts(user).block()).isEmpty();
    }

    private static Mono<SafeHttpClient.Response> reply(int http, int code) {
        return Mono.just(response(http, "{\"code\":" + code + "}"));
    }

    private static SafeHttpClient.Response response(int http, String json) {
        return new SafeHttpClient.Response(http, Map.of(), json.getBytes(UTF_8));
    }
}
