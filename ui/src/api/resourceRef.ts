/**
 * Canonical unpadded Base64URL ResourceRef codec (MIT, matches cn.sky.music.spi.ResourceRefCodec).
 */
export type ResourceKind = 'TRACK' | 'ALBUM' | 'ARTIST' | 'PLAYLIST' | 'COVER' | 'LYRIC' | 'MEDIA'

export interface ResourceRef {
  provider: string
  serverId: string | null
  kind: ResourceKind
  itemId: string
}

const VERSION = 0x01
const MAX_DECODED_BYTES = 512
const MAX_ENCODED_CHARS = 683

const KIND_CODE: Record<ResourceKind, number> = {
  TRACK: 1,
  ALBUM: 2,
  ARTIST: 3,
  PLAYLIST: 4,
  COVER: 5,
  LYRIC: 6,
  MEDIA: 7,
}

const CODE_KIND: Record<number, ResourceKind> = {
  1: 'TRACK',
  2: 'ALBUM',
  3: 'ARTIST',
  4: 'PLAYLIST',
  5: 'COVER',
  6: 'LYRIC',
  7: 'MEDIA',
}

const textEnc = new TextEncoder()
const textDec = new TextDecoder('utf-8', { fatal: true })

function bytesToBase64Url(bytes: Uint8Array): string {
  let bin = ''
  for (let i = 0; i < bytes.length; i += 1) bin += String.fromCharCode(bytes[i]!)
  const b64 = typeof btoa === 'function' ? btoa(bin) : Buffer.from(bytes).toString('base64')
  return b64.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

function base64UrlToBytes(encoded: string): Uint8Array {
  if (!encoded || encoded.length > MAX_ENCODED_CHARS || encoded.length % 4 === 1) {
    throw new Error('Invalid encoded ResourceRef length')
  }
  if (!/^[A-Za-z0-9_-]+$/.test(encoded)) {
    throw new Error('Non-Base64URL character in ResourceRef')
  }
  const padded = encoded.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (encoded.length % 4)) % 4)
  const out = typeof atob === 'function'
    ? Uint8Array.from(atob(padded), c => c.charCodeAt(0))
    : new Uint8Array(Buffer.from(padded, 'base64'))
  if (out.length < 8 || out.length > MAX_DECODED_BYTES || bytesToBase64Url(out) !== encoded) {
    throw new Error('Non-canonical ResourceRef')
  }
  return out
}

export function encodeResourceRef(ref: ResourceRef): string {
  const p = textEnc.encode(ref.provider.trim())
  const s = ref.serverId ? textEnc.encode(ref.serverId.trim()) : new Uint8Array(0)
  const item = textEnc.encode(ref.itemId)
  const code = KIND_CODE[ref.kind]
  if (!code) throw new Error(`Unsupported ResourceKind: ${String(ref.kind)}`)
  if (p.length === 0 || p.length > 0xff || s.length > 0xff || item.length === 0 || item.length > 0xffff) {
    throw new Error('ResourceRef field byte length out of range')
  }
  const total = 6 + p.length + s.length + item.length
  if (total > MAX_DECODED_BYTES) throw new Error(`ResourceRef exceeds ${MAX_DECODED_BYTES} bytes`)

  const buf = new Uint8Array(total)
  let o = 0
  buf[o++] = VERSION
  buf[o++] = code
  buf[o++] = p.length
  buf.set(p, o); o += p.length
  buf[o++] = s.length
  if (s.length > 0) { buf.set(s, o); o += s.length }
  buf[o++] = (item.length >>> 8) & 0xff
  buf[o++] = item.length & 0xff
  buf.set(item, o)
  return bytesToBase64Url(buf)
}

export function decodeResourceRef(encoded: string): ResourceRef {
  const raw = base64UrlToBytes(encoded)
  let o = 0
  if (raw[o++] !== VERSION) throw new Error('Unsupported ResourceRef version')
  const kind = CODE_KIND[raw[o++]!]
  if (!kind) throw new Error('Unknown ResourceKind code')
  const pLen = raw[o++]!
  if (pLen === 0 || o + pLen + 1 > raw.length) throw new Error('Truncated provider')
  const provider = textDec.decode(raw.subarray(o, o + pLen)); o += pLen
  const sLen = raw[o++]!
  if (o + sLen + 2 > raw.length) throw new Error('Truncated serverId')
  const serverId = sLen === 0 ? null : textDec.decode(raw.subarray(o, o + sLen)); o += sLen
  const iLen = ((raw[o++]! << 8) | raw[o++]!)
  if (iLen === 0 || o + iLen !== raw.length) throw new Error('Invalid itemId length')
  const itemId = textDec.decode(raw.subarray(o, o + iLen))
  return { provider, serverId, kind, itemId }
}

export function buildSharePath(ref: ResourceRef): string {
  const slug = ref.kind.toLowerCase()
  if (!ref.serverId && /^[A-Za-z0-9_-]{1,128}$/.test(ref.itemId)) {
    return `/music/${ref.provider}/${slug}/${ref.itemId}`
  }
  return `/music/r/${encodeResourceRef(ref)}`
}
