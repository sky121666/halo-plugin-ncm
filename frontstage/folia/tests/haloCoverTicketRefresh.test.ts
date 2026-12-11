// AGPL-3.0 · Halo covers@1: a reused collection must not hand the page a cover ticket that has already expired.
import { describe, expect, it, vi } from 'vitest';
import type { SongResult } from '../../../src/types';
import type { OmniPage, ProviderCollection } from '../../../src/types/onlineMusic';
import type { OnlineGridViewCollectionDescriptor } from '../../../src/library/core/collection/collection.contract';
import {
    createOnlineCollectionResource,
    type OnlineCollectionResourceDeps,
} from '../../../src/library/core/collection/resource/onlineCollectionResource.service';
import { createCollectionResourceRegistry } from '../../../src/library/core/collection/resource/collectionResourceRegistry.service';
import {
    ONLINE_TRACKS_CACHE_SCHEMA_VERSION,
    isOnlineTracksCacheValid,
    type OnlineTracksCacheEntry,
} from '../../../src/library/core/collection/resource/onlineCollectionCache.service';
import { coversNeedRefresh, isCoverUrlFresh } from '../../../src/utils/coverUrl';
import { encodeResourceRef } from '../../../src/halo/resourceRef';

// Halo 的封面短票据只有十分钟，服务端还给它同样的十分钟续签宽限。这些用例固定时钟：续签窗内
// 的快照照常复用、封面单张续签；已经越过 `exp + 10 分钟` 的票据再续签必然 401，此时按正常入口
// 读一遍目录换回新票据，而不是让每张封面各失败一次。

const NOW = 1_700_000_000_000;
const TICKET_TTL_MS = 10 * 60 * 1000;
const COVER_REF = encodeResourceRef({ provider: 'qq', serverId: null, kind: 'COVER', itemId: 'u:fixture' });
const ARTWORK_KEY = 'A'.repeat(43);

const signedCover = (expiresAt: number, key = ARTWORK_KEY) =>
    `/music/v1/media/${COVER_REF}?ticket=fixture.ticket#halo-cover=qq-photo&key=${key}&initial=300&exp=${Math.floor(expiresAt / 1000)}`;
/** A signed URL written before the expiry hint existed: an old snapshot or an old queue entry. */
const unmarkedSignedCover = () =>
    `/music/v1/media/${COVER_REF}?ticket=fixture.ticket#halo-cover=qq-photo&key=${ARTWORK_KEY}&initial=300`;
/** NetEase covers are public CDN pictures and carry no ticket to expire. */
const CDN_COVER = 'https://p2.music.126.net/hash/example.jpg?param=300y300';

const song = (index: number, coverUrl?: string): SongResult => ({
    id: `s-${index}`,
    name: `s ${index}`,
    artists: [],
    album: { id: 0, name: '', coverUrl },
    durationMs: 1,
    sourceRef: { kind: 'online', providerId: 'qq', mediaId: `s-${index}` },
} as SongResult);

const coverOf = (track: SongResult): string | undefined => track.album?.coverUrl;

const songs = (count: number, coverUrl?: (index: number) => string) =>
    Array.from({ length: count }, (_, index) => song(index, coverUrl?.(index)));

const descriptor = (overrides: Partial<OnlineGridViewCollectionDescriptor> = {}): OnlineGridViewCollectionDescriptor => ({
    source: 'online',
    providerId: 'qq',
    id: 'pl',
    name: 'Playlist',
    type: 'playlist',
    trackCount: 3,
    tracksUpdatedAt: NOW,
    ...overrides,
});

const snapshot = (
    tracks: SongResult[],
    overrides: Partial<OnlineTracksCacheEntry> = {},
): OnlineTracksCacheEntry => ({
    tracks,
    snapshotTime: NOW,
    schemaVersion: ONLINE_TRACKS_CACHE_SCHEMA_VERSION,
    nextOffset: tracks.length,
    hasMore: false,
    total: tracks.length,
    ...overrides,
});

/** Lets queued microtasks (including nested awaits) run out. */
const settle = async () => {
    for (let i = 0; i < 60; i += 1) await Promise.resolve();
};

const pageOf = (all: SongResult[], limit: number, offset: number): OmniPage<SongResult> => {
    const items = all.slice(offset, offset + limit);
    return { items, total: all.length, hasMore: offset + items.length < all.length, nextOffset: offset + items.length };
};

type Harness = {
    deps: OnlineCollectionResourceDeps;
    pages: Array<{ offset: number; limit: number }>;
    writes: Array<{ tracks: SongResult[] }>;
};

const harness = (
    all: SongResult[],
    cache: OnlineTracksCacheEntry,
    now: () => number,
    overrides: Partial<OnlineCollectionResourceDeps> = {},
): Harness => {
    const pages: Harness['pages'] = [];
    const writes: Harness['writes'] = [];
    return {
        pages,
        writes,
        deps: {
            getCollectionTracks: vi.fn(async (_collection, page) => {
                pages.push({ offset: page.offset, limit: page.limit });
                return pageOf(all, page.limit, page.offset);
            }),
            getCollectionDetail: vi.fn(async () => null),
            getPersonalFm: vi.fn(async () => []),
            getDailySongs: vi.fn(async () => []),
            readCache: vi.fn(async () => cache),
            writeCache: vi.fn(async (_key, tracks) => {
                writes.push({ tracks });
            }),
            wait: async () => {},
            now,
            ...overrides,
        },
    };
};

describe('Halo cover ticket freshness', () => {
    it('accepts a signed URL only while its recorded expiry has a minute left', () => {
        expect(isCoverUrlFresh(signedCover(NOW + TICKET_TTL_MS), NOW)).toBe(true);
        expect(isCoverUrlFresh(signedCover(NOW + 61_000), NOW)).toBe(true);
        expect(isCoverUrlFresh(signedCover(NOW + 59_000), NOW)).toBe(false);
        expect(isCoverUrlFresh(signedCover(NOW - 1), NOW)).toBe(false);
        // Nothing proves an old entry still valid: treat it as stale, not as fresh.
        expect(isCoverUrlFresh(unmarkedSignedCover(), NOW)).toBe(false);
        // Unsigned CDN pictures never expire, and so does a null cover.
        expect(isCoverUrlFresh(CDN_COVER, NOW)).toBe(true);
        expect(isCoverUrlFresh(null, NOW)).toBe(true);
        // A `ticket` query on somebody else's host is that host's own token: not a Halo expiry,
        // so an outside picture is never misread as an expired Halo cover.
        expect(isCoverUrlFresh('https://cdn.example/hash/example.jpg?ticket=outside.token&exp=1', NOW)).toBe(true);
    });

    it('flags a list whose track or album artwork would be drawn with an expired ticket', () => {
        expect(coversNeedRefresh([song(0, signedCover(NOW + TICKET_TTL_MS))], NOW)).toBe(false);
        expect(coversNeedRefresh([song(0, signedCover(NOW - 1))], NOW)).toBe(true);
        const albumOnly = song(1);
        albumOnly.album = { ...albumOnly.album, coverUrl: signedCover(NOW - 1) };
        expect(coversNeedRefresh([albumOnly], NOW)).toBe(true);
        expect(coversNeedRefresh([song(0, CDN_COVER)], NOW)).toBe(false);
    });

    it('keeps a cached snapshot usable while its cover tickets can still be renewed', () => {
        // Inside the server's ten-minute grace one picture at a time is enough; nothing here re-reads.
        expect(isOnlineTracksCacheValid(snapshot([song(0, signedCover(NOW + TICKET_TTL_MS))]), NOW, NOW)).toBe(true);
        expect(isOnlineTracksCacheValid(snapshot([song(0, signedCover(NOW - 1))]), NOW, NOW)).toBe(true);
        expect(isOnlineTracksCacheValid(snapshot([song(0, signedCover(NOW - 11 * 60_000))]), NOW, NOW)).toBe(false);
        expect(isOnlineTracksCacheValid(snapshot([song(0, unmarkedSignedCover())]), NOW, NOW)).toBe(false);
        expect(isOnlineTracksCacheValid(snapshot([song(0, CDN_COVER)]), NOW, NOW)).toBe(true);
        expect(isOnlineTracksCacheValid(snapshot([]), NOW, NOW)).toBe(true);
    });

    it('re-opens a playlist once when its cover tickets are past the renewal window', async () => {
        const cached = songs(3, () => signedCover(NOW - 11 * 60_000));
        const upstream = songs(3, () => signedCover(NOW + TICKET_TTL_MS));
        const h = harness(upstream, snapshot(cached), () => NOW);
        const resource = createOnlineCollectionResource('k', h.deps);

        resource.ensure(descriptor({ trackCount: 3 }), {});
        await settle();

        // One normal collection read replaces every dead ticket, not one image request per cover.
        expect(h.pages).toHaveLength(1);
        expect(h.deps.getCollectionTracks).toHaveBeenCalledTimes(1);
        expect(resource.getSnapshot().status).toBe('ready');
        expect(resource.getSnapshot().tracks.map(coverOf)).toEqual(upstream.map(coverOf));
    });

    it('uses a snapshot whose tickets are still valid without asking again', async () => {
        const cached = songs(2, index => signedCover(NOW + TICKET_TTL_MS, String(index).repeat(43).slice(0, 43)));
        const h = harness(songs(2), snapshot(cached), () => NOW);
        const resource = createOnlineCollectionResource('k', h.deps);

        resource.ensure(descriptor({ trackCount: 2 }), {});
        await settle();

        expect(h.deps.getCollectionTracks).not.toHaveBeenCalled();
        expect(resource.getSnapshot().tracks).toHaveLength(2);
    });

    it('does not turn 300 dead covers into 300 reads', async () => {
        const cached = songs(300, () => signedCover(NOW - 11 * 60_000));
        const upstream = songs(300, () => signedCover(NOW + TICKET_TTL_MS));
        const h = harness(upstream, snapshot(cached, { nextOffset: 300, hasMore: false, total: 300 }), () => NOW);
        const resource = createOnlineCollectionResource('k', h.deps);

        resource.ensure(descriptor({ trackCount: 300 }), {});
        await settle();

        // The normal page reader takes over; its page count is bounded by the collection, not the covers.
        expect(h.deps.getCollectionTracks).toHaveBeenCalled();
        expect(h.pages.length).toBeGreaterThan(0);
        expect(h.pages.length).toBeLessThanOrEqual(4);
        expect(resource.getSnapshot().tracks).toHaveLength(300);
    });

    it('keeps handing a kept resource back once its covers (or the playlist cover) expired', async () => {
        vi.useFakeTimers();
        try {
            let time = NOW;
            const fresh = songs(2, () => signedCover(NOW + TICKET_TTL_MS));
            const detail = { ...descriptor({ trackCount: 2 }), coverUrl: signedCover(NOW + TICKET_TTL_MS) } as ProviderCollection;
            const h = harness(fresh, snapshot(fresh), () => time, {
                getCollectionDetail: vi.fn(async () => detail),
            });
            const resource = createOnlineCollectionResource('k', h.deps);
            resource.ensure(descriptor({ trackCount: 2 }), {});
            await settle();
            expect(resource.canReuse(descriptor({ trackCount: 2 }))).toBe(true);
            resource.pause();

            // Inside the renewal grace the rows and the detail stay reusable.
            time = NOW + TICKET_TTL_MS - 30_000;
            expect(resource.canReuse(descriptor({ trackCount: 2 }))).toBe(true);

            // Past `exp + 10 minutes` no renewal can succeed: the next open must read the collection.
            time = NOW + TICKET_TTL_MS + 11 * 60_000;
            expect(resource.canReuse(descriptor({ trackCount: 2 }))).toBe(false);
        } finally {
            vi.useRealTimers();
        }
    });

    it('hands the same resource back to a re-opened collection across a ticket expiry', async () => {
        vi.useFakeTimers();
        try {
            let time = NOW;
            const fresh = songs(3, () => signedCover(NOW + TICKET_TTL_MS));
            const h = harness(fresh, snapshot(fresh), () => time);
            const registry = createCollectionResourceRegistry({ releaseGraceMs: 0 });
            const create = () => createOnlineCollectionResource('k', h.deps);

            const first = registry.peekOrCreate('k', descriptor(), create);
            const release = registry.retain(first)!;
            first.ensure(descriptor(), {});
            await settle();
            release();
            vi.advanceTimersByTime(1);

            const early = registry.peekOrCreate('k', descriptor(), create);
            expect(early).toBe(first);
            registry.retain(early)!();
            vi.advanceTimersByTime(1);

            time = NOW + TICKET_TTL_MS;
            const late = registry.peekOrCreate('k', descriptor(), create);
            expect(late).toBe(first);
        } finally {
            vi.useRealTimers();
        }
    });
});
