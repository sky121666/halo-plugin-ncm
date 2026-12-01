package cn.sky.ncm.setting;

import cn.sky.ncm.security.SecretStore;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 迁移独立设置，兼容原设置 API 的版本校验。配置与 Halo 设置表单共用。 */
final class VersionedSettingsStore<T> {

    static final String SETTINGS = "settings";
    static final String GROUP = "ncm-general";
    private static final JsonMapper JSON = JsonMapper.shared();

    record Snapshot<T>(Long revision, T settings) {}

    private final ReactiveExtensionClient client;
    private final ReactiveSettingFetcher fetcher;
    private final String legacyName;
    private final String purpose;
    private final String label;
    private final String section;
    private final Class<T> type;
    private final Function<JsonNode, T> decode;

    VersionedSettingsStore(ReactiveExtensionClient client, ReactiveSettingFetcher fetcher, String legacyName,
                           String purpose, String label, String section, Class<T> type, Function<JsonNode, T> decode) {
        this.client = client;
        this.fetcher = fetcher;
        this.legacyName = legacyName;
        this.purpose = purpose;
        this.label = label;
        this.section = section;
        this.type = type;
        this.decode = decode;
    }

    Mono<Void> initialize(Supplier<Mono<T>> fallback) {
        var marker = "ncm.halo.run/native-settings-" + section;
        return Mono.defer(() -> nativeConfig().flatMap(config -> {
            var metadata = config.getMetadata();
            var annotations = new LinkedHashMap<>(Objects.requireNonNullElse(metadata.getAnnotations(), Map.of()));
            if ("true".equals(annotations.get(marker))) {
                return Mono.empty();
            }
            var group = group(config);
            var write = group.has(section) ? Mono.just(group)
                : legacy().switchIfEmpty(Mono.defer(fallback)).map(settings -> {
                    var normalized = decode.apply(JSON.valueToTree(settings));
                    return group.set(section, JSON.valueToTree(normalized));
                });
            return write.flatMap(updated -> {
                annotations.put(marker, "true");
                metadata.setAnnotations(annotations);
                putGroup(config, updated);
                return client.update(config);
            });
        })).retryWhen(Retry.backoff(3, Duration.ofMillis(50))
            .filter(OptimisticLockingFailureException.class::isInstance)).then();
    }

    Mono<T> current() {
        // 用 Java 集合跨越 Halo 与插件的类加载器边界，在插件内解析配置。
        return Mono.defer(() -> fetcher.fetch(GROUP, Map.class))
            .defaultIfEmpty(Map.of())
            .map(values -> decode.apply(JSON.<JsonNode>valueToTree(values).path(section)));
    }

    Mono<Snapshot<T>> read() {
        return nativeConfig().map(this::snapshot);
    }

    Mono<Snapshot<T>> save(Long revision, T settings) {
        return save(revision, settings, current -> Mono.empty());
    }

    Mono<Snapshot<T>> save(Long revision, T settings, Function<T, Mono<Void>> validate) {
        return nativeConfig().flatMap(config -> {
            var current = snapshot(config);
            if (!Objects.equals(revision, current.revision())) {
                return Mono.error(conflict());
            }
            return validate.apply(current.settings()).then(Mono.defer(() -> {
                putGroup(config, group(config).set(section, JSON.valueToTree(settings)));
                return client.update(config).map(this::snapshot);
            }));
        }).onErrorMap(OptimisticLockingFailureException.class, error -> conflict());
    }

    private Mono<T> legacy() {
        return client.fetch(ConfigMap.class, legacyName).map(config -> {
            if (!SecretStore.ownedConfigMap(config)
                || !purpose.equals(config.getMetadata().getLabels().get(SecretStore.LABEL_PURPOSE))) {
                throw new IllegalStateException(label + "资源归属不匹配");
            }
            var settings = readGroup(config.getData(), SETTINGS, type, null);
            if (settings == null) throw new IllegalStateException(label + "尚未初始化");
            return settings;
        });
    }

    private Mono<ConfigMap> nativeConfig() {
        return client.fetch(ConfigMap.class, ProxySettings.CONFIG)
            .switchIfEmpty(Mono.error(new IllegalStateException("网抑云配置资源尚未初始化")));
    }

    private Snapshot<T> snapshot(ConfigMap config) {
        return new Snapshot<>(config.getMetadata().getVersion(), decode.apply(group(config).path(section)));
    }

    private static ObjectNode group(ConfigMap config) {
        return readGroup(config.getData(), GROUP, ObjectNode.class, JSON.createObjectNode());
    }

    private static void putGroup(ConfigMap config, ObjectNode values) {
        var data = new LinkedHashMap<>(Objects.requireNonNullElse(config.getData(), Map.of()));
        data.put(GROUP, values.toString());
        config.setData(data);
    }

    static <T> T readGroup(Map<String, String> data, String group, Class<T> type, T defaults) {
        var json = data == null ? null : data.get(group);
        if (json == null || json.isBlank()) {
            return defaults;
        }
        try {
            T value = JSON.readValue(json, type);
            return value == null ? defaults : value;
        } catch (RuntimeException error) {
            throw new IllegalStateException("无法读取网抑云配置组 " + group);
        }
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "设置已更新，请重新加载后保存");
    }
}
