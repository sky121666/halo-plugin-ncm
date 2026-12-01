package cn.sky.ncm.setting;

import static cn.sky.ncm.setting.VersionedSettingsStore.readGroup;

import cn.sky.ncm.security.SecretStore;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 音乐页和网络设置由 Halo Setting 保存。 */
@Component
public class FrontstageSettingsService {

    static final String CONFIG = "plugin-ncm-frontstage-configmap";
    static final String LEGACY_API_CONFIG = "plugin-ncm-api-access-configmap";
    static final String SETTINGS = VersionedSettingsStore.SETTINGS;
    private static final JsonMapper JSON = JsonMapper.shared();
    private final ReactiveExtensionClient client;
    private final VersionedSettingsStore<NcmFrontstageSettings> store;
    private final AtomicReference<Mono<Void>> initialization = new AtomicReference<>();

    public FrontstageSettingsService(ReactiveExtensionClient client, ReactiveSettingFetcher fetcher) {
        this.client = client;
        this.store = new VersionedSettingsStore<>(client, fetcher, CONFIG, "frontstage-settings", "音乐页设置",
            "music", NcmFrontstageSettings.class, FrontstageSettingsService::readNative);
    }

    public Mono<Void> initialize() {
        return Mono.defer(() -> {
            Mono<Void> current = initialization.get();
            if (current != null) {
                return current;
            }
            Mono<Void> fresh = store.initialize(() -> technicalConfig().map(this::fromLegacy))
                .then(Mono.defer(this::migrateTechnicalSettings))
                .cache();
            if (initialization.compareAndSet(null, fresh)) {
                return fresh.doOnError(error -> initialization.compareAndSet(fresh, null));
            }
            return initialization.get();
        });
    }

    public Mono<NcmFrontstageSettings> current() {
        return initialize().then(store.current());
    }

    public Mono<NcmFrontstageConfig> read() {
        return initialize().then(store.read()).map(this::snapshot);
    }

    public Mono<PlayerSetting> legacyPlayer() {
        return initialize().then(store.read()).map(saved -> saved.settings().player());
    }

    public Mono<NcmFrontstageConfig> save(NcmFrontstageConfig request) {
        return initialize().then(Mono.defer(() -> {
            if (request.revision() == null || request.settings() == null) {
                return Mono.error(new ServerWebInputException("缺少配置版本或音乐页设置"));
            }
            return store.read().flatMap(stored -> {
                // 保留旧播放器字段用于兼容与回滚。站点播放偏好由独立发布接口写入。
                var settings = request.settings().withStoredDefaults(stored.settings());
                settings.validateForSave(stored.settings().pageSize());
                return store.save(request.revision(), settings).map(this::snapshot);
            });
        }));
    }

    private static NcmFrontstageSettings readNative(JsonNode group) {
        var defaults = NcmFrontstageSettings.fromLegacy(PageSetting.DEFAULT, FinderSetting.DEFAULT, PlayerSetting.DEFAULT);
        if (group.isMissingNode()) return defaults;
        if (!(group instanceof ObjectNode values)) throw new IllegalStateException("音乐页设置格式无效");
        // 页面开关和搜索开关的无效值按关闭处理。
        ObjectNode data = JSON.valueToTree(defaults);
        var merged = data.setAll(values);
        for (var key : new String[] {"enabled", "searchEnabled", "suggestEnabled"}) {
            if (!merged.path(key).isBoolean()) merged.put(key, false);
        }
        if (merged.path("title").isNull()) merged.put("title", "");
        if (merged.path("description").isNull()) merged.put("description", "");
        if (merged.path("metadata") instanceof ObjectNode metadata && !metadata.hasNonNull("iconSource")) {
            metadata.put("iconSource", NcmMusicPageMetadata.safeImageUrl(metadata.path("icon").asText()).isEmpty()
                ? "site" : "custom");
        }
        return JSON.treeToValue(merged, NcmFrontstageSettings.class);
    }

    private NcmFrontstageSettings fromLegacy(ConfigMap legacy) {
        var data = legacy.getData() == null ? Map.<String, String>of() : legacy.getData();
        var page = readGroup(data, "page", PageSetting.class, PageSetting.DEFAULT);
        var finder = readGroup(data, "finder", FinderSetting.class, FinderSetting.DEFAULT);
        var player = readGroup(data, "player", PlayerSetting.class, PlayerSetting.DEFAULT);
        return NcmFrontstageSettings.fromLegacy(page, finder, player);
    }

    private Mono<Void> migrateTechnicalSettings() {
        return Mono.defer(() -> Mono.zip(technicalConfig(), legacyApiSettings()).flatMap(configs -> {
            var config = configs.getT1();
            var data = config.getData() == null
                ? new LinkedHashMap<String, String>() : new LinkedHashMap<>(config.getData());
            var existing = readGroup(data, "advanced", ObjectNode.class, JSON.createObjectNode());
            var updated = existing.deepCopy();
            var oldPage = readGroup(data, "page", ObjectNode.class, JSON.createObjectNode());
            var oldFinder = readGroup(data, "finder", ObjectNode.class, JSON.createObjectNode());
            var oldApi = readGroup(data, "basic", ObjectNode.class, JSON.createObjectNode()).setAll(configs.getT2());
            migrateNumber(updated, "musicSearchPerMinute", oldPage, "searchPerMinute", PageSetting.DEFAULT.searchLimit());
            migrateNumber(updated, "musicSuggestPerMinute", oldPage, "suggestPerMinute", PageSetting.DEFAULT.suggestLimit());
            migrateNumber(updated, "siteContentCacheSeconds", oldFinder, "cacheSeconds", FinderSetting.DEFAULT.cacheTtl());
            migrateNumber(updated, "apiCacheSeconds", oldApi, "cacheSeconds", AdvancedSetting.DEFAULT.apiCacheTtl());
            if (!updated.hasNonNull("realIp")) {
                updated.put("realIp", oldApi.path("realIp").asText(""));
            }
            if (!updated.hasNonNull("randomCnIp")) {
                updated.put("randomCnIp", oldApi.path("randomCnIp").asBoolean(false));
            }
            if (updated.equals(existing)) {
                return Mono.empty();
            }
            data.put("advanced", updated.toString());
            config.setData(data);
            return client.update(config);
        })).retryWhen(Retry.backoff(3, Duration.ofMillis(50))
            .filter(OptimisticLockingFailureException.class::isInstance)).then();
    }

    private Mono<ObjectNode> legacyApiSettings() {
        return client.fetch(ConfigMap.class, LEGACY_API_CONFIG)
            .filter(config -> SecretStore.ownedConfigMap(config)
                && "api-access-settings".equals(config.getMetadata().getLabels().get(SecretStore.LABEL_PURPOSE)))
            .map(config -> readGroup(config.getData(), SETTINGS, ObjectNode.class, JSON.createObjectNode()))
            .defaultIfEmpty(JSON.createObjectNode());
    }

    private static void migrateNumber(ObjectNode target, String newKey, ObjectNode legacy, String oldKey, int fallback) {
        if (target.hasNonNull(newKey)) {
            return;
        }
        if (legacy.hasNonNull(oldKey)) {
            target.set(newKey, legacy.get(oldKey));
        } else {
            target.put(newKey, fallback);
        }
    }

    private NcmFrontstageConfig snapshot(VersionedSettingsStore.Snapshot<NcmFrontstageSettings> saved) {
        return new NcmFrontstageConfig(saved.revision(), saved.settings());
    }

    private Mono<ConfigMap> technicalConfig() {
        return client.fetch(ConfigMap.class, ProxySettings.CONFIG)
            .switchIfEmpty(Mono.error(new IllegalStateException("网抑云配置资源尚未初始化")));
    }
}
