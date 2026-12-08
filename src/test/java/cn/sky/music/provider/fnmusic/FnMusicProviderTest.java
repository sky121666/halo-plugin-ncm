package cn.sky.music.provider.fnmusic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class FnMusicProviderTest {

    @Test
    void enforcesAccountOnlySha256LoginAndProxiedMedia() {
        AtomicReference<SafeHttpClient.Request> lastReq = new AtomicReference<>();
        SafeHttpClient stub = req -> {
            lastReq.set(req);
            if (req.url().endsWith("/user/password-login")) {
                return Mono.just(new SafeHttpClient.Response(200,
                    Map.of("Set-Cookie", List.of("music-token=tok-xyz; HttpOnly; Path=/")),
                    "{\"code\":0,\"data\":{}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/user/me")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"guid\":\"u-99\",\"nickname\":\"Sky\"}}".getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/track/metadata")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"guid\":\"g-1\",\"format\":\"flac\",\"bitrate\":1024000}}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                "{\"code\":0,\"data\":{\"list\":[{\"content\":\"[00:01.00]hello\"}]}}".getBytes(StandardCharsets.UTF_8)));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-08T00:00:00Z"));
        assertThat(fn.capability(MusicProvider.ExploreCapability.class)).isEmpty();
        assertThat(fn.requiresAccountForSearch()).isTrue();
        assertThat(fn.descriptor().allowedRelaySuffixes()).containsExactly("5ddd.com", "fnos.net");

        // 游客不可访问
        assertThatThrownBy(() -> fn.resolvePlay(CallerContext.guest(Map.of()), "g-1", "original").block())
            .isInstanceOf(MusicException.class)
            .extracting(e -> ((MusicException) e).errorCode())
            .isEqualTo(MusicErrorCode.AUTH_REQUIRED);

        String srvId = UUID.randomUUID().toString();
        String fixedDev = "0123456789abcdef0123456789abcdef";
        var confirmed = fn.confirmAuth("password", srvId, "https://nas.local:5666",
            Map.of("username", "sky", "password", "secret"), Map.of("deviceId", fixedDev), Map.of()).block();
        assertThat(confirmed.accountId()).isEqualTo("u-99");
        assertThat(confirmed.credentialFields().get("musicToken")).isEqualTo("tok-xyz");
        assertThat(FnMusicProvider.sha256Hex("secret")).hasSize(64);

        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "https://nas.local:5666", null,
            confirmed.credentialFields(), confirmed.deviceFields());
        var play = fn.resolvePlay(ctx, "g-1", "original").block();
        assertThat(play.delivery()).isInstanceOf(SameOriginMediaRef.class);

        var lrc = fn.getLyrics(ctx, "g-1").block();
        assertThat(lrc.unverifiedFormat()).isTrue();
        assertThat(lrc.tracks()).hasSize(1);
    }
}
