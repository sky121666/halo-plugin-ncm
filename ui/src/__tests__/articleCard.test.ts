import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'

type PlayTrack = (ref: string, meta: object) => void
type PlayPlaylist = (ref: string, index: number) => Promise<void>
type PlayQueue = (tracks: object[], index: number) => void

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

function article(ref = playlist.ref) {
  return `<article><div data-music-card data-ref="${ref}"><a href="/music/r/${ref}">歌单</a></div></article>`
}

function fixture(data: object = playlist, player?: object) {
  // Each document owns its Swup listeners, script guard and response cache.
  const doc = document.implementation.createHTMLDocument()
  const win = { MusicPlayer: player, location: { href: '/post' } }
  const fetcher = vi.fn<(url: string) => Promise<Response>>(async (_url: string) =>
    Response.json(data),
  )
  const load = () => execute(win, doc, fetcher)
  const start = (html = article()) => {
    doc.body.innerHTML = html
    load()
    doc.dispatchEvent(new Event('DOMContentLoaded'))
  }
  const ready = () =>
    vi.waitFor(() => expect(doc.querySelector('[data-music-card-state="ready"]')).toBeTruthy())
  const play = () => doc.querySelector('button')!.click()
  return { doc, win, fetcher, load, start, ready, play }
}

describe('article card playback', () => {
  it('uses the full playlist even when the player loads after the 20-track preview', async () => {
    const page = fixture()
    page.start()
    await page.ready()
    const player = {
      playPlaylist: vi.fn<PlayPlaylist>(),
      playQueue: vi.fn<PlayQueue>(),
      playTrack: vi.fn<PlayTrack>(),
    }
    page.win.MusicPlayer = player
    page.play()
    expect(player.playPlaylist).toHaveBeenCalledWith(playlist.ref, 0)
    expect(player.playQueue).not.toHaveBeenCalled()
    expect(page.doc.body.textContent).not.toContain('仅播放预览')
    expect(page.doc.querySelectorAll('li')).toHaveLength(5)
    page.doc.querySelector('li')!.click()
    expect(player.playTrack).toHaveBeenCalledWith(
      'track0',
      expect.objectContaining({ title: '歌曲 1' }),
    )
  })

  it('can start a playlist without preview rows', async () => {
    const playPlaylist = vi.fn<PlayPlaylist>()
    const page = fixture({ ...playlist, tracks: [] }, { playPlaylist })
    page.start()
    await page.ready()
    page.play()
    expect(playPlaylist).toHaveBeenCalledWith(playlist.ref, 0)
  })

  it('labels the actual preview size for queue-only themes before clicking', async () => {
    const playQueue = vi.fn<PlayQueue>()
    const page = fixture(playlist, { playQueue })
    page.start()
    await page.ready()
    expect(page.doc.body.textContent).toContain('仅播放预览 20 首')
    expect(page.doc.querySelector('button')!.getAttribute('aria-label')).toContain(
      '仅播放预览 20 首',
    )
    page.play()
    expect(playQueue).toHaveBeenCalledWith(
      expect.arrayContaining([expect.objectContaining({ ref: 'track19' })]),
      0,
    )
    expect(playQueue.mock.calls[0]![0]).toHaveLength(20)
    page.doc.querySelector('li')!.click()
    expect(playQueue).toHaveBeenLastCalledWith([expect.objectContaining({ ref: 'track0' })], 0)
  })

  it('ignores a delayed playlist failure after Swup replaces the article', async () => {
    const playPlaylist = vi.fn<PlayPlaylist>().mockRejectedValue(new Error('offline'))
    const playQueue = vi.fn<PlayQueue>()
    const page = fixture(playlist, { playPlaylist, playQueue })
    page.start()
    await page.ready()
    page.play()
    page.doc.body.innerHTML = article('newtrack5678')
    page.doc.dispatchEvent(new CustomEvent('swup:page:view'))
    await page.ready()
    expect(playPlaylist).toHaveBeenCalledOnce()
    expect(playQueue).not.toHaveBeenCalled()
    expect(page.win.location.href).toBe('/post')
  })

  it('discloses a preview fallback if playlist playback rejects, then uses the link on queue failure', async () => {
    const playPlaylist = vi.fn<PlayPlaylist>().mockRejectedValue(new Error('unsupported'))
    const playQueue = vi.fn<PlayQueue>(() => {
      throw new Error('unavailable')
    })
    const page = fixture(playlist, { playPlaylist, playQueue })
    page.start()
    await page.ready()
    page.play()
    await vi.waitFor(() => expect(page.win.location.href).toBe(playlist.path))
    expect(playQueue).toHaveBeenCalledOnce()
    expect(page.doc.body.textContent).toContain('仅播放预览 20 首')
  })

  it('keeps legacy songs on playTrack and respects the legacy API prefix', async () => {
    const player = { playTrack: vi.fn<PlayTrack>(), playPlaylist: vi.fn<PlayPlaylist>() }
    const page = fixture({ ...playlist, type: 'song', artists: ['甲', '乙'] }, player)
    page.start(
      '<div data-ncm-card data-type="song" data-id="123"><a href="/music/song/123">歌曲</a></div>',
    )
    await page.ready()
    expect(page.fetcher.mock.calls[0]![0]).toBe('/music/card/song/123')
    page.play()
    expect(player.playTrack).toHaveBeenCalledWith(
      playlist.ref,
      expect.objectContaining({ artist: '甲 / 乙' }),
    )
    expect(player.playPlaylist).not.toHaveBeenCalled()
  })

  it('queues albums with tracks and opens the album path when there are none', async () => {
    const player = { playPlaylist: vi.fn<PlayPlaylist>(), playQueue: vi.fn<PlayQueue>() }
    const album = { ...playlist, type: 'album', trackCount: 20, path: '/music/netease/album/123' }
    const page = fixture(album, player)
    page.start()
    await page.ready()
    page.play()
    expect(player.playQueue).toHaveBeenCalledOnce()
    expect(page.doc.body.textContent).not.toContain('仅播放预览')
    const empty = fixture({ ...album, tracks: undefined }, player)
    empty.start()
    await empty.ready()
    empty.play()
    expect(empty.win.location.href).toBe(album.path)
    expect(player.playPlaylist).not.toHaveBeenCalled()
  })
})

describe('article card initialization', () => {
  it('scans on Swup and script reload independently, leaving existing cards intact', async () => {
    const page = fixture()
    const view = () => page.doc.dispatchEvent(new CustomEvent('swup:page:view'))
    page.start('')
    expect(page.fetcher).not.toHaveBeenCalled()
    page.doc.body.innerHTML = article()
    view()
    await page.ready()
    const first = page.doc.querySelector('button')
    page.doc.body.insertAdjacentHTML('beforeend', article('othertrack1234'))
    page.load()
    await vi.waitFor(() => expect(page.doc.querySelectorAll('button')).toHaveLength(2))
    expect(page.doc.querySelector('button')).toBe(first)
    page.doc.body.innerHTML = article('newtrack5678')
    view()
    page.load()
    view()
    await page.ready()
    expect(page.doc.querySelectorAll('button')).toHaveLength(1)
    expect(page.fetcher.mock.calls.map(([url]) => url)).toEqual([
      `/music/v1/cards/${playlist.ref}`,
      '/music/v1/cards/othertrack1234',
      '/music/v1/cards/newtrack5678',
    ])
  })

  it('preserves the original anchor on failure and retries a new element for the same ref', async () => {
    const page = fixture()
    page.fetcher.mockRejectedValueOnce(new Error('offline'))
    page.start()
    const anchor = page.doc.querySelector('a')
    await vi.waitFor(() => expect(page.doc.querySelector('.is-error')).toBeTruthy())
    page.load()
    expect(page.doc.querySelector('a')).toBe(anchor)
    expect(page.fetcher).toHaveBeenCalledOnce()
    page.doc.body.innerHTML = article()
    page.load()
    await page.ready()
    page.play()
    expect(page.win.location.href).toBe(playlist.path)
    expect(page.fetcher).toHaveBeenCalledTimes(2)
  })

  it.each([200, 404])(
    'discards a previous article response (%i) after navigation',
    async (status) => {
      const page = fixture()
      page.fetcher.mockResolvedValueOnce(Response.json(playlist, { status }))
      page.start(article() + article())
      await vi.waitFor(() =>
        expect(page.doc.querySelectorAll(status === 200 ? '.is-ready' : '.is-error')).toHaveLength(
          2,
        ),
      )
      expect(page.fetcher).toHaveBeenCalledOnce()
      page.fetcher.mockResolvedValueOnce(Response.json({ ...playlist, title: '更新后的歌单' }))
      page.doc.body.innerHTML = article()
      page.doc.dispatchEvent(new CustomEvent('swup:page:view'))
      await vi.waitFor(() => expect(page.doc.body.textContent).toContain('更新后的歌单'))
      expect(page.fetcher).toHaveBeenCalledTimes(2)
    },
  )

  it('keeps the original link if malformed preview data prevents rendering', async () => {
    const page = fixture({ ...playlist, tracks: [null] })
    page.start()
    const anchor = page.doc.querySelector('a')
    await vi.waitFor(() => expect(page.doc.querySelector('.is-error')).toBeTruthy())
    expect(page.doc.querySelector('a')).toBe(anchor)
    expect(page.doc.querySelector('button')).toBeNull()
  })
})
