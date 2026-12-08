package cn.sky.music.spi.model;

import cn.sky.music.spi.ResourceRef;
import java.time.Instant;
import java.util.List;
import java.util.Map;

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
        String message
    ) {
        public static PlayResolution unavailable(String requestedQuality, IdentityKind idKind, String message) {
            return new PlayResolution(PlayStatus.UNAVAILABLE, null, null,
                requestedQuality, null, null, null, 0L, null, null, idKind, message);
        }

        public static PlayResolution rebindRequired(String requestedQuality, String message) {
            return new PlayResolution(PlayStatus.REBIND_REQUIRED, null, null,
                requestedQuality, null, null, null, 0L, null, null, IdentityKind.USER, message);
        }
    }

    /** 构造上游受控代理请求描述（由 core 媒体代理引擎执行 SSRF/SPKI/Range/魔数嗅探）。 */
    public record UpstreamMediaRequest(
        String method,
        String url,
        Map<String, List<String>> headers,
        boolean expectImage,
        long maxBytes
    ) {
        public UpstreamMediaRequest {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
        }
    }
}
