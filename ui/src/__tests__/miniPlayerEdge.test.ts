// @vitest-environment jsdom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createThemePlayer, FoliaPlayer } from '../../../frontstage/mini-player/foliaPlayer'

const script = readFileSync(
  resolve(import.meta.dirname, '../../../src/main/resources/static/card.js'),
  'utf8',
)
const execute = new Function('window', 'document', 'fetch', script)

const playlist = {
  ref: 'abcdefgh1234',
  type: 'playlist',
  provider: 'netease',
  title: '歌单',
  path: '/music/r/abcdefgh1234',
  trackCount: 224,
  tracks: Array.from({ length: 20 }, (_, i) => ({ ref: `track${i}`, title: `歌曲 ${i + 1}` })),
}

function cardPage(
  player: unknown,
  fetcher = vi.fn<() => Promise<Response>>(async () => Response.json(playlist)),
) {
  const doc = document.implementation.createHTMLDocument()
  const win = { MusicPlayer: player, location: { href: '/post' } }
  const load = () => execute(win, doc, fetcher)
  const start = (
    html = `<div data-music-card data-ref="${playlist.ref}"><a href="/music/r/${playlist.ref}">歌单</a></div>`,
  ) => {
    doc.body.innerHTML = html
    load()
    doc.dispatchEvent(new Event('DOMContentLoaded'))
  }
  const ready = () =>
    vi.waitFor(() => expect(doc.querySelector('[data-music-card-state="ready"]')).toBeTruthy())
  return { doc, win, load, start, ready, play: () => doc.querySelector('button')!.click() }
}

function engineStub(overrides: Record<string, unknown> = {}) {
  return {
    view: () => ({
      track: { id: 'song' },
      size: 2,
      index: 0,
      position: 0,
      duration: 100,
      phase: 'paused' as const,
      trial: false,
      note: '',
    }),
    subscribe: () => () => {},
    resume: async () => {},
    toggle: () => {},
    pause: () => {},
    step: () => {},
    seek: () => {},
    clear: () => {},
    playTrack: async () => {},
    playQueue: async () => {},
    playPlaylist: async () => {},
    playEntryPlaylist: async () => {},
    restoreSharedSession: async () => false,
    openLyrics: () => {},
    navigateToRoute: () => {},
    ...overrides,
  }
}

const activePlayers: FoliaPlayer[] = []

function createPlayer() {
  const player = new FoliaPlayer(() => {})
  activePlayers.push(player)
  return player
}

beforeEach(() => {
  vi.stubGlobal('BroadcastChannel', undefined)
})
afterEach(() => {
  while (activePlayers.length > 0) activePlayers.pop()!.dispose()
  document.querySelector('dialog[data-ncm-folia-view]')?.remove()
  vi.unstubAllGlobals()
})

describe('article card edge probes', () => {
  it('does not show a late failure after a second, successful click', async () => {
    let failFirst!: (value: string) => void
    const first = new Promise<string>((done) => {
      failFirst = done
    })
    const playPlaylist = vi
      .fn<() => Promise<string>>()
      .mockReturnValueOnce(first)
      .mockResolvedValueOnce('success')
    const page = cardPage({ playPlaylist, getState: () => ({ failureReason: 'network' }) })
    page.start()
    await page.ready()
    page.play()
    page.play()
    failFirst('error')
    await Promise.resolve()
    await Promise.resolve()
    expect(page.doc.querySelector('[role=status]')!.textContent).toBe('')
  })

  it('tolerates a player whose getState throws while reporting a failure', async () => {
    const playPlaylist = vi.fn<() => Promise<string>>(async () => 'error')
    const page = cardPage({
      playPlaylist,
      getState: () => {
        throw new Error('boom')
      },
    })
    page.start()
    await page.ready()
    page.play()
    const status = page.doc.querySelector('[role=status]')!
    await vi.waitFor(() => expect(status.textContent).toContain('播放失败'))
    expect(status.textContent).toContain('重试')
  })
})

describe('theme bridge edge probes', () => {
  it('getSnapshot and subscribe stay safe when cleared with no engine', () => {
    const playback = createPlayer()
    const views = new Set<() => void>()
    const theme = createThemePlayer(playback, views)
    playback.clear()
    const snap = theme.getSnapshot()
    expect(snap.phase).toBe('idle')
    expect(snap.track.id).toBe('')
    expect(theme.getQueue()).toEqual([])
    const received: unknown[] = []
    const unsubscribe = theme.subscribe((s) => received.push(s))
    expect(received).toHaveLength(1)
    unsubscribe()
    expect(views.size).toBe(0)
  })

  it('step and playAt enforce bounds and forward valid calls', async () => {
    const playback = createPlayer()
    const views = new Set<() => void>()
    const playAt = vi.fn<(i: number) => boolean>((i) => i === 0)
    const step = vi.fn<(dir: -1 | 1) => void>()
    Object.assign(playback, {
      engine: engineStub({
        step,
        controls: {
          getQueue: () => [],
          getSettings: () => ({ canPlayAt: true }),
          playAt,
          setVolume: () => true,
          setLoopMode: () => true,
          setLiked: async () => {},
        },
      }),
    })
    const theme = createThemePlayer(playback, views)
    expect(theme.playAt(-1)).toBe(false)
    expect(theme.playAt(999)).toBe(false)
    expect(theme.playAt(0)).toBe(true)
    expect(playAt).toHaveBeenCalledTimes(3)
    await theme.step(1)
    expect(step).toHaveBeenCalledExactlyOnceWith(1)
  })
})
