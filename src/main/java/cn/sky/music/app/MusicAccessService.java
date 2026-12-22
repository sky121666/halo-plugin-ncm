package cn.sky.music.app;

import cn.sky.music.core.ProviderRegistry;
import cn.sky.music.core.cache.HierarchicalCache;
import cn.sky.music.core.model.FeaturedPlaylist;
import cn.sky.music.core.model.ServerDefinition;
import cn.sky.music.core.pool.AccountPoolService;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.pool.ProviderAccountPool.Binding;
import cn.sky.music.core.pool.ProviderAccountPool.BindingStatus;
import cn.sky.music.core.pool.ProviderAccountPool.LibraryWriteMode;
import cn.sky.music.core.pool.ProviderAccountPool.ProfileSummary;
import cn.sky.music.core.pool.ProviderAccountPool.ServerEntry;
import cn.sky.music.core.pool.ProviderAccountPool.ServerStatus;
import cn.sky.music.core.pool.ProviderAccountPool.ShowcaseEntry;
import cn.sky.music.core.pool.ProviderAccountPool.Spec;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.core.security.AudiencePolicy.RuleAction;
import cn.sky.music.core.security.MediaTicketService;
import cn.sky.music.core.security.V1SecretStore;
import cn.sky.music.spi.CoverMediaVariants;
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.MusicProvider.CatalogCapability;
import cn.sky.music.spi.MusicProvider.Operation;
import cn.sky.music.spi.ResourceKind;
import cn.sky.music.spi.ResourceRef;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels.Delivery;
import cn.sky.music.spi.model.MediaModels.IdentityKind;
import cn.sky.music.spi.model.MediaModels.PlayResolution;
import cn.sky.music.spi.model.MediaModels.SameOriginMediaRef;
import cn.sky.music.spi.model.MusicModels.AlbumDetail;
import cn.sky.music.spi.model.MusicModels.AlbumSummary;
import cn.sky.music.spi.model.MusicModels.ArtistDetail;
import cn.sky.music.spi.model.MusicModels.ArtistSummary;
import cn.sky.music.spi.model.MusicModels.CloudCollection;
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
import cn.sky.music.spi.model.MusicModels.ExploreItem;
import cn.sky.music.spi.model.MusicModels.ExploreItemsPage;
import cn.sky.music.spi.model.MusicModels.ExplorePage;
import cn.sky.music.spi.model.MusicModels.ExploreSection;
import cn.sky.music.spi.model.MusicModels.ListeningRankCollection;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 全链路统一鉴权与上下文解析服务（被 {@code /apis/**}、{@code /music/v1/**}、{@code musicFinder}、
 * {@code LegacyNcmCardAdapter} 与每次 {@code Range}/封面/歌词代理请求共同调用）。
 */
@Component
public class MusicAccessService {

    public static final Duration TICKET_TTL = Duration.ofMinutes(10);
    static final int MAX_PLAYLIST_OFFSET = 10_000;
    static final int MAX_PLAYLIST_PAGE_SIZE = 500;
    private static final Duration SHOWCASE_SNAPSHOT_TTL = Duration.ofMinutes(1);
    private static final int MAX_SHOWCASE_SNAPSHOTS = 256;
    private static final int MAX_SHOWCASE_COLD_PAGES = 32;
    /** 过期票据仅在有限窗口内用于按需续签封面地址，绝不用于获取字节。 */
    static final Duration COVER_RENEWAL_WINDOW = Duration.ofMinutes(10);

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final V1SecretStore secretStore;
    private final ReactiveExtensionClient client;
    private final MediaTicketService ticketService;
    private final HaloCoverProxy coverProxy;
    private final MusicProvider.MusicClock clock;
    private final HierarchicalCache<Object> cache;
    /** 以展示凭据及发布记录的版本为边界保存白名单，读写与撤销共用同一把锁。 */
    private final Map<ShowcasePlaylist, ShowcaseSnapshot> showcasePlaylistItems = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<ShowcasePlaylist, ShowcaseSnapshot> eldest) {
            return size() > MAX_SHOWCASE_SNAPSHOTS;
        }
    };
    /** 兼容单测或直登项（serverId -> Set<itemId or kind:itemId>）。 */
    private final Map<String, Set<String>> showcaseDirectItems = new ConcurrentHashMap<>();

    public MusicAccessService(
        ProviderRegistry registry,
        AccountPoolService poolService,
        V1SecretStore secretStore,
        ReactiveExtensionClient client,
        MediaTicketService ticketService,
        MusicProvider.MusicClock clock
    ) {
        this.registry = registry;
        this.poolService = poolService;
        this.secretStore = secretStore;
        this.client = client;
        this.ticketService = ticketService;
        this.coverProxy = new HaloCoverProxy(ticketService);
        this.clock = clock;
        this.cache = new HierarchicalCache<>(4096, clock);
    }

    public record AuthorizedContext(
        MusicProvider provider,
        ProviderAccountPool.Spec poolSpec,
        CallerContext callerContext,
        long authzEpoch,
        long showcaseEpoch,
        boolean revocable
    ) {
        public <T extends MusicProvider.ProviderCapability> T operation(Operation operation, Class<T> capability) {
            if (!operation.supportedBy(provider)) {
                throw operation.unsupported();
            }
            if (operation == Operation.CLOUD_PLAYBACK && !poolSpec.isCloudPlaybackEnabled()) {
                throw new MusicException(MusicErrorCode.CLOUD_PLAYBACK_DISABLED, "站点已关闭此音源的云盘播放");
            }
            return provider.capability(capability).orElseThrow(operation::unsupported);
        }

        public String cacheControl(long publicEdgeSeconds) {
            if (revocable) {
                return callerContext.identityKind() == IdentityKind.SHOWCASE
                    ? HierarchicalCache.CACHE_CONTROL_NO_STORE
                    : HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE;
            }
            // 受众受限（非 ALL）的公开源目录严禁进入共享 CDN/代理缓存
            if (poolSpec == null || poolSpec.toPublicReadRule().mode() != AudiencePolicy.Mode.ALL) {
                return HierarchicalCache.CACHE_CONTROL_PRIVATE_NO_STORE;
            }
            return publicEdgeSeconds > 0
                ? "public, max-age=0, s-maxage=" + publicEdgeSeconds
                : HierarchicalCache.CACHE_CONTROL_NO_STORE;
        }
    }

    public HierarchicalCache<Object> cache() {
        return cache;
    }

    private record ShowcaseSource(String provider, String serverId, long poolEpoch, long showcaseEpoch, String secretName) {
        private ShowcaseSource(String provider, String serverId, Spec spec, ShowcaseEntry sc) {
            this(provider, serverId, spec.getAuthzEpoch(), sc.getShowcaseEpoch(), sc.getSecretName());
        }
    }

    private record PublicationVersion(String name, Instant createdAt, Long version) {
    }

    private record ShowcasePlaylist(ShowcaseSource source, String id, Set<PublicationVersion> publications) {
    }

    private record PlaylistVersion(String revision, int total) {
    }

    private static final class ShowcaseSnapshot {
        private final Instant expiresAt;
        private final TreeMap<Integer, Set<ResourceRef>> rows = new TreeMap<>();
        private final Map<Integer, ResourceRef> covers = new HashMap<>();
        private final Set<ResourceRef> items = new HashSet<>();
        private final Set<String> seenRevisions = new HashSet<>();
        private PlaylistVersion version;
        private long startedReads;
        private long latestRead;
        private long firstEligibleRead;
        private int firstMissingOffset;
        private int endOffset = MAX_PLAYLIST_OFFSET + MAX_PLAYLIST_PAGE_SIZE;

        private ShowcaseSnapshot(Instant expiresAt) {
            this.expiresAt = expiresAt;
        }

        private void resetItems() {
            rows.clear();
            covers.clear();
            items.clear();
            version = null;
            firstMissingOffset = 0;
            endOffset = MAX_PLAYLIST_OFFSET + MAX_PLAYLIST_PAGE_SIZE;
        }

        private void recordUnavailable(long read) {
            if (read < latestRead) return;
            resetItems();
            firstEligibleRead = read;
            latestRead = read;
            endOffset = 0;
        }

        private boolean conflicts(int offset, PlaylistVersion observed, int observedEnd,
            ResourceRef cover, List<Set<ResourceRef>> pageRows) {
            if (!version.equals(observed) || !rows.tailMap(observedEnd).isEmpty()
                || (!pageRows.isEmpty() && offset + pageRows.size() > endOffset)
                || (covers.containsKey(offset) && !Objects.equals(covers.get(offset), cover))) {
                return true;
            }
            for (int i = 0; i < pageRows.size(); i++) {
                var existing = rows.get(offset + i);
                if (existing != null && !existing.equals(pageRows.get(i))) return true;
            }
            return false;
        }

        private void record(long read, int offset, PlaylistDetail detail, List<Set<ResourceRef>> pageRows) {
            if (read < firstEligibleRead) return;
            PlaylistSummary summary = detail.summary();
            String revision = summary == null ? null : summary.revision();
            var observed = new PlaylistVersion(revision, detail.total());
            ResourceRef cover = summary == null ? null : summary.coverProxyRef();
            int observedEnd = detail.total() >= 0 ? detail.total()
                : detail.hasMore() ? MAX_PLAYLIST_OFFSET + MAX_PLAYLIST_PAGE_SIZE : offset + pageRows.size();
            boolean newRevision = revision != null && !revision.isBlank() && !seenRevisions.contains(revision);
            if (version != null && conflicts(offset, observed, observedEnd, cover, pageRows)) {
                // 晚到的旧版本不能替换新快照；可识别的新版本允许并发页乱序到达。
                if (read < latestRead) return;
                resetItems();
                if (!newRevision) firstEligibleRead = read;
            } else if (version == null) {
                endOffset = MAX_PLAYLIST_OFFSET + MAX_PLAYLIST_PAGE_SIZE;
            }
            if (newRevision) seenRevisions.add(revision);
            version = observed;
            latestRead = Math.max(latestRead, read);
            endOffset = Math.min(endOffset, observedEnd);
            covers.put(offset, cover);
            if (cover != null) items.add(cover);
            for (int i = 0; i < pageRows.size(); i++) {
                var resources = pageRows.get(i);
                rows.put(offset + i, resources);
                items.addAll(resources);
            }
            while (firstMissingOffset < endOffset && rows.containsKey(firstMissingOffset)) {
                firstMissingOffset++;
            }
        }
    }

    /** 目录和卡片共用展示歌单的读取与分页登记。个人和游客路径原样走 provider。 */
    Mono<PlaylistDetail> readPlaylist(AuthorizedContext auth, ResourceRef ref, CatalogCapability catalog,
        int offset, int limit) {
        var ctx = auth.callerContext();
        if (ctx.identityKind() != IdentityKind.SHOWCASE) {
            return catalog.getPlaylist(ctx, ref.itemId(), offset, limit);
        }
        var source = new ShowcaseSource(ref.provider(), ref.serverId(), auth.poolSpec(),
            auth.poolSpec().getShowcaseBindings().get(ref.serverId()));
        return confirmedSnapshotPublications(source, playlist -> playlist.id().equals(ref.itemId()))
            .flatMap(confirmed -> confirmed.isEmpty()
                ? publishedShowcasePlaylists(source).filter(pl -> pl.id().equals(ref.itemId())).next()
                : Mono.just(confirmed.getFirst()))
            .switchIfEmpty(Mono.error(unpublishedShowcasePlaylist()))
            .flatMap(playlist -> readShowcasePlaylist(ctx, catalog, playlist, offset, limit));
    }

    private Mono<PlaylistDetail> readShowcasePlaylist(CallerContext ctx, CatalogCapability catalog,
        ShowcasePlaylist playlist, int offset, int limit) {
        return Mono.defer(() -> {
            ShowcaseSnapshot snapshot;
            long read;
            synchronized (showcasePlaylistItems) {
                snapshot = currentShowcaseSnapshot(playlist);
                if (snapshot == null) {
                    snapshot = new ShowcaseSnapshot(clock.now().plus(SHOWCASE_SNAPSHOT_TTL));
                    showcasePlaylistItems.put(playlist, snapshot);
                }
                read = ++snapshot.startedReads;
            }
            ShowcaseSnapshot started = snapshot;
            return Mono.defer(() -> catalog.getPlaylist(ctx, playlist.id(), offset, limit))
                .doOnNext(detail -> recordShowcasePlaylistItems(playlist, started, read, offset, detail))
                .doOnError(MusicException.class, error -> revokeUnavailableShowcasePlaylist(playlist, started, read, error));
        });
    }

    private void revokeUnavailableShowcasePlaylist(ShowcasePlaylist playlist, ShowcaseSnapshot snapshot,
        long read, MusicException error) {
        switch (error.errorCode()) {
            case NOT_FOUND, GONE, FORBIDDEN, REBIND_REQUIRED -> {
                synchronized (showcasePlaylistItems) {
                    if (currentShowcaseSnapshot(playlist) == snapshot) {
                        snapshot.recordUnavailable(read);
                    }
                }
            }
            default -> { }
        }
    }

    private void recordShowcasePlaylistItems(ShowcasePlaylist playlist, ShowcaseSnapshot snapshot,
        long read, int offset, PlaylistDetail detail) {
        var rows = detail.tracks().stream().map(MusicAccessService::showcaseTrackItems).toList();
        synchronized (showcasePlaylistItems) {
            if (currentShowcaseSnapshot(playlist) == snapshot) {
                snapshot.record(read, offset, detail, rows);
            }
        }
    }

    private static Set<ResourceRef> showcaseTrackItems(Track track) {
        Set<ResourceRef> refs = new HashSet<>();
        ResourceRef ref = track.ref();
        if (ref != null) {
            refs.add(ref);
            if (ref.kind() == ResourceKind.TRACK) {
                refs.add(new ResourceRef(ref.provider(), ref.serverId(), ResourceKind.MEDIA, ref.itemId()));
            }
        }
        if (track.coverProxyRef() != null) refs.add(track.coverProxyRef());
        if (track.album() != null && track.album().coverProxyRef() != null) refs.add(track.album().coverProxyRef());
        track.artists().stream().map(ArtistSummary::avatarProxyRef).filter(Objects::nonNull).forEach(refs::add);
        return refs;
    }

    /** 调用者持有白名单锁。快照过期后，后续请求按当前歌单重新验证。 */
    private ShowcaseSnapshot currentShowcaseSnapshot(ShowcasePlaylist playlist) {
        ShowcaseSnapshot snapshot = showcasePlaylistItems.get(playlist);
        if (snapshot != null && !clock.now().isBefore(snapshot.expiresAt)) {
            showcasePlaylistItems.remove(playlist);
            return null;
        }
        return snapshot;
    }

    /** 兼容辅助：直接登记允许的 Showcase 子资源 ID（仅供内部或单元测试）。 */
    public void recordShowcasePublishedItems(String serverId, Set<String> itemIds) {
        if (serverId == null || itemIds == null || itemIds.isEmpty()) return;
        showcaseDirectItems.computeIfAbsent(serverId, k -> ConcurrentHashMap.newKeySet()).addAll(itemIds);
    }

    /** 撤下/删除单张 Showcase 精选歌单时立即回收其子资源白名单。 */
    public void evictShowcasePlaylist(String serverId, String playlistId) {
        if (serverId == null || playlistId == null) return;
        synchronized (showcasePlaylistItems) {
            showcasePlaylistItems.keySet().removeIf(pl -> serverId.equals(pl.source().serverId()) && playlistId.equals(pl.id()));
        }
    }

    public void clearShowcasePublishedItems(String serverId) {
        if (serverId != null) {
            synchronized (showcasePlaylistItems) {
                showcasePlaylistItems.keySet().removeIf(pl -> serverId.equals(pl.source().serverId()));
            }
            showcaseDirectItems.remove(serverId);
        }
    }

    private static String showcaseKey(ResourceRef ref) {
        return ref.kind().slug() + ":" + ref.itemId();
    }

    /** 解析公开/自动身份上下文：优先使用本人有效绑定；否则按源类型降级为纯游客或已启用的 Showcase 展示号。 */
    public Mono<AuthorizedContext> resolvePlaybackOrRead(
        String providerId,
        String serverId,
        RequestGuard.ResolvedCaller caller,
        boolean preferPersonal,
        boolean requirePublishedShowcaseScope,
        ResourceRef requestedRef
    ) {
        return resolvePlaybackOrRead(providerId, serverId, caller, preferPersonal, requirePublishedShowcaseScope, requestedRef, true);
    }

    public Mono<AuthorizedContext> resolveDiscovery(String providerId, String serverId, RequestGuard.ResolvedCaller caller) {
        return resolvePlaybackOrRead(providerId, serverId, caller, true, false, null, false);
    }

    private Mono<AuthorizedContext> resolvePlaybackOrRead(
        String providerId,
        String serverId,
        RequestGuard.ResolvedCaller caller,
        boolean preferPersonal,
        boolean requirePublishedShowcaseScope,
        ResourceRef requestedRef,
        boolean allowShowcase
    ) {
        MusicProvider provider = registry.require(providerId);
        return poolService.getOrCreatePool(providerId).flatMap(pool -> {
            Spec spec = pool.getSpec();
            if (!spec.isEnabled()) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Provider is disabled"));
            }
            if (serverId != null) {
                ServerEntry se = spec.getServers().get(serverId);
                if (se == null || se.getStatus() != ServerStatus.ACTIVE) {
                    return Mono.error(new MusicException(MusicErrorCode.GONE, "NAS server retired or unavailable"));
                }
            }
            // 1. 若调用者已登录且偏好个人态，尝试使用本人绑定（绝不借用他人账号，且防御性检查黑名单！）
            if (preferPersonal && caller.authenticated() && !spec.getDeniedOwners().containsKey(caller.ownerKey())) {
                Binding b = spec.getBindings().get(caller.ownerKey());
                if (b != null && (serverId == null || Objects.equals(serverId, b.getServerId()))) {
                    if (b.getStatus() == BindingStatus.REBIND_REQUIRED) {
                        if (provider.descriptor().accessModel() == MusicProvider.AccessModel.ACCOUNT_ONLY) {
                            return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Account requires rebind"));
                        }
                    } else if (AudiencePolicy.matches(spec.toBindRule(), RuleAction.LIBRARY_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)) {
                        return buildUserContext(provider, spec, caller.ownerKey(), b);
                    }
                }
            }
            // 2. 公开读策略检查
            if (!AudiencePolicy.matches(spec.toPublicReadRule(), RuleAction.PUBLIC_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Public read denied by provider policy"));
            }
            // 3. 公开游客源 -> 强制纯游客（绝不带任何个人凭据）
            if (provider.descriptor().accessModel() == MusicProvider.AccessModel.PUBLIC_GUEST_AND_ACCOUNT) {
                return Mono.just(new AuthorizedContext(
                    provider, spec, CallerContext.guest(Map.of()), spec.getAuthzEpoch(), 0L, false));
            }
            // 4. 支持独立只读 Showcase 的私有源
            if (provider.descriptor().accessModel() == MusicProvider.AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE && serverId != null) {
                if (!allowShowcase) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Showcase only allows published resources"));
                }
                ShowcaseEntry sc = spec.getShowcaseBindings().get(serverId);
                if (sc == null || !sc.isActive() || sc.getSecretName() == null) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Showcase is disabled for this server"));
                }
                Mono<Void> scopeCheck = requirePublishedShowcaseScope && requestedRef != null
                    ? assertPublishedInShowcase(providerId, serverId, requestedRef, provider, spec, sc)
                    : Mono.empty();
                return scopeCheck.then(buildShowcaseContext(provider, spec, serverId, sc));
            }
            return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Provider requires personal account binding"));
        });
    }

    /** 严格解析个人曲库上下文（只读或写入；写操作复查 {@code libraryWrite} 与 {@code BIND} 资格）。 */
    public Mono<AuthorizedContext> resolvePersonal(
        String providerId,
        RequestGuard.ResolvedCaller caller,
        boolean write
    ) {
        return resolvePersonal(providerId, null, null, caller, write);
    }

    public Mono<AuthorizedContext> resolvePersonal(
        String providerId,
        String requestedServerId,
        String expectedBindingId,
        RequestGuard.ResolvedCaller caller,
        boolean write
    ) {
        return resolvePersonalBinding(providerId, serverId -> requestedServerId == null || requestedServerId.equals(serverId),
            expectedBindingId, caller, write);
    }

    private Mono<AuthorizedContext> resolvePersonalBinding(
        String providerId,
        Predicate<String> matchesServer,
        String expectedBindingId,
        RequestGuard.ResolvedCaller caller,
        boolean write
    ) {
        if (!caller.authenticated()) {
            return Mono.error(new MusicException(MusicErrorCode.AUTH_REQUIRED, "Login required"));
        }
        MusicProvider provider = registry.require(providerId);
        return poolService.getOrCreatePool(providerId).flatMap(pool -> {
            Spec spec = pool.getSpec();
            if (!spec.isEnabled()) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Provider disabled"));
            }
            if (spec.getDeniedOwners().containsKey(caller.ownerKey())) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "User is denied on this provider"));
            }
            if (write) {
                if (spec.getLibraryWriteMode() == LibraryWriteMode.DISABLED) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Library write disabled"));
                }
                if (spec.getLibraryWriteMode() == LibraryWriteMode.ADMIN_ONLY
                    && !AudiencePolicy.isEffectiveSuperAdmin(caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Library write restricted to admin"));
                }
                // 写动作必须复查 BIND 资格
                if (!AudiencePolicy.matches(spec.toBindRule(), RuleAction.BIND, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Bind eligibility revoked"));
                }
            } else if (!AudiencePolicy.matches(spec.toBindRule(), RuleAction.LIBRARY_READ, caller.roles(),
                RequestGuard.DEFAULT_ROLE_CONTAINS)) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Library read denied by provider policy"));
            }
            Binding b = spec.getBindings().get(caller.ownerKey());
            if (expectedBindingId != null && (b == null || !Objects.equals(expectedBindingId, b.getBindingId()))) {
                return Mono.error(new MusicException(MusicErrorCode.AUTH_EXPIRED, "Account binding changed"));
            }
            if (b == null) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "No active binding for provider: " + providerId));
            }
            if (!matchesServer.test(b.getServerId())) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Resource server does not match the personal binding"));
            }
            if (b.getStatus() == BindingStatus.REBIND_REQUIRED) {
                return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Please rebind account"));
            }
            return buildUserContext(provider, spec, caller.ownerKey(), b);
        });
    }

    public Mono<AuthorizedContext> resolveBoundResource(
        ResourceRef ref, String expectedBindingId, RequestGuard.ResolvedCaller caller
    ) {
        return resolvePersonalBinding(ref.provider(), serverId -> Objects.equals(ref.serverId(), serverId),
            expectedBindingId, caller, false);
    }

    /** 为 {@link SameOriginMediaRef} 签发短寿命防篡改票据（每次 Range 取件仍实时复核）。 */
    public String issueMediaTicket(AuthorizedContext auth, ResourceRef ref) {
        return ticketService.issue(mediaClaims(auth, ref));
    }

    private MediaTicketService.TicketClaims mediaClaims(AuthorizedContext auth, ResourceRef ref) {
        String scope = switch (auth.callerContext().identityKind()) {
            case GUEST -> "guest";
            case SHOWCASE -> "showcase";
            case USER -> auth.callerContext().ownerKey();
        };
        return new MediaTicketService.TicketClaims(
            scope,
            auth.callerContext().bindingId(),
            auth.authzEpoch(),
            auth.showcaseEpoch(),
            auth.poolSpec().getAuthzEpoch(),
            ref,
            clock.now().plus(TICKET_TTL));
    }

    /** 将 {@link PlayResolution} 转为对外 DTO（自动把 {@link SameOriginMediaRef} 挂上同源代理路径与票据）。 */
    public Map<String, Object> toPlayDto(AuthorizedContext auth, PlayResolution res) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("status", res.status().name());
        dto.put("requestedQuality", res.requestedQuality());
        dto.put("actualQuality", res.actualQuality());
        dto.put("codec", res.codec());
        dto.put("container", res.container());
        dto.put("bitrate", res.bitrate());
        dto.put("replayGainDb", res.replayGainDb());
        dto.put("expiresAt", res.expiresAt());
        dto.put("identityKind", res.identityKind().name());
        dto.put("message", res.message());
        if (res.failure() != null) {
            var failure = res.failure();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("reason", failure.reason().name());
            if (failure.likelyCause() != null) detail.put("likelyCause", failure.likelyCause().name());
            if (failure.retryAfterSeconds() != null) detail.put("retryAfterSeconds", failure.retryAfterSeconds());
            if (failure.upstreamCode() != null) detail.put("upstreamCode", failure.upstreamCode());
            dto.put("failure", detail);
            return dto;
        }
        if (res.trial() != null) {
            Map<String, Object> trialMap = new LinkedHashMap<>();
            trialMap.put("originStartMs", res.trial().originStartMs());
            trialMap.put("originEndMs", res.trial().originEndMs());
            trialMap.put("durationMs", res.trial().durationMs());
            dto.put("trial", trialMap);
        }
        Delivery d = res.delivery();
        if (d instanceof cn.sky.music.spi.model.MediaModels.DirectHttpsUrl direct) {
            dto.put("deliveryType", "direct");
            dto.put("url", direct.url());
            dto.put("corsSafe", direct.corsSafe());
        } else if (d instanceof SameOriginMediaRef proxy) {
            String encoded = cn.sky.music.spi.ResourceRefCodec.encode(proxy.mediaRef());
            var claims = mediaClaims(auth, proxy.mediaRef());
            Instant ticketExpiry = Instant.ofEpochSecond(claims.expiresAt().getEpochSecond());
            if (res.expiresAt() == null || ticketExpiry.isBefore(res.expiresAt())) {
                dto.put("expiresAt", ticketExpiry);
            }
            dto.put("deliveryType", "proxy");
            dto.put("url", "/music/v1/media/" + encoded + "?ticket=" + ticketService.issue(claims));
            dto.put("contentTypeHint", proxy.contentTypeHint());
            dto.put("revocable", proxy.revocable());
        }
        return dto;
    }

    /** 为需要代理的封面签发短票据，并为固定音源提供 Folia 封面变体信息。 */
    public String resolveCoverUrl(AuthorizedContext auth, String existingUrl, ResourceRef coverProxyRef) {
        return resolveCoverUrl(auth, existingUrl, coverProxyRef, !protectsCoverRefs(auth));
    }

    /**
     * @param publicCover 已确认属于公开目录内容的封面。登录状态本身不能作为个人封面的判据，
     *                    只有个人云盘、私有歌单和用户头像等调用点才保持同源票据。
     */
    public String resolveCoverUrl(
        AuthorizedContext auth, String existingUrl, ResourceRef coverProxyRef, boolean publicCover
    ) {
        String provider = auth.provider().descriptor().id();
        if (CoverMediaVariants.supports(provider)) {
            return coverProxy.url(provider, existingUrl, coverProxyRef, publicCover, protectsCoverRefs(auth),
                ref -> mediaClaims(auth, ref));
        }
        if (coverProxyRef != null) {
            return coverProxy.coverTicketUrl(mediaClaims(auth, coverProxyRef));
        }
        return (existingUrl != null && !existingUrl.isBlank()) ? existingUrl : null;
    }

    private static boolean protectsCoverRefs(AuthorizedContext auth) {
        return auth.callerContext().identityKind() == IdentityKind.USER
            && CoverMediaVariants.supports(auth.provider().descriptor().id());
    }

    public Track withCoverUrl(AuthorizedContext auth, Track t) {
        if (t == null) return null;
        // 个人云盘曲目可能使用私人封面；网易云保留原有个人封面签名路径。
        boolean publicCover = t.ref().kind() != ResourceKind.CLOUD_TRACK
            && !"netease".equals(auth.provider().descriptor().id());
        String cover = resolveCoverUrl(auth, t.coverUrl(), t.coverProxyRef(), publicCover);
        ResourceRef exposed = protectsCoverRefs(auth) ? null : t.coverProxyRef();
        AlbumSummary al = t.album() == null ? null : withAlbumCoverUrl(auth, t.album(), publicCover);
        List<ArtistSummary> artists = t.artists().stream().map(artist -> withArtistCoverUrl(auth, artist, publicCover)).toList();
        if (Objects.equals(cover, t.coverUrl()) && exposed == t.coverProxyRef() && al == t.album()
            && artists.equals(t.artists())) return t;
        return new Track(t.ref(), t.title(), artists, al, t.durationMs(),
            cover, exposed, t.explicit(), t.availabilityHint(), t.opaqueIds(), t.metadata());
    }

    public AlbumSummary withCoverUrl(AuthorizedContext auth, AlbumSummary a) {
        if (a == null) return null;
        return withAlbumCoverUrl(auth, a, !"netease".equals(auth.provider().descriptor().id()));
    }

    private AlbumSummary withAlbumCoverUrl(AuthorizedContext auth, AlbumSummary a, boolean publicCover) {
        String cover = resolveCoverUrl(auth, a.coverUrl(), a.coverProxyRef(), publicCover);
        ResourceRef exposed = protectsCoverRefs(auth) ? null : a.coverProxyRef();
        if (Objects.equals(cover, a.coverUrl()) && exposed == a.coverProxyRef()) return a;
        return new AlbumSummary(a.ref(), a.title(), cover, exposed, a.publishTimeMs(), a.metadata());
    }

    public ArtistSummary withCoverUrl(AuthorizedContext auth, ArtistSummary a) {
        if (a == null) return null;
        return withArtistCoverUrl(auth, a, !"netease".equals(auth.provider().descriptor().id()));
    }

    private ArtistSummary withArtistCoverUrl(AuthorizedContext auth, ArtistSummary a, boolean publicCover) {
        String avatar = resolveCoverUrl(auth, a.avatarUrl(), a.avatarProxyRef(), publicCover);
        ResourceRef exposed = protectsCoverRefs(auth) ? null : a.avatarProxyRef();
        if (Objects.equals(avatar, a.avatarUrl()) && exposed == a.avatarProxyRef()) return a;
        return new ArtistSummary(a.ref(), a.name(), avatar, exposed, a.metadata());
    }

    public PlaylistSummary withCoverUrl(AuthorizedContext auth, PlaylistSummary p) {
        if (p == null) return null;
        // 公开歌单封面属于目录内容；本人歌单与私有歌单仍走同源票据，与登录状态无关。
        boolean publicCover = !p.isPrivate() && !p.ownedByCaller()
            && !"netease".equals(auth.provider().descriptor().id());
        String cover = resolveCoverUrl(auth, p.coverUrl(), p.coverProxyRef(), publicCover);
        ResourceRef exposed = protectsCoverRefs(auth) ? null : p.coverProxyRef();
        if (Objects.equals(cover, p.coverUrl()) && exposed == p.coverProxyRef()) return p;
        return new PlaylistSummary(p.ref(), p.title(), p.description(), cover, exposed,
            p.creatorName(), p.creatorId(), p.trackCount(), p.ownedByCaller(), p.isPrivate(), p.revision(), p.metadata(), p.playlistKind());
    }

    CloudCollection withCoverUrl(AuthorizedContext auth, CloudCollection item) {
        return new CloudCollection(item.id(), item.title(), item.description(),
            resolveCoverUrl(auth, item.coverUrl(), null, false), item.trackCount());
    }

    ListeningRankCollection withCoverUrl(AuthorizedContext auth, ListeningRankCollection item) {
        return new ListeningRankCollection(item.range(), item.title(), item.description(),
            resolveCoverUrl(auth, item.coverUrl(), null, false), item.trackCount());
    }

    /** 为固定音源的个人头像签发同源 URL。 */
    public UserProfile withAvatarUrl(AuthorizedContext auth, UserProfile profile) {
        if (auth == null || profile == null || profile.avatarUrl() == null || profile.avatarUrl().isBlank()) {
            return profile;
        }
        String scope = switch (auth.callerContext().identityKind()) {
            case GUEST -> "guest";
            case SHOWCASE -> "showcase";
            case USER -> auth.callerContext().ownerKey();
        };
        String proxied = proxyAvatarUrl(
            auth.provider(),
            auth.poolSpec(),
            scope,
            auth.callerContext().bindingId(),
            auth.authzEpoch(),
            auth.showcaseEpoch(),
            profile.avatarUrl());
        if (Objects.equals(proxied, profile.avatarUrl())) {
            return profile;
        }
        return new UserProfile(profile.accountId(), profile.nickname(), proxied, profile.vip(), profile.extras());
    }

    /** 为个人中心 / 控制台池摘要中的 {@link ProfileSummary} 签发同源头像代理 URL（不修改持久化对象）。 */
    public ProfileSummary withProxiedProfileAvatar(
        MusicProvider provider,
        Spec spec,
        String callerOwnerKey,
        AudiencePolicy.CallerRoles callerRoles,
        ProfileSummary profile
    ) {
        if (provider == null || spec == null || profile == null) {
            return profile;
        }
        String rawAvatar = profile.getAvatarUrl();
        if (rawAvatar == null || rawAvatar.isBlank()) {
            return profile;
        }
        String proxied = rawAvatar;
        Binding callerBinding = (callerOwnerKey != null && !spec.getDeniedOwners().containsKey(callerOwnerKey))
            ? spec.getBindings().get(callerOwnerKey)
            : null;
        if (callerBinding != null && callerBinding.getStatus() != BindingStatus.REBIND_REQUIRED && spec.isEnabled()) {
            proxied = proxyAvatarUrl(
                provider, spec, callerOwnerKey, callerBinding.getBindingId(), callerBinding.getAuthzEpoch(), 0L, rawAvatar);
        } else if (spec.isEnabled() && AudiencePolicy.matches(
            spec.toPublicReadRule(), RuleAction.PUBLIC_READ, callerRoles, RequestGuard.DEFAULT_ROLE_CONTAINS)) {
            proxied = proxyAvatarUrl(provider, spec, "guest", null, spec.getAuthzEpoch(), 0L, rawAvatar);
        }
        ProfileSummary copy = new ProfileSummary();
        copy.setNickname(profile.getNickname());
        copy.setAvatarUrl(proxied);
        return copy;
    }

    private String proxyAvatarUrl(
        MusicProvider provider,
        Spec spec,
        String ticketScope,
        String bindingId,
        long authzEpoch,
        long showcaseEpoch,
        String rawAvatarUrl
    ) {
        if (provider == null || spec == null || rawAvatarUrl == null || rawAvatarUrl.isBlank()) {
            return rawAvatarUrl;
        }
        String providerId = provider.descriptor().id();
        if (!CoverMediaVariants.supports(providerId)
            || provider.capability(MusicProvider.MediaProxyCapability.class).isEmpty()) {
            return rawAvatarUrl;
        }
        return coverProxy.url(providerId, rawAvatarUrl, null, false, bindingId != null, ref ->
            new MediaTicketService.TicketClaims(ticketScope, bindingId, authzEpoch, showcaseEpoch, spec.getAuthzEpoch(),
                ref, clock.now().plus(TICKET_TTL)));
    }

    public AlbumDetail withCoverUrls(AuthorizedContext auth, AlbumDetail al) {
        return new AlbumDetail(withCoverUrl(auth, al.summary()),
            al.artists().stream().map(a -> withCoverUrl(auth, a)).toList(),
            al.description(),
            al.tracks().stream().map(t -> withCoverUrl(auth, t)).toList());
    }

    public ArtistDetail withCoverUrls(AuthorizedContext auth, ArtistDetail ar) {
        return new ArtistDetail(withCoverUrl(auth, ar.summary()), ar.bio(),
            ar.hotTracks().stream().map(t -> withCoverUrl(auth, t)).toList(),
            ar.albums().stream().map(a -> withCoverUrl(auth, a)).toList());
    }

    public PlaylistDetail withCoverUrls(AuthorizedContext auth, PlaylistDetail pl) {
        return new PlaylistDetail(withCoverUrl(auth, pl.summary()),
            pl.tracks().stream().map(t -> withCoverUrl(auth, t)).toList(),
            pl.hasMore(), pl.total(), pl.nextOffset());
    }

    public SearchResult withCoverUrls(AuthorizedContext auth, SearchResult sr) {
        return new SearchResult(
            sr.scope(),
            sr.tracks() == null ? null : sr.tracks().map(track -> withCoverUrl(auth, track)),
            sr.albums() == null ? null : sr.albums().map(album -> withCoverUrl(auth, album)),
            sr.artists() == null ? null : sr.artists().map(artist -> withCoverUrl(auth, artist)),
            sr.playlists() == null ? null : sr.playlists().map(playlist -> withCoverUrl(auth, playlist)));
    }

    public ExploreBlock withCoverUrls(AuthorizedContext auth, ExploreBlock b) {
        if (b == null) return null;
        return new ExploreBlock(
            b.id(),
            b.title(),
            b.kind(),
            b.playlists().stream().map(p -> withCoverUrl(auth, p)).toList(),
            b.tracks().stream().map(t -> withCoverUrl(auth, t)).toList(),
            b.albums().stream().map(a -> withCoverUrl(auth, a)).toList()
        );
    }

    public ExplorePage withCoverUrls(AuthorizedContext auth, ExplorePage page) {
        List<ExploreSection> sections = page.sections().stream()
            .map(section -> new ExploreSection(section.id(), section.title(),
                section.items().stream().map(item -> withCoverUrls(auth, item)).toList(),
                section.moreCursor(), section.changesWithRead()))
            .toList();
        return new ExplorePage(sections, page.nextCursor(), page.refreshReadsAnew());
    }

    public ExploreItemsPage withCoverUrls(AuthorizedContext auth, ExploreItemsPage page) {
        return new ExploreItemsPage(page.items().stream().map(item -> withCoverUrls(auth, item)).toList(),
            page.moreCursor());
    }

    private ExploreItem withCoverUrls(AuthorizedContext auth, ExploreItem item) {
        return new ExploreItem(item.kind(), withCoverUrl(auth, item.song()),
            withCoverUrl(auth, item.playlist()), withCoverUrl(auth, item.album()),
            protectsCoverRefs(auth) ? resolveCoverUrl(auth, item.wideCoverUrl(), null) : item.wideCoverUrl(),
            item.isMix(), item.subtitle());
    }

    /** 为精选歌单动态签发同源媒体封面票据（兼容无代理 NetEase 与需代理 QQ/酷狗/Showcase 歌单）。 */
    public Mono<FeaturedPlaylist.Spec> withFeaturedCoverUrl(RequestGuard.ResolvedCaller caller, FeaturedPlaylist.Spec spec) {
        if (spec == null) {
            return Mono.empty();
        }
        FeaturedPlaylist.Spec copy = copyFeaturedSpec(spec);
        String rawCoverRef = spec.getCoverRef();
        copy.setCoverRef(null);
        if (rawCoverRef == null || rawCoverRef.isBlank()) {
            return Mono.just(copy);
        }
        final ResourceRef coverRef;
        try {
            coverRef = cn.sky.music.spi.ResourceRefCodec.decode(rawCoverRef);
        } catch (RuntimeException e) {
            return Mono.just(copy);
        }
        RequestGuard.ResolvedCaller effective = caller == null ? RequestGuard.ResolvedCaller.anonymous() : caller;
        boolean preferPersonal = effective.authenticated()
            && registry.find(copy.getProviderId())
                .map(p -> p.descriptor().accessModel() == MusicProvider.AccessModel.ACCOUNT_ONLY)
                .orElse(false);
        return resolvePlaybackOrRead(copy.getProviderId(), copy.getServerId(), effective, preferPersonal, false, null)
            .map(auth -> {
                // 精选封面用于控制台预览与卡片兜底，保留同源签名以便按需裁剪并隐藏上游地址。
                String signed = resolveCoverUrl(auth, copy.getCoverUrl(), coverRef, false);
                if (signed != null && !signed.isBlank()) {
                    copy.setCoverUrl(signed);
                }
                return copy;
            })
            .onErrorReturn(copy);
    }

    private static FeaturedPlaylist.Spec copyFeaturedSpec(FeaturedPlaylist.Spec src) {
        FeaturedPlaylist.Spec copy = new FeaturedPlaylist.Spec();
        copy.setId(src.getId());
        copy.setProviderId(src.getProviderId());
        copy.setServerId(src.getServerId());
        copy.setPlaylistId(src.getPlaylistId());
        copy.setEncodedRef(src.getEncodedRef());
        copy.setTitle(src.getTitle());
        copy.setDescription(src.getDescription());
        copy.setCoverUrl(src.getCoverUrl());
        copy.setCoverRef(src.getCoverRef());
        copy.setCreatorName(src.getCreatorName());
        copy.setTrackCount(src.getTrackCount());
        copy.setSortOrder(src.getSortOrder());
        copy.setPublished(src.isPublished());
        copy.setGuestDefaultPlayer(src.isGuestDefaultPlayer());
        copy.setUsesShowcase(src.isUsesShowcase());
        copy.setRevision(src.getRevision());
        copy.setPreflight(src.getPreflight());
        copy.setUpdatedAt(src.getUpdatedAt());
        return copy;
    }

    /** 每次代理取件时，核验票据并实时复核最新 Pool / Server / Showcase / User 状态。 */
    public Mono<AuthorizedContext> revalidateMediaTicket(
        String rawTicket,
        ResourceRef ref,
        RequestGuard.ResolvedCaller caller
    ) {
        return authorizeMediaClaims(ticketService.verify(rawTicket, ref), caller);
    }

    /**
     * 已接受串流的实时复核：票据到期本身不再中断正在传输的响应，但 owner、binding、epoch、
     * 服务器状态和 Showcase 发布范围仍逐次检查；实际寿命由代理层 30 分钟硬上限约束。
     */
    public Mono<AuthorizedContext> revalidateMediaStream(
        String rawTicket,
        ResourceRef ref,
        RequestGuard.ResolvedCaller caller
    ) {
        return authorizeMediaClaims(ticketService.verifyIgnoringExpiry(rawTicket, ref), caller);
    }

    /**
     * 仅为原资源续签封面展示地址。过期票据只能落在有限的续签窗口内，并且必须重新通过
     * owner / binding / epoch / server / 发布范围检查；不会返回任何媒体字节。
     */
    public Mono<String> renewCoverUrl(
        String rawTicket,
        ResourceRef ref,
        RequestGuard.ResolvedCaller caller
    ) {
        return Mono.fromSupplier(() -> {
            if (ref == null || ref.kind() != ResourceKind.COVER) {
                throw new MusicException(MusicErrorCode.FORBIDDEN, "Only covers can be renewed");
            }
            MediaTicketService.TicketClaims claims = ticketService.verifyIgnoringExpiry(rawTicket, ref);
            if (!clock.now().isBefore(claims.expiresAt().plus(COVER_RENEWAL_WINDOW))) {
                throw new MusicException(MusicErrorCode.AUTH_EXPIRED, "Cover ticket renewal window expired");
            }
            return claims;
        }).flatMap(claims -> authorizeMediaClaims(claims, caller)
            .map(auth -> coverProxy.renew(mediaClaims(auth, claims.ref()), !claims.ref().equals(ref))));
    }

    record MediaAuthorization(AuthorizedContext auth, ResourceRef ref) {
    }

    Mono<MediaAuthorization> authorizeMediaRequest(String ticket, ResourceRef requested, RequestGuard.ResolvedCaller caller) {
        var claims = ticketService.verify(ticket, requested);
        return authorizeMediaClaims(claims, caller).map(auth -> new MediaAuthorization(auth, claims.ref()));
    }

    private Mono<AuthorizedContext> authorizeMediaClaims(
        MediaTicketService.TicketClaims claims, RequestGuard.ResolvedCaller caller
    ) {
        ResourceRef ref = claims.ref();
        MusicProvider provider = registry.require(ref.provider());
        return poolService.getOrCreatePool(ref.provider()).flatMap(pool -> {
            Spec spec = pool.getSpec();
            if (!spec.isEnabled()) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Provider disabled"));
            }
            if (ref.serverId() != null) {
                ServerEntry se = spec.getServers().get(ref.serverId());
                if (se == null || se.getStatus() != ServerStatus.ACTIVE) {
                    return Mono.error(new MusicException(MusicErrorCode.GONE, "NAS server retired"));
                }
            }
            if ("showcase".equals(claims.scope())) {
                if (!AudiencePolicy.matches(spec.toPublicReadRule(), RuleAction.PUBLIC_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)
                    || spec.getAuthzEpoch() != claims.poolAuthzEpoch()) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Showcase public read policy revoked"));
                }
                ShowcaseEntry sc = ref.serverId() == null ? null : spec.getShowcaseBindings().get(ref.serverId());
                if (sc == null || !sc.isActive() || sc.getShowcaseEpoch() != claims.showcaseEpoch()
                    || sc.getSecretName() == null) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Showcase revoked or epoch mismatch"));
                }
                return assertPublishedInShowcase(ref.provider(), ref.serverId(), ref, provider, spec, sc)
                    .then(buildShowcaseContext(provider, spec, ref.serverId(), sc));
            }
            if ("guest".equals(claims.scope())) {
                if (!AudiencePolicy.matches(spec.toPublicReadRule(), RuleAction.PUBLIC_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)
                    || spec.getAuthzEpoch() != claims.poolAuthzEpoch()) {
                    return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Public read revoked"));
                }
                return Mono.just(new AuthorizedContext(
                    provider, spec, CallerContext.guest(Map.of()), spec.getAuthzEpoch(), 0L, false));
            }
            // 个人票据：必须仍是同一有效未删除 Halo 用户 + 同一 bindingId + 绑定/池 epoch 均未推进 + 未撤权 + 仍满足读资格
            if (!caller.authenticated() || !claims.scope().equals(caller.ownerKey())) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Media ticket owner mismatch"));
            }
            Binding b = spec.getBindings().get(caller.ownerKey());
            if (b == null || !Objects.equals(claims.bindingId(), b.getBindingId())
                || !Objects.equals(ref.serverId(), b.getServerId())
                || b.getAuthzEpoch() != claims.authzEpoch()
                || spec.getAuthzEpoch() != claims.poolAuthzEpoch()
                || b.getStatus() == BindingStatus.REBIND_REQUIRED
                || spec.getDeniedOwners().containsKey(caller.ownerKey())
                || !AudiencePolicy.matches(spec.toBindRule(), RuleAction.LIBRARY_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Binding or policy revoked or rotated"));
            }
            return buildUserContext(provider, spec, caller.ownerKey(), b);
        });
    }

    private Flux<ShowcasePlaylist> publishedShowcasePlaylists(ShowcaseSource source) {
        return client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(fp -> fp.getMetadata() != null && fp.getMetadata().getDeletionTimestamp() == null
                && fp.getSpec() != null && fp.getSpec().isPublished() && fp.getSpec().isUsesShowcase()
                && source.provider().equals(fp.getSpec().getProviderId())
                && source.serverId().equals(fp.getSpec().getServerId()) && fp.getSpec().getPlaylistId() != null)
            .collectMultimap(fp -> fp.getSpec().getPlaylistId(), fp -> {
                var meta = fp.getMetadata();
                return new PublicationVersion(meta.getName(), meta.getCreationTimestamp(), meta.getVersion());
            })
            .flatMapIterable(Map::entrySet)
            .map(entry -> new ShowcasePlaylist(source, entry.getKey(), Set.copyOf(entry.getValue())));
    }

    /**
     * 热路径的发布候选：成员快照只用于定位候选发布记录，授权前必须按 metadata.name 实时
     * 复核 FeaturedPlaylist。任一候选的发布开关、来源、创建时间或 metadata.version 与快照
     * 不一致（另一副本撤下、重发、软删、记录缺失）即剔除该快照并回落实时发布列表，因此
     * 撤下 / 重发 / 删除在下一个请求即可见，不会推迟到一个新的 TTL。每 15 秒复核与相邻
     * Range 只做候选点读，不再整表 listAll；1 分钟仅约束上游歌单成员快照重新分页。
     */
    private Mono<List<ShowcasePlaylist>> confirmedSnapshotPublications(
        ShowcaseSource source, Predicate<ShowcasePlaylist> selector
    ) {
        List<ShowcasePlaylist> keys;
        synchronized (showcasePlaylistItems) {
            // 访问序 LinkedHashMap 的 get 会改动链表，先复制键集合再执行选择器。
            keys = List.copyOf(showcasePlaylistItems.keySet());
        }
        List<ShowcasePlaylist> candidates = keys.stream()
            .filter(playlist -> playlist.source().equals(source) && selector.test(playlist))
            .toList();
        if (candidates.isEmpty()) {
            return Mono.just(List.of());
        }
        return Flux.fromIterable(candidates)
            .concatMap(playlist -> publicationCurrent(playlist).map(current -> {
                if (!current) {
                    synchronized (showcasePlaylistItems) {
                        showcasePlaylistItems.remove(playlist);
                    }
                }
                return current && selector.test(playlist);
            }).filter(Boolean::booleanValue).map(current -> playlist))
            .collectList();
    }

    /** 发布记录仍是同一来源、同一创建世代且版本未推进时，成员快照才继续有效。 */
    private Mono<Boolean> publicationCurrent(ShowcasePlaylist playlist) {
        if (playlist.publications().isEmpty()) {
            return Mono.just(false);
        }
        return Flux.fromIterable(playlist.publications())
            .concatMap(publication -> client.fetch(FeaturedPlaylist.class, publication.name())
                .map(record -> matchesPublication(record, playlist, publication))
                .defaultIfEmpty(false))
            .all(Boolean::booleanValue);
    }

    private static boolean matchesPublication(
        FeaturedPlaylist record, ShowcasePlaylist playlist, PublicationVersion publication
    ) {
        var metadata = record.getMetadata();
        var spec = record.getSpec();
        return metadata != null && metadata.getDeletionTimestamp() == null
            && publication.name().equals(metadata.getName())
            && Objects.equals(publication.createdAt(), metadata.getCreationTimestamp())
            && Objects.equals(publication.version(), metadata.getVersion())
            && spec != null && spec.isPublished() && spec.isUsesShowcase()
            && playlist.source().provider().equals(spec.getProviderId())
            && playlist.source().serverId().equals(spec.getServerId())
            && playlist.id().equals(spec.getPlaylistId());
    }

    private static MusicException unpublishedShowcasePlaylist() {
        return new MusicException(MusicErrorCode.FORBIDDEN, "Playlist is not published in Showcase");
    }

    private static MusicException outsideShowcaseScope() {
        return new MusicException(MusicErrorCode.FORBIDDEN, "Resource is outside published Showcase scope");
    }

    private Mono<Void> assertPublishedInShowcase(
        String providerId,
        String serverId,
        ResourceRef ref,
        MusicProvider provider,
        Spec spec,
        ShowcaseEntry sc
    ) {
        var source = new ShowcaseSource(providerId, serverId, spec, sc);
        // 热路径不缓存发布清单：先用未过期的成员快照找候选发布记录，再按 publication name
        // 实时读取 FeaturedPlaylist 复核发布开关、来源、创建时间与 metadata.version。
        // 撤下 / 重发 / 删除 / 记录缺失都会让快照立即失效，不推迟到新的 TTL。
        Set<String> direct = ref.kind() == ResourceKind.PLAYLIST ? null : showcaseDirectItems.get(serverId);
        boolean directItem = direct != null
            && (direct.contains(showcaseKey(ref)) || direct.contains(ref.itemId()));
        Mono<Boolean> confirmed = directItem || ref.kind() == ResourceKind.PLAYLIST
            ? Mono.just(directItem)
            : confirmedSnapshotPublications(source, playlist -> lookupShowcaseItem(playlist, ref).found())
                .map(playlists -> !playlists.isEmpty());
        return confirmed.flatMap(confirmedItem -> {
            if (confirmedItem) return Mono.empty();
            return publishedShowcasePlaylists(source).collectList()
                .flatMap(playlists -> {
                    if (ref.kind() == ResourceKind.PLAYLIST) {
                        return playlists.stream().anyMatch(pl -> pl.id().equals(ref.itemId()))
                            ? Mono.<Void>empty()
                            : Mono.<Void>error(unpublishedShowcasePlaylist());
                    }
                    if (playlists.stream().anyMatch(pl -> lookupShowcaseItem(pl, ref).found())) {
                        return Mono.<Void>empty();
                    }
                    var catalog = provider.capability(CatalogCapability.class);
                    if (catalog.isEmpty() || playlists.stream().noneMatch(pl -> lookupShowcaseItem(pl, ref).nextOffset() >= 0)) {
                        return Mono.<Void>error(outsideShowcaseScope());
                    }
                    // 冷节点和部分已读缓存按需查找缺页，容量和公开目录可访问范围一致。
                    return buildShowcaseContext(provider, spec, serverId, sc)
                        .flatMapMany(auth -> Flux.fromIterable(playlists).concatMap(pl -> readMissingShowcasePages(
                            auth.callerContext(), catalog.get(), pl, ref, -1, MAX_SHOWCASE_COLD_PAGES)))
                        .any(Boolean::booleanValue)
                        .flatMap(found -> found
                            ? confirmCurrentShowcaseItem(source, ref)
                            : Mono.error(outsideShowcaseScope()));
                });
        });
    }

    private record ShowcaseLookup(boolean found, int nextOffset) {
    }

    private ShowcaseLookup lookupShowcaseItem(ShowcasePlaylist playlist, ResourceRef ref) {
        synchronized (showcasePlaylistItems) {
            var snapshot = currentShowcaseSnapshot(playlist);
            if (snapshot == null) return new ShowcaseLookup(false, 0);
            int offset = snapshot.firstMissingOffset < snapshot.endOffset
                ? Math.min(snapshot.firstMissingOffset, MAX_PLAYLIST_OFFSET) : -1;
            return new ShowcaseLookup(snapshot.items.contains(ref), offset);
        }
    }

    private Mono<Boolean> readMissingShowcasePages(CallerContext ctx, CatalogCapability catalog,
        ShowcasePlaylist playlist, ResourceRef ref, int previousOffset, int remaining) {
        return Mono.defer(() -> {
            var lookup = lookupShowcaseItem(playlist, ref);
            if (lookup.found()) return Mono.just(true);
            int offset = lookup.nextOffset();
            if (remaining == 0 || offset < 0 || offset == previousOffset) return Mono.just(false);
            return readShowcasePlaylist(ctx, catalog, playlist, offset, MAX_PLAYLIST_PAGE_SIZE)
                .flatMap(page -> readMissingShowcasePages(ctx, catalog, playlist, ref, offset, remaining - 1))
                .onErrorReturn(false).defaultIfEmpty(false);
        });
    }

    private Mono<Void> confirmCurrentShowcaseItem(ShowcaseSource source, ResourceRef ref) {
        // 展开缺页期间可能已撤下歌单或轮换展示凭据，取件前再次核对当前发布范围。
        return poolService.getOrCreatePool(source.provider()).map(ProviderAccountPool::getSpec)
            .filter(spec -> {
                var current = spec.getShowcaseBindings().get(source.serverId());
                var server = spec.getServers().get(source.serverId());
                return spec.isEnabled() && current != null && current.isActive()
                    && server != null && server.getStatus() == ServerStatus.ACTIVE
                    && source.equals(new ShowcaseSource(source.provider(), source.serverId(), spec, current));
            })
            .flatMap(spec -> confirmedSnapshotPublications(source, playlist -> lookupShowcaseItem(playlist, ref).found())
                .flatMap(confirmed -> !confirmed.isEmpty()
                    ? Mono.just(true)
                    : publishedShowcasePlaylists(source).any(pl -> lookupShowcaseItem(pl, ref).found())))
            .defaultIfEmpty(false)
            .flatMap(found -> found ? Mono.<Void>empty() : Mono.<Void>error(outsideShowcaseScope()));
    }

    private Mono<AuthorizedContext> buildUserContext(MusicProvider provider, Spec spec, String ownerKey, Binding b) {
        String providerId = provider.descriptor().id();
        if (b.getServerId() != null) {
            ServerEntry server = spec.getServers().get(b.getServerId());
            if (server == null || server.getStatus() != ServerStatus.ACTIVE) {
                return Mono.error(new MusicException(MusicErrorCode.GONE, "NAS server retired or unavailable"));
            }
        }
        Mono<String> baseUrlMono = b.getServerId() == null
            ? Mono.just("")
            : client.fetch(ServerDefinition.class, ServerDefinition.extensionName(b.getServerId()))
                .filter(d -> d.getSpec() != null && !d.getSpec().isRetired()
                    && providerId.equals(d.getSpec().getProviderId()))
                .map(d -> d.getSpec().getBaseUrl())
                .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "NAS server definition missing or retired")));

        Mono<Map<String, String>> credMono = secretStore.read(b.getSecretName(), providerId, "cred", ownerKey)
            .map(V1SecretStore.DecryptedSecret::fields)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Credential secret missing")));

        Mono<Map<String, String>> devMono = (b.getDeviceSecretName() == null || b.getDeviceSecretName().isBlank())
            ? Mono.just(Map.of())
            : secretStore.read(b.getDeviceSecretName(), providerId, "device", ownerKey)
                .map(V1SecretStore.DecryptedSecret::fields)
                .defaultIfEmpty(Map.of());

        return Mono.zip(baseUrlMono, credMono, devMono)
            .map(t -> {
                String url = t.getT1().isEmpty() ? null : t.getT1();
                CallerContext ctx = CallerContext.user(ownerKey, b.getBindingId(), b.getServerId(), url, null, t.getT2(), t.getT3());
                return new AuthorizedContext(provider, spec, ctx, b.getAuthzEpoch(), 0L, true);
            });
    }

    private Mono<AuthorizedContext> buildShowcaseContext(MusicProvider provider, Spec spec, String serverId, ShowcaseEntry sc) {
        String providerId = provider.descriptor().id();
        Mono<String> baseUrlMono = client.fetch(ServerDefinition.class, ServerDefinition.extensionName(serverId))
            .filter(d -> d.getSpec() != null && !d.getSpec().isRetired()
                && provider.descriptor().id().equals(d.getSpec().getProviderId()))
            .map(d -> d.getSpec().getBaseUrl())
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.GONE, "NAS server retired")));

        Mono<Map<String, String>> credMono = secretStore.read(sc.getSecretName(), providerId, "showcase", serverId)
            .map(V1SecretStore.DecryptedSecret::fields)
            .switchIfEmpty(Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Showcase secret unavailable")));

        return Mono.zip(baseUrlMono, credMono)
            .map(t -> new AuthorizedContext(
                provider, spec, CallerContext.showcase(serverId, t.getT1(), t.getT2()),
                spec.getAuthzEpoch(), sc.getShowcaseEpoch(), true));
    }

    static boolean canReadLibrary(Spec spec, RequestGuard.ResolvedCaller caller) {
        Binding activeBinding = caller.authenticated() ? spec.getBindings().get(caller.ownerKey()) : null;
        boolean bound = activeBinding != null;
        ServerEntry server = bound && activeBinding.getServerId() != null ? spec.getServers().get(activeBinding.getServerId()) : null;
        return bound && spec.isEnabled() && !spec.getDeniedOwners().containsKey(caller.ownerKey())
            && activeBinding.getStatus() != BindingStatus.REBIND_REQUIRED
            && (activeBinding.getServerId() == null || server != null && server.getStatus() == ServerStatus.ACTIVE)
            && AudiencePolicy.matches(spec.toBindRule(), RuleAction.LIBRARY_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
    }

    /** 计算指定音源对当前访问者的运行时有效能力（声明 ∩ 开关 ∩ 权限）。 */
    public Map<String, Object> describeForCaller(MusicProvider provider, Spec spec, RequestGuard.ResolvedCaller caller) {
        var d = provider.descriptor();
        boolean canPublic = spec.isEnabled()
            && AudiencePolicy.matches(spec.toPublicReadRule(), RuleAction.PUBLIC_READ, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS)
            && (d.accessModel() == MusicProvider.AccessModel.PUBLIC_GUEST_AND_ACCOUNT
                || spec.getShowcaseBindings().values().stream().anyMatch(ShowcaseEntry::isActive));
        boolean canBind = spec.isEnabled() && caller.authenticated()
            && !spec.getDeniedOwners().containsKey(caller.ownerKey())
            && AudiencePolicy.matches(spec.toBindRule(), RuleAction.BIND, caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
        Binding activeBinding = caller.authenticated() ? spec.getBindings().get(caller.ownerKey()) : null;
        boolean bound = activeBinding != null;
        boolean canReadLibrary = canReadLibrary(spec, caller);
        boolean canWrite = canReadLibrary && canBind && switch (spec.getLibraryWriteMode()) {
            case DISABLED -> false;
            case ADMIN_ONLY -> AudiencePolicy.isEffectiveSuperAdmin(caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
            case INHERIT_BIND -> true;
        };
        Map<String, Object> effective = new LinkedHashMap<>();
        effective.put("canPublicRead", canPublic);
        effective.put("canBind", canBind);
        effective.put("bound", bound);
        effective.put("canReadLibrary", canReadLibrary);
        effective.put("canWrite", canWrite);
        effective.put("ownerKey", caller.authenticated() ? caller.ownerKey() : "guest");
        effective.put("authzEpoch", activeBinding != null ? activeBinding.getAuthzEpoch() : spec.getAuthzEpoch());
        if (activeBinding != null) {
            effective.put("bindingId", activeBinding.getBindingId());
            effective.put("bindingStatus", activeBinding.getStatus().name());
            if (activeBinding.getAuthFlowId() != null && !activeBinding.getAuthFlowId().isBlank()) {
                effective.put("authFlowId", activeBinding.getAuthFlowId());
            }
            if (activeBinding.getVerifiedAt() != null) {
                effective.put("verifiedAt", activeBinding.getVerifiedAt());
            }
            if (activeBinding.getServerId() != null) {
                effective.put("serverId", activeBinding.getServerId());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", d.id());
        out.put("displayName", d.displayName());
        out.put("badge", Map.of("glyph", d.badge().glyph(), "color", d.badge().color()));
        out.put("order", d.order());
        out.put("enabled", spec.isEnabled());
        out.put("playbackSurface", d.playbackSurface());
        out.put("accessModel", d.accessModel().name());
        out.put("serverModel", d.serverModel().name());
        out.put("capabilities", d.capabilities().stream().map(Enum::name).sorted().toList());
        out.put("operations", registry.operations(provider));
        if (Operation.TRACK_DETAILS.supportedBy(provider)) {
            provider.capability(MusicProvider.CatalogCapability.class)
                .ifPresent(cap -> out.put("trackDetailsPerRequest", Math.clamp(cap.trackDetailsPerRequest(), 1, 50)));
        }
        provider.capability(MusicProvider.PlaybackCapability.class)
            .ifPresent(cap -> {
                out.put("audioQualityLevels", cap.audioQualityLevels());
                cap.trackDelivery().ifPresent(type -> out.put("trackDelivery", type.name()));
                // 与 play 路由一致，私有云盘只接受可撤销的同源媒体引用。
                if (Operation.CLOUD_PLAYBACK.supportedBy(provider)) {
                    out.put("cloudTrackDelivery", MusicProvider.AudioDelivery.PROXY.name());
                    out.put("cloudPlaybackEnabled", spec.isCloudPlaybackEnabled());
                }
            });
        if (Operation.RECOMMENDATION_PREFERENCES.supportedBy(provider)) {
            provider.capability(MusicProvider.RecommendationCapability.class)
                .map(MusicProvider.RecommendationCapability::recommendationPreferenceEntries)
                .ifPresent(entries -> out.put("recommendationPreferenceEntries", entries));
        }
        out.put("authFlows", d.authFlows());
        out.put("lyricFormats", d.lyricFormats().stream().sorted().toList());
        out.put("supportsGuestPreflight", d.supportsGuestPreflight());
        out.put("supportsRelayDiscovery", !d.allowedRelaySuffixes().isEmpty());
        out.put("showcaseAuthFlows", d.accessModel() == MusicProvider.AccessModel.ACCOUNT_ONLY_WITH_SHOWCASE
            ? d.authFlows().stream()
                .filter(f -> f.kind() == MusicProvider.AuthFlowKind.SERVER_FORM
                    || f.kind() == MusicProvider.AuthFlowKind.PASSWORD)
                .toList()
            : List.of());
        out.put("effective", effective);
        return out;
    }
}
