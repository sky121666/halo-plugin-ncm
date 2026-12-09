package cn.sky.music.spi;

import cn.sky.music.spi.model.AuthModels;
import cn.sky.music.spi.model.CallerContext;
import cn.sky.music.spi.model.MediaModels;
import cn.sky.music.spi.model.MusicModels;
import java.time.Instant;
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
        LibraryReadCapability, LibraryWriteCapability, MediaProxyCapability {
    }

    enum CapabilityFamily {
        CATALOG, SEARCH, EXPLORE, PLAYBACK, LYRICS, AUTH, LIBRARY_READ, LIBRARY_WRITE, MEDIA_PROXY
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
        QR, SMS, PASSWORD, SERVER_FORM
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

        Mono<Response> execute(Request request);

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
    }

    non-sealed interface SearchCapability extends ProviderCapability {
        boolean requiresAccountForSearch();
        Mono<MusicModels.SearchResult> search(CallerContext ctx, String query, MusicModels.SearchScope scope, int offset, int limit);
        default Mono<List<MusicModels.SuggestItem>> suggest(CallerContext ctx, String query) {
            return Mono.just(List.of());
        }
        default Mono<List<String>> hotKeywords(CallerContext ctx) {
            return Mono.just(List.of());
        }
    }

    non-sealed interface ExploreCapability extends ProviderCapability {
        Mono<List<MusicModels.ExploreBlock>> homeBlocks(CallerContext ctx, int limit);
        default Mono<List<MusicModels.PlaylistSummary>> charts(CallerContext ctx) {
            return Mono.just(List.of());
        }
        default Mono<MusicModels.PageResult<MusicModels.PlaylistSummary>> categoryPlaylists(
            CallerContext ctx, String category, int offset, int limit) {
            return Mono.just(new MusicModels.PageResult<>(List.of(), offset, limit, 0, false));
        }
    }

    non-sealed interface PlaybackCapability extends ProviderCapability {
        Mono<MediaModels.PlayResolution> resolvePlay(CallerContext ctx, String trackId, String requestedQuality);
    }

    non-sealed interface LyricsCapability extends ProviderCapability {
        Mono<MusicModels.LyricDocument> getLyrics(CallerContext ctx, String trackId);
    }

    non-sealed interface AuthCapability extends ProviderCapability {
        Mono<AuthModels.AuthStartResult> startAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> input, Map<String, String> deviceFields);

        default Mono<AuthModels.AuthPollResult> pollAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> sessionState, Map<String, String> deviceFields) {
            return Mono.error(new MusicException(MusicErrorCode.INVALID_ARGUMENT, "Flow does not support polling: " + flowId));
        }

        Mono<AuthModels.AuthConfirmResult> confirmAuth(
            String flowId, String serverId, String serverBaseUrl,
            Map<String, String> input, Map<String, String> sessionState, Map<String, String> deviceFields);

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
        default Mono<Set<String>> getLikedTrackIds(CallerContext ctx) {
            return Mono.just(Set.of());
        }
        default Mono<List<MusicModels.AlbumSummary>> getSavedAlbums(CallerContext ctx, int offset, int limit) {
            return Mono.just(List.of());
        }
        default Mono<List<MusicModels.Track>> getRecentTracks(CallerContext ctx, int limit) {
            return Mono.just(List.of());
        }
        default Mono<List<MusicModels.Track>> getRecommendedTracks(CallerContext ctx) {
            return Mono.just(List.of());
        }
    }

    non-sealed interface LibraryWriteCapability extends ProviderCapability {
        Mono<Void> setTrackLiked(CallerContext ctx, String trackId, boolean liked);
        default Mono<MusicModels.PlaylistSummary> createPlaylist(CallerContext ctx, String title, boolean isPrivate) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "createPlaylist unsupported by provider"));
        }
        default Mono<Void> deletePlaylist(CallerContext ctx, String playlistId) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "deletePlaylist unsupported by provider"));
        }
        default Mono<Void> addTracksToPlaylist(CallerContext ctx, String playlistId, List<String> trackIds) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "addTracksToPlaylist unsupported by provider"));
        }
        default Mono<Void> removeTracksFromPlaylist(CallerContext ctx, String playlistId, List<String> trackIds, List<Integer> indices) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "removeTracksFromPlaylist unsupported by provider"));
        }
        default Mono<Void> setPlaylistSubscribed(CallerContext ctx, String playlistId, boolean subscribed) {
            return Mono.error(new MusicException(MusicErrorCode.FORBIDDEN, "setPlaylistSubscribed unsupported by provider"));
        }
    }

    non-sealed interface MediaProxyCapability extends ProviderCapability {
        Mono<MediaModels.UpstreamMediaRequest> buildMediaRequest(
            CallerContext ctx, ResourceRef ref, String rangeHeader, String ifRangeHeader, String sizeVariant);
    }
}
