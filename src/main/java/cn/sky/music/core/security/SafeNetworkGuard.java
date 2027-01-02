package cn.sky.music.core.security;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * 私有 NAS / 媒体代理出站网络安全守卫。
 * <ul>
 *   <li>规范化 IPv4、IPv6 与 <b>IPv4-mapped IPv6（{@code ::ffff:0:0/96}）</b>；</li>
 *   <li><b>始终永久拦截</b>回环、链路本地、未指定、多播与云元数据 IP（即使开启 {@code allowLan}）；</li>
 *   <li>{@code allowLan} 仅放行该服务器显式批准的 CIDR / 目标；</li>
 *   <li>逐跳校验同站重定向（协议/主机/端口/基础路径/目标 IP）；</li>
 *   <li>FN Connect 纯 ID 仅允许白名单后缀发现；</li>
 *   <li>LAN 自签名 HTTPS 仅支持 <b>SHA-256 SPKI 双 pin</b>（保留有效期与主机名/SAN 校验，绝不全局禁校）。</li>
 * </ul>
 */
public final class SafeNetworkGuard {

    private static final Pattern FN_ID_PATTERN = Pattern.compile("^[A-Za-z0-9-]{1,63}$");
    private static final List<String> FN_ALLOWED_SUFFIXES = List.of("5ddd.com", "fnos.net");

    private static final List<Cidr> ALWAYS_BLOCKED = List.of(
        Cidr.parse("0.0.0.0/8"),         // unspecified / current network
        Cidr.parse("127.0.0.0/8"),       // IPv4 loopback
        Cidr.parse("169.254.0.0/16"),    // IPv4 link-local & cloud metadata (169.254.169.254)
        Cidr.parse("224.0.0.0/4"),       // multicast
        Cidr.parse("240.0.0.0/4"),       // reserved / broadcast
        Cidr.parse("100.64.0.0/10"),     // CGNAT (includes Alibaba Cloud metadata 100.100.100.200)
        Cidr.parse("::/96"),             // IPv4-compatible IPv6 (deprecated, includes ::/128 and ::1/128)
        Cidr.parse("64:ff9b::/96"),      // NAT64 well-known prefix (RFC 6052)
        Cidr.parse("64:ff9b:1::/48"),    // NAT64 local-use prefix (RFC 8215)
        Cidr.parse("2001::/32"),         // Teredo IPv4-embedded IPv6 tunneling (RFC 4380)
        Cidr.parse("2002::/16"),         // 6to4 IPv4-embedded IPv6 (RFC 3056)
        Cidr.parse("fe80::/10"),         // IPv6 link-local
        Cidr.parse("ff00::/8"),          // IPv6 multicast
        Cidr.parse("fd00:ec2::/32")      // AWS IPv6 IMDS
    );

    private static final List<Cidr> PRIVATE_LAN_RANGES = List.of(
        Cidr.parse("10.0.0.0/8"),
        Cidr.parse("172.16.0.0/12"),
        Cidr.parse("192.168.0.0/16"),
        Cidr.parse("fc00::/7")           // IPv6 ULA
    );

    private SafeNetworkGuard() {
    }

    public record ServerTrustPolicy(
        URI baseUri,
        boolean allowLan,
        List<Cidr> allowedLanCidrs,
        Set<String> spkiSha256Pins
    ) {
        public ServerTrustPolicy {
            allowedLanCidrs = allowedLanCidrs == null ? List.of() : List.copyOf(allowedLanCidrs);
            spkiSha256Pins = spkiSha256Pins == null ? Set.of() : Set.copyOf(spkiSha256Pins);
        }
    }

    /** 校验基础 URI 格式（仅允许 http/https，拒绝内嵌 userinfo）。 */
    public static URI validateBaseUri(String rawUrl) {
        final URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Malformed server URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Only http/https schemes are allowed");
        }
        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Server URL must include a host");
        }
        if (uri.getUserInfo() != null) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Embedded credentials in URL are forbidden");
        }
        return uri;
    }

    /** 将纯 FN ID 展开为白名单中继发现候选 URL（仅用于初始端点发现）。 */
    public static List<URI> expandFnConnectCandidates(String fnId) {
        if (fnId == null || !FN_ID_PATTERN.matcher(fnId).matches()
            || fnId.startsWith("-") || fnId.endsWith("-")) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid FN Connect ID");
        }
        String lower = fnId.toLowerCase(Locale.ROOT);
        return FN_ALLOWED_SUFFIXES.stream()
            .map(suffix -> URI.create("https://" + lower + "." + suffix))
            .toList();
    }

    /** 规范化 IPv4-mapped IPv6（{@code ::ffff:a.b.c.d}）为真实 IPv4 字节。 */
    public static InetAddress normalize(InetAddress address) {
        if (address instanceof Inet6Address) {
            byte[] b = address.getAddress();
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (b[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && b[10] == (byte) 0xFF && b[11] == (byte) 0xFF) {
                try {
                    return InetAddress.getByAddress(Arrays.copyOfRange(b, 12, 16));
                } catch (UnknownHostException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return address;
    }

    /**
     * 严格解析 IPv4 / IPv6 字面量并规范化 IPv4-mapped IPv6；非严格字面量返回 {@code null}，绝不触发 DNS。
     */
    public static InetAddress parseIpLiteralOrNull(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 64) return null;
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        if (s.isEmpty() || s.indexOf('%') >= 0) return null;
        if (isStrictIpv4Literal(s) || isStrictIpv6Literal(s)) {
            try {
                return normalize(InetAddress.getByName(s));
            } catch (UnknownHostException e) {
                return null;
            }
        }
        return null;
    }

    private static boolean isStrictIpv4Literal(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            if (p.length() > 1 && p.charAt(0) == '0') return false;
            int val = 0;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') return false;
                val = val * 10 + (c - '0');
            }
            if (val > 255) return false;
        }
        return true;
    }

    private static boolean isStrictIpv6Literal(String s) {
        if (s.indexOf(':') < 0 || s.contains(":::")) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.';
            if (!ok) return false;
        }
        int doubleColon = s.indexOf("::");
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) return false;
        boolean compressed = doubleColon >= 0;
        String[] halves = compressed ? s.split("::", -1) : new String[] { s };
        int totalGroups = 0;
        for (int hIdx = 0; hIdx < halves.length; hIdx++) {
            String half = halves[hIdx];
            if (half.isEmpty()) continue;
            if (half.startsWith(":") || half.endsWith(":")) return false;
            String[] segs = half.split(":", -1);
            for (int i = 0; i < segs.length; i++) {
                String seg = segs[i];
                if (seg.contains(".")) {
                    // IPv4 tail only valid at the very end of the address
                    if (hIdx != halves.length - 1 || i != segs.length - 1 || !isStrictIpv4Literal(seg)) {
                        return false;
                    }
                    totalGroups += 2;
                } else {
                    if (seg.isEmpty() || seg.length() > 4) return false;
                    totalGroups += 1;
                }
            }
        }
        return compressed ? totalGroups < 8 : totalGroups == 8;
    }

    /** 对实际连接 IP 执行 SSRF 策略校验（调用方应在连接建立时使用校验通过的 IP，同时保留原主机名作 SNI）。 */
    public static void assertConnectAddressAllowed(InetAddress rawAddress, ServerTrustPolicy policy) {
        InetAddress addr = normalize(rawAddress);
        byte[] bytes = addr.getAddress();
        boolean isV4 = bytes.length == 4;
        int v4 = isV4 ? Cidr.packInt(bytes, 0) : 0;
        long v6Hi = isV4 ? 0L : Cidr.packLong(bytes, 0);
        long v6Lo = isV4 ? 0L : Cidr.packLong(bytes, 8);

        for (int i = 0, n = ALWAYS_BLOCKED.size(); i < n; i++) {
            if (ALWAYS_BLOCKED.get(i).matchesPacked(isV4, v4, v6Hi, v6Lo)) {
                throw new MusicException(MusicErrorCode.FORBIDDEN,
                    "Blocked reserved/loopback/metadata IP address");
            }
        }
        boolean isPrivate = false;
        for (int i = 0, n = PRIVATE_LAN_RANGES.size(); i < n; i++) {
            if (PRIVATE_LAN_RANGES.get(i).matchesPacked(isV4, v4, v6Hi, v6Lo)) {
                isPrivate = true;
                break;
            }
        }
        if (isPrivate) {
            if (!policy.allowLan()) {
                throw new MusicException(MusicErrorCode.FORBIDDEN,
                    "Private LAN address rejected (allowLan is disabled)");
            }
            List<Cidr> allowed = policy.allowedLanCidrs();
            boolean permitted = false;
            for (int i = 0, n = allowed.size(); i < n; i++) {
                if (allowed.get(i).matchesPacked(isV4, v4, v6Hi, v6Lo)) {
                    permitted = true;
                    break;
                }
            }
            if (!permitted) {
                throw new MusicException(MusicErrorCode.FORBIDDEN,
                    "Private LAN address outside server's approved CIDR allowlist");
            }
        }
    }

    /** 逐跳校验重定向目标是否仍在同一服务器信任边界（协议、主机、端口、基础路径）。 */
    public static URI validateSameOriginRedirect(URI current, String locationHeader, ServerTrustPolicy policy) {
        if (locationHeader == null || locationHeader.isBlank()) {
            throw new MusicException(MusicErrorCode.PROTOCOL_ERROR, "Empty redirect location");
        }
        URI next = current.resolve(locationHeader.trim()).normalize();
        if (next.getUserInfo() != null) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Credentials in redirect URL are forbidden");
        }
        String rawPath = next.getRawPath() == null ? "/" : next.getRawPath();
        String rawLower = rawPath.toLowerCase(Locale.ROOT);
        if (rawLower.contains("%2e") || rawLower.contains("%2f") || rawLower.contains("%5c") || rawPath.contains("\\")) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Encoded path traversal in redirect blocked");
        }
        URI base = policy.baseUri().normalize();
        if (!eqIgnoreCase(base.getScheme(), next.getScheme())
            || !eqIgnoreCase(base.getHost(), next.getHost())
            || effectivePort(base) != effectivePort(next)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Cross-origin redirect blocked");
        }
        String basePath = normalizeBasePath(base.getPath());
        String nextPath = next.getPath() == null ? "/" : next.getPath();
        if (!basePath.equals("/") && !nextPath.equals(basePath) && !nextPath.startsWith(basePath + "/")) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Redirect escaped server base path");
        }
        return next;
    }

    /** 计算 X.509 证书公钥 SPKI 的 Base64 编码 SHA-256 指纹（支持 {@code sha256/<b64>} 格式）。 */
    public static String spkiSha256Pin(X509Certificate cert) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(cert.getPublicKey().getEncoded());
            return "sha256/" + Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 构造支持 SHA-256 SPKI 双 pin 的 {@link X509ExtendedTrustManager}：
     * <ul>
     *   <li>若配置了 {@code spkiSha256Pins}（主 pin + 下一把预置公钥），仍严格校验叶证书有效期 {@code checkValidity()}，
     *       并要求叶证书 SPKI 指纹命中白名单（由 TLS 层继续执行 SAN/主机名校验）；</li>
     *   <li>若未配置 pin，委托系统默认 CA {@link TrustManager} 严格校验。</li>
     * </ul>
     */
    public static X509ExtendedTrustManager createTrustManager(Set<String> spkiSha256Pins) {
        X509ExtendedTrustManager system = loadSystemTrustManager();
        if (spkiSha256Pins == null || spkiSha256Pins.isEmpty()) {
            return system;
        }
        Set<String> normalized = Set.copyOf(spkiSha256Pins);
        return new X509ExtendedTrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
                system.checkClientTrusted(chain, authType, socket);
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
                system.checkClientTrusted(chain, authType, engine);
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                system.checkClientTrusted(chain, authType);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
                String peerHost = null;
                if (socket instanceof javax.net.ssl.SSLSocket sslSocket && sslSocket.getHandshakeSession() != null) {
                    peerHost = sslSocket.getHandshakeSession().getPeerHost();
                }
                verifyPinnedLeaf(chain, normalized, peerHost);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
                String peerHost = engine == null ? null : engine.getPeerHost();
                verifyPinnedLeaf(chain, normalized, peerHost);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                verifyPinnedLeaf(chain, normalized, null);
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return system.getAcceptedIssuers();
            }
        };
    }

    /** 若 URI 主机为 IPv4/IPv6 字面量（绕过 DNS 解析），立即按信任策略校验；绝不触发同步阻塞 DNS。 */
    public static void assertHostLiteralAllowed(URI uri, ServerTrustPolicy policy) {
        if (uri == null) return;
        String host = uri.getHost();
        if (host == null) {
            if (uri.getRawAuthority() != null && !uri.getRawAuthority().isBlank()) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid or non-standard IP literal host");
            }
            return;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int zone = host.indexOf('%');
        if (zone > 0) host = host.substring(0, zone);
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        while (normalizedHost.endsWith(".")) {
            normalizedHost = normalizedHost.substring(0, normalizedHost.length() - 1);
        }
        if (normalizedHost.equals("localhost") || normalizedHost.endsWith(".localhost")) {
            throw new MusicException(MusicErrorCode.FORBIDDEN,
                "Blocked reserved/loopback/metadata IP address");
        }
        InetAddress strictIp = parseIpLiteralOrNull(host);
        if (strictIp != null) {
            assertConnectAddressAllowed(strictIp, policy);
            return;
        }
        if (isNonStandardIpLiteral(host)) {
            throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid or non-standard IP literal host");
        }
    }

    /**
     * 识别非标准或混淆 IP 字面量（非法 IPv6、非法多段纯数字点串如 {@code 1.2.3.4.5}、
     * 十六进制如 {@code 0x7f000001} / {@code 0x7f.0.0.1}、八进制如 {@code 0177.0.0.1}、
     * 单整数或缩略 IPv4 如 {@code 2130706433} / {@code 127.1}），用于在触发 DNS 前直接拒绝。
     */
    private static boolean isNonStandardIpLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        if (host.indexOf(':') >= 0) return true; // 含冒号但未通过严格 IPv6 校验
        String trimmed = host;
        while (trimmed.endsWith(".")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) return false;
        String[] parts = trimmed.split("\\.", -1);
        boolean allNumericOrHex = true;
        for (String part : parts) {
            if (!isNumericOrHexIpv4Segment(part)) {
                allNumericOrHex = false;
                break;
            }
        }
        return allNumericOrHex;
    }

    private static boolean isNumericOrHexIpv4Segment(String segment) {
        if (segment.isEmpty()) return false;
        if (segment.length() > 2 && segment.charAt(0) == '0' && (segment.charAt(1) == 'x' || segment.charAt(1) == 'X')) {
            for (int i = 2; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                    return false;
                }
            }
            return true;
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    static void verifyPinnedLeaf(X509Certificate[] chain, Set<String> pins, String peerHost) throws CertificateException {
        if (chain == null || chain.length == 0) {
            throw new CertificateException("Empty certificate chain");
        }
        X509Certificate leaf = chain[0];
        leaf.checkValidity();
        String actual = spkiSha256Pin(leaf);
        if (!pins.contains(actual)) {
            throw new CertificateException("Server SPKI pin mismatch: " + actual);
        }
        if (peerHost != null && !peerHost.isBlank()) {
            verifyPeerHostMatchesSan(leaf, peerHost.trim());
        }
    }

    private static void verifyPeerHostMatchesSan(X509Certificate leaf, String rawHost) throws CertificateException {
        String host = (rawHost.startsWith("[") && rawHost.endsWith("]"))
            ? rawHost.substring(1, rawHost.length() - 1)
            : rawHost;
        var sans = leaf.getSubjectAlternativeNames();
        if (sans == null || sans.isEmpty()) {
            throw new CertificateException("Pinned server certificate missing Subject Alternative Name (SAN) for " + host);
        }
        InetAddress peerIp = parseIpLiteralOrNull(host);
        boolean ipPeer = peerIp != null;
        if (!ipPeer && isNonStandardIpLiteral(host)) {
            throw new CertificateException("Invalid peer IP host: " + host);
        }
        String hostLower = host.toLowerCase(Locale.ROOT);
        for (List<?> entry : sans) {
            if (entry == null || entry.size() < 2 || !(entry.get(0) instanceof Integer type)) continue;
            if (!ipPeer && type == 2 && entry.get(1) instanceof String dnsName) {
                if (matchesDnsSan(hostLower, dnsName.toLowerCase(Locale.ROOT))) return;
            } else if (ipPeer && type == 7 && entry.get(1) instanceof String ipStr) {
                InetAddress sanIp = parseIpLiteralOrNull(ipStr);
                if (sanIp != null && Arrays.equals(peerIp.getAddress(), sanIp.getAddress())) {
                    return;
                }
            }
        }
        throw new CertificateException("Pinned server certificate SAN does not match host: " + host);
    }

    private static boolean matchesDnsSan(String host, String pattern) {
        if (host.equals(pattern)) return true;
        if (pattern.startsWith("*.") && pattern.indexOf('*', 1) < 0) {
            String suffix = pattern.substring(1); // ".example.com"
            if (suffix.indexOf('.', 1) < 0) return false; // reject "*.com"
            if (host.endsWith(suffix)) {
                String label = host.substring(0, host.length() - suffix.length());
                return !label.isEmpty() && label.indexOf('.') < 0;
            }
        }
        return false;
    }

    private static X509ExtendedTrustManager loadSystemTrustManager() {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509ExtendedTrustManager ext) {
                    return ext;
                }
            }
            throw new IllegalStateException("No system X509ExtendedTrustManager found");
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize system TrustManager", e);
        }
    }

    private static boolean eqIgnoreCase(String a, String b) {
        return a != null && a.equalsIgnoreCase(b);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() > 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String normalizeBasePath(String path) {
        if (path == null || path.isEmpty() || path.equals("/")) return "/";
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    /** 不可变 CIDR 匹配器（支持 IPv4 与 IPv6；预计算整型位掩码实现零分配 O(1) 匹配）。 */
    public static final class Cidr {
        private final byte[] network;
        private final int prefixBits;
        private final boolean v4;
        private final int v4Mask;
        private final int v4Net;
        private final long v6MaskHi;
        private final long v6MaskLo;
        private final long v6NetHi;
        private final long v6NetLo;

        public Cidr(byte[] network, int prefixBits) {
            this.network = network == null ? new byte[0] : network.clone();
            this.prefixBits = prefixBits;
            this.v4 = this.network.length == 4;
            if (this.v4) {
                this.v4Mask = prefixBits == 0 ? 0 : (0xFFFFFFFF << (32 - prefixBits));
                this.v4Net = packInt(this.network, 0) & this.v4Mask;
                this.v6MaskHi = 0L;
                this.v6MaskLo = 0L;
                this.v6NetHi = 0L;
                this.v6NetLo = 0L;
            } else if (this.network.length == 16) {
                this.v4Mask = 0;
                this.v4Net = 0;
                this.v6MaskHi = prefixBits == 0 ? 0L : (prefixBits >= 64 ? -1L : (-1L << (64 - prefixBits)));
                this.v6MaskLo = prefixBits <= 64 ? 0L : (prefixBits >= 128 ? -1L : (-1L << (128 - prefixBits)));
                this.v6NetHi = packLong(this.network, 0) & this.v6MaskHi;
                this.v6NetLo = packLong(this.network, 8) & this.v6MaskLo;
            } else {
                this.v4Mask = 0;
                this.v4Net = 0;
                this.v6MaskHi = 0L;
                this.v6MaskLo = 0L;
                this.v6NetHi = 0L;
                this.v6NetLo = 0L;
            }
        }

        public byte[] network() {
            return network.clone();
        }

        public int prefixBits() {
            return prefixBits;
        }

        static int packInt(byte[] b, int off) {
            return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
        }

        static long packLong(byte[] b, int off) {
            return (((long) b[off] & 0xFF) << 56)
                | (((long) b[off + 1] & 0xFF) << 48)
                | (((long) b[off + 2] & 0xFF) << 40)
                | (((long) b[off + 3] & 0xFF) << 32)
                | (((long) b[off + 4] & 0xFF) << 24)
                | (((long) b[off + 5] & 0xFF) << 16)
                | (((long) b[off + 6] & 0xFF) << 8)
                | ((long) b[off + 7] & 0xFF);
        }

        boolean matchesPacked(boolean targetIsV4, int targetV4, long targetV6Hi, long targetV6Lo) {
            if (v4) {
                return targetIsV4 && ((targetV4 & v4Mask) == v4Net);
            }
            return !targetIsV4 && network.length == 16
                && ((targetV6Hi & v6MaskHi) == v6NetHi)
                && ((targetV6Lo & v6MaskLo) == v6NetLo);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Cidr other && prefixBits == other.prefixBits && Arrays.equals(network, other.network);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(network) + prefixBits;
        }

        @Override
        public String toString() {
            try {
                return InetAddress.getByAddress(network).getHostAddress() + "/" + prefixBits;
            } catch (UnknownHostException e) {
                return Arrays.toString(network) + "/" + prefixBits;
            }
        }

        public static Cidr parse(String text) {
            if (text == null) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid CIDR: null");
            }
            String trimmed = text.trim();
            int slash = trimmed.indexOf('/');
            String host = slash >= 0 ? trimmed.substring(0, slash) : trimmed;
            InetAddress parsed = parseIpLiteralOrNull(host);
            if (parsed == null) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid CIDR IP: " + text);
            }
            byte[] bytes = parsed.getAddress();
            int maxBits = bytes.length * 8;
            final int prefix;
            if (slash >= 0) {
                try {
                    prefix = Integer.parseInt(trimmed.substring(slash + 1));
                } catch (NumberFormatException e) {
                    throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid CIDR prefix: " + text, e);
                }
            } else {
                prefix = maxBits;
            }
            if (prefix < 0 || prefix > maxBits) {
                throw new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Invalid CIDR prefix: " + text);
            }
            return new Cidr(bytes, prefix);
        }

        public boolean matches(InetAddress raw) {
            InetAddress addr = normalize(raw);
            byte[] target = addr.getAddress();
            if (target.length == 4) {
                return matchesPacked(true, packInt(target, 0), 0L, 0L);
            }
            if (target.length == 16) {
                return matchesPacked(false, 0, packLong(target, 0), packLong(target, 8));
            }
            return false;
        }
    }
}
