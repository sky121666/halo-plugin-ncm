package cn.sky.music.spi;

import java.time.Duration;
import java.util.Objects;

/**
 * 插件统一领域异常。
 */
public class MusicException extends RuntimeException {

    private final MusicErrorCode errorCode;
    private final Duration retryAfter;

    public MusicException(MusicErrorCode errorCode, String message) {
        this(errorCode, message, null, null);
    }

    public MusicException(MusicErrorCode errorCode, String message, Throwable cause) {
        this(errorCode, message, null, cause);
    }

    public MusicException(MusicErrorCode errorCode, String message, Duration retryAfter, Throwable cause) {
        super(message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.retryAfter = retryAfter;
    }

    public MusicErrorCode errorCode() {
        return errorCode;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
