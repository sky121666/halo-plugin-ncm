package cn.sky.music.app.dto;

import cn.sky.music.core.featured.PreflightJobService;
import cn.sky.music.core.pool.ProviderAccountPool;
import cn.sky.music.core.security.AudiencePolicy;
import cn.sky.music.spi.MusicProvider;
import cn.sky.music.spi.model.AuthModels;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 供 Halo 2.28 {@code SpringdocRouteBuilder} 与 {@code ./gradlew generateApiClient} 导出的强类型 OpenAPI DTO。
 * <p>
 * 所有模型显式标注 {@code Music*} schema 名称，避免内部类重名，并与前端 {@code ui/src/api/generated/} 保持单一事实来源。
 */
public final class MusicApiDtos {

    private MusicApiDtos() {
    }

    @Schema(name = "MusicErrorResponse")
    public record ErrorResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String error,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String message,
        Long retryAfterSeconds
    ) {
    }

    @Schema(name = "MusicProviderBadge")
    public record ProviderBadge(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String glyph,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String color
    ) {
    }

    @Schema(name = "MusicAuthFlowView")
    public record AuthFlowView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) MusicProvider.AuthFlowKind kind,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String label,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean multiReplicaStateless,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean requiresUpstreamServer,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> fields
    ) {
    }

    @Schema(name = "MusicEffectiveAccess")
    public record EffectiveAccess(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean canPublicRead,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean canBind,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean bound,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean canReadLibrary,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean canWrite,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String ownerKey,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long authzEpoch,
        String bindingId,
        String serverId,
        ProviderAccountPool.BindingStatus bindingStatus,
        String authFlowId,
        Instant verifiedAt
    ) {
    }

    @Schema(name = "MusicProviderView")
    public record ProviderView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String displayName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderBadge badge,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int order,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String playbackSurface,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) MusicProvider.AccessModel accessModel,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) MusicProvider.ServerModel serverModel,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> capabilities,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> operations,
        Integer trackDetailsPerRequest,
        List<String> audioQualityLevels,
        @Schema(description = "普通曲目的音频传输方式，不含封面") MusicProvider.AudioDelivery trackDelivery,
        @Schema(description = "私有云盘曲目的音频传输方式，仅支持云盘播放时提供") MusicProvider.AudioDelivery cloudTrackDelivery,
        @Schema(description = "是否允许私有云盘播放，仅支持此操作的音源提供") Boolean cloudPlaybackEnabled,
        List<String> recommendationPreferenceEntries,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<AuthFlowView> authFlows,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> lyricFormats,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean supportsGuestPreflight,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean supportsRelayDiscovery,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<AuthFlowView> showcaseAuthFlows,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) EffectiveAccess effective
    ) {
    }

    @Schema(name = "MusicProviderListResponse")
    public record ProviderListResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ProviderView> items,
        String ownerKey
    ) {
        public ProviderListResponse(List<ProviderView> items) {
            this(items, null);
        }
    }

    @Schema(name = "MusicTrafficSummary")
    public record TrafficSummary(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String zoneId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "速率计算窗口，固定为 5 秒") int windowSeconds,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<TrafficRow> items
    ) {
    }

    @Schema(name = "MusicTrafficRow")
    public record TrafficRow(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED,
            description = "AUDIO 常规或 NAS 音频，CLOUD 云盘音频，COVER 封面") String kind,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "最近 5 秒平均速率") long bytesPerSecond,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long todayBytes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long monthBytes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED,
            description = "逐秒字节数，固定 60 项，按时间升序，末项为当前秒") List<Long> recentBytes
    ) {
    }

    @Schema(name = "MusicConfigDefaultsView")
    public record ConfigDefaultsView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String client,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int schemaVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean hasPrevious,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> config,
        List<String> ignoredUnknownKeys
    ) {
    }

    @Schema(name = "MusicDeleteConfigResponse")
    public record DeleteConfigResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String client,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean cleared,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean existed,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision
    ) {
    }

    @Schema(name = "MusicAiStatusResponse")
    public record AiStatusResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean runtimePresent,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean available,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String modelName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AudiencePolicy.Mode audience,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Set<String> allowedRoles,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int dailyCallLimit,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int usedToday
    ) {
    }

    @Schema(name = "MusicResolveLinkRequest")
    public record ResolveLinkRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String text,
        String providerId,
        String serverId,
        String preferredKind
    ) {
    }

    @Schema(name = "MusicResolveLinkResponse")
    public record ResolveLinkResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean matched,
        String providerId,
        String serverId,
        String kind,
        String itemId,
        String encodedRef,
        String title,
        String subtitle,
        String coverUrl,
        Integer trackCount,
        String message
    ) {
    }

    @Schema(name = "MusicUserConfigView")
    public record UserConfigView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String client,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int schemaVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> config,
        List<String> ignoredUnknownKeys
    ) {
    }

    @Schema(name = "MusicUserConfigUpdateRequest")
    public record UserConfigUpdateRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Long expectedRevision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Object> config
    ) {
    }

    @Schema(name = "MusicAiActionResponse")
    public record AiActionResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String kind,
        Map<String, Object> result
    ) {
    }

    // ---------- Console: Policy & Quota ----------

    @Schema(name = "MusicProviderPolicyView")
    public record ProviderPolicyView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AudiencePolicy.Mode publicReadMode,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Set<String> publicReadRoles,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AudiencePolicy.Mode bindMode,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Set<String> bindRoles,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.LibraryWriteMode libraryWriteMode,
        @Schema(description = "私有云盘播放开关，仅支持的音源返回") Boolean cloudPlaybackEnabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long policyVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long poolVersion
    ) {
    }

    @Schema(name = "MusicProviderPolicyUpdateRequest")
    public record ProviderPolicyUpdateRequest(
        Boolean enabled,
        AudiencePolicy.Mode publicReadMode,
        List<String> publicReadRoles,
        AudiencePolicy.Mode bindMode,
        List<String> bindRoles,
        ProviderAccountPool.LibraryWriteMode libraryWriteMode,
        @Schema(description = "允许站点转发云盘音频，省略保持原值，需提供 expectedPoolVersion") Boolean cloudPlaybackEnabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long expectedPoolVersion
    ) {
    }

    @Schema(name = "MusicProviderPolicyUpdateResponse")
    public record ProviderPolicyUpdateResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long policyVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long poolVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AudiencePolicy.Mode bindMode
    ) {
    }

    @Schema(name = "MusicProviderQuotaView")
    public record ProviderQuotaView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String providerId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int effectiveMaxBindings,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxAllowedBindings,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int activeBindings,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int activeReservations,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int occupied,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long poolVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long policyVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long authzEpoch,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AudiencePolicy.Mode bindMode,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int pendingSecretDeletes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int totalWorstCaseDeleteSlots,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int hardDeleteQueueCap,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int serializedBytes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int reservedRevokeBytes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxPoolBytes
    ) {
    }

    @Schema(name = "MusicProviderQuotaUpdateRequest")
    public record ProviderQuotaUpdateRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int effectiveMaxBindings,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long expectedPoolVersion
    ) {
    }

    // ---------- Console: NAS Servers & Showcase ----------

    @Schema(name = "MusicNasServerView")
    public record NasServerView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String providerId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String displayName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String baseUrl,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean allowLan,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> allowedLanCidrs,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Set<String> spkiSha256Pins,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxConcurrentStreams,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long maxBytesPerMinute,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean retired,
        Instant createdAt,
        Instant retiredAt
    ) {
    }

    @Schema(name = "MusicNasServerListResponse")
    public record NasServerListResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<NasServerView> items
    ) {
    }

    @Schema(name = "MusicNasServerCreateRequest")
    public record NasServerCreateRequest(
        String displayName,
        String baseUrl,
        String fnId,
        Boolean allowLan,
        List<String> allowedLanCidrs,
        List<String> spkiSha256Pins,
        Integer maxConcurrentStreams
    ) {
    }

    @Schema(name = "MusicNasServerUpdateRequest")
    public record NasServerUpdateRequest(
        String displayName,
        Integer maxConcurrentStreams,
        Long maxBytesPerMinute,
        List<String> spkiSha256Pins,
        Boolean allowLan,
        List<String> allowedLanCidrs
    ) {
    }

    @Schema(name = "MusicNasServerRetireResponse")
    public record NasServerRetireResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean retired,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int drainedBatch
    ) {
    }

    @Schema(name = "MusicShowcaseView")
    public record ShowcaseView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String serverId,
        String showcaseId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String upstreamSubject,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean active,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long showcaseEpoch
    ) {
    }

    @Schema(name = "MusicShowcaseListResponse")
    public record ShowcaseListResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ShowcaseView> items
    ) {
    }

    @Schema(name = "MusicShowcaseSaveRequest")
    public record ShowcaseSaveRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String flowId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, String> credentials,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean acknowledgeCopyrightAndBandwidth
    ) {
    }

    @Schema(name = "MusicShowcaseDisableResponse")
    public record ShowcaseDisableResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean disabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String serverId
    ) {
    }

    // ---------- Console: Account Pool Audit & Denylist ----------

    @Schema(name = "MusicProfileSummaryView")
    public record ProfileSummaryView(
        String nickname,
        String avatarUrl
    ) {
    }

    @Schema(name = "MusicAccountBindingAuditView")
    public record AccountBindingAuditView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String ownerKey,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String bindingId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accountId,
        String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.BindingStatus status,
        ProfileSummaryView profile,
        String authFlowId,
        Instant boundAt,
        Instant refreshedAt,
        Instant verifiedAt
    ) {
    }

    @Schema(name = "MusicReservationAuditView")
    public record ReservationAuditView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String ownerKey,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String opId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.ReservationKind kind,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String flowId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant slotDeadline
    ) {
    }

    @Schema(name = "MusicAccountsAuditResponse")
    public record AccountsAuditResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long poolVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<AccountBindingAuditView> bindings,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ReservationAuditView> reservations
    ) {
    }

    @Schema(name = "MusicRevokeBindingResponse")
    public record RevokeBindingResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean revoked,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String bindingId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean denied
    ) {
    }

    @Schema(name = "MusicAdminCancelReservationRequest")
    public record AdminCancelReservationRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String ownerKey,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String opId,
        Boolean deny,
        String reason
    ) {
    }

    @Schema(name = "MusicAdminVerifyBindingRequest")
    public record AdminVerifyBindingRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String bindingId
    ) {
    }

    @Schema(name = "MusicAdminVerifyBindingResponse")
    public record AdminVerifyBindingResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String bindingId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.BindingStatus status,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String outcome,
        Instant verifiedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean notified,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String message
    ) {
    }

    @Schema(name = "MusicAdminTestNotificationResponse")
    public record AdminTestNotificationResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean sent,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean notificationsEnabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String recipient,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String message
    ) {
    }

    @Schema(name = "MusicCancelResultResponse")
    public record CancelResultResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean canceled,
        String opId,
        String jobId
    ) {
    }

    @Schema(name = "MusicDenylistEntryView")
    public record DenylistEntryView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String ownerKey,
        Instant deniedAt,
        String by,
        String reason
    ) {
    }

    @Schema(name = "MusicDenylistResponse")
    public record DenylistResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<DenylistEntryView> items
    ) {
    }

    @Schema(name = "MusicRemoveDenylistRequest")
    public record RemoveDenylistRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String ownerKey
    ) {
    }

    @Schema(name = "MusicRemoveDenylistResponse")
    public record RemoveDenylistResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean removed
    ) {
    }

    // ---------- Console: Featured Playlists & Preflight ----------

    @Schema(name = "MusicPreflightSummaryView")
    public record PreflightSummaryView(
        String playlistRevision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int totalTracks,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int fullCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int trialCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int unavailableCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int pendingCount,
        Instant verifiedAt
    ) {
    }

    @Schema(name = "MusicFeaturedPlaylistView")
    public record FeaturedPlaylistView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String providerId,
        String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String playlistId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String encodedRef,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String title,
        String description,
        String coverUrl,
        String creatorName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int trackCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int sortOrder,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean published,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean guestDefaultPlayer,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean usesShowcase,
        String revision,
        PreflightSummaryView preflight,
        Instant updatedAt
    ) {
    }

    @Schema(name = "MusicFeaturedPlaylistListResponse")
    public record FeaturedPlaylistListResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<FeaturedPlaylistView> items
    ) {
    }

    @Schema(name = "MusicFeaturedPlaylistCreateRequest")
    public record FeaturedPlaylistCreateRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String providerId,
        String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String playlistId,
        String title,
        String description,
        String coverUrl,
        String creatorName,
        Integer trackCount,
        Boolean published,
        Boolean guestDefaultPlayer,
        Integer sortOrder
    ) {
    }

    @Schema(name = "MusicFeaturedPlaylistUpdateRequest")
    public record FeaturedPlaylistUpdateRequest(
        String title,
        String description,
        String coverUrl,
        String creatorName,
        Integer trackCount,
        Boolean published,
        Boolean guestDefaultPlayer
    ) {
    }

    @Schema(name = "MusicFeaturedDeleteResponse")
    public record FeaturedDeleteResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean deleted,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id
    ) {
    }

    @Schema(name = "MusicFeaturedReorderRequest")
    public record FeaturedReorderRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> ids
    ) {
    }

    @Schema(name = "MusicFeaturedReorderResponse")
    public record FeaturedReorderResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int reordered
    ) {
    }

    @Schema(name = "MusicPreflightTrackIssueView")
    public record PreflightTrackIssueView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String itemId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String title,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String artist,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String status
    ) {
    }

    @Schema(name = "MusicPreflightJobView")
    public record PreflightJobView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String jobId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String featuredId,
        String revision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) PreflightJobService.JobState state,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int total,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int full,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int trial,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int unavailable,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int pending,
        Instant startedAt,
        Instant updatedAt,
        String error,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PreflightTrackIssueView> issues
    ) {
    }

    @Schema(name = "MusicPreflightJobListResponse")
    public record PreflightJobListResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<PreflightJobView> items
    ) {
    }

    // ---------- UC: Available Managed NAS Servers & Personal Binding ----------

    @Schema(name = "MusicUcNasServerView")
    public record UcNasServerView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String displayName,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String hostHint
    ) {
    }

    @Schema(name = "MusicUcNasServerListResponse")
    public record UcNasServerListResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<UcNasServerView> items
    ) {
    }

    @Schema(name = "MusicUcBindingInfo")
    public record UcBindingInfo(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String bindingId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accountId,
        String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.BindingStatus status,
        ProfileSummaryView profile,
        String authFlowId,
        Instant boundAt,
        Instant refreshedAt,
        Instant verifiedAt
    ) {
    }

    @Schema(name = "MusicUcReservationInfo")
    public record UcReservationInfo(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String opId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.ReservationKind kind,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String flowId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant slotDeadline
    ) {
    }

    @Schema(name = "MusicUcBindingStatusView")
    public record UcBindingStatusView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean bound,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean denied,
        UcBindingInfo binding,
        @Schema(description = "音源暂时无法核对资料，仍保留绑定摘要") Boolean profileUnavailable,
        UcReservationInfo activeReservation
    ) {
    }

    @Schema(name = "MusicUcBindingStartRequest")
    public record UcBindingStartRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String flowId,
        @Schema(description = "更新本人有效绑定的 Cookie 时传入当前绑定 ID，仅允许同一音源账号") String expectedBindingId,
        String serverId,
        Map<String, String> input
    ) {
    }

    @Schema(name = "MusicUcBindingStartView")
    public record UcBindingStartView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String opId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.ReservationKind kind,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String flowId,
        String qrKey,
        String qrUrl,
        String qrImageDataUrl,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean smsSent,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean immediateConfirmReady,
        Instant slotDeadline,
        String message
    ) {
    }

    @Schema(name = "MusicUcBindingPollView")
    public record UcBindingPollView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String opId,
        String flowId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AuthModels.PollState state,
        String upstreamCode,
        String upstreamErrorKey,
        String failureHint,
        String message,
        String nickname,
        String avatarUrl,
        Boolean switchChannelSuggested,
        Boolean sharedReplicaRead,
        Instant slotDeadline
    ) {
    }

    @Schema(name = "MusicUcBindingConfirmRequest")
    public record UcBindingConfirmRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String opId,
        String riskToken,
        Map<String, String> input
    ) {
    }

    @Schema(name = "MusicUcBindingConfirmView")
    public record UcBindingConfirmView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String bindingId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String accountId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ProviderAccountPool.BindingStatus status,
        ProfileSummaryView profile,
        Instant boundAt
    ) {
    }

    @Schema(name = "MusicUcBindingCancelRequest")
    public record UcBindingCancelRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String opId
    ) {
    }

    @Schema(name = "MusicUcUnbindRequest")
    public record UcUnbindRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String expectedBindingId,
        Boolean retainDevice
    ) {
    }

    @Schema(name = "MusicUcUnbindResponse")
    public record UcUnbindResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean unbound,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String bindingId
    ) {
    }

    @Schema(name = "MusicUcRiskAckView")
    public record UcRiskAckView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String riskToken,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant expiresAt
    ) {
    }

    @Schema(name = "MusicUcResetDeviceResponse")
    public record UcResetDeviceResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean cleared
    ) {
    }

    // ---------- Console & UC: Personal Library Cloud Storage ----------

    @Schema(name = "MusicLibrarySyncConsoleStatusResponse")
    public record LibrarySyncConsoleStatusResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AudiencePolicy.Mode audience,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxPlaylistsPerUser,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxTracksPerPlaylist,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxLibraryKiBPerUser,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int activeUsers,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long totalUsedBytes
    ) {
    }

    @Schema(name = "MusicLibraryArtistRef")
    public record LibraryArtistRef(
        String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name
    ) {
    }

    @Schema(name = "MusicLibraryAlbumRef")
    public record LibraryAlbumRef(
        String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String title
    ) {
    }

    @Schema(name = "MusicLibraryTrackItem")
    public record LibraryTrackItem(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String key,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String encodedRef,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String provider,
        String serverId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String mediaId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String title,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryArtistRef> artists,
        LibraryAlbumRef album,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long durationMs,
        String coverUrl,
        String coverRef,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, String> opaqueIds
    ) {
    }

    @Schema(name = "MusicLibraryPlaylistOrigin")
    public record LibraryPlaylistOrigin(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String sourceId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String collectionId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String collectionType
    ) {
    }

    @Schema(name = "MusicLibraryStatusResponse")
    public record LibraryStatusResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean enabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean allowed,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) AudiencePolicy.Mode audience,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxPlaylists,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int maxTracksPerPlaylist,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long maxBytes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long usedBytes,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int playlistCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long manifestRevision,
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED) boolean cleared,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long generation,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean clearing,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long scratchpadRevision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Long> notesRevisions
    ) {
    }

    @Schema(name = "MusicLibraryPlaylistHeaderView")
    public record LibraryPlaylistHeaderView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
        @JsonProperty("isFavorite") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean isFavorite,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) double rank,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int trackCount,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long createdAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long updatedAt,
        String coverUrl,
        LibraryPlaylistOrigin origin
    ) {
    }

    @Schema(name = "MusicLibraryTagDef")
    public record LibraryTagDef(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String key,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int order,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long createdAt
    ) {
    }

    @Schema(name = "MusicLibraryManifestView")
    public record LibraryManifestView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long generation,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision,
        Long updatedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryPlaylistHeaderView> playlists,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryTagDef> tags,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long scratchpadRevision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Long> notesRevisions,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long usedBytes
    ) {
    }

    @Schema(name = "MusicLibraryManifestPutRequest")
    public record LibraryManifestPutRequest(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long expectedRevision,
        Boolean resumeAfterClear,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryPlaylistHeaderView> playlists,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryTagDef> tags
    ) {
    }

    @Schema(name = "MusicLibraryPlaylistEntryView")
    public record LibraryPlaylistEntryView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String key,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) double pos,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long addedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean fromOrigin,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LibraryTrackItem track
    ) {
    }

    @Schema(name = "MusicLibraryPlaylistView")
    public record LibraryPlaylistView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
        @JsonProperty("isFavorite") @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean isFavorite,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) double rank,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long updatedAt,
        LibraryPlaylistOrigin origin,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryPlaylistEntryView> entries,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long manifestRevision
    ) {
    }

    @Schema(name = "MusicLibraryPlaylistPutRequest")
    public record LibraryPlaylistPutRequest(
        @Schema(description = "首次清空后必须携带 status 返回的 generation") Long expectedGeneration,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long expectedRevision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
        @JsonProperty("isFavorite") Boolean isFavorite,
        Double rank,
        Long updatedAt,
        LibraryPlaylistOrigin origin,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryPlaylistEntryView> entries
    ) {
    }

    @Schema(name = "MusicLibraryScratchpadEntryView")
    public record LibraryScratchpadEntryView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String key,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long addedAt,
        String originLabel,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LibraryTrackItem track
    ) {
    }

    @Schema(name = "MusicLibraryScratchpadView")
    public record LibraryScratchpadView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long updatedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryScratchpadEntryView> entries,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long manifestRevision
    ) {
    }

    @Schema(name = "MusicLibraryScratchpadPutRequest")
    public record LibraryScratchpadPutRequest(
        @Schema(description = "首次清空后必须携带 status 返回的 generation") Long expectedGeneration,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long expectedRevision,
        Long updatedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryScratchpadEntryView> entries
    ) {
    }

    @Schema(name = "MusicLibraryNoteCommentView")
    public record LibraryNoteCommentView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String text,
        Double at,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long createdAt,
        Long editedAt
    ) {
    }

    @Schema(name = "MusicLibrarySongNoteView")
    public record LibrarySongNoteView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String key,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<String> tags,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, Long> tagAddedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long updatedAt,
        LibraryTrackItem track,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibraryNoteCommentView> comments
    ) {
    }

    @Schema(name = "MusicLibraryNotesView")
    public record LibraryNotesView(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int shard,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long revision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long updatedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibrarySongNoteView> songs,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long manifestRevision
    ) {
    }

    @Schema(name = "MusicLibraryNotesPutRequest")
    public record LibraryNotesPutRequest(
        @Schema(description = "首次清空后必须携带 status 返回的 generation") Long expectedGeneration,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long expectedRevision,
        Long updatedAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LibrarySongNoteView> songs
    ) {
    }

    @Schema(name = "MusicBrandingResponse")
    public record BrandingResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String title,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String subtitle,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String icon,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean pageEnabled,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String defaultHomeTab,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean showMyPlaylistsTab,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean showLocalTab,
        @JsonInclude(JsonInclude.Include.NON_NULL) String darkIcon
    ) {
        public BrandingResponse(
            String title,
            String subtitle,
            String icon,
            boolean pageEnabled,
            String defaultHomeTab,
            boolean showMyPlaylistsTab,
            boolean showLocalTab
        ) {
            this(title, subtitle, icon, pageEnabled, defaultHomeTab, showMyPlaylistsTab, showLocalTab, null);
        }
    }

    @Schema(name = "MusicLibraryDeleteResponse")
    public record LibraryDeleteResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean deleted,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long manifestRevision
    ) {
    }
}
