package cn.sky.music.spi.model;

import java.time.Instant;
import java.util.Map;

/**
 * 登录/绑号/续期协议模型（不含真实 Halo 池状态，纯由 {@code AuthCapability} 返回给 {@code core}）。
 */
public final class AuthModels {

    private AuthModels() {
    }

    public record AuthStartResult(
        String flowId,
        String qrKey,
        String qrUrl,
        String qrImageDataUrl,
        boolean smsSent,
        boolean immediateConfirmReady,
        Instant upstreamExpiresAt,
        Map<String, String> sessionState,
        String message
    ) {
        public AuthStartResult {
            sessionState = sessionState == null ? Map.of() : Map.copyOf(sessionState);
        }
    }

    public enum PollState {
        WAITING,
        SCANNED,
        CONFIRMED,
        EXPIRED,
        REJECTED,
        TRANSIENT_ERROR,
        CHANNEL_UNAVAILABLE
    }

    public record AuthPollResult(
        PollState state,
        String upstreamCode,
        String upstreamErrorKey,
        String failureHint,
        String message,
        String nickname,
        String avatarUrl,
        boolean switchChannelSuggested,
        Map<String, String> updatedSessionState,
        Map<String, String> credentialFields
    ) {
        public AuthPollResult {
            updatedSessionState = updatedSessionState == null ? Map.of() : Map.copyOf(updatedSessionState);
            credentialFields = credentialFields == null ? Map.of() : Map.copyOf(credentialFields);
        }
    }

    public record AuthConfirmResult(
        String accountId,
        MusicModels.UserProfile profile,
        Map<String, String> credentialFields,
        Map<String, String> deviceFields,
        boolean oneTimeRefreshToken,
        boolean supportsUpstreamRecovery,
        Instant credentialExpiresAt
    ) {
        public AuthConfirmResult {
            credentialFields = credentialFields == null ? Map.of() : Map.copyOf(credentialFields);
            deviceFields = deviceFields == null ? Map.of() : Map.copyOf(deviceFields);
        }
    }

    public record RefreshResult(
        boolean refreshed,
        boolean rebindRequired,
        Map<String, String> updatedCredentialFields,
        Instant nextExpiresAt,
        String message
    ) {
        public RefreshResult {
            updatedCredentialFields = updatedCredentialFields == null ? Map.of() : Map.copyOf(updatedCredentialFields);
        }
    }
}
