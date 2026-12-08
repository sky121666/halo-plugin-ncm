package cn.sky.music.app;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.Track;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.theme.finders.Finder;

/**
 * 供任意 Halo 主题模板使用的只读多音源 Finder（Thymeleaf 变量名 {@code musicFinder}）。
 * <p>
 * 强制走游客或已发布 Showcase 展示态，超时 6 秒优雅返回空值/空列表，不阻断博客主题渲染。
 */
@Finder("musicFinder")
public class MusicFinder {

    private static final Duration TIMEOUT = Duration.ofSeconds(6);

    private final ProviderRegistry registry;
    private final MusicAccessService access;
    private final ReactiveExtensionClient client;

    public MusicFinder(ProviderRegistry registry, MusicAccessService access, ReactiveExtensionClient client) {
        this.registry = registry;
        this.access = access;
        this.client = client;
    }

    public List<MusicProvider.ProviderDescriptor> providers() {
        return List.copyOf(registry.descriptors());
    }

    public Flux<FeaturedPlaylist.Spec> featuredPlaylists() {
        return client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(f -> f.getSpec() != null && f.getSpec().isPublished())
            .map(FeaturedPlaylist::getSpec)
            .sort(Comparator.comparingInt(FeaturedPlaylist.Spec::getSortOrder))
            .timeout(TIMEOUT)
            .onErrorResume(e -> Flux.empty());
    }

    public Mono<Track> track(String providerId, String trackId) {
        return access.resolvePlaybackOrRead(providerId, null, RequestGuard.ResolvedCaller.anonymous(), false, false, null)
            .flatMap(auth -> auth.provider().capability(MusicProvider.CatalogCapability.class)
                .map(cap -> cap.getTracks(auth.callerContext(), List.of(trackId)))
                .orElseGet(() -> Mono.just(List.of())))
            .flatMap(list -> list.isEmpty() ? Mono.empty() : Mono.just(list.get(0)))
            .timeout(TIMEOUT)
            .onErrorResume(e -> Mono.empty());
    }

    public Mono<PlaylistDetail> playlist(String providerId, String playlistId, int limit) {
        int safe = Math.max(1, Math.min(limit, 200));
        ResourceRef ref = new ResourceRef(providerId, null, ResourceKind.PLAYLIST, playlistId);
        return access.resolvePlaybackOrRead(providerId, null, RequestGuard.ResolvedCaller.anonymous(), false, true, ref)
            .flatMap(auth -> auth.provider().capability(MusicProvider.CatalogCapability.class)
                .map(cap -> cap.getPlaylist(auth.callerContext(), playlistId, 0, safe))
                .orElseGet(Mono::empty))
            .timeout(TIMEOUT)
            .onErrorResume(e -> Mono.empty());
    }

    public Mono<SearchResult> searchTracks(String providerId, String query, int limit) {
        int safe = Math.max(1, Math.min(limit, 50));
        return access.resolvePlaybackOrRead(providerId, null, RequestGuard.ResolvedCaller.anonymous(), false, false, null)
            .flatMap(auth -> auth.provider().capability(MusicProvider.SearchCapability.class)
                .filter(cap -> !cap.requiresAccountForSearch())
                .map(cap -> cap.search(auth.callerContext(), query, SearchScope.TRACK, 0, safe))
                .orElseGet(Mono::empty))
            .timeout(TIMEOUT)
            .onErrorResume(e -> Mono.empty());
    }
}
