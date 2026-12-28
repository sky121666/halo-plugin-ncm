package cn.sky.music.app;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.ResourceRefCodec;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.SearchScope;
import cn.sky.music.spi.model.MusicModels.Track;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
 * <p>
 * NAS（{@link MusicProvider.ServerModel#ADMIN_MANAGED_SERVER}）不传 serverId 时，仅在
 * <b>恰好一个</b>已发布 Showcase 来源可唯一确定服务器时才自动解析；多个服务器发布同一歌单 ID
 * 时返回空，必须通过显式 serverId 或完整 {@link ResourceRef} 进入，绝不猜测服务器。
 */
@Finder("musicFinder")
public class MusicFinder {

    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final Duration PROVIDER_STATE_TTL = Duration.ofSeconds(30);
    private static final Duration PROVIDER_STATE_RETRY = Duration.ofSeconds(5);

    private final ProviderRegistry registry;
    private final MusicAccessService access;
    private final ReactiveExtensionClient client;
    private final MusicSettings settings;

    /**
     * 已确认禁用的音源 ID 快照。首次刷新完成前为空，即按注册表默认可见，
     * 避免在主题渲染线程上同步读取 {@link ProviderAccountPool}。
     */
    private final AtomicReference<Set<String>> disabledProviders = new AtomicReference<>(Set.of());
    private final AtomicLong providerStateNextRefreshNanos = new AtomicLong(System.nanoTime());
    private final AtomicBoolean providerStateRefreshing = new AtomicBoolean(false);

    @Autowired
    public MusicFinder(
        ProviderRegistry registry,
        MusicAccessService access,
        ReactiveExtensionClient client,
        ObjectProvider<MusicSettings> settingsProvider
    ) {
        this(registry, access, client, settingsProvider == null ? null : settingsProvider.getIfAvailable());
    }

    public MusicFinder(ProviderRegistry registry, MusicAccessService access, ReactiveExtensionClient client) {
        this(registry, access, client, (MusicSettings) null);
    }

    public MusicFinder(
        ProviderRegistry registry,
        MusicAccessService access,
        ReactiveExtensionClient client,
        MusicSettings settings
    ) {
        this.registry = registry;
        this.access = access;
        this.client = client;
        this.settings = settings;
    }

    /**
     * 按注册顺序返回当前启用（未被 {@code ProviderAccountPool.spec.enabled} 禁用）的音源描述。
     * <p>
     * 禁用状态由非阻塞异步快照维护，首次调用可能短暂包含尚未确认状态的源；本列表只表示可配置音源，
     * 不承诺游客可读，实际可读性由 {@link #track}、{@link #playlist} 等方法按策略校验。
     */
    public List<MusicProvider.ProviderDescriptor> providers() {
        maybeRefreshProviderState();
        Set<String> disabled = disabledProviders.get();
        return registry.descriptors().stream()
            .filter(descriptor -> !disabled.contains(descriptor.id()))
            .toList();
    }

    public Flux<FeaturedPlaylist.Spec> featuredPlaylists() {
        return client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(f -> f.getMetadata() == null || f.getMetadata().getDeletionTimestamp() == null)
            .filter(f -> f.getSpec() != null && f.getSpec().isPublished())
            .map(FeaturedPlaylist::getSpec)
            .sort(Comparator.comparingInt(FeaturedPlaylist.Spec::getSortOrder))
            .concatMap(spec -> access.withFeaturedCoverUrl(RequestGuard.ResolvedCaller.anonymous(), spec))
            .timeout(TIMEOUT)
            .onErrorResume(e -> Flux.empty());
    }

    /**
     * 读取曲目详情。公开源保持原语义；NAS 仅在已发布 Showcase 能唯一确定服务器时进入展示态。
     */
    public Mono<Track> track(String providerId, String trackId) {
        return trackInternal(providerId, null, trackId);
    }

    /**
     * 显式指定 NAS 服务器读取曲目详情。serverId 为空时与 {@link #track(String, String)} 相同，
     * 仍要求曲目位于该服务器已发布的 Showcase 歌单内。
     */
    public Mono<Track> trackOnServer(String providerId, String serverId, String trackId) {
        return trackInternal(providerId, normalizeServerId(serverId), trackId);
    }

    /**
     * 从完整编码 {@link ResourceRef}（例如 {@code FeaturedPlaylist.Spec.encodedRef} 或其曲目引用）
     * 读取曲目详情，必须为 {@link ResourceKind#TRACK}。
     */
    public Mono<Track> trackByRef(String encodedRef) {
        return Mono.defer(() -> {
            ResourceRef ref = decodeRef(encodedRef, ResourceKind.TRACK);
            return trackByRef(ref);
        }).timeout(TIMEOUT).onErrorResume(e -> Mono.empty());
    }

    /**
     * 读取歌单。公开源保持原语义；NAS 仅在已发布 Showcase 能唯一确定服务器时进入展示态。
     */
    public Mono<PlaylistDetail> playlist(String providerId, String playlistId, int limit) {
        int safe = clampLimit(limit, 1, 200);
        return Mono.defer(() -> {
            if (isBlank(providerId) || isBlank(playlistId)) {
                return Mono.empty();
            }
            return resolveServer(providerId, playlistId)
                .flatMap(resolution -> resolution.resolved()
                    ? playlistInternal(new ResourceRef(providerId, resolution.serverId(),
                        ResourceKind.PLAYLIST, playlistId), safe)
                    : Mono.empty());
        }).timeout(TIMEOUT).onErrorResume(e -> Mono.empty());
    }

    /**
     * 显式指定 NAS 服务器读取歌单。serverId 为空时与 {@link #playlist(String, String, int)} 相同，
     * 仍要求歌单已发布在该服务器的 Showcase 中。
     */
    public Mono<PlaylistDetail> playlistOnServer(String providerId, String serverId, String playlistId, int limit) {
        int safe = clampLimit(limit, 1, 200);
        return Mono.defer(() -> {
            if (isBlank(providerId) || isBlank(playlistId)) {
                return Mono.empty();
            }
            String normalized = normalizeServerId(serverId);
            if (normalized != null) {
                return playlistInternal(new ResourceRef(providerId, normalized,
                    ResourceKind.PLAYLIST, playlistId), safe);
            }
            return resolveServer(providerId, playlistId)
                .flatMap(resolution -> resolution.resolved()
                    ? playlistInternal(new ResourceRef(providerId, resolution.serverId(),
                        ResourceKind.PLAYLIST, playlistId), safe)
                    : Mono.empty());
        }).timeout(TIMEOUT).onErrorResume(e -> Mono.empty());
    }

    /**
     * 从完整编码 {@link ResourceRef}（例如 {@code FeaturedPlaylist.Spec.encodedRef}）读取歌单，
     * 必须为 {@link ResourceKind#PLAYLIST}。NAS 引用必须携带 serverId，并由发布范围复核。
     */
    public Mono<PlaylistDetail> playlistByRef(String encodedRef, int limit) {
        int safe = clampLimit(limit, 1, 200);
        return Mono.defer(() -> {
            ResourceRef ref = decodeRef(encodedRef, ResourceKind.PLAYLIST);
            return playlistInternal(ref, safe);
        }).timeout(TIMEOUT).onErrorResume(e -> Mono.empty());
    }

    /**
     * 公开源游客搜索。遵循 {@code frontstage.publicSearchAudience}（当配置为非 {@code ALL} 时拒绝游客搜索）；
     * NAS Showcase 不支持搜索：不传 serverId，避免借展示态打开私有全库，因此 NAS 源在此方法中始终返回空。
     */
    public Mono<SearchResult> searchTracks(String providerId, String query, int limit) {
        int safe = clampLimit(limit, 1, 50);
        Mono<Boolean> searchAllowed = settings == null
            ? Mono.just(true)
            : settings.frontstage().map(cfg -> "ALL".equalsIgnoreCase(cfg.publicSearchAudience()));
        return searchAllowed
            .filter(Boolean::booleanValue)
            .flatMap(ignored -> access.resolvePlaybackOrRead(providerId, null,
                    RequestGuard.ResolvedCaller.anonymous(), false, false, null)
                .flatMap(auth -> auth.provider().capability(MusicProvider.SearchCapability.class)
                    .filter(cap -> !cap.requiresAccountForSearch())
                    .map(cap -> cap.search(auth.callerContext(), query, SearchScope.TRACK, 0, safe)
                        .map(res -> access.withCoverUrls(auth, res)))
                    .orElseGet(Mono::empty)))
            .timeout(TIMEOUT)
            .onErrorResume(e -> Mono.empty());
    }

    private Mono<Track> trackInternal(String providerId, String serverId, String trackId) {
        return Mono.defer(() -> {
            if (isBlank(providerId) || isBlank(trackId)) {
                return Mono.empty();
            }
            if (serverId != null) {
                return trackByRef(new ResourceRef(providerId, serverId, ResourceKind.TRACK, trackId));
            }
            return resolveServer(providerId, null)
                .flatMap(resolution -> resolution.resolved()
                    ? trackByRef(new ResourceRef(providerId, resolution.serverId(),
                        ResourceKind.TRACK, trackId))
                    : Mono.empty());
        }).timeout(TIMEOUT).onErrorResume(e -> Mono.empty());
    }

    private Mono<Track> trackByRef(ResourceRef ref) {
        return access.resolvePlaybackOrRead(ref.provider(), ref.serverId(),
                RequestGuard.ResolvedCaller.anonymous(), false, true, ref)
            .flatMap(auth -> auth.provider().capability(MusicProvider.CatalogCapability.class)
                .map(cap -> cap.getTracks(auth.callerContext(), List.of(ref.itemId()))
                    .flatMap(list -> list.isEmpty()
                        ? Mono.empty()
                        : Mono.just(access.withCoverUrl(auth, list.get(0)))))
                .orElseGet(Mono::empty));
    }

    private Mono<PlaylistDetail> playlistInternal(ResourceRef ref, int limit) {
        return access.resolvePlaybackOrRead(ref.provider(), ref.serverId(),
                RequestGuard.ResolvedCaller.anonymous(), false, true, ref)
            .flatMap(auth -> auth.provider().capability(MusicProvider.CatalogCapability.class)
                .map(cap -> access.readPlaylist(auth, ref, cap, 0, limit)
                    .map(pl -> access.withCoverUrls(auth, pl)))
                .orElseGet(Mono::empty));
    }

    /**
     * 仅从<b>已发布且启用 Showcase</b>的精选歌单推导服务器；固定上游源直接使用 null serverId。
     * 无法唯一确定时返回未解析，调用方必须返回空而不是任意挑选服务器。
     */
    private Mono<ServerResolution> resolveServer(String providerId, String playlistId) {
        var provider = registry.find(providerId);
        if (provider.isEmpty()) {
            return Mono.just(ServerResolution.unresolved());
        }
        if (provider.get().descriptor().serverModel() == MusicProvider.ServerModel.FIXED_UPSTREAM) {
            return Mono.just(new ServerResolution(null, true));
        }
        return client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(f -> f.getMetadata() == null || f.getMetadata().getDeletionTimestamp() == null)
            .mapNotNull(FeaturedPlaylist::getSpec)
            .filter(spec -> spec.isPublished() && spec.isUsesShowcase())
            .filter(spec -> providerId.equals(spec.getProviderId()))
            .filter(spec -> playlistId == null || playlistId.equals(spec.getPlaylistId()))
            .mapNotNull(MusicFinder::serverIdOf)
            .filter(serverId -> !isBlank(serverId))
            .distinct()
            .take(2)
            .collectList()
            .map(serverIds -> serverIds.size() == 1
                ? new ServerResolution(serverIds.get(0), true)
                : ServerResolution.unresolved());
    }

    private static String serverIdOf(FeaturedPlaylist.Spec spec) {
        String serverId = spec.getServerId();
        if (!isBlank(serverId)) {
            return serverId;
        }
        try {
            return ResourceRefCodec.decode(spec.getEncodedRef()).serverId();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static ResourceRef decodeRef(String encodedRef, ResourceKind expectedKind) {
        if (isBlank(encodedRef)) {
            throw new MusicException(MusicErrorCode.INVALID_REF, "Missing encoded ResourceRef");
        }
        ResourceRef ref = ResourceRefCodec.decode(encodedRef);
        if (ref.kind() != expectedKind) {
            throw new MusicException(MusicErrorCode.INVALID_REF,
                "Expected " + expectedKind + " ResourceRef but got " + ref.kind());
        }
        return ref;
    }

    private void maybeRefreshProviderState() {
        long now = System.nanoTime();
        if (now - providerStateNextRefreshNanos.get() < 0) {
            return;
        }
        if (!providerStateRefreshing.compareAndSet(false, true)) {
            return;
        }
        // 先占住重试窗口，订阅或读取失败时不会让每次模板调用都触发外部读取。
        providerStateNextRefreshNanos.set(now + PROVIDER_STATE_RETRY.toNanos());
        refreshProviderState().subscribe(ignored -> {
        }, ignored -> {
        });
    }

    /**
     * 异步刷新音源启停快照。读取失败时保留上一份快照，并在短窗口后重试。
     * 包可见以便同包测试在断言前等待首次刷新完成。
     */
    Mono<Void> refreshProviderState() {
        return Mono.defer(() -> client.listAll(ProviderAccountPool.class,
                ListOptions.builder().build(), Sort.unsorted())
            .filter(pool -> pool.getSpec() != null && !isBlank(pool.getSpec().getProviderId())
                && pool.getMetadata() != null && pool.getMetadata().getDeletionTimestamp() == null
                && ProviderAccountPool.poolName(pool.getSpec().getProviderId()).equals(pool.getMetadata().getName()))
            .map(ProviderAccountPool::getSpec)
            .filter(spec -> !isBlank(spec.getProviderId()))
            .collectList()
            .doOnNext(specs -> {
                Set<String> disabled = specs.stream()
                    .filter(spec -> !spec.isEnabled())
                    .map(ProviderAccountPool.Spec::getProviderId)
                    .collect(Collectors.toUnmodifiableSet());
                disabledProviders.set(disabled);
                providerStateNextRefreshNanos.set(System.nanoTime() + PROVIDER_STATE_TTL.toNanos());
            })
            .then())
            .timeout(TIMEOUT)
            .doOnError(e -> providerStateNextRefreshNanos.set(System.nanoTime() + PROVIDER_STATE_RETRY.toNanos()))
            .doFinally(signal -> providerStateRefreshing.set(false))
            .onErrorResume(e -> Mono.empty());
    }

    private static int clampLimit(int limit, int min, int max) {
        return Math.max(min, Math.min(limit, max));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String normalizeServerId(String serverId) {
        return isBlank(serverId) ? null : serverId.trim();
    }

    private record ServerResolution(String serverId, boolean resolved) {
        static ServerResolution unresolved() {
            return new ServerResolution(null, false);
        }
    }
}
