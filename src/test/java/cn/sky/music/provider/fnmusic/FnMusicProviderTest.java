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
import java.util.ArrayList;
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

    @Test
    void supportsJsonUserTokenNestedUserProfileMsgEnvelopeAndMusicBaseSuffix() {
        List<String> urls = new ArrayList<>();
        SafeHttpClient stub = req -> {
            urls.add(req.url());
            if (req.url().endsWith("/music/api/v1/user/password-login")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"msg\":\"ok\",\"data\":{\"userToken\":\"json-tok-1\"}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().endsWith("/music/api/v1/user/me")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":0,\"data\":{\"user\":{\"id\":\"uid-42\",\"name\":\"fn-alice\"}}}"
                        .getBytes(StandardCharsets.UTF_8)));
            }
            if (req.url().contains("/track/metadata")) {
                return Mono.just(new SafeHttpClient.Response(200, Map.of(),
                    "{\"code\":5001,\"msg\":\"无效凭据\"}".getBytes(StandardCharsets.UTF_8)));
            }
            return Mono.error(new AssertionError("Unexpected URL: " + req.url()));
        };

        var fn = new FnMusicProvider(stub, () -> Instant.parse("2026-12-09T07:00:00Z"));
        String srvId = UUID.randomUUID().toString();
        var confirmed = fn.confirmAuth("password", srvId, "http://10.255.255.246:5666/music/",
            Map.of("username", "alice", "password", "pw"), Map.of(), Map.of()).block();
        assertThat(confirmed).isNotNull();
        assertThat(confirmed.accountId()).isEqualTo("uid-42");
        assertThat(confirmed.profile().nickname()).isEqualTo("fn-alice");
        assertThat(confirmed.credentialFields().get("musicToken")).isEqualTo("json-tok-1");
        assertThat(urls).containsExactly(
            "http://10.255.255.246:5666/music/api/v1/user/password-login",
            "http://10.255.255.246:5666/music/api/v1/user/me");

        CallerContext ctx = CallerContext.user("alice#t1", "b1", srvId, "http://10.255.255.246:5666/music/", null,
            confirmed.credentialFields(), confirmed.deviceFields());
        assertThatThrownBy(() -> fn.getTracks(ctx, List.of("t1")).block())
            .isInstanceOf(MusicException.class)
            .hasMessageContaining("无效凭据");
    }
}
