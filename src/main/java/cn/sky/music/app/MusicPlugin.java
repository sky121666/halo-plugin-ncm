package cn.sky.music.app;

import cn.sky.music.core.model.ClientConfigExtension;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.model.UserLibraryManifest;
import cn.sky.music.core.model.UserLibraryNotes;
import cn.sky.music.core.model.UserLibraryPlaylist;
import cn.sky.music.core.model.UserLibraryScratchpad;
import cn.sky.music.core.pool.ProviderAccountPool;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.SchemeManager;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

/**
 * {@code plugin-ncm} v1.0.0 插件生命周期入口（单 JAR 一体交付）。
 */
@Component
public class MusicPlugin extends BasePlugin {

    private static final Logger log = LoggerFactory.getLogger(MusicPlugin.class);

    private static final List<Class<? extends Extension>> V1_MODELS = List.of(
        ProviderAccountPool.class,
        ServerDefinition.class,
        FeaturedPlaylist.class,
        ClientConfigExtension.class,
        UserLibraryManifest.class,
        UserLibraryPlaylist.class,
        UserLibraryScratchpad.class,
        UserLibraryNotes.class
    );

    private final SchemeManager schemeManager;

    public MusicPlugin(PluginContext pluginContext, SchemeManager schemeManager) {
        super(pluginContext);
        this.schemeManager = schemeManager;
    }

    @Override
    public void start() {
        V1_MODELS.forEach(schemeManager::register);
        log.info("[music-v1] 插件启动完成，已注册 {} 个 Extension 模型", V1_MODELS.size());
    }

    @Override
    public void stop() {
        V1_MODELS.forEach(model -> schemeManager.fetch(GroupVersionKind.fromExtension(model))
            .ifPresent(schemeManager::unregister));
        log.info("[music-v1] 插件已停止");
    }
}
