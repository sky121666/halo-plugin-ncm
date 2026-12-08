package cn.sky.music.app;

import cn.sky.music.core.security.SafeNetworkGuard;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.ReactiveSettingFetcher;

/**
 * 读取 {@code plugin-ncm-v1-settings}（FormKit 声明式设置）并提供可信客户端 IP 解析。
 */
@Component
public class MusicSettings {

    public record Frontstage(boolean pageEnabled, String pageTitle, String publicSearchAudience) {
        public static final Frontstage DEFAULT = new Frontstage(true, "音乐", "ALL");
    }

    public record Player(boolean enabled, boolean showMiniVinyl, String position,
                         boolean autoPlayOnEnter, boolean resumeAcrossPages) {
        public static final Player DEFAULT = new Player(false, true, "bottom-right", false, true);
    }

    public record Network(
        String outboundProxy,
        boolean trustProxyHeaders,
        List<SafeNetworkGuard.Cidr> trustedProxies,
        int proxyHops,
        int rateLimitPublicPerMinute,
        int rateLimitUserPerMinute,
        int searchPerMinute,
        int publicCacheSeconds,
        int siteContentCacheSeconds,
        int proxyMaxConcurrentSite,
        int proxyMaxConcurrentPerIp
    ) {
        public static final Network DEFAULT = new Network("", false, List.of(), 1, 120, 120, 30, 300, 600, 16, 2);
    }

    public record Ai(boolean enabled, int dailyCallLimit) {
        public static final Ai DEFAULT = new Ai(false, 100);
    }

    private final ReactiveSettingFetcher fetcher;

    public MusicSettings(ReactiveSettingFetcher fetcher) {
        this.fetcher = fetcher;
    }

    public Mono<Frontstage> frontstage() {
        return fetcher.getSettingValue("frontstage")
            .map(n -> new Frontstage(
                n.path("pageEnabled").asBoolean(true),
                n.path("pageTitle").asString("音乐"),
                n.path("publicSearchAudience").asString("ALL")))
            .defaultIfEmpty(Frontstage.DEFAULT)
            .onErrorReturn(Frontstage.DEFAULT);
    }

    public Mono<Player> player() {
        return fetcher.getSettingValue("player")
            .map(n -> new Player(
                n.path("enabled").asBoolean(false),
                n.path("showMiniVinyl").asBoolean(true),
                n.path("position").asString("bottom-right"),
                n.path("autoPlayOnEnter").asBoolean(false),
                n.path("resumeAcrossPages").asBoolean(true)))
            .defaultIfEmpty(Player.DEFAULT)
            .onErrorReturn(Player.DEFAULT);
    }

    public Mono<Network> network() {
        return fetcher.getSettingValue("network")
            .map(n -> new Network(
                n.path("outboundProxy").asString(""),
                n.path("trustProxyHeaders").asBoolean(false),
                parseCidrs(n.path("trustedProxies").asString("")),
                clamp(n.path("proxyHops").asInt(1), 1, 10),
                clamp(n.path("rateLimitPublicPerMinute").asInt(120), 1, 6000),
                clamp(n.path("rateLimitUserPerMinute").asInt(120), 1, 6000),
                clamp(n.path("searchPerMinute").asInt(30), 1, 1200),
                clamp(n.path("publicCacheSeconds").asInt(300), 0, 3600),
                clamp(n.path("siteContentCacheSeconds").asInt(600), 0, 7200),
                clamp(n.path("proxyMaxConcurrentSite").asInt(16), 1, 256),
                clamp(n.path("proxyMaxConcurrentPerIp").asInt(2), 1, 16)))
            .defaultIfEmpty(Network.DEFAULT)
            .onErrorReturn(Network.DEFAULT);
    }

    public Mono<Ai> ai() {
        return fetcher.getSettingValue("ai")
            .map(n -> new Ai(
                n.path("enabled").asBoolean(false),
                clamp(n.path("dailyCallLimit").asInt(100), 0, 10000)))
            .defaultIfEmpty(Ai.DEFAULT)
            .onErrorReturn(Ai.DEFAULT);
    }

    public static String resolveClientIp(ServerRequest req, Network net) {
        InetSocketAddress remote = req.remoteAddress().orElse(null);
        String peerIp = remote != null && remote.getAddress() != null
            ? remote.getAddress().getHostAddress() : "unknown";
        if (!net.trustProxyHeaders() || remote == null || remote.getAddress() == null) {
            return peerIp;
        }
        if (!net.trustedProxies().isEmpty()) {
            InetAddress peerAddr = remote.getAddress();
            boolean trusted = net.trustedProxies().stream().anyMatch(c -> c.matches(peerAddr));
            if (!trusted) return peerIp;
        }
        String xff = req.headers().firstHeader("X-Forwarded-For");
        if (xff == null || xff.isBlank()) return peerIp;
        String[] parts = Arrays.stream(xff.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
        if (parts.length == 0) return peerIp;
        int idx = Math.max(0, parts.length - net.proxyHops());
        return parts[idx];
    }

    private static List<SafeNetworkGuard.Cidr> parseCidrs(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .map(s -> {
                try {
                    return SafeNetworkGuard.Cidr.parse(s);
                } catch (RuntimeException e) {
                    return null;
                }
            })
            .filter(java.util.Objects::nonNull)
            .toList();
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
