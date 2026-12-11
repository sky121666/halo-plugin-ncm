import 'fake-indexeddb/auto';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
    noteSongPlayed, resetRecentPlays,
} from '../../../src/components/app/home/explore/recentPlays';
import { listenedSongsOf } from '../../../src/components/app/home/explore/ownSections';
import { createHaloOnlineProvider, registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { decodeResourceRef } from '../../../src/halo/resourceRef';
import { getOnlineMusicProvider, registerOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { declareSource, getSourceDeclaration } from '../../../src/services/onlineMusic/sourceDeclarations';
import { useExploreFeedStore } from '../../../src/stores/useExploreFeedStore';
import { useOnlineProviderAccountStore } from '../../../src/stores/useOnlineProviderAccountStore';
import type { UnifiedSong } from '../../../src/types';

const restore: Array<() => void> = [];

afterEach(() => {
    useExploreFeedStore.getState().clear();
    resetRecentPlays();
    restore.splice(0).reverse().forEach(fn => fn());
    vi.unstubAllGlobals();
});

const descriptor = (id: string, bound = true): HaloProviderDescriptorDto => ({
    id, displayName: id, order: 10, badge: { glyph: id[0]!, color: '#16A34A' }, enabled: true,
    playbackSurface: 'audio', accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'FIXED_UPSTREAM',
    capabilities: ['EXPLORE'], operations: ['EXPLORE_FEED', 'EXPLORE_SECTION_ITEMS'],
    authFlows: [], lyricFormats: [], supportsGuestPreflight: false,
    effective: {
        canPublicRead: true, canBind: true, canReadLibrary: bound, canWrite: false, bound,
        ownerKey: bound ? 'halo-owner' : 'guest', bindingId: bound ? 'binding' : null,
    },
});

function register(id: string) {
    const previousProvider = getOnlineMusicProvider(id);
    const previousDeclaration = getSourceDeclaration(id);
    const accountState = useOnlineProviderAccountStore.getState();
    const unregister = registerHaloOnlineProvider(descriptor(id));
    restore.push(() => {
        unregister();
        if (previousDeclaration) declareSource(id, previousDeclaration);
        if (previousProvider) registerOnlineMusicProvider(previousProvider);
        useOnlineProviderAccountStore.setState(accountState);
    });
    useOnlineProviderAccountStore.getState().setActiveProviderId(id);
}

const song = (providerId: string, id: string): UnifiedSong => ({
    id, name: `Played ${id}`, durationMs: 180_000, artists: [], album: { id: 'album', name: '' },
    sourceRef: { kind: 'online', providerId, mediaId: id },
});

const seedIds = (headers: Headers) => (headers.get('X-Music-Explore-Seeds') ?? '').split(',').filter(Boolean)
    .map(encoded => decodeResourceRef(encoded).itemId);

const item = (provider: string, id: string, title: string) => ({
    kind: 'song', song: { ref: { provider, serverId: null, kind: 'TRACK', itemId: id }, title, durationMs: 120_000 },
});

describe('Halo Explore from the Folia Web store', () => {
    it.each(['netease', 'qq'])('uses local listened input for %s first pages and keeps the two continuation calls distinct', async (provider) => {
        register(provider);
        const accountId = 'account';
        const firstSeed = provider === 'netease' ? '101' : 'QqFixture101';
        const secondSeed = provider === 'netease' ? '202' : 'QqFixture202';
        noteSongPlayed(song(provider, firstSeed), accountId);
        noteSongPlayed(song(provider, secondSeed), 'another-account');
        noteSongPlayed(song('kugou', 'OtherSource'), accountId);
        const cloud = song(provider, '701');
        if (cloud.sourceRef.kind === 'online') cloud.sourceRef.variant = 'cloud';
        noteSongPlayed(cloud, accountId);
        const listened = () => listenedSongsOf(provider, accountId);
        const calls: Array<{ view: string; cursor: string | null; seeds: string[]; session: string | null }> = [];
        let currentSeed = '';
        let round = 0;
        let failFirst = true;
        const fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = new URL(String(input), 'https://halo.example');
            const view = url.pathname.split('/').at(-1)!;
            const cursor = url.searchParams.get('cursor');
            const headers = new Headers(init?.headers);
            const seeds = seedIds(headers);
            const session = headers.get('X-Music-Explore-Session');
            calls.push({ view, cursor, seeds, session });
            expect(url.pathname).toBe(`/music/v1/explore/${provider}/${view}`);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding');
            expect(headers.get('X-Music-Expected-Owner')).toBe('halo-owner');
            expect(init?.cache).toBe('no-store');
            expect(init?.body).toBeUndefined();
            expect(String(input)).not.toContain('Explore-Seeds');
            if (view === 'section') {
                expect(cursor).toBe(`shelf-${round}`);
                return Response.json({ items: [item(provider, '504', 'More on the shelf')] });
            }
            if (cursor === `empty-${round}`) return Response.json({ sections: [], nextCursor: `page-${round}` });
            if (cursor === `page-${round}`) return Response.json({ sections: [{
                id: `similar-${round}`, title: `Similar to ${currentSeed}`, changesWithRead: true,
                items: [item(provider, round === 1 ? '801' : '802', `Recommendation ${currentSeed}`)],
            }], nextCursor: cursor });
            expect(cursor).toBeNull();
            if (failFirst) return Response.json({ error: 'upstream_unavailable' }, { status: 503 });
            currentSeed = seeds[0]!;
            round += 1;
            return Response.json({ sections: [{ id: 'first', title: 'First shelf', items: [item(provider, '502', 'Catalog track')],
                moreCursor: `shelf-${round}` }], nextCursor: `empty-${round}`, refreshReadsAnew: true });
        });
        vi.stubGlobal('fetch', fetch);

        const store = useExploreFeedStore.getState();
        const feed = () => useExploreFeedStore.getState().feed;
        store.show(`${provider}:${accountId}:en`, listened());
        await vi.waitFor(() => expect(feed()?.status).toBe('error'));
        failFirst = false;
        store.refresh(listened());
        await vi.waitFor(() => expect(feed()?.nextCursor).toBe('empty-1'));
        failFirst = true;
        store.refresh(listened());
        await vi.waitFor(() => expect(feed()?.refreshFailed).toBe(true));
        await store.loadMoreOf('first');
        expect(feed()?.sections[0]?.items).toHaveLength(2);
        await store.loadMore();
        expect(feed()?.sections.map(section => section.title)).toContain(`Similar to ${firstSeed}`);
        expect(feed()?.nextCursor).toBeUndefined();

        failFirst = false;
        noteSongPlayed(song(provider, secondSeed), accountId);
        store.refresh(listened());
        await vi.waitFor(() => expect(feed()?.sections.map(section => section.title)).toContain(`Similar to ${secondSeed}`));
        expect(feed()?.sections.flatMap(section => section.items).map(entry => entry.kind === 'song' ? entry.song.id : null))
            .not.toContain(secondSeed);
        const starts = calls.filter(call => call.cursor === null);
        expect(starts.map(call => call.seeds)).toEqual([[firstSeed], [firstSeed], [firstSeed], [secondSeed, firstSeed]]);
        expect(calls.filter(call => call.cursor !== null).map(({ view, cursor, seeds }) => ({ view, cursor, seeds }))).toEqual([
            { view: 'section', cursor: 'shelf-1', seeds: [] },
            { view: 'feed', cursor: 'empty-1', seeds: [] },
            { view: 'feed', cursor: 'page-1', seeds: [] },
            { view: 'feed', cursor: 'empty-2', seeds: [] },
            { view: 'feed', cursor: 'page-2', seeds: [] },
        ]);
        expect(calls[0]?.session).toMatch(/^member\.[a-f0-9]{32}$/);
        expect(new Set(calls.map(call => call.session)).size).toBe(1);
    });

    it('sends at most three public NetEase IDs and omits seed IDs for an anonymous QQ read', async () => {
        const fetch = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) => Response.json({ sections: [] }));
        vi.stubGlobal('fetch', fetch);
        const publicNetease = createHaloOnlineProvider(descriptor('netease', false), { authenticated: false });
        const publicQq = createHaloOnlineProvider(descriptor('qq', false), { authenticated: false });
        const local = { ...song('netease', '500'), sourceRef: { kind: 'local' as const, mediaId: 'private.flac' } };
        const privateTrack = { ...song('netease', '600'), sourceType: 'cloud' as const };
        await publicNetease.explore!.getFeed(undefined, [local, privateTrack, song('qq', '900'),
            ...['101', '101', '102', '103', '104', '105'].map(id => song('netease', id))]);
        await publicQq.explore!.getFeed(undefined, [song('qq', 'QqFixture101')]);
        const [netease, qq] = fetch.mock.calls.map(([, init]) => new Headers(init?.headers));
        expect(netease?.get('X-Music-Explore-Session')).toMatch(/^guest\.[a-f0-9]{32}$/);
        expect(seedIds(netease!)).toEqual(['101', '102', '103']);
        expect(seedIds(qq!)).toEqual([]);
    });
});
