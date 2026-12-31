import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createMusicPlayer, FoliaPlayer } from '../../../frontstage/mini-player/foliaPlayer'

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

const activePlayers: FoliaPlayer[] = []

function bridge(engine: object) {
  vi.stubGlobal('BroadcastChannel', undefined)
  const playback = new FoliaPlayer(() => {})
  activePlayers.push(playback)
  const idle = playback.view()
  Object.assign(playback, { engine: { view: () => idle, ...engine } })
  return createMusicPlayer(playback, new Set())
}

function pendingPlayback() {
  let reject!: (error: Error) => void
  const promise = new Promise<void>((_, fail) => {
    reject = fail
  })
  return { promise, reject }
}

afterEach(() => {
  while (activePlayers.length > 0) activePlayers.pop()!.dispose()
  vi.unstubAllGlobals()
})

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
    page.doc.querySelector<HTMLButtonElement>('li button')!.click()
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
    page.doc.querySelector<HTMLButtonElement>('li button')!.click()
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

  it('reports a built-in playlist failure in place and retries the full playlist', async () => {
    const playPlaylist = vi.fn<PlayPlaylist>().mockRejectedValueOnce(new Error('offline'))
    const playQueue = vi.fn<PlayQueue>()
    const player = bridge({ playPlaylist, playQueue })
    const page = fixture(playlist, player)
    page.start()
    await page.ready()
    page.play()
    const status = page.doc.querySelector('[role=status]')!
    await vi.waitFor(() => expect(status.textContent).toContain('播放失败'))
    expect(player.getState().phase).toBe('error')
    expect(status.querySelector('a')!.getAttribute('href')).toBe(playlist.path)
    expect(page.win.location.href).toBe('/post')
    status.querySelector('button')!.click()
    await vi.waitFor(() => expect(playPlaylist).toHaveBeenCalledTimes(2))
    expect(status.textContent).toBe('')
    expect(playQueue).not.toHaveBeenCalled()
  })

  it.each([
    ['auth-required', '请登录并连接音源', '连接音源', '/uc/music?provider=netease'],
    ['unavailable', '该内容暂不可播放', '打开歌单', playlist.path],
    ['rate-limited', '请求过于频繁，请稍后重试', '打开歌单', playlist.path],
    ['network', '网络异常，请检查连接后重试', '打开歌单', playlist.path],
  ] as const)('uses the structured %s card reason without exposing an error message', async (reason, text, action, href) => {
    const page = fixture(playlist, {
      playPlaylist: vi.fn<() => Promise<string>>().mockResolvedValue('error'),
      getState: () => ({ failureReason: reason, message: 'upstream secret https://example.invalid' }),
    })
    page.start()
    await page.ready()
    page.play()
    const status = page.doc.querySelector('[role=status]')!
    await vi.waitFor(() => expect(status.textContent).toContain(text))
    expect(status.textContent).toContain(action)
    expect(status.textContent).not.toContain('upstream')
    expect(status.querySelector('a')!.getAttribute('href')).toBe(href)
  })

  it('settles superseded operations, engine aborts and failures without rejection', async () => {
    const pending = pendingPlayback()
    const playPlaylist = vi.fn<PlayPlaylist>(() => pending.promise)
    const player = bridge({
      playPlaylist,
      playTrack: vi.fn<PlayTrack>().mockRejectedValueOnce(new DOMException('', 'AbortError')),
      playQueue: vi.fn<PlayQueue>().mockRejectedValue(new Error('offline')),
    })
    const old = player.playPlaylist(playlist.ref)
    await vi.waitFor(() => expect(playPlaylist).toHaveBeenCalledOnce())
    expect(await player.playTrack('track0')).toBe('cancelled')
    pending.reject(new Error('late'))
    expect(await old).toBe('cancelled')
    expect(player.getState().phase).not.toBe('error')
    expect(await player.playQueue([])).toBe('error')
    expect(await player.playTrack('track1')).toBe('success')
  })

  it('keeps keyboard focus and native activation on named track buttons across scans', async () => {
    const playTrack = vi.fn<PlayTrack>()
    const page = fixture(playlist, { playTrack })
    page.start()
    await page.ready()
    page.load()
    page.doc.dispatchEvent(new CustomEvent('swup:page:view'))
    const row = page.doc.querySelector<HTMLButtonElement>('li button[type=button]')!
    expect(row.tabIndex).toBe(0)
    expect(row.getAttribute('aria-label')).toBe('歌曲 1')
    // createHTMLDocument has no browsing context, so move the card into the live document.
    const card = page.doc.querySelector('article')!
    document.body.append(card)
    try {
      row.focus()
      expect(document.activeElement).toBe(row)
      row.click()
      expect(playTrack).toHaveBeenCalledOnce()
    } finally {
      card.remove()
    }
  })

  it('retries only the selected track after a synchronous theme failure', async () => {
    const playTrack = vi.fn<PlayTrack>().mockImplementationOnce(() => {
      throw new Error('offline')
    })
    const page = fixture(playlist, { playTrack })
    page.start()
    await page.ready()
    page.doc.querySelector<HTMLButtonElement>('li:nth-child(2) button')!.click()
    const status = page.doc.querySelector('[role=status]')!
    status.querySelector('button')!.click()
    expect(playTrack.mock.calls.map(([ref]) => ref)).toEqual(['track1', 'track1'])
    expect(status.textContent).toBe('')
  })

  it('ignores late failures and aborts, but offers retry for a rejected theme command', async () => {
    const pending = pendingPlayback()
    const playPlaylist = vi.fn<PlayPlaylist>()
      .mockReturnValueOnce(pending.promise)
      .mockRejectedValueOnce(new DOMException('', 'AbortError'))
      .mockRejectedValueOnce(new Error('offline'))
    const playQueue = vi.fn<PlayQueue>()
    const page = fixture(playlist, { playPlaylist, playQueue })
    page.start()
    await page.ready()
    page.play()
    page.play()
    pending.reject(new Error('late'))
    await Promise.resolve()
    expect(page.doc.querySelector('[role=status]')!.textContent).toBe('')
    page.play()
    await vi.waitFor(() => expect(page.doc.body.textContent).toContain('重试'))
    expect(playQueue).not.toHaveBeenCalled()
    expect(page.win.location.href).toBe('/post')
  })

  it('keeps a regular playlist link without a player', async () => {
    const page = fixture()
    page.start()
    await page.ready()
    expect(page.doc.querySelector('a')!.getAttribute('href')).toBe(playlist.path)
    page.play()
    expect(page.win.location.href).toBe(playlist.path)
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
    await vi.waitFor(() => expect(page.doc.querySelectorAll('.ncm-card__play')).toHaveLength(2))
    expect(page.doc.querySelector('button')).toBe(first)
    page.doc.body.innerHTML = article('newtrack5678')
    view()
    page.load()
    view()
    await page.ready()
    expect(page.doc.querySelectorAll('.ncm-card__play')).toHaveLength(1)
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

  it('keeps external fallback link and avoids 404 /music routes when music page is disabled', async () => {
    const track = {
      ref: 'trackref1234',
      type: 'song',
      provider: 'netease',
      title: '测试歌曲',
      path: '/music/netease/track/186016',
    }
    const page = fixture(track)
    const marker = page.doc.createElement('script')
    marker.setAttribute('data-music-card-api', '/music/v1/cards/')
    marker.setAttribute('data-music-page-enabled', 'false')
    page.doc.head.append(marker)

    page.start(
      `<article><div data-music-card data-ref="${track.ref}"><a href="https://music.163.com/song?id=186016">测试歌曲</a></div></article>`,
    )
    await page.ready()

    const titleAnchor = page.doc.querySelector<HTMLAnchorElement>('a.ncm-card__title')!
    expect(titleAnchor.getAttribute('href')).toBe('https://music.163.com/song?id=186016')
    expect(titleAnchor.getAttribute('rel')).toBe('noopener noreferrer')
    page.play()
    expect(page.win.location.href).toBe('https://music.163.com/song?id=186016')
  })

  it('renders plain title and in-place unavailable feedback when disabled page has only internal link', async () => {
    const track = {
      ref: 'trackref1234',
      type: 'song',
      provider: 'netease',
      title: '测试歌曲',
      path: '/music/netease/track/186016',
    }
    const page = fixture(track)
    const marker = page.doc.createElement('script')
    marker.setAttribute('data-music-card-api', '/music/v1/cards/')
    marker.setAttribute('data-music-page-enabled', 'false')
    page.doc.head.append(marker)

    page.start()
    await page.ready()

    expect(page.doc.querySelector('a.ncm-card__title')).toBeNull()
    expect(page.doc.querySelector('span.ncm-card__title')?.textContent).toBe('测试歌曲')
    page.play()
    expect(page.win.location.href).toBe('/post')
    const status = page.doc.querySelector('[role=status]')!
    expect(status.textContent).toContain('该内容暂不可播放')
    expect(status.querySelector('a')).toBeNull()
  })

  it('replaces internal /music fallback anchors with plain text on failure when music page is disabled', async () => {
    const page = fixture()
    page.fetcher.mockResolvedValueOnce(Response.json({}, { status: 404 }))
    const marker = page.doc.createElement('script')
    marker.setAttribute('data-music-card-api', '/music/v1/cards/')
    marker.setAttribute('data-music-page-enabled', 'false')
    page.doc.head.append(marker)

    page.start()
    await vi.waitFor(() => expect(page.doc.querySelector('.is-error')).toBeTruthy())
    expect(page.doc.querySelector('a')).toBeNull()
    expect(page.doc.querySelector('span.ncm-card__title')?.textContent).toBe('歌单')
  })

  it('keeps external fallback anchor on failure with noopener noreferrer when music page is disabled', async () => {
    const page = fixture()
    page.fetcher.mockRejectedValueOnce(new Error('offline'))
    const marker = page.doc.createElement('script')
    marker.setAttribute('data-music-card-api', '/music/v1/cards/')
    marker.setAttribute('data-music-page-enabled', 'false')
    page.doc.head.append(marker)

    page.start(
      '<article><div data-music-card data-ref="abcdefgh1234"><a href="https://music.163.com/song?id=186016">晴天</a></div></article>',
    )
    await vi.waitFor(() => expect(page.doc.querySelector('.is-error')).toBeTruthy())
    const anchor = page.doc.querySelector<HTMLAnchorElement>('a')!
    expect(anchor.getAttribute('href')).toBe('https://music.163.com/song?id=186016')
    expect(anchor.getAttribute('rel')).toBe('noopener noreferrer')
  })
})
