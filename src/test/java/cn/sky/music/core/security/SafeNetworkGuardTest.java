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

        // 回环 / AWS IMDS / 阿里云元数据 / IPv4 嵌入 IPv6 过渡段永久拒绝
        for (String bad : List.of("127.0.0.1", "169.254.169.254", "100.100.100.200", "::1", "fe80::1",
            "fd00:ec2::254", "::ffff:127.0.0.1", "::ffff:169.254.169.254",
            "::127.0.0.1", "::169.254.169.254",
            "64:ff9b::127.0.0.1", "64:ff9b::169.254.169.254", "64:ff9b:1::10.0.0.1",
            "2002:7f00:0001::1", "2002:a9fe:a9fe::1", "2001:0:4136:e378:8000:63bf:3fff:fdd2")) {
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

    @Test
    void cidrParseAndHostLiteralGuardRejectNonStrictAndObfuscatedIpsWithoutDns() {
        var publicOnly = new ServerTrustPolicy(URI.create("https://music.example.com"), false, List.of(), Set.of());

        // Cidr.parse 绝不解析域名、非严格 IPv4 或非法前缀
        for (String badCidr : List.of(
            "nonexistent.invalid/24",
            "example.com/32",
            "1.2.3.4.5/24",
            "0x7f000001/32",
            "0177.0.0.1/32",
            "127.0.0.1/abc",
            "127.0.0.1/33")) {
            assertThatThrownBy(() -> Cidr.parse(badCidr))
                .as("Cidr.parse must reject %s", badCidr)
                .isInstanceOf(MusicException.class);
        }

        // assertHostLiteralAllowed 拦截十六进制、八进制、单整数、缩略与多段数字字面量
        for (String badUrl : List.of(
            "http://0x7f000001/",
            "http://0x7f.0.0.1/",
            "http://0177.0.0.1/",
            "http://2130706433/",
            "http://127.1/",
            "http://1.2.3.4.5/",
            "http://127.0.0.1/",
            "http://[::1]/",
            "http://localhost/")) {
            assertThatThrownBy(() -> SafeNetworkGuard.assertHostLiteralAllowed(URI.create(badUrl), publicOnly))
                .as("assertHostLiteralAllowed must reject %s", badUrl)
                .isInstanceOf(MusicException.class);
        }

        // 正常公网域名和严格公网 IP 字面量放行
        assertThatCode(() -> SafeNetworkGuard.assertHostLiteralAllowed(
            URI.create("https://music.example.com/api"), publicOnly)).doesNotThrowAnyException();
        assertThatCode(() -> SafeNetworkGuard.assertHostLiteralAllowed(
            URI.create("https://93.184.216.34/api"), publicOnly)).doesNotThrowAnyException();
    }
}
