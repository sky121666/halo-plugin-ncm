// AGPL-3.0 · Canonical binary unpadded Base64URL ResourceRef codec (mirrors cn.sky.music.spi.ResourceRefCodec)

export type ResourceKindName = 'TRACK' | 'ALBUM' | 'ARTIST' | 'PLAYLIST' | 'COVER' | 'LYRIC' | 'MEDIA' | 'CLOUD_TRACK';

export interface HaloResourceRef {
    provider: string;
    serverId: string | null;
    kind: ResourceKindName;
    itemId: string;
}

const VERSION = 0x01;
const MAX_DECODED_BYTES = 512;
const MAX_ENCODED_CHARS = 683;

const KIND_TO_CODE: Record<ResourceKindName, number> = {
    TRACK: 1,
    ALBUM: 2,
    ARTIST: 3,
    PLAYLIST: 4,
    COVER: 5,
    LYRIC: 6,
    MEDIA: 7,
    CLOUD_TRACK: 8,
};

const CODE_TO_KIND: Record<number, ResourceKindName> = {
    1: 'TRACK',
    2: 'ALBUM',
    3: 'ARTIST',
    4: 'PLAYLIST',
    5: 'COVER',
    6: 'LYRIC',
    7: 'MEDIA',
    8: 'CLOUD_TRACK',
};

const encoder = new TextEncoder();
const decoder = new TextDecoder('utf-8', { fatal: true });

function toBase64Url(bytes: Uint8Array): string {
    let binary = '';
    for (let i = 0; i < bytes.length; i += 1) {
        binary += String.fromCharCode(bytes[i]);
    }
    const b64 = typeof btoa === 'function'
        ? btoa(binary)
        : Buffer.from(bytes).toString('base64');
    return b64.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function fromBase64Url(encoded: string): Uint8Array {
    if (!encoded || encoded.length > MAX_ENCODED_CHARS || encoded.length % 4 === 1) {
        throw new Error('Invalid encoded ResourceRef length');
    }
    if (!/^[A-Za-z0-9_-]+$/.test(encoded)) {
        throw new Error('Non-Base64URL character in ResourceRef');
    }
    const padded = encoded.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (encoded.length % 4)) % 4);
    const bytes = typeof atob === 'function'
        ? Uint8Array.from(atob(padded), c => c.charCodeAt(0))
        : new Uint8Array(Buffer.from(padded, 'base64'));
    if (bytes.length < 8 || bytes.length > MAX_DECODED_BYTES || toBase64Url(bytes) !== encoded) {
        throw new Error('Non-canonical or out-of-range ResourceRef');
    }
    return bytes;
}

export function encodeResourceRef(ref: HaloResourceRef): string {
    const pBytes = encoder.encode(ref.provider);
    const sBytes = ref.serverId ? encoder.encode(ref.serverId) : new Uint8Array(0);
    const iBytes = encoder.encode(ref.itemId);
    const kindCode = KIND_TO_CODE[ref.kind];
    if (!kindCode) throw new Error(`Unknown ResourceKind: ${String(ref.kind)}`);
    if (pBytes.length === 0 || pBytes.length > 0xff) throw new Error('provider byte length out of range');
    if (sBytes.length > 0xff) throw new Error('serverId byte length out of range');
    if (iBytes.length === 0 || iBytes.length > 0xffff) throw new Error('itemId byte length out of range');

    const total = 6 + pBytes.length + sBytes.length + iBytes.length;
    if (total > MAX_DECODED_BYTES) {
        throw new Error(`Encoded ResourceRef exceeds ${MAX_DECODED_BYTES} bytes`);
    }
    const out = new Uint8Array(total);
    let pos = 0;
    out[pos++] = VERSION;
    out[pos++] = kindCode;
    out[pos++] = pBytes.length;
    out.set(pBytes, pos);
    pos += pBytes.length;
    out[pos++] = sBytes.length;
    if (sBytes.length > 0) {
        out.set(sBytes, pos);
        pos += sBytes.length;
    }
    out[pos++] = (iBytes.length >>> 8) & 0xff;
    out[pos++] = iBytes.length & 0xff;
    out.set(iBytes, pos);
    return toBase64Url(out);
}

export function decodeResourceRef(encoded: string): HaloResourceRef {
    const raw = fromBase64Url(encoded);
    let pos = 0;
    if (raw[pos++] !== VERSION) throw new Error('Unsupported ResourceRef version');
    const kind = CODE_TO_KIND[raw[pos++]];
    if (!kind) throw new Error('Unknown ResourceKind code');
    const pLen = raw[pos++];
    if (pLen === 0 || pos + pLen + 1 > raw.length) throw new Error('Truncated provider');
    const provider = decoder.decode(raw.subarray(pos, pos + pLen));
    pos += pLen;
    const sLen = raw[pos++];
    if (pos + sLen + 2 > raw.length) throw new Error('Truncated serverId');
    const serverId = sLen === 0 ? null : decoder.decode(raw.subarray(pos, pos + sLen));
    pos += sLen;
    const iLen = (raw[pos++] << 8) | raw[pos++];
    if (iLen === 0 || pos + iLen !== raw.length) throw new Error('Invalid itemId length');
    const itemId = decoder.decode(raw.subarray(pos, pos + iLen));
    return { provider, serverId, kind, itemId };
}
