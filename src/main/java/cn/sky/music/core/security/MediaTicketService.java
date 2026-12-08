package cn.sky.music.core.security;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 同源媒体代理短寿命 HMAC-SHA256 票据（仅防参数篡改，<b>绝不替代实时鉴权</b>）。
 * <p>
 * 每次 HTTP {@code Range}、封面与歌词代理请求在验签通过后，仍必须实时复核当前 Halo 用户、
 * PAT 交集、{@code bindingId}、{@code authzEpoch}、{@code serverId} 未退役、{@code showcaseEpoch}
 * 与已发布资源范围。
 */
public class MediaTicketService {

    private final byte[] hmacKey;
    private final MusicProvider.MusicClock clock;

    public record TicketClaims(
        String scope,         // "guest" | "showcase" | ownerKey
        String bindingId,     // "" when non-personal
        long authzEpoch,
        long showcaseEpoch,
        long poolAuthzEpoch,
        ResourceRef ref,
        Instant expiresAt
    ) {
        public TicketClaims(
            String scope,
            String bindingId,
            long authzEpoch,
            long showcaseEpoch,
            ResourceRef ref,
            Instant expiresAt
        ) {
            this(scope, bindingId, authzEpoch, showcaseEpoch, authzEpoch, ref, expiresAt);
        }
    }

    public MediaTicketService(byte[] hmacKey, MusicProvider.MusicClock clock) {
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
        this.clock = Objects.requireNonNull(clock);
    }

    public static byte[] randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public String issue(TicketClaims claims) {
        String encodedRef = ResourceRefCodec.encode(claims.ref());
        String payload = String.join("|",
            "v2",
            b64(claims.scope()),
            b64(claims.bindingId() == null ? "" : claims.bindingId()),
            Long.toString(claims.authzEpoch()),
            Long.toString(claims.showcaseEpoch()),
            Long.toString(claims.poolAuthzEpoch()),
            encodedRef,
            Long.toString(claims.expiresAt().getEpochSecond()));
        String sig = sign(payload);
        return b64(payload) + "." + sig;
    }

    public TicketClaims verify(String token, ResourceRef expectedRef) {
        if (token == null || token.isEmpty()) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Missing media ticket");
        }
        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1 || token.indexOf('.', dot + 1) >= 0) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Malformed media ticket");
        }
        final String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(token.substring(0, dot)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid media ticket encoding", e);
        }
        String expectedSig = sign(payload);
        String actualSig = token.substring(dot + 1);
        if (!MessageDigest.isEqual(expectedSig.getBytes(StandardCharsets.UTF_8), actualSig.getBytes(StandardCharsets.UTF_8))) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid media ticket signature");
        }
        String[] parts = payload.split("\\|", -1);
        if (parts.length != 8 || !"v2".equals(parts[0])) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Unsupported media ticket payload");
        }
        String scope = unb64(parts[1]);
        String bindingId = unb64(parts[2]);
        long authzEpoch = Long.parseLong(parts[3]);
        long showcaseEpoch = Long.parseLong(parts[4]);
        long poolAuthzEpoch = Long.parseLong(parts[5]);
        ResourceRef ref = ResourceRefCodec.decode(parts[6]);
        Instant expiresAt = Instant.ofEpochSecond(Long.parseLong(parts[7]));
        if (!ref.equals(expectedRef)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Media ticket resource mismatch");
        }
        if (!clock.now().isBefore(expiresAt)) {
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "Media ticket expired");
        }
        return new TicketClaims(scope, bindingId.isEmpty() ? null : bindingId, authzEpoch, showcaseEpoch, poolAuthzEpoch, ref, expiresAt);
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8);
    }
}
