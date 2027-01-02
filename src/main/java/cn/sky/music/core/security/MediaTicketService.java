package cn.sky.music.core.security;

import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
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

    private static final String PROTECTED_COVER_PREFIX = "cover.";
    private static final String OPAQUE_COVER_REF_PREFIX = "opaque:";
    private static final Base64.Encoder B64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    private final byte[] hmacKey;
    private final SecretKeySpec hmacKeySpec;
    private final ThreadLocal<Mac> hmacLocal;
    private final MusicProvider.MusicClock clock;
    private final SecretBox protectedCovers;

    public record TicketClaims(
        String scope,         // "guest" | "showcase" | ownerKey
        String bindingId,     // "" when non-personal
        long authzEpoch,
        long showcaseEpoch,
        long poolAuthzEpoch,
        ResourceRef ref,
        Instant expiresAt
    ) {
    }

    public record CoverTicket(ResourceRef ref, String token, String artworkIdentity) {
    }

    public MediaTicketService(byte[] hmacKey, MusicProvider.MusicClock clock) {
        if (hmacKey == null || hmacKey.length < 32) {
            throw new IllegalArgumentException("HMAC key must be at least 32 bytes");
        }
        this.hmacKey = hmacKey.clone();
        this.hmacKeySpec = new SecretKeySpec(this.hmacKey, "HmacSHA256");
        this.hmacLocal = ThreadLocal.withInitial(() -> {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(this.hmacKeySpec);
                return mac;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        });
        this.clock = Objects.requireNonNull(clock);
        this.protectedCovers = SecretBox.fromMasterKeys("media-cover", Map.of("media-cover", this.hmacKey));
    }

    public static byte[] randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    public String issue(TicketClaims claims) {
        String payload = payload(claims);
        byte[] payloadBytes = asciiBytes(payload);
        String encodedPayload = B64_URL_ENCODER.encodeToString(payloadBytes);
        String signature = B64_URL_ENCODER.encodeToString(hmacLocal.get().doFinal(payloadBytes));
        return encodedPayload + "." + signature;
    }

    /**
     * The browser identity groups variants within one authorization scope. Personal cover tickets also
     * encrypt the native ref, which can contain a signed upstream URL.
     */
    public CoverTicket issueCover(TicketClaims claims, String artworkKey, boolean personal) {
        ResourceRef ref = claims.ref();
        if (ref.kind() != ResourceKind.COVER) throw new IllegalArgumentException("Expected a cover resource");
        String scope = coverScope(claims);
        String artworkIdentity = sign("cover-artwork|" + scope + "|" + b64(artworkKey));
        if (!personal) return new CoverTicket(ref, issue(claims), artworkIdentity);

        ResourceRef opaque = opaqueCoverRef(claims);
        String encrypted = protectedCovers.encrypt(payload(claims), coverAad(opaque));
        return new CoverTicket(opaque, PROTECTED_COVER_PREFIX + b64(encrypted), artworkIdentity);
    }

    private static String payload(TicketClaims claims) {
        String scopeB64 = b64(claims.scope());
        String bindingId = claims.bindingId();
        String bindingB64 = (bindingId == null || bindingId.isEmpty()) ? "" : b64(bindingId);
        String refEnc = ResourceRefCodec.encode(claims.ref());
        StringBuilder sb = new StringBuilder(scopeB64.length() + bindingB64.length() + refEnc.length() + 48);
        sb.append("v2|").append(scopeB64).append('|').append(bindingB64).append('|')
            .append(claims.authzEpoch()).append('|')
            .append(claims.showcaseEpoch()).append('|')
            .append(claims.poolAuthzEpoch()).append('|')
            .append(refEnc).append('|')
            .append(claims.expiresAt().getEpochSecond());
        return sb.toString();
    }

    public TicketClaims verify(String token, ResourceRef expectedRef) {
        TicketClaims claims = verifyIgnoringExpiry(token, expectedRef);
        if (!clock.now().isBefore(claims.expiresAt())) {
            throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "Media ticket expired");
        }
        return claims;
    }

    /**
     * Verifies authenticity and resource binding without enforcing the ticket deadline.
     *
     * <p>Only for streams that were already accepted while their ticket was valid. The deadline
     * still limits how long a newly presented ticket may start a request, and keeps the renewal
     * window bounded. Never use this for the initial authorization of a request.</p>
     */
    public TicketClaims verifyIgnoringExpiry(String token, ResourceRef expectedRef) {
        if (token == null || token.isEmpty()) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Missing media ticket");
        }
        return token.startsWith(PROTECTED_COVER_PREFIX)
            ? verifyProtectedCover(token, expectedRef) : verifySignedTicket(token, expectedRef);
    }

    private TicketClaims verifySignedTicket(String token, ResourceRef expectedRef) {
        int dot = token.indexOf('.');
        if (dot <= 0 || dot == token.length() - 1 || token.indexOf('.', dot + 1) >= 0) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Malformed media ticket");
        }
        final byte[] payloadBytes;
        try {
            payloadBytes = B64_URL_DECODER.decode(token.substring(0, dot));
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid media ticket encoding", e);
        }
        byte[] expectedMac = hmacLocal.get().doFinal(payloadBytes);
        final byte[] actualMac;
        try {
            actualMac = B64_URL_DECODER.decode(token.substring(dot + 1));
        } catch (IllegalArgumentException e) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid media ticket signature", e);
        }
        if (!MessageDigest.isEqual(expectedMac, actualMac)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid media ticket signature");
        }
        String payload = new String(payloadBytes, StandardCharsets.ISO_8859_1);
        TicketClaims claims = parsePayload(payload);
        if (!claims.ref().equals(expectedRef)) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Media ticket resource mismatch");
        }
        return claims;
    }

    private TicketClaims verifyProtectedCover(String token, ResourceRef expectedRef) {
        if (expectedRef.kind() != ResourceKind.COVER || !expectedRef.itemId().startsWith(OPAQUE_COVER_REF_PREFIX)
            || token.length() > 4096) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid protected cover ticket");
        }
        try {
            String encrypted = unb64(token.substring(PROTECTED_COVER_PREFIX.length()));
            TicketClaims claims = parsePayload(protectedCovers.decrypt(encrypted, coverAad(expectedRef)));
            if (claims.ref().kind() == ResourceKind.COVER && opaqueCoverRef(claims).equals(expectedRef)) {
                return claims;
            }
        } catch (IllegalArgumentException | MusicException ex) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Invalid protected cover ticket");
        }
        throw new MusicException(MusicErrorCode.FORBIDDEN, "Media ticket resource mismatch");
    }

    private static TicketClaims parsePayload(String payload) {
        int p0 = payload.indexOf('|');
        if (p0 != 2 || payload.charAt(0) != 'v' || payload.charAt(1) != '2') {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Unsupported media ticket payload");
        }
        int p1 = payload.indexOf('|', p0 + 1);
        int p2 = p1 < 0 ? -1 : payload.indexOf('|', p1 + 1);
        int p3 = p2 < 0 ? -1 : payload.indexOf('|', p2 + 1);
        int p4 = p3 < 0 ? -1 : payload.indexOf('|', p3 + 1);
        int p5 = p4 < 0 ? -1 : payload.indexOf('|', p4 + 1);
        int p6 = p5 < 0 ? -1 : payload.indexOf('|', p5 + 1);
        if (p6 < 0 || payload.indexOf('|', p6 + 1) >= 0) {
            throw new MusicException(MusicErrorCode.FORBIDDEN, "Unsupported media ticket payload");
        }
        String scope = unb64(payload.substring(p0 + 1, p1));
        String bindingId = unb64(payload.substring(p1 + 1, p2));
        long authzEpoch = Long.parseLong(payload, p2 + 1, p3, 10);
        long showcaseEpoch = Long.parseLong(payload, p3 + 1, p4, 10);
        long poolAuthzEpoch = Long.parseLong(payload, p4 + 1, p5, 10);
        ResourceRef ref = ResourceRefCodec.decode(payload.substring(p5 + 1, p6));
        Instant expiresAt = Instant.ofEpochSecond(Long.parseLong(payload, p6 + 1, payload.length(), 10));
        return new TicketClaims(scope, bindingId.isEmpty() ? null : bindingId, authzEpoch, showcaseEpoch, poolAuthzEpoch, ref, expiresAt);
    }

    private ResourceRef opaqueCoverRef(TicketClaims claims) {
        ResourceRef ref = claims.ref();
        String key = sign("cover-ref|" + coverScope(claims) + "|" + ResourceRefCodec.encode(ref));
        return new ResourceRef(ref.provider(), ref.serverId(), ResourceKind.COVER, OPAQUE_COVER_REF_PREFIX + key);
    }

    private static String coverScope(TicketClaims claims) {
        return String.join("|", claims.ref().provider(), b64(Objects.toString(claims.ref().serverId(), "")),
            b64(claims.scope()), b64(Objects.toString(claims.bindingId(), "")), Long.toString(claims.authzEpoch()),
            Long.toString(claims.showcaseEpoch()), Long.toString(claims.poolAuthzEpoch()));
    }

    private static SecretBox.Aad coverAad(ResourceRef opaque) {
        return new SecretBox.Aad(ResourceRefCodec.encode(opaque), "ref", opaque.provider(), "media-cover", "ticket");
    }

    private static byte[] asciiBytes(String s) {
        int len = s.length();
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) s.charAt(i);
        }
        return out;
    }

    private String sign(String payload) {
        Mac mac = hmacLocal.get();
        return B64_URL_ENCODER.encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    private static String b64(String s) {
        return B64_URL_ENCODER.encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String s) {
        return new String(B64_URL_DECODER.decode(s), StandardCharsets.UTF_8);
    }
}
