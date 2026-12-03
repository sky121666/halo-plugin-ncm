package cn.sky.ncm.setting;

import cn.sky.ncm.client.NcmHttp;
import cn.sky.ncm.security.ClientIp;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.web.server.ServerWebInputException;
import tools.jackson.databind.node.ObjectNode;

@Schema(requiredProperties = {"proxy", "proxyAuth", "trustProxyHeaders", "trustedProxies", "proxyHops",
    "rateLimitPublic", "rateLimitUser", "musicSearchPerMinute", "musicSuggestPerMinute", "apiCacheSeconds",
    "siteContentCacheSeconds"})
public record NcmNetworkSettings(String proxy, ProxyAuth proxyAuth, Boolean trustProxyHeaders, String trustedProxies,
                                 Integer proxyHops, Integer rateLimitPublic, Integer rateLimitUser,
                                 Integer musicSearchPerMinute, Integer musicSuggestPerMinute,
                                 Integer apiCacheSeconds, Integer siteContentCacheSeconds) {
    public enum ProxyAuth { NONE, KEEP, REPLACE }

    // 播放取址会把单 IP / 单用户额度乘以 2。
    static final int MAX_LIMIT = Integer.MAX_VALUE / 2;

    static NcmNetworkSettings from(ObjectNode group) {
        var defaults = AdvancedSetting.DEFAULT;
        var original = group.path("proxy").asText("").trim();
        boolean hasCredentials = !ProxySettings.reference(group).isEmpty() || original.contains("@");
        return new NcmNetworkSettings(ProxySettings.displayAddress(original), hasCredentials ? ProxyAuth.KEEP : ProxyAuth.NONE,
            group.path("trustProxyHeaders").asBoolean(defaults.trustHeaders()), group.path("trustedProxies").asText(""),
            group.path("proxyHops").asInt(defaults.proxyHopCount()), group.path("rateLimitPublic").asInt(defaults.publicLimit()),
            group.path("rateLimitUser").asInt(defaults.userLimit()),
            group.path("musicSearchPerMinute").asInt(PageSetting.DEFAULT.searchLimit()),
            group.path("musicSuggestPerMinute").asInt(PageSetting.DEFAULT.suggestLimit()),
            group.path("apiCacheSeconds").asInt(defaults.apiCacheTtl()),
            group.path("siteContentCacheSeconds").asInt(defaults.siteContentCacheTtl()));
    }

    void validate() {
        if (proxy == null || proxyAuth == null || trustProxyHeaders == null) {
            throw new ServerWebInputException("网络设置不完整");
        }
        if (proxy.length() > 2048 || (!proxy.isBlank() && NcmHttp.parse(proxy) == null)) {
            throw new ServerWebInputException("请填写不含账号、密码、路径或查询参数的 HTTP 或 SOCKS 代理地址");
        }
        if (proxy.isBlank() && proxyAuth != ProxyAuth.NONE) {
            throw new ServerWebInputException("使用代理认证前请填写代理地址");
        }
        if (trustProxyHeaders) validateTrustedProxies();
        range("公开请求额度", rateLimitPublic, 0, MAX_LIMIT);
        range("个人请求额度", rateLimitUser, 0, MAX_LIMIT);
        range("音乐页搜索额度", musicSearchPerMinute, 1, 600);
        range("音乐页搜索联想额度", musicSuggestPerMinute, 1, 600);
        range("通用公开接口缓存", apiCacheSeconds, 0, Integer.MAX_VALUE);
        range("音乐页与主题查询缓存", siteContentCacheSeconds, 60, Integer.MAX_VALUE);
    }

    private void validateTrustedProxies() {
        if (trustedProxies == null) throw new ServerWebInputException("缺少可信代理设置");
        if (trustedProxies.length() > 4096) throw new ServerWebInputException("可信代理列表过长");
        var entries = trustedProxies.strip().split("[,，\\s]+");
        if (entries.length > 50) throw new ServerWebInputException("最多支持 50 个可信代理");
        for (String entry : entries) {
            if (!entry.isEmpty() && !ClientIp.validNetwork(entry)) {
                throw new ServerWebInputException("可信代理须为有效的 IPv4、IPv6 或 CIDR 网段");
            }
        }
        range("反向代理层数", proxyHops, 1, 5);
    }

    private static void range(String label, Integer value, int min, int max) {
        if (value == null || value < min || value > max) {
            throw new ServerWebInputException(label + "须为 " + min + " 至 " + max + " 的整数");
        }
    }

    void applyTo(ObjectNode group) {
        group.put("proxy", proxy.strip()).put("trustProxyHeaders", trustProxyHeaders)
            .put("rateLimitPublic", rateLimitPublic).put("rateLimitUser", rateLimitUser)
            .put("musicSearchPerMinute", musicSearchPerMinute).put("musicSuggestPerMinute", musicSuggestPerMinute)
            .put("apiCacheSeconds", apiCacheSeconds).put("siteContentCacheSeconds", siteContentCacheSeconds);
        if (trustProxyHeaders) {
            group.put("trustedProxies", trustedProxies.strip()).put("proxyHops", proxyHops);
        }
    }
}
