/*
 * 多音源音乐插件（v1.0.0, MIT）：文章插歌卡片渲染脚本。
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
  if (window.__haloMusicCard) return
  window.__haloMusicCard = true

  var me = document.currentScript || document.querySelector('script[data-music-card-api]')
  var NEW_API = (me && me.getAttribute('data-music-card-api')) || '/music/v1/cards/'
  var LEGACY_API = (me && me.getAttribute('data-legacy-card-api')) || '/music/card/'
  var KIND_LABEL = { track: '单曲', song: '单曲', playlist: '歌单', album: '专辑' }
  var LEGACY_ID_RE = /^\d{1,20}$/
  var REF_RE = /^[A-Za-z0-9_-]{8,683}$/
  var PREVIEW_MAX = 5
  var SVG_NS = 'http://www.w3.org/2000/svg'
  var cache = {}

  function fetchJson(url) {
    if (!cache[url]) {
      var p = fetch(url, {
        credentials: 'same-origin',
        headers: { Accept: 'application/json' },
      }).then(function (r) {
        return r.json().catch(function () { return null }).then(function (body) {
          if (r.ok && body && (body.id || body.ref)) return body
          var err = new Error('card ' + r.status)
          err.status = r.status
          throw err
        })
      })
      cache[url] = p
      p.catch(function (e) {
        if (!e || e.status !== 404) delete cache[url]
      })
    }
    return cache[url]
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
    clear(el)
    el.classList.remove('is-loading')
    el.classList.add('is-ready', 'ncm-card')
    el.setAttribute('data-music-card-state', 'ready')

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

    var targetPath = safePagePath(d.path) || safeHttpUrl(fallback.href) || '/music'
    var titleLink = h('a', 'ncm-card__title', d.title || fallback.label || d.id)
    titleLink.setAttribute('href', targetPath)
    meta.appendChild(titleLink)

    var subParts = []
    if (Array.isArray(d.artists) && d.artists.length > 0) subParts.push(d.artists.join(' / '))
    if (typeof d.trackCount === 'number' && d.trackCount > 0) subParts.push(d.trackCount + ' 首')
    if (typeof d.durationMs === 'number' && d.durationMs > 0) subParts.push(formatDuration(d.durationMs))
    if (subParts.length > 0) {
      meta.appendChild(h('div', 'ncm-card__sub', subParts.join(' · ')))
    }
    header.appendChild(meta)

    var action = h('button', 'ncm-card__play')
    action.setAttribute('type', 'button')
    action.setAttribute('aria-label', '播放 ' + (d.title || ''))
    action.appendChild(playIcon())
    action.addEventListener('click', function () {
      var mp = window.MusicPlayer
      if (mp && d.ref) {
        if (d.type === 'track' || d.type === 'song') {
          mp.playTrack(d.ref, {
            provider: d.provider,
            title: d.title,
            artist: Array.isArray(d.artists) ? d.artists.join(' / ') : '',
            coverUrl: cover,
            durationMs: d.durationMs,
            pagePath: targetPath,
          })
          return
        }
        if (Array.isArray(d.tracks) && d.tracks.length > 0) {
          mp.playQueue(d.tracks.map(function (t) {
            return {
              ref: t.ref,
              provider: d.provider,
              title: t.title,
              coverUrl: cover,
              durationMs: t.durationMs,
              pagePath: targetPath,
            }
          }), 0)
          return
        }
      }
      window.location.href = targetPath
    })
    header.appendChild(action)
    el.appendChild(header)

    if (Array.isArray(d.tracks) && d.tracks.length > 0) {
      var list = h('ol', 'ncm-card__tracks')
      d.tracks.slice(0, PREVIEW_MAX).forEach(function (t, i) {
        var li = h('li', 'ncm-card__track')
        li.appendChild(h('span', 'ncm-card__track-idx', String(i + 1)))
        li.appendChild(h('span', 'ncm-card__track-name', t.title || t.id))
        var dur = formatDuration(t.durationMs)
        if (dur) li.appendChild(h('span', 'ncm-card__track-dur', dur))
        if (t.ref) {
          li.style.cursor = 'pointer'
          li.addEventListener('click', function () {
            if (window.MusicPlayer) {
              window.MusicPlayer.playTrack(t.ref, {
                provider: d.provider,
                title: t.title,
                coverUrl: cover,
                durationMs: t.durationMs,
                pagePath: targetPath,
              })
            } else {
              window.location.href = targetPath
            }
          })
        }
        list.appendChild(li)
      })
      el.appendChild(list)
    }
  }

  function restoreFallback(el, fallback) {
    el.classList.remove('is-loading')
    el.classList.add('is-error')
    el.setAttribute('data-music-card-state', 'error')
    if (el.childNodes.length === 0 && fallback.nodes.length > 0) {
      fallback.nodes.forEach(function (n) { el.appendChild(n) })
    }
  }

  function processElement(el) {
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
      nodes: Array.prototype.slice.call(el.childNodes),
    }
    el.__haloMusicCardInit = true
    el.classList.add('is-loading')
    el.setAttribute('data-music-card-state', 'loading')
    fetchJson(url).then(
      function (data) { renderCard(el, data, fallback) },
      function () { restoreFallback(el, fallback) },
    )
  }

  function scan(root) {
    var nodes = (root || document).querySelectorAll('[data-music-card], [data-ncm-card]')
    for (var i = 0; i < nodes.length; i += 1) {
      processElement(nodes[i])
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { scan(document) }, { once: true })
  } else {
    scan(document)
  }
})()
