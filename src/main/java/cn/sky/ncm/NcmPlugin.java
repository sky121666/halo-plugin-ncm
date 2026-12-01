package cn.sky.ncm;

import cn.sky.ncm.account.AccountService;
import cn.sky.ncm.account.NcmAccount;
import cn.sky.ncm.api.CustomApis;
import cn.sky.ncm.bootstrap.NcmBootstrap;
import cn.sky.ncm.device.NcmDevice;
import cn.sky.ncm.featured.FeaturedService;
import cn.sky.ncm.featured.NcmFeaturedPlaylist;
import cn.sky.ncm.setting.ClientConfigService;
import cn.sky.ncm.setting.FrontstageSettingsService;
import cn.sky.ncm.setting.NcmClientConfig;
import cn.sky.ncm.setting.ToolSettingsService;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.SchemeManager;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

@Component
@Slf4j
public class NcmPlugin extends BasePlugin {

    private static final List<Class<? extends Extension>> MODELS = List.of(
        NcmAccount.class, NcmDevice.class, NcmFeaturedPlaylist.class, NcmClientConfig.class);

    private final SchemeManager schemeManager;
    private final FrontstageSettingsService frontstageSettings;
    private final NcmBootstrap bootstrap;
    private final FeaturedService featuredPlaylists;
    private final ClientConfigService preferences;
    private final ToolSettingsService toolSettings;
    private final AccountService accounts;
    private final CustomApis customApis;
    private final ExtensionGroupMigration extensionGroupMigration;
    private Disposable startup;

    public NcmPlugin(PluginContext pluginContext, SchemeManager schemeManager,
                     FrontstageSettingsService frontstageSettings,
                     NcmBootstrap bootstrap, FeaturedService featuredPlaylists, ClientConfigService preferences,
                     ToolSettingsService toolSettings, AccountService accounts, CustomApis customApis,
                     ExtensionGroupMigration extensionGroupMigration) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.frontstageSettings = frontstageSettings;
        this.bootstrap = bootstrap;
        this.featuredPlaylists = featuredPlaylists;
        this.preferences = preferences;
        this.toolSettings = toolSettings;
        this.accounts = accounts;
        this.customApis = customApis;
        this.extensionGroupMigration = extensionGroupMigration;
    }

    @Override
    public void start() {
        MODELS.forEach(schemeManager::register);
        try {
            // 先核验历史归属并封存凭据，之后才启动正常业务。迁移对每批连续读写设置空闲超时。
            extensionGroupMigration.migrate().block();
        } catch (RuntimeException error) {
            unregisterModels();
            throw error;
        }
        startup = Mono.defer(() -> frontstageSettings.initialize()
                .then(toolSettings.initialize())
                .then(Mono.defer(() -> frontstageSettings.legacyPlayer()
                    .flatMap(preferences::migrateFoliaDefaults)))
                .then(Mono.defer(bootstrap::restoreStoredState).materialize())
                .flatMap(restore -> Mono.defer(featuredPlaylists::ensureMigrated)
                    .then(Mono.defer(this::restoreLegacyBinding))
                    .then(Mono.defer(() -> restore.isOnError()
                        ? Mono.error(restore.getThrowable()) : Mono.empty()))))
            .timeout(Duration.ofSeconds(30))
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe(null,
                error -> log.warn("[ncm] 后台初始化未完成，当前以可用配置继续运行（{}）",
                    error.getClass().getSimpleName()),
                () -> log.info("[ncm] 后台初始化完成"));
    }

    private Mono<Void> restoreLegacyBinding() {
        return accounts.restoreLegacyOwnerBinding(customApis::loginStatus)
            .retryWhen(Retry.fixedDelay(1, Duration.ofSeconds(2))
                .filter(TimeoutException.class::isInstance)
                .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
            .then();
    }

    @Override
    public void stop() {
        if (startup != null) {
            startup.dispose();
        }
        unregisterModels();
    }

    private void unregisterModels() {
        MODELS.forEach(model -> schemeManager.fetch(GroupVersionKind.fromExtension(model))
            .ifPresent(schemeManager::unregister));
    }
}
