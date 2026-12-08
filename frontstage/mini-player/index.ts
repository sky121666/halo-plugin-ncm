/**
 * Theme-independent floating music mini-player (MIT, zero external dependencies).
 *
 * Exposes `window.MusicPlayer` for any Halo theme, article card (`card.js`), or custom widget.
 * Uses pure HTML5 `<audio>` + `/music/v1/**` unified endpoints (zero Folia dependency).
 * Shares the `halo-music-audio-owner-v1` cross-tab exclusive audio lock with `/music`.
 */

export interface MiniTrack {
  /** Canonical unpadded Base64URL ResourceRef (TRACK). */
  ref: string
  provider?: string
  title: string
  artist?: string
  coverUrl?: string
  durationMs?: number
  pagePath?: string
}

export type MiniPlayerPhase = 'idle' | 'loading' | 'playing' | 'paused' | 'error'

export interface MiniPlayerState {
  queue: readonly MiniTrack[]
  index: number
  current: MiniTrack | null
  phase: MiniPlayerPhase
  positionSec: number
  durationSec: number
  volume: number
  trial: boolean
  trialOriginStartMs: number | null
  message: string
  expanded: boolean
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
  setExpanded(expanded: boolean): void
  clear(): void
  getState(): MiniPlayerState
  subscribe(listener: (state: MiniPlayerState) => void): () => void
}

declare global {
  interface Window {
    MusicPlayer?: MusicPlayerApi
  }
}

const LOCK_CHANNEL = 'halo-music-audio-owner-v1'
const LOCK_STORAGE = 'halo_music_audio_owner_v1'
const SESSION_KEY = 'halo_music_mini_state_v1'
const API_BASE = '/music/v1'

interface PlayDto {
  status: string
  url?: string
  trial?: { originStartMs: number | null; originEndMs: number | null; durationMs: number | null } | null
  message?: string | null
}

interface CardPlaylistDto {
  title?: string
  coverUrl?: string | null
  provider?: string
  tracks?: Array<{ ref: string; title: string; durationMs?: number }>
}

interface PersistedSession {
  queue: MiniTrack[]
  index: number
  positionSec: number
  volume: number
  playing: boolean
  savedAt: number
}

function safeHref(url?: string | null): string {
  if (!url || typeof url !== 'string') return ''
  if (url.startsWith('/music/') || /^https?:\/\//i.test(url)) return url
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

function initMiniPlayer(): MusicPlayerApi {
  if (window.MusicPlayer) return window.MusicPlayer

  const scriptEl = document.currentScript as HTMLScriptElement | null
    ?? document.querySelector<HTMLScriptElement>('script[src*="mini-player/index.js"]')
  const position = scriptEl?.dataset.position || 'bottom-right'
  const showVinyl = scriptEl?.dataset.showVinyl !== 'false'
  const autoPlay = scriptEl?.dataset.autoPlay === 'true'
  const resumeEnabled = scriptEl?.dataset.resume !== 'false'

  const tabId = `mini-player:${typeof crypto !== 'undefined' && crypto.randomUUID
    ? crypto.randomUUID()
    : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`}`

  let lockSeq = 0
  let ownsAudio = false
  let lastClaimAt = 0
  const channel = typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel(LOCK_CHANNEL) : null

  const audio = new Audio()
  audio.preload = 'metadata'
  audio.crossOrigin = 'anonymous'

  let queue: MiniTrack[] = []
  let index = -1
  let phase: MiniPlayerPhase = 'idle'
  let trial = false
  let trialOriginStartMs: number | null = null
  let message = ''
  let expanded = false
  let volume = 0.85
  let resolveSeq = 0
  const listeners = new Set<(state: MiniPlayerState) => void>()

  const getState = (): MiniPlayerState => ({
    queue: queue.slice(),
    index,
    current: index >= 0 && index < queue.length ? queue[index] : null,
    phase,
    positionSec: Number.isFinite(audio.currentTime) ? audio.currentTime : 0,
    durationSec: Number.isFinite(audio.duration) ? audio.duration
      : ((index >= 0 && queue[index]?.durationMs ? queue[index].durationMs! / 1000 : 0)),
    volume,
    trial,
    trialOriginStartMs,
    message,
    expanded,
  })

  const saveSession = () => {
    if (!resumeEnabled) return
    try {
      const data: PersistedSession = {
        queue: queue.slice(0, 100),
        index,
        positionSec: Number.isFinite(audio.currentTime) ? audio.currentTime : 0,
        volume,
        playing: phase === 'playing',
        savedAt: Date.now(),
      }
      sessionStorage.setItem(SESSION_KEY, JSON.stringify(data))
    } catch {
      // ignore storage failure
    }
  }

  let renderUi = () => {}

  const emit = () => {
    const snap = getState()
    renderUi()
    listeners.forEach(fn => {
      try { fn(snap) } catch { /* isolate subscriber */ }
    })
  }

  const claimAudio = () => {
    lockSeq += 1
    const now = Date.now()
    lastClaimAt = now
    ownsAudio = true
    const payload = { kind: 'claim', tabId, source: 'mini-player', claimedAt: now, seq: lockSeq }
    try { channel?.postMessage(payload) } catch { /* ignore */ }
    try { localStorage.setItem(LOCK_STORAGE, JSON.stringify(payload)) } catch { /* ignore */ }
  }

  const handleLockMessage = (raw: unknown) => {
    if (!raw || typeof raw !== 'object') return
    const msg = raw as { kind?: string; tabId?: string; claimedAt?: number; seq?: number }
    if (msg.kind !== 'claim' || !msg.tabId || msg.tabId === tabId) return
    const at = typeof msg.claimedAt === 'number' ? msg.claimedAt : 0
    if (ownsAudio && at >= lastClaimAt) {
      ownsAudio = false
      if (!audio.paused) {
        audio.pause()
      }
      if (phase === 'playing') {
        phase = 'paused'
        message = '已在其他标签页播放'
        emit()
      }
    }
  }

  channel?.addEventListener('message', ev => handleLockMessage(ev.data))
  window.addEventListener('storage', ev => {
    if (ev.key === LOCK_STORAGE && ev.newValue) {
      try { handleLockMessage(JSON.parse(ev.newValue)) } catch { /* ignore */ }
    }
  })

  async function loadAndPlay(targetIndex: number, startSec = 0, shouldPlay = true): Promise<void> {
    if (targetIndex < 0 || targetIndex >= queue.length) return
    index = targetIndex
    const item = queue[index]
    const token = ++resolveSeq
    phase = 'loading'
    trial = false
    trialOriginStartMs = null
    message = ''
    emit()

    try {
      const resp = await fetch(`${API_BASE}/play/${encodeURIComponent(item.ref)}`, {
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
      })
      const dto = (await resp.json().catch(() => ({}))) as PlayDto
      if (token !== resolveSeq) return
      if (!resp.ok || !dto.url || (dto.status !== 'FULL' && dto.status !== 'TRIAL')) {
        phase = 'error'
        message = dto.message || `无法播放 (${dto.status || resp.status})`
        emit()
        return
      }
      trial = dto.status === 'TRIAL'
      trialOriginStartMs = typeof dto.trial?.originStartMs === 'number' ? dto.trial.originStartMs : null
      message = trial ? '试听片段' : ''
      audio.src = dto.url
      audio.volume = volume
      if (startSec > 0) {
        audio.addEventListener('loadedmetadata', () => {
          if (Number.isFinite(audio.duration) && startSec < audio.duration - 1) {
            audio.currentTime = startSec
          }
        }, { once: true })
      }
      if (shouldPlay) {
        claimAudio()
        await audio.play()
        if (token !== resolveSeq) return
        phase = 'playing'
      } else {
        phase = 'paused'
      }
      saveSession()
      emit()
    } catch (err) {
      if (token !== resolveSeq) return
      phase = 'error'
      message = err instanceof Error ? err.message : '播放失败'
      emit()
    }
  }

  const api: MusicPlayerApi = {
    async playTrack(ref, meta) {
      const item: MiniTrack = {
        ref,
        title: meta?.title || '未命名曲目',
        artist: meta?.artist || '',
        coverUrl: meta?.coverUrl,
        durationMs: meta?.durationMs,
        provider: meta?.provider,
        pagePath: meta?.pagePath,
      }
      queue = [item]
      await loadAndPlay(0, 0, true)
    },
    async playQueue(items, startIndex = 0) {
      if (!Array.isArray(items) || items.length === 0) return
      queue = items.slice()
      await loadAndPlay(clamp(startIndex, 0, queue.length - 1), 0, true)
    },
    async playPlaylist(playlistRef, startIndex = 0) {
      const resp = await fetch(`${API_BASE}/cards/${encodeURIComponent(playlistRef)}`, {
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
      })
      if (!resp.ok) throw new Error(`Failed to load playlist (${resp.status})`)
      const dto = (await resp.json()) as CardPlaylistDto
      const tracks: MiniTrack[] = (dto.tracks ?? []).map(t => ({
        ref: t.ref,
        provider: dto.provider,
        title: t.title,
        coverUrl: dto.coverUrl ?? undefined,
        durationMs: t.durationMs,
      }))
      if (tracks.length > 0) {
        await api.playQueue(tracks, startIndex)
      }
    },
    async toggle() {
      if (queue.length === 0) return
      if (phase === 'playing') {
        audio.pause()
        phase = 'paused'
        saveSession()
        emit()
        return
      }
      if (!audio.src) {
        await loadAndPlay(Math.max(0, index), 0, true)
        return
      }
      claimAudio()
      try {
        await audio.play()
        phase = 'playing'
        message = trial ? '试听片段' : ''
      } catch {
        phase = 'paused'
      }
      saveSession()
      emit()
    },
    pause() {
      audio.pause()
      if (phase === 'playing') {
        phase = 'paused'
        saveSession()
        emit()
      }
    },
    async next() {
      if (queue.length === 0) return
      await loadAndPlay((index + 1) % queue.length, 0, true)
    },
    async prev() {
      if (queue.length === 0) return
      await loadAndPlay((index - 1 + queue.length) % queue.length, 0, true)
    },
    seek(seconds) {
      if (Number.isFinite(audio.duration) && audio.duration > 0) {
        audio.currentTime = clamp(seconds, 0, audio.duration)
        saveSession()
        emit()
      }
    },
    setVolume(v) {
      volume = clamp(v, 0, 1)
      audio.volume = volume
      saveSession()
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
      queue = []
      index = -1
      phase = 'idle'
      trial = false
      trialOriginStartMs = null
      message = ''
      try { sessionStorage.removeItem(SESSION_KEY) } catch { /* ignore */ }
      emit()
    },
    getState,
    subscribe(listener) {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
  }

  audio.addEventListener('timeupdate', () => emit())
  audio.addEventListener('ended', () => {
    if (queue.length > 1) {
      void api.next()
    } else {
      phase = 'paused'
      emit()
    }
  })
  audio.addEventListener('error', () => {
    if (!audio.src) return
    phase = 'error'
    message = '音频加载失败'
    emit()
  })
  window.addEventListener('pagehide', () => {
    saveSession()
    try { channel?.close() } catch { /* ignore */ }
  })

  // ---------- Mount floating mini-vinyl UI (pure DOM, zero innerHTML) ----------
  const mount = () => {
    if (!showVinyl && !document.body) return
    const root = document.createElement('aside')
    root.className = `hm-mini-player hm-pos-${position.replace(/[^a-z-]/g, '')}`
    root.setAttribute('aria-label', '站点音乐播放器')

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
        window.location.href = '/music'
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

    const timeEl = document.createElement('span')
    timeEl.className = 'hm-time'
    ctrlRow.append(prevBtn, playBtn, nextBtn, timeEl)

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
    if (showVinyl) document.body.appendChild(root)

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
        const parts = [s.current.artist, s.trial ? '试听' : '', s.phase === 'error' ? s.message : ''].filter(Boolean)
        subEl.textContent = parts.join(' · ') || (s.current.provider ? s.current.provider.toUpperCase() : '多音源音乐')
        playBtn.textContent = s.phase === 'playing' ? '❚❚' : (s.phase === 'loading' ? '…' : '▶')
        timeEl.textContent = `${formatTime(s.positionSec)} / ${formatTime(s.durationSec)}`
        progress.value = s.durationSec > 0 ? String(Math.round((s.positionSec / s.durationSec) * 100)) : '0'
      } else {
        coverImg.style.display = 'none'
        titleEl.textContent = '打开音乐页'
        subEl.textContent = ''
        playBtn.textContent = '▶'
        timeEl.textContent = '0:00'
      }
    }
    renderUi()
  }

  // Restore same-tab session (never crosses tabs) or load site default featured playlist if autoPlay
  const bootstrap = async () => {
    if (resumeEnabled) {
      try {
        const raw = sessionStorage.getItem(SESSION_KEY)
        if (raw) {
          const saved = JSON.parse(raw) as PersistedSession
          if (Array.isArray(saved.queue) && saved.queue.length > 0 && Date.now() - saved.savedAt < 3_600_000) {
            volume = clamp(typeof saved.volume === 'number' ? saved.volume : 0.85, 0, 1)
            queue = saved.queue
            index = clamp(saved.index ?? 0, 0, queue.length - 1)
            await loadAndPlay(index, saved.positionSec || 0, Boolean(saved.playing))
            return
          }
        }
      } catch {
        // ignore corrupted sessionStorage
      }
    }
    if (autoPlay) {
      try {
        const resp = await fetch(`${API_BASE}/featured`, { credentials: 'same-origin' })
        if (!resp.ok) return
        const data = (await resp.json()) as { items?: Array<{ encodedRef?: string; guestDefaultPlayer?: boolean }> }
        const picked = (data.items ?? []).find(x => x.guestDefaultPlayer && x.encodedRef) ?? (data.items ?? []).find(x => x.encodedRef)
        if (picked?.encodedRef) {
          await api.playPlaylist(picked.encodedRef, 0)
        }
      } catch {
        // browser autoplay policy or empty featured list
      }
    }
  }

  window.MusicPlayer = api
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
