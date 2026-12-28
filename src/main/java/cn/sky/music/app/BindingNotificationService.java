package cn.sky.music.app;

import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.spi.MusicProvider;
import jakarta.annotation.PostConstruct;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;

/**
 * 链接 Halo 原生「消息」与「通知」系统的绑定失效提醒服务。
 * <p>
 * 仅在绑定状态首次从 {@code ACTIVE} 跃迁为 {@code REBIND_REQUIRED} 时发送，
 * 且通知载荷严格不包含任何 Cookie、Token 或 Secret 原文。
 */
@Component
public class BindingNotificationService {

    private static final Logger log = LoggerFactory.getLogger(BindingNotificationService.class);

    public static final String REASON_TYPE_BINDING_EXPIRED = "plugin-ncm-binding-expired";

    private static final DateTimeFormatter TIME_FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z", Locale.CHINA).withZone(ZoneId.systemDefault());

    private final NotificationCenter notificationCenter;
    private final NotificationReasonEmitter reasonEmitter;
    private final ExternalUrlSupplier externalUrl;
    private final ReactiveExtensionClient client;
    private final MusicProvider.MusicClock clock;
    private final MusicSettings settings;

    @Autowired
    public BindingNotificationService(
        ObjectProvider<NotificationCenter> notificationCenterProvider,
        ObjectProvider<NotificationReasonEmitter> reasonEmitterProvider,
        ObjectProvider<ExternalUrlSupplier> externalUrlProvider,
        ReactiveExtensionClient client,
        MusicProvider.MusicClock clock,
        ObjectProvider<MusicSettings> settingsProvider
    ) {
        this(
            notificationCenterProvider == null ? null : notificationCenterProvider.getIfAvailable(),
            reasonEmitterProvider == null ? null : reasonEmitterProvider.getIfAvailable(),
            externalUrlProvider == null ? null : externalUrlProvider.getIfAvailable(),
            client,
            clock,
            settingsProvider == null ? null : settingsProvider.getIfAvailable()
        );
    }

    public BindingNotificationService(
        NotificationCenter notificationCenter,
        NotificationReasonEmitter reasonEmitter,
        ExternalUrlSupplier externalUrl,
        ReactiveExtensionClient client,
        MusicProvider.MusicClock clock
    ) {
        this(notificationCenter, reasonEmitter, externalUrl, client, clock, new MusicSettings(null));
    }

    public BindingNotificationService(
        NotificationCenter notificationCenter,
        NotificationReasonEmitter reasonEmitter,
        ExternalUrlSupplier externalUrl,
        ReactiveExtensionClient client,
        MusicProvider.MusicClock clock,
        MusicSettings settings
    ) {
        this.notificationCenter = notificationCenter;
        this.reasonEmitter = reasonEmitter;
        this.externalUrl = externalUrl;
        this.client = client;
        this.clock = clock;
        this.settings = settings == null ? new MusicSettings(null) : settings;
    }

    @PostConstruct
    void logWiringStatus() {
        if (isAvailable()) {
            log.info("[music-v1] 绑定失效通知服务已就绪（NotificationCenter + NotificationReasonEmitter）");
        } else {
            log.warn("[music-v1] 绑定失效通知服务降级：notificationCenter={}, reasonEmitter={}",
                notificationCenter != null, reasonEmitter != null);
        }
    }

    public boolean isAvailable() {
        return notificationCenter != null && reasonEmitter != null;
    }

    public Mono<Boolean> isExpiryNotificationsEnabled() {
        return settings.notifications().map(MusicSettings.Notifications::expiryNotificationsEnabled);
    }

    public Mono<Void> ensureSubscribed(String username) {
        if (notificationCenter == null || username == null || username.isBlank()) {
            return Mono.empty();
        }
        String trimmed = username.trim();
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(trimmed);
        var reason = new Subscription.InterestReason();
        reason.setReasonType(REASON_TYPE_BINDING_EXPIRED);
        reason.setExpression("props.recipient == '" + escapeSpel(trimmed) + "'");
        Subscription.InterestReason.ensureSubjectHasValue(reason);
        return notificationCenter.subscribe(subscriber, reason)
            .then()
            .onErrorResume(err -> {
                log.warn("[music-v1] Failed to subscribe binding-expired notification for {} ({})",
                    trimmed, err.getClass().getSimpleName());
                return Mono.empty();
            });
    }

    public Mono<Void> notifyBindingExpired(
        MusicProvider provider,
        String ownerKey,
        ProviderAccountPool.Binding binding
    ) {
        if (notificationCenter == null || reasonEmitter == null || provider == null
            || ownerKey == null || ownerKey.isBlank() || binding == null) {
            return Mono.empty();
        }
        String username = usernameFromOwnerKey(ownerKey);
        if (username == null || username.isBlank() || client == null) {
            return Mono.empty();
        }
        return isExpiryNotificationsEnabled()
            .filter(Boolean::booleanValue)
            .flatMap(ignored -> client.fetch(User.class, username))
            .filter(user -> matchesActiveOwner(user, ownerKey))
            .flatMap(user -> {
                var desc = provider.descriptor();
                String providerId = desc.id();
                String providerName = desc.displayName();
                String reconnectUrl = buildReconnectUrl(providerId);
                String accountDisplay = resolveAccountDisplay(binding);
                String authMethodLabel = authMethodLabel(binding.getAuthFlowId());
                boolean hasCookieFlow = desc.authFlows().stream()
                    .anyMatch(flow -> flow.kind() == MusicProvider.AuthFlowKind.COOKIE);
                String actionHint = hasCookieFlow
                    ? "请前往个人中心重新导入新的 Cookie，或换用扫码等方式重新连接。"
                    : "请前往个人中心重新连接该音乐账号。";
                String detectedAt = TIME_FORMAT.format(clock.now());

                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("recipient", username);
                attrs.put("providerId", providerId);
                attrs.put("providerName", providerName);
                attrs.put("accountDisplay", accountDisplay);
                attrs.put("authMethodLabel", authMethodLabel);
                attrs.put("actionHint", actionHint);
                attrs.put("detectedAt", detectedAt);
                attrs.put("reconnectUrl", reconnectUrl);

                Reason.Subject subject = Reason.Subject.builder()
                    .apiVersion(ProviderAccountPool.GROUP + "/" + ProviderAccountPool.VERSION)
                    .kind("ProviderAccountPool")
                    .name(ProviderAccountPool.poolName(providerId))
                    .title(providerName + " 账号绑定")
                    .url(reconnectUrl)
                    .build();

                return ensureSubscribed(username)
                    .then(reasonEmitter.emit(REASON_TYPE_BINDING_EXPIRED, builder -> builder
                        .author(UserIdentity.of(username))
                        .subject(subject)
                        .attributes(attrs)));
            })
            .onErrorResume(err -> {
                log.warn("[music-v1] Failed to emit binding-expired notification for {} ({})",
                    provider.descriptor().id(), err.getClass().getSimpleName());
                return Mono.empty();
            });
    }

    /** 仅向当前管理员自己发送一条自检通知，用于验证 Halo 站内消息与外部邮件渠道。 */
    public Mono<Boolean> sendTestNotification(String username, String ownerKey) {
        if (notificationCenter == null || reasonEmitter == null || client == null
            || username == null || username.isBlank() || ownerKey == null || ownerKey.isBlank()) {
            return Mono.just(false);
        }
        String trimmed = username.trim();
        return client.fetch(User.class, trimmed)
            .filter(user -> matchesActiveOwner(user, ownerKey))
            .flatMap(user -> {
                String reconnectUrl = buildReconnectUrl("netease");
                Map<String, Object> attrs = new LinkedHashMap<>();
                attrs.put("recipient", trimmed);
                attrs.put("providerId", "netease");
                attrs.put("providerName", "网抑云（测试通知）");
                attrs.put("accountDisplay", trimmed);
                attrs.put("authMethodLabel", "通知渠道自检");
                attrs.put("actionHint", "这是一条来自管理台的测试通知；收到本条站内消息或邮件即表示失效提醒渠道已通畅。");
                attrs.put("detectedAt", TIME_FORMAT.format(clock.now()));
                attrs.put("reconnectUrl", reconnectUrl);

                Reason.Subject subject = Reason.Subject.builder()
                    .apiVersion(ProviderAccountPool.GROUP + "/" + ProviderAccountPool.VERSION)
                    .kind("ProviderAccountPool")
                    .name(ProviderAccountPool.poolName("netease"))
                    .title("网抑云通知渠道自检")
                    .url(reconnectUrl)
                    .build();

                return ensureSubscribed(trimmed)
                    .then(reasonEmitter.emit(REASON_TYPE_BINDING_EXPIRED, builder -> builder
                        .author(UserIdentity.of(trimmed))
                        .subject(subject)
                        .attributes(attrs)))
                    .thenReturn(true);
            })
            .defaultIfEmpty(false)
            .onErrorResume(err -> {
                log.warn("[music-v1] Failed to emit test notification for {} ({})",
                    trimmed, err.getClass().getSimpleName());
                return Mono.just(false);
            });
    }

    static String usernameFromOwnerKey(String ownerKey) {
        if (ownerKey == null) return null;
        int sep = ownerKey.indexOf('#');
        String name = sep > 0 ? ownerKey.substring(0, sep) : ownerKey;
        return name.isBlank() ? null : name.trim();
    }

    private static boolean matchesActiveOwner(User user, String ownerKey) {
        if (user == null || user.getMetadata() == null || user.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        if (user.getSpec() != null && Boolean.TRUE.equals(user.getSpec().getDisabled())) {
            return false;
        }
        try {
            return AccountPoolService.deriveOwnerKey(user).equals(ownerKey);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private String buildReconnectUrl(String providerId) {
        String path = "/uc/music?provider=" + URLEncoder.encode(providerId, StandardCharsets.UTF_8);
        if (externalUrl == null) {
            return path;
        }
        try {
            var raw = externalUrl.getRaw();
            if (raw == null) return path;
            String base = raw.toString();
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            return base.isEmpty() ? path : base + path;
        } catch (RuntimeException ignored) {
            return path;
        }
    }

    private static String resolveAccountDisplay(ProviderAccountPool.Binding binding) {
        var profile = binding.getProfile();
        if (profile != null && profile.getNickname() != null && !profile.getNickname().isBlank()) {
            return profile.getNickname().trim();
        }
        if (binding.getAccountId() != null && !binding.getAccountId().isBlank()) {
            return binding.getAccountId().trim();
        }
        return "已绑定账号";
    }

    private static String authMethodLabel(String authFlowId) {
        if (authFlowId == null || authFlowId.isBlank()) {
            return "账号绑定";
        }
        return switch (authFlowId.trim().toLowerCase(Locale.ROOT)) {
            case "cookie" -> "Cookie 导入";
            case "qr" -> "扫码登录";
            case "qqmusic" -> "QQ 音乐扫码";
            case "qq" -> "手机 QQ 扫码";
            case "wechat" -> "微信扫码";
            case "ptlogin" -> "QQ 网页扫码";
            case "sms" -> "短信验证码";
            case "password" -> "密码登录";
            case "apikey" -> "API Key";
            default -> authFlowId.trim();
        };
    }

    private static String escapeSpel(String value) {
        return value.replace("'", "''");
    }
}
