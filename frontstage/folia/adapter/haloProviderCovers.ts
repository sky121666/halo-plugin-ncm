// AGPL-3.0 · Folia covers@1 for Halo catalog images and ticketed cover variants.
import { COVER_MAX_SIZE, registerCoverUrlRule } from '../utils/coverUrl';
import { getHaloSourcePolicy, type HaloCoverVariant } from './haloSourcePolicy';
import { decodeResourceRef } from './resourceRef';

const mediaPath = /^\/music\/v1\/media\/([A-Za-z0-9_-]{1,683})$/;
const artworkKey = /^[A-Za-z0-9_-]{43}$/;

function coverOrigin(): string {
    return globalThis.location?.origin || 'https://folia.local';
}

function readCoverRef(url: URL) {
    if (url.origin !== coverOrigin() || url.username || url.password || !url.searchParams.get('ticket')) return null;
    const ref = mediaPath.exec(url.pathname)?.[1];
    if (!ref) return null;
    try {
        const decoded = decodeResourceRef(ref);
        return decoded.kind === 'COVER' ? decoded : null;
    } catch {
        return null;
    }
}

/** Ticketed covers are fetched through Halo's live access check, including when a cache entry already exists. */
export function isHaloTicketedCoverUrl(value: string): boolean {
    try {
        return readCoverRef(new URL(value, coverOrigin())) !== null;
    } catch {
        return false;
    }
}

/** Public CDN artwork carries a separate same-origin URL for readers that need the bytes. */
export function haloCoverReadUrl(value: string): string | null {
    if (!value.includes('#halo-cover-read=')) return null;
    try {
        const display = new URL(value);
        if (display.protocol !== 'https:' || display.username || display.password) return null;
        const readAddress = new URLSearchParams(display.hash.slice(1)).get('halo-cover-read');
        if (!readAddress?.startsWith('/music/v1/media/')) return null;
        const url = new URL(readAddress, coverOrigin());
        const ref = readCoverRef(url);
        if (!ref) return null;
        const covers = getHaloSourcePolicy(ref.provider)?.covers;
        const cover = covers ? readProxyCover(url, ref.provider, covers.variants) : null;
        const size = covers?.source.requestedSize?.(display);
        if (cover && size !== undefined && size !== cover.initial) {
            if (size === null && cover.variant.hasOriginal?.(null, cover.initial)) {
                url.searchParams.set('size', 'original');
            } else if (size !== null) {
                const bucket = cover.variant.size?.(Math.min(size, COVER_MAX_SIZE));
                if (bucket !== undefined) url.searchParams.set('size', String(bucket));
            }
        }
        return url.pathname + url.search + url.hash;
    } catch {
        return null;
    }
}

function readProxyCover(url: URL, provider: string, variants: ReadonlyMap<string, HaloCoverVariant>) {
    if (!url.hash.startsWith('#halo-cover=')) return null;
    const meta = new URLSearchParams(url.hash.slice(1));
    const family = meta.get('halo-cover');
    const key = meta.get('key');
    const variant = family ? variants.get(family) : undefined;
    if (!variant || !key || !artworkKey.test(key)
        || readCoverRef(url)?.provider !== provider) return null;
    return { variant, key, initial: positiveInteger(meta.get('initial')) };
}

function positiveInteger(value: string | null): number | null {
    if (!value || !/^[1-9]\d{0,8}$/.test(value)) return null;
    return Number(value);
}

function sameOriginVariant(url: URL, variant: string): string {
    const target = new URL(url.href);
    target.searchParams.set('size', variant);
    return target.pathname + target.search + target.hash;
}

function sourceOwnsUrl(hosts: readonly string[], url: URL): boolean {
    if ((url.protocol !== 'https:' && url.protocol !== 'http:') || url.username || url.password) return false;
    return hosts.some(host => host.startsWith('*.')
        ? url.hostname.endsWith(host.slice(1))
        : url.hostname === host);
}

export function registerHaloProviderCovers(provider: string): (() => void) | undefined {
    const covers = getHaloSourcePolicy(provider)?.covers;
    if (!covers) return undefined;
    const { source, variants } = covers;
    const ticketed = (url: URL) => readProxyCover(url, provider, variants);
    const owns = (url: URL) => sourceOwnsUrl(source.hosts, url);
    return registerCoverUrlRule({
        provider,
        sized(url, size) {
            if (!Number.isFinite(size)) return null;
            const requested = Math.min(COVER_MAX_SIZE, Math.max(1, Math.round(size)));
            const cover = ticketed(url);
            if (!cover) return owns(url) ? source.sized(new URL(url.href), requested) : null;
            const bucket = cover.variant.size?.(requested);
            return bucket === undefined ? null : sameOriginVariant(url, String(bucket));
        },
        identity(url) {
            const cover = ticketed(url);
            if (cover) return provider + ':' + cover.key;
            return owns(url) ? source.identity(new URL(url.href)) : null;
        },
        original(url) {
            const cover = ticketed(url);
            if (!cover) return owns(url) ? source.original?.(new URL(url.href)) ?? null : null;
            const size = url.searchParams.get('size');
            if (size === 'original') return null;
            return cover.variant.hasOriginal?.(size, cover.initial)
                ? sameOriginVariant(url, 'original')
                : null;
        },
        requestedSize(url) {
            const cover = ticketed(url);
            if (!cover) return owns(url) ? source.requestedSize?.(new URL(url.href)) : undefined;
            const variant = url.searchParams.get('size');
            if (variant === null) return cover.initial;
            const requested = positiveInteger(variant);
            if (requested === null || requested > COVER_MAX_SIZE) return null;
            return cover.variant.size?.(requested) ?? null;
        },
    });
}
