// AGPL-3.0 · Refresh a Halo cover ticket only when that picture fails to load.
import { isCoverUrlFresh } from '../utils/coverUrl';
import { isHaloCoverWithinRenewalWindow } from './haloCoverRefresh';
import { haloCoverReadUrl, isHaloTicketedCoverUrl } from './haloProviderCovers';
import { getActivePrivacyScope } from './haloPrivacyScope';

const RENEW_COVER_PARAM = 'renewCover';
const MAX_CACHED_RENEWALS = 512;
const RENEWED_CACHE_MS = 30_000;
const FAILED_CACHE_MS = 5_000;

type CoverRenewal = { result: Promise<string | null>; expiresAt: number };

const renewals = new Map<string, CoverRenewal>();

function coverOrigin(): string {
    return globalThis.location?.origin || 'https://folia.local';
}

function readCoverMediaUrl(value: string): URL | null {
    return isHaloTicketedCoverUrl(value) ? new URL(value, coverOrigin()) : null;
}

/** Identifies an original request or a specific image size within it. */
export function haloCoverRenewalKey(value: string | null | undefined): string | null {
    const url = value ? readCoverMediaUrl(value) : null;
    if (!url) return null;
    url.searchParams.delete(RENEW_COVER_PARAM);
    return `${url.pathname}${url.search}`;
}

async function requestRenewedCover(target: URL, generation: number): Promise<string | null> {
    const size = target.searchParams.get('size');
    target.hash = '';
    target.searchParams.set(RENEW_COVER_PARAM, '1');
    try {
        const response = await fetch(target.href, {
            method: 'GET',
            cache: 'no-store',
            credentials: 'same-origin',
            redirect: 'manual',
            headers: { Accept: 'application/json' },
        });
        if (!response.ok) return null;
        const body = await response.json() as { coverUrl?: unknown } | null;
        if (getActivePrivacyScope().generation !== generation || typeof body?.coverUrl !== 'string') return null;
        const renewed = readCoverMediaUrl(body.coverUrl);
        if (!renewed || renewed.pathname !== target.pathname) return null;
        if (size !== null) renewed.searchParams.set('size', size);
        return renewed.pathname + renewed.search + renewed.hash;
    } catch {
        return null;
    }
}

export async function renewHaloCoverUrl(value: string): Promise<string | null> {
    const key = haloCoverRenewalKey(value);
    if (!key) return null;
    // Past `exp` + the server's 10-minute grace the renewal endpoint answers 401 for certain.
    // Do not spend that request: the song's metadata is the way back to a usable cover.
    if (!isHaloCoverWithinRenewalWindow(value)) return null;
    const generation = getActivePrivacyScope().generation;
    const scopedKey = generation + ':' + key;
    const cached = renewals.get(scopedKey);
    if (cached && Date.now() < cached.expiresAt) return cached.result;
    renewals.delete(scopedKey);
    for (const [entryKey, renewal] of renewals) {
        if (renewals.size < MAX_CACHED_RENEWALS) break;
        if (renewal.expiresAt !== Infinity) renewals.delete(entryKey);
    }
    if (renewals.size >= MAX_CACHED_RENEWALS) return null;

    const result = requestRenewedCover(new URL(value, coverOrigin()), generation);
    const entry = { result, expiresAt: Infinity };
    renewals.set(scopedKey, entry);
    void result.then(next => {
        entry.expiresAt = Date.now() + (next ? RENEWED_CACHE_MS : FAILED_CACHE_MS);
    });
    return result;
}

export async function readableHaloCoverUrl(value: string): Promise<string> {
    const source = haloCoverReadUrl(value) ?? value;
    if (isCoverUrlFresh(source)) return source;
    return await renewHaloCoverUrl(source) ?? source;
}

let installedRemoval: (() => void) | null = null;

export function installHaloCoverRenewal(): () => void {
    if (typeof document === 'undefined') return () => undefined;
    if (installedRemoval) return installedRemoval;

    const imageAttempts = new WeakMap<HTMLImageElement, { initial: string; renewed: string | null }>();
    const onError = (event: Event) => {
        const image = event.target;
        if (!(image instanceof HTMLImageElement)) return;
        const failed = image.currentSrc || image.src;
        const publicProxy = haloCoverReadUrl(failed);
        const key = haloCoverRenewalKey(publicProxy ?? failed);
        const previous = imageAttempts.get(image);
        if (!key || key === previous?.initial || key === previous?.renewed) return;
        const attempt = { initial: key, renewed: null as string | null };
        const src = image.src;
        imageAttempts.set(image, attempt);
        const recovery = publicProxy ? readableHaloCoverUrl(publicProxy) : renewHaloCoverUrl(failed);
        void recovery.then(next => {
            if (!next || !image.isConnected || image.src !== src || imageAttempts.get(image) !== attempt) return;
            attempt.renewed = haloCoverRenewalKey(next);
            image.src = next;
        });
    };
    document.addEventListener('error', onError, true);
    installedRemoval = () => {
        document.removeEventListener('error', onError, true);
        installedRemoval = null;
    };
    return installedRemoval;
}

