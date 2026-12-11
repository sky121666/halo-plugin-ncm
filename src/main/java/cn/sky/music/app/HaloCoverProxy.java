package cn.sky.music.app;

import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.MediaTicketService.TicketClaims;
import cn.sky.music.spi.CoverMediaVariants;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.MusicException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;

/**
 * 把封面解析为浏览器可直接使用的地址。
 *
 * <p>已确认公开且位于白名单静态 CDN 的封面直接交给浏览器，避免多一跳同源代理；个人封面、
 * 需要隐藏上游地址的封面以及 NAS 封面仍然签发同源票据，交由代理逐次复核授权。</p>
 */
final class HaloCoverProxy {

    private final MediaTicketService tickets;

    HaloCoverProxy(MediaTicketService tickets) {
        this.tickets = tickets;
    }

    /**
     * @param publicCover 调用方已确认该封面属于公开目录内容（不依赖登录状态）
     * @param personal    需要隐藏上游地址的个人封面，使用不透明资源引用
     */
    String url(
        String provider,
        String existing,
        ResourceRef ref,
        boolean publicCover,
        boolean personal,
        Function<ResourceRef, TicketClaims> claims
    ) {
        ResourceRef target = ref == null ? CoverMediaVariants.refForUrl(provider, existing) : ref;
        if (publicCover) {
            CoverMediaVariants.Artwork direct = artwork(provider, target);
            if (direct == null) return null;
            String cdnUrl = direct.uri().toASCIIString().split("#", 2)[0];
            if ("netease".equals(provider)) return cdnUrl;
            String readUrl = signedArtworkUrl(claims.apply(target), direct, personal);
            // Public CDN artwork can be displayed directly. Keep query-bearing addresses on the proxy.
            if (direct.uri().getRawQuery() != null) return readUrl;
            // Browsers omit the fragment from the CDN request. Folia reads it only when it needs image bytes.
            return cdnUrl + "#halo-cover-read=" + URLEncoder.encode(readUrl, StandardCharsets.UTF_8);
        }
        String fallback = personal || existing == null || existing.isBlank() ? null : existing;
        // 网易云封面长期使用公开 CDN 直链，保留既有行为（含个人绑定场景）。
        if (ref == null && "netease".equals(provider)) {
            String direct = CoverMediaVariants.directUrl(provider, existing);
            if (direct != null) {
                return direct;
            }
        }
        CoverMediaVariants.Artwork artwork = artwork(provider, target);
        if (artwork == null) {
            return fallback;
        }
        return signedArtworkUrl(claims.apply(target), artwork, personal);
    }

    String renew(TicketClaims claims, boolean opaque) {
        ResourceRef ref = claims.ref();
        if (CoverMediaVariants.supports(ref.provider())) {
            return signedArtworkUrl(claims, CoverMediaVariants.read(ref.provider(), ref), opaque);
        }
        return coverTicketUrl(claims);
    }

    String coverTicketUrl(TicketClaims claims) {
        return "/music/v1/media/" + ResourceRefCodec.encode(claims.ref())
            + "?ticket=" + tickets.issue(claims) + "#exp=" + claims.expiresAt().getEpochSecond();
    }

    private String signedArtworkUrl(TicketClaims ticketClaims, CoverMediaVariants.Artwork artwork, boolean opaque) {
        String family = artwork.family().wireName();
        var cover = tickets.issueCover(ticketClaims, family + "|" + artwork.identity(), opaque);
        Integer initial = artwork.requestedSize();
        return "/music/v1/media/" + ResourceRefCodec.encode(cover.ref())
            + "?ticket=" + cover.token()
            + "#halo-cover=" + family
            + "&key=" + cover.artworkIdentity()
            + (initial == null ? "" : "&initial=" + initial)
            + "&exp=" + ticketClaims.expiresAt().getEpochSecond();
    }

    private static CoverMediaVariants.Artwork artwork(String provider, ResourceRef ref) {
        if (ref == null) return null;
        try {
            return CoverMediaVariants.read(provider, ref);
        } catch (MusicException ignored) {
            return null;
        }
    }
}
