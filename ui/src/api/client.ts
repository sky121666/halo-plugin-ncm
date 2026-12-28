import { axiosInstance } from '@halo-dev/api-client'
import type {
  MusicAccountsAuditResponse,
  MusicAdminCancelReservationRequest,
  MusicAdminTestNotificationResponse,
  MusicAdminVerifyBindingRequest,
  MusicAdminVerifyBindingResponse,
  MusicAiStatusResponse,
  MusicCancelResultResponse,
  MusicConfigDefaultsView,
  MusicDenylistResponse,
  MusicFeaturedDeleteResponse,
  MusicFeaturedPlaylistCreateRequest,
  MusicFeaturedPlaylistListResponse,
  MusicFeaturedPlaylistUpdateRequest,
  MusicFeaturedPlaylistView,
  MusicFeaturedReorderRequest,
  MusicFeaturedReorderResponse,
  MusicLibrarySyncConsoleStatusResponse,
  MusicNasServerCreateRequest,
  MusicNasServerListResponse,
  MusicNasServerRetireResponse,
  MusicNasServerUpdateRequest,
  MusicNasServerView,
  MusicPreflightJobListResponse,
  MusicPreflightJobView,
  MusicProviderListResponse,
  MusicProviderPolicyUpdateRequest,
  MusicProviderPolicyUpdateResponse,
  MusicProviderPolicyView,
  MusicProviderQuotaUpdateRequest,
  MusicProviderQuotaView,
  MusicRemoveDenylistRequest,
  MusicRemoveDenylistResponse,
  MusicResolveLinkRequest,
  MusicResolveLinkResponse,
  MusicRevokeBindingResponse,
  MusicShowcaseDisableResponse,
  MusicShowcaseListResponse,
  MusicShowcaseSaveRequest,
  MusicShowcaseView,
  MusicTrafficSummary,
  MusicUcBindingCancelRequest,
  MusicUcBindingConfirmRequest,
  MusicUcBindingConfirmView,
  MusicUcBindingPollView,
  MusicUcBindingStartRequest,
  MusicUcBindingStartView,
  MusicUcBindingStatusView,
  MusicUcNasServerListResponse,
  MusicUcResetDeviceResponse,
  MusicUcRiskAckView,
  MusicUcUnbindRequest,
  MusicUcUnbindResponse,
} from './types'

export interface RequestOptions {
  url?: string
  method?: string
  data?: unknown
  headers?: Record<string, string>
  params?: Record<string, unknown>
  signal?: AbortSignal
  [key: string]: unknown
}

export interface RequestArgs {
  url: string
  options: RequestOptions & { method: string }
}

function requireParam(fn: string, name: string, value: unknown): string {
  if (value === null || value === undefined || value === '') {
    throw new Error(`Required parameter ${name} was null or undefined when calling ${fn}.`)
  }
  return String(value)
}

function pathSeg(fn: string, name: string, value: unknown): string {
  return encodeURIComponent(requireParam(fn, name, value))
}

function appendQuery(url: string, params?: Record<string, unknown>): string {
  if (!params) return url
  const qs = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null) {
      qs.set(k, String(v))
    }
  }
  const query = qs.toString()
  if (!query) return url
  return `${url}${url.includes('?') ? '&' : '?'}${query}`
}

function compactHeaders(record?: Record<string, string | undefined>): Record<string, string> | undefined {
  if (!record) return undefined
  const out: Record<string, string> = {}
  let has = false
  for (const [k, v] of Object.entries(record)) {
    if (v !== undefined) {
      out[k] = v
      has = true
    }
  }
  return has ? out : undefined
}

function send<T>(
  method: string,
  url: string,
  args: {
    params?: Record<string, unknown>
    headers?: Record<string, string | undefined>
    data?: unknown
    options?: RequestOptions
  } = {},
) {
  const { options, params, headers, data } = args
  const fullUrl = appendQuery(url, params)
  const mergedHeaders = compactHeaders({ ...headers, ...options?.headers })
  const payload =
    data !== undefined && mergedHeaders?.['Content-Type'] === 'application/json' && typeof data !== 'string'
      ? JSON.stringify(data)
      : data
  return axiosInstance.request<T>({
    ...options,
    method,
    url: fullUrl,
    ...(mergedHeaders ? { headers: mergedHeaders } : {}),
    ...(payload !== undefined ? { data: payload } : {}),
  })
}

export const musicPublicApi = {
  getMusicAiStatus(p: { language?: string } = {}, options?: RequestOptions) {
    return send<MusicAiStatusResponse>('GET', `/apis/api.music.5ee.net/v1alpha1/ai-status`, { params: { 'language': p.language }, options })
  },
  getMusicConfigDefaults(p: { client?: string; language?: string } = {}, options?: RequestOptions) {
    return send<MusicConfigDefaultsView>('GET', `/apis/api.music.5ee.net/v1alpha1/config-defaults`, { params: { 'client': p.client, 'language': p.language }, options })
  },
  listMusicProviders(p: { language?: string } = {}, options?: RequestOptions) {
    return send<MusicProviderListResponse>('GET', `/apis/api.music.5ee.net/v1alpha1/providers`, { params: { 'language': p.language }, options })
  },
  resolveMusicLink(p: { musicResolveLinkRequest: MusicResolveLinkRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicResolveLinkResponse>('POST', `/apis/api.music.5ee.net/v1alpha1/link-resolve`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicResolveLinkRequest, options })
  },
  rollbackMusicConfigDefaults(p: { client: string; xMusicExpectedRevision: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicConfigDefaultsView>('POST', `/apis/api.music.5ee.net/v1alpha1/config-defaults/${pathSeg('rollbackMusicConfigDefaults', 'client', p.client)}/rollback`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'X-Music-Expected-Revision': p.xMusicExpectedRevision != null ? String(p.xMusicExpectedRevision) : undefined }, options })
  },
}

export const musicConsoleApi = {
  cancelConsolePreflightJob(p: { jobId: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicCancelResultResponse>('DELETE', `/apis/console.api.music.5ee.net/v1alpha1/preflight-jobs/${pathSeg('cancelConsolePreflightJob', 'jobId', p.jobId)}`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  cancelConsoleReservation(p: { p: string; musicAdminCancelReservationRequest: MusicAdminCancelReservationRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicCancelResultResponse>('POST', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('cancelConsoleReservation', 'p', p.p)}/accounts/cancel-reservation`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicAdminCancelReservationRequest, options })
  },
  createConsoleFeaturedPlaylist(p: { musicFeaturedPlaylistCreateRequest: MusicFeaturedPlaylistCreateRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicFeaturedPlaylistView>('POST', `/apis/console.api.music.5ee.net/v1alpha1/featured-playlists`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicFeaturedPlaylistCreateRequest, options })
  },
  createConsoleNasServer(p: { p: string; musicNasServerCreateRequest: MusicNasServerCreateRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicNasServerView>('POST', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('createConsoleNasServer', 'p', p.p)}/servers/create`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicNasServerCreateRequest, options })
  },
  deleteConsoleFeaturedPlaylist(p: { id: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicFeaturedDeleteResponse>('DELETE', `/apis/console.api.music.5ee.net/v1alpha1/featured-playlists/${pathSeg('deleteConsoleFeaturedPlaylist', 'id', p.id)}`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  deleteConsoleShowcase(p: { p: string; serverId: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicShowcaseDisableResponse>('DELETE', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('deleteConsoleShowcase', 'p', p.p)}/showcase`, { params: { 'serverId': p.serverId }, headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  getConsoleLibrarySyncStatus(options?: RequestOptions) {
    return send<MusicLibrarySyncConsoleStatusResponse>('GET', `/apis/console.api.music.5ee.net/v1alpha1/library-sync/status`, { options })
  },
  getConsolePreflightJob(p: { jobId: string }, options?: RequestOptions) {
    return send<MusicPreflightJobView>('GET', `/apis/console.api.music.5ee.net/v1alpha1/preflight-jobs/${pathSeg('getConsolePreflightJob', 'jobId', p.jobId)}`, { options })
  },
  getConsoleProviderPolicy(p: { p: string }, options?: RequestOptions) {
    return send<MusicProviderPolicyView>('GET', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('getConsoleProviderPolicy', 'p', p.p)}/policy`, { options })
  },
  getConsoleProviderQuota(p: { p: string }, options?: RequestOptions) {
    return send<MusicProviderQuotaView>('GET', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('getConsoleProviderQuota', 'p', p.p)}/quota`, { options })
  },
  getConsoleShowcase(p: { p: string }, options?: RequestOptions) {
    return send<MusicShowcaseListResponse>('GET', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('getConsoleShowcase', 'p', p.p)}/showcase`, { options })
  },
  getConsoleTrafficSummary(options?: RequestOptions) {
    return send<MusicTrafficSummary>('GET', `/apis/console.api.music.5ee.net/v1alpha1/traffic/summary`, { options })
  },
  listConsoleDenylist(p: { p: string }, options?: RequestOptions) {
    return send<MusicDenylistResponse>('GET', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('listConsoleDenylist', 'p', p.p)}/denylist/list`, { options })
  },
  listConsoleFeaturedPlaylists(options?: RequestOptions) {
    return send<MusicFeaturedPlaylistListResponse>('GET', `/apis/console.api.music.5ee.net/v1alpha1/featured-playlists`, { options })
  },
  listConsoleNasServers(p: { p: string }, options?: RequestOptions) {
    return send<MusicNasServerListResponse>('GET', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('listConsoleNasServers', 'p', p.p)}/servers/list`, { options })
  },
  listConsolePreflightJobs(options?: RequestOptions) {
    return send<MusicPreflightJobListResponse>('GET', `/apis/console.api.music.5ee.net/v1alpha1/preflight-jobs`, { options })
  },
  listConsoleProviderAccounts(p: { p: string }, options?: RequestOptions) {
    return send<MusicAccountsAuditResponse>('GET', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('listConsoleProviderAccounts', 'p', p.p)}/accounts`, { options })
  },
  removeConsoleDenylist(p: { p: string; musicRemoveDenylistRequest: MusicRemoveDenylistRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicRemoveDenylistResponse>('POST', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('removeConsoleDenylist', 'p', p.p)}/denylist/remove`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicRemoveDenylistRequest, options })
  },
  reorderConsoleFeaturedPlaylists(p: { musicFeaturedReorderRequest: MusicFeaturedReorderRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicFeaturedReorderResponse>('POST', `/apis/console.api.music.5ee.net/v1alpha1/featured-playlists/-/reorder`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicFeaturedReorderRequest, options })
  },
  retireConsoleNasServer(p: { p: string; serverId: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicNasServerRetireResponse>('DELETE', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('retireConsoleNasServer', 'p', p.p)}/servers/${pathSeg('retireConsoleNasServer', 'serverId', p.serverId)}`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  revokeConsoleBinding(p: { p: string; bindingId: string; xMusicRequest?: string; deny?: string; reason?: string }, options?: RequestOptions) {
    return send<MusicRevokeBindingResponse>('DELETE', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('revokeConsoleBinding', 'p', p.p)}/accounts/${pathSeg('revokeConsoleBinding', 'bindingId', p.bindingId)}`, { params: { 'deny': p.deny, 'reason': p.reason }, headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  sendConsoleTestNotification(p: { xMusicRequest?: string } = {}, options?: RequestOptions) {
    return send<MusicAdminTestNotificationResponse>('POST', `/apis/console.api.music.5ee.net/v1alpha1/notifications/test`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  startConsoleFeaturedPreflight(p: { id: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicPreflightJobView>('POST', `/apis/console.api.music.5ee.net/v1alpha1/featured-playlists/${pathSeg('startConsoleFeaturedPreflight', 'id', p.id)}/preflight`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  updateConsoleFeaturedPlaylist(p: { id: string; musicFeaturedPlaylistUpdateRequest: MusicFeaturedPlaylistUpdateRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicFeaturedPlaylistView>('PUT', `/apis/console.api.music.5ee.net/v1alpha1/featured-playlists/${pathSeg('updateConsoleFeaturedPlaylist', 'id', p.id)}`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicFeaturedPlaylistUpdateRequest, options })
  },
  updateConsoleNasServer(p: { p: string; serverId: string; musicNasServerUpdateRequest: MusicNasServerUpdateRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicNasServerView>('PUT', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('updateConsoleNasServer', 'p', p.p)}/servers/${pathSeg('updateConsoleNasServer', 'serverId', p.serverId)}`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicNasServerUpdateRequest, options })
  },
  updateConsoleProviderPolicy(p: { p: string; musicProviderPolicyUpdateRequest: MusicProviderPolicyUpdateRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicProviderPolicyUpdateResponse>('PUT', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('updateConsoleProviderPolicy', 'p', p.p)}/policy`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicProviderPolicyUpdateRequest, options })
  },
  updateConsoleProviderQuota(p: { p: string; musicProviderQuotaUpdateRequest: MusicProviderQuotaUpdateRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicProviderQuotaView>('PUT', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('updateConsoleProviderQuota', 'p', p.p)}/quota`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicProviderQuotaUpdateRequest, options })
  },
  updateConsoleShowcase(p: { p: string; musicShowcaseSaveRequest: MusicShowcaseSaveRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicShowcaseView>('PUT', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('updateConsoleShowcase', 'p', p.p)}/showcase`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicShowcaseSaveRequest, options })
  },
  verifyConsoleBinding(p: { p: string; musicAdminVerifyBindingRequest: MusicAdminVerifyBindingRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicAdminVerifyBindingResponse>('POST', `/apis/console.api.music.5ee.net/v1alpha1/providers/${pathSeg('verifyConsoleBinding', 'p', p.p)}/accounts/verify`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicAdminVerifyBindingRequest, options })
  },
}

export const musicUcApi = {
  cancelUcBinding(p: { p: string; musicUcBindingCancelRequest: MusicUcBindingCancelRequest; xMusicRequest?: string; xMusicExpectedOwner?: string }, options?: RequestOptions) {
    return send<MusicCancelResultResponse>('POST', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('cancelUcBinding', 'p', p.p)}/binding/cancel`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'X-Music-Expected-Owner': p.xMusicExpectedOwner != null ? String(p.xMusicExpectedOwner) : undefined, 'Content-Type': 'application/json' }, data: p.musicUcBindingCancelRequest, options })
  },
  confirmUcBinding(p: { p: string; musicUcBindingConfirmRequest: MusicUcBindingConfirmRequest; xMusicRequest?: string; xMusicExpectedOwner?: string }, options?: RequestOptions) {
    return send<MusicUcBindingConfirmView>('POST', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('confirmUcBinding', 'p', p.p)}/binding/confirm`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'X-Music-Expected-Owner': p.xMusicExpectedOwner != null ? String(p.xMusicExpectedOwner) : undefined, 'Content-Type': 'application/json' }, data: p.musicUcBindingConfirmRequest, options })
  },
  getUcBindingStatus(p: { p: string; refreshProfile?: boolean; xMusicExpectedOwner?: string }, options?: RequestOptions) {
    return send<MusicUcBindingStatusView>('GET', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('getUcBindingStatus', 'p', p.p)}/binding/status`, { params: { 'refreshProfile': p.refreshProfile }, headers: { 'X-Music-Expected-Owner': p.xMusicExpectedOwner != null ? String(p.xMusicExpectedOwner) : undefined }, options })
  },
  issueUcRiskAck(p: { p: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicUcRiskAckView>('POST', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('issueUcRiskAck', 'p', p.p)}/binding/risk-ack`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  listUcAvailableServers(p: { p: string }, options?: RequestOptions) {
    return send<MusicUcNasServerListResponse>('GET', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('listUcAvailableServers', 'p', p.p)}/servers/list`, { options })
  },
  pollUcBinding(p: { p: string; opId: string; xMusicExpectedOwner?: string }, options?: RequestOptions) {
    return send<MusicUcBindingPollView>('GET', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('pollUcBinding', 'p', p.p)}/binding/poll`, { params: { 'opId': p.opId }, headers: { 'X-Music-Expected-Owner': p.xMusicExpectedOwner != null ? String(p.xMusicExpectedOwner) : undefined }, options })
  },
  resetUcDevice(p: { p: string; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicUcResetDeviceResponse>('POST', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('resetUcDevice', 'p', p.p)}/binding/reset-device`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined }, options })
  },
  startUcBinding(p: { p: string; musicUcBindingStartRequest: MusicUcBindingStartRequest; xMusicRequest?: string; xMusicExpectedOwner?: string }, options?: RequestOptions) {
    return send<MusicUcBindingStartView>('POST', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('startUcBinding', 'p', p.p)}/binding/start`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'X-Music-Expected-Owner': p.xMusicExpectedOwner != null ? String(p.xMusicExpectedOwner) : undefined, 'Content-Type': 'application/json' }, data: p.musicUcBindingStartRequest, options })
  },
  unbindUcAccount(p: { p: string; musicUcUnbindRequest: MusicUcUnbindRequest; xMusicRequest?: string }, options?: RequestOptions) {
    return send<MusicUcUnbindResponse>('POST', `/apis/uc.api.music.5ee.net/v1alpha1/providers/${pathSeg('unbindUcAccount', 'p', p.p)}/binding/unbind`, { headers: { 'X-Music-Request': p.xMusicRequest != null ? String(p.xMusicRequest) : undefined, 'Content-Type': 'application/json' }, data: p.musicUcUnbindRequest, options })
  },
}

export const musicFrontstageApi = {
  frontstageCard(p: { ref: string }, options?: RequestOptions) {
    return send<string>('GET', `/music/v1/cards/${pathSeg('frontstageCard', 'ref', p.ref)}`, { options })
  },
  frontstageCatalog(p: { ref: string; offset?: number; limit?: number; expectedBindingId?: string; xMusicExpectedOwner?: string }, options?: RequestOptions) {
    return send<string>('GET', `/music/v1/catalog/${pathSeg('frontstageCatalog', 'ref', p.ref)}`, { params: { 'offset': p.offset, 'limit': p.limit, 'expectedBindingId': p.expectedBindingId }, headers: { 'X-Music-Expected-Owner': p.xMusicExpectedOwner != null ? String(p.xMusicExpectedOwner) : undefined }, options })
  },
  frontstageSearch(p: { provider: string; q: string; scope?: string; offset?: number; limit?: number; serverId?: string; expectedBindingId?: string; xMusicExpectedOwner?: string }, options?: RequestOptions) {
    return send<string>('GET', `/music/v1/search/${pathSeg('frontstageSearch', 'provider', p.provider)}`, { params: { 'q': p.q, 'scope': p.scope, 'offset': p.offset, 'limit': p.limit, 'serverId': p.serverId, 'expectedBindingId': p.expectedBindingId }, headers: { 'X-Music-Expected-Owner': p.xMusicExpectedOwner != null ? String(p.xMusicExpectedOwner) : undefined }, options })
  },
}

function revisionDeleteArgs(
  fn: string,
  url: string,
  xMusicExpectedRevision: string,
  xMusicRequest?: string,
  options: RequestOptions = {},
  method = 'DELETE',
): RequestArgs {
  const rev = requireParam(fn, 'xMusicExpectedRevision', xMusicExpectedRevision)
  const headers: Record<string, string> = {
    ...(xMusicRequest != null ? { 'X-Music-Request': String(xMusicRequest) } : {}),
    'X-Music-Expected-Revision': rev,
    ...options.headers,
  }
  return { url, options: { ...options, method, headers } }
}

export function ApiMusic5eeNetV1alpha1MusicApiAxiosParamCreator() {
  return {
    async deleteMyMusicConfig(
      client: string,
      xMusicExpectedRevision: string,
      xMusicRequest?: string,
      options?: RequestOptions,
    ): Promise<RequestArgs> {
      const c = encodeURIComponent(requireParam('deleteMyMusicConfig', 'client', client))
      return revisionDeleteArgs(
        'deleteMyMusicConfig',
        `/apis/api.music.5ee.net/v1alpha1/my-configs/${c}`,
        xMusicExpectedRevision,
        xMusicRequest,
        options,
      )
    },
    async rollbackMusicConfigDefaults(
      client: string,
      xMusicExpectedRevision: string,
      xMusicRequest?: string,
      options?: RequestOptions,
    ): Promise<RequestArgs> {
      const c = encodeURIComponent(requireParam('rollbackMusicConfigDefaults', 'client', client))
      return revisionDeleteArgs(
        'rollbackMusicConfigDefaults',
        `/apis/api.music.5ee.net/v1alpha1/config-defaults/${c}/rollback`,
        xMusicExpectedRevision,
        xMusicRequest,
        options,
        'POST',
      )
    },
  }
}

export function UcApiMusic5eeNetV1alpha1MusicUcApiAxiosParamCreator() {
  return {
    async deleteUcLibraryAll(
      xMusicExpectedRevision: string,
      xMusicRequest?: string,
      options?: RequestOptions,
    ): Promise<RequestArgs> {
      return revisionDeleteArgs(
        'deleteUcLibraryAll',
        '/apis/uc.api.music.5ee.net/v1alpha1/library/manifest/doc',
        xMusicExpectedRevision,
        xMusicRequest,
        options,
      )
    },
    async deleteUcLibraryPlaylist(
      id: string,
      xMusicExpectedRevision: string,
      xMusicRequest?: string,
      options?: RequestOptions,
    ): Promise<RequestArgs> {
      const pid = pathSeg('deleteUcLibraryPlaylist', 'id', id)
      return revisionDeleteArgs(
        'deleteUcLibraryPlaylist',
        `/apis/uc.api.music.5ee.net/v1alpha1/library/playlists/${pid}/doc`,
        xMusicExpectedRevision,
        xMusicRequest,
        options,
      )
    },
    async deleteUcLibraryScratchpad(
      xMusicExpectedRevision: string,
      xMusicRequest?: string,
      options?: RequestOptions,
    ): Promise<RequestArgs> {
      return revisionDeleteArgs(
        'deleteUcLibraryScratchpad',
        '/apis/uc.api.music.5ee.net/v1alpha1/library/scratchpad/doc',
        xMusicExpectedRevision,
        xMusicRequest,
        options,
      )
    },
    async deleteUcLibraryNotes(
      shard: string,
      xMusicExpectedRevision: string,
      xMusicRequest?: string,
      options?: RequestOptions,
    ): Promise<RequestArgs> {
      const s = pathSeg('deleteUcLibraryNotes', 'shard', shard)
      return revisionDeleteArgs(
        'deleteUcLibraryNotes',
        `/apis/uc.api.music.5ee.net/v1alpha1/library/notes/${s}/doc`,
        xMusicExpectedRevision,
        xMusicRequest,
        options,
      )
    },
  }
}
