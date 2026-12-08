package cn.sky.music.spi;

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
        }

        record Response(int status, Map<String, List<String>> headers, byte[] body) {
        }

        Mono<Response> execute(Request request);
    }

    /** 可测试时钟接口（SPI 定义，core 注入实现）。 */
    @FunctionalInterface
    interface MusicClock {
        Instant now();
    }

    // 9 个类型化能力族占位接口（P1 填充强类型请求/响应命令）
    non-sealed interface CatalogCapability extends ProviderCapability {}
    non-sealed interface SearchCapability extends ProviderCapability {}
    non-sealed interface ExploreCapability extends ProviderCapability {}
    non-sealed interface PlaybackCapability extends ProviderCapability {}
    non-sealed interface LyricsCapability extends ProviderCapability {}
    non-sealed interface AuthCapability extends ProviderCapability {}
    non-sealed interface LibraryReadCapability extends ProviderCapability {}
    non-sealed interface LibraryWriteCapability extends ProviderCapability {}
    non-sealed interface MediaProxyCapability extends ProviderCapability {}
}
