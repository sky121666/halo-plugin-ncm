package cn.sky.ncm.setting;

import static java.nio.charset.StandardCharsets.UTF_8;

import cn.sky.ncm.client.NcmHttp;
import cn.sky.ncm.client.NcmHttp.ProxySpec;
import cn.sky.ncm.security.SecretStore;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 校验代理地址和密钥引用，并迁移旧版本 URL 中的认证信息。 */
@Component
public class ProxySettings {

    static final String CONFIG = "plugin-ncm-configmap";
    private static final String GROUP = "advanced";
    private static final String PURPOSE = "proxy-credentials";
    private static final String MANAGED_PREFIX = "plugin-ncm-proxy-managed-";
    private static final Logger log = LoggerFactory.getLogger(ProxySettings.class);
    private static final Duration CACHE = Duration.ofSeconds(10);

    private record Selection(String address, String secret) {
    }

    private final ReactiveSettingFetcher fetcher;
    private final ReactiveExtensionClient client;
    private final SecretStore secrets;
    private final Mono<Optional<ProxySpec>> selection;
    private volatile String status = "";

    public ProxySettings(ReactiveSettingFetcher fetcher, ReactiveExtensionClient client, SecretStore secrets) {
        this.fetcher = fetcher;
        this.client = client;
        this.secrets = secrets;
        this.selection = Mono.defer(this::load)
            .doOnNext(spec -> status = spec.isPresent() ? "已配置" : "")
            .doOnError(error -> status = "配置无效")
            .cache(CACHE);
    }

    public Mono<Optional<ProxySpec>> current() {
        return selection;
    }

    public String status() {
        return status;
    }

    private Mono<Optional<ProxySpec>> load() {
        return fetcher.fetch(GROUP, AdvancedSetting.class)
            .defaultIfEmpty(AdvancedSetting.DEFAULT)
            .flatMap(setting -> prepare(clean(setting.proxy()), clean(setting.proxySecret())))
            .flatMap(this::resolve)
            .onErrorMap(error -> !(error instanceof ResponseStatusException),
                error -> invalid("无法读取网易云出站代理配置"));
    }

    private Mono<Selection> prepare(String address, String secret) {
        if (address.isEmpty()) {
            return Mono.just(new Selection(address, secret));
        }
        URI uri;
        try {
            uri = URI.create(address);
        } catch (IllegalArgumentException e) {
            return Mono.error(invalid("出站代理地址无效"));
        }
        if (uri.getRawUserInfo() == null) {
            return Mono.just(new Selection(address, secret));
        }
        return migrate(address, uri, secret);
    }

    private Mono<Optional<ProxySpec>> resolve(Selection selected) {
        if (selected.address().isEmpty() && selected.secret().isEmpty()) {
            return Mono.just(Optional.empty());
        }
        ProxySpec spec = NcmHttp.parse(selected.address());
        if (spec == null) {
            return Mono.error(invalid("请填写不含用户名和密码的 HTTP 或 SOCKS 代理地址"));
        }
        if (selected.secret().isEmpty()) {
            return Mono.just(Optional.of(spec));
        }
        return credentials(selected.secret())
            .map(values -> Optional.of(spec.authenticate(values.get("username"), values.get("password"))));
    }

    Mono<Map<String, String>> credentials(String name) {
        return client.fetch(Secret.class, name)
            .switchIfEmpty(Mono.error(invalid("找不到出站代理密钥")))
            .flatMap(secret -> {
                var labels = secret.getMetadata().getLabels();
                var owner = labels == null ? null : labels.get(SecretStore.LABEL_PLUGIN);
                var purpose = labels == null ? null : labels.get(SecretStore.LABEL_PURPOSE);
                if (SecretStore.owned(secret) && PURPOSE.equals(purpose)) {
                    return secrets.read(name, PURPOSE);
                }
                // 旧表单生成的专用 Secret 没有 purpose；已归属于其他插件或用途的密钥不可用。
                if (purpose == null && (SecretStore.owned(secret) || (owner == null && legacyProxySecret(secret)))) {
                    return Mono.just(data(secret));
                }
                return Mono.error(invalid("代理密钥不属于网抑云出站代理"));
            })
            .filter(values -> values.size() == 2 && !values.getOrDefault("username", "").isBlank()
                && !values.getOrDefault("password", "").isEmpty())
            .switchIfEmpty(Mono.error(invalid("出站代理请使用仅含 username 和 password 的专用 Secret")));
    }

    private Mono<Selection> migrate(String original, URI uri, String chosenSecret) {
        String endpoint = addressWithoutUserInfo(uri);
        if (NcmHttp.parse(endpoint) == null) {
            return Mono.error(invalid("旧代理地址无效，请在「网络与限流」检查代理地址"));
        }
        return config().flatMap(config -> {
            var group = advanced(config);
            if (!original.equals(clean(group.path("proxy").asText(""))) || !chosenSecret.equals(reference(group))) {
                return Mono.error(invalid("代理设置已变化，请重试"));
            }
            group.put("proxy", endpoint);
            return publish(config, group, chosenSecret, chosenSecret.isEmpty() ? inlineCredentials(uri) : null)
                .map(saved -> new Selection(endpoint, reference(advanced(saved))));
        });
    }

    static Map<String, String> inlineCredentials(URI uri) {
        var userInfo = uri.getRawUserInfo();
        if (userInfo != null) {
            var pair = userInfo.split(":", 2);
            if (pair.length == 2) {
                String user = UriUtils.decode(pair[0], UTF_8);
                String password = UriUtils.decode(pair[1], UTF_8);
                if (!user.isBlank() && !password.isEmpty()) return Map.of("username", user, "password", password);
            }
        }
        throw invalid("请在「网络与限流」重新填写代理账号和密码");
    }

    Mono<ConfigMap> config() {
        return client.fetch(ConfigMap.class, CONFIG).switchIfEmpty(Mono.error(invalid("网抑云配置资源尚未初始化")));
    }

    static ObjectNode advanced(ConfigMap config) {
        return VersionedSettingsStore.readGroup(config.getData(), GROUP, ObjectNode.class, JsonMapper.shared().createObjectNode());
    }

    static String reference(ObjectNode group) {
        return clean(group.path("proxySecret").asText(""));
    }

    /** 仅返回合法代理端点。畸形旧地址也可能含凭据，不能原样发给浏览器。 */
    static String displayAddress(String raw) {
        if (raw.isEmpty()) return "";
        try {
            var uri = URI.create(raw);
            String address = uri.getRawUserInfo() == null ? raw : addressWithoutUserInfo(uri);
            return NcmHttp.parse(address) == null ? "" : address;
        } catch (IllegalArgumentException | ResponseStatusException ignored) {
            return "";
        }
    }

    /** 先写独立 Secret，再按读取时的资源版本发布引用。调用方只能保留当前引用或清空它。 */
    Mono<ConfigMap> publish(ConfigMap config, ObjectNode group, String keep, Map<String, String> replacement) {
        String previous = reference(advanced(config));
        String target = replacement == null ? keep : MANAGED_PREFIX + UUID.randomUUID();
        group.put("proxySecret", target);
        var data = config.getData() == null ? new LinkedHashMap<String, String>() : new LinkedHashMap<>(config.getData());
        data.put(GROUP, group.toString());
        config.setData(data);
        SettingsRevision.markEdited(config);

        Mono<ConfigMap> update = Mono.defer(() -> client.update(config));
        if (replacement != null) {
            update = secrets.write(target, PURPOSE, "网易云出站代理", replacement).then(update)
                .onErrorResume(error -> config()
                    .doOnError(unavailable -> log.warn("[ncm] 无法确认出站代理密钥 {} 的引用，已保留密钥", target))
                    .flatMap(latest -> target.equals(reference(advanced(latest)))
                        ? Mono.just(latest) : discardManaged(target).then(Mono.error(error))));
        }
        if (!previous.equals(target) && previous.startsWith(MANAGED_PREFIX)) {
            update = update.flatMap(saved -> discardManaged(previous).thenReturn(saved));
        }
        // 一旦开始写入，即使浏览器断开也要完成发布或失败清理。
        return update.cache();
    }

    private Mono<Void> discardManaged(String name) {
        return secrets.delete(name, PURPOSE).onErrorResume(error -> {
            log.warn("[ncm] 未能清理已脱离配置的出站代理密钥 {}", name);
            return Mono.empty();
        });
    }

    private static String addressWithoutUserInfo(URI uri) {
        try {
            return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(),
                uri.getQuery(), uri.getFragment()).toString();
        } catch (URISyntaxException e) {
            throw invalid("旧代理地址无效，请在「网络与限流」检查代理地址");
        }
    }

    private static Map<String, String> data(Secret secret) {
        Map<String, String> values = new LinkedHashMap<>();
        if (secret.getData() != null) {
            secret.getData().forEach((k, v) -> {
                if (v != null) {
                    values.put(k, new String(v, UTF_8));
                }
            });
        }
        if (secret.getStringData() != null) {
            values.putAll(secret.getStringData());
        }
        return values;
    }

    private static boolean legacyProxySecret(Secret secret) {
        String name = secret.getMetadata() == null ? null : secret.getMetadata().getName();
        return name != null && name.startsWith("plugin-ncm-proxy-");
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
}
