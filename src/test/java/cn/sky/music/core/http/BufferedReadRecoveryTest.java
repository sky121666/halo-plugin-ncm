package cn.sky.music.core.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.MusicProvider.SafeHttpClient.Request;
import cn.sky.music.spi.MusicProvider.SafeHttpClient.Response;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.tcp.TcpServer;

class BufferedReadRecoveryTest {
    private final AtomicInteger requests = new AtomicInteger();
    private DisposableServer server;

    @AfterEach
    void stop() {
        if (server != null) server.disposeNow();
    }

    private Mono<Response> query(String scenario) {
        // Raw peer: close before headers, or after deliberately fewer bytes than Content-Length.
        server = TcpServer.create().host("127.0.0.1").port(0).handle((in, out) ->
            in.receive().asString().scan("", String::concat)
                .filter(text -> text.endsWith("\r\n\r\nquery") || text.endsWith("query\r\n0\r\n\r\n")).next()
                .flatMap(request -> {
                    int attempt = requests.incrementAndGet();
                    String reply = switch (scenario) {
                        case "limited" -> "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\n\r\n";
                        case "during" -> "HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\nshort";
                        case "always" -> "";
                        default -> attempt == 1 ? "" : "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok";
                    };
                    return reply.isEmpty() ? Mono.empty() : out.sendString(Mono.just(reply)).then();
                })).bindNow();
        var uri = URI.create("http://127.0.0.1:" + server.port() + "/read");
        var query = Request.post(uri.toString(), Map.of("Content-Length", List.of("5")),
            "query".getBytes(java.nio.charset.StandardCharsets.UTF_8), null);
        return SafeHttpClientImpl.readWithRecovery(HttpClient.create(), query, uri, Operation.LYRIC_CHORUS);
    }

    @Test
    void recoversOnceWhenPeerClosesAfterRequestBeforeHeaders() {
        assertThat(query("once").block(Duration.ofSeconds(5)).bodyUtf8()).isEqualTo("ok");
        assertThat(requests).hasValue(2);
    }

    @Test
    void secondEarlyCloseStopsWithServiceUnavailable() {
        assertInterrupted("always");
        assertThat(requests).hasValue(2);
    }

    @Test
    void neverReplaysAPartialResponse() {
        assertInterrupted("during");
        assertThat(requests).hasValue(1);
    }

    @Test
    void leavesRateLimitingToCaller() {
        assertThat(query("limited").block(Duration.ofSeconds(5)).status()).isEqualTo(429);
        assertThat(requests).hasValue(1);
    }

    private void assertInterrupted(String scenario) {
        assertThatThrownBy(() -> query(scenario).block(Duration.ofSeconds(5)))
            .isInstanceOfSatisfying(MusicException.class, ex ->
                assertThat(ex.errorCode()).isEqualTo(MusicErrorCode.UPSTREAM_UNAVAILABLE));
    }
}
