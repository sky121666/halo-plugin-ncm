package cn.sky.music.provider.qq;

import cn.sky.music.spi.MusicProvider.MusicClock;
import cn.sky.music.spi.MusicProvider.SafeHttpClient;
import cn.sky.music.spi.model.AuthModels.AuthPollResult;
import cn.sky.music.spi.model.AuthModels.PollState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 零依赖 MQTT 5.0-over-WebSocket 客户端（基于 JDK 21 {@link java.net.http.WebSocket}）。
 * <p>
 * 对应 {@code qq-music-api@v3.3.9}（MIT）{@code mqtt.ts} 握手与监听流程：
 * <ol>
 *   <li>连接 {@code wss://mu.y.qq.com/ws/handshake}（子协议 {@code mqtt}），发送 {@code CONNECT}；</li>
 *   <li>处理 {@code CONNACK} 理由码 {@code 0x9C/0x9D}（严格限制在 {@code mu.y.qq.com} 路径段内重定向，最多 3 跳）；</li>
 *   <li>发送 {@code SUBSCRIBE} 并等待 {@code SUBACK} 就绪后才开始暴露二维码状态（防单播事件丢失）；</li>
 *   <li>每 30 秒发送 {@code PINGREQ} 保活，QoS 1 消息自动回 {@code PUBACK}；</li>
 *   <li>到达终态 / 断连 / {@code slotDeadline} / 停止插件时立即关闭底层 socket 与调度器。</li>
 * </ol>
 */
public final class QqMqttClient {

    private static final int MAX_REDIRECTS = 3;
    private static final long HANDSHAKE_TIMEOUT_MS = 20_000L;
    private static final long KEEPALIVE_INTERVAL_MS = 30_000L;
    private static final Pattern SAFE_SERVER_REF = Pattern.compile("^[A-Za-z0-9._:-]{1,128}$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 可注入的底层二进制 WebSocket 端口（生产使用 JDK 21 {@link #jdkTransport()}，测试使用内存桩）。 */
    public interface MqttSocket {
        void send(byte[] data);

        void close();
    }

    public interface MqttSocketListener {
        void onBinary(byte[] chunk);

        void onError(Throwable error);

        void onClose(String reason);
    }

    @FunctionalInterface
    public interface MqttTransport {
        CompletableFuture<MqttSocket> connect(String wssUrl, String subprotocol, MqttSocketListener listener);
    }

    private final MqttTransport transport;
    private final ScheduledExecutorService scheduler;
    private final MusicClock clock;

    public QqMqttClient(MqttTransport transport, MusicClock clock) {
        this.transport = transport;
        this.clock = clock;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "music-qq-mqtt");
            t.setDaemon(true);
            return t;
        });
    }

    public static MqttTransport jdkTransport() {
        return jdkTransport((Supplier<SafeHttpClient.ProxySpec>) null);
    }

    public static MqttTransport jdkTransport(SafeHttpClient http) {
        if (http == null) {
            return jdkTransport((Supplier<SafeHttpClient.ProxySpec>) null);
        }
        return jdkTransport(() -> {
            try {
                return http.outboundProxy()
                    .timeout(Duration.ofSeconds(2))
                    .onErrorComplete()
                    .block();
            } catch (RuntimeException ignored) {
                return null;
            }
        });
    }

    static MqttTransport jdkTransport(Supplier<SafeHttpClient.ProxySpec> proxySupplier) {
        return new JdkMqttTransport(proxySupplier);
    }

    private static final class JdkMqttTransport implements MqttTransport, AutoCloseable {
        private final Supplier<SafeHttpClient.ProxySpec> proxySupplier;
        private volatile boolean closed;
        private SafeHttpClient.ProxySpec currentProxy;
        private HttpClient currentClient;

        private JdkMqttTransport(Supplier<SafeHttpClient.ProxySpec> proxySupplier) {
            this.proxySupplier = proxySupplier;
        }

        private synchronized HttpClient activeClient() {
            if (closed) {
                throw new IllegalStateException("MQTT transport has been shut down");
            }
            SafeHttpClient.ProxySpec desired = normalizeProxy(proxySupplier == null ? null : proxySupplier.get());
            if (currentClient != null && Objects.equals(currentProxy, desired)) {
                return currentClient;
            }
            HttpClient previous = currentClient;
            currentClient = buildHttpClient(desired);
            currentProxy = desired;
            if (previous != null) {
                closeHttpClient(previous);
            }
            return currentClient;
        }

        @Override
        public CompletableFuture<MqttSocket> connect(String wssUrl, String subprotocol, MqttSocketListener listener) {
            HttpClient client = activeClient();
            ByteArrayOutputStream fragment = new ByteArrayOutputStream();
            WebSocket.Listener wsListener = new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
                    byte[] bytes = new byte[data.remaining()];
                    data.get(bytes);
                    synchronized (fragment) {
                        fragment.writeBytes(bytes);
                        if (last) {
                            byte[] full = fragment.toByteArray();
                            fragment.reset();
                            listener.onBinary(full);
                        }
                    }
                    webSocket.request(1);
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                    listener.onClose("WS closed " + statusCode + (reason == null || reason.isBlank() ? "" : ": " + reason));
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    listener.onError(error);
                }
            };
            return client.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .subprotocols(subprotocol)
                .buildAsync(URI.create(wssUrl), wsListener)
                .thenApply(ws -> new MqttSocket() {
                    private final AtomicBoolean socketClosed = new AtomicBoolean(false);
                    private final Object sendLock = new Object();
                    private CompletableFuture<?> sendChain = CompletableFuture.completedFuture(null);

                    @Override
                    public void send(byte[] data) {
                        synchronized (sendLock) {
                            if (socketClosed.get()) return;
                            ByteBuffer buf = ByteBuffer.wrap(data);
                            sendChain = sendChain.handle((ignored, err) -> null)
                                .thenCompose(ignored -> socketClosed.get()
                                    ? CompletableFuture.completedFuture(null)
                                    : ws.sendBinary(buf, true));
                        }
                    }

                    @Override
                    public void close() {
                        if (socketClosed.compareAndSet(false, true)) {
                            synchronized (sendLock) {
                                sendChain = sendChain.handle((ignored, err) -> null)
                                    .thenCompose(ignored -> {
                                        try {
                                            return ws.sendBinary(
                                                ByteBuffer.wrap(QqMqttCodec.buildDisconnectPacket(0x00)), true);
                                        } catch (RuntimeException ignoredEx) {
                                            return CompletableFuture.completedFuture(null);
                                        }
                                    })
                                    .handle((ignored, err) -> null)
                                    .thenCompose(ignored -> {
                                        try {
                                            return ws.sendClose(WebSocket.NORMAL_CLOSURE, "done")
                                                .whenComplete((sent, error) -> {
                                                    if (error != null) ws.abort();
                                                });
                                        } catch (RuntimeException ignoredEx) {
                                            ws.abort();
                                            return CompletableFuture.completedFuture(null);
                                        }
                                    });
                            }
                        }
                    }
                });
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (currentClient != null) {
                closeHttpClient(currentClient);
                currentClient = null;
                currentProxy = null;
            }
        }

        private static SafeHttpClient.ProxySpec normalizeProxy(SafeHttpClient.ProxySpec raw) {
            if (raw == null || raw.isBlank()) return null;
            try {
                URI uri = URI.create(raw.url());
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                // JDK HttpClient WebSocket supports HTTP/HTTPS CONNECT proxies; fall back to direct for unsupported schemes.
                if (!"http".equals(scheme) && !"https".equals(scheme)) {
                    return null;
                }
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    return null;
                }
                return raw;
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }

        private static HttpClient buildHttpClient(SafeHttpClient.ProxySpec proxy) {
            HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15));
            if (proxy != null) {
                URI uri = URI.create(proxy.url());
                int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
                builder.proxy(ProxySelector.of(InetSocketAddress.createUnresolved(uri.getHost(), port)));
                if (!proxy.username().isEmpty() || !proxy.password().isEmpty()) {
                    String user = proxy.username();
                    char[] pass = proxy.password().toCharArray();
                    builder.authenticator(new Authenticator() {
                        @Override
                        protected PasswordAuthentication getPasswordAuthentication() {
                            if (getRequestorType() == RequestorType.PROXY) {
                                return new PasswordAuthentication(user, pass);
                            }
                            return null;
                        }
                    });
                }
            }
            return builder.build();
        }

        private static void closeHttpClient(HttpClient client) {
            try {
                client.shutdownNow();
            } catch (RuntimeException ignored) {
                // ignore
            }
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // ignore
            }
        }
    }

    /** 在固定主机 {@code mu.y.qq.com} 内安全拼接 {@code serverReference} 重定向路径。 */
    public static String redirectPath(String currentPath, String serverReference) {
        if (serverReference == null || !SAFE_SERVER_REF.matcher(serverReference).matches()
            || serverReference.contains("..")) {
            throw new IllegalArgumentException("Unsafe MQTT serverReference rejected");
        }
        String trimmed = currentPath.endsWith("/") ? currentPath.substring(0, currentPath.length() - 1) : currentPath;
        int lastSlash = trimmed.lastIndexOf('/');
        String lastSeg = lastSlash >= 0 ? trimmed.substring(lastSlash + 1) : trimmed;
        if (lastSeg.contains(":")) {
            return (lastSlash >= 0 ? trimmed.substring(0, lastSlash + 1) : "/") + serverReference;
        }
        return trimmed + "/" + serverReference;
    }

    /**
     * 异步发起 MQTT 握手并绑定到 {@link QqMqttSessionManager.LiveSession}。
     * 返回的 {@link CompletableFuture} 在收到 {@code SUBACK} 时完成，握手失败时异常完成。
     */
    public CompletableFuture<Runnable> startListener(
        String qrcodeId,
        String clientId,
        QqMqttSessionManager.LiveSession session,
        Instant deadline,
        Consumer<Runnable> pendingCancellation
    ) {
        CompletableFuture<Runnable> ready = new CompletableFuture<>();
        Thread worker = Thread.ofVirtual().name("qq-mqtt-login").unstarted(() -> {
            MqttSocket activeSocket = null;
            ScheduledFuture<?> pingFuture = null;
            AtomicBoolean stopped = new AtomicBoolean(false);
            try {
                Connected conn = connectWithRedirects(qrcodeId, clientId, session);
                activeSocket = conn.socket();
                final MqttSocket sock = activeSocket;
                Runnable stopper = () -> {
                    if (stopped.compareAndSet(false, true)) {
                        sock.close();
                    }
                };
                if (session.isClosed()) {
                    stopper.run();
                    ready.complete(stopper);
                    return;
                }

                pingFuture = scheduler.scheduleAtFixedRate(() -> {
                    if (!stopped.get() && !session.isClosed()) {
                        try {
                            sock.send(QqMqttCodec.buildPingReqPacket());
                        } catch (RuntimeException ex) {
                            stopped.set(true);
                        }
                    }
                }, KEEPALIVE_INTERVAL_MS, KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS);

                sock.send(QqMqttCodec.buildSubscribePacket(qrcodeId));
                awaitSubAck(sock, conn.queue(), session);
                ready.complete(stopper);

                while (!stopped.get() && !session.isClosed()) {
                    long remainMs = Duration.between(clock.now(), deadline).toMillis();
                    if (remainMs <= 0) {
                        session.accept(new AuthPollResult(PollState.EXPIRED, "timeout", "qr_expired",
                            "二维码已过期，请重新发起", "QR session expired", null, null, false, Map.of(), Map.of()));
                        break;
                    }
                    PacketItem item = conn.queue().poll(Math.min(remainMs, 5_000L), TimeUnit.MILLISECONDS);
                    if (item == null) continue;
                    if (item.error() != null) {
                        session.onDisconnect(item.error());
                        break;
                    }
                    byte[] pkt = item.packet();
                    int type = pkt[0] & 0xF0;
                    if (type == (QqMqttCodec.TYPE_PUBLISH_MASK & 0xF0)) {
                        handlePublish(sock, pkt, session);
                    } else if (type == (QqMqttCodec.TYPE_DISCONNECT & 0xF0)) {
                        session.onDisconnect("MQTT server sent DISCONNECT");
                        break;
                    }
                }
            } catch (Exception ex) {
                if (!ready.isDone()) {
                    ready.completeExceptionally(ex);
                }
                session.onDisconnect(ex.getMessage());
            } finally {
                stopped.set(true);
                if (pingFuture != null) pingFuture.cancel(false);
                if (activeSocket != null) {
                    try {
                        activeSocket.close();
                    } catch (RuntimeException ignored) {
                        // ignore
                    }
                }
            }
        });
        pendingCancellation.accept(worker::interrupt);
        if (session.isClosed()) {
            ready.completeExceptionally(new IllegalStateException("MQTT session closed"));
            return ready;
        }
        worker.start();
        return ready.whenComplete((r, err) -> {
            if (err != null) {
                worker.interrupt();
            }
        });
    }

    public void shutdown() {
        scheduler.shutdownNow();
        if (transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // ignore close errors on shutdown
            }
        }
    }

    private Connected connectWithRedirects(String qrcodeId, String clientId, QqMqttSessionManager.LiveSession session) throws Exception {
        String path = QqMqttCodec.MQTT_INITIAL_PATH;
        for (int redirect = 0; redirect <= MAX_REDIRECTS; redirect++) {
            if (session.isClosed()) throw new IllegalStateException("MQTT session closed");
            PacketBufferQueue pq = new PacketBufferQueue();
            String url = "wss://" + QqMqttCodec.MQTT_HOST + path;
            var opening = transport.connect(url, QqMqttCodec.MQTT_SUBPROTOCOL, pq);
            MqttSocket socket;
            try {
                socket = opening.get(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException | TimeoutException error) {
                opening.thenAccept(MqttSocket::close);
                throw error;
            }
            boolean accepted = false;
            try {
                if (session.isClosed()) throw new IllegalStateException("MQTT session closed");
                socket.send(QqMqttCodec.buildConnectPacket(clientId, qrcodeId));
                PacketItem item = pq.queue().poll(HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (item == null) throw new IllegalStateException("MQTT CONNACK timeout");
                if (item.error() != null) throw new IllegalStateException("MQTT CONNACK failed: " + item.error());
                var ack = QqMqttCodec.parseConnAck(item.packet());
                if (ack.reasonCode() == 0x00) {
                    accepted = true;
                    return new Connected(socket, pq.queue());
                }
                String ref = ack.properties().serverReference();
                if ((ack.reasonCode() != 0x9C && ack.reasonCode() != 0x9D) || ref == null || redirect == MAX_REDIRECTS) {
                    throw new IllegalStateException("MQTT CONNACK rejected: 0x" + Integer.toHexString(ack.reasonCode()));
                }
                path = redirectPath(path, ref);
            } finally {
                if (!accepted) socket.close();
            }
        }
        throw new IllegalStateException("MQTT redirect limit exceeded");
    }

    private void awaitSubAck(MqttSocket sock, BlockingQueue<PacketItem> queue, QqMqttSessionManager.LiveSession session)
        throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HANDSHAKE_TIMEOUT_MS);
        while (true) {
            long waitMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (waitMs <= 0) throw new IllegalStateException("MQTT SUBACK timeout");
            PacketItem item = queue.poll(waitMs, TimeUnit.MILLISECONDS);
            if (item == null) throw new IllegalStateException("MQTT SUBACK timeout");
            if (item.error() != null) throw new IllegalStateException("MQTT SUBACK error: " + item.error());
            byte[] pkt = item.packet();
            int type = pkt[0] & 0xF0;
            if (type == (QqMqttCodec.TYPE_SUBACK & 0xF0)) {
                int reason = pkt[pkt.length - 1] & 0xFF;
                if (reason >= 0x80) {
                    throw new IllegalStateException("MQTT SUBACK rejected: 0x" + Integer.toHexString(reason));
                }
                return;
            }
            if (type == (QqMqttCodec.TYPE_PUBLISH_MASK & 0xF0)) {
                handlePublish(sock, pkt, session);
            }
        }
    }

    static void handlePublish(MqttSocket sock, byte[] packet, QqMqttSessionManager.LiveSession session) {
        var pub = QqMqttCodec.parsePublish(packet);
        if (pub.qos() == 1 && pub.packetId() > 0) {
            sock.send(QqMqttCodec.buildPubAckPacket(pub.packetId()));
        }
        String eventType = pub.properties().userProperties().getOrDefault("type", "");
        String raw = pub.payloadUtf8();
        JsonNode payload = null;
        if (!raw.isBlank()) {
            try {
                payload = MAPPER.readTree(raw);
            } catch (Exception ignored) {
                // keep null payload
            }
        }
        AuthPollResult mapped = mapEvent(eventType, payload);
        if (mapped != null) {
            session.accept(mapped);
        }
    }

    static AuthPollResult mapEvent(String type, JsonNode payload) {
        String norm = type == null ? "" : type.trim();
        return switch (norm) {
            case "waiting" -> new AuthPollResult(PollState.WAITING, "waiting", null, null,
                "等待扫码", null, null, false, Map.of(), Map.of());
            case "scanned" -> new AuthPollResult(PollState.SCANNED, "scanned", null, null,
                "已扫码，请在手机端确认",
                payload == null ? null : textOrNull(payload, "nickname"),
                payload == null ? null : QqProvider.upgradeHttps(textOrNull(payload, "avatarUrl")),
                false, Map.of(), Map.of());
            case "needVerify", "verify" -> new AuthPollResult(PollState.SCANNED, norm, "second_factor",
                "请在手机端完成安全验证", "Verification required", null, null, false, Map.of(), Map.of());
            case "cookies", "confirmed" -> {
                Map<String, String> sessionPatch = new LinkedHashMap<>();
                if (payload != null) {
                    // 对齐 qq-music-api@3.3.9 qrService.ts:348：MQTT cookies 事件携带嵌套中间换票凭据
                    JsonNode nestedCookies = payload.path("cookies");
                    if (nestedCookies.isObject()) {
                        String musicid = cookieVal(nestedCookies, "qqmusic_uin");
                        String mqttToken = cookieVal(nestedCookies, "qqmusic_key");
                        String loginType = cookieVal(nestedCookies, "tmeLoginType");
                        if (musicid != null && !musicid.isBlank() && mqttToken != null && !mqttToken.isBlank()) {
                            sessionPatch.put("mqttUin", musicid);
                            sessionPatch.put("mqttToken", mqttToken);
                            if (loginType != null && !loginType.isBlank()) {
                                sessionPatch.put("mqttLoginType", loginType);
                            }
                        }
                    }
                    // 兼容扁平测试/直出载荷，但仍标记为待服务端核验/换票
                    if (!sessionPatch.containsKey("mqttToken")) {
                        String flatUin = firstText(payload, "uin", "musicid", "str_musicid");
                        String flatKey = firstText(payload, "musickey", "qm_keyst", "musicKey");
                        if (flatUin != null && flatKey != null) {
                            sessionPatch.put("mqttUin", flatUin);
                            sessionPatch.put("mqttToken", flatKey);
                            String lt = firstText(payload, "tmeLoginType", "loginType");
                            if (lt != null) sessionPatch.put("mqttLoginType", lt);
                        }
                    }
                    String nick = textOrNull(payload, "nickname");
                    if (nick != null) sessionPatch.put("nickname", nick);
                    String avatar = QqProvider.upgradeHttps(textOrNull(payload, "avatarUrl"));
                    if (avatar != null) sessionPatch.put("avatarUrl", avatar);
                }
                if (!sessionPatch.containsKey("mqttUin") || !sessionPatch.containsKey("mqttToken")) {
                    yield new AuthPollResult(PollState.REJECTED, norm, "missing_credential",
                        "QQ MQTT 扫码回包缺少有效凭据，请刷新二维码重试",
                        "MQTT cookies payload missing login credential",
                        null, null, false, Map.of(), Map.of());
                }
                yield new AuthPollResult(PollState.CONFIRMED, norm, null, null, "扫码确认成功，正在换取凭据",
                    sessionPatch.get("nickname"), sessionPatch.get("avatarUrl"),
                    false, Map.copyOf(sessionPatch), Map.of());
            }
            case "timeout" -> new AuthPollResult(PollState.EXPIRED, "timeout", "qr_expired",
                "二维码已过期，请刷新重试", "QR timeout", null, null, false, Map.of(), Map.of());
            case "canceled", "loginFailed" -> new AuthPollResult(PollState.REJECTED, norm, norm,
                "canceled".equals(norm) ? "已取消扫码" : "扫码登录失败，请重试", norm,
                null, null, false, Map.of(), Map.of());
            default -> null;
        };
    }

    private static String cookieVal(JsonNode cookiesObj, String key) {
        JsonNode entry = cookiesObj.get(key);
        if (entry == null || entry.isNull()) return null;
        if (entry.isObject()) {
            JsonNode v = entry.get("value");
            return (v == null || v.isNull()) ? null : v.asText();
        }
        return entry.asText();
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String k : keys) {
            String v = textOrNull(node, k);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String textOrNull(JsonNode node, String key) {
        JsonNode n = node.get(key);
        return (n == null || n.isNull() || n.isMissingNode()) ? null : n.asText();
    }

    private record Connected(MqttSocket socket, BlockingQueue<PacketItem> queue) {
    }

    private record PacketItem(byte[] packet, String error) {
    }

    private static final class PacketBufferQueue implements MqttSocketListener {
        private final BlockingQueue<PacketItem> queue = new LinkedBlockingQueue<>();
        private byte[] remainder = new byte[0];

        BlockingQueue<PacketItem> queue() {
            return queue;
        }

        @Override
        public synchronized void onBinary(byte[] chunk) {
            byte[] merged = new byte[remainder.length + chunk.length];
            System.arraycopy(remainder, 0, merged, 0, remainder.length);
            System.arraycopy(chunk, 0, merged, remainder.length, chunk.length);
            try {
                var split = QqMqttCodec.splitPackets(merged);
                this.remainder = split.remainder();
                for (byte[] p : split.packets()) {
                    queue.offer(new PacketItem(p, null));
                }
            } catch (RuntimeException ex) {
                queue.offer(new PacketItem(null, "Malformed MQTT frame: " + ex.getMessage()));
            }
        }

        @Override
        public void onError(Throwable error) {
            queue.offer(new PacketItem(null, error == null ? "MQTT transport error" : error.getMessage()));
        }

        @Override
        public void onClose(String reason) {
            queue.offer(new PacketItem(null, reason == null ? "MQTT socket closed" : reason));
        }
    }
}
