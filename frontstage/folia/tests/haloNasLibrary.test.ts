// @vitest-environment jsdom

import 'fake-indexeddb/auto';
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useFoliumHomeNavigation } from '../../../src/components/app/home/useFoliumHomeNavigation';
import type { HomeViewModel } from '../../../src/components/app/home/buildHomeModel';
import { createOnlineGridViewCollection } from '../../../src/components/app/home/gridViewCollectionAdapters';
import i18n from '../../../src/i18n/config';
import { HaloNasHome, HALO_NAS_HOME_ID, useHaloNasHomeTab } from '../../../src/halo/HaloNasHome';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { setHaloProviderDescriptors } from '../../../src/halo/haloAuthFlows';
import { createHaloNasBrowser, getHaloNasHomeKey, renameHaloNasPlaylist, canRenameHaloNasPlaylist } from '../../../src/halo/haloNasLibrary';
import { NasPlaylistAddIncomplete } from '../../../src/halo/haloNasPlaylistCreation';
import { setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { mapPlaylist, mapTrack } from '../../../src/halo/haloProviderResources';
import { createHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import { encodeResourceRef, type ResourceKindName } from '../../../src/halo/resourceRef';
import { createLibraryMutationPort } from '../../../src/library/app/createLibraryMutationPort';
import { createCollectionMutationController } from '../../../src/library/core/collection/mutations/collectionMutations.service';
import { selectFoliumHomeTab, useFoliumHomeTabStore } from '../../../src/mods/folium/registries/homeTabs';
import { omni } from '../../../src/services/onlineMusic/omni';

const operations = [
    'BOUND_SERVER_PROFILE', 'BOUND_ALBUMS', 'BOUND_ARTISTS', 'BOUND_RANDOM_TRACKS',
    'PLAYLIST_RENAME', 'PLAYLIST_CREATE', 'PLAYLIST_ADD_TRACKS', 'PLAYLIST_TRACKS',
];

function descriptor(serverId: string, bindingId: string, canWrite = true): HaloProviderDescriptorDto {
    return {
        id: 'subsonic', displayName: 'OpenSubsonic / Navidrome', badge: { glyph: 'S', color: '#2563eb' },
        order: 20, enabled: true, playbackSurface: 'audio', accessModel: 'ACCOUNT_ONLY_WITH_SHOWCASE',
        serverModel: 'ADMIN_MANAGED_SERVER', capabilities: ['CATALOG', 'LIBRARY_READ', 'LIBRARY_WRITE'],
        operations, authFlows: [], lyricFormats: ['lrc'], supportsGuestPreflight: false,
        effective: { bound: true, bindingId, serverId, ownerKey: 'owner-a', canPublicRead: true, canBind: true, canReadLibrary: true, canWrite },
    };
}

function bind(serverId = 'nas-a', bindingId = 'binding-a', canWrite = true) {
    const desc = descriptor(serverId, bindingId, canWrite);
    setHaloProviderDescriptors([desc]);
    setActivePrivacyScope('owner-a', { subsonic: { serverId, bindingId, authzEpoch: 0 } });
    return desc;
}

const ref = (kind: ResourceKindName, itemId: string, serverId = 'nas-a') => ({ provider: 'subsonic', kind, itemId, serverId });
const track = (id: string, serverId = 'nas-a') => ({
    ref: ref('TRACK', id, serverId), title: `Song ${id}`, artists: [{ ref: ref('ARTIST', 'singer', serverId), name: 'Singer' }],
});
const playlist = (title: string, serverId = 'nas-a') => ({
    ref: ref('PLAYLIST', 'same-list', serverId), title, ownedByCaller: true,
});
const requestUrl = (input: RequestInfo | URL) => new URL(String(input), 'https://halo.example.test');

let root: Root | undefined;
let container: HTMLDivElement;

beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const config = document.createElement('script');
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ authenticated: true, ownerKey: 'owner-a' });
    document.body.append(config);
    container = document.createElement('div');
    document.body.append(container);
});

afterEach(() => {
    act(() => root?.unmount());
    root = undefined;
    setActivePrivacyScope('guest', {});
    setHaloProviderDescriptors([]);
    document.body.replaceChildren();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
});

async function click(label: string) {
    const button = [...container.querySelectorAll('button')].find(item => item.textContent?.trim() === label);
    expect(button, label).toBeDefined();
    await act(async () => button!.click());
}

describe('Halo NAS in Folia Web', () => {
    it('opens the home tab, renders profile and second pages, and uses the native player', async () => {
        bind('nas-a', 'binding-a', false);
        let draws = 0;
        const fetcher = vi.fn(async (input: RequestInfo | URL, init: RequestInit) => {
            const url = requestUrl(input);
            const offset = Number(url.searchParams.get('offset'));
            expect(url.searchParams.get('serverId')).toBe('nas-a');
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-a');
            expect(init.cache).toBe('no-store');
            expect(init.credentials).toBe('same-origin');
            expect(new Headers(init.headers).get('X-Music-Expected-Owner')).toBe('owner-a');
            switch (url.pathname.split('/').pop()) {
                case 'bound-server': return Response.json({
                    serverType: 'Navidrome', serverVersion: '0.60.1', username: 'Alice', musicFolderCount: 2,
                    openSubsonic: true, extensions: [{ name: 'songLyrics', versions: [1] }],
                });
                case 'bound-albums': return Response.json({
                    items: [{ ref: ref('ALBUM', `album-${offset}`), title: `Album ${offset}` }],
                    hasMore: !offset, nextOffset: offset ? 2 : 1,
                });
                case 'bound-artists': return Response.json({
                    items: [{ ref: ref('ARTIST', `artist-${offset}`), name: `Artist ${offset}` }],
                    hasMore: !offset, nextOffset: offset ? 2 : 1,
                });
                case 'bound-random-tracks': return Response.json({ items: [track(String(++draws))] });
                default: throw new Error(`Unexpected request ${url.pathname}`);
            }
        });
        vi.stubGlobal('fetch', fetcher);
        const open = vi.fn();
        const play = vi.fn();
        const model = { onOpenCollection: open, surfaceProps: { onPlayAll: play } } as unknown as HomeViewModel;
        function HomeEntry() {
            const key = useHaloNasHomeTab();
            const { activeEntry, extraTabs } = useFoliumHomeNavigation();
            return createElement('main', null, ...extraTabs.map(tab => createElement('button', { key: tab.id, onClick: tab.select }, tab.id)),
                key && activeEntry?.id === HALO_NAS_HOME_ID ? createElement(HaloNasHome, { key, model }) : null);
        }
        root = createRoot(container);
        await act(async () => root?.render(createElement(HomeEntry)));
        expect(fetcher).not.toHaveBeenCalled();
        await click(HALO_NAS_HOME_ID);
        expect(container.textContent).toContain('Navidrome 0.60.1');
        expect(container.textContent).toContain('服务器资料 · Alice');
        await click('加载更多');
        await click('Album 1');
        expect(open).toHaveBeenLastCalledWith(expect.objectContaining({ source: 'online', type: 'album', name: 'Album 1',
            providerData: expect.objectContaining({ serverId: 'nas-a', haloBindingId: 'binding-a' }) }));

        await click(HALO_NAS_HOME_ID);
        await click('歌手');
        await click('加载更多');
        await click('Artist 1');
        expect(open).toHaveBeenLastCalledWith(expect.objectContaining({ type: 'artist', name: 'Artist 1' }));

        await click(HALO_NAS_HOME_ID);
        await click('随机歌曲');
        expect(container.textContent).toContain('Song 1');
        await click('换一批');
        expect(container.textContent).toContain('Song 2');
        expect(container.textContent).not.toContain('Song 1');
        await click('播放全部');
        expect(play).toHaveBeenCalledWith([expect.objectContaining({ name: 'Song 2' })]);

        await act(async () => setActivePrivacyScope('guest', {}));
        expect(useFoliumHomeTabStore.getState().activeId).toBeNull();
        expect(selectFoliumHomeTab(HALO_NAS_HOME_ID)).toBe(false);
        expect(container.textContent).not.toContain('Song 2');
    });

    it('drops stale NAS responses and hides the tab without the required operation or server binding', async () => {
        const desc = bind();
        const api = createHaloNasBrowser()!;
        let respond: (response: Response) => void = () => { throw new Error('request not started'); };
        const fetcher = vi.fn(() => new Promise<Response>(resolve => { respond = resolve; }));
        vi.stubGlobal('fetch', fetcher);
        const pending = api.albums(0, 30, new AbortController().signal);
        bind('nas-b', 'binding-b');
        respond(Response.json({ items: [{ ref: ref('ALBUM', 'same-album'), title: 'From NAS A' }] }));
        await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
        await expect(api.albums(1, 30, new AbortController().signal)).rejects.toMatchObject({ name: 'AbortError' });
        expect(fetcher).toHaveBeenCalledTimes(1);

        setHaloProviderDescriptors([{ ...desc, effective: { ...desc.effective, bound: false, canPublicRead: true } }]);
        expect(getHaloNasHomeKey()).toBeNull();
        const now = bind('nas-b', 'binding-b');
        setHaloProviderDescriptors([{ ...now, operations: ['PLAYLIST_TRACKS'] }]);
        expect(getHaloNasHomeKey()).toBeNull();
    });

    it('renames the playlist from the current binding only and waits for confirmed readback', async () => {
        bind();
        const owned = mapPlaylist('subsonic', playlist('Before'), 'binding-a');
        const otherNas = mapPlaylist('subsonic', playlist('Older', 'nas-b'), 'binding-a');
        expect(canRenameHaloNasPlaylist(owned)).toBe(true);
        expect(canRenameHaloNasPlaylist({ ...owned, isOwned: false })).toBe(false);
        expect(canRenameHaloNasPlaylist(otherNas)).toBe(false);
        const fetcher = vi.fn(async (input: RequestInfo | URL, init: RequestInit) => {
            const url = requestUrl(input);
            expect(url.pathname.endsWith('/me/playlist-rename')).toBe(true);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-a');
            expect(url.searchParams.get('serverId')).toBe('nas-a');
            expect(new Headers(init.headers).get('X-Music-Request')).toBe('1');
            expect(JSON.parse(String(init.body))).toEqual({ playlistRef: encodeResourceRef(playlist('Before').ref), title: 'After' });
            return Response.json(playlist('After'));
        });
        vi.stubGlobal('fetch', fetcher);
        const refresh = vi.spyOn(omni, 'refreshProviderPlaylists').mockResolvedValue([]);
        const removeCacheEntry = vi.fn(async () => undefined);
        const controller = createCollectionMutationController({
            descriptor: createOnlineGridViewCollection(owned, 'subsonic'), resource: null, omni, removeCacheEntry,
            port: createLibraryMutationPort({
                t: i18n.t, surface: { onRefreshLocalSongs: vi.fn(), onRefreshUser: vi.fn(), localPlaylists: [], localSongs: [] },
                dialogs: { reorderPlaylist: vi.fn(), editEntity: vi.fn(), editCover: vi.fn(), organizeFolder: vi.fn(), matchSong: vi.fn() },
                navidromePlaylists: [], refreshNavidromePlaylists: vi.fn(async () => undefined),
            }),
        });
        expect(controller.getSnapshot().capabilities.rename.supported).toBe(true);
        await expect(controller.rename(' After ')).resolves.toEqual({ ok: true });
        expect(controller.getSnapshot().renamedTo).toBe('After');
        expect(refresh).toHaveBeenCalledWith('subsonic');
        expect(removeCacheEntry).toHaveBeenCalledOnce();
        controller.dispose();
        bind('nas-a', 'replacement');
        await expect(renameHaloNasPlaylist(owned, 'After')).rejects.toThrow();
        bind('nas-a', 'binding-a', false);
        await expect(renameHaloNasPlaylist(owned, 'After')).rejects.toThrow();
        expect(fetcher).toHaveBeenCalledTimes(1);
    });

    it('continues a partial first add from its confirmed prefix without creating a duplicate', async () => {
        const provider = createHaloOnlineProvider(bind());
        const create = provider.mutations!.createPlaylistWithSongs!;
        const selected = ['same', 'same', 'tail'].map(id => mapTrack('subsonic', track(id), 'binding-a'));
        const saved: ReturnType<typeof track>[] = [];
        const fetcher = vi.fn(async (input: RequestInfo | URL, init: RequestInit) => {
            const url = requestUrl(input);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-a');
            if (url.pathname.endsWith('/me/playlist')) return Response.json(playlist('Created'));
            if (url.pathname.includes('/catalog/')) return Response.json({ tracks: saved, hasMore: false, total: saved.length });
            if (url.pathname.endsWith('/me/playlist-tracks')) {
                const body = JSON.parse(String(init.body)) as { trackIds: string[]; playlistId: string };
                expect(body.playlistId).toBe('same-list');
                if (!saved.length) {
                    expect(body.trackIds).toEqual(['same', 'same', 'tail']);
                    saved.push(track('same'));
                    return Response.json({ error: 'upstream_unavailable' }, { status: 502 });
                }
                expect(body.trackIds).toEqual(['same', 'tail']);
                saved.push(...body.trackIds.map(id => track(id)));
                return Response.json({ ok: true });
            }
            throw new Error(`Unexpected ${url.pathname}`);
        });
        vi.stubGlobal('fetch', fetcher);
        await expect(create('Created', selected)).rejects.toBeInstanceOf(NasPlaylistAddIncomplete);
        await create('Created', selected);
        expect(saved.map(song => song.ref.itemId)).toEqual(['same', 'same', 'tail']);
        expect(fetcher.mock.calls.filter(([url]) => String(url).includes('/me/playlist?'))).toHaveLength(1);
        const otherNas = mapTrack('subsonic', track('same', 'nas-b'), 'binding-b');
        await expect(create('Wrong', [otherNas])).rejects.toThrow();
        const unscoped = mapTrack('subsonic', { ...track('same'), ref: { ...track('same').ref, serverId: null } });
        await expect(create('Wrong', [unscoped])).rejects.toThrow();
        expect(fetcher).toHaveBeenCalledTimes(5);
    });
});
