package cn.sky.music.provider.qq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class QqLoginDiagnosticCodeTest {

    @Test
    void preservesTheExchangeCodeWhenQqMusicRejectsCredentialConfirmation() {
        var fallbackReads = new AtomicInteger();
        SafeHttpClient upstream = request -> {
            byte[] payload = request.body();
            String body = payload == null ? "" : new String(payload, StandardCharsets.UTF_8);
            if (body.contains("music.login.LoginServer")) return response("{\"req\":{\"code\":20279}}");
            fallbackReads.incrementAndGet();
            return response("{\"code\":1000}");
        };
        var provider = new QqProvider(upstream, Instant::now, null);

        assertThatThrownBy(() -> provider.confirmAuth("qqmusic", null, null, Map.of(),
            Map.of("qrKey", "fixture-qr", "mqttUin", "123456", "mqttToken", "fixture-token"), Map.of()).block())
            .isInstanceOfSatisfying(MusicException.class, error -> {
                assertThat(error.errorCode()).isEqualTo(MusicErrorCode.PROTOCOL_ERROR);
                assertThat(error.upstreamCode()).isEqualTo(20279);
                assertThat(error.getMessage()).doesNotContain("fixture-qr", "fixture-token", "123456");
            });
        assertThat(fallbackReads).hasPositiveValue();
    }

    private static Mono<SafeHttpClient.Response> response(String body) {
        return Mono.just(new SafeHttpClient.Response(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }
}
