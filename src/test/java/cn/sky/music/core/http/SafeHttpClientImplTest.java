package cn.sky.music.core.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.security.SafeNetworkGuard.Cidr;
import cn.sky.music.core.security.SafeNetworkGuard.ServerTrustPolicy;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider.SafeHttpClient.Request;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class SafeHttpClientImplTest {

    private SafeHttpClientImpl client;

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.shutdown();
        }
    }

    @Test
    void doesNotRejectPublicHostnameWithReactorNettyDefaultLocalhostPlaceholder() {
        client = new SafeHttpClientImpl(id -> Mono.empty());

        // Under the prior doOnConnect(cfg.remoteAddress()) bug, Reactor Netty's default
        // resolved 127.0.0.1:80 placeholder caused every request to fail immediately with
        // MusicException(FORBIDDEN, "Blocked reserved/loopback/metadata IP address") before DNS.
        Throwable thrown = null;
        try {
            client.execute(Request.get("https://nonexistent.example.invalid:1/health", Map.of(), null))
                .block(Duration.ofSeconds(2));
        } catch (Throwable ex) {
            thrown = ex;
        }
        assertThat(thrown).isNotNull();
        assertThat(findMusicException(thrown))
            .satisfies(me -> {
                if (me != null) {
                    assertThat(me.errorCode()).isNotEqualTo(MusicErrorCode.FORBIDDEN);
                }
            });
    }

    @Test
    void blocksLoopbackMetadataAndPrivateAddressesOnPublicClient() {
        client = new SafeHttpClientImpl(id -> Mono.empty());

        for (String blockedUrl : List.of(
            "http://127.0.0.1:1/x",
            "http://[::1]:1/x",
            "http://[::ffff:127.0.0.1]:1/x",
            "http://localhost:1/x",
            "http://sub.localhost.:1/x",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.100.100.200/latest/meta-data/",
            "http://192.168.1.10:4533/rest/ping"
        )) {
            assertThatThrownBy(() -> client.execute(Request.get(blockedUrl, Map.of(), null))
                .block(Duration.ofSeconds(3)))
                .as("URL should be blocked by SSRF guard: %s", blockedUrl)
                .satisfies(ex -> {
                    MusicException me = findMusicException(ex);
                    assertThat(me).isNotNull();
                    assertThat(me.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN);
                });
        }
    }

    @Test
    void blocksPrivateLanServerWhenAllowLanDisabled() {
        var policy = new ServerTrustPolicy(
            URI.create("http://192.168.1.10:4533"),
            false,
            List.of(),
            Set.of());
        client = new SafeHttpClientImpl(id -> "srv-1".equals(id) ? Mono.just(policy) : Mono.empty());

        assertThatThrownBy(() -> client.execute(Request.get("http://192.168.1.10:4533/rest/ping", Map.of(), "srv-1"))
            .block(Duration.ofSeconds(3)))
            .satisfies(ex -> {
                MusicException me = findMusicException(ex);
                assertThat(me).isNotNull();
                assertThat(me.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN);
            });
    }

    @Test
    void connectGuardValidatesActualResolvedSocketAddressAndRejectsUnresolved() throws Exception {
        var publicOnly = new ServerTrustPolicy(URI.create("https://public.invalid"), false, List.of(), Set.of());
        for (InetSocketAddress blocked : List.of(
            new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 443),
            new InetSocketAddress(InetAddress.getByName("::1"), 443),
            new InetSocketAddress(InetAddress.getByName("::ffff:127.0.0.1"), 443),
            new InetSocketAddress(InetAddress.getByName("169.254.169.254"), 80),
            new InetSocketAddress(InetAddress.getByName("100.100.100.200"), 80),
            new InetSocketAddress(InetAddress.getByName("192.168.1.50"), 4533),
            InetSocketAddress.createUnresolved("music.163.com", 443)
        )) {
            EmbeddedChannel ch = new EmbeddedChannel(SafeHttpClientImpl.createConnectGuard(publicOnly));
            try {
                ChannelFuture fut = ch.connect(blocked);
                assertThat(fut.isSuccess()).as("should reject %s", blocked).isFalse();
                MusicException me = findMusicException(fut.cause());
                assertThat(me).isNotNull();
                assertThat(me.errorCode()).isEqualTo(MusicErrorCode.FORBIDDEN);
            } finally {
                ch.finishAndReleaseAll();
            }
        }

        // Public IP and allowlisted LAN IP pass the guard cleanly
        EmbeddedChannel pubCh = new EmbeddedChannel(SafeHttpClientImpl.createConnectGuard(publicOnly));
        try {
            ChannelFuture fut = pubCh.connect(new InetSocketAddress(InetAddress.getByName("93.184.216.34"), 443));
            assertThat(fut.isSuccess()).isTrue();
        } finally {
            pubCh.finishAndReleaseAll();
        }

        var lanPolicy = new ServerTrustPolicy(
            URI.create("http://192.168.1.50:4533"),
            true,
            List.of(Cidr.parse("192.168.1.0/24")),
            Set.of());
        EmbeddedChannel lanCh = new EmbeddedChannel(SafeHttpClientImpl.createConnectGuard(lanPolicy));
        try {
            ChannelFuture fut = lanCh.connect(new InetSocketAddress(InetAddress.getByName("192.168.1.50"), 4533));
            assertThat(fut.isSuccess()).isTrue();
        } finally {
            lanCh.finishAndReleaseAll();
        }
    }

    private static MusicException findMusicException(Throwable ex) {
        Throwable cur = ex;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof MusicException me) {
                return me;
            }
            cur = cur.getCause();
        }
        return null;
    }
}
