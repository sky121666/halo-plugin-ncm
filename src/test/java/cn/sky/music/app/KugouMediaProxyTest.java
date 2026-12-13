package cn.sky.music.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.sky.music.provider.kugou.KugouCrypto;
import cn.sky.music.provider.kugou.KugouProvider;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.CallerContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class KugouMediaProxyTest {
    private static final String HASH = "ABCDEF0123456789ABCDEF0123456789";
    private static final ResourceRef REF = new ResourceRef("kugou", null, ResourceKind.MEDIA, "cloud:" + HASH + ":71");

    @ParameterizedTest
    @ValueSource(ints = {403, 410, 401, 429, 416, 503})
    void onlyRejectedLinksExpireAndLateResponsesCannotEvictTheirReplacement(int status) {
        var http = new CloudHttp();
        http.status = status;
        var provider = new KugouProvider(http, () -> Instant.EPOCH);
        var ctx = CallerContext.user("owner", "binding", null, null, null,
            Map.of("userid", "101", "token", "fixture"), Map.of("mid", "fixture"));
        var auth = new MusicAccessService.AuthorizedContext(provider, null, ctx, 1, 1, true);
        var caller = mock(RequestGuard.ResolvedCaller.class);
        var guard = mock(RequestGuard.class);
        when(guard.resolveCaller(any())).thenReturn(Mono.just(caller));
        var access = mock(MusicAccessService.class);
        when(access.authorizeMediaRequest("ticket", REF, caller))
            .thenReturn(Mono.just(new MusicAccessService.MediaAuthorization(auth, REF)));
        when(access.authorizeMediaRequest("denied", REF, caller))
            .thenReturn(Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "denied")));
        var settings = mock(MusicSettings.class);
        when(settings.network()).thenReturn(Mono.just(MusicSettings.Network.DEFAULT));
        var proxy = new MediaProxyHandler(access, guard, settings, http);
        try (var crypto = mockStatic(KugouCrypto.class, invocation -> {
            if (invocation.getMethod().getName().equals("playlistAesDecryptBytes")) {
                return """
                    {"status":1,"data":{"total":1,"info":[{"fileid":71,"hash":"%s","name":"test"}]}}
                    """.formatted(HASH);
            }
            return invocation.callRealMethod();
        })) {
            var late = proxy.handle(range(0)).toFuture();
            assertThat(late).isNotDone();
            var response = proxy.handle(range(1)).block();
            boolean rejected = status == 403 || status == 410;
            if (rejected) assertThat(response.statusCode().value()).isEqualTo(status);
            assertThat(http.lookups).isOne();
            assertThat(http.urls).hasSize(2);
            assertThat(proxy.handle(range(2, "denied")).block().statusCode().value()).isEqualTo(403);
            assertThat(http.lookups).isOne();
            assertThat(http.urls).hasSize(2);
            readRange(proxy, 2);
            assertThat(http.lookups).isEqualTo(rejected ? 2 : 1);
            http.pending.tryEmitValue(status);
            late.join();
            readRange(proxy, 3);
            assertThat(http.lookups).isEqualTo(rejected ? 2 : 1);
            String first = "https://fs.kugou.com/1.mp3";
            String next = status == 410 ? "https://fs.kugou.com/2.mp3" : first;
            assertThat(http.urls).containsExactly(first, first, next, next);
        }
    }

    @Test
    void cloudRangeRecordsCloudKindOnceAndFinishesTheStream() {
        var traffic = mock(MediaTrafficService.class);
        var http = new CloudHttp();
        http.pending.tryEmitValue(206);
        var provider = new KugouProvider(http, () -> Instant.EPOCH);
        var ctx = CallerContext.user("owner", "binding", null, null, null,
            Map.of("userid", "101", "token", "fixture"), Map.of("mid", "fixture"));
        var auth = new MusicAccessService.AuthorizedContext(provider, null, ctx, 1, 1, true);
        var caller = mock(RequestGuard.ResolvedCaller.class);
        var guard = mock(RequestGuard.class);
        when(guard.resolveCaller(any())).thenReturn(Mono.just(caller));
        var access = mock(MusicAccessService.class);
        when(access.authorizeMediaRequest("ticket", REF, caller))
            .thenReturn(Mono.just(new MusicAccessService.MediaAuthorization(auth, REF)));
        var settings = mock(MusicSettings.class);
        when(settings.network()).thenReturn(Mono.just(MusicSettings.Network.DEFAULT));
        var proxy = new MediaProxyHandler(access, guard, settings, http, null, traffic);
        try (var crypto = mockStatic(KugouCrypto.class, invocation -> {
            if (invocation.getMethod().getName().equals("playlistAesDecryptBytes")) {
                return """
                    {"status":1,"data":{"total":1,"info":[{"fileid":71,"hash":"%s","name":"test"}]}}
                    """.formatted(HASH);
            }
            return invocation.callRealMethod();
        })) {
            readRange(proxy, 0);
            verify(traffic).record("kugou", "CLOUD", 1);
            verify(traffic).streamFinished();
        }
    }

    private static MockServerRequest range(int offset) {
        return range(offset, "ticket");
    }

    private static void readRange(MediaProxyHandler proxy, int offset) {
        var response = proxy.handle(range(offset)).block();
        assertThat(response.statusCode().value()).isEqualTo(206);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/"));
        response.writeTo(exchange, mock(ServerResponse.Context.class)).block();
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo("x");
    }

    private static MockServerRequest range(int offset, String ticket) {
        return MockServerRequest.builder().pathVariable("ref", ResourceRefCodec.encode(REF))
            .queryParam("ticket", ticket).header("Range", "bytes=" + offset + "-").build();
    }

    private static class CloudHttp implements SafeHttpClient {
        final List<String> urls = new ArrayList<>();
        final Sinks.One<Integer> pending = Sinks.one();
        int lookups;
        int status;

        @Override
        public Mono<Response> execute(Request request) {
            if (request.url().contains("/v1/get_list")) {
                return Mono.just(new Response(200, Map.of(), new byte[]{1}));
            }
            assertThat(request.url()).contains("query_musicclound_url");
            // A reissued link may be textually identical to the one rejected by a late Range.
            lookups++;
            String json = """
                {"status":1,"data":{"url":"https://fs.kugou.com/%d.mp3"}}
                """.formatted(status == 403 ? 1 : lookups);
            return Mono.just(new Response(200, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
        }

        @Override
        public <T> Mono<T> executeStream(Request request, Function<StreamResponse, Mono<T>> handler) {
            urls.add(request.url());
            var code = switch (urls.size()) {
                case 1 -> pending.asMono();
                case 2 -> Mono.just(status);
                default -> Mono.just(206);
            };
            int offset = urls.size() - 1;
            return code.flatMap(value -> handler.apply(value == 206
                ? new StreamResponse(206, Map.of("Content-Type", List.of("audio/mpeg"),
                    "Content-Range", List.of("bytes " + offset + "-" + offset + "/100")), Flux.just(new byte[]{'x'}))
                : new StreamResponse(value, Map.of(), Flux.empty())));
        }
    }
}
