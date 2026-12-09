/**
 * Theme-independent floating music mini-player & v0.1.x theme bridge (MIT, zero external dependencies).
 *
 * Exposes:
 * - `window.MusicPlayer` (v1 canonical API used by article cards & new themes)
 * - `window.NcmThemePlayer` (`version: 1`, 12-method bridge compatible with `theme-sky-blog-1`
 *   lyrics capsule, sidebar player, Swup persistence, `<ncm-mini-player>`, and `[data-ncm-floating-owner="theme"]`)
 *
 * Cross-cutting features:
 * - Shared cross-tab exclusive audio lock (`halo-music-audio-owner-v1`)
 * - Seamless same-tab playback handoff with `/music` (Folia) via `halo_music_shared_playback_v1` (up to 300 tracks)
 * - Identity-aware default entry playlist (bound personal playlist first, guest featured fallback)
 * - Batched playlist pagination for large playlists via `/music/v1/catalog/{ref}?offset=&limit=`
 * - Cross-tab immediate audio & session revocation on logout/rebind (`halo-music-auth-change-v1`)
 */

import { detectSiteScheme } from './appearance.js'

export interface MiniTrack {
  /** Canonical unpadded Base64URL ResourceRef (TRACK). */
  ref: string
  provider?: string
  itemId?: string
  serverId?: string | null
  title: string
  artist?: string
  coverUrl?: string
  durationMs?: number
  pagePath?: string
  /** True when queued from a private personal playlist or bound account scope. */
  personal?: boolean
}

export type MiniPlayerPhase = 'idle' | 'loading' | 'playing' | 'paused' | 'error'
export type LoopMode = 'off' | 'all' | 'one'

export interface MiniPlayerState {
  queue: readonly MiniTrack[]
  index: number
  current: MiniTrack | null
  phase: MiniPlayerPhase
  positionSec: number
  durationSec: number
  volume: number
  loopMode: LoopMode
  trial: boolean
  trialOriginStartMs: number | null
  message: string
  expanded: boolean
  playingElsewhere: boolean
  needsUserGesture: boolean
}

export interface MusicPlayerApi {
  playTrack(ref: string, meta?: Partial<Omit<MiniTrack, 'ref'>>): Promise<void>
  playQueue(items: MiniTrack[], startIndex?: number): Promise<void>
  playPlaylist(playlistRef: string, startIndex?: number): Promise<void>
  toggle(): Promise<void>
  pause(): void
  next(): Promise<void>
  prev(): Promise<void>
  seek(seconds: number): void
  setVolume(volume: number): void
  setLoopMode(mode: LoopMode): void
  setExpanded(expanded: boolean): void
  clear(): void
  getState(): MiniPlayerState
  subscribe(listener: (state: MiniPlayerState) => void): () => void
}

export interface NcmThemeTrack {
  id: string
  title: string
  artist: string
  cover: string
}

export interface NcmThemeSnapshot {
  showFloating: boolean
  track: NcmThemeTrack
  index: number
  size: number
  position: number
  duration: number
  phase: MiniPlayerPhase
  trial: boolean
  note: string
  canToggle: boolean
  canStep: boolean
  canSeek: boolean
  playingElsewhere: boolean
  needsUserGesture: boolean
  bindingRequired: boolean
  queueRevision: number
  volume: number | null
  canSetVolume: boolean
  loopMode: LoopMode | null
  canSetLoopMode: boolean
  liked: boolean | null
  canLike: boolean
  canPlayAt: boolean
}

export interface NcmThemePlayerApi {
  readonly version: 1
  getSnapshot(): NcmThemeSnapshot
  subscribe(listener: (snapshot: NcmThemeSnapshot) => void): () => void
  play(): Promise<'playing' | 'cancelled' | 'gesture-required' | 'error'>
  toggle(): Promise<void>
  step(direction: -1 | 1): Promise<void>
  seek(seconds: number): void
  prepare(): Promise<void>
  getQueue(): readonly NcmThemeTrack[]
  playAt(index: number): boolean
  setVolume(value: number): boolean
  setLoopMode(mode: LoopMode): boolean
  setLiked(liked: boolean): Promise<void>
}

declare global {
  interface Window {
    MusicPlayer?: MusicPlayerApi
    NcmThemePlayer?: NcmThemePlayerApi
    ncmReturnToBlog?: () => void
  }
}

const LOCK_CHANNEL = 'halo-music-audio-owner-v1'
const LOCK_STORAGE = 'halo_music_audio_owner_v1'
const AUTH_CHANNEL = 'halo-music-auth-change-v1'
const AUTH_STORAGE = 'halo_music_auth_change_v1'
const SHARED_SESSION_KEY = 'halo_music_shared_playback_v1'
const LEGACY_SESSION_KEY = 'halo_music_mini_state_v1'
const POS_PREF_KEY = 'halo_music_mini_pos_v1'
const LAST_PLAYLIST_KEY = 'halo_music_last_playlist_v1'
const LAST_OWNER_KEY = 'halo_music_last_owner_v1'
const API_BASE = '/music/v1'
const UC_BASE = '/apis/uc.api.music.5ee.net/v1alpha1'
const PAGE_SIZE = 100
const MAX_PERSISTED_TRACKS = 300
const WRITE_HEADERS = { 'Content-Type': 'application/json', 'X-Music-Request': '1', Accept: 'application/json' }

interface PlayDto {
  status: string
  url?: string
  trial?: { originStartMs: number | null; originEndMs: number | null; durationMs: number | null } | null
  message?: string | null
}

interface ProviderDto {
  id: string
  enabled: boolean
  playbackSurface?: string
  capabilities?: string[]
  effective?: {
    canPublicRead?: boolean
    canBind?: boolean
    bound?: boolean
    canWrite?: boolean
    ownerKey?: string
    bindingId?: string | null
    authzEpoch?: number
    serverId?: string | null
  }
}

interface CatalogTrackDto {
  ref?: { provider?: string; serverId?: string | null; kind?: string; itemId?: string } | string
  encodedRef?: string
  id?: string
  title?: string
  artists?: Array<{ name?: string }>
  album?: { coverUrl?: string | null }
  coverUrl?: string | null
  durationMs?: number
  pagePath?: string
}

interface CatalogPlaylistDto {
  summary?: { title?: string; coverUrl?: string | null; trackCount?: number }
  title?: string
  coverUrl?: string | null
  provider?: string
  total?: number
  offset?: number
  limit?: number
  hasMore?: boolean
  tracks?: CatalogTrackDto[]
}

export interface SharedPlaybackSession {
  version: 1
  source: 'mini-player' | 'folia'
  scopeTag: string
  playlistRef: string | null
  playlistPersonal: boolean
  playlistTotal: number
  playlistNextOffset: number
  queue: MiniTrack[]
  index: number
  positionSec: number
  volume: number
  loopMode: LoopMode
  playing: boolean
  savedAt: number
}

function safeHref(url?: string | null): string {
  if (!url || typeof url !== 'string') return ''
  if (url.startsWith('/music/') || url.startsWith('/plugins/') || /^https?:\/\//i.test(url)) return url
  return ''
}

function clamp(v: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, v))
}

function formatTime(sec: number): string {
  if (!Number.isFinite(sec) || sec < 0) return '0:00'
  const total = Math.floor(sec)
  const m = Math.floor(total / 60)
  const s = total % 60
  return `${m}:${s < 10 ? '0' : ''}${s}`
}

function bytesToBase64Url(bytes: Uint8Array): string {
  let bin = ''
  for (let i = 0; i < bytes.length; i += 1) bin += String.fromCharCode(bytes[i])
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

function encodeBinaryRef(kindCode: number, provider: string, itemId: string, serverId?: string | null): string {
  const enc = new TextEncoder()
  const p = enc.encode(provider)
  const s = serverId ? enc.encode(serverId) : new Uint8Array(0)
  const id = enc.encode(itemId)
  if (p.length === 0 || p.length > 0xff || s.length > 0xff || id.length === 0 || id.length > 0xffff) return ''
  const total = 6 + p.length + s.length + id.length
  if (total > 512) return ''
  const out = new Uint8Array(total)
  let pos = 0
  out[pos++] = 0x01
  out[pos++] = kindCode
  out[pos++] = p.length
  out.set(p, pos); pos += p.length
  out[pos++] = s.length
  if (s.length > 0) { out.set(s, pos); pos += s.length }
  out[pos++] = (id.length >>> 8) & 0xff
  out[pos++] = id.length & 0xff
  out.set(id, pos)
  return bytesToBase64Url(out)
}

function encodeTrackRef(provider: string, itemId: string, serverId?: string | null): string {
  return encodeBinaryRef(1, provider, itemId, serverId)
}

function encodePlaylistRef(provider: string, itemId: string, serverId?: string | null): string {
  return encodeBinaryRef(4, provider, itemId, serverId)
}

function decodeTrackRef(encoded: string): { provider: string; serverId: string | null; itemId: string } | null {
  try {
    if (!encoded || encoded.length > 683 || encoded.length % 4 === 1) return null
    const b64 = encoded.replace(/-/g, '+').replace(/_/g, '/')
    const pad = b64.length % 4 === 0 ? '' : '='.repeat(4 - (b64.length % 4))
    const bin = atob(b64 + pad)
    const raw = Uint8Array.from(bin, c => c.charCodeAt(0))
    if (raw.length < 8 || raw[0] !== 0x01 || raw[1] !== 1) return null
    const dec = new TextDecoder('utf-8', { fatal: true })
    let pos = 2
    const pLen = raw[pos++]
    if (pLen === 0 || pos + pLen + 1 > raw.length) return null
    const provider = dec.decode(raw.subarray(pos, pos + pLen)); pos += pLen
    const sLen = raw[pos++]
    if (pos + sLen + 2 > raw.length) return null
    const serverId = sLen === 0 ? null : dec.decode(raw.subarray(pos, pos + sLen)); pos += sLen
    const iLen = (raw[pos++] << 8) | raw[pos++]
    if (iLen === 0 || pos + iLen !== raw.length) return null
    const itemId = dec.decode(raw.subarray(pos, pos + iLen))
    return { provider, serverId, itemId }
  } catch {
    return null
  }
}

function filterActiveAudioProviders(items: ProviderDto[]): ProviderDto[] {
  return items
    .filter(p => p.enabled !== false && (!p.playbackSurface || p.playbackSurface === 'audio'))
    .slice()
    .sort((a, b) => (a.id < b.id ? -1 : (a.id > b.id ? 1 : 0)))
}

function resolveScopeOwner(items: ProviderDto[], explicitOwnerKey?: string): { owner: string; hasExplicitOwner: boolean } {
  const trimmedTop = explicitOwnerKey?.trim()
  if (trimmedTop) {
    return { owner: trimmedTop, hasExplicitOwner: true }
  }
  const active = filterActiveAudioProviders(items)
  let hasExplicitOwner = false
  let owner = 'guest'
  for (const p of active) {
    const candidate = p.effective?.ownerKey?.trim()
    if (candidate) {
      hasExplicitOwner = true
      if (candidate !== 'guest' && owner === 'guest') {
        owner = candidate
      }
    }
  }
  return { owner, hasExplicitOwner }
}

function computeScopeTag(items: ProviderDto[], explicitOwnerKey?: string): string {
  const sorted = filterActiveAudioProviders(items)
  const { owner } = resolveScopeOwner(sorted, explicitOwnerKey)
  const parts: string[] = []
  for (const p of sorted) {
    const eff = p.effective
    parts.push(`${p.id}=${eff?.bindingId ?? '-'}:${eff?.authzEpoch ?? 0}:${eff?.serverId ?? '-'}`)
  }
  return `${encodeURIComponent(owner)}__${encodeURIComponent(parts.join('|') || 'none')}`
}

function windowQueueAround(items: MiniTrack[], activeIndex: number, maxLen: number): { queue: MiniTrack[]; index: number } {
  if (items.length <= maxLen) return { queue: items.slice(), index: activeIndex }
  const half = Math.floor(maxLen / 2)
  const safeIdx = clamp(activeIndex, 0, items.length - 1)
  const start = clamp(safeIdx - half, 0, items.length - maxLen)
  return {
    queue: items.slice(start, start + maxLen),
    index: safeIdx - start,
  }
}

function mapCatalogTrack(t: CatalogTrackDto, fallbackProvider?: string, fallbackCover?: string | null, personal = false): MiniTrack | null {
  let provider = fallbackProvider
  let serverId: string | null = null
  let itemId = t.id
  let ref = typeof t.encodedRef === 'string' ? t.encodedRef : (typeof t.ref === 'string' ? t.ref : '')

  if (t.ref && typeof t.ref === 'object') {
    provider = t.ref.provider || provider
    serverId = t.ref.serverId ?? null
    itemId = t.ref.itemId || itemId
  }
  if (!ref && provider && itemId) {
    ref = encodeTrackRef(provider, itemId, serverId)
  }
  if (!ref) return null
  if (!provider || !itemId) {
    const parsed = decodeTrackRef(ref)
    if (parsed) {
      provider = provider || parsed.provider
      serverId = serverId ?? parsed.serverId
      itemId = itemId || parsed.itemId
    }
  }
  const artist = Array.isArray(t.artists)
    ? t.artists.map(a => a?.name || '').filter(Boolean).join(' / ')
    : ''
  const coverUrl = t.coverUrl ?? t.album?.coverUrl ?? fallbackCover ?? undefined
  return {
    ref,
    provider,
    itemId,
    serverId,
    title: t.title || '未命名曲目',
    artist,
    coverUrl: coverUrl || undefined,
    durationMs: typeof t.durationMs === 'number' ? t.durationMs : undefined,
    pagePath: t.pagePath || (provider && itemId && !serverId ? `/music/${provider}/track/${encodeURIComponent(itemId)}` : `/music/r/${encodeURIComponent(ref)}`),
    personal,
  }
}

function initMiniPlayer(): MusicPlayerApi {
  if (window.MusicPlayer && window.NcmThemePlayer) return window.MusicPlayer

  const scriptEl = document.currentScript as HTMLScriptElement | null
    ?? document.querySelector<HTMLScriptElement>('script[src*="mini-player/index.js"]')
  const widePosition = scriptEl?.dataset.position || scriptEl?.dataset.ncmPositionWide || 'bottom-right'
  const compactPosition =
    scriptEl?.dataset.positionCompact || scriptEl?.dataset.ncmPositionCompact || widePosition
  const isCompactViewport = () =>
    typeof window.matchMedia === 'function' && window.matchMedia('(max-width: 767px)').matches
  const defaultPosition = isCompactViewport() ? compactPosition : widePosition
  const showVinyl = scriptEl?.dataset.showVinyl !== 'false'
  const autoPlay = scriptEl?.dataset.autoPlay === 'true'
  const resumeEnabled = scriptEl?.dataset.resume !== 'false'

  let userPosition = defaultPosition
  try {
    const savedPos = window.localStorage.getItem(POS_PREF_KEY)
    if (savedPos === 'bottom-right' || savedPos === 'bottom-left') {
      userPosition = savedPos
    }
  } catch {
    // ignore
  }

  const tabId = `mini-player:${typeof crypto !== 'undefined' && crypto.randomUUID
    ? crypto.randomUUID()
    : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`}`

  let lockSeq = 0
  let ownsAudio = false
  let lastClaimAt = 0
  let playingElsewhere = false
  let needsUserGesture = false
  let bindingRequired = false

  const lockChannel = typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel(LOCK_CHANNEL) : null
  const authChannel = typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel(AUTH_CHANNEL) : null

  const audio = new Audio()
  audio.preload = 'metadata'
  audio.crossOrigin = 'anonymous'

  let queue: MiniTrack[] = []
  let queueRevision = 0
  let index = -1
  let phase: MiniPlayerPhase = 'idle'
  let trial = false
  let trialOriginStartMs: number | null = null
  let message = ''
  let expanded = false
  let volume = 0.85
  let loopMode: LoopMode = 'all'
  let resolveSeq = 0
  let authSessionGen = 0
  let lastSaveAt = 0
  let activePlaylistRef: string | null = null
  let activePlaylistPersonal = false
  let activePlaylistTotal = 0
  let activePlaylistNextOffset = 0
  let loadingNextPage = false

  let providersCache: ProviderDto[] = []
  let currentScopeTag = 'guest__none'
  let providersLoaded = false
  const likedCache = new Map<string, Set<string>>()
  const likedInFlight = new Map<string, Promise<Set<string> | null>>()
  let currentLiked: boolean | null = null
  let activePlayPromise: Promise<'playing' | 'cancelled' | 'gesture-required' | 'error'> | null = null
  let preparePromise: Promise<void> | null = null
  let sessionRestoredOrSeeded = false

  const listeners = new Set<(state: MiniPlayerState) => void>()
  const themeListeners = new Set<(snap: NcmThemeSnapshot) => void>()

  const getCurrentTrack = (): MiniTrack | null => (index >= 0 && index < queue.length ? queue[index] : null)

  const getProvider = (pid?: string): ProviderDto | undefined => (
    pid ? providersCache.find(p => p.id === pid && p.enabled) : undefined
  )

  const canWriteTrack = (track: MiniTrack | null): boolean => {
    if (!track?.provider || !track.itemId) return false
    const p = getProvider(track.provider)
    return Boolean(p?.effective?.bound && p?.effective?.canWrite && p.capabilities?.includes('LIBRARY_WRITE'))
  }

  const getState = (): MiniPlayerState => ({
    queue: queue.slice(),
    index,
    current: getCurrentTrack(),
    phase,
    positionSec: Number.isFinite(audio.currentTime) ? audio.currentTime : 0,
    durationSec: Number.isFinite(audio.duration) && audio.duration > 0
      ? audio.duration
      : ((index >= 0 && queue[index]?.durationMs ? queue[index].durationMs! / 1000 : 0)),
    volume,
    loopMode,
    trial,
    trialOriginStartMs,
    message,
    expanded,
    playingElsewhere,
    needsUserGesture,
  })

  const getNcmSnapshot = (): NcmThemeSnapshot => {
    const cur = getCurrentTrack()
    const dur = Number.isFinite(audio.duration) && audio.duration > 0
      ? audio.duration
      : (cur?.durationMs ? cur.durationMs / 1000 : 0)
    const pos = Number.isFinite(audio.currentTime) ? audio.currentTime : 0
    const writable = canWriteTrack(cur)
    return {
      showFloating: showVinyl,
      track: cur
        ? { id: cur.ref, title: cur.title, artist: cur.artist || '', cover: safeHref(cur.coverUrl) }
        : { id: '', title: '', artist: '', cover: '' },
      index,
      size: queue.length,
      position: pos,
      duration: dur,
      phase,
      trial,
      note: message,
      canToggle: !playingElsewhere,
      canStep: !playingElsewhere && queue.length > 1,
      canSeek: !playingElsewhere && cur !== null && dur > 0,
      playingElsewhere,
      needsUserGesture,
      bindingRequired,
      queueRevision,
      volume,
      canSetVolume: !playingElsewhere,
      loopMode,
      canSetLoopMode: !playingElsewhere,
      liked: writable ? currentLiked : null,
      canLike: !playingElsewhere && writable,
      canPlayAt: !playingElsewhere && queue.length > 0 && phase !== 'loading',
    }
  }

  const saveSession = (force = false) => {
    if (!resumeEnabled) return
    const now = Date.now()
    if (!force && now - lastSaveAt < 1800) return
    lastSaveAt = now
    try {
      const windowed = windowQueueAround(queue, index, MAX_PERSISTED_TRACKS)
      const data: SharedPlaybackSession = {
        version: 1,
        source: 'mini-player',
        scopeTag: currentScopeTag,
        playlistRef: activePlaylistRef,
        playlistPersonal: activePlaylistPersonal,
        playlistTotal: activePlaylistTotal,
        playlistNextOffset: activePlaylistNextOffset,
        queue: windowed.queue,
        index: windowed.index,
        positionSec: Number.isFinite(audio.currentTime) ? audio.currentTime : 0,
        volume,
        loopMode,
        playing: phase === 'playing',
        savedAt: now,
      }
      sessionStorage.setItem(SHARED_SESSION_KEY, JSON.stringify(data))
      sessionStorage.removeItem(LEGACY_SESSION_KEY)
    } catch {
      // ignore storage quota failure
    }
  }

  let renderUi = () => {}

  const emit = () => {
    const snap = getState()
    const ncmSnap = getNcmSnapshot()
    renderUi()
    listeners.forEach(fn => {
      try { fn(snap) } catch { /* isolate subscriber */ }
    })
    themeListeners.forEach(fn => {
      try { fn(ncmSnap) } catch { /* isolate subscriber */ }
    })
  }

  const bumpQueue = (nextQueue: MiniTrack[]) => {
    queue = nextQueue
    queueRevision += 1
  }

  const syncLikedStateForCurrent = async () => {
    const cur = getCurrentTrack()
    if (!cur?.provider || !cur.itemId || !canWriteTrack(cur)) {
      if (currentLiked !== null) {
        currentLiked = null
        emit()
      }
      return
    }
    const pid = cur.provider
    let set: Set<string> | null = likedCache.get(pid) ?? null
    if (!set) {
      let req = likedInFlight.get(pid)
      if (!req) {
        req = fetch(`${UC_BASE}/providers/${encodeURIComponent(pid)}/me/likes`, {
          credentials: 'same-origin',
          cache: 'no-store',
          headers: { Accept: 'application/json' },
        })
          .then(async r => {
            if (!r.ok) return null
            const data = (await r.json()) as { ids?: Array<string | number> }
            const s = new Set((data.ids ?? []).map(x => String(x)))
            likedCache.set(pid, s)
            return s
          })
          .catch(() => null)
          .finally(() => { likedInFlight.delete(pid) })
        likedInFlight.set(pid, req)
      }
      set = await req
    }
    if (getCurrentTrack()?.ref !== cur.ref) return
    currentLiked = set ? set.has(String(cur.itemId)) : null
    emit()
  }

  const claimAudio = () => {
    lockSeq += 1
    const now = Date.now()
    lastClaimAt = now
    ownsAudio = true
    playingElsewhere = false
    const payload = { kind: 'claim', tabId, source: 'mini-player', claimedAt: now, seq: lockSeq }
    try { lockChannel?.postMessage(payload) } catch { /* ignore */ }
    try { localStorage.setItem(LOCK_STORAGE, JSON.stringify(payload)) } catch { /* ignore */ }
  }

  const releaseAudio = () => {
    if (!ownsAudio) return
    ownsAudio = false
    const payload = { kind: 'release', tabId, source: 'mini-player', releasedAt: Date.now() }
    try { lockChannel?.postMessage(payload) } catch { /* ignore */ }
    try {
      const existing = localStorage.getItem(LOCK_STORAGE)
      if (existing && JSON.parse(existing)?.tabId === tabId) {
        localStorage.removeItem(LOCK_STORAGE)
      }
    } catch {
      // ignore
    }
  }

  const isAnotherTabActive = (): boolean => {
    try {
      const raw = localStorage.getItem(LOCK_STORAGE)
      if (!raw) return false
      const parsed = JSON.parse(raw) as { kind?: string; tabId?: string; claimedAt?: number }
      if (parsed.kind !== 'claim' || !parsed.tabId || parsed.tabId === tabId) return false
      // Only honor recent claim when active lock message was received
      return playingElsewhere
    } catch {
      return false
    }
  }

  const handleLockMessage = (raw: unknown) => {
    if (!raw || typeof raw !== 'object') return
    const msg = raw as { kind?: string; tabId?: string; claimedAt?: number }
    if (!msg.tabId || msg.tabId === tabId) return
    if (msg.kind === 'claim') {
      const at = typeof msg.claimedAt === 'number' ? msg.claimedAt : 0
      if (!ownsAudio || at >= lastClaimAt) {
        ownsAudio = false
        playingElsewhere = true
        if (!audio.paused) audio.pause()
        if (phase === 'playing' || phase === 'loading') {
          resolveSeq += 1
          phase = 'paused'
        }
        message = '正在其他页面播放'
        emit()
      }
    } else if (msg.kind === 'release' && playingElsewhere) {
      playingElsewhere = false
      if (message === '正在其他页面播放') message = ''
      emit()
    }
  }

  lockChannel?.addEventListener('message', ev => handleLockMessage(ev.data))

  const revokeAudioAndPrivateSession = (reason: string, onlyProviderId?: string) => {
    const cur = getCurrentTrack()
    const affectedCurrent = !onlyProviderId || !cur || cur.provider === onlyProviderId || cur.personal
    authSessionGen += 1
    likedCache.clear()
    currentLiked = null
    if (affectedCurrent) {
      resolveSeq += 1
      audio.pause()
      audio.removeAttribute('src')
      try { audio.load() } catch { /* ignore */ }
      releaseAudio()
      if (onlyProviderId) {
        const filtered = queue.filter(t => t.provider !== onlyProviderId && !t.personal)
        bumpQueue(filtered)
        index = filtered.length > 0 ? 0 : -1
      } else {
        bumpQueue([])
        index = -1
      }
      activePlaylistRef = null
      activePlaylistPersonal = false
      activePlaylistTotal = 0
      activePlaylistNextOffset = 0
      phase = 'idle'
      trial = false
      trialOriginStartMs = null
      needsUserGesture = false
      message = reason
      try {
        sessionStorage.removeItem(SHARED_SESSION_KEY)
        sessionStorage.removeItem(LEGACY_SESSION_KEY)
      } catch {
        // ignore
      }
      emit()
    }
  }

  const refreshProvidersAndScope = async (checkRevocation: boolean): Promise<void> => {
    try {
      const resp = await fetch(`${API_BASE}/providers`, {
        credentials: 'same-origin',
        cache: 'no-store',
        headers: { Accept: 'application/json' },
      })
      if (!resp.ok) return
      const data = (await resp.json()) as { items?: ProviderDto[]; ownerKey?: string }
      const items = Array.isArray(data.items) ? data.items : []
      const topOwner = typeof data.ownerKey === 'string' && data.ownerKey.trim()
        ? data.ownerKey.trim()
        : undefined
      const prevScope = currentScopeTag
      const prevLoaded = providersLoaded
      providersCache = items
      currentScopeTag = computeScopeTag(items, topOwner)
      providersLoaded = true

      // Proactive cross-tab Halo logout / account-switch detection so background /music tabs halt immediately
      try {
        const { owner, hasExplicitOwner } = resolveScopeOwner(items, topOwner)
        if (hasExplicitOwner) {
          const prevOwner = localStorage.getItem(LAST_OWNER_KEY)
          if (prevOwner !== null && prevOwner !== owner) {
            const payload = {
              kind: 'auth-change',
              action: owner === 'guest' ? 'logout' : 'rebind',
              tabId,
              ts: Date.now(),
            }
            try { authChannel?.postMessage(payload) } catch { /* ignore */ }
            try { localStorage.setItem(AUTH_STORAGE, JSON.stringify(payload)) } catch { /* ignore */ }
          }
          localStorage.setItem(LAST_OWNER_KEY, owner)
        }
      } catch {
        // ignore storage errors in restricted contexts
      }

      if (checkRevocation && prevLoaded && prevScope !== currentScopeTag) {
        revokeAudioAndPrivateSession('账号状态已变更，已停止旧音源播放')
      }
    } catch {
      // keep previous cache on transient error
    }
  }

  const handleAuthChangeMessage = (raw: unknown) => {
    if (!raw || typeof raw !== 'object') return
    const msg = raw as { kind?: string; providerId?: string; action?: string; tabId?: string }
    if (msg.kind !== 'auth-change') return
    if (msg.tabId && msg.tabId === tabId) return
    if (msg.action === 'unbound' || msg.action === 'logout' || msg.action === 'rebind') {
      revokeAudioAndPrivateSession('账号已退出或解绑，已清理旧音源', msg.providerId)
    }
    void refreshProvidersAndScope(true)
  }

  authChannel?.addEventListener('message', ev => handleAuthChangeMessage(ev.data))
  window.addEventListener('storage', ev => {
    if (ev.key === LOCK_STORAGE) {
      if (ev.newValue) {
        try { handleLockMessage(JSON.parse(ev.newValue)) } catch { /* ignore */ }
      } else if (playingElsewhere) {
        playingElsewhere = false
        if (message === '正在其他页面播放') message = ''
        emit()
      }
    } else if (ev.key === AUTH_STORAGE && ev.newValue) {
      try { handleAuthChangeMessage(JSON.parse(ev.newValue)) } catch { /* ignore */ }
    }
  })
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      saveSession(true)
    } else {
      void refreshProvidersAndScope(true)
    }
  })

  // Batched playlist pagination for large playlists (#10)
  const maybeLoadNextPlaylistPage = async (): Promise<void> => {
    if (loadingNextPage || !activePlaylistRef) return
    if (activePlaylistTotal > 0 && activePlaylistNextOffset >= activePlaylistTotal) return
    if (index < queue.length - 10) return
    loadingNextPage = true
    const myGen = authSessionGen
    const targetPlaylist = activePlaylistRef
    const offset = activePlaylistNextOffset
    try {
      const resp = await fetch(
        `${API_BASE}/catalog/${encodeURIComponent(targetPlaylist)}?offset=${offset}&limit=${PAGE_SIZE}`,
        { credentials: 'same-origin', headers: { Accept: 'application/json' } },
      )
      if (!resp.ok || myGen !== authSessionGen || activePlaylistRef !== targetPlaylist) return
      const scopeHdr = (resp.headers.get('X-Music-Access-Scope') || '').trim().toLowerCase()
      const effectivePersonal = activePlaylistPersonal || scopeHdr !== 'public'
      const dto = (await resp.json()) as CatalogPlaylistDto
      if (myGen !== authSessionGen || activePlaylistRef !== targetPlaylist) return
      const cover = dto.summary?.coverUrl ?? dto.coverUrl ?? null
      const rows = (dto.tracks ?? [])
        .map(t => mapCatalogTrack(t, dto.provider, cover, effectivePersonal))
        .filter((x): x is MiniTrack => x !== null)
      if (rows.length === 0) {
        activePlaylistTotal = activePlaylistNextOffset
        return
      }
      if (effectivePersonal && !activePlaylistPersonal) {
        activePlaylistPersonal = true
      }
      const seen = new Set(queue.map(t => t.ref))
      const appended = rows.filter(r => !seen.has(r.ref))
      activePlaylistNextOffset = offset + rows.length
      if (typeof dto.total === 'number' && dto.total > 0) {
        activePlaylistTotal = dto.total
      } else if (dto.hasMore === false) {
        activePlaylistTotal = activePlaylistNextOffset
      }
      if (appended.length > 0) {
        bumpQueue(queue.concat(appended))
        saveSession(true)
        emit()
      }
    } catch {
      // non-fatal pagination error
    } finally {
      loadingNextPage = false
    }
  }

  async function fetchPlaylistPage(playlistRef: string, personalHint = false): Promise<{
    tracks: MiniTrack[]
    total: number
    nextOffset: number
    personal: boolean
  }> {
    const resp = await fetch(
      `${API_BASE}/catalog/${encodeURIComponent(playlistRef)}?offset=0&limit=${PAGE_SIZE}`,
      { credentials: 'same-origin', headers: { Accept: 'application/json' } },
    )
    if (resp.ok) {
      const scopeHdr = (resp.headers.get('X-Music-Access-Scope') || '').trim().toLowerCase()
      const effectivePersonal = personalHint || scopeHdr !== 'public'
      const dto = (await resp.json()) as CatalogPlaylistDto
      const cover = dto.summary?.coverUrl ?? dto.coverUrl ?? null
      const tracks = (dto.tracks ?? [])
        .map(t => mapCatalogTrack(t, dto.provider, cover, effectivePersonal))
        .filter((x): x is MiniTrack => x !== null)
      const total = typeof dto.total === 'number' && dto.total > 0
        ? dto.total
        : (dto.hasMore ? tracks.length + 1 : tracks.length)
      return { tracks, total, nextOffset: tracks.length, personal: effectivePersonal }
    }
    // Fallback to card metadata endpoint if catalog rejects
    const cardResp = await fetch(`${API_BASE}/cards/${encodeURIComponent(playlistRef)}`, {
      credentials: 'same-origin',
      headers: { Accept: 'application/json' },
    })
    if (!cardResp.ok) throw new Error(`Failed to load playlist (${resp.status})`)
    const cardScopeHdr = (cardResp.headers.get('X-Music-Access-Scope') || '').trim().toLowerCase()
    const cardPersonal = personalHint || cardScopeHdr !== 'public'
    const dto = (await cardResp.json()) as CatalogPlaylistDto
    const tracks = (dto.tracks ?? [])
      .map(t => mapCatalogTrack(t, dto.provider, dto.coverUrl ?? null, cardPersonal))
      .filter((x): x is MiniTrack => x !== null)
    return { tracks, total: tracks.length, nextOffset: tracks.length, personal: cardPersonal }
  }

  async function selectIdentityEntryPlaylist(): Promise<{ ref: string; personal: boolean } | null> {
    const myGen = authSessionGen
    if (!providersLoaded) await refreshProvidersAndScope(false)
    if (myGen !== authSessionGen) return null

    // 1. Authenticated user with a bound provider: prefer remembered personal playlist or first user playlist
    const boundProviders = providersCache.filter(
      p => p.enabled && p.effective?.bound && p.capabilities?.includes('LIBRARY_READ'),
    )
    if (boundProviders.length > 0) {
      try {
        const rememberedRaw = window.localStorage.getItem(LAST_PLAYLIST_KEY)
        if (rememberedRaw) {
          const remembered = JSON.parse(rememberedRaw) as { scopeTag?: string; ref?: string; personal?: boolean }
          if (remembered.scopeTag === currentScopeTag && remembered.ref) {
            return { ref: remembered.ref, personal: Boolean(remembered.personal) }
          }
        }
      } catch {
        // ignore
      }
      for (const p of boundProviders) {
        try {
          const resp = await fetch(`${UC_BASE}/providers/${encodeURIComponent(p.id)}/me/playlists`, {
            credentials: 'same-origin',
            cache: 'no-store',
            headers: { Accept: 'application/json' },
          })
          if (myGen !== authSessionGen) return null
          if (!resp.ok) continue
          const data = (await resp.json()) as {
            items?: Array<{
              ref?: { provider?: string; serverId?: string | null; itemId?: string } | string
              id?: string
              trackCount?: number
            }>
          }
          if (myGen !== authSessionGen) return null
          const first = (data.items ?? []).find(pl => (pl.trackCount ?? 1) > 0) ?? (data.items ?? [])[0]
          if (first) {
            const itemId = typeof first.ref === 'object' ? first.ref?.itemId : first.id
            const srvId = typeof first.ref === 'object' ? (first.ref?.serverId ?? null) : (p.effective?.serverId ?? null)
            const ref = typeof first.ref === 'string'
              ? first.ref
              : (itemId ? encodePlaylistRef(p.id, itemId, srvId) : '')
            if (ref) return { ref, personal: true }
          }
        } catch {
          // try next bound provider
        }
      }
    }

    // 2. Site default published featured playlist (for guests or unbound users)
    try {
      const resp = await fetch(`${API_BASE}/featured`, { credentials: 'same-origin' })
      if (myGen !== authSessionGen || !resp.ok) return null
      const data = (await resp.json()) as {
        items?: Array<{ encodedRef?: string; guestDefaultPlayer?: boolean }>
      }
      if (myGen !== authSessionGen) return null
      const picked = (data.items ?? []).find(x => x.guestDefaultPlayer && x.encodedRef)
        ?? (data.items ?? []).find(x => x.encodedRef)
      if (picked?.encodedRef) return { ref: picked.encodedRef, personal: false }
    } catch {
      // ignore
    }
    return null
  }

  async function loadAndPlay(
    targetIndex: number,
    startSec = 0,
    shouldPlay = true,
  ): Promise<'playing' | 'cancelled' | 'gesture-required' | 'error'> {
    if (targetIndex < 0 || targetIndex >= queue.length) return 'error'
    if (shouldPlay && isAnotherTabActive()) return 'cancelled'
    index = targetIndex
    const item = queue[index]
    const token = ++resolveSeq
    const myGen = authSessionGen
    phase = 'loading'
    trial = false
    trialOriginStartMs = null
    needsUserGesture = false
    bindingRequired = false
    message = ''
    currentLiked = null
    emit()
    void syncLikedStateForCurrent()
    void maybeLoadNextPlaylistPage()

    try {
      const resp = await fetch(`${API_BASE}/play/${encodeURIComponent(item.ref)}`, {
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
      })
      const dto = (await resp.json().catch(() => ({}))) as PlayDto & { error?: string }
      if (token !== resolveSeq || myGen !== authSessionGen) return 'cancelled'
      if (resp.status === 401 || resp.status === 403 || dto.error === 'rebind_required' || dto.error === 'auth_required') {
        bindingRequired = true
        phase = 'error'
        message = dto.message || '需要绑定或重新绑定账号'
        emit()
        return 'error'
      }
      if (!resp.ok || !dto.url || (dto.status !== 'FULL' && dto.status !== 'TRIAL')) {
        phase = 'error'
        message = dto.message || `无法播放 (${dto.status || resp.status})`
        emit()
        return 'error'
      }
      trial = dto.status === 'TRIAL'
      trialOriginStartMs = typeof dto.trial?.originStartMs === 'number' ? dto.trial.originStartMs : null
      message = trial ? '试听片段' : ''
      audio.src = dto.url
      audio.volume = volume
      if (startSec > 0) {
        const applyOffset = () => {
          if (Number.isFinite(audio.duration) && startSec < audio.duration - 0.8) {
            audio.currentTime = startSec
          }
        }
        if (audio.readyState >= 1) applyOffset()
        else audio.addEventListener('loadedmetadata', applyOffset, { once: true })
      }
      if (shouldPlay) {
        claimAudio()
        try {
          await audio.play()
          if (token !== resolveSeq || myGen !== authSessionGen) return 'cancelled'
          phase = 'playing'
          needsUserGesture = false
          saveSession(true)
          emit()
          return 'playing'
        } catch (playErr) {
          if (token !== resolveSeq || myGen !== authSessionGen) return 'cancelled'
          releaseAudio()
          const isAutoplayBlocked = playErr instanceof DOMException
            && (playErr.name === 'NotAllowedError' || playErr.name === 'AbortError')
          phase = 'paused'
          needsUserGesture = isAutoplayBlocked
          if (isAutoplayBlocked) message = '点击播放'
          saveSession(true)
          emit()
          return isAutoplayBlocked ? 'gesture-required' : 'error'
        }
      }
      phase = 'paused'
      saveSession(true)
      emit()
      return 'cancelled'
    } catch (err) {
      if (token !== resolveSeq || myGen !== authSessionGen) return 'cancelled'
      phase = 'error'
      message = err instanceof Error ? err.message : '播放失败'
      emit()
      return 'error'
    }
  }

  const restoreSessionFromStorage = async (allowAudibleResume: boolean): Promise<boolean> => {
    if (!resumeEnabled) return false
    const myGen = authSessionGen
    try {
      const raw = sessionStorage.getItem(SHARED_SESSION_KEY) ?? sessionStorage.getItem(LEGACY_SESSION_KEY)
      if (!raw) return false
      const saved = JSON.parse(raw) as Partial<SharedPlaybackSession>
      if (!Array.isArray(saved.queue) || saved.queue.length === 0) return false
      if (typeof saved.savedAt === 'number' && Date.now() - saved.savedAt > 3_600_000) return false
      // Strict privacy guard (#11): never restore personal tracks across user/binding changes
      const hasPersonal = Boolean(saved.playlistPersonal) || saved.queue.some(t => t?.personal)
      if (hasPersonal && (!saved.scopeTag || saved.scopeTag !== currentScopeTag)) {
        sessionStorage.removeItem(SHARED_SESSION_KEY)
        return false
      }
      if (myGen !== authSessionGen) return false
      volume = clamp(typeof saved.volume === 'number' ? saved.volume : 0.85, 0, 1)
      if (saved.loopMode === 'off' || saved.loopMode === 'all' || saved.loopMode === 'one') {
        loopMode = saved.loopMode
      }
      activePlaylistRef = typeof saved.playlistRef === 'string' ? saved.playlistRef : null
      activePlaylistPersonal = Boolean(saved.playlistPersonal)
      activePlaylistTotal = typeof saved.playlistTotal === 'number' ? saved.playlistTotal : saved.queue.length
      activePlaylistNextOffset = typeof saved.playlistNextOffset === 'number' ? saved.playlistNextOffset : saved.queue.length
      bumpQueue(saved.queue)
      index = clamp(typeof saved.index === 'number' ? saved.index : 0, 0, queue.length - 1)
      const shouldResumeSound = allowAudibleResume && Boolean(saved.playing) && !isAnotherTabActive()
      if (shouldResumeSound) {
        await loadAndPlay(index, saved.positionSec || 0, true)
        if (myGen !== authSessionGen) return false
      } else {
        phase = 'paused'
        emit()
        void syncLikedStateForCurrent()
      }
      return true
    } catch {
      return false
    }
  }

  const ensureSeededQueue = async (shouldPlay: boolean): Promise<boolean> => {
    if (queue.length > 0) return true
    const myGen = authSessionGen
    if (!providersLoaded) await refreshProvidersAndScope(false)
    if (myGen !== authSessionGen) return false
    const entry = await selectIdentityEntryPlaylist()
    if (myGen !== authSessionGen || !entry) {
      if (myGen === authSessionGen && !entry) {
        message = '暂无可播放的站点歌单'
        emit()
      }
      return false
    }
    const loaded = await fetchPlaylistPage(entry.ref, entry.personal)
    if (myGen !== authSessionGen) return false
    if (loaded.tracks.length === 0) {
      message = '歌单为空'
      emit()
      return false
    }
    activePlaylistRef = entry.ref
    activePlaylistPersonal = loaded.personal
    activePlaylistTotal = loaded.total
    activePlaylistNextOffset = loaded.nextOffset
    bumpQueue(loaded.tracks)
    index = 0
    if (shouldPlay) {
      await loadAndPlay(0, 0, true)
    } else {
      phase = 'paused'
      saveSession(true)
      emit()
      void syncLikedStateForCurrent()
    }
    return true
  }

  const rememberPlaylist = (ref: string, personal: boolean) => {
    try {
      window.localStorage.setItem(LAST_PLAYLIST_KEY, JSON.stringify({ scopeTag: currentScopeTag, ref, personal, at: Date.now() }))
    } catch {
      // ignore
    }
  }

  const startOrResumePlayback = (): Promise<'playing' | 'cancelled' | 'gesture-required' | 'error'> => {
    if (playingElsewhere) return Promise.resolve('cancelled')
    if (phase === 'playing') return Promise.resolve('playing')
    if (activePlayPromise) return activePlayPromise
    activePlayPromise = (async () => {
      try {
        if (queue.length === 0) {
          const ok = await ensureSeededQueue(false)
          if (!ok || queue.length === 0) return 'error'
        }
        const safeIdx = clamp(index < 0 ? 0 : index, 0, queue.length - 1)
        if (!audio.src || index !== safeIdx || phase === 'error') {
          let resumePos = 0
          try {
            const raw = sessionStorage.getItem(SHARED_SESSION_KEY)
            if (raw) {
              const s = JSON.parse(raw) as Partial<SharedPlaybackSession>
              if (s.queue?.[s.index ?? -1]?.ref === queue[safeIdx]?.ref && typeof s.positionSec === 'number') {
                resumePos = s.positionSec
              }
            }
          } catch { /* ignore */ }
          return await loadAndPlay(safeIdx, resumePos, true)
        }
        claimAudio()
        try {
          await audio.play()
          phase = 'playing'
          needsUserGesture = false
          message = trial ? '试听片段' : ''
          saveSession(true)
          emit()
          return 'playing'
        } catch (err) {
          releaseAudio()
          const blocked = err instanceof DOMException && (err.name === 'NotAllowedError' || err.name === 'AbortError')
          phase = 'paused'
          needsUserGesture = blocked
          if (blocked) message = '点击播放'
          saveSession(true)
          emit()
          return blocked ? 'gesture-required' : 'error'
        }
      } finally {
        activePlayPromise = null
      }
    })()
    return activePlayPromise
  }

  const api: MusicPlayerApi = {
    async playTrack(ref, meta) {
      const parsed = decodeTrackRef(ref)
      const item: MiniTrack = {
        ref,
        title: meta?.title || '未命名曲目',
        artist: meta?.artist || '',
        coverUrl: meta?.coverUrl,
        durationMs: meta?.durationMs,
        provider: meta?.provider || parsed?.provider,
        itemId: meta?.itemId || parsed?.itemId,
        serverId: meta?.serverId ?? parsed?.serverId ?? null,
        pagePath: meta?.pagePath,
        personal: meta?.personal,
      }
      activePlaylistRef = null
      activePlaylistPersonal = Boolean(item.personal)
      activePlaylistTotal = 1
      activePlaylistNextOffset = 1
      bumpQueue([item])
      await loadAndPlay(0, 0, true)
    },
    async playQueue(items, startIndex = 0) {
      if (!Array.isArray(items) || items.length === 0) return
      activePlaylistRef = null
      activePlaylistPersonal = items.some(t => t.personal)
      activePlaylistTotal = items.length
      activePlaylistNextOffset = items.length
      bumpQueue(items.slice())
      await loadAndPlay(clamp(startIndex, 0, queue.length - 1), 0, true)
    },
    async playPlaylist(playlistRef, startIndex = 0) {
      const myGen = authSessionGen
      const loaded = await fetchPlaylistPage(playlistRef, false)
      if (myGen !== authSessionGen || loaded.tracks.length === 0) return
      activePlaylistRef = playlistRef
      activePlaylistPersonal = loaded.personal
      activePlaylistTotal = loaded.total
      activePlaylistNextOffset = loaded.nextOffset
      rememberPlaylist(playlistRef, loaded.personal)
      bumpQueue(loaded.tracks)
      saveSession(true)
      await loadAndPlay(clamp(startIndex, 0, queue.length - 1), 0, true)
    },
    async toggle() {
      if (playingElsewhere) return
      if (phase === 'loading') {
        resolveSeq += 1
        phase = 'paused'
        releaseAudio()
        saveSession(true)
        emit()
        return
      }
      if (phase === 'playing') {
        audio.pause()
        phase = 'paused'
        needsUserGesture = false
        releaseAudio()
        saveSession(true)
        emit()
        return
      }
      await startOrResumePlayback()
    },
    pause() {
      audio.pause()
      releaseAudio()
      if (phase === 'playing' || phase === 'loading') {
        resolveSeq += 1
        phase = 'paused'
        saveSession(true)
        emit()
      }
    },
    async next() {
      if (queue.length === 0 || playingElsewhere) return
      const nextIdx = index + 1
      if (nextIdx >= queue.length) {
        if (loopMode === 'off') {
          audio.pause()
          releaseAudio()
          phase = 'paused'
          saveSession(true)
          emit()
          return
        }
        await loadAndPlay(0, 0, true)
        return
      }
      await loadAndPlay(nextIdx, 0, true)
    },
    async prev() {
      if (queue.length === 0 || playingElsewhere) return
      await loadAndPlay((index - 1 + queue.length) % queue.length, 0, true)
    },
    seek(seconds) {
      if (playingElsewhere || !Number.isFinite(seconds)) return
      const dur = Number.isFinite(audio.duration) && audio.duration > 0 ? audio.duration : 0
      if (dur > 0) {
        audio.currentTime = clamp(seconds, 0, dur)
        saveSession(true)
        emit()
      }
    },
    setVolume(v) {
      if (!Number.isFinite(v)) return
      volume = clamp(v, 0, 1)
      audio.volume = volume
      if (volume > 0 && audio.muted) audio.muted = false
      saveSession(true)
      emit()
    },
    setLoopMode(mode) {
      if (mode !== 'off' && mode !== 'all' && mode !== 'one') return
      loopMode = mode
      saveSession(true)
      emit()
    },
    setExpanded(nextExpanded) {
      expanded = Boolean(nextExpanded)
      emit()
    },
    clear() {
      resolveSeq += 1
      audio.pause()
      audio.removeAttribute('src')
      releaseAudio()
      activePlaylistRef = null
      activePlaylistPersonal = false
      activePlaylistTotal = 0
      activePlaylistNextOffset = 0
      bumpQueue([])
      index = -1
      phase = 'idle'
      trial = false
      trialOriginStartMs = null
      needsUserGesture = false
      bindingRequired = false
      currentLiked = null
      message = ''
      try {
        sessionStorage.removeItem(SHARED_SESSION_KEY)
        sessionStorage.removeItem(LEGACY_SESSION_KEY)
      } catch { /* ignore */ }
      emit()
    },
    getState,
    subscribe(listener) {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
  }

  // v0.1.x theme player compatibility bridge (`window.NcmThemePlayer`, version: 1, 12 methods)
  const themeApi: NcmThemePlayerApi = {
    version: 1,
    getSnapshot: getNcmSnapshot,
    subscribe(listener) {
      themeListeners.add(listener)
      // Contract: synchronously emit current snapshot before returning unsubscribe
      try { listener(getNcmSnapshot()) } catch { /* isolate */ }
      return () => { themeListeners.delete(listener) }
    },
    play: startOrResumePlayback,
    toggle: () => api.toggle(),
    step: (direction) => (direction < 0 ? api.prev() : api.next()),
    seek: (seconds) => api.seek(seconds),
    async prepare() {
      if (queue.length > 0 && providersLoaded) return
      if (preparePromise) return preparePromise
      preparePromise = (async () => {
        if (!providersLoaded) await refreshProvidersAndScope(false)
        if (queue.length === 0) {
          const restored = await restoreSessionFromStorage(false)
          if (!restored) await ensureSeededQueue(false)
        }
      })().finally(() => { preparePromise = null })
      return preparePromise
    },
    getQueue() {
      return queue.map(t => ({
        id: t.ref,
        title: t.title,
        artist: t.artist || '',
        cover: safeHref(t.coverUrl),
      }))
    },
    playAt(targetIndex) {
      if (playingElsewhere || phase === 'loading') return false
      if (!Number.isInteger(targetIndex) || targetIndex < 0 || targetIndex >= queue.length) return false
      void loadAndPlay(targetIndex, 0, true)
      return true
    },
    setVolume(value) {
      if (playingElsewhere || !Number.isFinite(value)) return false
      api.setVolume(value)
      return true
    },
    setLoopMode(mode) {
      if (playingElsewhere || (mode !== 'off' && mode !== 'all' && mode !== 'one')) return false
      api.setLoopMode(mode)
      return true
    },
    async setLiked(liked) {
      const cur = getCurrentTrack()
      if (playingElsewhere || !cur?.provider || !cur.itemId || !canWriteTrack(cur)) {
        throw new Error('当前曲目不支持写入红心')
      }
      const method = liked ? 'POST' : 'DELETE'
      const resp = await fetch(`${UC_BASE}/providers/${encodeURIComponent(cur.provider)}/me/like`, {
        method,
        credentials: 'same-origin',
        headers: WRITE_HEADERS,
        body: JSON.stringify({ trackId: String(cur.itemId) }),
      })
      if (!resp.ok) {
        const err = (await resp.json().catch(() => ({}))) as { message?: string }
        throw new Error(err.message || `红心操作失败 (${resp.status})`)
      }
      let set = likedCache.get(cur.provider)
      if (!set) {
        set = new Set<string>()
        likedCache.set(cur.provider, set)
      }
      if (liked) set.add(String(cur.itemId))
      else set.delete(String(cur.itemId))
      if (getCurrentTrack()?.ref === cur.ref) {
        currentLiked = liked
        emit()
      }
    },
  }

  audio.addEventListener('timeupdate', () => {
    if (phase === 'playing') saveSession(false)
    emit()
  })
  audio.addEventListener('ended', () => {
    if (loopMode === 'one' && index >= 0 && index < queue.length) {
      audio.currentTime = 0
      void audio.play().catch(() => {
        phase = 'paused'
        needsUserGesture = true
        emit()
      })
      return
    }
    if (queue.length > 1 || (queue.length === 1 && loopMode === 'all')) {
      void api.next()
    } else {
      releaseAudio()
      phase = 'paused'
      saveSession(true)
      emit()
    }
  })
  audio.addEventListener('error', () => {
    if (!audio.src) return
    releaseAudio()
    phase = 'error'
    message = '音频加载失败'
    emit()
  })
  window.addEventListener('pagehide', () => {
    saveSession(true)
    releaseAudio()
    try { lockChannel?.close() } catch { /* ignore */ }
    try { authChannel?.close() } catch { /* ignore */ }
  })

  // ---------- Mount floating mini-vinyl / explicit <ncm-mini-player> UI (pure DOM, zero innerHTML) ----------
  const mount = () => {
    if (!document.body) return
    const root = document.createElement('aside')
    root.className = `hm-mini-player hm-pos-${userPosition.replace(/[^a-z-]/g, '')}`
    root.setAttribute('aria-label', '网抑云音乐播放器')
    root.setAttribute('data-ncm-player-controls', 'true')

    const vinylBtn = document.createElement('button')
    vinylBtn.type = 'button'
    vinylBtn.className = 'hm-vinyl'
    vinylBtn.setAttribute('aria-label', '展开或收起音乐播放器')
    const coverImg = document.createElement('img')
    coverImg.className = 'hm-vinyl-cover'
    coverImg.alt = ''
    const spindle = document.createElement('span')
    spindle.className = 'hm-vinyl-spindle'
    vinylBtn.append(coverImg, spindle)
    vinylBtn.addEventListener('click', () => {
      if (queue.length === 0) {
        void themeApi.prepare().then(() => {
          if (queue.length > 0) api.setExpanded(true)
          else window.location.href = '/music'
        })
        return
      }
      api.setExpanded(!expanded)
    })

    const panel = document.createElement('div')
    panel.className = 'hm-panel'

    const metaRow = document.createElement('div')
    metaRow.className = 'hm-meta'
    const titleEl = document.createElement('a')
    titleEl.className = 'hm-title'
    titleEl.href = '/music'
    titleEl.addEventListener('click', () => saveSession(true))
    const subEl = document.createElement('div')
    subEl.className = 'hm-sub'
    metaRow.append(titleEl, subEl)

    const ctrlRow = document.createElement('div')
    ctrlRow.className = 'hm-controls'
    const prevBtn = document.createElement('button')
    prevBtn.type = 'button'
    prevBtn.textContent = '‹'
    prevBtn.setAttribute('aria-label', '上一首')
    prevBtn.addEventListener('click', () => void api.prev())

    const playBtn = document.createElement('button')
    playBtn.type = 'button'
    playBtn.className = 'hm-play-btn'
    playBtn.setAttribute('aria-label', '播放或暂停')
    playBtn.addEventListener('click', () => void api.toggle())

    const nextBtn = document.createElement('button')
    nextBtn.type = 'button'
    nextBtn.textContent = '›'
    nextBtn.setAttribute('aria-label', '下一首')
    nextBtn.addEventListener('click', () => void api.next())

    const posBtn = document.createElement('button')
    posBtn.type = 'button'
    posBtn.className = 'hm-pos-btn'
    posBtn.textContent = '⇄'
    posBtn.title = '切换左下/右下位置'
    posBtn.setAttribute('aria-label', '切换播放器位置')
    posBtn.addEventListener('click', () => {
      userPosition = userPosition === 'bottom-left' ? 'bottom-right' : 'bottom-left'
      try { window.localStorage.setItem(POS_PREF_KEY, userPosition) } catch { /* ignore */ }
      syncPlacement()
    })

    const timeEl = document.createElement('span')
    timeEl.className = 'hm-time'
    ctrlRow.append(prevBtn, playBtn, nextBtn, posBtn, timeEl)

    const progress = document.createElement('input')
    progress.type = 'range'
    progress.className = 'hm-progress'
    progress.min = '0'
    progress.max = '100'
    progress.value = '0'
    progress.setAttribute('aria-label', '播放进度')
    progress.addEventListener('input', () => {
      const d = getState().durationSec
      if (d > 0) api.seek((Number(progress.value) / 100) * d)
    })

    panel.append(metaRow, ctrlRow, progress)
    root.append(vinylBtn, panel)

    const syncPlacement = () => {
      const explicitSlot = document.querySelector('ncm-mini-player')
      const themeOwnsFloating = Boolean(document.querySelector('[data-ncm-floating-owner="theme"]'))
      root.dataset.scheme = detectSiteScheme(explicitSlot ?? root)

      if (explicitSlot) {
        root.classList.remove('hm-pos-bottom-right', 'hm-pos-bottom-left', 'hm-pos-top-right', 'hm-pos-top-left')
        root.classList.add('hm-inline')
        posBtn.hidden = true
        if (root.parentElement !== explicitSlot) {
          explicitSlot.replaceChildren(root)
        }
        root.hidden = false
        return
      }

      root.classList.remove('hm-inline', 'hm-pos-bottom-right', 'hm-pos-bottom-left', 'hm-pos-top-right', 'hm-pos-top-left')
      root.classList.add(`hm-pos-${userPosition.replace(/[^a-z-]/g, '')}`)
      posBtn.hidden = false

      if (!showVinyl || themeOwnsFloating) {
        root.hidden = true
        return
      }
      if (root.parentElement !== document.body) {
        document.body.appendChild(root)
      }
      root.hidden = false
    }

    // Close panel when clicking outside `[data-ncm-player-controls]`
    document.addEventListener('click', ev => {
      if (!expanded) return
      const target = ev.target instanceof Element ? ev.target : null
      if (target?.closest('[data-ncm-player-controls]')) return
      api.setExpanded(false)
    })

    document.addEventListener('swup:page:view', syncPlacement)
    document.addEventListener('halo-music:site-scheme', syncPlacement)
    const mo = new MutationObserver(() => syncPlacement())
    mo.observe(document.body, { childList: true, subtree: true })

    // Re-announce Swup integration if theme requests
    document.addEventListener('ncm:swup-ready', () => syncPlacement())
    document.dispatchEvent(new Event('ncm:request-swup'))

    renderUi = () => {
      const s = getState()
      root.classList.toggle('is-playing', s.phase === 'playing')
      root.classList.toggle('is-expanded', s.expanded && s.current !== null)
      root.classList.toggle('is-empty', s.current === null)
      if (s.current) {
        const cover = safeHref(s.current.coverUrl)
        if (cover) {
          if (coverImg.src !== cover) coverImg.src = cover
          coverImg.style.display = 'block'
        } else {
          coverImg.style.display = 'none'
        }
        titleEl.textContent = s.current.title
        titleEl.href = safeHref(s.current.pagePath) || '/music'
        const parts = [
          s.current.artist,
          s.trial ? '试听' : '',
          s.playingElsewhere ? '正在其他页面播放' : '',
          s.needsUserGesture ? '点击播放' : '',
          s.phase === 'error' ? s.message : '',
        ].filter(Boolean)
        subEl.textContent = parts.join(' · ') || (s.current.provider ? s.current.provider.toUpperCase() : '网抑云')
        playBtn.textContent = s.phase === 'playing' ? '❚❚' : (s.phase === 'loading' ? '…' : '▶')
        timeEl.textContent = `${formatTime(s.positionSec)} / ${formatTime(s.durationSec)}`
        progress.value = s.durationSec > 0 ? String(Math.round((s.positionSec / s.durationSec) * 100)) : '0'
      } else {
        coverImg.style.display = 'none'
        titleEl.textContent = '打开网抑云音乐页'
        subEl.textContent = s.message
        playBtn.textContent = '▶'
        timeEl.textContent = '0:00'
      }
    }
    syncPlacement()
    renderUi()
  }

  // Save session whenever user clicks any link to `/music` for seamless handoff (#10)
  document.addEventListener('click', ev => {
    const anchor = ev.target instanceof Element ? ev.target.closest('a[href]') : null
    const href = anchor?.getAttribute('href') || ''
    if (href === '/music' || href.startsWith('/music/') || href.startsWith('/music#')) {
      saveSession(true)
    }
  }, true)

  const bootstrap = async () => {
    if (sessionRestoredOrSeeded) return
    sessionRestoredOrSeeded = true
    await refreshProvidersAndScope(false)
    const restored = await restoreSessionFromStorage(true)
    if (restored) return
    if (autoPlay && !isAnotherTabActive()) {
      await ensureSeededQueue(true)
    }
  }

  window.MusicPlayer = api
  window.NcmThemePlayer = themeApi
  window.dispatchEvent(new Event('ncm:theme-player-ready'))

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', () => {
      mount()
      void bootstrap()
    }, { once: true })
  } else {
    mount()
    void bootstrap()
  }
  return api
}

initMiniPlayer()
