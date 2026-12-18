package cn.sky.music.app;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.model.AttributeValueQuotes;
import org.thymeleaf.model.IModel;
import org.thymeleaf.model.IModelFactory;
import org.thymeleaf.processor.element.IElementModelStructureHandler;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.PluginContext;
import run.halo.app.theme.dialect.TemplateHeadProcessor;
import run.halo.app.theme.router.ModelConst;

/**
 * 博客文章与独立页 {@code <head>} 注入：文章音乐卡片脚本/样式（兼容新 {@code data-music-card} 与旧 {@code data-ncm-card}）
 * 与可选主题悬浮播放器（{@code window.MusicPlayer}）。
 */
public final class MusicHeadProcessors {

    private static final String ASSETS = "/plugins/plugin-ncm/assets/static/";
    private static final HexFormat HEX = HexFormat.of();
    private static final Set<String> ARTICLE_TEMPLATES = Set.of(
        "post", "page", "single-page", "single_page", "singlePage", "singlepage");

    private MusicHeadProcessors() {
    }

    static String computeAssetHash(String... classpathPaths) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            int hashed = 0;
            ClassLoader cl = MusicHeadProcessors.class.getClassLoader();
            for (String p : classpathPaths) {
                md.update(p.getBytes(StandardCharsets.UTF_8));
                ClassPathResource res = new ClassPathResource(p, cl);
                if (res.exists()) {
                    try (InputStream in = res.getInputStream()) {
                        md.update(in.readAllBytes());
                        hashed++;
                    }
                }
            }
            if (hashed > 0) {
                return HEX.formatHex(md.digest()).substring(0, 8);
            }
        } catch (Exception ignored) {
            // fallback below
        }
        return Long.toHexString(System.currentTimeMillis());
    }

    @Component
    public static class CardHeadProcessor implements TemplateHeadProcessor {
        private final String assetVersion;
        private final MusicSettings settings;

        public CardHeadProcessor(PluginContext ctx, MusicSettings settings) {
            String ver = Objects.requireNonNullElse(ctx.getVersion(), "1");
            this.assetVersion = ver + "-" + computeAssetHash("static/card.css", "static/card.js");
            this.settings = settings;
        }

        @Override
        public Mono<Void> process(ITemplateContext context, IModel model, IElementModelStructureHandler handler) {
            String tpl = Objects.toString(context.getVariable(ModelConst.TEMPLATE_ID), "").trim();
            if (!ARTICLE_TEMPLATES.contains(tpl)) {
                return Mono.empty();
            }
            return settings.frontstage().flatMap(front -> Mono.fromRunnable(() -> {
                IModelFactory f = context.getModelFactory();
                String v = "?v=" + assetVersion;
                Map<String, String> css = new LinkedHashMap<>();
                css.put("rel", "stylesheet");
                css.put("href", ASSETS + "card.css" + v);
                model.add(f.createStandaloneElementTag("link", css, AttributeValueQuotes.DOUBLE, false, true));

                Map<String, String> js = new LinkedHashMap<>();
                js.put("src", ASSETS + "card.js" + v);
                js.put("defer", "defer");
                js.put("data-music-card-api", "/music/v1/cards/");
                js.put("data-legacy-card-api", "/music/card/");
                js.put("data-music-page-enabled", String.valueOf(front.pageEnabled()));
                model.add(f.createOpenElementTag("script", js, AttributeValueQuotes.DOUBLE, false));
                model.add(f.createCloseElementTag("script"));
            }));
        }
    }

    @Component
    public static class MiniPlayerHeadProcessor implements TemplateHeadProcessor {
        private final String assetVersion;
        private final MusicSettings settings;

        public MiniPlayerHeadProcessor(PluginContext ctx, MusicSettings settings) {
            String ver = Objects.requireNonNullElse(ctx.getVersion(), "1");
            this.assetVersion = ver + "-" + computeAssetHash(
                "static/mini-player/index.js",
                "static/mini-player/appearance.js",
                "static/mini-player/foliaPlayer.js",
                "static/mini-player/theme.css",
                "static/mini-player/player.css");
            this.settings = settings;
        }

        @Override
        public Mono<Void> process(ITemplateContext context, IModel model, IElementModelStructureHandler handler) {
            return Mono.zip(settings.frontstage(), settings.player()).flatMap(tuple -> {
                var front = tuple.getT1();
                var cfg = tuple.getT2();
                // The theme player loads its audio engine from /music. A disabled page returns 404.
                if (!front.pageEnabled()) return Mono.empty();
                return Mono.fromRunnable(() -> {
                    IModelFactory f = context.getModelFactory();
                    String v = "?v=" + assetVersion;
                    Map<String, String> appJs = new LinkedHashMap<>();
                    appJs.put("type", "module");
                    appJs.put("src", ASSETS + "mini-player/appearance.js" + v);
                    appJs.put("data-ncm-appearance-source", "true");
                    model.add(f.createOpenElementTag("script", appJs, AttributeValueQuotes.DOUBLE, false));
                    model.add(f.createCloseElementTag("script"));
                    if (!cfg.enabled()) return;

                    Map<String, String> css = new LinkedHashMap<>();
                    css.put("rel", "stylesheet");
                    css.put("href", ASSETS + "mini-player/theme.css" + v);
                    model.add(f.createStandaloneElementTag("link", css, AttributeValueQuotes.DOUBLE, false, true));

                    Map<String, String> js = new LinkedHashMap<>();
                    js.put("type", "module");
                    js.put("src", ASSETS + "mini-player/index.js" + v);
                    js.put("data-position", cfg.position());
                    js.put("data-position-compact", cfg.compactPosition());
                    js.put("data-show-vinyl", String.valueOf(cfg.showMiniVinyl()));
                    js.put("data-auto-play", String.valueOf(cfg.autoPlayOnEnter()));
                    js.put("data-resume", String.valueOf(cfg.resumeAcrossPages()));
                    js.put("data-brand-title", front.pageTitle());
                    // Compatibility markers consumed by v0.1.x themes (e.g. theme-sky-blog-1 Swup persist)
                    js.put("data-ncm-mini-player", "true");
                    js.put("data-ncm-floating", String.valueOf(cfg.showMiniVinyl()));
                    js.put("data-ncm-autoplay-on-entry", String.valueOf(cfg.autoPlayOnEnter()));
                    js.put("data-ncm-resume", String.valueOf(cfg.resumeAcrossPages()));
                    js.put("data-ncm-position-wide", cfg.position());
                    js.put("data-ncm-position-compact", cfg.compactPosition());
                    model.add(f.createOpenElementTag("script", js, AttributeValueQuotes.DOUBLE, false));
                    model.add(f.createCloseElementTag("script"));
                });
            });
        }
    }
}
