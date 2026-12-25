package cn.sky.music.spi;

import cn.sky.music.spi.model.AuthModels;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels;
import cn.sky.music.spi.model.MusicModels;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import reactor.core.publisher.Mono;

/**
 * 音源提供者总契约。
 * <p>
 * 每个 {@code provider.<id>} 包仅实现自身支持的能力族，并通过 {@link ProviderDescriptor} 自描述元数据，
 * 严禁在 {@code core} 或 {@code app} 中按 {@code providerId} 编写分支逻辑。
 */
public interface MusicProvider {

    ProviderDescriptor descriptor();

    default <T extends ProviderCapability> Optional<T> capability(Class<T> type) {
        return type.isInstance(this) ? Optional.of(type.cast(this)) : Optional.empty();
    }

    /** 显式声明已实现的可选操作。必选方法由各能力接口直接提供。 */
    default Set<Operation> operations() {
        return Set.of();
    }

    /** 解析该音源的分享链接或分享文案（仅在各自 provider 内实现，core/app/ui 严禁按 providerId 硬编码正则）。 */
    default Optional<ParsedLink> parseShareLink(String rawInput) {
        return Optional.empty();
    }

    record ParsedLink(ResourceKind kind, String itemId) {
    }

    /** 能力族标记父接口。 */
    sealed interface ProviderCapability permits
        CatalogCapability, SearchCapability, ExploreCapability,
        PlaybackCapability, LyricsCapability, AuthCapability,
        LibraryReadCapability, LibraryWriteCapability, MediaProxyCapability,
        RecommendationCapability, TrackEnrichmentCapability {
    }

    enum CapabilityFamily {
        CATALOG, SEARCH, EXPLORE, PLAYBACK, LYRICS, AUTH, LIBRARY_READ, LIBRARY_WRITE, MEDIA_PROXY
    }

    enum Operation {
        TRACK_DETAIL(CatalogCapability.class, true),
        TRACK_DETAILS(CatalogCapability.class),
        PLAYLIST_DETAIL(CatalogCapability.class, true),
        PLAYLIST_TRACKS(CatalogCapability.class, true),
        ALBUM_DETAIL(CatalogCapability.class, true),
        ALBUM_TRACKS(CatalogCapability.class),
        ARTIST_DETAIL(CatalogCapability.class, true),
        ARTIST_TRACKS(CatalogCapability.class),
        ARTIST_ALBUMS(CatalogCapability.class),
        CLOUD_TRACK_DETAIL(CatalogCapability.class),
        SEARCH_TRACKS(SearchCapability.class, true),
        SEARCH_ALBUMS(SearchCapability.class),
        SEARCH_ARTISTS(SearchCapability.class),
        SEARCH_PLAYLISTS(SearchCapability.class),
        SEARCH_SUGGEST(SearchCapability.class),
        SEARCH_HOT_KEYWORDS(SearchCapability.class),
        EXPLORE_HOME(ExploreCapability.class, true),
        EXPLORE_CHARTS(ExploreCapability.class),
        EXPLORE_CATEGORY_PLAYLISTS(ExploreCapability.class),
        EXPLORE_FEED(ExploreCapability.class),
        EXPLORE_SECTION_ITEMS(ExploreCapability.class),
        PLAYBACK(PlaybackCapability.class, true),
        CLOUD_PLAYBACK(PlaybackCapability.class),
        LYRICS(LyricsCapability.class, true),
        CLOUD_LYRICS(LyricsCapability.class),
        AUTH(AuthCapability.class, true),
        PROFILE(LibraryReadCapability.class, true),
        USER_PLAYLISTS(LibraryReadCapability.class, true),
        USER_PLAYLIST_PAGE(LibraryReadCapability.class),
        LIKED_TRACK_IDS(LibraryReadCapability.class),
        LIKED_TRACK_COUNT(LibraryReadCapability.class),
        TRACK_LIKE_STATUS(LibraryReadCapability.class),
        SAVED_ALBUMS(LibraryReadCapability.class),
        BOUND_SERVER_PROFILE(LibraryReadCapability.class),
        BOUND_ALBUMS(LibraryReadCapability.class),
        BOUND_ARTISTS(LibraryReadCapability.class),
        BOUND_RANDOM_TRACKS(LibraryReadCapability.class),
        PLAYLIST_SUBSCRIPTION_STATUS(LibraryReadCapability.class),
        ALBUM_SUBSCRIPTION_STATUS(LibraryReadCapability.class),
        RECENT_TRACKS(LibraryReadCapability.class),
        CLOUD_COLLECTION(LibraryReadCapability.class),
        CLOUD_TRACKS(LibraryReadCapability.class),
        LISTENING_RANK_COLLECTIONS(LibraryReadCapability.class),
        LISTENING_RANK_TRACKS(LibraryReadCapability.class),
        TRACK_LIKE(LibraryWriteCapability.class, true),
        PLAYLIST_CREATE(LibraryWriteCapability.class),
        PLAYLIST_RENAME(LibraryWriteCapability.class),
        PLAYLIST_DELETE(LibraryWriteCapability.class),
        PLAYLIST_ADD_TRACKS(LibraryWriteCapability.class),
        PLAYLIST_REMOVE_TRACKS(LibraryWriteCapability.class),
        PLAYLIST_SUBSCRIBE(LibraryWriteCapability.class),
        ALBUM_SUBSCRIBE(LibraryWriteCapability.class),
        DAILY_TRACKS(RecommendationCapability.class),
        RECOMMENDED_COLLECTIONS(RecommendationCapability.class),
        HISTORY_ENTRIES(RecommendationCapability.class),
        HISTORY_TRACKS(RecommendationCapability.class),
        PERSONAL_FM(RecommendationCapability.class),
        PERSONAL_FM_MODES(RecommendationCapability.class),
        PERSONAL_FM_STATION_MODES(RecommendationCapability.class),
        PERSONAL_FM_CATALOG(RecommendationCapability.class),
        DAILY_DISLIKE(RecommendationCapability.class),
        DAILY_STYLE_GROUPS(RecommendationCapability.class),
        DAILY_STYLE_TRACKS(RecommendationCapability.class),
        DAILY_STYLE_SAVE(RecommendationCapability.class),
        RECOMMENDATION_PREFERENCES(RecommendationCapability.class),
        RECOMMENDATION_PREFERENCES_SAVE(RecommendationCapability.class),
        TRACK_REPLACEMENT(TrackEnrichmentCapability.class),
        TRACK_CATALOG_REFS(TrackEnrichmentCapability.class),
        LYRIC_SEARCH_ALIAS(TrackEnrichmentCapability.class),
        LYRIC_CHORUS(TrackEnrichmentCapability.class),
        LYRIC_ALTERNATE_ARTIST(TrackEnrichmentCapability.class),
        PLAYBACK_REPORT(TrackEnrichmentCapability.class);

        private final Class<? extends ProviderCapability> capabilityType;
        private final boolean required;

        Operation(Class<? extends ProviderCapability> capabilityType) {
            this(capabilityType, false);
        }

        Operation(Class<? extends ProviderCapability> capabilityType, boolean required) {
            this.capabilityType = capabilityType;
            this.required = required;
        }

        public boolean supportedBy(MusicProvider provider) {
            return (required || provider.operations().contains(this))
                && provider.capability(capabilityType).isPresent()
                && (this != CLOUD_PLAYBACK || provider.capability(MediaProxyCapability.class).isPresent());
        }

        public MusicException unsupported() {
            return new MusicException(MusicErrorCode.UNSUPPORTED_OPERATION, "Provider does not support " + name());
        }
    }

    private static <T> Mono<T> unsupported(Operation operation) {
        return Mono.error(operation.unsupported());
    }

    enum AccessModel {
        PUBLIC_GUEST_AND_ACCOUNT,
        ACCOUNT_ONLY,
        ACCOUNT_ONLY_WITH_SHOWCASE
    }

    enum ServerModel {
        FIXED_UPSTREAM,
        ADMIN_MANAGED_SERVER
    }

    enum AuthFlowKind {
        QR, SMS, PASSWORD, SERVER_FORM, COOKIE
    }

    record AuthFlowDescriptor(
        String id,
        AuthFlowKind kind,
        String label,
        boolean multiReplicaStateless,
        boolean requiresUpstreamServer,
        List<String> fields
    ) {
        public AuthFlowDescriptor {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    record Badge(String glyph, String color) {
    }

    record ProviderDescriptor(
        String id,
        String displayName,
        Badge badge,
        int order,
        String playbackSurface,
        AccessModel accessModel,
        ServerModel serverModel,
        Set<CapabilityFamily> capabilities,
        List<AuthFlowDescriptor> authFlows,
        Set<String> lyricFormats,
        boolean supportsGuestPreflight,
        List<String> allowedRelaySuffixes
    ) {
        public static final String SURFACE_AUDIO = "audio";

        public ProviderDescriptor {
            ResourceRef.validateProviderId(id);
            capabilities = capabilities == null ? Set.of() : Set.copyOf(capabilities);
            authFlows = authFlows == null ? List.of() : List.copyOf(authFlows);
            lyricFormats = lyricFormats == null ? Set.of() : Set.copyOf(lyricFormats);
            allowedRelaySuffixes = allowedRelaySuffixes == null ? List.of() : List.copyOf(allowedRelaySuffixes);
        }
    }

    /**
     * 安全出站 HTTP 基础设施接口：定义在 SPI，由 {@code core} 注入 SSRF/DNS-Rebinding/SPKI 校验实现，
     * 避免 {@code provider.*} 直接依赖 {@code core}。
     */
    interface SafeHttpClient {
        record Request(
            String method,
            String url,
            Map<String, List<String>> headers,
            byte[] body,
            String serverId,
            boolean followSameOriginRedirects
        ) {
            public static Request get(String url, Map<String, List<String>> headers, String serverId) {
                return new Request("GET", url, headers, null, serverId, false);
            }

            public static Request post(String url, Map<String, List<String>> headers, byte[] body, String serverId) {
                return new Request("POST", url, headers, body, serverId, false);
            }
        }

        record Response(int status, Map<String, List<String>> headers, byte[] body) {
            public String bodyUtf8() {
                return body == null ? "" : new String(body, java.nio.charset.StandardCharsets.UTF_8);
            }

            public List<String> headerValues(String name) {
                if (headers == null) return List.of();
                for (var e : headers.entrySet()) {
                    if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                        return e.getValue() == null ? List.of() : e.getValue();
                    }
                }
                return List.of();
            }

            public Duration retryAfter() {
                return parseRetryAfter(headerValues("Retry-After"));
            }
        }

        record StreamResponse(
            int status,
            Map<String, List<String>> headers,
            reactor.core.publisher.Flux<byte[]> bodyChunks,
            Runnable closer
        ) {
            public StreamResponse(
                int status,
                Map<String, List<String>> headers,
                reactor.core.publisher.Flux<byte[]> bodyChunks
            ) {
                this(status, headers, bodyChunks, () -> {});
            }

            public void close() {
                if (closer != null) {
                    closer.run();
                }
            }

            public Duration retryAfter() {
                return parseRetryAfter(headerValues("Retry-After"));
            }

            public List<String> headerValues(String name) {
                if (headers == null) return List.of();
                for (var e : headers.entrySet()) {
                    if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                        return e.getValue() == null ? List.of() : e.getValue();
                    }
                }
                return List.of();
            }
        }

        /** The positive delay supplied by the upstream server, in either HTTP Retry-After format. */
        private static Duration parseRetryAfter(List<String> values) {
            if (values.isEmpty() || values.getFirst() == null) return null;
            String value = values.getFirst().trim();
            try {
                if (value.matches("[0-9]+")) {
                    long seconds = Long.parseLong(value);
                    return seconds > 0 ? Duration.ofSeconds(seconds) : null;
                }
                Duration delay = Duration.between(Instant.now(),
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return delay.isPositive() ? delay : null;
            } catch (NumberFormatException | DateTimeParseException ignored) {
                return null;
            }
        }

        Mono<Response> execute(Request request);

        /** 仅用于可安全重放的固定上游只读查询，包括以 POST 传输的查询。登录、写操作和媒体流仍走原入口。 */
        default Mono<Response> executeRead(Request request, Operation operation) {
            return execute(request);
        }

        record ProxySpec(String url, String username, String password) {
            public ProxySpec {
                url = url == null ? "" : url.trim();
                username = username == null ? "" : username;
                password = password == null ? "" : password;
            }

            public boolean isBlank() {
                return url.isBlank();
            }
        }

        /** 解析站点级可选出站代理配置（供非 Reactor Netty 传输层如 WebSocket 按需复用）。 */
        default Mono<ProxySpec> outboundProxy() {
            return Mono.empty();
        }

        /**
         * 流式出站请求（供受控音频代理逐块透传大体积 FLAC/MP3，避免整文件缓冲入堆）。
         * 默认回退到 {@link #execute(Request)}，确保轻量测试桩无需额外实现。
         */
        default <T> Mono<T> executeStream(Request request, java.util.function.Function<StreamResponse, Mono<T>> handler) {
            return execute(request).flatMap(resp -> {
                byte[] bytes = resp.body() == null ? new byte[0] : resp.body();
                var flux = bytes.length == 0
                    ? reactor.core.publisher.Flux.<byte[]>empty()
                    : reactor.core.publisher.Flux.just(bytes);
                return handler.apply(new StreamResponse(resp.status(), resp.headers(), flux));
            });
        }
    }

    /** 可测试时钟接口（SPI 定义，core 注入实现）。 */
    @FunctionalInterface
    interface MusicClock {
        Instant now();
    }

    non-sealed interface CatalogCapability extends ProviderCapability {
        Mono<List<MusicModels.Track>> getTracks(CallerContext ctx, List<String> trackIds);
        Mono<MusicModels.AlbumDetail> getAlbum(CallerContext ctx, String albumId);
        Mono<MusicModels.ArtistDetail> getArtist(CallerContext ctx, String artistId);
        Mono<MusicModels.PlaylistDetail> getPlaylist(CallerContext ctx, String playlistId, int offset, int limit);

        /** Same order and length as the input. A null element represents an id the provider could not find. */
        default Mono<List<MusicModels.Track>> getTrackDetails(CallerContext ctx, List<String> trackIds) {
            return getTracks(ctx, trackIds.stream().distinct().toList()).map(tracks -> {
                var byId = new HashMap<String, MusicModels.Track>();
                tracks.forEach(track -> byId.put(track.ref().itemId(), track));
                return trackIds.stream().map(byId::get).toList();
            });
        }

        default int trackDetailsPerRequest() {
            return 50;
        }

        default Mono<MusicModels.PageResult<MusicModels.Track>> getAlbumTracks(
            CallerContext ctx, String albumId, int offset, int limit
        ) {
            return unsupported(Operation.ALBUM_TRACKS);
        }

        default Mono<MusicModels.PageResult<MusicModels.Track>> getArtistTracks(
            CallerContext ctx, String artistId, int offset, int limit
        ) {
            return unsupported(Operation.ARTIST_TRACKS);
        }

        default Mono<MusicModels.PageResult<MusicModels.AlbumSummary>> getArtistAlbums(
            CallerContext ctx, String artistId, int offset, int limit
        ) {
            return unsupported(Operation.ARTIST_ALBUMS);
        }

        default Mono<MusicModels.Track> getCloudTrack(CallerContext ctx, String trackId) {
            return unsupported(Operation.CLOUD_TRACK_DETAIL);
        }
    }

    non-sealed interface SearchCapability extends ProviderCapability {
        boolean requiresAccountForSearch();
        Mono<MusicModels.SearchResult> search(CallerContext ctx, String query, MusicModels.SearchScope scope, int offset, int limit);
        default Mono<List<MusicModels.SuggestItem>> suggest(CallerContext ctx, String query) {
            return unsupported(Operation.SEARCH_SUGGEST);
        }
        default Mono<List<String>> hotKeywords(CallerContext ctx) {
            return unsupported(Operation.SEARCH_HOT_KEYWORDS);
        }
    }

    non-sealed interface ExploreCapability extends ProviderCapability {
        Mono<List<MusicModels.ExploreBlock>> homeBlocks(CallerContext ctx, int limit);
        default Mono<List<MusicModels.PlaylistSummary>> charts(CallerContext ctx) {
            return unsupported(Operation.EXPLORE_CHARTS);
        }
        default Mono<MusicModels.PageResult<MusicModels.PlaylistSummary>> categoryPlaylists(
            CallerContext ctx, String category, int offset, int limit) {
            return unsupported(Operation.EXPLORE_CATEGORY_PLAYLISTS);
        }

        default Mono<MusicModels.ExplorePage> getExploreFeed(CallerContext ctx, String cursor) {
            return unsupported(Operation.EXPLORE_FEED);
        }

        /** Read the first page with optional public catalog seeds. The provider may ignore unusable seeds. */
        default Mono<MusicModels.ExplorePage> startExploreFeed(CallerContext ctx, List<ResourceRef> seeds) {
            return getExploreFeed(ctx, null);
        }

        default Mono<MusicModels.ExploreItemsPage> getExploreSectionItems(CallerContext ctx, String cursor) {
            return unsupported(Operation.EXPLORE_SECTION_ITEMS);
        }
    }

    enum AudioDelivery { DIRECT, PROXY }

    non-sealed interface PlaybackCapability extends ProviderCapability {
        /** 普通曲目的音频传输方式。未声明时不展示，不根据封面代理能力推断。 */
        default Optional<AudioDelivery> trackDelivery() {
            return Optional.empty();
        }

        Mono<MediaModels.PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality);

        default Mono<MediaModels.PlayResolution> resolveCloudPlay(CallerContext ctx, String trackId, String requestedQuality) {
            return unsupported(Operation.CLOUD_PLAYBACK);
        }

        default List<String> audioQualityLevels() {
            return List.of();
        }
    }

    non-sealed interface LyricsCapability extends ProviderCapability {
        Mono<MusicModels.LyricDocument> getLyrics(CallerContext ctx, String trackId);

        default Mono<MusicModels.LyricDocument> getCloudLyrics(CallerContext ctx, String trackId) {
            return unsupported(Operation.CLOUD_LYRICS);
        }
    }

    non-sealed interface AuthCapability extends ProviderCapability {
        Mono<AuthModels.AuthStartResult> startAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> input, Map<String, String> deviceFields);

        /** 绑定池已分配的轮次 ID 与硬截止时间，供有本地状态的通道绑定其临时资源。 */
        default Mono<AuthModels.AuthStartResult> startReservedAuth(
            String opId, Instant slotDeadline, String flowId, String serverId, String serverBaseUrl,
            Map<String, String> input, Map<String, String> deviceFields) {
            return startAuth(flowId, serverId, serverBaseUrl, input, deviceFields);
        }

        /** 按已授权的绑定轮次幂等释放本节点的临时资源。实现应立即返回。 */
        default void cancelAuth(String opId) {
        }

        /** 当前节点持有临时资源的轮次快照，供共享账号池维护检查跨节点退役。 */
        default Set<String> localAuthReservationIds() {
            return Set.of();
        }

        default Mono<AuthModels.AuthPollResult> pollAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> sessionState, Map<String, String> deviceFields) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Flow does not support polling: " + flowId));
        }

        Mono<AuthModels.AuthConfirmResult> confirmAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields);

        /** 是否允许在已绑定账号的资料被明确拒绝后，按一次性续期流程恢复。 */
        default boolean supportsCredentialRefresh() {
            return false;
        }

        default Mono<AuthModels.RefreshResult> refreshCredentials(CallerContext ctx) {
            return Mono.just(new AuthModels.RefreshResult(false, false, Map.of(), null, "Refresh not required"));
        }

        default Mono<Void> logoutUpstream(CallerContext ctx) {
            return Mono.empty();
        }

        /** 周期性清理本节点过期临时登录会话（如实时 WebSocket 扫码句柄）。 */
        default int purgeExpiredSessions() {
            return 0;
        }
    }

    non-sealed interface LibraryReadCapability extends ProviderCapability {
        Mono<MusicModels.UserProfile> getProfile(CallerContext ctx);
        Mono<List<MusicModels.PlaylistSummary>> getUserPlaylists(CallerContext ctx);
        default Mono<MusicModels.BoundServerProfile> getBoundServerProfile(CallerContext ctx) {
            return unsupported(Operation.BOUND_SERVER_PROFILE);
        }
        default Mono<MusicModels.PageResult<MusicModels.AlbumSummary>> getBoundAlbums(CallerContext ctx, int offset, int limit) {
            return unsupported(Operation.BOUND_ALBUMS);
        }
        default Mono<MusicModels.PageResult<MusicModels.ArtistSummary>> getBoundArtists(CallerContext ctx, int offset, int limit) {
            return unsupported(Operation.BOUND_ARTISTS);
        }
        default Mono<List<MusicModels.Track>> getBoundRandomTracks(CallerContext ctx, int limit) {
            return unsupported(Operation.BOUND_RANDOM_TRACKS);
        }
        default Mono<MusicModels.PageResult<MusicModels.PlaylistSummary>> getUserPlaylistPage(
            CallerContext ctx, int offset, int limit
        ) {
            return unsupported(Operation.USER_PLAYLIST_PAGE);
        }
        default Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
            return unsupported(Operation.LIKED_TRACK_IDS);
        }
        default Mono<MusicModels.LikedTracks> getLikedTracks(CallerContext ctx) {
            return getLikedTrackIds(ctx).map(ids -> new MusicModels.LikedTracks(ids, true));
        }
        default Mono<Long> getLikedTrackCount(CallerContext ctx) {
            return unsupported(Operation.LIKED_TRACK_COUNT);
        }
        default Mono<Map<String, Boolean>> areTracksLiked(CallerContext ctx, List<String> trackIds) {
            return unsupported(Operation.TRACK_LIKE_STATUS);
        }
        default Mono<List<MusicModels.AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
            return unsupported(Operation.SAVED_ALBUMS);
        }
        /** The continuation can count upstream rows that were filtered out of the album list. A total of -1 is unknown. */
        default Mono<MusicModels.PageResult<MusicModels.AlbumSummary>> getSavedAlbumPage(
            CallerContext ctx, int offset, int limit
        ) {
            return getSavedAlbums(ctx, offset, limit).map(items -> new MusicModels.PageResult<>(
                items, offset, limit, -1, items.size() >= limit, offset + items.size()));
        }
        default Mono<List<MusicModels.Track>> getRecentTracks(CallerContext ctx, int limit) {
            return unsupported(Operation.RECENT_TRACKS);
        }
        default Mono<List<MusicModels.Track>> getRecommendedTracks(CallerContext ctx) {
            return unsupported(Operation.DAILY_TRACKS);
        }
        default Mono<Boolean> getSubscriptionStatus(CallerContext ctx, ResourceKind kind, String itemId) {
            return unsupported(kind == ResourceKind.ALBUM ? Operation.ALBUM_SUBSCRIPTION_STATUS : Operation.PLAYLIST_SUBSCRIPTION_STATUS);
        }
        default Mono<MusicModels.CloudCollection> getCloudCollection(CallerContext ctx) {
            return unsupported(Operation.CLOUD_COLLECTION);
        }
        default Mono<MusicModels.PageResult<MusicModels.Track>> getCloudTracks(CallerContext ctx, int offset, int limit) {
            return unsupported(Operation.CLOUD_TRACKS);
        }
        default Mono<List<MusicModels.ListeningRankCollection>> getListeningRankCollections(CallerContext ctx) {
            return unsupported(Operation.LISTENING_RANK_COLLECTIONS);
        }
        default Mono<MusicModels.PageResult<MusicModels.Track>> getListeningRankTracks(
            CallerContext ctx, MusicModels.ListeningRankRange range, int offset, int limit
        ) {
            return unsupported(Operation.LISTENING_RANK_TRACKS);
        }
    }

    non-sealed interface LibraryWriteCapability extends ProviderCapability {
        Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked);
        default Mono<MusicModels.PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
            return unsupported(Operation.PLAYLIST_CREATE);
        }
        default Mono<MusicModels.PlaylistSummary> renamePlaylist(CallerContext ctx, String playlistId, String title) {
            return unsupported(Operation.PLAYLIST_RENAME);
        }
        default Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
            return unsupported(Operation.PLAYLIST_DELETE);
        }
        default Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
            return unsupported(Operation.PLAYLIST_ADD_TRACKS);
        }
        default Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
            return unsupported(Operation.PLAYLIST_REMOVE_TRACKS);
        }
        default Mono<Void> removeTracksFromPlaylist(
            CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices, String expectedPlaylistRevision
        ) {
            if (expectedPlaylistRevision != null) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Provider does not support playlist revisions"));
            }
            return removeTracksFromPlaylist(ctx, playlistId, trackIds, indices);
        }
        default Mono<Void> removeTracksFromPlaylist(
            CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices, String expectedPlaylistRevision,
            List<String> expectedPlaylistRowIds
        ) {
            if (!expectedPlaylistRowIds.isEmpty()) {
                return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Provider does not support playlist row IDs"));
            }
            return removeTracksFromPlaylist(ctx, playlistId, trackIds, indices, expectedPlaylistRevision);
        }
        default Mono<Void> setPlaylistSubscribed(CallerContext ctx, String playlistId, boolean subscribed) {
            return unsupported(Operation.PLAYLIST_SUBSCRIBE);
        }
        default Mono<Void> setAlbumSubscribed(CallerContext ctx, String albumId, boolean subscribed) {
            return unsupported(Operation.ALBUM_SUBSCRIBE);
        }
    }

    non-sealed interface RecommendationCapability extends ProviderCapability {
        default List<String> recommendationPreferenceEntries() {
            return List.of();
        }

        default Mono<List<MusicModels.Track>> getDailyTracks(CallerContext ctx, boolean refresh) {
            return unsupported(Operation.DAILY_TRACKS);
        }
        default Mono<List<MusicModels.PlaylistSummary>> getRecommendedCollections(CallerContext ctx, int limit) {
            return unsupported(Operation.RECOMMENDED_COLLECTIONS);
        }
        default Mono<List<MusicModels.HistoryEntry>> getHistoryEntries(CallerContext ctx) {
            return unsupported(Operation.HISTORY_ENTRIES);
        }
        default Mono<List<MusicModels.Track>> getHistoryTracks(CallerContext ctx, String entryId) {
            return unsupported(Operation.HISTORY_TRACKS);
        }
        default Mono<List<MusicModels.Track>> getPersonalFm(CallerContext ctx, MusicModels.PersonalFmRequest options) {
            return unsupported(Operation.PERSONAL_FM);
        }
        default Mono<MusicModels.PersonalFmCatalog> getPersonalFmCatalog(CallerContext ctx, String station) {
            return unsupported(Operation.PERSONAL_FM_CATALOG);
        }
        default Mono<MusicModels.DailyDislikeResult> dislikeDailyTrack(CallerContext ctx, String trackId) {
            return unsupported(Operation.DAILY_DISLIKE);
        }
        default Mono<List<MusicModels.DailyStyleGroup>> getDailyStyleGroups(CallerContext ctx) {
            return unsupported(Operation.DAILY_STYLE_GROUPS);
        }
        default Mono<MusicModels.DailyStyleTracks> getDailyStyleTracks(CallerContext ctx) {
            return unsupported(Operation.DAILY_STYLE_TRACKS);
        }
        default Mono<Void> setDailyStyle(CallerContext ctx, MusicModels.DailyStyleSelection selection) {
            return unsupported(Operation.DAILY_STYLE_SAVE);
        }
        default Mono<MusicModels.RecommendationPreferences> getRecommendationPreferences(CallerContext ctx) {
            return unsupported(Operation.RECOMMENDATION_PREFERENCES);
        }
        default Mono<MusicModels.RecommendationPreferencesSaveResult> saveRecommendationPreferences(
            CallerContext ctx, MusicModels.RecommendationPreferenceChanges changes
        ) {
            return unsupported(Operation.RECOMMENDATION_PREFERENCES_SAVE);
        }
    }

    non-sealed interface TrackEnrichmentCapability extends ProviderCapability {
        default Mono<MusicModels.TrackReplacement> getTrackReplacement(CallerContext ctx, String trackId) {
            return unsupported(Operation.TRACK_REPLACEMENT);
        }
        default Mono<MusicModels.Track> resolveTrackCatalogRefs(CallerContext ctx, String trackId) {
            return unsupported(Operation.TRACK_CATALOG_REFS);
        }
        default Mono<MusicModels.LyricSearchAlias> getLyricSearchAlias(CallerContext ctx, String trackId) {
            return unsupported(Operation.LYRIC_SEARCH_ALIAS);
        }
        default Mono<List<MusicModels.ChorusRange>> getChorusRanges(CallerContext ctx, String trackId) {
            return unsupported(Operation.LYRIC_CHORUS);
        }
        default Mono<String> getAlternateArtistName(CallerContext ctx, String trackId) {
            return unsupported(Operation.LYRIC_ALTERNATE_ARTIST);
        }
        default Mono<Void> reportPlayback(CallerContext ctx, String trackId, MusicModels.PlaybackReport report) {
            return unsupported(Operation.PLAYBACK_REPORT);
        }
    }

    non-sealed interface MediaProxyCapability extends ProviderCapability {
        Mono<MediaModels.UpstreamMediaRequest> buildMediaRequest(
            CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant);
    }
}
