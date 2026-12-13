// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import {
  FoliaPlayer,
  type FoliaFrame,
  type FoliaPlayback,
} from '../../../frontstage/mini-player/foliaPlayer'

function frame() {
  return document.querySelector<FoliaFrame>('iframe[data-ncm-folia-frame]')!
}

function ready(target: FoliaFrame) {
  const engine = {
    view: () => ({ track: { id: '' }, phase: 'idle' }),
    subscribe: vi.fn<FoliaPlayback['subscribe']>(() => () => {}),
    playTrack: vi.fn<FoliaPlayback['playTrack']>(async () => {}),
    clear: vi.fn<FoliaPlayback['clear']>(),
  }
  Object.assign(target, { ncmPlayback: engine })
  target.dispatchEvent(new Event('ncm:playback-ready'))
  return engine
}

beforeEach(() => {
  vi.useFakeTimers()
  vi.stubGlobal('BroadcastChannel', undefined)
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => Response.json({ items: [] })),
  )
  const lifetime = new AbortController()
  const listen = window.addEventListener.bind(window)
  vi.spyOn(window, 'addEventListener').mockImplementation((type, fn, options) => {
    listen(type, fn, { ...(typeof options === 'object' && options), signal: lifetime.signal })
  })
  return () => lifetime.abort()
})

afterEach(() => {
  document.querySelector('dialog[data-ncm-folia-view]')?.remove()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('ignores late events after timeout and lets only the newest selection play', async () => {
  const player = new FoliaPlayer(() => {}, undefined, false)
  const first = player.play()
  const old = frame()
  await vi.advanceTimersByTimeAsync(25_000)
  expect(await first).toBe('error')
  await vi.advanceTimersByTimeAsync(60_000)
  expect(frame()).toBeNull()
  const retry = player.playTrack('second')
  const current = frame()
  const stale = ready(old)
  old.dispatchEvent(new Event('ncm:playback-identity'))
  const latest = player.playTrack('third')
  expect(frame()).toBe(current)
  const active = ready(current)
  expect(await retry).toBe('cancelled')
  expect(await latest).toBe('success')
  expect(stale.subscribe).not.toHaveBeenCalled()
  expect(stale.playTrack).not.toHaveBeenCalled()
  expect(active.playTrack).toHaveBeenCalledExactlyOnceWith(
    'third',
    undefined,
    expect.any(AbortSignal),
  )
  old.dispatchEvent(new Event('ncm:playback-blocked'))
  expect(player.needsUserGesture).toBe(false)
})

it('releases a failed frame immediately and ignores errors after readiness', async () => {
  const player = new FoliaPlayer(() => {}, undefined, false)
  const first = player.play()
  const old = frame()
  old.dispatchEvent(new Event('error'))
  await vi.advanceTimersByTimeAsync(0)
  expect(frame()).toBeNull()
  expect(await first).toBe('error')
  const retry = player.playTrack('retry')
  const current = frame()
  ready(current)
  expect(await retry).toBe('success')
  current.dispatchEvent(new Event('error'))
  await vi.advanceTimersByTimeAsync(60_000)
  expect(frame()).toBe(current)
})

it('does not let a timed out frame consume the pending provider reply on retry', async () => {
  let respond!: (reply: Response) => void
  vi.stubGlobal(
    'fetch',
    vi.fn(
      () =>
        new Promise<Response>((done) => {
          respond = done
        }),
    ),
  )
  const player = new FoliaPlayer(() => {}, undefined, false)
  const refresh = player.refreshProvidersAndScope(false)
  const first = player.play()
  const stale = frame().ncmProviderHandoff
  await vi.advanceTimersByTimeAsync(25_000)
  expect(await first).toBe('error')
  const next = player.playTrack('new')
  const current = frame()
  respond(Response.json({ ownerKey: 'guest', items: [] }))
  await refresh
  expect(await stale).toBeNull()
  expect(await current.ncmProviderHandoff).toMatchObject({ ownerKey: 'guest' })
  ready(current)
  expect(await next).toBe('success')
  expect(fetch).toHaveBeenCalledTimes(1)
})

it('keeps clear effective while the shared frame is starting', async () => {
  const player = new FoliaPlayer(() => {}, undefined, false)
  const request = player.playTrack('cancel')
  player.clear()
  const engine = ready(frame())
  expect(await request).toBe('cancelled')
  expect(engine.playTrack).not.toHaveBeenCalled()
})

it('refreshes a failed provider lookup once on reconnect without starting playback', async () => {
  vi.mocked(fetch).mockRejectedValueOnce(new TypeError('offline'))
  const player = new FoliaPlayer(() => {}, undefined, false)
  await player.refreshProvidersAndScope(false)
  window.dispatchEvent(new Event('online'))
  window.dispatchEvent(new Event('online'))
  await vi.advanceTimersByTimeAsync(60_000)
  window.dispatchEvent(new Event('online'))
  expect(fetch).toHaveBeenCalledTimes(2)
  expect(frame()).toBeNull()
})

it('reopens ownership channels once on BFCache return and probes for a new owner', () => {
  const channels: Channel[] = []
  class Channel extends EventTarget {
    constructor(readonly name: string) {
      super()
      channels.push(this)
    }
    postMessage = vi.fn<(message: unknown) => void>()
    close = vi.fn<() => void>()
  }
  vi.stubGlobal('BroadcastChannel', Channel)
  const player = new FoliaPlayer(() => {}, undefined, false)
  const claim = () => new MessageEvent('message', { data: { kind: 'claim', tabId: 'other' } })
  channels[0]!.dispatchEvent(claim())
  expect(player.playingElsewhere).toBe(true)
  window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }))
  window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
  window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
  expect(channels).toHaveLength(4)
  expect(channels[2]!.postMessage).toHaveBeenCalledExactlyOnceWith({
    kind: 'probe',
    tabId: player.documentOwner,
  })
  expect(player.playingElsewhere).toBe(false)
  channels[2]!.dispatchEvent(claim())
  expect(player.playingElsewhere).toBe(true)
  expect(frame()).toBeNull()
})

it('plays on the first explicit retry, without a second click or a second entry request', async () => {
  const player = new FoliaPlayer(() => {}, undefined, false)
  const first = player.play()
  await vi.advanceTimersByTimeAsync(25_000)
  expect(await first).toBe('error')
  const retry = player.play()
  expect(player.play()).toBe(retry)
  const current = frame()
  let phase = 'idle'
  const playEntryPlaylist = vi.fn<FoliaPlayback['playEntryPlaylist']>(async (autoplay) => {
    phase = autoplay ? 'playing' : 'paused'
  })
  Object.assign(current, {
    ncmPlayback: {
      subscribe: () => () => {},
      view: () => ({ track: { id: phase === 'idle' ? '' : 'song' }, phase }),
      playEntryPlaylist,
    },
  })
  current.dispatchEvent(new Event('ncm:playback-ready'))
  await vi.advanceTimersByTimeAsync(0)
  expect(player.view().phase).toBe('playing')
  expect(await retry).toBe('playing')
  window.dispatchEvent(new Event('online'))
  await vi.advanceTimersByTimeAsync(60_000)
  expect(await player.play()).toBe('playing')
  expect(playEntryPlaylist).toHaveBeenCalledTimes(1)
  expect(fetch).not.toHaveBeenCalled()
  expect(frame()).toBe(current)
})

it('does not start delayed bootstrap playback after a BFCache trip', async () => {
  const player = new FoliaPlayer(() => {}, undefined, false)
  const boot = player.bootstrap(true)
  await vi.advanceTimersByTimeAsync(50)
  window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }))
  window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))
  await vi.advanceTimersByTimeAsync(100)
  expect(frame()).toBeNull()
  await boot
})

it('detects a loaded error document without waiting for the bridge timeout', async () => {
  const player = new FoliaPlayer(() => {}, undefined, false)
  const first = player.play()
  const failed = frame()
  expect(failed.contentDocument?.URL).toContain('/music')
  failed.dispatchEvent(new Event('load'))
  await vi.advanceTimersByTimeAsync(0)
  expect(frame()).toBeNull()
  expect(await first).toBe('error')

  // The Folia shell loads before the asynchronous playback bridge is ready.
  const retry = player.playTrack('retry')
  const recovered = frame()
  const config = recovered.contentDocument!.createElement('script')
  config.id = 'halo-music-config'
  recovered.contentDocument!.append(config)
  recovered.dispatchEvent(new Event('load'))
  expect(frame()).toBe(recovered)
  const engine = ready(recovered)
  expect(await retry).toBe('success')
  expect(engine.playTrack).toHaveBeenCalledOnce()
})

it.each([
  [503, 2],
  [403, 1],
  [429, 1],
])('rechecks only a transient provider response on reconnect (%i)', async (status, count) => {
  vi.mocked(fetch).mockResolvedValueOnce(new Response(null, { status }))
  const player = new FoliaPlayer(() => {}, undefined, false)
  await player.refreshProvidersAndScope(false)
  window.dispatchEvent(new Event('online'))
  await vi.advanceTimersByTimeAsync(0)
  expect(fetch).toHaveBeenCalledTimes(count)
  expect(frame()).toBeNull()
})

function ownershipFixture() {
  const channels: Channel[] = []
  class Channel extends EventTarget {
    constructor() {
      super()
      channels.push(this)
    }
    postMessage() {}
    close() {}
  }
  vi.stubGlobal('BroadcastChannel', Channel)
  const player = new FoliaPlayer(() => {}, undefined, false)
  const send = (kind: string, tabId: string, claimedAt?: number, seq = 1) =>
    channels[0]!.dispatchEvent(
      new MessageEvent('message', { data: { kind, tabId, claimedAt, seq } }),
    )
  return { player, send }
}

it('ignores the previous owner releasing after another page starts', () => {
  const { player, send } = ownershipFixture()
  send('claim', 'first')
  send('claim', 'next')
  send('release', 'first')
  expect(player.playingElsewhere).toBe(true)
  send('release', 'next')
  expect(player.playingElsewhere).toBe(false)
})

it.each(['host-first', 'peer-first'])(
  'matches the frame winner regardless of message order (%s)',
  (order) => {
    const { player, send } = ownershipFixture()
    const host = () => send('claim', player.documentOwner, 100)
    const peer = () => send('claim', 'a', 100)
    if (order === 'host-first') {
      host()
      peer()
    } else {
      peer()
      host()
    }
    expect(player.playingElsewhere).toBe(false)
    send('claim', 'z', 99, 20)
    expect(player.playingElsewhere).toBe(false)
    send('claim', 'b', 100, 2)
    expect(player.playingElsewhere).toBe(true)
    host()
    expect(player.playingElsewhere).toBe(true)
    send('release', 'b')
    send('claim', 'b', 100, 2)
    expect(player.playingElsewhere).toBe(false)
  },
)
