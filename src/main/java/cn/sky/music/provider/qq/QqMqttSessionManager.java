package cn.sky.music.provider.qq;

import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.model.AuthModels.AuthPollResult;
import cn.sky.music.spi.model.AuthModels.PollState;
import java.io.Closeable;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单节点 MQTT-over-WebSocket 扫码会话状态机（持有节点不可转让，{@code slotDeadline} 即硬终止期限）。
 * <p>
 * 支持：幂等去重回调、断连标记（提示用户显式重选通道，不静默跨通道切换非等价身份）、
 * 过期清理与关闭资源释放（{@link #closeAll()}）。
 */
public class QqMqttSessionManager implements Closeable {

    private final MusicClock clock;
    private final Map<SessionKey, LiveSession> sessions = new ConcurrentHashMap<>();

    private record SessionKey(String reservationId, String qrKey) {
    }

    public static final class LiveSession {
        private final SessionKey sessionKey;
        private final String flowId;
        private final Instant deadline;
        private final Runnable onClose;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile AuthPollResult latest;
        private volatile boolean terminal;

        private LiveSession(SessionKey sessionKey, String flowId, Instant deadline, Runnable onClose) {
            this.sessionKey = sessionKey;
            this.flowId = flowId;
            this.deadline = deadline;
            this.onClose = onClose;
            this.latest = new AuthPollResult(PollState.WAITING, "0", null, null,
                "等待扫码", null, null, false, Map.of(), Map.of());
        }

        public String flowId() {
            return flowId;
        }

        public Instant deadline() {
            return deadline;
        }

        public boolean isClosed() {
            return closed.get();
        }

        /** 幂等接收事件：已进入终态（CONFIRMED / EXPIRED / REJECTED）后忽略重复或乱序回调。 */
        public synchronized boolean accept(AuthPollResult next) {
            if (terminal || closed.get()) {
                return false;
            }
            this.latest = next;
            if (next.state() == PollState.CONFIRMED
                || next.state() == PollState.EXPIRED
                || next.state() == PollState.REJECTED) {
                this.terminal = true;
                closeInternal();
            }
            return true;
        }

        /** 处理底层 WebSocket 意外断连：若尚未进入终态，标记 {@code CHANNEL_UNAVAILABLE} 并建议显式重选通道。 */
        public synchronized void onDisconnect(String reason) {
            if (terminal || closed.get()) {
                closeInternal();
                return;
            }
            this.terminal = true;
            this.latest = new AuthPollResult(
                PollState.CHANNEL_UNAVAILABLE,
                "ws_closed",
                "mqtt_disconnected",
                "WebSocket 扫码通道已断开，请重新选择登录通道并刷新二维码",
                reason == null ? "MQTT connection closed" : reason,
                null,
                null,
                true,
                Map.of(),
                Map.of());
            closeInternal();
        }

        public AuthPollResult snapshot(Instant now) {
            if (!terminal && !now.isBefore(deadline)) {
                accept(new AuthPollResult(PollState.EXPIRED, "timeout", "qr_expired",
                    "二维码已过期，请重新发起", "QR session expired", null, null, false, Map.of(), Map.of()));
            }
            return latest;
        }

        synchronized void closeInternal() {
            if (closed.compareAndSet(false, true) && onClose != null) {
                try {
                    onClose.run();
                } catch (RuntimeException ignored) {
                    // Best-effort socket shutdown
                }
            }
        }
    }

    public QqMqttSessionManager(MusicClock clock) {
        this.clock = clock;
    }

    public LiveSession register(String sessionKey, String flowId, Instant deadline, Runnable onClose) {
        return register(null, sessionKey, flowId, deadline, onClose);
    }

    LiveSession register(String reservationId, String qrKey, String flowId, Instant deadline, Runnable onClose) {
        var key = new SessionKey(reservationId, qrKey);
        LiveSession session = new LiveSession(key, flowId, deadline, onClose);
        LiveSession prev = sessions.put(key, session);
        if (prev != null) {
            prev.closeInternal();
        }
        return session;
    }

    public Optional<LiveSession> find(String sessionKey) {
        return find(null, sessionKey);
    }

    Optional<LiveSession> find(String reservationId, String qrKey) {
        return Optional.ofNullable(sessions.get(new SessionKey(reservationId, qrKey)));
    }

    public void closeSession(String sessionKey) {
        LiveSession s = sessions.remove(new SessionKey(null, sessionKey));
        if (s != null) {
            s.closeInternal();
        }
    }

    void closeSession(LiveSession session) {
        if (sessions.remove(session.sessionKey, session)) {
            session.closeInternal();
        }
    }

    public int purgeExpired() {
        Instant now = clock.now();
        int removed = 0;
        for (var e : sessions.entrySet()) {
            LiveSession s = e.getValue();
            if (!now.isBefore(s.deadline())) {
                s.snapshot(now);
                if (sessions.remove(e.getKey(), s)) {
                    s.closeInternal();
                    removed++;
                }
            }
        }
        return removed;
    }

    public int activeCount() {
        return sessions.size();
    }

    public void closeAll() {
        for (LiveSession session : sessions.values()) {
            closeSession(session);
        }
    }

    @Override
    public void close() {
        closeAll();
    }
}
