package cn.sky.music.spi.model;

import cn.sky.music.spi.ResourceRef;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 播放解析与受控媒体代理模型。
 */
public final class MediaModels {

    private MediaModels() {
    }

    public enum IdentityKind {
        GUEST,
        SHOWCASE,
        USER
    }

    public enum PlayStatus {
        FULL,
        TRIAL,
        UNAVAILABLE,
        REBIND_REQUIRED,
        RATE_LIMITED,
        UPSTREAM_ERROR
    }

    /** 成功播放时的二选一媒体交付方式（禁止下发可绕过 Halo 撤权的私有直链）。 */
    public sealed interface Delivery permits DirectHttpsUrl, SameOriginMediaRef {
    }

    public record DirectHttpsUrl(String url, boolean corsSafe) implements Delivery {
    }

    public record SameOriginMediaRef(ResourceRef mediaRef, String contentTypeHint, boolean revocable) implements Delivery {
    }

    /**
     * 试听信息：明确区分“时长已知、原曲起点未知（{@code originStartMs == null}）”，
     * 绝不把未知起点伪造成 {@code 0}。
     */
    public record TrialWindow(Long originStartMs, Long originEndMs, Long durationMs) {
    }

    /** 仅在上游语义明确时使用具体拒播原因。 */
    public enum PlayFailureReason {
        UNKNOWN,
        NO_AUDIO,
        AUTH_REQUIRED,
        AUTH_EXPIRED,
        REBIND_REQUIRED,
        FORBIDDEN,
        ENTITLEMENT_REQUIRED,
        SUBSCRIPTION_REQUIRED,
        PURCHASE_REQUIRED,
        REGION_RESTRICTED,
        TAKEN_DOWN,
        RATE_LIMITED,
        UPSTREAM_ERROR
    }

    public enum LikelyCause {
        SIGN_IN,
        SUBSCRIPTION,
        REGION,
        PURCHASE
    }

    public record PlayFailure(PlayFailureReason reason, LikelyCause likelyCause, Long retryAfterSeconds, Integer upstreamCode) {
        public PlayFailure {
            Objects.requireNonNull(reason, "Playback failure reason is required");
            if (retryAfterSeconds != null && retryAfterSeconds <= 0) {
                retryAfterSeconds = null;
            }
        }

        public PlayFailure(PlayFailureReason reason, LikelyCause likelyCause, Long retryAfterSeconds) {
            this(reason, likelyCause, retryAfterSeconds, null);
        }

        public PlayFailure(PlayFailureReason reason) {
            this(reason, null, null);
        }
    }

    public record PlayResolution(
        PlayStatus status,
        Delivery delivery,
        TrialWindow trial,
        String requestedQuality,
        String actualQuality,
        String codec,
        String container,
        long bitrate,
        Double replayGainDb,
        Instant expiresAt,
        IdentityKind identityKind,
        String message,
        PlayFailure failure
    ) {
        public PlayResolution {
            if (failure == null) {
                failure = switch (status) {
                    case FULL, TRIAL -> null;
                    case UNAVAILABLE -> new PlayFailure(PlayFailureReason.NO_AUDIO);
                    case REBIND_REQUIRED -> new PlayFailure(PlayFailureReason.REBIND_REQUIRED);
                    case RATE_LIMITED -> new PlayFailure(PlayFailureReason.RATE_LIMITED);
                    case UPSTREAM_ERROR -> new PlayFailure(PlayFailureReason.UPSTREAM_ERROR);
                };
            }
        }

        public PlayResolution(
            PlayStatus status, Delivery delivery, TrialWindow trial, String requestedQuality, String actualQuality,
            String codec, String container, long bitrate, Double replayGainDb, Instant expiresAt, IdentityKind identityKind,
            String message
        ) {
            this(status, delivery, trial, requestedQuality, actualQuality, codec, container, bitrate, replayGainDb,
                expiresAt, identityKind, message, null);
        }

        public static PlayResolution unavailable(String requestedQuality, IdentityKind idKind, String message) {
            return unavailable(requestedQuality, idKind, message, PlayFailureReason.NO_AUDIO);
        }

        public static PlayResolution unavailable(String requestedQuality, IdentityKind idKind, String message, PlayFailureReason reason) {
            return unavailable(requestedQuality, idKind, message, new PlayFailure(reason));
        }

        public static PlayResolution unavailable(String requestedQuality, IdentityKind idKind, String message, PlayFailure failure) {
            return new PlayResolution(PlayStatus.UNAVAILABLE, null, null,
                requestedQuality, null, null, null, 0L, null, null, idKind, message, failure);
        }

        public static PlayResolution rebindRequired(String requestedQuality, String message) {
            return new PlayResolution(PlayStatus.REBIND_REQUIRED, null, null,
                requestedQuality, null, null, null, 0L, null, null, IdentityKind.USER, message);
        }
    }

    /**
     * 构造上游受控代理请求描述（由 core 媒体代理引擎执行 SSRF/SPKI/Range/魔数嗅探）。
     * @param invalidateRejectedUrl 音频上游返回 403/410 时仅失效本次命中的缓存，不阻塞、不发起请求。
     */
    public record UpstreamMediaRequest(
        String method,
        String url,
        Map<String, List<String>> headers,
        boolean expectImage,
        long maxBytes,
        Runnable invalidateRejectedUrl
    ) {
        public UpstreamMediaRequest(String method, String url, Map<String, List<String>> headers,
                                    boolean expectImage, long maxBytes) {
            this(method, url, headers, expectImage, maxBytes, () -> {});
        }

        public UpstreamMediaRequest {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            Objects.requireNonNull(invalidateRejectedUrl, "invalidateRejectedUrl");
        }
    }
}
