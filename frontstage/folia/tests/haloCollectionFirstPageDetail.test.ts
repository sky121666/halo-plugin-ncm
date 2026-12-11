// AGPL-3.0 · A playlist's first page already carries its summary: the detail comes with the rows.
import { describe, expect, it, vi } from 'vitest';
import type { SongResult } from '../../../src/types';
import type { OmniPage, ProviderCollection } from '../../../src/types/onlineMusic';
import type { OnlineGridViewCollectionDescriptor } from '../../../src/library/core/collection/collection.contract';
import {
    createOnlineCollectionResource,
    type OnlineCollectionResourceDeps,
} from '../../../src/library/core/collection/resource/onlineCollectionResource.service';
import { ONLINE_TRACKS_CACHE_SCHEMA_VERSION, type OnlineTracksCacheEntry } from '../../../src/library/core/collection/resource/onlineCollectionCache.service';

// 歌单首屏：目录读取的同一份回答里已经带着歌单摘要（封面、简介、曲目总数），打开列表时不再
// 为这张歌单的详情单独读一次；只有回答里没有摘要（缓存命中、别的来源）才按原路补读详情。

const NOW = 1_700_000_000_000;

const song = (index: number): SongResult => ({
    id: `s-${index}`,
    name: `s ${index}`,
    artists: [],
    album: { id: 0, name: '' },
    durationMs: 1,
    sourceRef: { kind: 'online', providerId: 'netease', mediaId: `s-${index}` },
} as SongResult);

const descriptor = (overrides: Partial<OnlineGridViewCollectionDescriptor> = {}): OnlineGridViewCollectionDescriptor => ({
    source: 'online',
    providerId: 'netease',
    id: 'pl',
    name: 'Playlist',
    type: 'playlist',
    trackCount: 2,
    tracksUpdatedAt: NOW,
    ...overrides,
});

const emptyCache = (snapshotTime = NOW): OnlineTracksCacheEntry => ({
    tracks: [],
    snapshotTime,
    schemaVersion: ONLINE_TRACKS_CACHE_SCHEMA_VERSION,
    nextOffset: 0,
    hasMore: false,
    total: 0,
});

const settle = async () => {
    for (let i = 0; i < 60; i += 1) await Promise.resolve();
};

const harness = (
    page: OmniPage<SongResult>,
    detail: ProviderCollection | null,
): { deps: OnlineCollectionResourceDeps; getDetail: ReturnType<typeof vi.fn> } => {
    const getDetail = vi.fn(async () => detail);
    return {
        getDetail,
        deps: {
            getCollectionTracks: vi.fn(async () => page),
            getCollectionDetail: getDetail,
            getPersonalFm: vi.fn(async () => []),
            getDailySongs: vi.fn(async () => []),
            // 快照早于歌单版本，才会去读首页（否则走缓存分支）。
            readCache: vi.fn(async () => emptyCache(NOW - 1)),
            writeCache: vi.fn(async () => {}),
            wait: async () => {},
            now: () => NOW,
        },
    };
};

describe('Online collection first page with its summary', () => {
    it('fills the detail from the first page instead of reading the collection again', async () => {
        const summary = { ...descriptor(), coverUrl: 'https://cdn.example/pl.jpg', description: 'from the page' } as ProviderCollection;
        const h = harness({ items: [song(0), song(1)], total: 2, hasMore: false, nextOffset: 2, detail: summary }, null);
        const resource = createOnlineCollectionResource('k', h.deps);

        resource.ensure(descriptor(), {});
        await settle();

        expect(h.deps.getCollectionDetail).not.toHaveBeenCalled();
        expect(resource.getSnapshot().detail?.coverUrl).toBe('https://cdn.example/pl.jpg');
        expect(resource.getSnapshot().detail?.description).toBe('from the page');
        expect(resource.getSnapshot().detail?.trackCount).toBe(2);
        expect(resource.getSnapshot().tracks).toHaveLength(2);
    });

    it('reads the detail the old way when the page carries no summary', async () => {
        const summary = { ...descriptor(), coverUrl: 'https://cdn.example/pl.jpg' } as ProviderCollection;
        const h = harness({ items: [song(0)], total: 1, hasMore: false, nextOffset: 1 }, summary);
        const resource = createOnlineCollectionResource('k', h.deps);

        resource.ensure(descriptor(), {});
        await settle();

        expect(h.deps.getCollectionDetail).toHaveBeenCalledTimes(1);
        expect(resource.getSnapshot().detail?.coverUrl).toBe('https://cdn.example/pl.jpg');
    });
});
