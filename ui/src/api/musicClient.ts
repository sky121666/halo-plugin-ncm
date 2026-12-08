/**
 * Strictly typed API client for plugin-ncm v1.0.0 endpoints (MIT).
 * Zero hardcoded provider switches: all UI state derives directly from backend descriptors.
 */

export type AudienceMode = 'ALL' | 'AUTHENTICATED' | 'ROLE_ALLOWLIST' | 'ADMIN_ONLY' | 'DISABLED'
export type LibraryWriteMode = 'INHERIT_BIND' | 'ADMIN_ONLY' | 'DISABLED'
export type AccessModel = 'PUBLIC_GUEST_AND_ACCOUNT' | 'ACCOUNT_ONLY' | 'ACCOUNT_ONLY_WITH_SHOWCASE'
export type ServerModel = 'FIXED_UPSTREAM' | 'ADMIN_MANAGED_SERVER'

export interface AuthFlowDescriptor {
  id: string
  kind: 'QR' | 'SMS' | 'PASSWORD' | 'SERVER_FORM' | string
  label: string
  multiReplicaStateless: boolean
  requiresUpstreamServer: boolean
  fields: string[]
}

export interface ProviderDescriptor {
  id: string
  displayName: string
  badge: { glyph: string; color: string }
  order: number
  enabled: boolean
  playbackSurface: string
  accessModel: AccessModel
  serverModel: ServerModel
  capabilities: string[]
  authFlows: AuthFlowDescriptor[]
  lyricFormats: string[]
  supportsGuestPreflight: boolean
  effective: {
    canPublicRead: boolean
    canBind: boolean
    bound: boolean
    canWrite: boolean
    ownerKey?: string
    bindingId?: string | null
    authzEpoch?: number
    serverId?: string | null
  }
}

export interface ProviderPolicy {
  provider: string
  enabled: boolean
  publicReadMode: AudienceMode
  publicReadRoles: string[]
  bindMode: AudienceMode
  bindRoles: string[]
  libraryWriteMode: LibraryWriteMode
  policyVersion: number
  poolVersion: number
}

export interface ProviderQuota {
  providerId: string
  effectiveMaxBindings: number
  activeBindings: number
  activeReservations: number
  occupied: number
  poolVersion: number
  policyVersion: number
  authzEpoch: number
  enabled: boolean
  bindMode: AudienceMode
  pendingSecretDeletes: number
  totalWorstCaseDeleteSlots: number
  hardDeleteQueueCap: number
  serializedBytes: number
  softLimitBytes?: number
  hardLimitBytes?: number
}

export interface NasServer {
  serverId: string
  providerId: string
  displayName: string
  baseUrl: string
  allowLan: boolean
  allowedLanCidrs: string[]
  spkiSha256Pins: string[]
  maxConcurrentStreams?: number
  retired: boolean
  createdAt?: string
  retiredAt?: string | null
}

export interface ShowcaseItem {
  serverId: string
  showcaseId: string
  upstreamSubject: string
  active: boolean
  showcaseEpoch: number
}

export interface AccountBindingAudit {
  ownerKey: string
  bindingId: string
  accountId: string
  serverId: string | null
  status: string
  profile?: { nickname?: string; avatarUrl?: string | null } | null
  boundAt?: string
  refreshedAt?: string | null
}

export interface ReservationAudit {
  ownerKey: string
  opId: string
  kind: string
  flowId: string
  slotDeadline: string
}

export interface DenylistEntry {
  ownerKey: string
  deniedAt?: string
  by?: string
  reason?: string | null
}

export interface PreflightSummary {
  playlistRevision?: string
  totalTracks: number
  fullCount: number
  trialCount: number
  unavailableCount: number
  pendingCount: number
  verifiedAt?: string
}

export interface FeaturedPlaylistItem {
  id: string
  providerId: string
  serverId?: string | null
  playlistId: string
  encodedRef: string
  title: string
  description?: string
  coverUrl?: string | null
  trackCount?: number
  sortOrder: number
  published: boolean
  guestDefaultPlayer: boolean
  usesShowcase: boolean
  lastPreflight?: PreflightSummary | null
}

export interface PreflightJobStatus {
  jobId: string
  featuredId: string
  revision?: string
  state: 'RUNNING' | 'COMPLETED' | 'CANCELED' | 'FAILED'
  total: number
  full: number
  trial: number
  unavailable: number
  pending: number
  startedAt?: string
  updatedAt?: string
  error?: string | null
}

export interface UcBindingStatus {
  provider: string
  bound: boolean
  denied: boolean
  binding?: {
    bindingId: string
    accountId: string
    serverId?: string | null
    status: string
    profile?: { nickname?: string; avatarUrl?: string | null } | null
    boundAt?: string
  } | null
  activeReservation?: {
    opId: string
    flowId: string
    slotDeadline: string
  } | null
}

export interface UcBindingStartResult {
  opId: string
  flowId: string
  qrKey?: string | null
  qrUrl?: string | null
  qrImageDataUrl?: string | null
  smsSent?: boolean
  immediateConfirmReady?: boolean
  slotDeadline?: string
  message?: string
}

export interface UcBindingPollResult {
  opId: string
  state: 'WAITING' | 'SCANNED' | 'CONFIRMED' | 'EXPIRED' | 'REJECTED' | 'TRANSIENT_ERROR' | 'CHANNEL_UNAVAILABLE'
  upstreamCode?: string | null
  failureHint?: string | null
  message?: string | null
  nickname?: string | null
  avatarUrl?: string | null
  switchChannelSuggested?: boolean
}

const API_BASE = '/apis/api.music.5ee.net/v1alpha1'
const CONSOLE_BASE = '/apis/console.api.music.5ee.net/v1alpha1'
const UC_BASE = '/apis/uc.api.music.5ee.net/v1alpha1'
const FRONT_BASE = '/music/v1'

export class ApiError extends Error {
  readonly status: number
  readonly code: string

  constructor(status: number, code: string, message: string) {
    super(message)
    this.status = status
    this.code = code
  }
}

async function request<T>(url: string, init: RequestInit = {}): Promise<T> {
  const method = (init.method ?? 'GET').toUpperCase()
  const headers = new Headers(init.headers)
  headers.set('Accept', 'application/json')
  if (method !== 'GET' && method !== 'HEAD') {
    headers.set('X-Music-Request', '1')
    if (init.body && !headers.has('Content-Type')) {
      headers.set('Content-Type', 'application/json')
    }
  }
  const resp = await fetch(url, { ...init, method, credentials: 'same-origin', headers })
  const text = await resp.text()
  let parsed: unknown = null
  if (text) {
    try { parsed = JSON.parse(text) } catch { parsed = { message: text } }
  }
  if (!resp.ok) {
    const obj = (parsed && typeof parsed === 'object' ? parsed : {}) as Record<string, unknown>
    throw new ApiError(
      resp.status,
      typeof obj.error === 'string' ? obj.error : (typeof obj.code === 'string' ? obj.code : `HTTP_${resp.status}`),
      typeof obj.message === 'string' ? obj.message : `请求失败 (${resp.status})`,
    )
  }
  return parsed as T
}

export const musicApi = {
  // Public descriptors & search
  listProviders: async () => (await request<{ items: ProviderDescriptor[] }>(`${API_BASE}/providers`)).items ?? [],
  searchCatalog: (provider: string, q: string, scope: 'TRACK' | 'PLAYLIST' | 'ALBUM', limit = 12) =>
    request<Record<string, { items?: Array<Record<string, unknown>> }>>(
      `${FRONT_BASE}/search/${encodeURIComponent(provider)}?q=${encodeURIComponent(q)}&scope=${scope}&limit=${limit}`,
    ),

  // Console: providers
  getPolicy: (p: string) => request<ProviderPolicy>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/policy`),
  updatePolicy: (p: string, body: Record<string, unknown>) =>
    request<ProviderPolicy>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/policy`, {
      method: 'PUT', body: JSON.stringify(body),
    }),
  getQuota: (p: string) => request<ProviderQuota>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/quota`),
  updateQuota: (p: string, effectiveMaxBindings: number, expectedPoolVersion: number) =>
    request<ProviderQuota>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/quota`, {
      method: 'PUT', body: JSON.stringify({ effectiveMaxBindings, expectedPoolVersion }),
    }),
  listServers: async (p: string) =>
    (await request<{ items: NasServer[] }>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/servers/list`)).items ?? [],
  createServer: (p: string, body: Record<string, unknown>) =>
    request<NasServer>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/servers/create`, {
      method: 'POST', body: JSON.stringify(body),
    }),
  updateServer: (p: string, serverId: string, body: Record<string, unknown>) =>
    request<NasServer>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/servers/${encodeURIComponent(serverId)}`, {
      method: 'PUT', body: JSON.stringify(body),
    }),
  retireServer: (p: string, serverId: string) =>
    request<{ retired: boolean }>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/servers/${encodeURIComponent(serverId)}`, {
      method: 'DELETE',
    }),
  listShowcase: async (p: string) =>
    (await request<{ items: ShowcaseItem[] }>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/showcase`)).items ?? [],
  saveShowcase: (p: string, body: Record<string, unknown>) =>
    request<ShowcaseItem>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/showcase`, {
      method: 'PUT', body: JSON.stringify(body),
    }),
  disableShowcase: (p: string, serverId: string) =>
    request<{ disabled: boolean }>(
      `${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/showcase?serverId=${encodeURIComponent(serverId)}`,
      { method: 'DELETE' },
    ),
  listAccounts: (p: string) =>
    request<{ bindings: AccountBindingAudit[]; reservations: ReservationAudit[]; poolVersion: number }>(
      `${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/accounts`,
    ),
  forceRevokeBinding: (p: string, bindingId: string, deny: boolean, reason = '') =>
    request<{ revoked: boolean }>(
      `${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/accounts/${encodeURIComponent(bindingId)}?deny=${deny ? '1' : '0'}${reason ? `&reason=${encodeURIComponent(reason)}` : ''}`,
      { method: 'DELETE' },
    ),
  adminCancelReservation: (p: string, ownerKey: string, opId: string, deny = false) =>
    request<{ canceled: boolean }>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/accounts/cancel-reservation`, {
      method: 'POST', body: JSON.stringify({ ownerKey, opId, deny }),
    }),
  listDenylist: async (p: string) =>
    (await request<{ items: DenylistEntry[] }>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/denylist/list`)).items ?? [],
  removeDenylist: (p: string, ownerKey: string) =>
    request<{ removed: boolean }>(`${CONSOLE_BASE}/providers/${encodeURIComponent(p)}/denylist/remove`, {
      method: 'POST', body: JSON.stringify({ ownerKey }),
    }),

  // Console: featured playlists & guest-only preflight jobs
  listFeatured: async () =>
    (await request<{ items: FeaturedPlaylistItem[] }>(`${CONSOLE_BASE}/featured-playlists`)).items ?? [],
  createFeatured: (body: Record<string, unknown>) =>
    request<FeaturedPlaylistItem>(`${CONSOLE_BASE}/featured-playlists`, {
      method: 'POST', body: JSON.stringify(body),
    }),
  updateFeatured: (id: string, body: Record<string, unknown>) =>
    request<FeaturedPlaylistItem>(`${CONSOLE_BASE}/featured-playlists/${encodeURIComponent(id)}`, {
      method: 'PUT', body: JSON.stringify(body),
    }),
  deleteFeatured: (id: string) =>
    request<{ deleted: boolean }>(`${CONSOLE_BASE}/featured-playlists/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    }),
  reorderFeatured: (ids: string[]) =>
    request<{ reordered: number }>(`${CONSOLE_BASE}/featured-playlists/-/reorder`, {
      method: 'POST', body: JSON.stringify({ ids }),
    }),
  startPreflight: (featuredId: string) =>
    request<PreflightJobStatus>(`${CONSOLE_BASE}/featured-playlists/${encodeURIComponent(featuredId)}/preflight`, {
      method: 'POST',
    }),
  getPreflight: (jobId: string) =>
    request<PreflightJobStatus>(`${CONSOLE_BASE}/preflight-jobs/${encodeURIComponent(jobId)}`),
  cancelPreflight: (jobId: string) =>
    request<PreflightJobStatus>(`${CONSOLE_BASE}/preflight-jobs/${encodeURIComponent(jobId)}`, {
      method: 'DELETE',
    }),

  // UC: personal binding lifecycle
  ucBindingStatus: (p: string) =>
    request<UcBindingStatus>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/status`),
  ucRiskAck: (p: string) =>
    request<{ riskToken: string; expiresAt: string }>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/risk-ack`, {
      method: 'POST',
    }),
  ucStartBinding: (p: string, body: { flowId: string; serverId?: string | null; input?: Record<string, string> }) =>
    request<UcBindingStartResult>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/start`, {
      method: 'POST', body: JSON.stringify(body),
    }),
  ucPollBinding: (p: string, opId: string) =>
    request<UcBindingPollResult>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/poll?opId=${encodeURIComponent(opId)}`),
  ucConfirmBinding: (p: string, body: { opId: string; riskToken?: string; input?: Record<string, string> }) =>
    request<Record<string, unknown>>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/confirm`, {
      method: 'POST', body: JSON.stringify(body),
    }),
  ucCancelBinding: (p: string, opId: string) =>
    request<{ canceled: boolean }>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/cancel`, {
      method: 'POST', body: JSON.stringify({ opId }),
    }),
  ucUnbind: (p: string, expectedBindingId: string, retainDevice = true) =>
    request<{ unbound: boolean }>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/unbind`, {
      method: 'POST', body: JSON.stringify({ expectedBindingId, retainDevice }),
    }),
  ucResetDevice: (p: string) =>
    request<Record<string, unknown>>(`${UC_BASE}/providers/${encodeURIComponent(p)}/binding/reset-device`, {
      method: 'POST',
    }),
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`
}

export function splitCommaList(raw: string): string[] {
  return raw.split(/[,，\n]/).map(s => s.trim()).filter(Boolean)
}
