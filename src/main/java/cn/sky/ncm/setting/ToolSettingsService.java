package cn.sky.ncm.setting;

import static cn.sky.ncm.setting.VersionedSettingsStore.readGroup;

import cn.sky.ncm.featured.FeaturedInput;
import cn.sky.ncm.featured.FeaturedService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 小播放器和音乐 AI 共用 Halo 原生设置。 */
@Component
public class ToolSettingsService {
    static final String CONFIG = "plugin-ncm-tool-configmap";
    static final String LEGACY_AI = "plugin-ncm-ai-configmap";
    static final String LEGACY_MIGRATED = "ncm.halo.run/ai-settings-migrated";
    private static final JsonMapper JSON = JsonMapper.shared();
    private final ReactiveExtensionClient client;
    private final FeaturedService featured;
    private final FrontstageSettingsService frontstage;
    private final VersionedSettingsStore<NcmToolSettings> store;
    private final AtomicReference<Mono<Void>> initialization = new AtomicReference<>();

    public ToolSettingsService(ReactiveExtensionClient client, ReactiveSettingFetcher fetcher,
                               FeaturedService featured, FrontstageSettingsService frontstage) {
        this.client = client;
        this.featured = featured;
        this.frontstage = frontstage;
        this.store = new VersionedSettingsStore<>(client, fetcher, CONFIG, "tool-settings", "网抑云工具设置",
            "tools", NcmToolSettings.class, ToolSettingsService::readNative);
    }

    public Mono<Void> initialize() {
        return Mono.defer(() -> {
            Mono<Void> current = initialization.get();
            if (current != null) {
                return current;
            }
            Mono<Void> fresh = store.initialize(() -> legacyAi()
                .map(ai -> new NcmToolSettings(ai, NcmToolSettings.MiniPlayer.DEFAULT)))
                .cache();
            if (initialization.compareAndSet(null, fresh)) {
                return fresh.doOnError(error -> initialization.compareAndSet(fresh, null));
            }
            return initialization.get();
        });
    }

    public Mono<NcmToolSettings> current() {
        return initialize().then(store.current());
    }

    public Mono<NcmToolConfig> read() {
        return initialize().then(store.read()).flatMap(this::snapshot);
    }

    public Mono<NcmToolConfig> save(NcmToolConfig request) {
        return initialize().then(Mono.defer(() -> {
            if (request.revision() == null || request.settings() == null) {
                return Mono.error(new ServerWebInputException("缺少配置版本或工具设置"));
            }
            var settings = request.settings();
            settings.validateForSave();
            var ai = settings.ai();
            var player = settings.miniPlayer();
            // 兼容未提供新字段的客户端。版本校验仍在写入时执行。
            var updated = ai.dailyCallLimit() != null && player.showFloating() != null && player.autoplayOnEntry() != null
                ? Mono.just(settings) : store.read().map(current ->
                new NcmToolSettings(new NcmToolSettings.Ai(ai.enabled(), ai.audience(), ai.allowedRoles(),
                    Objects.requireNonNullElse(ai.dailyCallLimit(), current.settings().ai().dailyCallLimit())),
                    new NcmToolSettings.MiniPlayer(player.enabled(), player.playlistId(),
                        Objects.requireNonNullElse(player.showFloating(), current.settings().miniPlayer().showFloating()),
                        Objects.requireNonNullElse(player.autoplayOnEntry(), current.settings().miniPlayer().autoplayOnEntry()))));
            return updated.flatMap(value -> store.save(request.revision(), value,
                current -> validateMiniPlayer(current.miniPlayer(), value.miniPlayer()))).flatMap(this::snapshot);
        }));
    }

    private Mono<Void> validateMiniPlayer(NcmToolSettings.MiniPlayer current, NcmToolSettings.MiniPlayer requested) {
        if (!Boolean.TRUE.equals(requested.enabled()) || requested.sameSelection(current)) {
            return Mono.empty();
        }
        return frontstage.current().filter(settings -> Boolean.TRUE.equals(settings.enabled()))
            .switchIfEmpty(Mono.error(new ServerWebInputException("请先开启音乐页")))
            .flatMap(settings -> featured.publishedPlaylist(requested.playlistId()))
            .switchIfEmpty(Mono.error(new ServerWebInputException("所选歌单未发布或暂不可公开访问")))
            .then();
    }

    private Mono<NcmToolConfig> snapshot(VersionedSettingsStore.Snapshot<NcmToolSettings> saved) {
        return playlistChoices().map(rows -> new NcmToolConfig(saved.revision(), saved.settings(), rows));
    }

    private Mono<List<NcmToolConfig.PlaylistChoice>> playlistChoices() {
        return featured.publishedPlaylists().map(row -> {
            var title = row.getSpec().getTitle();
            if (title == null || title.isBlank()) title = row.getStatus().getName();
            return new NcmToolConfig.PlaylistChoice(row.getSpec().getPlaylistId(),
                Objects.requireNonNullElse(title, row.getSpec().getPlaylistId()));
        }).collectList();
    }

    private Mono<Void> initializePlayback() {
        return frontstage.initialize().then(initialize());
    }

    public Mono<NcmPlaybackSettings> readPlayback() {
        return initializePlayback().then(Mono.zip(store.readGroup(), playlistChoices(), this::playbackSnapshot));
    }

    public Mono<NcmPlaybackSettings> savePlayback(NcmPlaybackSettings.Write request) {
        return Mono.defer(() -> {
            if (request.revision() == null || request.miniPlayer() == null || request.resume() == null) {
                throw new ServerWebInputException("缺少配置版本、播放器或续播设置");
            }
            var player = request.miniPlayer();
            player.validateForSave();
            var selection = canonicalPlayer(player);
            return initializePlayback().then(playlistChoices()).flatMap(choices ->
                store.updateGroup(request.revision(), values -> {
                    var previous = canonicalPlayer(readMiniPlayer(values.path("tools")));
                    var music = FrontstageSettingsService.readNative(values.path("music"));
                    if (selection.enabled() && !selection.sameSelection(previous)) {
                        if (!Boolean.TRUE.equals(music.enabled())) {
                            throw new ServerWebInputException("请先开启音乐页");
                        }
                        if (!available(choices, selection)) {
                            throw new ServerWebInputException("所选歌单未发布或暂不可公开访问");
                        }
                    }
                    values.withObjectProperty("tools").withObjectProperty("miniPlayer")
                        .put("enabled", selection.enabled()).put("playlistId", selection.playlistId())
                        .put("showFloating", Objects.requireNonNullElse(selection.showFloating(), previous.showFloating()))
                        .put("autoplayOnEntry", Objects.requireNonNullElse(selection.autoplayOnEntry(), previous.autoplayOnEntry()));
                    values.withObjectProperty("music").put("resume", request.resume());
                    return Mono.empty();
                }).map(saved -> playbackSnapshot(saved, choices)));
        });
    }

    public Mono<Boolean> isPlayerSelection(String playlistId) {
        return initialize().then(store.readGroup()).map(saved ->
            canonicalPlayer(readMiniPlayer(saved.values().path("tools"))).playlistId().equals(playlistId));
    }

    private NcmPlaybackSettings playbackSnapshot(VersionedSettingsStore.GroupSnapshot saved,
                                                 List<NcmToolConfig.PlaylistChoice> choices) {
        var music = FrontstageSettingsService.readNative(saved.values().path("music"));
        var player = canonicalPlayer(readMiniPlayer(saved.values().path("tools")));
        return new NcmPlaybackSettings(saved.revision(), player, Boolean.TRUE.equals(music.resume()),
            Boolean.TRUE.equals(music.enabled()), available(choices, player), choices);
    }

    private static NcmToolSettings.MiniPlayer canonicalPlayer(NcmToolSettings.MiniPlayer player) {
        var id = player.playlistId();
        return id.startsWith("0") ? new NcmToolSettings.MiniPlayer(player.enabled(), FeaturedInput.parse(id).playlistId(),
                player.showFloating(), player.autoplayOnEntry())
            : player;
    }

    private static boolean available(List<NcmToolConfig.PlaylistChoice> choices, NcmToolSettings.MiniPlayer player) {
        return choices.stream().anyMatch(choice -> choice.id().equals(player.playlistId()));
    }

    private Mono<NcmToolSettings.Ai> legacyAi() {
        return client.fetch(ConfigMap.class, ProxySettings.CONFIG)
            .flatMap(config -> {
                var group = aiGroup(config);
                var options = readAi(group);
                var annotations = config.getMetadata().getAnnotations();
                boolean hasScope = group.has("audience") || group.has("allowedRoles");
                if (!group.isObject() || (group.has("enabled") && hasScope)
                    || (annotations != null && "true".equals(annotations.get(LEGACY_MIGRATED)))) {
                    return Mono.just(options);
                }
                return client.fetch(ConfigMap.class, LEGACY_AI)
                    .map(old -> {
                        var legacy = readAi(aiGroup(old));
                        var scope = hasScope ? options : legacy;
                        return new NcmToolSettings.Ai(group.has("enabled") ? options.enabled() : legacy.enabled(),
                            scope.audience(), scope.allowedRoles(),
                            group.hasNonNull("dailyCallLimit") ? options.dailyCallLimit() : legacy.dailyCallLimit());
                    })
                    .defaultIfEmpty(options);
            }).defaultIfEmpty(NcmToolSettings.Ai.DEFAULT);
    }

    private static JsonNode aiGroup(ConfigMap config) {
        try {
            return readGroup(config.getData(), "ai", JsonNode.class, JSON.createObjectNode());
        } catch (IllegalStateException error) {
            return JSON.getNodeFactory().nullNode();
        }
    }

    static NcmToolSettings readNative(JsonNode group) {
        return new NcmToolSettings(readAi(group.path("ai")), readMiniPlayer(group));
    }

    private static NcmToolSettings.MiniPlayer readMiniPlayer(JsonNode group) {
        var player = group.path("miniPlayer");
        String playlist = player.path("playlistId").asText("");
        boolean validPlaylist = FeaturedInput.validId(playlist);
        return new NcmToolSettings.MiniPlayer(
            validPlaylist && player.path("enabled").isBoolean() && player.path("enabled").asBoolean(),
            validPlaylist ? playlist : "", player.path("showFloating").asBoolean(true), player.path("autoplayOnEntry").asBoolean(false));
    }

    static NcmToolSettings.Ai readAi(JsonNode group) {
        if (!group.isObject()) return NcmToolSettings.Ai.DEFAULT;
        var enabled = group.path("enabled");
        var audience = group.path("audience");
        boolean signedIn = "signed-in".equals(audience.asText());
        var allowed = new ArrayList<String>();
        if ((signedIn || "roles".equals(audience.asText())) && group.path("allowedRoles").isArray()) {
            for (var role : group.path("allowedRoles")) {
                if (role.isTextual()) allowed.add(role.asText());
            }
        }
        Integer limit = readDailyCallLimit(group.path("dailyCallLimit"));
        return new NcmToolSettings.Ai(limit != null && enabled.isBoolean() && enabled.asBoolean(),
            signedIn ? "signed-in" : "roles", List.copyOf(allowed),
            Objects.requireNonNullElse(limit, NcmToolSettings.Ai.DEFAULT_DAILY_CALL_LIMIT));
    }

    private static Integer readDailyCallLimit(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) return NcmToolSettings.Ai.DEFAULT_DAILY_CALL_LIMIT;
        // Halo 的数字表单也可能保存数字字符串；无效值不能被截断成 0 并放开付费调用。
        try {
            int limit = Integer.parseInt(value.asText());
            return limit >= 0 ? limit : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
