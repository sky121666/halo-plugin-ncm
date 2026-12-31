// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createMusicPlayer,
  createThemePlayer,
  FoliaPlayer,
} from '../../../frontstage/mini-player/foliaPlayer'

const key = 'halo_music_shared_playback_v1'
const track = { ref: 'AQEHbmV0ZWFzZQAAAzEyMw', title: 'First', durationMs: 120000 }
const cloud = { ...track, ref: 'AQgHbmV0ZWFzZQAAAzEyMw', title: 'Cloud' }
const activePlayers: FoliaPlayer[] = []

function seed(queue: unknown[], index = 1, resumeEnabled = true) {
  sessionStorage.setItem(
    key,
    JSON.stringify({
      source: 'folia',
      version: 1,
      scopeTag: 'listener__netease%3Doriginal%3A1%3A-',
      savedAt: Date.now(),
      queue,
      index,
      positionSec: 37,
      playing: false,
      volume: 0.37,
      loopMode: 'one',
    }),
  )
  const player = new FoliaPlayer(() => {}, undefined, resumeEnabled)
  activePlayers.push(player)
  return player
}

beforeEach(() => {
  vi.stubGlobal('BroadcastChannel', undefined)
  vi.stubGlobal('localStorage', { getItem: () => null, setItem: vi.fn<Storage['setItem']>() })
})
afterEach(() => {
  while (activePlayers.length > 0) activePlayers.pop()!.dispose()
  sessionStorage.removeItem(key)
  vi.unstubAllGlobals()
})

describe('mini-player session preview', () => {
  it('ignores a paused queue immediately when cross-page resume is disabled', async () => {
    const playback = seed([track], 0, false)
    const idle = playback.view()
    expect(playback.hasTrack).toBe(false)
    expect(playback.savedQueue).toBeUndefined()
    const playEntryPlaylist = vi.fn<(autoplay: boolean, signal: AbortSignal) => void>()
    const restoreSharedSession = vi.fn<(autoplay: boolean, signal: AbortSignal) => boolean>()
    Object.assign(playback, {
      engine: { view: () => idle, playEntryPlaylist, restoreSharedSession },
    })
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => Response.json({ items: [] })),
    )
    await playback.bootstrap(true)
    expect(playEntryPlaylist).toHaveBeenCalledWith(true, expect.any(AbortSignal))
    await playback.prepare()
    expect(playEntryPlaylist).toHaveBeenLastCalledWith(false, expect.any(AbortSignal))
    expect(restoreSharedSession).not.toHaveBeenCalled()
  })

  it('reports saved settings before the frame loads without advertising unavailable controls', () => {
    const playback = seed([track], 0)
    const player = createMusicPlayer(playback, new Set())
    const theme = createThemePlayer(playback, new Set())
    expect(player.getState()).toMatchObject({ volume: 0.37, loopMode: 'one' })
    expect(theme.getSnapshot()).toMatchObject({
      volume: 0.37,
      loopMode: 'one',
      canSetVolume: false,
      canSetLoopMode: false,
      canSeek: false,
    })
    expect(document.querySelector('iframe')).toBeNull()
    playback.clear()
    expect(player.getState()).toMatchObject({ volume: 0.85, loopMode: 'all' })
  })

  it('does not expose unverified personal settings', () => {
    const playback = seed([cloud], 0)
    const player = createMusicPlayer(playback, new Set())
    expect(player.getState()).toMatchObject({ volume: 0.85, loopMode: 'all' })
  })

  it('keeps the selected copy and time until the frame supplies a real track', () => {
    const playback = seed([track, { ...track, title: 'Second' }])
    const api = createMusicPlayer(playback, new Set())
    let live = {
      track: { id: '', title: '', artist: '' },
      phase: 'idle',
      index: 0,
      size: 0,
      position: 0,
    }
    Object.assign(playback, { engine: { view: () => live } })
    expect(api.getState()).toMatchObject({
      index: 1,
      current: { title: 'Second' },
      positionSec: 37,
      phase: 'paused',
    })
    live = {
      track: { id: track.ref, title: 'First', artist: '' },
      phase: 'playing',
      index: 0,
      size: 2,
      position: 0,
    }
    expect(api.getState()).toMatchObject({ index: 0, positionSec: 0, phase: 'playing' })
  })

  it.each(['original', 'replacement'])(
    'checks legacy cloud previews against binding %s',
    async (bindingId) => {
      const playback = seed([track, cloud])
      expect(playback.hasTrack).toBe(false)
      vi.stubGlobal(
        'fetch',
        vi.fn(async () =>
          Response.json({
            ownerKey: 'listener',
            items: [{ id: 'netease', enabled: true, effective: { bindingId, authzEpoch: 1 } }],
          }),
        ),
      )
      await playback.refreshProvidersAndScope(false)
      const sameBinding = bindingId === 'original'
      expect(playback.hasTrack).toBe(sameBinding)
      expect(playback.view()).toMatchObject(
        sameBinding
          ? { index: 1, position: 37, track: { id: cloud.ref } }
          : { size: 0, position: 0 },
      )
      expect(sessionStorage.getItem(key) !== null).toBe(sameBinding)
    },
  )

  it('does not shift the selected index by filtering a malformed queue', () => {
    expect(seed([null, track, track]).hasTrack).toBe(false)
  })
})
