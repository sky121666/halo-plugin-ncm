package cn.sky.music.spi;

/**
 * 统一产品级错误码（不暴露上游未归一化内部错误细节）。
 */
public enum MusicErrorCode {
    INVALID_ARGUMENT(400, "invalid_argument"),
    INVALID_REF(400, "invalid_ref"),
    AUTH_REQUIRED(401, "auth_required"),
    AUTH_EXPIRED(401, "auth_expired"),
    REBIND_REQUIRED(403, "rebind_required"),
    FORBIDDEN(403, "forbidden"),
    CLOUD_PLAYBACK_DISABLED(403, "cloud_playback_disabled"),
    NOT_PUBLIC(403, "not_public"),
    NOT_FOUND(404, "not_found"),
    UNSUPPORTED_OPERATION(404, "unsupported_operation"),
    CONFLICT(409, "conflict"),
    QUOTA_EXCEEDED(409, "quota_exceeded"),
    GONE(410, "gone"),
    UNSUPPORTED_FORMAT(415, "unsupported_format"),
    RANGE_NOT_SATISFIABLE(416, "range_not_satisfiable"),
    RATE_LIMITED(429, "rate_limited"),
    PROTOCOL_ERROR(502, "protocol_error"),
    UPSTREAM_UNAVAILABLE(503, "upstream_unavailable"),
    POOL_GC_BACKLOG(503, "pool_gc_backlog"),
    SECRET_KEY_UNAVAILABLE(503, "secret_key_unavailable"),
    TIMEOUT(504, "timeout");

    private final int httpStatus;
    private final String code;

    MusicErrorCode(int httpStatus, String code) {
        this.httpStatus = httpStatus;
        this.code = code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String code() {
        return code;
    }
}
