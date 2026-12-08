package cn.sky.music.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.sky.music.core.security.SafeNetworkGuard.Cidr;
import cn.sky.music.core.security.SafeNetworkGuard.ServerTrustPolicy;
import cn.sky.music.spi.MusicException;
import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SafeNetworkGuardTest {

    @Test
    void blocksLoopbackMetadataAndIpv4MappedIpv6EvenWhenAllowLanEnabled() throws Exception {
        var lanPolicy = new ServerTrustPolicy(
            URI.create("https://nas.local:4533/music"),
            true,
            List.of(Cidr.parse("192.168.1.0/24"), Cidr.parse("10.0.0.0/8")),
            Set.of());

        assertThatCode(() -> SafeNetworkGuard.assertConnectAddressAllowed(
            InetAddress.getByName("192.168.1.50"), lanPolicy)).doesNotThrowAnyException();

        // 允许网段外的私网 IP 仍拒绝
        assertThatThrownBy(() -> SafeNetworkGuard.assertConnectAddressAllowed(
            InetAddress.getByName("192.168.2.50"), lanPolicy)).isInstanceOf(MusicException.class);

        // 回环 / AWS IMDS / 阿里云元数据 / IPv4-mapped IPv6 永久拒绝
        for (String bad : List.of("127.0.0.1", "169.254.169.254", "100.100.100.200", "::1", "fe80::1",
            "fd00:ec2::254", "::ffff:127.0.0.1", "::ffff:169.254.169.254")) {
            assertThatThrownBy(() -> SafeNetworkGuard.assertConnectAddressAllowed(
                InetAddress.getByName(bad), lanPolicy))
                .as("must block %s", bad)
                .isInstanceOf(MusicException.class);
        }

        // 关闭 allowLan 时普通私网 IP（含 IPv4-mapped IPv6）也被拒绝
        var strictPolicy = new ServerTrustPolicy(URI.create("https://music.example.com"), false, List.of(), Set.of());
        assertThatThrownBy(() -> SafeNetworkGuard.assertConnectAddressAllowed(
            InetAddress.getByName("::ffff:192.168.1.50"), strictPolicy)).isInstanceOf(MusicException.class);
    }

    @Test
    void validatesSameOriginRedirectsAndBasePath() {
        var policy = new ServerTrustPolicy(URI.create("https://nas.example.com/sub"), false, List.of(), Set.of());
        URI cur = URI.create("https://nas.example.com/sub/rest/stream");
        assertThat(SafeNetworkGuard.validateSameOriginRedirect(cur, "/sub/rest/stream2?id=1", policy))
            .isEqualTo(URI.create("https://nas.example.com/sub/rest/stream2?id=1"));

        assertThatThrownBy(() -> SafeNetworkGuard.validateSameOriginRedirect(cur, "/other/secret", policy))
            .isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> SafeNetworkGuard.validateSameOriginRedirect(cur, "https://evil.example.com/sub/x", policy))
            .isInstanceOf(MusicException.class);
        assertThatThrownBy(() -> SafeNetworkGuard.validateSameOriginRedirect(cur, "http://nas.example.com/sub/x", policy))
            .isInstanceOf(MusicException.class);
    }

    @Test
    void expandsFnConnectIdsStrictlyToWhitelistedSuffixes() {
        assertThat(SafeNetworkGuard.expandFnConnectCandidates("MyNas-01"))
            .containsExactly(URI.create("https://mynas-01.5ddd.com"), URI.create("https://mynas-01.fnos.net"));
        for (String bad : List.of("", "-bad", "bad-", "a.evil.com", "a/b", "a:80")) {
            assertThatThrownBy(() -> SafeNetworkGuard.expandFnConnectCandidates(bad))
                .isInstanceOf(MusicException.class);
        }
    }
}
