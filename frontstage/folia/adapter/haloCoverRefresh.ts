// AGPL-3.0 · Re-read a cover's track once its ticket is past the server's renewal window.
//
// `haloCoverRenewal` renews one picture at the moment it fails, which only works while the
// server still accepts the ticket (`exp` + 10 minutes). A queue/current-song snapshot restored
// from sessionStorage, or a collection entry kept locally, can be older than that: the media
// request is a guaranteed 401 and `renewCover=1` is a 401 too. Here the song itself is still
// available, so we ask the current owner/binding for that one track again and take the fresh
// `coverUrl` before the page draws the old one.
//
// Calls are coalesced by (privacy generation, provider, encoded ref), failures are negatively
// cached for a short while, and a result produced after the owner/binding changed is dropped.
import type { SongResult } from '../types';
import { getOnlineMusicProvider } from '../services/onlineMusic/providerRegistry';
import { COVER_RENEWAL_GRACE_MS, isCoverUrlRenewable } from '../utils/coverUrl';
import { isHaloTicketedCoverUrl } from './haloProviderCovers';
import { haloTrackRef, resourceData } from './haloProviderResources';
import { getActivePrivacyScope } from './haloPrivacyScope';
import { encodeResourceRef } from './resourceRef';

export const HALO_COVER_RENEWAL_WINDOW_MS = COVER_RENEWAL_GRACE_MS;

const SIGNED_COVER_EXPIRY = /[#&]exp=(\d{1,12})(?:&|$)/;
const SIGNED_COVER_INITIAL = /[#&]initial=(\d{1,5})(?:&|$)/;
const MAX_REFRESH_ENTRIES = 512;
const NEGATIVE_CACHE_MS = 30_000;
const DEFAULT_BATCH_LIMIT = 50;
const DEFAULT_CONCURRENCY = 4;
const RESTORE_COVER_WAIT_MS = 2000;

type RefreshOptions = {
    now?: number;
    limit?: number;
    isCancelled?: () => boolean;
};

type CoverRequest = {
    key: string;
    id: string;
    providerId: string;
    canBatch: boolean;
};

type CoverUpdate = { coverUrl: string | null; failed: boolean; remember?: boolean };

/** The `exp` the server put on a Halo cover ticket, in milliseconds; null when it has none. */
export function haloCoverTicketExpiry(value: string | null | undefined): number | null {
    if (!value) return null;
    const recorded = SIGNED_COVER_EXPIRY.exec(value)?.[1];
    if (recorded === undefined) return null;
    const seconds = Number(recorded);
    return Number.isFinite(seconds) ? seconds * 1000 : null;
}

/** True while `renewCover=1` would still be accepted: a Halo COVER ticket inside `exp` + 10 minutes. */
export function isHaloCoverWithinRenewalWindow(value: string | null | undefined, now = Date.now()): boolean {
    return Boolean(value && isHaloTicketedCoverUrl(value) && isCoverUrlRenewable(value, now));
}

/** A Halo cover whose own ticket can no longer be renewed; a public CDN cover is never stale. */
export function needsHaloCoverRefresh(value: string | null | undefined, now = Date.now()): boolean {
    if (!value || !isHaloTicketedCoverUrl(value)) return false;
    return !isHaloCoverWithinRenewalWindow(value, now);
}

export function omitUnrenewableHaloCover(song: SongResult, now = Date.now()): SongResult {
    return needsHaloCoverRefresh(song.album?.coverUrl, now)
        ? { ...song, album: { ...song.album, coverUrl: undefined } }
        : song;
}

/** Keep the size the old picture asked for when the fresh URL does not name one. */
export function preserveHaloCoverSize(fresh: string, previous: string | null | undefined): string {
    if (!previous || !fresh.startsWith('/music/v1/media/')) return fresh;
    try {
        const next = new URL(fresh, globalThis.location?.origin || 'https://folia.local');
        const old = new URL(previous, globalThis.location?.origin || 'https://folia.local');
        const size = old.searchParams.get('size');
        if (size && !next.searchParams.has('size')) next.searchParams.set('size', size);
        const initial = SIGNED_COVER_INITIAL.exec(old.hash)?.[1];
        if (initial && !new URLSearchParams(next.hash.replace(/^#/, '')).has('initial')) {
            next.hash = `${next.hash}${next.hash ? '&' : '#'}initial=${initial}`;
        }
        return `${next.pathname}${next.search}${next.hash}`;
    } catch {
        return fresh;
    }
}

function requestOf(song: SongResult): CoverRequest | null {
    const source = song.sourceRef;
    if (source?.kind !== 'online' || !source.providerId) return null;
    const providerId = source.providerId;
    const scope = getActivePrivacyScope();
    const binding = scope.providers[providerId];
    const storedBinding = resourceData(song)?.haloBindingId;
    if (typeof storedBinding === 'string' && storedBinding !== binding?.bindingId) return null;
    try {
        const ref = haloTrackRef(providerId, song, binding?.serverId ?? null);
        const encodedRef = encodeResourceRef(ref);
        return {
            key: `${scope.generation}:${encodedRef}`,
            id: ref.kind === 'TRACK' && !ref.serverId ? ref.itemId : encodedRef,
            providerId,
            canBatch: ref.kind === 'TRACK' && ref.serverId === (binding?.serverId ?? null),
        };
    } catch {
        return null;
    }
}

const pending = new Map<string, Promise<CoverUpdate>>();
const failures = new Map<string, number>();

function recentlyFailed(key: string, now: number): boolean {
    const until = failures.get(key);
    if (until === undefined) return false;
    if (until > now) return true;
    failures.delete(key);
    return false;
}

function rememberFailure(key: string, now: number): void {
    failures.set(key, now + NEGATIVE_CACHE_MS);
    while (failures.size > MAX_REFRESH_ENTRIES) {
        const oldest = failures.keys().next().value;
        if (oldest === undefined) break;
        failures.delete(oldest);
    }
}

function applyCover(song: SongResult, coverUrl: string): SongResult {
    const previous = song.album?.coverUrl;
    const next = preserveHaloCoverSize(coverUrl, previous);
    return { ...song, album: { ...song.album, coverUrl: next } };
}

function coverOfDetail(detail: { album?: { coverUrl?: string | null } | null } | null): string | null {
    const value = detail?.album?.coverUrl;
    return typeof value === 'string' && value && !needsHaloCoverRefresh(value) ? value : null;
}

function settleAll(
    requests: CoverRequest[],
    updates: Map<string, CoverUpdate>,
    generation: number,
): void {
    const stillCurrent = getActivePrivacyScope().generation === generation;
    for (const request of requests) {
        const update = updates.get(request.key) ?? { coverUrl: null, failed: true };
        if (stillCurrent && update.failed && update.remember !== false) {
            rememberFailure(request.key, Date.now());
        }
        const resolve = resolvers.get(request.key);
        resolvers.delete(request.key);
        pending.delete(request.key);
        resolve?.(update);
    }
}

// Deferred per key so a batch request can still answer every coalesced caller.
const resolvers = new Map<string, (update: CoverUpdate) => void>();

function register(request: CoverRequest): Promise<CoverUpdate> {
    const existing = pending.get(request.key);
    if (existing) return existing;
    let resolve!: (update: CoverUpdate) => void;
    const promise = new Promise<CoverUpdate>(done => { resolve = done; });
    pending.set(request.key, promise);
    resolvers.set(request.key, resolve);
    return promise;
}

async function readGroup(
    providerId: string,
    group: CoverRequest[],
    generation: number,
    concurrency: number,
): Promise<Map<string, CoverUpdate>> {
    const updates = new Map<string, CoverUpdate>();
    const provider = getOnlineMusicProvider(providerId);
    const playback = provider?.playback;
    if (!playback?.getSongDetail) {
        // Not a failed read: the provider may still be registering during boot, so don't poison it.
        for (const request of group) updates.set(request.key, { coverUrl: null, failed: true, remember: false });
        return updates;
    }
    const stillCurrent = () => getActivePrivacyScope().generation === generation;

    const readOne = async (request: CoverRequest): Promise<void> => {
        try {
            const detail = await playback.getSongDetail!(request.id);
            const coverUrl = stillCurrent() ? coverOfDetail(detail) : null;
            updates.set(request.key, { coverUrl, failed: coverUrl === null });
        } catch {
            updates.set(request.key, { coverUrl: null, failed: true });
        }
    };

    const batchable = group.filter(request => request.canBatch);
    if (batchable.length > 1 && playback.getSongDetails) {
        const size = Math.max(1, Math.min(DEFAULT_BATCH_LIMIT, playback.songDetailsPerRequest ?? DEFAULT_BATCH_LIMIT));
        for (let start = 0; start < batchable.length; start += size) {
            const chunk = batchable.slice(start, start + size);
            if (!stillCurrent()) break;
            try {
                const details = await playback.getSongDetails(chunk.map(request => request.id));
                chunk.forEach((request, index) => {
                    const coverUrl = stillCurrent() ? coverOfDetail(details[index] ?? null) : null;
                    updates.set(request.key, { coverUrl, failed: coverUrl === null });
                });
            } catch {
                // A refused batch has already answered this restore. Retrying each track would amplify it.
                for (const request of chunk) updates.set(request.key, { coverUrl: null, failed: true });
            }
        }
    }

    const singles = batchable.length > 1 && playback.getSongDetails
        ? group.filter(request => !request.canBatch) : group;
    for (let i = 0; i < singles.length; i += concurrency) {
        if (!stillCurrent()) break;
        await Promise.all(singles.slice(i, i + concurrency).map(readOne));
    }
    return updates;
}

/**
 * Replace stale cover tickets on the given songs with the current owner's fresh `coverUrl`.
 * Fresh pictures and public CDN covers are left alone; failures keep the original song.
 */
export async function refreshHaloSongCovers(
    songs: readonly SongResult[],
    options: RefreshOptions = {},
): Promise<SongResult[]> {
    const now = options.now ?? Date.now();
    const generation = getActivePrivacyScope().generation;
    const limit = options.limit === undefined ? Number.POSITIVE_INFINITY : Math.max(1, options.limit);
    const requests = new Map<string, CoverRequest>();
    for (const song of songs) {
        if (options.isCancelled?.() || !needsHaloCoverRefresh(song.album?.coverUrl, now)) continue;
        const request = requestOf(song);
        if (!request || recentlyFailed(request.key, now)) continue;
        // Same track listed twice: one request answers both rows.
        if (requests.has(request.key)) continue;
        if (requests.size >= limit) continue;
        requests.set(request.key, request);
    }
    if (requests.size === 0) return songs.slice();

    const unique = [...requests.values()];
    const updates = new Map<string, CoverUpdate>();
    const waits: Array<Promise<void>> = [];
    const fresh: CoverRequest[] = [];
    for (const request of unique) {
        const running = pending.get(request.key);
        if (running) {
            waits.push(running.then(update => { updates.set(request.key, update); }));
        } else {
            register(request);
            fresh.push(request);
        }
    }

    const byProvider = new Map<string, CoverRequest[]>();
    for (const request of fresh) {
        const group = byProvider.get(request.providerId);
        if (group) group.push(request);
        else byProvider.set(request.providerId, [request]);
    }
    for (const [providerId, group] of byProvider) {
        try {
            const answered = await readGroup(providerId, group, generation, DEFAULT_CONCURRENCY);
            for (const [key, update] of answered) updates.set(key, update);
        } finally {
            settleAll(group, updates, generation);
        }
    }
    await Promise.all(waits);
    if (options.isCancelled?.() || getActivePrivacyScope().generation !== generation) return songs.slice();

    return songs.map(song => {
        if (!needsHaloCoverRefresh(song.album?.coverUrl, now)) return song;
        const request = requestOf(song);
        if (!request) return song;
        const update = updates.get(request.key);
        if (!update?.coverUrl) return song;
        return applyCover(song, update.coverUrl);
    });
}

/** Refresh one song's cover when needed; the same song comes back when nothing can be done. */
export async function refreshHaloSongCover(song: SongResult, options: RefreshOptions = {}): Promise<SongResult> {
    const [refreshed] = await refreshHaloSongCovers([song], options);
    return refreshed ?? song;
}

/**
 * Refresh the restored current track and a bounded window around it. A persisted queue can hold
 * hundreds of rows; one batch of at most 50 keeps the restore to one request per provider instead
 * of one read of the whole list per picture.
 */
export async function refreshHaloRestoredCovers(
    songs: readonly SongResult[],
    index: number,
    options: RefreshOptions = {},
): Promise<SongResult[]> {
    if (songs.length === 0) return [];
    const limit = Math.max(1, Math.min(DEFAULT_BATCH_LIMIT, options.limit ?? DEFAULT_BATCH_LIMIT));
    const center = Math.max(0, Math.min(songs.length - 1, index));
    const start = Math.max(0, Math.min(songs.length - limit, center - Math.floor(limit / 2)));
    const window = songs.slice(start, start + limit);
    if (!window.some(song => needsHaloCoverRefresh(song.album?.coverUrl, options.now))) return songs.slice();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const fallback = new Promise<SongResult[]>(done => {
        timer = setTimeout(() => done(window), RESTORE_COVER_WAIT_MS);
    });
    const refreshed = await Promise.race([refreshHaloSongCovers(window, options), fallback])
        .catch(() => window)
        .finally(() => clearTimeout(timer));
    if (refreshed.every((song, i) => song === window[i])) return songs.slice();
    const out = songs.slice();
    refreshed.forEach((song, i) => { out[start + i] = song; });
    return out;
}

/** Forget in-flight results and negative cache entries (owner switch or tests). */
export function resetHaloCoverRefresh(): void {
    pending.clear();
    resolvers.clear();
    failures.clear();
}
