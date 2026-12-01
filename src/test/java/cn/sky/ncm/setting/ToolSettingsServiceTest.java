package cn.sky.ncm.setting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.sky.ncm.featured.FeaturedService;
import cn.sky.ncm.security.SecretStore;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ReactiveSettingFetcher;
import tools.jackson.databind.json.JsonMapper;

class ToolSettingsServiceTest {
    private static final Duration WAIT = Duration.ofSeconds(3);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ReactiveSettingFetcher fetcher = mock(ReactiveSettingFetcher.class);
    private final FeaturedService featured = mock(FeaturedService.class);
    private final FrontstageSettingsService frontstage = mock(FrontstageSettingsService.class);
    private final ToolSettingsService service = new ToolSettingsService(client, fetcher, featured, frontstage);
    private final ConfigMap nativeConfig = config(ProxySettings.CONFIG, Map.of());

    @BeforeEach
    void configure() {
        when(client.fetch(ConfigMap.class, ProxySettings.CONFIG)).thenReturn(Mono.just(nativeConfig));
        when(client.fetch(ConfigMap.class, ToolSettingsService.CONFIG)).thenReturn(Mono.empty());
        when(client.fetch(ConfigMap.class, ToolSettingsService.LEGACY_AI)).thenReturn(Mono.empty());
        when(client.update(nativeConfig)).thenAnswer(i -> Mono.fromSupplier(() -> {
            nativeConfig.getMetadata().setVersion(nativeConfig.getMetadata().getVersion() + 1);
            return nativeConfig;
        }));
        when(fetcher.fetch(VersionedSettingsStore.GROUP, Map.class)).thenReturn(Mono.defer(() -> Mono.justOrEmpty(
            nativeConfig.getData().get(VersionedSettingsStore.GROUP))
            .map(json -> JsonMapper.shared().readValue(json, Map.class))));
        when(featured.publishedPlaylists()).thenReturn(Flux.empty());
    }

    @Test
    void keepsExistingAiPolicyAndLeavesNativeNetworkSettingsIntact() {
        var advanced = "{\"rateLimitPublic\":40}";
        var ai = "{\"enabled\":false,\"audience\":\"roles\",\"allowedRoles\":[\"guest\"]}";
        nativeConfig.getData().putAll(Map.of("ai", ai, "advanced", advanced));

        var result = service.current().block(WAIT);
        assertThat(result.ai()).isEqualTo(new NcmToolSettings.Ai(false, "roles", List.of("guest")));
        assertThat(result.miniPlayer()).isEqualTo(NcmToolSettings.MiniPlayer.DEFAULT);
        assertThat(nativeConfig.getData()).containsEntry("ai", ai).containsEntry("advanced", advanced);
    }

    @Test
    void restoresOldAiSwitchWhenNativeConfigHasNoExplicitValue() {
        nativeConfig.getData().put("ai", "{}");
        when(client.fetch(ConfigMap.class, ToolSettingsService.LEGACY_AI))
            .thenReturn(Mono.just(config(ToolSettingsService.LEGACY_AI, Map.of("ai", "{\"enabled\":false}"))));
        assertThat(service.current().block(WAIT).ai().enabled()).isFalse();
    }

    @Test
    void refusesToEnablePlayerWhileMusicPageIsClosed() {
        var page = mock(NcmFrontstageSettings.class);
        when(page.enabled()).thenReturn(false);
        when(frontstage.current()).thenReturn(Mono.just(page));
        var revision = service.read().block(WAIT).revision();

        var requested = new NcmToolSettings(NcmToolSettings.Ai.DEFAULT, new NcmToolSettings.MiniPlayer(true, "123"));
        StepVerifier.create(service.save(new NcmToolConfig(revision, requested, List.of())))
            .expectErrorSatisfies(error -> assertThat(error).isInstanceOf(ServerWebInputException.class)
                .hasMessageContaining("请先开启音乐页"))
            .verify(WAIT);
        verify(featured, never()).publishedPlaylist(any());
        assertThat(service.read().block(WAIT).revision()).isEqualTo(revision);
    }

    @Test
    void savesAiIndependentlyAfterTheSelectedPlaylistBecomesUnavailable() {
        var player = new NcmToolSettings.MiniPlayer(true, "123");
        var config = savedConfig(new NcmToolSettings(NcmToolSettings.Ai.DEFAULT, player));
        when(client.fetch(ConfigMap.class, ToolSettingsService.CONFIG)).thenReturn(Mono.just(config));
        var revision = service.read().block(WAIT).revision();
        var requested = new NcmToolSettings(new NcmToolSettings.Ai(true, "roles", List.of("editor")), player);
        StepVerifier.create(service.save(new NcmToolConfig(revision, requested, List.of())))
            .assertNext(result -> assertThat(result.settings()).isEqualTo(requested))
            .verifyComplete();
        verify(frontstage, never()).current();
        verify(featured, never()).publishedPlaylist(any());
    }

    private static ConfigMap savedConfig(NcmToolSettings settings) {
        var result = config(ToolSettingsService.CONFIG,
            Map.of(VersionedSettingsStore.SETTINGS, JsonMapper.shared().writeValueAsString(settings)));
        result.getMetadata().setLabels(Map.of(SecretStore.LABEL_PLUGIN, SecretStore.PLUGIN_NAME,
            SecretStore.LABEL_PURPOSE, "tool-settings"));
        return result;
    }

    private static ConfigMap config(String name, Map<String, String> data) {
        var metadata = new Metadata();
        metadata.setName(name);
        metadata.setVersion(1L);
        var config = new ConfigMap();
        config.setMetadata(metadata);
        config.setData(new LinkedHashMap<>(data));
        return config;
    }
}
