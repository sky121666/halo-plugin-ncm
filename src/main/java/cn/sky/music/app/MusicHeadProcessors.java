package cn.sky.music.app;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
    private static final Set<String> ARTICLE_TEMPLATES = Set.of(
        "post", "page", "single-page", "single_page", "singlePage", "singlepage");

    private MusicHeadProcessors() {
    }

    @Component
    public static class CardHeadProcessor implements TemplateHeadProcessor {
        private final String version;

        public CardHeadProcessor(PluginContext ctx) {
            this.version = Objects.requireNonNullElse(ctx.getVersion(), "1");
        }

        @Override
        public Mono<Void> process(ITemplateContext context, IModel model, IElementModelStructureHandler handler) {
            String tpl = Objects.toString(context.getVariable(ModelConst.TEMPLATE_ID), "").trim();
            if (!ARTICLE_TEMPLATES.contains(tpl)) {
                return Mono.empty();
            }
            return Mono.fromRunnable(() -> {
                IModelFactory f = context.getModelFactory();
                String v = "?v=" + version;
                Map<String, String> css = new LinkedHashMap<>();
                css.put("rel", "stylesheet");
                css.put("href", ASSETS + "card.css" + v);
                model.add(f.createStandaloneElementTag("link", css, AttributeValueQuotes.DOUBLE, false, true));

                Map<String, String> js = new LinkedHashMap<>();
                js.put("src", ASSETS + "card.js" + v);
                js.put("defer", "defer");
                js.put("data-music-card-api", "/music/v1/cards/");
                js.put("data-legacy-card-api", "/music/card/");
                model.add(f.createOpenElementTag("script", js, AttributeValueQuotes.DOUBLE, false));
                model.add(f.createCloseElementTag("script"));
            });
        }
    }

    @Component
    public static class MiniPlayerHeadProcessor implements TemplateHeadProcessor {
        private final String version;
        private final MusicSettings settings;

        public MiniPlayerHeadProcessor(PluginContext ctx, MusicSettings settings) {
            this.version = Objects.requireNonNullElse(ctx.getVersion(), "1");
            this.settings = settings;
        }

        @Override
        public Mono<Void> process(ITemplateContext context, IModel model, IElementModelStructureHandler handler) {
            return Mono.zip(settings.frontstage(), settings.player()).flatMap(tuple -> {
                var front = tuple.getT1();
                var cfg = tuple.getT2();
                if (!front.pageEnabled() && !cfg.enabled()) return Mono.empty();
                return Mono.fromRunnable(() -> {
                    IModelFactory f = context.getModelFactory();
                    String v = "?v=" + version;
                    if (front.pageEnabled()) {
                        Map<String, String> appJs = new LinkedHashMap<>();
                        appJs.put("type", "module");
                        appJs.put("src", ASSETS + "mini-player/appearance.js" + v);
                        appJs.put("data-ncm-appearance-source", "true");
                        model.add(f.createOpenElementTag("script", appJs, AttributeValueQuotes.DOUBLE, false));
                        model.add(f.createCloseElementTag("script"));
                    }
                    if (!cfg.enabled()) return;

                    Map<String, String> css = new LinkedHashMap<>();
                    css.put("rel", "stylesheet");
                    css.put("href", ASSETS + "mini-player/mini-player.css" + v);
                    model.add(f.createStandaloneElementTag("link", css, AttributeValueQuotes.DOUBLE, false, true));

                    Map<String, String> js = new LinkedHashMap<>();
                    js.put("type", "module");
                    js.put("src", ASSETS + "mini-player/index.js" + v);
                    js.put("data-position", cfg.position());
                    js.put("data-position-compact", cfg.compactPosition());
                    js.put("data-show-vinyl", String.valueOf(cfg.showMiniVinyl()));
                    js.put("data-auto-play", String.valueOf(cfg.autoPlayOnEnter()));
                    js.put("data-resume", String.valueOf(cfg.resumeAcrossPages()));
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
