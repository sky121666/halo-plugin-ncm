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
import cn.sky.music.spi.MusicErrorCode;
import cn.sky.music.spi.MusicException;
import cn.sky.music.spi.MusicProvider;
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
import cn.sky.music.spi.model.MusicModels.ExploreBlock;
import cn.sky.music.spi.model.MusicModels.PageResult;
import cn.sky.music.spi.model.MusicModels.PlaylistDetail;
import cn.sky.music.spi.model.MusicModels.PlaylistSummary;
import cn.sky.music.spi.model.MusicModels.SearchResult;
import cn.sky.music.spi.model.MusicModels.Track;
import cn.sky.music.spi.model.MusicModels.UserProfile;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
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

    private final ProviderRegistry registry;
    private final AccountPoolService poolService;
    private final V1SecretStore secretStore;
    private final ReactiveExtensionClient client;
    private final MediaTicketService ticketService;
    private final MusicProvider.MusicClock clock;
    private final HierarchicalCache<Object> cache;
    /** 记录已发布 Showcase 精选歌单展开的子资源白名单（serverId -> (playlistId -> Set<"kind:itemId">)）。 */
    private final Map<String, Map<String, Set<String>>> showcasePlaylistItems = new ConcurrentHashMap<>();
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

    /** 登记已发布 Showcase 精选歌单展开的合法子资源（含歌单封面、曲目、曲目封面与专辑封面，按歌单隔离）。 */
    public void recordShowcasePlaylistItems(String serverId, String playlistId, PlaylistDetail detail) {
        if (serverId == null || playlistId == null || detail == null) return;
        Set<String> keys = new java.util.LinkedHashSet<>();
        if (detail.summary() != null && detail.summary().coverProxyRef() != null) {
            keys.add(showcaseKey(detail.summary().coverProxyRef()));
        }
        for (Track t : detail.tracks()) {
            if (t.ref() != null) {
                keys.add(showcaseKey(t.ref()));
                if (t.ref().kind() == ResourceKind.TRACK) {
                    keys.add(ResourceKind.MEDIA.slug() + ":" + t.ref().itemId());
                }
            }
            if (t.coverProxyRef() != null) keys.add(showcaseKey(t.coverProxyRef()));
            if (t.album() != null && t.album().coverProxyRef() != null) {
                keys.add(showcaseKey(t.album().coverProxyRef()));
            }
        }
        showcasePlaylistItems
            .computeIfAbsent(serverId, k -> new ConcurrentHashMap<>())
            .put(playlistId, Set.copyOf(keys));
    }

    /** 兼容辅助：直接登记允许的 Showcase 子资源 ID（仅供内部或单元测试）。 */
    public void recordShowcasePublishedItems(String serverId, Set<String> itemIds) {
        if (serverId == null || itemIds == null || itemIds.isEmpty()) return;
        showcaseDirectItems.computeIfAbsent(serverId, k -> ConcurrentHashMap.newKeySet()).addAll(itemIds);
    }

    /** 撤下/删除单张 Showcase 精选歌单时立即回收其子资源白名单。 */
    public void evictShowcasePlaylist(String serverId, String playlistId) {
        if (serverId == null || playlistId == null) return;
        Map<String, Set<String>> byPl = showcasePlaylistItems.get(serverId);
        if (byPl != null) byPl.remove(playlistId);
    }

    public void clearShowcasePublishedItems(String serverId) {
        if (serverId != null) {
            showcasePlaylistItems.remove(serverId);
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
            }
            Binding b = spec.getBindings().get(caller.ownerKey());
            if (b == null) {
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "No active binding for provider: " + providerId));
            }
            if (b.getStatus() == BindingStatus.REBIND_REQUIRED) {
                return Mono.error(new MusicException(MusicErrorCode.REBIND_REQUIRED, "Please rebind account"));
            }
            if (b.getServerId() != null) {
                ServerEntry se = spec.getServers().get(b.getServerId());
                if (se == null || se.getStatus() != ServerStatus.ACTIVE) {
                    return Mono.error(new MusicException(MusicErrorCode.GONE, "NAS server retired"));
                }
            }
            return buildUserContext(provider, spec, caller.ownerKey(), b);
        });
    }

    /** 为 {@link SameOriginMediaRef} 签发短寿命防篡改票据（每次 Range 取件仍实时复核）。 */
    public String issueMediaTicket(AuthorizedContext auth, ResourceRef ref) {
        String scope = switch (auth.callerContext().identityKind()) {
            case GUEST -> "guest";
            case SHOWCASE -> "showcase";
            case USER -> auth.callerContext().ownerKey();
        };
        return ticketService.issue(new MediaTicketService.TicketClaims(
            scope,
            auth.callerContext().bindingId(),
            auth.authzEpoch(),
            auth.showcaseEpoch(),
            auth.poolSpec().getAuthzEpoch(),
            ref,
            clock.now().plus(TICKET_TTL)));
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
            String ticket = issueMediaTicket(auth, proxy.mediaRef());
            dto.put("deliveryType", "proxy");
            dto.put("url", "/music/v1/media/" + encoded + "?ticket=" + ticket);
            dto.put("contentTypeHint", proxy.contentTypeHint());
            dto.put("revocable", proxy.revocable());
        }
        return dto;
    }

    /** 为 NAS 私有源的 {@code coverProxyRef} 自动签发短票据同源代理 URL（避免浏览器封面空白）。 */
    public String resolveCoverUrl(AuthorizedContext auth, String existingUrl, ResourceRef coverProxyRef) {
        if (coverProxyRef != null) {
            String encoded = cn.sky.music.spi.ResourceRefCodec.encode(coverProxyRef);
            String ticket = issueMediaTicket(auth, coverProxyRef);
            return "/music/v1/media/" + encoded + "?ticket=" + ticket;
        }
        return (existingUrl != null && !existingUrl.isBlank()) ? existingUrl : null;
    }

    public Track withCoverUrl(AuthorizedContext auth, Track t) {
        if (t == null) return null;
        String cover = resolveCoverUrl(auth, t.coverUrl(), t.coverProxyRef());
        AlbumSummary al = t.album() == null ? null : withCoverUrl(auth, t.album());
        if (Objects.equals(cover, t.coverUrl()) && al == t.album()) return t;
        return new Track(t.ref(), t.title(), t.artists(), al, t.durationMs(),
            cover, t.coverProxyRef(), t.explicit(), t.availabilityHint(), t.opaqueIds());
    }

    public AlbumSummary withCoverUrl(AuthorizedContext auth, AlbumSummary a) {
        if (a == null) return null;
        String cover = resolveCoverUrl(auth, a.coverUrl(), a.coverProxyRef());
        if (Objects.equals(cover, a.coverUrl())) return a;
        return new AlbumSummary(a.ref(), a.title(), cover, a.coverProxyRef(), a.publishTimeMs());
    }

    public ArtistSummary withCoverUrl(AuthorizedContext auth, ArtistSummary a) {
        if (a == null) return null;
        String avatar = resolveCoverUrl(auth, a.avatarUrl(), a.avatarProxyRef());
        if (Objects.equals(avatar, a.avatarUrl())) return a;
        return new ArtistSummary(a.ref(), a.name(), avatar, a.avatarProxyRef());
    }

    public PlaylistSummary withCoverUrl(AuthorizedContext auth, PlaylistSummary p) {
        if (p == null) return null;
        String cover = resolveCoverUrl(auth, p.coverUrl(), p.coverProxyRef());
        if (Objects.equals(cover, p.coverUrl())) return p;
        return new PlaylistSummary(p.ref(), p.title(), p.description(), cover, p.coverProxyRef(),
            p.creatorName(), p.creatorId(), p.trackCount(), p.ownedByCaller(), p.isPrivate(), p.revision());
    }

    /** 为需要防盗链/CORS 代理的 QQ / 酷狗用户头像按需签发同源 {@code /music/v1/media/{ref}} URL。 */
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
        if ((!"qq".equals(providerId) && !"kugou".equals(providerId))
            || provider.capability(MusicProvider.MediaProxyCapability.class).isEmpty()) {
            return rawAvatarUrl;
        }
        String raw = rawAvatarUrl.trim();
        String norm = raw.startsWith("//")
            ? "https:" + raw
            : (raw.startsWith("http://") ? "https://" + raw.substring("http://".length()) : raw);
        try {
            URI uri = URI.create(norm);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null) {
                return rawAvatarUrl;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return rawAvatarUrl;
            }
            String host = uri.getHost();
            if (host == null) {
                return rawAvatarUrl;
            }
            String lower = host.toLowerCase(Locale.ROOT);
            boolean hostAllowed = "qq".equals(providerId)
                ? ("y.gtimg.cn".equals(lower) || lower.endsWith(".gtimg.cn")
                    || lower.endsWith(".qpic.cn") || "q.qlogo.cn".equals(lower) || lower.endsWith(".qlogo.cn"))
                : (lower.endsWith(".kugou.com") || lower.endsWith(".kgimg.com") || lower.endsWith(".kugou.net"));
            if (!hostAllowed) {
                return rawAvatarUrl;
            }
            byte[] urlBytes = uri.toString().getBytes(StandardCharsets.UTF_8);
            if (urlBytes.length > 360) {
                return rawAvatarUrl;
            }
            ResourceRef proxyRef = new ResourceRef(
                providerId, null, ResourceKind.COVER,
                "u:" + Base64.getUrlEncoder().withoutPadding().encodeToString(urlBytes));
            String encoded = cn.sky.music.spi.ResourceRefCodec.encode(proxyRef);
            String ticket = ticketService.issue(new MediaTicketService.TicketClaims(
                ticketScope,
                bindingId,
                authzEpoch,
                showcaseEpoch,
                spec.getAuthzEpoch(),
                proxyRef,
                clock.now().plus(TICKET_TTL)));
            return "/music/v1/media/" + encoded + "?ticket=" + ticket;
        } catch (IllegalArgumentException e) {
            return rawAvatarUrl;
        }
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
            pl.hasMore(), pl.total());
    }

    public SearchResult withCoverUrls(AuthorizedContext auth, SearchResult sr) {
        return new SearchResult(
            sr.scope(),
            sr.tracks() == null ? null : new PageResult<>(
                sr.tracks().items().stream().map(t -> withCoverUrl(auth, t)).toList(),
                sr.tracks().offset(), sr.tracks().limit(), sr.tracks().total(), sr.tracks().hasMore()),
            sr.albums() == null ? null : new PageResult<>(
                sr.albums().items().stream().map(a -> withCoverUrl(auth, a)).toList(),
                sr.albums().offset(), sr.albums().limit(), sr.albums().total(), sr.albums().hasMore()),
            sr.artists() == null ? null : new PageResult<>(
                sr.artists().items().stream().map(a -> withCoverUrl(auth, a)).toList(),
                sr.artists().offset(), sr.artists().limit(), sr.artists().total(), sr.artists().hasMore()),
            sr.playlists() == null ? null : new PageResult<>(
                sr.playlists().items().stream().map(p -> withCoverUrl(auth, p)).toList(),
                sr.playlists().offset(), sr.playlists().limit(), sr.playlists().total(), sr.playlists().hasMore()));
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
                String signed = resolveCoverUrl(auth, copy.getCoverUrl(), coverRef);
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
        var claims = ticketService.verify(rawTicket, ref);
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

    private Mono<Void> assertPublishedInShowcase(String providerId, String serverId, ResourceRef ref) {
        return assertPublishedInShowcase(providerId, serverId, ref, null, null, null);
    }

    private Mono<Void> assertPublishedInShowcase(
        String providerId,
        String serverId,
        ResourceRef ref,
        MusicProvider provider,
        Spec spec,
        ShowcaseEntry sc
    ) {
        return client.listAll(FeaturedPlaylist.class, ListOptions.builder().build(), Sort.unsorted())
            .filter(fp -> fp.getSpec() != null && fp.getSpec().isPublished() && fp.getSpec().isUsesShowcase()
                && providerId.equals(fp.getSpec().getProviderId())
                && serverId.equals(fp.getSpec().getServerId()))
            .map(fp -> fp.getSpec().getPlaylistId())
            .collectList()
            .flatMap(publishedPlIds -> {
                if (ref.kind() == ResourceKind.PLAYLIST) {
                    return publishedPlIds.contains(ref.itemId())
                        ? Mono.empty()
                        : Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Playlist is not published in Showcase"));
                }
                String fullKey = showcaseKey(ref);
                Set<String> direct = showcaseDirectItems.get(serverId);
                if (direct != null && (direct.contains(fullKey) || direct.contains(ref.itemId()))) {
                    return Mono.empty();
                }
                Map<String, Set<String>> cachedByPl = showcasePlaylistItems.get(serverId);
                if (cachedByPl != null) {
                    // 仅承认当前仍在 Halo DB 处于 published 状态的歌单子项（已撤下歌单立即失效）
                    cachedByPl.keySet().retainAll(publishedPlIds);
                    for (String plId : publishedPlIds) {
                        Set<String> items = cachedByPl.get(plId);
                        if (items != null && items.contains(fullKey)) {
                            return Mono.empty();
                        }
                    }
                }
                // 冷节点 / 多副本首次访问：按需展开尚未缓存的已发布歌单以复核归属
                if (provider != null && spec != null && sc != null && !publishedPlIds.isEmpty()) {
                    var capOpt = provider.capability(MusicProvider.CatalogCapability.class);
                    if (capOpt.isPresent()) {
                        return buildShowcaseContext(provider, spec, serverId, sc)
                            .flatMapMany(ctx -> reactor.core.publisher.Flux.fromIterable(publishedPlIds)
                                .filter(plId -> cachedByPl == null || !cachedByPl.containsKey(plId))
                                .concatMap(plId -> capOpt.get().getPlaylist(ctx.callerContext(), plId, 0, 500)
                                    .doOnNext(detail -> recordShowcasePlaylistItems(serverId, plId, detail))
                                    .onErrorResume(err -> Mono.empty())))
                            .then(Mono.defer(() -> {
                                Map<String, Set<String>> refreshed = showcasePlaylistItems.get(serverId);
                                if (refreshed != null) {
                                    for (String plId : publishedPlIds) {
                                        Set<String> items = refreshed.get(plId);
                                        if (items != null && items.contains(fullKey)) {
                                            return Mono.empty();
                                        }
                                    }
                                }
                                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Resource is outside published Showcase scope"));
                            }));
                    }
                }
                return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "Resource is outside published Showcase scope"));
            });
    }

    private Mono<AuthorizedContext> buildUserContext(MusicProvider provider, Spec spec, String ownerKey, Binding b) {
        String providerId = provider.descriptor().id();
        Mono<String> baseUrlMono = b.getServerId() == null
            ? Mono.just("")
            : client.fetch(ServerDefinition.class, ServerDefinition.extensionName(b.getServerId()))
                .filter(d -> d.getSpec() != null && !d.getSpec().isRetired())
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
            .filter(d -> d.getSpec() != null && !d.getSpec().isRetired())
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
        boolean canWrite = bound && canBind && switch (spec.getLibraryWriteMode()) {
            case DISABLED -> false;
            case ADMIN_ONLY -> AudiencePolicy.isEffectiveSuperAdmin(caller.roles(), RequestGuard.DEFAULT_ROLE_CONTAINS);
            case INHERIT_BIND -> true;
        };
        Map<String, Object> effective = new LinkedHashMap<>();
        effective.put("canPublicRead", canPublic);
        effective.put("canBind", canBind);
        effective.put("bound", bound);
        effective.put("canWrite", canWrite);
        effective.put("ownerKey", caller.authenticated() ? caller.ownerKey() : "guest");
        effective.put("authzEpoch", activeBinding != null ? activeBinding.getAuthzEpoch() : spec.getAuthzEpoch());
        if (activeBinding != null) {
            effective.put("bindingId", activeBinding.getBindingId());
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
