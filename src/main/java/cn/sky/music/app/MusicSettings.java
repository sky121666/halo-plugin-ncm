package cn.sky.music.app;

import cn.sky.music.core.http.SafeHttpClientImpl;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.SafeNetworkGuard;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 读取 {@code plugin-ncm-v1-settings}（Halo 官方 FormKit 声明式设置），
 * 从 Halo {@link Secret} 解析代理认证凭据，并提供 fail-closed 的可信客户端 IP 解析。
 */
@Component
public class MusicSettings {

    public static final String DEFAULT_PAGE_TITLE = "网抑云";
    public static final String DEFAULT_PAGE_ICON = "/plugins/plugin-ncm/assets/static/brand-mark.png";
    public static final String DEFAULT_HOME_TAB = "auto";
    private static final String SYSTEM_SETTING_CONFIGMAP = "system";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    public record Frontstage(
        boolean pageEnabled,
        String pageTitle,
        String pageSubtitle,
        String pageIcon,
        String defaultHomeTab,
        boolean showMyPlaylistsTab,
        boolean showLocalTab,
        String publicSearchAudience
    ) {
        public static final Frontstage DEFAULT = new Frontstage(
            true, DEFAULT_PAGE_TITLE, "", DEFAULT_PAGE_ICON, DEFAULT_HOME_TAB, true, true, "ALL");

        public Frontstage {
            pageTitle = (pageTitle == null || pageTitle.trim().isEmpty()) ? DEFAULT_PAGE_TITLE : pageTitle.trim();
            pageSubtitle = normalizeSubtitle(pageSubtitle);
            pageIcon = normalizePageIcon(pageIcon);
            defaultHomeTab = normalizeDefaultHomeTab(defaultHomeTab);
            publicSearchAudience = normalizeSearchAudience(publicSearchAudience);
        }

        public Frontstage(boolean pageEnabled, String pageTitle, String publicSearchAudience) {
            this(pageEnabled, pageTitle, "", DEFAULT_PAGE_ICON, DEFAULT_HOME_TAB, true, true, publicSearchAudience);
        }
    }

    public record Player(
        boolean enabled,
        boolean showMiniVinyl,
        String position,
        String compactPosition,
        boolean autoPlayOnEnter,
        boolean resumeAcrossPages
    ) {
        public static final Player DEFAULT = new Player(false, true, "bottom-right", "bottom-right", false, true);

        public Player(
            boolean enabled,
            boolean showMiniVinyl,
            String position,
            boolean autoPlayOnEnter,
            boolean resumeAcrossPages
        ) {
            this(enabled, showMiniVinyl, position, position, autoPlayOnEnter, resumeAcrossPages);
        }
    }

    public record Network(
        String outboundProxy,
        String outboundProxySecret,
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
        public static final Network DEFAULT = new Network(
            "", "", false, List.of(), 1, 120, 120, 30, 300, 600, 16, 2);

        public Network(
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
            this(outboundProxy, "", trustProxyHeaders, trustedProxies, proxyHops,
                rateLimitPublicPerMinute, rateLimitUserPerMinute, searchPerMinute,
                publicCacheSeconds, siteContentCacheSeconds, proxyMaxConcurrentSite, proxyMaxConcurrentPerIp);
        }
    }

    public record Ai(
        boolean enabled,
        String modelName,
        AudiencePolicy.Mode audience,
        Set<String> allowedRoles,
        int dailyCallLimit
    ) {
        public static final Ai DEFAULT = new Ai(false, "", AudiencePolicy.Mode.ADMIN_ONLY, Set.of(), 100);

        public Ai {
            modelName = modelName == null ? "" : modelName.trim();
            if (audience == null) {
                audience = AudiencePolicy.Mode.ADMIN_ONLY;
            } else if (audience == AudiencePolicy.Mode.ALL) {
                audience = AudiencePolicy.Mode.AUTHENTICATED;
            }
            allowedRoles = allowedRoles == null ? Set.of() : Set.copyOf(allowedRoles);
        }

        public Ai(boolean enabled, int dailyCallLimit) {
            this(enabled, "", AudiencePolicy.Mode.ADMIN_ONLY, Set.of(), dailyCallLimit);
        }

        public AudiencePolicy.AudienceRule toAudienceRule() {
            return new AudiencePolicy.AudienceRule(audience, allowedRoles);
        }
    }

    public record LibrarySync(
        boolean enabled,
        AudiencePolicy.Mode audience,
        Set<String> allowedRoles,
        int maxPlaylistsPerUser,
        int maxTracksPerPlaylist,
        int maxLibraryKiBPerUser
    ) {
        public static final LibrarySync DEFAULT = new LibrarySync(
            true, AudiencePolicy.Mode.ADMIN_ONLY, Set.of(), 50, 500, 1024);

        public LibrarySync {
            if (audience == null) {
                audience = AudiencePolicy.Mode.ADMIN_ONLY;
            } else if (audience == AudiencePolicy.Mode.ALL) {
                audience = AudiencePolicy.Mode.AUTHENTICATED;
            }
            allowedRoles = allowedRoles == null ? Set.of() : Set.copyOf(allowedRoles);
            maxPlaylistsPerUser = clamp(maxPlaylistsPerUser, 1, 200);
            maxTracksPerPlaylist = clamp(maxTracksPerPlaylist, 50, 1000);
            maxLibraryKiBPerUser = clamp(maxLibraryKiBPerUser, 128, 4096);
        }

        public long maxBytes() {
            return (long) maxLibraryKiBPerUser * 1024L;
        }

        public AudiencePolicy.AudienceRule toAudienceRule() {
            return new AudiencePolicy.AudienceRule(audience, allowedRoles);
        }
    }

    public record Notifications(
        boolean expiryNotificationsEnabled,
        int backgroundProbeIntervalHours
    ) {
        public static final Notifications DEFAULT = new Notifications(true, 0);

        public Notifications {
            backgroundProbeIntervalHours = backgroundProbeIntervalHours <= 0
                ? 0
                : clamp(backgroundProbeIntervalHours, 12, 72);
        }
    }

    private final ReactiveSettingFetcher fetcher;
    private final ReactiveExtensionClient extensionClient;

    @Autowired
    public MusicSettings(
        ReactiveSettingFetcher fetcher,
        ObjectProvider<ReactiveExtensionClient> extensionClientProvider
    ) {
        this(fetcher, extensionClientProvider == null ? null : extensionClientProvider.getIfAvailable());
    }

    public MusicSettings(ReactiveSettingFetcher fetcher) {
        this(fetcher, (ReactiveExtensionClient) null);
    }

    public MusicSettings(ReactiveSettingFetcher fetcher, ReactiveExtensionClient extensionClient) {
        this.fetcher = fetcher;
        this.extensionClient = extensionClient;
    }

    public Mono<Frontstage> frontstage() {
        if (fetcher == null) return Mono.just(Frontstage.DEFAULT);
        return fetcher.getSettingValue("frontstage")
            .map(n -> {
                String title = n.path("pageTitle").asString(DEFAULT_PAGE_TITLE).trim();
                return new Frontstage(
                    n.path("pageEnabled").asBoolean(true),
                    title.isEmpty() ? DEFAULT_PAGE_TITLE : title,
                    n.path("pageSubtitle").asString(""),
                    n.path("pageIcon").asString(DEFAULT_PAGE_ICON),
                    n.path("defaultHomeTab").asString(DEFAULT_HOME_TAB),
                    n.path("showMyPlaylistsTab").asBoolean(true),
                    n.path("showLocalTab").asBoolean(true),
                    normalizeSearchAudience(n.path("publicSearchAudience").asString("ALL")));
            })
            .defaultIfEmpty(Frontstage.DEFAULT)
            .onErrorReturn(Frontstage.DEFAULT);
    }

    /**
     * 安全读取 Halo 2.28.1+ 站点 {@code basic} 设置中的 {@code darkLogo} 作为暗色图标回退。
     * 直接解析 {@code system} ConfigMap 的 JSON 字符串，兼容 {@code plugin:2.28.0} 编译 BOM。
     */
    public Mono<String> siteDarkLogo() {
        if (extensionClient == null) return Mono.just("");
        return extensionClient.fetch(ConfigMap.class, SYSTEM_SETTING_CONFIGMAP)
            .map(cm -> {
                Map<String, String> data = cm.getData();
                if (data == null) return "";
                String basicJson = data.get("basic");
                if (basicJson == null || basicJson.isBlank()) return "";
                try {
                    JsonNode basic = JSON_MAPPER.readTree(basicJson);
                    return normalizeOptionalIconUrl(basic.path("darkLogo").asString(""));
                } catch (RuntimeException ignored) {
                    return "";
                }
            })
            .defaultIfEmpty("")
            .onErrorReturn("");
    }

    public Mono<Player> player() {
        if (fetcher == null) return Mono.just(Player.DEFAULT);
        return fetcher.getSettingValue("player")
            .map(n -> {
                String wide = normalizePosition(n.path("position").asString("bottom-right"));
                String compact = normalizePosition(n.path("compactPosition").asString(wide));
                return new Player(
                    n.path("enabled").asBoolean(false),
                    n.path("showMiniVinyl").asBoolean(true),
                    wide,
                    compact,
                    n.path("autoPlayOnEnter").asBoolean(false),
                    n.path("resumeAcrossPages").asBoolean(true));
            })
            .defaultIfEmpty(Player.DEFAULT)
            .onErrorReturn(Player.DEFAULT);
    }

    public Mono<Network> network() {
        if (fetcher == null) return Mono.just(Network.DEFAULT);
        Mono<JsonNode> proxyMono = fetcher.getSettingValue("proxy")
            .onErrorResume(e -> Mono.empty());
        Mono<JsonNode> limitsMono = fetcher.getSettingValue("limits")
            .onErrorResume(e -> Mono.empty());
        Mono<JsonNode> legacyMono = fetcher.getSettingValue("network")
            .onErrorResume(e -> Mono.empty());
        return Mono.zip(
            proxyMono.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()),
            limitsMono.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()),
            legacyMono.map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
        ).map(t -> {
            JsonNode p = t.getT1().orElse(null);
            JsonNode l = t.getT2().orElse(null);
            JsonNode leg = t.getT3().orElse(null);
            if (p == null && l == null && leg == null) return Network.DEFAULT;
            JsonNode pSrc = p != null ? p : leg;
            JsonNode lSrc = l != null ? l : leg;
            return new Network(
                readText(pSrc, leg, "outboundProxy", "").trim(),
                readText(pSrc, leg, "outboundProxySecret", "").trim(),
                readBool(pSrc, leg, "trustProxyHeaders", false),
                parseCidrs(firstField(pSrc, leg, "trustedProxies")),
                clamp(readInt(pSrc, leg, "proxyHops", 1), 1, 10),
                clamp(readInt(lSrc, leg, "rateLimitPublicPerMinute", 120), 1, 6000),
                clamp(readInt(lSrc, leg, "rateLimitUserPerMinute", 120), 1, 6000),
                clamp(readInt(lSrc, leg, "searchPerMinute", 30), 1, 1200),
                clamp(readInt(lSrc, leg, "publicCacheSeconds", 300), 0, 3600),
                clamp(readInt(lSrc, leg, "siteContentCacheSeconds", 600), 0, 7200),
                clamp(readInt(lSrc, leg, "proxyMaxConcurrentSite", 16), 1, 256),
                clamp(readInt(lSrc, leg, "proxyMaxConcurrentPerIp", 2), 1, 16));
        }).onErrorReturn(Network.DEFAULT);
    }

    private static JsonNode firstField(JsonNode primary, JsonNode fallback, String key) {
        if (primary != null && primary.has(key) && !primary.get(key).isNull()) return primary.get(key);
        if (fallback != null && fallback.has(key) && !fallback.get(key).isNull()) return fallback.get(key);
        return null;
    }

    private static String readText(JsonNode primary, JsonNode fallback, String key, String def) {
        JsonNode n = firstField(primary, fallback, key);
        return n == null ? def : n.asString(def);
    }

    private static boolean readBool(JsonNode primary, JsonNode fallback, String key, boolean def) {
        JsonNode n = firstField(primary, fallback, key);
        return n == null ? def : n.asBoolean(def);
    }

    private static int readInt(JsonNode primary, JsonNode fallback, String key, int def) {
        JsonNode n = firstField(primary, fallback, key);
        return n == null ? def : n.asInt(def);
    }

    /** 解析出站代理地址与来自 Halo {@link Secret} 的可选认证凭据。 */
    public Mono<SafeHttpClientImpl.OutboundProxy> resolveOutboundProxy() {
        return network().flatMap(net -> {
            String url = net.outboundProxy() == null ? "" : net.outboundProxy().trim();
            if (url.isEmpty()) {
                return Mono.just(SafeHttpClientImpl.OutboundProxy.NONE);
            }
            String secretName = net.outboundProxySecret() == null ? "" : net.outboundProxySecret().trim();
            if (secretName.isEmpty() || extensionClient == null) {
                return Mono.just(new SafeHttpClientImpl.OutboundProxy(url, "", ""));
            }
            return extensionClient.fetch(Secret.class, secretName)
                .map(sec -> {
                    Map<String, String> data = sec.getStringData() == null ? Map.of() : sec.getStringData();
                    String user = Objects.requireNonNullElse(data.get("username"), "");
                    String pass = Objects.requireNonNullElse(data.get("password"), "");
                    return new SafeHttpClientImpl.OutboundProxy(url, user, pass);
                })
                .defaultIfEmpty(new SafeHttpClientImpl.OutboundProxy(url, "", ""))
                .onErrorReturn(new SafeHttpClientImpl.OutboundProxy(url, "", ""));
        });
    }

    public Mono<Ai> ai() {
        if (fetcher == null) return Mono.just(Ai.DEFAULT);
        return fetcher.getSettingValue("ai")
            .map(n -> new Ai(
                n.path("enabled").asBoolean(false),
                n.path("modelName").asString("").trim(),
                parseAiAudience(n.path("audience").asString("ADMIN_ONLY")),
                parseStringSet(n.path("allowedRoles")),
                clamp(n.path("dailyCallLimit").asInt(100), 0, 10000)))
            .defaultIfEmpty(Ai.DEFAULT)
            .onErrorReturn(Ai.DEFAULT);
    }

    public Mono<LibrarySync> librarySync() {
        if (fetcher == null) return Mono.just(LibrarySync.DEFAULT);
        return fetcher.getSettingValue("librarySync")
            .map(n -> new LibrarySync(
                n.path("enabled").asBoolean(true),
                parseLibrarySyncAudience(n.path("audience").asString("ADMIN_ONLY")),
                parseStringSet(n.path("allowedRoles")),
                clamp(n.path("maxPlaylistsPerUser").asInt(50), 1, 200),
                clamp(n.path("maxTracksPerPlaylist").asInt(500), 50, 1000),
                clamp(n.path("maxLibraryKiBPerUser").asInt(1024), 128, 4096)))
            .defaultIfEmpty(LibrarySync.DEFAULT)
            .onErrorReturn(LibrarySync.DEFAULT);
    }

    /**
     * fail-closed 解析客户端 IP：仅在显式开启 {@code trustProxyHeaders} 且配置了至少一条
     * {@code trustedProxies} CIDR，且当前 TCP 对端命中白名单时，才采信 {@code X-Forwarded-For}；
     * 若转发链段数不足 {@code proxyHops} 或目标段非合法 IP 字面量，则安全回退到规范化后的 TCP 对端 IP。
     */
    public static String resolveClientIp(ServerRequest req, Network net) {
        InetSocketAddress remote = req.remoteAddress().orElse(null);
        InetAddress rawPeer = remote == null ? null : remote.getAddress();
        if (rawPeer == null) {
            return "unknown";
        }
        InetAddress peerAddr = SafeNetworkGuard.normalize(rawPeer);
        String peerIp = peerAddr.getHostAddress();
        if (!net.trustProxyHeaders() || net.trustedProxies() == null || net.trustedProxies().isEmpty()) {
            return peerIp;
        }
        boolean trusted = net.trustedProxies().stream().anyMatch(c -> c.matches(peerAddr));
        if (!trusted) return peerIp;
        String xff = req.headers().firstHeader("X-Forwarded-For");
        if (xff == null || xff.isBlank()) return peerIp;
        String[] parts = Arrays.stream(xff.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
        int hops = Math.max(1, net.proxyHops());
        if (parts.length < hops) return peerIp;
        InetAddress clientAddr = SafeNetworkGuard.parseIpLiteralOrNull(parts[parts.length - hops]);
        return clientAddr != null ? clientAddr.getHostAddress() : peerIp;
    }

    private static String normalizeSearchAudience(String raw) {
        return "AUTHENTICATED".equalsIgnoreCase(raw) ? "AUTHENTICATED" : "ALL";
    }

    static String normalizeSubtitle(String raw) {
        if (raw == null) return "";
        String clean = raw.replaceAll("[\\r\\n\\u0000-\\u001f]", " ").trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }

    static String normalizePageIcon(String raw) {
        String normalized = normalizeOptionalIconUrl(raw);
        return normalized.isEmpty() ? DEFAULT_PAGE_ICON : normalized;
    }

    static String normalizeOptionalIconUrl(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                return "";
            }
        }
        if (trimmed.startsWith("/") && !trimmed.startsWith("//")) {
            return trimmed;
        }
        try {
            java.net.URI uri = java.net.URI.create(trimmed);
            String scheme = uri.getScheme();
            if (("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) && uri.getHost() != null) {
                return trimmed;
            }
        } catch (IllegalArgumentException ignored) {
            // reject malformed URI
        }
        return "";
    }

    static String normalizeDefaultHomeTab(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_HOME_TAB;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "featured", "online", "folia", "local" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> DEFAULT_HOME_TAB;
        };
    }

    private static String normalizePosition(String raw) {
        return "bottom-left".equalsIgnoreCase(raw) ? "bottom-left" : "bottom-right";
    }

    private static AudiencePolicy.Mode parseAiAudience(String raw) {
        if (raw == null || raw.isBlank()) return AudiencePolicy.Mode.ADMIN_ONLY;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "ALL", "AUTHENTICATED" -> AudiencePolicy.Mode.AUTHENTICATED;
            case "ROLE_ALLOWLIST" -> AudiencePolicy.Mode.ROLE_ALLOWLIST;
            case "DISABLED" -> AudiencePolicy.Mode.DISABLED;
            default -> AudiencePolicy.Mode.ADMIN_ONLY;
        };
    }

    private static AudiencePolicy.Mode parseLibrarySyncAudience(String raw) {
        if (raw == null || raw.isBlank()) return AudiencePolicy.Mode.ADMIN_ONLY;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "ALL", "AUTHENTICATED" -> AudiencePolicy.Mode.AUTHENTICATED;
            case "ROLE_ALLOWLIST" -> AudiencePolicy.Mode.ROLE_ALLOWLIST;
            case "DISABLED" -> AudiencePolicy.Mode.DISABLED;
            default -> AudiencePolicy.Mode.ADMIN_ONLY;
        };
    }

    /** 兼容 FormKit {@code array}（对象列表 / 字符串列表）与旧逗号分隔文本。 */
    static List<SafeNetworkGuard.Cidr> parseCidrs(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return List.of();
        List<String> rawItems = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode el : node) {
                if (el.isString()) {
                    rawItems.add(el.asString(""));
                } else if (el.isObject() && el.has("cidr")) {
                    rawItems.add(el.path("cidr").asString(""));
                }
            }
        } else {
            String raw = node.asString("");
            if (!raw.isBlank()) {
                rawItems.addAll(Arrays.asList(raw.split("[,，\\n]")));
            }
        }
        return rawItems.stream()
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .map(s -> {
                try {
                    return SafeNetworkGuard.Cidr.parse(s);
                } catch (RuntimeException e) {
                    return null;
                }
            })
            .filter(Objects::nonNull)
            .toList();
    }

    /** 兼容 FormKit {@code roleSelect}（字符串或字符串数组）与逗号分隔文本。 */
    static Set<String> parseStringSet(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        if (node.isArray()) {
            for (JsonNode el : node) {
                String v = el.asString("").trim();
                if (!v.isEmpty()) out.add(v);
            }
        } else {
            String raw = node.asString("");
            for (String s : raw.split("[,，\\n]")) {
                String v = s.trim();
                if (!v.isEmpty()) out.add(v);
            }
        }
        return Set.copyOf(out);
    }

    public Mono<Notifications> notifications() {
        if (fetcher == null) return Mono.just(Notifications.DEFAULT);
        return fetcher.getSettingValue("notifications")
            .map(n -> new Notifications(
                n.path("expiryNotificationsEnabled").asBoolean(true),
                parseNonNegativeInt(n.path("backgroundProbeIntervalHours"), 0)))
            .defaultIfEmpty(Notifications.DEFAULT)
            .onErrorReturn(Notifications.DEFAULT);
    }

    private static int parseNonNegativeInt(JsonNode node, int fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) return fallback;
        if (node.isNumber()) return Math.max(0, node.asInt(fallback));
        String raw = node.asString("").trim();
        if (raw.isEmpty()) return fallback;
        try {
            return Math.max(0, Integer.parseInt(raw));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
