// Typed DTOs for plugin-ncm Console, UC, and Editor UI

export interface MusicAccountBindingAuditView {
    'accountId': string;
    'authFlowId'?: string;
    'bindingId': string;
    'boundAt'?: string;
    'ownerKey': string;
    'profile'?: MusicProfileSummaryView;
    'refreshedAt'?: string;
    'serverId'?: string;
    'status': MusicAccountBindingAuditViewStatusEnum;
    'verifiedAt'?: string;
}

export const MusicAccountBindingAuditViewStatusEnum = {
    Active: 'ACTIVE',
    PendingRecovery: 'PENDING_RECOVERY',
    RebindRequired: 'REBIND_REQUIRED'
} as const;

export type MusicAccountBindingAuditViewStatusEnum = typeof MusicAccountBindingAuditViewStatusEnum[keyof typeof MusicAccountBindingAuditViewStatusEnum];

export interface MusicAccountsAuditResponse {
    'bindings': Array<MusicAccountBindingAuditView>;
    'poolVersion': number;
    'provider': string;
    'reservations': Array<MusicReservationAuditView>;
}

export interface MusicAdminCancelReservationRequest {
    'deny'?: boolean;
    'opId': string;
    'ownerKey': string;
    'reason'?: string;
}

export interface MusicAdminTestNotificationResponse {
    'message': string;
    'notificationsEnabled': boolean;
    'recipient': string;
    'sent': boolean;
}

export interface MusicAdminVerifyBindingRequest {
    'bindingId': string;
}

export interface MusicAdminVerifyBindingResponse {
    'bindingId': string;
    'message': string;
    'notified': boolean;
    'outcome': string;
    'status': MusicAdminVerifyBindingResponseStatusEnum;
    'verifiedAt'?: string;
}

export const MusicAdminVerifyBindingResponseStatusEnum = {
    Active: 'ACTIVE',
    PendingRecovery: 'PENDING_RECOVERY',
    RebindRequired: 'REBIND_REQUIRED'
} as const;

export type MusicAdminVerifyBindingResponseStatusEnum = typeof MusicAdminVerifyBindingResponseStatusEnum[keyof typeof MusicAdminVerifyBindingResponseStatusEnum];

export interface MusicAiStatusResponse {
    'allowedRoles': Array<string>;
    'audience': MusicAiStatusResponseAudienceEnum;
    'available': boolean;
    'dailyCallLimit': number;
    'enabled': boolean;
    'modelName': string;
    'runtimePresent': boolean;
    'usedToday': number;
}

export const MusicAiStatusResponseAudienceEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicAiStatusResponseAudienceEnum = typeof MusicAiStatusResponseAudienceEnum[keyof typeof MusicAiStatusResponseAudienceEnum];

export interface MusicAuthFlowView {
    'fields': Array<string>;
    'id': string;
    'kind': MusicAuthFlowViewKindEnum;
    'label': string;
    'multiReplicaStateless': boolean;
    'requiresUpstreamServer': boolean;
}

export const MusicAuthFlowViewKindEnum = {
    Qr: 'QR',
    Sms: 'SMS',
    Password: 'PASSWORD',
    ServerForm: 'SERVER_FORM',
    Cookie: 'COOKIE'
} as const;

export type MusicAuthFlowViewKindEnum = typeof MusicAuthFlowViewKindEnum[keyof typeof MusicAuthFlowViewKindEnum];

export interface MusicCancelResultResponse {
    'canceled': boolean;
    'jobId'?: string;
    'opId'?: string;
}

export interface MusicConfigDefaultsView {
    'client': string;
    'config': { [key: string]: object; };
    'hasPrevious': boolean;
    'ignoredUnknownKeys'?: Array<string>;
    'revision': number;
    'schemaVersion': number;
}

export interface MusicDenylistEntryView {
    'by'?: string;
    'deniedAt'?: string;
    'ownerKey': string;
    'reason'?: string;
}

export interface MusicDenylistResponse {
    'items': Array<MusicDenylistEntryView>;
}

export interface MusicEffectiveAccess {
    'authFlowId'?: string;
    'authzEpoch': number;
    'bindingId'?: string;
    'bindingStatus'?: MusicEffectiveAccessBindingStatusEnum;
    'bound': boolean;
    'canBind': boolean;
    'canPublicRead': boolean;
    'canReadLibrary': boolean;
    'canWrite': boolean;
    'ownerKey': string;
    'serverId'?: string;
    'verifiedAt'?: string;
}

export const MusicEffectiveAccessBindingStatusEnum = {
    Active: 'ACTIVE',
    PendingRecovery: 'PENDING_RECOVERY',
    RebindRequired: 'REBIND_REQUIRED'
} as const;

export type MusicEffectiveAccessBindingStatusEnum = typeof MusicEffectiveAccessBindingStatusEnum[keyof typeof MusicEffectiveAccessBindingStatusEnum];

export interface MusicFeaturedDeleteResponse {
    'deleted': boolean;
    'id': string;
}

export interface MusicFeaturedPlaylistCreateRequest {
    'coverUrl'?: string;
    'creatorName'?: string;
    'description'?: string;
    'guestDefaultPlayer'?: boolean;
    'playlistId': string;
    'providerId': string;
    'published'?: boolean;
    'serverId'?: string;
    'sortOrder'?: number;
    'title'?: string;
    'trackCount'?: number;
}

export interface MusicFeaturedPlaylistListResponse {
    'items': Array<MusicFeaturedPlaylistView>;
}

export interface MusicFeaturedPlaylistUpdateRequest {
    'coverUrl'?: string;
    'creatorName'?: string;
    'description'?: string;
    'guestDefaultPlayer'?: boolean;
    'published'?: boolean;
    'title'?: string;
    'trackCount'?: number;
}

export interface MusicFeaturedPlaylistView {
    'coverUrl'?: string;
    'creatorName'?: string;
    'description'?: string;
    'encodedRef': string;
    'guestDefaultPlayer': boolean;
    'id': string;
    'playlistId': string;
    'preflight'?: MusicPreflightSummaryView;
    'providerId': string;
    'published': boolean;
    'revision'?: string;
    'serverId'?: string;
    'sortOrder': number;
    'title': string;
    'trackCount': number;
    'updatedAt'?: string;
    'usesShowcase': boolean;
}

export interface MusicFeaturedReorderRequest {
    'ids': Array<string>;
}

export interface MusicFeaturedReorderResponse {
    'reordered': number;
}

export interface MusicLibrarySyncConsoleStatusResponse {
    'activeUsers': number;
    'audience': MusicLibrarySyncConsoleStatusResponseAudienceEnum;
    'enabled': boolean;
    'maxLibraryKiBPerUser': number;
    'maxPlaylistsPerUser': number;
    'maxTracksPerPlaylist': number;
    'totalUsedBytes': number;
}

export const MusicLibrarySyncConsoleStatusResponseAudienceEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicLibrarySyncConsoleStatusResponseAudienceEnum = typeof MusicLibrarySyncConsoleStatusResponseAudienceEnum[keyof typeof MusicLibrarySyncConsoleStatusResponseAudienceEnum];

export interface MusicNasServerCreateRequest {
    'allowLan'?: boolean;
    'allowedLanCidrs'?: Array<string>;
    'baseUrl'?: string;
    'displayName'?: string;
    'fnId'?: string;
    'maxConcurrentStreams'?: number;
    'spkiSha256Pins'?: Array<string>;
}

export interface MusicNasServerListResponse {
    'items': Array<MusicNasServerView>;
}

export interface MusicNasServerRetireResponse {
    'drainedBatch': number;
    'retired': boolean;
    'serverId': string;
}

export interface MusicNasServerUpdateRequest {
    'allowLan'?: boolean;
    'allowedLanCidrs'?: Array<string>;
    'displayName'?: string;
    'maxBytesPerMinute'?: number;
    'maxConcurrentStreams'?: number;
    'spkiSha256Pins'?: Array<string>;
}

export interface MusicNasServerView {
    'allowLan': boolean;
    'allowedLanCidrs': Array<string>;
    'baseUrl': string;
    'createdAt'?: string;
    'displayName': string;
    'maxBytesPerMinute': number;
    'maxConcurrentStreams': number;
    'providerId': string;
    'retired': boolean;
    'retiredAt'?: string;
    'serverId': string;
    'spkiSha256Pins': Array<string>;
}

export interface MusicPreflightJobListResponse {
    'items': Array<MusicPreflightJobView>;
}

export interface MusicPreflightJobView {
    'error'?: string;
    'featuredId': string;
    'full': number;
    'issues': Array<MusicPreflightTrackIssueView>;
    'jobId': string;
    'pending': number;
    'revision'?: string;
    'startedAt'?: string;
    'state': MusicPreflightJobViewStateEnum;
    'total': number;
    'trial': number;
    'unavailable': number;
    'updatedAt'?: string;
}

export const MusicPreflightJobViewStateEnum = {
    Running: 'RUNNING',
    Completed: 'COMPLETED',
    Canceled: 'CANCELED',
    Failed: 'FAILED'
} as const;

export type MusicPreflightJobViewStateEnum = typeof MusicPreflightJobViewStateEnum[keyof typeof MusicPreflightJobViewStateEnum];

export interface MusicPreflightSummaryView {
    'fullCount': number;
    'pendingCount': number;
    'playlistRevision'?: string;
    'totalTracks': number;
    'trialCount': number;
    'unavailableCount': number;
    'verifiedAt'?: string;
}

export interface MusicPreflightTrackIssueView {
    'artist': string;
    'itemId': string;
    'status': string;
    'title': string;
}

export interface MusicProfileSummaryView {
    'avatarUrl'?: string;
    'nickname'?: string;
}

export interface MusicProviderBadge {
    'color': string;
    'glyph': string;
}

export interface MusicProviderListResponse {
    'items': Array<MusicProviderView>;
    'ownerKey'?: string;
}

export interface MusicProviderPolicyUpdateRequest {
    'bindMode'?: MusicProviderPolicyUpdateRequestBindModeEnum;
    'bindRoles'?: Array<string>;
    'cloudPlaybackEnabled'?: boolean;
    'enabled'?: boolean;
    'expectedPoolVersion': number;
    'libraryWriteMode'?: MusicProviderPolicyUpdateRequestLibraryWriteModeEnum;
    'publicReadMode'?: MusicProviderPolicyUpdateRequestPublicReadModeEnum;
    'publicReadRoles'?: Array<string>;
}

export const MusicProviderPolicyUpdateRequestBindModeEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderPolicyUpdateRequestBindModeEnum = typeof MusicProviderPolicyUpdateRequestBindModeEnum[keyof typeof MusicProviderPolicyUpdateRequestBindModeEnum];
export const MusicProviderPolicyUpdateRequestLibraryWriteModeEnum = {
    InheritBind: 'INHERIT_BIND',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderPolicyUpdateRequestLibraryWriteModeEnum = typeof MusicProviderPolicyUpdateRequestLibraryWriteModeEnum[keyof typeof MusicProviderPolicyUpdateRequestLibraryWriteModeEnum];
export const MusicProviderPolicyUpdateRequestPublicReadModeEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderPolicyUpdateRequestPublicReadModeEnum = typeof MusicProviderPolicyUpdateRequestPublicReadModeEnum[keyof typeof MusicProviderPolicyUpdateRequestPublicReadModeEnum];

export interface MusicProviderPolicyUpdateResponse {
    'bindMode': MusicProviderPolicyUpdateResponseBindModeEnum;
    'enabled': boolean;
    'policyVersion': number;
    'poolVersion': number;
    'provider': string;
}

export const MusicProviderPolicyUpdateResponseBindModeEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderPolicyUpdateResponseBindModeEnum = typeof MusicProviderPolicyUpdateResponseBindModeEnum[keyof typeof MusicProviderPolicyUpdateResponseBindModeEnum];

export interface MusicProviderPolicyView {
    'bindMode': MusicProviderPolicyViewBindModeEnum;
    'bindRoles': Array<string>;
    'cloudPlaybackEnabled'?: boolean;
    'enabled': boolean;
    'libraryWriteMode': MusicProviderPolicyViewLibraryWriteModeEnum;
    'policyVersion': number;
    'poolVersion': number;
    'provider': string;
    'publicReadMode': MusicProviderPolicyViewPublicReadModeEnum;
    'publicReadRoles': Array<string>;
}

export const MusicProviderPolicyViewBindModeEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderPolicyViewBindModeEnum = typeof MusicProviderPolicyViewBindModeEnum[keyof typeof MusicProviderPolicyViewBindModeEnum];
export const MusicProviderPolicyViewLibraryWriteModeEnum = {
    InheritBind: 'INHERIT_BIND',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderPolicyViewLibraryWriteModeEnum = typeof MusicProviderPolicyViewLibraryWriteModeEnum[keyof typeof MusicProviderPolicyViewLibraryWriteModeEnum];
export const MusicProviderPolicyViewPublicReadModeEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderPolicyViewPublicReadModeEnum = typeof MusicProviderPolicyViewPublicReadModeEnum[keyof typeof MusicProviderPolicyViewPublicReadModeEnum];

export interface MusicProviderQuotaUpdateRequest {
    'effectiveMaxBindings': number;
    'expectedPoolVersion': number;
}

export interface MusicProviderQuotaView {
    'activeBindings': number;
    'activeReservations': number;
    'authzEpoch': number;
    'bindMode': MusicProviderQuotaViewBindModeEnum;
    'effectiveMaxBindings': number;
    'enabled': boolean;
    'hardDeleteQueueCap': number;
    'maxAllowedBindings': number;
    'maxPoolBytes': number;
    'occupied': number;
    'pendingSecretDeletes': number;
    'policyVersion': number;
    'poolVersion': number;
    'providerId': string;
    'reservedRevokeBytes': number;
    'serializedBytes': number;
    'totalWorstCaseDeleteSlots': number;
}

export const MusicProviderQuotaViewBindModeEnum = {
    All: 'ALL',
    Authenticated: 'AUTHENTICATED',
    RoleAllowlist: 'ROLE_ALLOWLIST',
    AdminOnly: 'ADMIN_ONLY',
    Disabled: 'DISABLED'
} as const;

export type MusicProviderQuotaViewBindModeEnum = typeof MusicProviderQuotaViewBindModeEnum[keyof typeof MusicProviderQuotaViewBindModeEnum];

export interface MusicProviderView {
    'accessModel': MusicProviderViewAccessModelEnum;
    'audioQualityLevels'?: Array<string>;
    'authFlows': Array<MusicAuthFlowView>;
    'badge': MusicProviderBadge;
    'capabilities': Array<string>;
    'cloudPlaybackEnabled'?: boolean;
    'cloudTrackDelivery'?: MusicProviderViewCloudTrackDeliveryEnum;
    'displayName': string;
    'effective': MusicEffectiveAccess;
    'enabled': boolean;
    'id': string;
    'lyricFormats': Array<string>;
    'operations': Array<string>;
    'order': number;
    'playbackSurface': string;
    'recommendationPreferenceEntries'?: Array<string>;
    'serverModel': MusicProviderViewServerModelEnum;
    'showcaseAuthFlows': Array<MusicAuthFlowView>;
    'supportsGuestPreflight': boolean;
    'supportsRelayDiscovery': boolean;
    'trackDelivery'?: MusicProviderViewTrackDeliveryEnum;
    'trackDetailsPerRequest'?: number;
}

export const MusicProviderViewAccessModelEnum = {
    PublicGuestAndAccount: 'PUBLIC_GUEST_AND_ACCOUNT',
    AccountOnly: 'ACCOUNT_ONLY',
    AccountOnlyWithShowcase: 'ACCOUNT_ONLY_WITH_SHOWCASE'
} as const;

export type MusicProviderViewAccessModelEnum = typeof MusicProviderViewAccessModelEnum[keyof typeof MusicProviderViewAccessModelEnum];
export const MusicProviderViewCloudTrackDeliveryEnum = {
    Direct: 'DIRECT',
    Proxy: 'PROXY'
} as const;

export type MusicProviderViewCloudTrackDeliveryEnum = typeof MusicProviderViewCloudTrackDeliveryEnum[keyof typeof MusicProviderViewCloudTrackDeliveryEnum];
export const MusicProviderViewServerModelEnum = {
    FixedUpstream: 'FIXED_UPSTREAM',
    AdminManagedServer: 'ADMIN_MANAGED_SERVER'
} as const;

export type MusicProviderViewServerModelEnum = typeof MusicProviderViewServerModelEnum[keyof typeof MusicProviderViewServerModelEnum];
export const MusicProviderViewTrackDeliveryEnum = {
    Direct: 'DIRECT',
    Proxy: 'PROXY'
} as const;

export type MusicProviderViewTrackDeliveryEnum = typeof MusicProviderViewTrackDeliveryEnum[keyof typeof MusicProviderViewTrackDeliveryEnum];

export interface MusicRemoveDenylistRequest {
    'ownerKey': string;
}

export interface MusicRemoveDenylistResponse {
    'removed': boolean;
}

export interface MusicReservationAuditView {
    'flowId': string;
    'kind': MusicReservationAuditViewKindEnum;
    'opId': string;
    'ownerKey': string;
    'slotDeadline': string;
}

export const MusicReservationAuditViewKindEnum = {
    New: 'NEW',
    Rebind: 'REBIND'
} as const;

export type MusicReservationAuditViewKindEnum = typeof MusicReservationAuditViewKindEnum[keyof typeof MusicReservationAuditViewKindEnum];

export interface MusicResolveLinkRequest {
    'preferredKind'?: string;
    'providerId'?: string;
    'serverId'?: string;
    'text': string;
}

export interface MusicResolveLinkResponse {
    'coverUrl'?: string;
    'encodedRef'?: string;
    'itemId'?: string;
    'kind'?: string;
    'matched': boolean;
    'message'?: string;
    'providerId'?: string;
    'serverId'?: string;
    'subtitle'?: string;
    'title'?: string;
    'trackCount'?: number;
}

export interface MusicRevokeBindingResponse {
    'bindingId': string;
    'denied': boolean;
    'revoked': boolean;
}

export interface MusicShowcaseDisableResponse {
    'disabled': boolean;
    'serverId': string;
}

export interface MusicShowcaseListResponse {
    'items': Array<MusicShowcaseView>;
}

export interface MusicShowcaseSaveRequest {
    'acknowledgeCopyrightAndBandwidth': boolean;
    'credentials': { [key: string]: string; };
    'flowId': string;
    'serverId': string;
}

export interface MusicShowcaseView {
    'active': boolean;
    'serverId': string;
    'showcaseEpoch': number;
    'showcaseId'?: string;
    'upstreamSubject': string;
}

export interface MusicTrafficRow {
    'bytesPerSecond': number;
    'kind': string;
    'monthBytes': number;
    'provider': string;
    'recentBytes': Array<number>;
    'todayBytes': number;
}

export interface MusicTrafficSummary {
    'items': Array<MusicTrafficRow>;
    'windowSeconds': number;
    'zoneId': string;
}

export interface MusicUcBindingCancelRequest {
    'opId': string;
}

export interface MusicUcBindingConfirmRequest {
    'input'?: { [key: string]: string; };
    'opId': string;
    'riskToken'?: string;
}

export interface MusicUcBindingConfirmView {
    'accountId': string;
    'bindingId': string;
    'boundAt'?: string;
    'profile'?: MusicProfileSummaryView;
    'provider': string;
    'serverId': string;
    'status': MusicUcBindingConfirmViewStatusEnum;
}

export const MusicUcBindingConfirmViewStatusEnum = {
    Active: 'ACTIVE',
    PendingRecovery: 'PENDING_RECOVERY',
    RebindRequired: 'REBIND_REQUIRED'
} as const;

export type MusicUcBindingConfirmViewStatusEnum = typeof MusicUcBindingConfirmViewStatusEnum[keyof typeof MusicUcBindingConfirmViewStatusEnum];

export interface MusicUcBindingInfo {
    'accountId': string;
    'authFlowId'?: string;
    'bindingId': string;
    'boundAt'?: string;
    'profile'?: MusicProfileSummaryView;
    'refreshedAt'?: string;
    'serverId'?: string;
    'status': MusicUcBindingInfoStatusEnum;
    'verifiedAt'?: string;
}

export const MusicUcBindingInfoStatusEnum = {
    Active: 'ACTIVE',
    PendingRecovery: 'PENDING_RECOVERY',
    RebindRequired: 'REBIND_REQUIRED'
} as const;

export type MusicUcBindingInfoStatusEnum = typeof MusicUcBindingInfoStatusEnum[keyof typeof MusicUcBindingInfoStatusEnum];

export interface MusicUcBindingPollView {
    'avatarUrl'?: string;
    'failureHint'?: string;
    'flowId'?: string;
    'message'?: string;
    'nickname'?: string;
    'opId': string;
    'sharedReplicaRead'?: boolean;
    'slotDeadline'?: string;
    'state': MusicUcBindingPollViewStateEnum;
    'switchChannelSuggested'?: boolean;
    'upstreamCode'?: string;
    'upstreamErrorKey'?: string;
}

export const MusicUcBindingPollViewStateEnum = {
    Waiting: 'WAITING',
    Scanned: 'SCANNED',
    Confirmed: 'CONFIRMED',
    Expired: 'EXPIRED',
    Rejected: 'REJECTED',
    TransientError: 'TRANSIENT_ERROR',
    ChannelUnavailable: 'CHANNEL_UNAVAILABLE'
} as const;

export type MusicUcBindingPollViewStateEnum = typeof MusicUcBindingPollViewStateEnum[keyof typeof MusicUcBindingPollViewStateEnum];

export interface MusicUcBindingStartRequest {
    'expectedBindingId'?: string;
    'flowId': string;
    'input'?: { [key: string]: string; };
    'serverId'?: string;
}

export interface MusicUcBindingStartView {
    'flowId': string;
    'immediateConfirmReady': boolean;
    'kind': MusicUcBindingStartViewKindEnum;
    'message'?: string;
    'opId': string;
    'qrImageDataUrl'?: string;
    'qrKey'?: string;
    'qrUrl'?: string;
    'slotDeadline'?: string;
    'smsSent': boolean;
}

export const MusicUcBindingStartViewKindEnum = {
    New: 'NEW',
    Rebind: 'REBIND'
} as const;

export type MusicUcBindingStartViewKindEnum = typeof MusicUcBindingStartViewKindEnum[keyof typeof MusicUcBindingStartViewKindEnum];

export interface MusicUcBindingStatusView {
    'activeReservation'?: MusicUcReservationInfo;
    'binding'?: MusicUcBindingInfo;
    'bound': boolean;
    'denied': boolean;
    'profileUnavailable'?: boolean;
    'provider': string;
}

export interface MusicUcNasServerListResponse {
    'items': Array<MusicUcNasServerView>;
}

export interface MusicUcNasServerView {
    'displayName': string;
    'hostHint': string;
    'serverId': string;
}

export interface MusicUcReservationInfo {
    'flowId': string;
    'kind': MusicUcReservationInfoKindEnum;
    'opId': string;
    'slotDeadline': string;
}

export const MusicUcReservationInfoKindEnum = {
    New: 'NEW',
    Rebind: 'REBIND'
} as const;

export type MusicUcReservationInfoKindEnum = typeof MusicUcReservationInfoKindEnum[keyof typeof MusicUcReservationInfoKindEnum];

export interface MusicUcResetDeviceResponse {
    'cleared': boolean;
}

export interface MusicUcRiskAckView {
    'expiresAt': string;
    'provider': string;
    'riskToken': string;
}

export interface MusicUcUnbindRequest {
    'expectedBindingId': string;
    'retainDevice'?: boolean;
}

export interface MusicUcUnbindResponse {
    'bindingId': string;
    'unbound': boolean;
}
