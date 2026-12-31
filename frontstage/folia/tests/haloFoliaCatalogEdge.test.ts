// AGPL-3.0 · Folia five-source catalog edge cases:
// empty / last pages, out-of-range reads, error retry and stale-data behavior.
import { describe, expect, it, vi } from 'vitest';
import { createHaloCatalog } from '../../../src/halo/haloProviderCatalog';
import { mapHaloPage, sliceHaloPage } from '../../../src/halo/haloProviderResources';
import type { HaloQuery } from '../../../src/halo/haloProviderCatalog';

const SOURCES = ['fnmusic', 'kugou', 'netease', 'qq', 'subsonic'] as const;

type ReadRef = (view: string, ref: unknown, suffix?: string, query?: HaloQuery, input?: unknown) => Promise<unknown>;

function track(provider: string, id: string) {
    return { ref: { provider, serverId: null, kind: 'TRACK', itemId: id }, title: `Track ${id}` };
}

function makeClient(providerId: string, overrides: {
    read?: (path: string, query?: HaloQuery) => Promise<unknown>;
    readRef?: ReadRef;
} = {}) {
    const read = overrides.read ?? (async () => ({}));
    const readRef = overrides.readRef ?? (async () => ({}));
    return {
        providerId,
        serverId: null,
        canSearch: true,
        canReadCatalog: true,
        canExplore: false,
        authenticated: false,
        canReadPersonalExplore: () => false,
        bindingId: () => 'bind-1',
        supports: () => true,
        read: vi.fn(read),
        readRef: vi.fn(readRef),
    } as unknown as Parameters<typeof createHaloCatalog>[0] & {
        read: ReturnType<typeof vi.fn>;
        readRef: ReturnType<typeof vi.fn>;
    };
}

describe('Folia catalog empty / last pages across the five sources', () => {
    it.each(SOURCES)('%s: playlist tracks terminate cleanly on an empty last page', async providerId => {
        const client = makeClient(providerId, {
            readRef: async () => ({ tracks: [], total: 2, hasMore: false, nextOffset: 2 }),
        });
        const { catalog } = createHaloCatalog(client);
        const page = await catalog.getPlaylistTracks!('pl-1', 50, 2);
        expect(page).toMatchObject({ items: [], total: 2, hasMore: false, nextOffset: 2 });
        expect(page.detail).toBeUndefined();
    });

    it.each(SOURCES)('%s: album tracks (paged backend) terminate on an empty last page', async providerId => {
        const client = makeClient(providerId, {
            readRef: async () => ({ items: [], total: 2, hasMore: false, nextOffset: 2 }),
        });
        const { catalog } = createHaloCatalog(client);
        await expect(catalog.getAlbumTracks!('al-1', 50, 2)).resolves.toMatchObject({
            items: [], total: 2, hasMore: false, nextOffset: 2,
        });
    });

    it.each(SOURCES)('%s: artist songs and albums terminate on an empty last page', async providerId => {
        const client = makeClient(providerId, {
            readRef: async () => ({ items: [], total: 1, hasMore: false, nextOffset: 1 }),
        });
        const { catalog } = createHaloCatalog(client);
        await expect(catalog.getArtistSongs!('ar-1', 50, 1)).resolves.toMatchObject({ items: [], hasMore: false, nextOffset: 1 });
        await expect(catalog.getArtistAlbums!('ar-1', 50, 1)).resolves.toMatchObject({ items: [], hasMore: false, nextOffset: 1 });
    });

    it.each(SOURCES)('%s: search hasMore falls back to total and the last page terminates', async providerId => {
        const client = makeClient(providerId, {
            read: async (_path, query) => {
                const offset = Number((query as Record<string, string>).offset);
                return { tracks: { items: offset === 0 ? [track(providerId, '1')] : [], total: 2 } };
            },
        });
        const { search } = createHaloCatalog(client);
        await expect(search!.searchSongs!('q', 50, 0)).resolves.toMatchObject({
            items: [{ name: 'Track 1' }], total: 2, hasMore: true, nextOffset: 1,
        });
        await expect(search!.searchSongs!('q', 50, 2)).resolves.toMatchObject({
            items: [], total: 2, hasMore: false, nextOffset: 2,
        });
    });

    it.each(SOURCES)('%s: empty search results for albums and playlists are terminal', async providerId => {
        const client = makeClient(providerId, {
            read: async () => ({ albums: { items: [] }, playlists: { items: [] } }),
        });
        const { search } = createHaloCatalog(client);
        await expect(search!.searchAlbums!('q', 50, 0)).resolves.toMatchObject({ items: [], hasMore: false });
        await expect(search!.searchPlaylists!('q', 50, 0)).resolves.toMatchObject({ items: [], hasMore: false });
    });
});

describe('Catalog pagination must not throw on out-of-range reads', () => {
    it('sliceHaloPage clamps nextOffset so a past-the-end read is an empty terminal page', () => {
        // A restored pagination cursor can point past a collection that shrank since it was saved.
        const page = sliceHaloPage([track('netease', '1'), track('netease', '2')], 100, 50);
        expect(page.items).toEqual([]);
        expect(page.hasMore).toBe(false);
        expect(() => mapHaloPage('netease', page, 100, song => song)).not.toThrow();
    });
});

describe('Catalog error retry and stale-data behavior', () => {
    it('a failed read is retried with no poisoned cache and the later page is returned', async () => {
        const client = makeClient('qq', {
            readRef: vi.fn()
                .mockRejectedValueOnce(new Error('upstream 503'))
                .mockResolvedValueOnce({ items: [track('qq', 'ok')], total: 1, hasMore: false, nextOffset: 1 }),
        });
        const { catalog } = createHaloCatalog(client);
        await expect(catalog.getArtistSongs!('ar-1', 50, 0)).rejects.toThrow('upstream 503');
        await expect(catalog.getArtistSongs!('ar-1', 50, 0)).resolves.toMatchObject({ items: [{ name: 'Track ok' }] });
        expect(client.readRef).toHaveBeenCalledTimes(2);
    });

    it('consecutive reads reflect the latest backend data instead of replaying an older page', async () => {
        const client = makeClient('kugou', {
            read: vi.fn()
                .mockResolvedValueOnce({ tracks: { items: [track('kugou', 'old')], total: 1 } })
                .mockResolvedValueOnce({ tracks: { items: [track('kugou', 'new')], total: 1 } }),
        });
        const { search } = createHaloCatalog(client);
        const first = await search!.searchSongs!('q', 50, 0);
        const second = await search!.searchSongs!('q', 50, 0);
        expect(first.items.map(song => song.name)).toEqual(['Track old']);
        expect(second.items.map(song => song.name)).toEqual(['Track new']);
    });
});
