package cn.sky.ncm.page;

import cn.sky.ncm.featured.FeaturedService;
import cn.sky.ncm.setting.ClientConfigService;
import cn.sky.ncm.setting.FrontstageSettingsService;
import cn.sky.ncm.setting.NcmToolSettings;
import cn.sky.ncm.setting.ToolSettingsService;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import org.springframework.stereotype.Component;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.model.AttributeValueQuotes;
import org.thymeleaf.model.IModel;
import org.thymeleaf.processor.element.IElementModelStructureHandler;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.PluginContext;
import run.halo.app.theme.dialect.TemplateHeadProcessor;

@Component
public class MiniPlayerHeadProcessor implements TemplateHeadProcessor {
    private static final String RESOURCE_DIR = "/static/mini-player/";
    private static final String ASSETS = "/plugins/plugin-ncm/assets" + RESOURCE_DIR;
    private final ToolSettingsService tools;
    private final FrontstageSettingsService frontstage;
    private final FeaturedService featured;
    private final ClientConfigService preferences;
    private final String assetQuery;

    public MiniPlayerHeadProcessor(ToolSettingsService tools, FrontstageSettingsService frontstage,
                                   FeaturedService featured, ClientConfigService preferences, PluginContext plugin) {
        this.tools = tools;
        this.frontstage = frontstage;
        this.featured = featured;
        this.preferences = preferences;
        this.assetQuery = assetQuery(Objects.requireNonNullElse(plugin.getVersion(), "0"),
            MiniPlayerHeadProcessor.class.getResource(RESOURCE_DIR + "player.js"));
    }

    static String assetQuery(String version, URL entry) {
        if (entry == null) return "?v=" + version; // 生成 OpenAPI 时不构建前端。
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            if (entry.openConnection() instanceof JarURLConnection jar) {
                jar.setUseCaches(false);
                String path = jar.getEntryName();
                String prefix = path.substring(0, path.lastIndexOf('/') + 1);
                try (var file = jar.getJarFile()) {
                    var entries = file.stream().filter(e -> e.getName().startsWith(prefix)
                        && playerAsset(e.getName().substring(prefix.length())))
                        .sorted(Comparator.comparing(ZipEntry::getName)).toList();
                    for (var asset : entries) {
                        hashAsset(digest, asset.getName().substring(prefix.length()), file.getInputStream(asset));
                    }
                }
            } else {
                var root = Path.of(entry.toURI()).getParent();
                try (var files = Files.walk(root)) {
                    var names = files.filter(Files::isRegularFile)
                        .map(p -> root.relativize(p).toString().replace(File.separatorChar, '/'))
                        .filter(MiniPlayerHeadProcessor::playerAsset).sorted().toList();
                    for (String name : names) {
                        hashAsset(digest, name, Files.newInputStream(root.resolve(name)));
                    }
                }
            }
            return "?v=" + version + "&r=" + HexFormat.of().formatHex(digest.digest(), 0, 8);
        } catch (IOException error) {
            throw new UncheckedIOException("无法读取小播放器资源", error);
        } catch (NoSuchAlgorithmException | URISyntaxException error) {
            throw new IllegalStateException(error);
        }
    }

    private static boolean playerAsset(String name) {
        return name.endsWith(".js") || name.endsWith(".css");
    }

    private static void hashAsset(MessageDigest digest, String name, InputStream input) throws IOException {
        try (input) {
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(input.readAllBytes());
            digest.update((byte) 0);
        }
    }

    @Override
    public Mono<Void> process(ITemplateContext context, IModel model, IElementModelStructureHandler handler) {
        // Halo scopes this extension to the theme head, including plugin-provided pages.
        return frontstage.current().filter(page -> Boolean.TRUE.equals(page.enabled()))
            .doOnNext(page -> appendAppearance(context, model))
            .flatMap(page -> tools.current().map(NcmToolSettings::miniPlayer)
                .filter(widget -> Boolean.TRUE.equals(widget.enabled()))
                .flatMap(widget -> {
                    var playlistId = widget.playlistId().isEmpty() ? Mono.just("")
                        : featured.publishedPlaylist(widget.playlistId()).map(row -> row.getSpec().getPlaylistId())
                            .defaultIfEmpty("").onErrorReturn("");
                    var position = preferences.site("mini-player").mapNotNull(ClientConfigService.Snapshot::config)
                        .defaultIfEmpty(Map.of()).onErrorReturn(Map.of());
                    return Mono.zip(playlistId, position).doOnNext(pair -> append(context, model, pair.getT1(),
                        Boolean.TRUE.equals(page.resume()), widget, pair.getT2()));
                }))
            .onErrorComplete()
            .then();
    }

    private void appendAppearance(ITemplateContext context, IModel model) {
        var factory = context.getModelFactory();
        model.add(factory.createStandaloneElementTag("link", Map.of(
            "rel", "stylesheet", "href", ASSETS + "theme.css" + assetQuery
        ), AttributeValueQuotes.DOUBLE, false, true));
        model.add(factory.createOpenElementTag("script", Map.of(
            "type", "module", "src", ASSETS + "appearance.js" + assetQuery, "data-ncm-appearance-source", ""
        ), AttributeValueQuotes.DOUBLE, false));
        model.add(factory.createCloseElementTag("script"));
    }

    private void append(ITemplateContext context, IModel model, String playlistId, boolean resume,
                        NcmToolSettings.MiniPlayer widget, Map<String, Object> defaults) {
        var factory = context.getModelFactory();
        var attributes = new LinkedHashMap<>(Map.of(
            "type", "module", "src", ASSETS + "player.js" + assetQuery,
            "data-ncm-mini-player", playlistId, "data-ncm-resume", Boolean.toString(resume),
            "data-ncm-floating", Boolean.toString(!Boolean.FALSE.equals(widget.showFloating())),
            "data-ncm-autoplay-on-entry", Boolean.toString(Boolean.TRUE.equals(widget.autoplayOnEntry()))
        ));
        for (String layout : List.of("wide", "compact")) {
            if (defaults.get(layout) instanceof Map<?, ?> point
                && point.get("x") instanceof Number x && point.get("y") instanceof Number y) {
                attributes.put("data-ncm-position-" + layout, x.doubleValue() + "," + y.doubleValue());
            }
        }
        model.add(factory.createOpenElementTag("script", attributes, AttributeValueQuotes.DOUBLE, false));
        model.add(factory.createCloseElementTag("script"));
    }
}
