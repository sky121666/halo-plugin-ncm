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
    record GroupSnapshot(Long revision, ObjectNode values) {}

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
        return readGroup().map(this::snapshot);
    }

    Mono<GroupSnapshot> readGroup() {
        return nativeConfig().map(config -> new GroupSnapshot(SettingsRevision.current(config), group(config)));
    }

    Mono<Snapshot<T>> save(Long revision, T settings) {
        return save(revision, settings, current -> Mono.empty());
    }

    Mono<Snapshot<T>> save(Long revision, T settings, Function<T, Mono<Void>> validate) {
        return updateGroup(revision, values -> validate.apply(decode.apply(values.path(section)))
            .then(Mono.fromRunnable(() -> values.set(section, JSON.valueToTree(settings))))).map(this::snapshot);
    }

    Mono<GroupSnapshot> updateGroup(Long revision, Function<ObjectNode, Mono<Void>> edit) {
        return nativeConfig().flatMap(config -> {
            if (!Objects.equals(revision, SettingsRevision.current(config))) {
                return Mono.error(conflict());
            }
            var values = group(config);
            return edit.apply(values).then(Mono.defer(() -> {
                putGroup(config, values);
                SettingsRevision.markEdited(config);
                return client.update(config).map(saved -> new GroupSnapshot(SettingsRevision.current(saved), group(saved)));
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

    private Snapshot<T> snapshot(GroupSnapshot saved) {
        return new Snapshot<>(saved.revision(), decode.apply(saved.values().path(section)));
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
