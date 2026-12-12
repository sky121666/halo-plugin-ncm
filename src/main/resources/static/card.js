/*
 * 网抑云插件（v1.0.0, MIT）：文章插歌卡片渲染脚本。
 *
 * 同时兼容：
 *   1. 新版多源卡片：<div class="music-card" data-music-card data-ref="Base64URL" data-provider="..."><a href="...">标题</a></div>
 *      -> GET /music/v1/cards/{ref}
 *   2. 旧版 v0.1.1 卡片（只读兼容，固定 netease）：<div class="ncm-card" data-ncm-card data-type="song|playlist|album" data-id="数字ID"><a href="...">标题</a></div>
 *      -> GET /music/card/{type}/{id}
 *
 * 无 JS、RSS 或卸载插件时保留原始 <a> 链接；全部 DOM 仅使用 textContent / setAttribute，零 innerHTML。
 */
;(function () {
  'use strict'
  if (typeof window.__haloMusicCard === 'function') {
    window.__haloMusicCard()
    return
  }

  var me = document.currentScript || document.querySelector('script[data-music-card-api]')
  var NEW_API = (me && me.getAttribute('data-music-card-api')) || '/music/v1/cards/'
  var LEGACY_API = (me && me.getAttribute('data-legacy-card-api')) || '/music/card/'
  var KIND_LABEL = { track: '单曲', song: '单曲', playlist: '歌单', album: '专辑' }
  var LEGACY_ID_RE = /^\d{1,20}$/
  var REF_RE = /^[A-Za-z0-9_-]{8,683}$/
  var PREVIEW_MAX = 5
  var SVG_NS = 'http://www.w3.org/2000/svg'

  // 同一次扫描内共享请求，后续文章交给浏览器按响应缓存策略重新取数。
  function fetchJson(url, requests) {
    if (!requests.has(url)) {
      var request = fetch(url, {
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
      }).then(async function (response) {
        if (!response.ok) throw new Error('card ' + response.status)
        var body = await response.json()
        if (!body || (!body.id && !body.ref)) throw new Error('Invalid card')
        return body
      })
      requests.set(url, request)
    }
    return requests.get(url)
  }

  function h(tag, cls, text) {
    var el = document.createElement(tag)
    if (cls) el.className = cls
    if (text != null && text !== '') el.textContent = String(text)
    return el
  }

  function playIcon() {
    var svg = document.createElementNS(SVG_NS, 'svg')
    svg.setAttribute('viewBox', '0 0 24 24')
    svg.setAttribute('aria-hidden', 'true')
    var path = document.createElementNS(SVG_NS, 'path')
    path.setAttribute('d', 'M8 5v14l11-7z')
    svg.appendChild(path)
    return svg
  }

  function safeHttpUrl(u) {
    return typeof u === 'string' && (/^https?:\/\//i.test(u) || u.indexOf('/music/v1/media/') === 0) ? u : ''
  }

  function safePagePath(u) {
    return typeof u === 'string' && /^\/music\/[A-Za-z0-9_/-]{1,720}$/.test(u) ? u : ''
  }

  function clear(el) {
    while (el.firstChild) el.removeChild(el.firstChild)
  }

  function formatDuration(ms) {
    if (typeof ms !== 'number' || !isFinite(ms) || ms <= 0) return ''
    var s = Math.floor(ms / 1000)
    var m = Math.floor(s / 60)
    var r = s % 60
    return m + ':' + (r < 10 ? '0' : '') + r
  }

  function renderCard(el, d, fallback) {
    var header = h('div', 'ncm-card__head')
    var cover = safeHttpUrl(d.coverUrl)
    if (cover) {
      var img = h('img', 'ncm-card__cover')
      img.setAttribute('src', cover)
      img.setAttribute('alt', d.title || '')
      img.setAttribute('loading', 'lazy')
      header.appendChild(img)
    }

    var meta = h('div', 'ncm-card__meta')
    var badgeRow = h('div', 'ncm-card__badges')
    var kindText = KIND_LABEL[d.type] || '音乐'
    var providerText = d.provider ? String(d.provider).toUpperCase() : 'NETEASE'
    badgeRow.appendChild(h('span', 'ncm-card__badge', providerText + ' · ' + kindText))
    meta.appendChild(badgeRow)

    var targetPath = safePagePath(d.path) || safePagePath(fallback.href) || safeHttpUrl(fallback.href) || '/music'
    var titleLink = h('a', 'ncm-card__title', d.title || fallback.label || d.id)
    titleLink.setAttribute('href', targetPath)
    meta.appendChild(titleLink)

    var subParts = []
    if (Array.isArray(d.artists) && d.artists.length > 0) subParts.push(d.artists.join(' / '))
    if (typeof d.trackCount === 'number' && d.trackCount > 0) subParts.push(d.trackCount + ' 首')
    if (typeof d.durationMs === 'number' && d.durationMs > 0) subParts.push(formatDuration(d.durationMs))
    var sub = h('div', 'ncm-card__sub')
    meta.appendChild(sub)
    header.appendChild(meta)

    var tracks = Array.isArray(d.tracks) ? d.tracks : []
    var isTrack = d.type === 'track' || d.type === 'song'
    var action = h('button', 'ncm-card__play')
    action.setAttribute('type', 'button')
    action.appendChild(playIcon())

    function canPlayPlaylist(mp) {
      return d.type === 'playlist' && d.ref && mp && typeof mp.playPlaylist === 'function'
    }

    function updateLabel(queueOnly) {
      var preview = queueOnly && !isTrack && tracks.length && (!d.trackCount || d.trackCount > tracks.length)
      var note = preview ? '仅播放预览 ' + tracks.length + ' 首' : ''
      sub.textContent = (note ? subParts.concat(note) : subParts).join(' · ')
      sub.hidden = !sub.textContent
      action.setAttribute('aria-label', (note || '播放') + ' ' + (d.title || ''))
    }

    function canFallback(error) {
      return el.isConnected && (!error || error.name !== 'AbortError')
    }

    function openPage(error) {
      if (canFallback(error)) window.location.href = targetPath
    }

    function trackMeta(t) {
      var item = {
        provider: d.provider,
        title: t.title,
        coverUrl: cover,
        durationMs: t.durationMs,
        pagePath: targetPath,
      }
      if (t === d) item.artist = Array.isArray(d.artists) ? d.artists.join(' / ') : ''
      return item
    }

    function queueItem(t) {
      var item = trackMeta(t)
      item.ref = t.ref
      return item
    }

    async function playTrack(t) {
      var mp = window.MusicPlayer
      if (!mp || !t.ref) return openPage()
      try {
        if (typeof mp.playTrack === 'function') await mp.playTrack(t.ref, trackMeta(t))
        else if (typeof mp.playQueue === 'function') await mp.playQueue([queueItem(t)], 0)
        else openPage()
      } catch (error) {
        openPage(error)
      }
    }

    // 主题播放器可能晚于卡片注入，点击时重新判断能力。
    var player = window.MusicPlayer
    updateLabel(player && typeof player.playQueue === 'function' && !canPlayPlaylist(player))
    action.addEventListener('click', async function () {
      if (isTrack) return playTrack(d)
      var mp = window.MusicPlayer
      if (!mp || !d.ref) return openPage()
      if (canPlayPlaylist(mp)) {
        updateLabel(false)
        try {
          await mp.playPlaylist(d.ref, 0)
          return
        } catch (error) {
          if (!canFallback(error)) return
        }
      }
      if (!tracks.length || typeof mp.playQueue !== 'function') return openPage()
      updateLabel(true)
      try {
        await mp.playQueue(tracks.map(queueItem), 0)
      } catch (error) {
        openPage(error)
      }
    })
    header.appendChild(action)

    var list
    if (tracks.length > 0) {
      list = h('ol', 'ncm-card__tracks')
      tracks.slice(0, PREVIEW_MAX).forEach(function (t, i) {
        var li = h('li', 'ncm-card__track')
        li.appendChild(h('span', 'ncm-card__track-idx', String(i + 1)))
        li.appendChild(h('span', 'ncm-card__track-name', t.title || t.id))
        var dur = formatDuration(t.durationMs)
        if (dur) li.appendChild(h('span', 'ncm-card__track-dur', dur))
        if (t.ref) {
          li.style.cursor = 'pointer'
          li.addEventListener('click', function () { playTrack(t) })
        }
        list.appendChild(li)
      })
    }

    // 取数和构建都成功后再替换文章原有链接。
    clear(el)
    el.appendChild(header)
    if (list) el.appendChild(list)
    el.classList.remove('is-loading')
    el.classList.add('is-ready', 'ncm-card')
    el.setAttribute('data-music-card-state', 'ready')
  }

  async function processElement(el, requests) {
    if (el.__haloMusicCardInit) return
    var isNew = el.hasAttribute('data-music-card')
    var url = ''
    if (isNew) {
      var ref = (el.getAttribute('data-ref') || '').trim()
      if (!REF_RE.test(ref)) return
      url = NEW_API + encodeURIComponent(ref)
    } else if (el.hasAttribute('data-ncm-card')) {
      var type = (el.getAttribute('data-type') || '').trim()
      var id = (el.getAttribute('data-id') || '').trim()
      if (!KIND_LABEL.hasOwnProperty(type) || !LEGACY_ID_RE.test(id)) return
      url = LEGACY_API + type + '/' + id
    } else {
      return
    }
    var anchor = el.querySelector('a[href]')
    var fallback = {
      href: anchor ? anchor.getAttribute('href') : '',
      label: anchor ? (anchor.textContent || '').trim() : '',
    }
    el.__haloMusicCardInit = true
    el.classList.add('is-loading')
    el.setAttribute('data-music-card-state', 'loading')
    try {
      renderCard(el, await fetchJson(url, requests), fallback)
    } catch (_) {
      el.classList.remove('is-loading')
      el.classList.add('is-error')
      el.setAttribute('data-music-card-state', 'error')
    }
  }

  function scan() {
    var requests = new Map()
    var nodes = document.querySelectorAll('[data-music-card], [data-ncm-card]')
    for (var i = 0; i < nodes.length; i += 1) {
      processElement(nodes[i], requests)
    }
  }

  window.__haloMusicCard = scan
  document.addEventListener('swup:page:view', scan)
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', scan, { once: true })
  } else {
    scan()
  }
})()
