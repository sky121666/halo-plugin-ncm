package cn.sky.music.spi;

import java.time.Duration;
import java.util.Objects;

/**
 * 插件统一领域异常。
 */
public class MusicException extends RuntimeException {

    private final MusicErrorCode errorCode;
    private final Duration retryAfter;
    private final Integer upstreamCode;

    public MusicException(MusicErrorCode errorCode, String message) {
        this(errorCode, message, null, null);
    }

    public MusicException(MusicErrorCode errorCode, String message, Throwable cause) {
        this(errorCode, message, null, cause);
    }

    public MusicException(MusicErrorCode errorCode, String message, Duration retryAfter, Throwable cause) {
        this(errorCode, message, retryAfter, cause, null);
    }

    private MusicException(MusicErrorCode errorCode, String message, Duration retryAfter, Throwable cause, Integer upstreamCode) {
        super(message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.retryAfter = retryAfter;
        this.upstreamCode = upstreamCode;
    }

    public static MusicException upstreamRefused(String message, int upstreamCode) {
        return upstreamRefused(MusicErrorCode.PROTOCOL_ERROR, message, upstreamCode);
    }

    public static MusicException upstreamRefused(MusicErrorCode errorCode, String message, int upstreamCode) {
        return new MusicException(errorCode, message, null, null, upstreamCode);
    }

    public MusicErrorCode errorCode() {
        return errorCode;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    public Integer upstreamCode() {
        return upstreamCode;
    }
}
