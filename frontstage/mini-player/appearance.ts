/**
 * Site light/dark appearance detector and cross-tab broadcaster (MIT).
 *
 * Loaded with `data-ncm-appearance-source` whenever the `/music` page is enabled so:
 * 1. `/music` (Folia) can follow the blog's active light/dark scheme in real time.
 * 2. v0.1.x themes (such as `theme-sky-blog-1`) can detect music page availability.
 */

export type ResolvedScheme = 'light' | 'dark'

export const SITE_SCHEME_STORAGE_KEY = 'halo_music_site_scheme_v1'
export const SITE_SCHEME_CHANNEL = 'halo-music-site-scheme-v1'

let sawDarkClass = false

function parseSchemeToken(raw?: string | null): ResolvedScheme | null {
  if (!raw) return null
  const val = raw.trim().toLowerCase()
  if (val === 'light') return 'light'
  if (val === 'dark') return 'dark'
  if (val === 'light dark' || val === 'dark light' || val === 'auto' || val === 'system') {
    return null
  }
  return null
}

function classScheme(el: Element | null): ResolvedScheme | null {
  if (!el) return null
  const cl = el.classList
  if (cl.contains('dark') || cl.contains('color-scheme-dark')) {
    sawDarkClass = true
    return 'dark'
  }
  if (cl.contains('light') || cl.contains('color-scheme-light')) {
    return 'light'
  }
  for (const name of Array.from(cl)) {
    if (name.startsWith('color-scheme-')) {
      const token = parseSchemeToken(name.slice('color-scheme-'.length))
      if (token) return token
    }
  }
  return null
}

function isThemePreview(): boolean {
  try {
    const params = new URLSearchParams(window.location.search)
    return params.has('preview-theme') || params.has('theme-preview')
  } catch {
    return false
  }
}

/**
 * 6-level appearance resolution compatible with Halo themes & v0.1.1 contract:
 * 1. `--ncm-player-color-scheme` CSS var on mount element / root
 * 2. `data-color-scheme` on `<html>` or `<body>`
 * 3. `color-scheme-*`, `.light`, `.dark` classes on `<html>` or `<body>`
 * 4. Legacy `data-theme="light|dark"` on `<html>` or `<body>`
 * 5. Inherited CSS `color-scheme` on mount element / root
 * 6. `.dark` removal history → `light`, else `prefers-color-scheme`
 */
export function detectSiteScheme(mountEl?: Element | null): ResolvedScheme {
  if (typeof document === 'undefined' || typeof window === 'undefined') return 'dark'
  const root = document.documentElement
  const body = document.body

  // 1. Custom CSS variable override
  for (const el of [mountEl, body, root]) {
    if (!el) continue
    try {
      const v = parseSchemeToken(getComputedStyle(el).getPropertyValue('--ncm-player-color-scheme'))
      if (v) return v
    } catch {
      // ignore detached element
    }
  }

  // 2. data-color-scheme attribute
  for (const el of [root, body]) {
    if (!el) continue
    const attr = el.getAttribute('data-color-scheme')
    if (attr) {
      const token = parseSchemeToken(attr)
      if (token) return token
      if (attr.trim().toLowerCase() === 'auto' || attr.trim().toLowerCase() === 'system') {
        return window.matchMedia?.('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'
      }
    }
  }

  // 3. Classes (.dark / .light / color-scheme-*)
  const fromClass = classScheme(root) ?? classScheme(body)
  if (fromClass) return fromClass

  // 4. Legacy data-theme attribute
  for (const el of [root, body]) {
    if (!el) continue
    const token = parseSchemeToken(el.getAttribute('data-theme'))
    if (token) return token
  }

  // 5. Inherited CSS color-scheme
  for (const el of [mountEl, body, root]) {
    if (!el) continue
    try {
      const token = parseSchemeToken(getComputedStyle(el).colorScheme)
      if (token) return token
    } catch {
      // ignore
    }
  }

  // 6. Removed .dark class fallback or OS media preference
  if (sawDarkClass) return 'light'
  return window.matchMedia?.('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'
}

export function publishSiteScheme(scheme: ResolvedScheme): void {
  if (typeof window === 'undefined' || isThemePreview()) return
  const payload = { scheme, updatedAt: Date.now() }
  try {
    const prevRaw = window.localStorage.getItem(SITE_SCHEME_STORAGE_KEY)
    if (prevRaw) {
      const prev = JSON.parse(prevRaw) as { scheme?: string }
      if (prev.scheme === scheme) return
    }
    window.localStorage.setItem(SITE_SCHEME_STORAGE_KEY, JSON.stringify(payload))
  } catch {
    // ignore restricted storage
  }
  try {
    if (typeof BroadcastChannel !== 'undefined') {
      const ch = new BroadcastChannel(SITE_SCHEME_CHANNEL)
      ch.postMessage(payload)
      ch.close()
    }
  } catch {
    // ignore
  }
}

declare global {
  interface Window {
    __HALO_MUSIC_APPEARANCE_INSTALLED__?: boolean
  }
}

function installSiteSchemeObserver(): void {
  if (typeof window === 'undefined' || typeof document === 'undefined') return
  if (window.__HALO_MUSIC_APPEARANCE_INSTALLED__) return
  window.__HALO_MUSIC_APPEARANCE_INSTALLED__ = true

  let rafId = 0
  const sync = () => {
    rafId = 0
    const next = detectSiteScheme()
    if (document.documentElement.getAttribute('data-ncm-site-color-scheme') !== next) {
      document.documentElement.setAttribute('data-ncm-site-color-scheme', next)
    }
    publishSiteScheme(next)
    document.dispatchEvent(new CustomEvent('halo-music:site-scheme', { detail: { scheme: next } }))
  }
  const schedule = () => {
    if (rafId) return
    rafId = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame(sync)
      : window.setTimeout(sync, 16)
  }

  const mo = new MutationObserver(schedule)
  const opts: MutationObserverInit = {
    attributes: true,
    attributeFilter: ['class', 'data-color-scheme', 'data-theme', 'style'],
  }
  mo.observe(document.documentElement, opts)
  const attachBody = () => {
    if (document.body) mo.observe(document.body, opts)
    sync()
  }
  if (document.body) {
    attachBody()
  } else {
    document.addEventListener('DOMContentLoaded', attachBody, { once: true })
  }

  try {
    window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', schedule)
  } catch {
    // ignore older matchMedia
  }
  document.addEventListener('swup:page:view', schedule)
  window.addEventListener('pageshow', schedule)
  sync()
}

installSiteSchemeObserver()
