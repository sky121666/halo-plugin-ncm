// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FoliaPlayer } from '../../../frontstage/mini-player/foliaPlayer'

const handoffKey = 'ncmProviderHandoff'
const frameSelector = 'iframe[data-ncm-folia-frame]'

function engineStub() {
  return {
    view: () => ({
      track: { id: '', title: '', artist: '' },
      size: 0,
      index: 0,
      position: 0,
      duration: 0,
      phase: 'idle' as const,
      trial: false,
      note: '',
    }),
    subscribe: () => () => {},
    restoreSharedSession: async () => false,
    playEntryPlaylist: async () => 'empty' as const,
    resume: async () => {},
    toggle: () => {},
    pause: () => {},
    step: () => {},
    seek: () => {},
    clear: () => {},
    playTrack: async () => 'success' as const,
    playQueue: async () => 'success' as const,
    playPlaylist: async () => 'success' as const,
    playEntry: async () => 'empty' as const,
    openLyrics: () => {},
    navigateToRoute: () => {},
  }
}

async function openFrame(playback: FoliaPlayer): Promise<HTMLIFrameElement> {
  const opening = (playback as unknown as { ready(): Promise<unknown> }).ready()
  const frame = document.querySelector<HTMLIFrameElement>(frameSelector)!
  ;(frame as unknown as { ncmPlayback: unknown }).ncmPlayback = engineStub()
  frame.dispatchEvent(new Event('ncm:playback-ready'))
  await opening
  return frame
}

function provider(owner: string, id = 'netease') {
  return {
    id,
    displayName: id,
    enabled: true,
    playbackSurface: 'audio',
    effective: { ownerKey: owner, bindingId: null, authzEpoch: 0, serverId: null },
  }
}

const activePlayers: FoliaPlayer[] = []

function createPlayer() {
  const player = new FoliaPlayer(() => {}, undefined, false)
  activePlayers.push(player)
  return player
}

beforeEach(() => {
  vi.stubGlobal('BroadcastChannel', undefined)
  vi.stubGlobal('localStorage', { getItem: () => null, setItem: vi.fn<Storage['setItem']>() })
  sessionStorage.clear()
})
afterEach(() => {
  while (activePlayers.length > 0) activePlayers.pop()!.dispose()
  document.querySelector('dialog[data-ncm-folia-view]')?.remove()
  vi.unstubAllGlobals()
})

describe('mini-player provider handoff', () => {
  it('attaches the latest owned reply to the frame it creates', async () => {
    vi.stubGlobal('fetch', async () =>
      Response.json({
        ownerKey: 'listener',
        items: [provider('listener')],
      }),
    )
    const playback = createPlayer()
    await playback.refreshProvidersAndScope(false)

    const frame = await openFrame(playback)
    const handoff = (frame as unknown as Record<string, unknown>)[handoffKey] as Record<
      string,
      unknown
    >
    expect(handoff.v).toBe(1)
    expect(handoff.ownerKey).toBe('listener')
    expect((handoff.items as unknown[]).length).toBe(1)
    expect(Number(handoff.exp)).toBeGreaterThan(Date.now())
  })

  it('invalidates an attached reply even when the next refresh fails', async () => {
    vi.stubGlobal('fetch', async () => Response.json({ ownerKey: 'listener', items: [] }))
    const player = new FoliaPlayer(() => {}, undefined, false)
    await player.refreshProvidersAndScope(false)
    const frame = await openFrame(player)
    const claim = (frame as unknown as Record<string, { isCurrent(): boolean }>)[handoffKey]
    expect(claim?.isCurrent()).toBe(true)
    vi.stubGlobal('fetch', async () => new Response(null, { status: 503 }))
    await player.refreshProvidersAndScope(true)
    expect(claim?.isCurrent()).toBe(false)
  })

  it.each([
    { items: [] },
    { ownerKey: 'listener' },
    { ownerKey: 'listener', items: [provider('other')] },
  ])('does not hand off incomplete or inconsistent provider data', async (response) => {
    vi.stubGlobal('fetch', async () => Response.json(response))
    const player = new FoliaPlayer(() => {}, undefined, false)
    await player.refreshProvidersAndScope(false)
    expect(handoffKey in (await openFrame(player))).toBe(false)
  })

  it('does not hand off after the player state was cleared', async () => {
    vi.stubGlobal('fetch', async () =>
      Response.json({ ownerKey: 'listener', items: [provider('listener')] }),
    )
    const playback = createPlayer()
    await playback.refreshProvidersAndScope(false)
    playback.clear()

    const frame = await openFrame(playback)
    expect(handoffKey in (frame as unknown as Record<string, unknown>)).toBe(false)
  })

  it('ignores a late reply that a newer refresh already superseded', async () => {
    let resolveFirst!: (response: Response) => void
    let resolveSecond!: (response: Response) => void
    const responses = [
      new Promise<Response>((done) => {
        resolveFirst = done
      }),
      new Promise<Response>((done) => {
        resolveSecond = done
      }),
    ]
    vi.stubGlobal('fetch', () => responses.shift()!)
    const playback = createPlayer()
    const first = playback.refreshProvidersAndScope(false)
    const second = playback.refreshProvidersAndScope(false)

    resolveSecond(Response.json({ ownerKey: 'listener', items: [provider('listener', 'fresh')] }))
    await second
    resolveFirst(Response.json({ ownerKey: 'listener', items: [provider('listener', 'late')] }))
    await first

    const frame = await openFrame(playback)
    const handoff = (frame as unknown as Record<string, unknown>)[handoffKey] as {
      items: Array<{ id: string }>
    }
    expect(handoff.items.map((item) => item.id)).toEqual(['fresh'])
  })
})
