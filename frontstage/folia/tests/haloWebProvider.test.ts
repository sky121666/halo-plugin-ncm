import 'fake-indexeddb/auto';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createOnlineGridViewCollection } from '../../../src/components/app/home/gridViewCollectionAdapters';
import { createArtistResource } from '../../../src/library/core/artist/artistResource.service';
import { createArtistResourceDeps } from '../../../src/library/core/artist/artistResourceDeps.service';
import { buildDuplicateOccurrences, entryKeyAt } from '../../../src/library/core/collection/collectionEntries';
import { collectionMutationDeps } from '../../../src/library/core/collection/mutations/collectionMutationDeps.service';
import { createCollectionMutationController } from '../../../src/library/core/collection/mutations/collectionMutations.service';
import { createCollectionResource } from '../../../src/library/core/collection/resource/createCollectionResource.service';
import { createRadioFeed } from '../../../src/library/core/home/online/onlineHomeFeeds.service';
import { onlineHomeFeedDeps } from '../../../src/library/core/home/online/onlineHomeFeedDeps.service';
import { createHaloOnlineProvider, registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { deserializeLibraryTrackToSong, serializeSongToLibraryTrack } from '../../../src/halo/haloLibrarySync';
import { decodeResourceRef, encodeResourceRef, type ResourceKindName } from '../../../src/halo/resourceRef';
import { omni } from '../../../src/services/onlineMusic/omni';
import { declaredParticipants, resolveParticipants } from '../../../src/services/onlineMusic/crossSource';
import { getOnlineMusicProvider, registerOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { getLegacySongResourceCacheKeys, getSongResourceCacheKey } from '../../../src/services/onlineMusic/resourceKeys';
import { declareSource, getSourceDeclaration } from '../../../src/services/onlineMusic/sourceDeclarations';
import { useOnlineProviderAccountStore } from '../../../src/stores/useOnlineProviderAccountStore';
import type { UnifiedSong } from '../../../src/types';
import { getLyricSource, getLyricSourceOwnAccess, registerLyricSource, registerLyricSourceAccess } from '../../../src/utils/lyrics/lyricSources';
import { normalizeNeteaseSong } from '../../../sources/netease/core/neteaseProvider';

const ucPath = '/apis/uc.api.music.5ee.net/v1alpha1/providers';
const restore: Array<() => void> = [];

afterEach(() => {
    restore.splice(0).reverse().forEach(fn => fn());
    vi.unstubAllGlobals();
});

const descriptor = (id: string, operations: string[], effective: Partial<HaloProviderDescriptorDto['effective']> = {}): HaloProviderDescriptorDto => ({
    id,
    displayName: id,
    badge: { glyph: id[0]!, color: '#16A34A' },
    order: 10,
    enabled: true,
    playbackSurface: 'audio',
    accessModel: id === 'subsonic' || id === 'fnmusic' ? 'ACCOUNT_ONLY_WITH_SHOWCASE' : 'PUBLIC_GUEST_AND_ACCOUNT',
    serverModel: id === 'subsonic' || id === 'fnmusic' ? 'ADMIN_MANAGED_SERVER' : 'FIXED_UPSTREAM',
    capabilities: ['AUTH', 'SEARCH', 'CATALOG', 'PLAYBACK', 'LYRICS', 'LIBRARY_READ', 'LIBRARY_WRITE', 'EXPLORE'],
    operations: ['AUTH', ...operations],
    authFlows: [],
    lyricFormats: ['lrc'],
    supportsGuestPreflight: false,
    effective: {
        canPublicRead: true,
        canBind: true,
        canReadLibrary: true,
        canWrite: false,
        bound: true,
        ownerKey: 'halo-owner-1',
        bindingId: 'binding-1',
        ...effective,
    },
});

const register = (desc: HaloProviderDescriptorDto) => {
    const previousProvider = getOnlineMusicProvider(desc.id);
    const previousDeclaration = getSourceDeclaration(desc.id);
    const previousLyricSource = getLyricSource(desc.id);
    const previousLyricAccess = getLyricSourceOwnAccess(desc.id);
    const accountState = useOnlineProviderAccountStore.getState();
    const unregister = registerHaloOnlineProvider(desc);
    restore.push(() => {
        unregister();
        if (previousDeclaration) declareSource(desc.id, previousDeclaration);
        if (previousProvider) registerOnlineMusicProvider(previousProvider);
        if (previousLyricSource) registerLyricSource(previousLyricSource);
        if (previousLyricAccess) registerLyricSourceAccess(desc.id, previousLyricAccess);
        useOnlineProviderAccountStore.setState(accountState);
    });
    useOnlineProviderAccountStore.getState().setActiveProviderId(desc.id);
};

const ref = (provider: string, kind: ResourceKindName, itemId: string, serverId: string | null = null) => ({
    provider, kind, itemId, serverId,
});

const track = (provider: string, id: string, serverId: string | null = null) => ({
    ref: ref(provider, 'TRACK', id, serverId),
    title: `Title ${id}`,
    artists: [{ ref: ref(provider, 'ARTIST', 'artist-1', serverId), name: 'Artist' }],
    album: { ref: ref(provider, 'ALBUM', 'album-1', serverId), title: 'Album' },
    durationMs: 120000,
    availabilityHint: 'FREE_FULL',
});

const response = (data: unknown, status = 200) => Response.json(data, { status });
const requestUrl = (input: RequestInfo | URL) => new URL(String(input), 'https://halo.example');

describe('Halo sources in the Folia Web UI', () => {
    it('keeps direct QQ and KuGou search available and requires a music account for federated search', () => {
        const ids = ['netease', 'qq', 'kugou'];
        for (const id of ids) {
            register(descriptor(id, ['SEARCH_TRACKS'], { ownerKey: 'guest', canReadLibrary: false, bound: false, bindingId: null }));
            expect(omni.getProviderSearchKinds(id)).toContain('song');
        }
        const rules = declaredParticipants('search').filter(rule => ids.includes(rule.sourceId));
        const participants = (signedIn: boolean) => resolveParticipants(rules, () => ({
            enabled: true, signedIn, availability: { configured: true },
        }), 'search').ready;
        expect(participants(false)).toEqual(['netease']);
        expect(participants(true).sort()).toEqual([...ids].sort());
    });

    it('only offers search kinds whose Halo methods can be opened', async () => {
        register(descriptor('subsonic', ['SEARCH_TRACKS', 'SEARCH_ALBUMS', 'ALBUM_TRACKS'], {
            serverId: 'nas-1', canPublicRead: false,
        }));
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = requestUrl(input);
            expect(url.pathname).toBe('/music/v1/search/subsonic');
            expect(url.searchParams.get('serverId')).toBe('nas-1');
            expect(url.searchParams.get('scope')).toBe('ALBUM');
            expect(url.searchParams.get('offset')).toBe('50');
            return response({ albums: { items: [], total: -1, hasMore: true, nextOffset: 73 } });
        }));
        expect(omni.getProviderSearchKinds('subsonic')).toEqual(['song', 'album']);
        const page = await omni.searchProviderCollections('subsonic', 'album', 'one & two', { limit: 50, offset: 50 });
        expect(page).toEqual({ items: [], hasMore: true, nextOffset: 73 });
    });

    it('loads the NAS artist page and continues across filtered albums with the resource server id', async () => {
        register(descriptor('fnmusic', ['ARTIST_DETAIL', 'ARTIST_TRACKS', 'ARTIST_ALBUMS', 'ALBUM_TRACKS'], {
            serverId: 'nas-1', canPublicRead: false,
        }));
        const requested: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = requestUrl(input);
            const [, , , , encoded, view] = url.pathname.split('/');
            const artistRef = decodeResourceRef(encoded!);
            expect(artistRef).toEqual(ref('fnmusic', 'ARTIST', 'artist-1', 'nas-1'));
            const offset = url.searchParams.get('offset') ?? '0';
            requested.push(`${view ?? 'detail'}:${offset}`);
            if (view === 'tracks') return response({ items: [track('fnmusic', 'song-1', 'nas-1')], hasMore: true, nextOffset: 30, total: -1 });
            if (view === 'albums' && offset === '0') return response({ items: [], hasMore: true, nextOffset: 61, total: -1 });
            if (view === 'albums' && offset === '61') return response({
                items: [{ ref: ref('fnmusic', 'ALBUM', 'b', 'nas-1'), title: 'Second page album' }],
                hasMore: false, total: 62,
            });
            if (view === undefined) return response({ summary: { ref: artistRef, name: 'Server artist' }, bio: 'Biography' });
            throw new Error(`Unexpected request ${url.pathname}${url.search}`);
        }));
        const song = getOnlineMusicProvider('fnmusic')!.normalizeSong(track('fnmusic', 'song-1', 'nas-1'));
        const { artists } = await omni.getSongCatalogRefs(song);
        const artist = artists[0]!;
        const input = createOnlineGridViewCollection({ id: artist.id, type: 'artist', name: artist.name }, 'fnmusic');
        const resource = createArtistResource('fnmusic:artist-1', input, createArtistResourceDeps(key => key));
        restore.push(() => resource.dispose());
        resource.ensure(input);
        await vi.waitFor(() => expect(resource.getSnapshot().albums.map(album => album.name)).toEqual(['Second page album']));
        expect(resource.getSnapshot()).toMatchObject({ status: 'ready', hasMoreSongs: true, detail: { name: 'Server artist' } });
        expect(requested).toEqual(['detail:0', 'tracks:0', 'albums:0', 'albums:61']);
    });

    it('reads daily recommendations and history through the bound KuGou radio page', async () => {
        const desc = descriptor('kugou', ['DAILY_TRACKS', 'HISTORY_ENTRIES', 'HISTORY_TRACKS']);
        register(desc);
        const requests: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = requestUrl(input);
            expect(url.searchParams.has('userId')).toBe(false);
            expect(url.pathname.startsWith(`${ucPath}/kugou/me/`)).toBe(true);
            const view = url.pathname.split('/').at(-1)!;
            requests.push(view);
            if (view === 'recommendations') return response({ items: [track('kugou', 'daily-1')] });
            if (view === 'history-entries') return response({ items: [{ id: 'opaque/date-1', label: '2026-12-09' }] });
            if (view === 'history-tracks') {
                expect(url.searchParams.get('entryId')).toBe('opaque/date-1');
                return response({ error: 'rebind_required', message: 'Expired binding' }, 403);
            }
            throw new Error(`Unexpected account request ${view}`);
        }));
        const resource = createRadioFeed(onlineHomeFeedDeps);
        resource.setOwner({ providerId: 'kugou', userId: 'platform-user' });
        await resource.ensure();
        expect(resource.getSnapshot()).toMatchObject({ loaded: true, data: { supportsDailySongs: true, dailyCount: 1, hasPersonalFm: false } });
        const daily = createOnlineGridViewCollection({ id: 'daily_recommendations', type: 'daily_recommendations', name: 'Daily' }, 'kugou');
        const dailyResource = createCollectionResource('kugou:daily', daily);
        const controller = createCollectionMutationController({
            ...collectionMutationDeps, descriptor: daily, resource: dailyResource, port: {}, currentUserId: 'platform-user',
        });
        const stop = controller.subscribe(() => undefined);
        restore.push(() => { stop(); controller.dispose(); dailyResource.dispose(); });
        await vi.waitFor(() => expect(controller.getSnapshot().dailyHistoryLabels).toEqual({ 'opaque/date-1': '2026-12-09' }));
        expect(controller.getSnapshot().dailyHistoryDates).toEqual(['opaque/date-1']);
        expect(await controller.setDailyDate('opaque/date-1')).toEqual({ ok: false, reason: 'failed' });
        expect(controller.getSnapshot().dailyDate).toBe('');
        await expect(omni.getRecommendationHistorySongs('opaque/date-1')).rejects.toMatchObject({ code: 'auth-required', httpStatus: 403 });
        expect(requests).toEqual(['recommendations', 'history-entries', 'history-tracks', 'history-tracks']);
    });

    it.each(['netease', 'qq', 'kugou', 'fnmusic', 'subsonic'])('distinguishes denied, expired and unbound %s profiles', async id => {
        const serverId = id === 'fnmusic' || id === 'subsonic' ? 'server-1' : undefined;
        const fetcher = vi.fn(async (input: RequestInfo | URL) => {
            const url = requestUrl(input);
            expect(url.pathname).toBe(`${ucPath}/${id}/me/profile`);
            expect(url.searchParams.get('serverId')).toBe(serverId ?? null);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            return response({ error: 'forbidden', message: 'Music account denied' }, 403);
        });
        vi.stubGlobal('fetch', fetcher);
        const auth = createHaloOnlineProvider(descriptor(id, ['PROFILE'], { serverId })).auth!;
        await expect(auth.getLoginStatus()).rejects.toMatchObject({ code: 'unavailable', httpStatus: 403 });
        fetcher.mockResolvedValueOnce(response({ error: 'rebind_required', message: 'Expired binding' }, 403));
        await expect(auth.getLoginStatus()).rejects.toMatchObject({ code: 'auth-required', httpStatus: 403 });
        const expired = descriptor(id, ['PROFILE'], { bound: true, canReadLibrary: false, serverId });
        await expect(createHaloOnlineProvider(expired).auth!.getLoginStatus()).resolves.toBeNull();
        const signedOut = descriptor(id, ['PROFILE'], { bound: false, canReadLibrary: false, bindingId: null });
        await expect(createHaloOnlineProvider(signedOut).auth!.getLoginStatus()).resolves.toBeNull();
        expect(fetcher).toHaveBeenCalledTimes(2);
    });

    it('uses the owner and continuation on QQ account pages and exposes edits for owned playlists', async () => {
        register(descriptor('qq', [
            'PROFILE', 'USER_PLAYLIST_PAGE', 'PLAYLIST_DETAIL', 'PLAYLIST_TRACKS',
            'TRACK_LIKE', 'LIKED_TRACK_IDS', 'TRACK_LIKE_STATUS', 'PLAYLIST_ADD_TRACKS', 'PLAYLIST_REMOVE_TRACKS',
        ], { canWrite: true }));
        const meRequests: string[] = [];
        const owned = { ref: ref('qq', 'PLAYLIST', '7000012'), title: 'Owned playlist', ownedByCaller: true, playlistKind: 'OWNED_ORDINARY' };
        const liked = { ref: ref('qq', 'PLAYLIST', 'liked-dir'), title: 'Liked playlist', ownedByCaller: true, metadata: { liked: true } };
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            const view = url.pathname.split('/').at(-1);
            expect(url.pathname.startsWith(`${ucPath}/qq/me/`)).toBe(true);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('halo-owner-1');
            if (view === 'profile') return response({ accountId: 'qq-user', nickname: 'QQ user' });
            if (view === 'playlists') {
                const offset = url.searchParams.get('offset');
                meRequests.push(`playlists:${offset}`);
                if (offset === '0') return response({ items: [liked], hasMore: true, nextOffset: 53 });
                if (offset === '53') return response({ items: [owned], hasMore: false, total: 54 });
            }
            if (view === 'likes') return response({ ids: ['liked-song'], whole: false });
            if (view === 'like-status') {
                expect(url.searchParams.getAll('id')).toEqual(['liked-song', 'not-liked', 'unknown']);
                return response({ states: { 'liked-song': true, 'not-liked': false } });
            }
            if (view === 'playlist-tracks') {
                expect(init?.method).toBe('DELETE');
                expect(new Headers(init?.headers).get('X-Music-Request')).toBe('1');
                expect(JSON.parse(String(init?.body))).toEqual({ playlistId: '7000012', trackIds: ['remove-me'] });
                return response({ error: 'forbidden', message: 'Track edit denied' }, 403);
            }
            throw new Error(`Unexpected QQ request ${url.pathname}${url.search}`);
        }));
        expect(await omni.readAccount('qq', 'start')).toBe('read');
        expect(meRequests).toEqual(['playlists:0', 'playlists:53']);
        const song = getOnlineMusicProvider('qq')!.normalizeSong(track('qq', 'remove-me'));
        const collections = omni.getActiveProviderSummary()?.collections ?? [];
        expect(omni.getPlaylistsForSong(song).map(playlist => playlist.id)).toEqual(['7000012']);
        expect(omni.canEditCollectionTracks(collections[0]!)).toBe(true); // The liked list removes by unliking the song.
        expect(omni.canEditCollectionTracks(collections[1]!)).toBe(true);
        const check = getOnlineMusicProvider('qq')!.library!.areSongsLiked!;
        expect(await check(['liked-song', 'not-liked', 'unknown'])).toEqual({ 'liked-song': true, 'not-liked': false });
        await expect(omni.updateCollectionTracks(collections[1]!, 'del', [song])).rejects.toMatchObject({
            code: 'unavailable', httpStatus: 403,
        });
    });

    it('opens a public QQ playlist while the same binding cannot read its own playlist index', async () => {
        const provider = createHaloOnlineProvider(descriptor('qq', ['PLAYLIST_DETAIL', 'PLAYLIST_TRACKS']));
        const catalog = provider.catalog!;
        const playlistRef = ref('qq', 'PLAYLIST', '7000000001');
        const publicPlaylist = provider.normalizeCollection!({ ref: playlistRef, title: 'Shared playlist' }, 'playlist');
        const personalPlaylist = {
            ...publicPlaylist, isOwned: true,
            providerData: { ...publicPlaylist.providerData, haloBindingId: 'binding-1', isPrivate: true },
        };
        const seen: Array<string | null> = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            expect(url.pathname).toBe(`/music/v1/catalog/${encodeResourceRef(playlistRef)}`);
            const binding = url.searchParams.get('expectedBindingId');
            seen.push(binding);
            if (binding) {
                expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('halo-owner-1');
                return response({ error: 'rate_limited', message: 'QQ Music rate limited' }, 429);
            }
            return response({ summary: { ref: playlistRef, title: 'Shared playlist' },
                tracks: [track('qq', 'public-song')], total: 1, hasMore: false, nextOffset: 1 });
        }));

        await expect(catalog.getPlaylistDetail!(publicPlaylist.id, publicPlaylist)).resolves.toMatchObject({ name: 'Shared playlist' });
        await expect(catalog.getPlaylistTracks!(publicPlaylist.id, 1, 0, publicPlaylist)).resolves.toMatchObject({
            items: [expect.objectContaining({ id: 'public-song' })],
        });
        await expect(catalog.getPlaylistTracks!(personalPlaylist.id, 1, 0, personalPlaylist)).rejects.toMatchObject({ httpStatus: 429 });
        expect(seen).toEqual([null, null, 'binding-1']);
    });

    it('uses the playlist kind when Folia offers subscription and track editing actions', async () => {
        register(descriptor('qq', ['EXPLORE_FEED', 'PLAYLIST_TRACKS', 'PLAYLIST_ADD_TRACKS', 'PLAYLIST_REMOVE_TRACKS',
            'PLAYLIST_SUBSCRIBE', 'PLAYLIST_SUBSCRIPTION_STATUS'], { canWrite: true }));
        const provider = getOnlineMusicProvider('qq')!;
        const toplist = { ref: ref('qq', 'PLAYLIST', 'toplist-26-2026_49'), title: 'Chart' };
        const algorithm = { ref: ref('qq', 'PLAYLIST', '700001'), title: 'Algorithm', playlistKind: 'ALGORITHMIC' };
        const radio = { ref: ref('qq', 'PLAYLIST', 'radio-200'), title: 'Radio' };
        const writes: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            if (url.pathname === '/music/v1/explore/qq/feed') {
                return response({ sections: [{ id: 'qq', title: 'QQ', items: [toplist, algorithm, radio].map(
                    playlist => ({ kind: 'collection', playlist }),
                ) }] });
            }
            expect(url.pathname).toBe(`${ucPath}/qq/me/subscribe`);
            expect(JSON.parse(String(init?.body))).toEqual({ playlistId: '700001' });
            writes.push(init?.method ?? '');
            return response({ ok: true });
        }));
        const feed = await provider.explore!.getFeed();
        const collections = feed.sections[0]!.items.flatMap(item => item.kind === 'collection' ? [item.collection] : []);
        expect(collections.map(collection => omni.canSubscribeCollection(collection))).toEqual([false, true, false]);
        expect(collections.map(collection => omni.canEditCollectionTracks(collection))).toEqual([false, false, false]);
        await omni.subscribe(collections[1]!, false);
        await omni.subscribe(collections[1]!, true);
        await expect(omni.subscribe(collections[0]!, true)).rejects.toMatchObject({ code: 'unsupported' });
        expect(writes).toEqual(['DELETE', 'POST']);

        const owned = { ref: ref('qq', 'PLAYLIST', '700002'), title: 'Owned', ownedByCaller: true };
        for (const [playlistKind, editable] of [['OWNED_ORDINARY', true], ['OWNED_SYSTEM', false]] as const) {
            const playlist = provider.normalizeCollection!({ ...owned, playlistKind }, 'playlist');
            expect(omni.canEditCollectionTracks(playlist)).toBe(editable);
            expect(provider.mutations!.canAddToPlaylist!(playlist)).toBe(editable);
            expect(omni.canSubscribeCollection(playlist)).toBe(false);
        }
    });

    it.each(['netease', 'kugou'])('keeps %s cloud browsing but skips audio requests when the site disables playback', async id => {
        const provider = createHaloOnlineProvider({
            ...descriptor(id, ['CLOUD_COLLECTION', 'CLOUD_TRACKS', 'CLOUD_PLAYBACK', 'PLAYBACK', 'TRACK_DETAIL']),
            cloudPlaybackEnabled: false, cloudTrackDelivery: 'PROXY',
        });
        const fetcher = vi.fn(async () => response({ item: { id: 'my-cloud', title: '音乐云盘' } }));
        vi.stubGlobal('fetch', fetcher);
        const collection = await provider.library!.getCloudCollection!({ id: 'me', nickname: 'Me' });
        expect(collection?.description).toContain('仍可浏览');
        const row = provider.normalizeSong({ ...track(id, '123'), ref: ref(id, 'CLOUD_TRACK', '123') });
        expect(provider.playback!.getAvailability!(row)).toMatchObject({ state: 'unknown', label: '云盘仅可浏览' });
        await expect(provider.playback!.getAudioSource(row, 'standard')).rejects.toMatchObject({ httpStatus: 403 });
        expect(fetcher).toHaveBeenCalledTimes(1);
    });

    it('stops stale cloud requests only after an explicit site denial, until the provider refreshes', async () => {
        const desc = { ...descriptor('netease', ['PLAYBACK', 'CLOUD_PLAYBACK', 'TRACK_DETAIL', 'CLOUD_COLLECTION', 'CLOUD_TRACKS']),
            cloudPlaybackEnabled: true, cloudTrackDelivery: 'PROXY' as const };
        const provider = createHaloOnlineProvider(desc);
        const song = provider.normalizeSong({ ...track('netease', '123'), ref: ref('netease', 'CLOUD_TRACK', '123') });
        const fetcher = vi.fn()
            .mockResolvedValueOnce(response({ error: 'forbidden' }, 403))
            .mockResolvedValueOnce(response({ error: 'cloud_playback_disabled' }, 403))
            .mockResolvedValueOnce(response({ item: { id: 'cloud' } }))
            .mockResolvedValueOnce(response({ status: 'FULL', url: 'https://audio.invalid/song', actualQuality: 'standard' }))
            .mockResolvedValueOnce(response({ status: 'FULL', url: '/music/v1/media/renewed', actualQuality: 'standard' }));
        vi.stubGlobal('fetch', fetcher);
        const play = () => provider.playback!.getAudioSource(song, 'standard');
        await expect(play()).rejects.toMatchObject({ httpStatus: 403 });
        await expect(play()).rejects.toMatchObject({ httpStatus: 403 });
        expect(fetcher).toHaveBeenCalledTimes(2);
        await expect(play()).rejects.toMatchObject({ httpStatus: 403 });
        expect(fetcher).toHaveBeenCalledTimes(2);
        expect(provider.playback!.getAvailability!(song).label).toContain('仅可浏览');
        expect((await provider.library!.getCloudCollection!({ id: 'me', nickname: 'Me' }))?.description).toContain('仍可浏览');
        const ordinary = provider.normalizeSong(track('netease', '123'));
        expect(await provider.playback!.getAudioSource(ordinary, 'standard')).toMatchObject({ url: 'https://audio.invalid/song' });
        expect(await createHaloOnlineProvider(desc).playback!.getAudioSource(song, 'standard')).toMatchObject({ url: '/music/v1/media/renewed' });
    });

    it('opens NetEase cloud and listening rank rows with the current binding', async () => {
        const netease = descriptor('netease', [
            'PROFILE', 'TRACK_DETAIL', 'PLAYBACK', 'LYRICS', 'CLOUD_TRACK_DETAIL', 'CLOUD_PLAYBACK', 'CLOUD_LYRICS',
            'CLOUD_COLLECTION', 'CLOUD_TRACKS', 'LISTENING_RANK_COLLECTIONS', 'LISTENING_RANK_TRACKS',
            'PERSONAL_FM', 'PERSONAL_FM_MODES', 'PERSONAL_FM_CATALOG',
        ]);
        netease.cloudTrackDelivery = 'PROXY';
        register(netease);
        const cloudRow = { ...track('netease', 'cloud-song-7'), ref: ref('netease', 'CLOUD_TRACK', 'cloud-song-7') };
        const playRequests: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('halo-owner-1');
            expect(url.searchParams.has('userId')).toBe(false);
            if (url.pathname.endsWith('/me/profile')) return response({ accountId: 'owner-cloud', nickname: 'Cloud owner' });
            if (url.pathname.endsWith('/me/cloud')) return response({ item: { id: 'my-cloud', title: 'Cloud collection', trackCount: 1 } });
            if (url.pathname.endsWith('/me/cloud-tracks')) return response({ items: [cloudRow], hasMore: false, total: 1 });
            if (url.pathname.endsWith('/me/listening-ranks')) return response({ items: [{ range: 'week', title: 'Week', trackCount: 1 }] });
            if (url.pathname.endsWith('/me/listening-rank-tracks')) {
                expect(url.searchParams.get('range')).toBe('week');
                return response({ items: [
                    { ...track('netease', 'ranked-song'), metadata: { listenCount: 5 } },
                    { ...cloudRow, metadata: { listenCount: 3 } },
                ], total: 2, hasMore: false });
            }
            if (url.pathname.endsWith('/me/personal-fm-catalog')) return response({
                modes: [{ id: 'SCENE_RCMD', label: 'Scene', keywords: ['scene'] }],
                scenes: [{ id: 'work', category: 'activity', label: 'Working' }], categories: [{ id: 'activity', label: 'Activity' }],
            });
            if (url.pathname.endsWith('/me/personal-fm')) {
                expect(url.searchParams.get('mode')).toBe('SCENE_RCMD');
                expect(url.searchParams.get('submode')).toBe('work');
                return response({ items: [track('netease', 'fm-7')] });
            }
            const [, , , view, encoded] = url.pathname.split('/');
            expect(decodeResourceRef(encoded!)).toEqual(cloudRow.ref);
            playRequests.push(view!);
            if (view === 'play') return response({ status: 'FULL', url: '/music/v1/media/private', actualQuality: 'standard' });
            if (view === 'lyrics') return response({ instrumental: true, tracks: [] });
            throw new Error(`Unexpected cloud request ${url.pathname}${url.search}`);
        }));
        expect(await omni.readAccount('netease', 'start')).toBe('read');
        const collections = omni.getActiveProviderSummary()?.collections ?? [];
        expect(collections.map(collection => collection.type)).toEqual(['cloud', 'listening_rank']);
        expect(collections[0]?.description).toContain('由站点转发');
        const cloud = await omni.getCollectionTracks(collections[0]!, { limit: 150, offset: 0 });
        expect(cloud.items[0]?.sourceRef).toMatchObject({ kind: 'online', variant: 'cloud', mediaId: 'cloud-song-7' });
        const serialized = serializeSongToLibraryTrack('online:netease:cloud-song-7', cloud.items[0]!);
        expect(serialized?.opaqueIds?.haloBindingId).toBe('binding-1');
        const restored = deserializeLibraryTrackToSong(serialized!);
        const current = getOnlineMusicProvider('netease')!;
        expect(await current.playback!.getAudioSource(restored, 'standard')).toMatchObject({ url: '/music/v1/media/private' });
        expect(await current.lyrics!.getLyrics(restored)).toMatchObject({ isPureMusic: true });
        expect(playRequests).toEqual(['play', 'lyrics']);
        const changedBinding = createHaloOnlineProvider({ ...netease, effective: { ...netease.effective, bindingId: 'new-binding' } });
        await expect(changedBinding.playback!.getAudioSource(restored, 'standard')).rejects.toMatchObject({ code: 'auth-required' });
        const ranking = await omni.getCollectionTracks(collections[1]!, { limit: 20, offset: 0 });
        expect(ranking.items[0]).toMatchObject({ id: 'ranked-song', listenCount: 5 });
        expect(ranking.items[1]).toMatchObject({
            id: cloud.items[0]!.id, listenCount: 3,
            sourceRef: { variant: 'cloud', mediaId: 'cloud-song-7', providerData: { haloBindingId: 'binding-1' } },
        });
        expect((await omni.getPersonalFmCatalog('netease')).scenes[0]).toMatchObject({ id: 'work', labelFallback: 'Working' });
        expect((await omni.getPersonalFm({ mode: 'SCENE_RCMD', submode: 'work' }))[0]?.id).toBe('fm-7');
    });

    it('keeps NetEase cloud variants usable from a personal playlist after serialization', async () => {
        const netease = descriptor('netease', [
            'PROFILE', 'USER_PLAYLIST_PAGE', 'PLAYLIST_DETAIL', 'PLAYLIST_TRACKS',
            'TRACK_DETAIL', 'PLAYBACK', 'CLOUD_TRACK_DETAIL', 'CLOUD_PLAYBACK',
        ]);
        register(netease);
        const native = [
            { id: 101, name: 'Catalog', t: 0 },
            { id: 201, name: 'Uploaded', t: 1 },
            { id: 302, name: 'Matched upload', t: 2 },
        ].map(normalizeNeteaseSong);
        expect(native.map(song => [song.id, song.variant])).toEqual([
            ['101', undefined], ['201', 'cloud'], ['302', 'cloud'],
        ]);
        const rows = [track('netease', '101'), ...['201', '302', '203'].map(id => ({
            ...track('netease', id), ref: ref('netease', 'CLOUD_TRACK', id),
        }))];
        const summary = { ref: ref('netease', 'PLAYLIST', '52'), title: 'My playlist', ownedByCaller: true };
        const requests: string[] = [];
        const fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('halo-owner-1');
            if (url.pathname.endsWith('/me/profile')) return response({ accountId: '17', nickname: 'Owner' });
            if (url.pathname.endsWith('/me/playlists')) return response({ items: [summary], hasMore: false, nextOffset: 1 });
            const [, , , view, encoded] = url.pathname.split('/');
            const requestedRef = decodeResourceRef(encoded!);
            if (requestedRef.kind === 'PLAYLIST') return response({ summary, tracks: rows, hasMore: false, nextOffset: 4 });
            expect(requestedRef).toEqual(ref('netease', 'CLOUD_TRACK', '302'));
            requests.push(view!);
            if (view === 'catalog') return response(rows[2]);
            if (view === 'play') return response({ status: 'FULL', url: '/music/v1/media/private', actualQuality: 'standard' });
            throw new Error(`Unexpected request ${url.pathname}`);
        });
        vi.stubGlobal('fetch', fetch);

        expect(await omni.readAccount('netease', 'start')).toBe('read');
        const provider = getOnlineMusicProvider('netease')!;
        const { items: [playlist] } = await provider.library!.getUserPlaylists('17', 20, 0);
        const { items } = await omni.getCollectionTracks(playlist!, { limit: 20, offset: 0 });
        expect(items.slice(0, 3).map(song => {
            const source = song.sourceRef?.kind === 'online' ? song.sourceRef : undefined;
            return [source?.mediaId, source?.variant];
        })).toEqual(native.map(song => [song.id, song.variant]));
        expect(items[0]).toMatchObject({ id: '101', album: { catalogRef: { kind: 'album' } } });
        expect(items[3]?.sourceRef).toMatchObject({ kind: 'online', variant: 'cloud', mediaId: '203' });
        for (const song of items.slice(1)) {
            expect(song.sourceRef).toMatchObject({ kind: 'online', providerData: { haloBindingId: 'binding-1' } });
        }
        const song = items[2]!;
        const saved = serializeSongToLibraryTrack('owner-track', song);
        expect(saved?.opaqueIds?.haloBindingId).toBe('binding-1');
        const restored = deserializeLibraryTrackToSong(saved!);
        expect(await provider.playback!.getSongDetail!(restored.id)).toMatchObject({ id: song.id, itemKind: 'cloud' });
        expect(await provider.playback!.getAudioSource(restored, 'standard')).toMatchObject({ url: '/music/v1/media/private' });
        expect(requests).toEqual(['catalog', 'play']);
        const changedBinding = createHaloOnlineProvider({ ...netease, effective: { ...netease.effective, bindingId: 'new-binding' } });
        const count = fetch.mock.calls.length;
        await expect(changedBinding.playback!.getAudioSource(restored, 'standard')).rejects.toMatchObject({ code: 'auth-required' });
        expect(fetch).toHaveBeenCalledTimes(count);
    });

    it('does not share media cache keys across NAS servers or reuse catalog audio for cloud tracks', () => {
        const subsonic = createHaloOnlineProvider(descriptor('subsonic', ['PLAYBACK'], { serverId: 'nas-1' }));
        const first = subsonic.normalizeSong(track('subsonic', 'duplicate', 'nas-1'));
        const second = subsonic.normalizeSong(track('subsonic', 'duplicate', 'nas-2'));
        expect(getSongResourceCacheKey('audio', first)).not.toBe(getSongResourceCacheKey('audio', second));
        const netease = createHaloOnlineProvider(descriptor('netease', ['PLAYBACK', 'CLOUD_PLAYBACK']));
        const regular = track('netease', '123');
        const cloud = netease.normalizeSong({ ...regular, ref: ref('netease', 'CLOUD_TRACK', '123') });
        expect(getSongResourceCacheKey('audio', cloud)).not.toBe(getSongResourceCacheKey('audio', netease.normalizeSong(regular)));
        expect(getLegacySongResourceCacheKeys('audio', cloud)).toEqual([]);
    });

    it('opens Subsonic albums with their server id and submits only the supported album subscription', async () => {
        register(descriptor('subsonic', [
            'SEARCH_TRACKS', 'SEARCH_ALBUMS', 'ALBUM_TRACKS', 'ALBUM_SUBSCRIPTION_STATUS', 'ALBUM_SUBSCRIBE',
        ], { serverId: 'nas-1', canPublicRead: false, canWrite: true }));
        const calls: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            const view = url.pathname.split('/').at(-1)!;
            calls.push(view);
            if (view === 'subsonic') return response({ albums: { items: [{ ref: ref('subsonic', 'ALBUM', 'album-1', 'nas-1'), title: 'Album' }], hasMore: false } });
            if (view === 'tracks') {
                expect(decodeResourceRef(url.pathname.split('/').at(-2)!)).toEqual(ref('subsonic', 'ALBUM', 'album-1', 'nas-1'));
                return response({ items: [track('subsonic', 'single', 'nas-1')], hasMore: false, total: 1 });
            }
            expect(url.searchParams.get('serverId')).toBe('nas-1');
            if (view === 'subscription-status') {
                expect(url.searchParams.get('kind')).toBe('album');
                expect(url.searchParams.get('itemId')).toBe('album-1');
                return response({ subscribed: false });
            }
            if (view === 'subscribe-album') {
                expect(init?.method).toBe('POST');
                expect(JSON.parse(String(init?.body))).toEqual({ albumId: 'album-1' });
                return response({ ok: true });
            }
            throw new Error(`Unexpected Subsonic request ${url.pathname}`);
        }));
        const { items: [album] } = await omni.searchProviderCollections('subsonic', 'album', 'Album', { limit: 20, offset: 0 });
        expect((await omni.getCollectionTracks(album!, { limit: 20, offset: 0 })).items[0]?.id).toBe('single');
        expect(await omni.getSubscriptionStatus(album!)).toBe(false);
        expect(omni.canSubscribeCollection(album!)).toBe(true);
        await omni.subscribe(album!, true);
        expect(omni.canSubscribeCollection({ ...album!, type: 'playlist' })).toBe(false);
        const newServer = createHaloOnlineProvider(descriptor('subsonic', ['ALBUM_SUBSCRIBE'], {
            serverId: 'nas-2', canPublicRead: false, canWrite: true,
        }));
        await expect(newServer.mutations!.subscribeAlbum!(album!.id, true)).rejects.toMatchObject({ code: 'auth-required' });
        expect(calls).toEqual(['subsonic', 'tracks', 'subscription-status', 'subscribe-album']);
    });

    it('revalidates and deletes only the selected duplicate NAS playlist row', async () => {
        register(descriptor('subsonic', ['PLAYLIST_TRACKS', 'PLAYLIST_REMOVE_TRACKS'], {
            serverId: 'nas-1', canPublicRead: false, canWrite: true,
        }));
        const playlistRef = ref('subsonic', 'PLAYLIST', 'pl+1', 'nas-1');
        const summary = { ref: playlistRef, title: 'Duplicates', ownedByCaller: true };
        const encodedPlaylist = encodeResourceRef(playlistRef);
        const row = (index: number, revision: string) => ({
            ...track('subsonic', 'same/id', 'nas-1'),
            opaqueIds: { playlistRowRef: encodedPlaylist, playlistRowIndex: String(index), playlistRowRevision: revision },
        });
        const calls: string[] = [];
        let revision = 'original';
        let conflictOnDelete = false;
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            if (url.pathname.endsWith(`/catalog/${encodedPlaylist}`)) {
                const offset = url.searchParams.get('offset');
                calls.push(`catalog:${offset}`);
                expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
                return response({ summary, tracks: offset === '3' ? [row(3, revision)] : [row(1, revision), row(3, revision)], hasMore: false, total: 4 });
            }
            expect(url.pathname).toBe(`${ucPath}/subsonic/me/playlist-tracks`);
            expect(init?.method).toBe('DELETE');
            expect(url.searchParams.get('serverId')).toBe('nas-1');
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('halo-owner-1');
            expect(init?.cache).toBe('no-store');
            expect(JSON.parse(String(init?.body))).toEqual({
                playlistId: 'pl+1', indices: [3], trackIds: ['same/id'], expectedPlaylistRevision: 'original',
            });
            calls.push('delete:3');
            return conflictOnDelete ? response({ error: 'conflict', message: 'Refresh the playlist.' }, 409) : response({ ok: true });
        }));
        const playlist = getOnlineMusicProvider('subsonic')!.normalizeCollection!(summary, 'playlist');
        const page = await omni.getCollectionTracks(playlist, { offset: 0, limit: 150 });
        expect(new Set(page.items.map(song => song.collectionRowId)).size).toBe(2);
        await omni.updateCollectionTracks(playlist, 'del', [page.items[1]!]);
        expect(calls).toEqual(['catalog:0', 'catalog:3', 'delete:3']);
        conflictOnDelete = true;
        await expect(omni.updateCollectionTracks(playlist, 'del', [page.items[1]!])).rejects.toMatchObject({ httpStatus: 409 });
        expect(calls).toEqual(['catalog:0', 'catalog:3', 'delete:3', 'catalog:3', 'delete:3']);
        revision = 'changed';
        await expect(omni.updateCollectionTracks(playlist, 'del', [page.items[1]!])).rejects.toMatchObject({ httpStatus: 409 });
        expect(calls).toEqual(['catalog:0', 'catalog:3', 'delete:3', 'catalog:3', 'delete:3', 'catalog:3']);
    });

    it('keeps the original KuGou row when deleting a duplicate from a later page', async () => {
        register(descriptor('kugou', ['PLAYLIST_TRACKS', 'PLAYLIST_REMOVE_TRACKS'], { canWrite: true }));
        const provider = getOnlineMusicProvider('kugou')!;
        const playlistRef = ref('kugou', 'PLAYLIST', 'owned_gid');
        const encodedPlaylist = encodeResourceRef(playlistRef);
        const summary = { ref: playlistRef, title: 'Duplicates', ownedByCaller: true, playlistKind: 'OWNED_ORDINARY' };
        const hash = 'ABCDEF0123456789ABCDEF0123456789';
        const row = (index: number, rowId: string) => ({
            ...track('kugou', hash), opaqueIds: {
                playlistRowRef: encodedPlaylist, playlistRowIndex: String(index), playlistRowRevision: '17', playlistRowId: rowId,
            },
        });
        const requests: string[] = [];
        let removed = false;
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            if (url.pathname.endsWith(`/catalog/${encodedPlaylist}`)) {
                const offset = url.searchParams.get('offset');
                requests.push(`catalog:${offset}`);
                if (removed) return response({ summary, tracks: [row(0, 'file-73')], hasMore: false, nextOffset: 3, total: 3 });
                return offset === '0'
                    ? response({ summary, tracks: [row(0, 'file-73')], hasMore: true, nextOffset: 3, total: 4 })
                    : response({ summary, tracks: [row(3, 'file-75')], hasMore: false, nextOffset: 4, total: 4 });
            }
            expect(url.pathname).toBe(`${ucPath}/kugou/me/playlist-tracks`);
            expect(init?.method).toBe('DELETE');
            expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('halo-owner-1');
            expect(JSON.parse(String(init?.body))).toEqual({
                playlistId: 'owned_gid', trackIds: [hash], indices: [3], expectedPlaylistRowIds: ['file-75'], expectedPlaylistRevision: '17',
            });
            requests.push('delete:3');
            removed = true;
            return response({ ok: true });
        }));
        const playlist = provider.normalizeCollection!(summary, 'playlist');
        const collection = createOnlineGridViewCollection(playlist, 'kugou');
        const resource = createCollectionResource('kugou:duplicates', collection);
        const controller = createCollectionMutationController({ ...collectionMutationDeps, descriptor: collection, resource, port: {} });
        restore.push(() => { controller.dispose(); resource.dispose(); });
        resource.ensure(collection, {});
        await vi.waitFor(() => expect(resource.getSnapshot().tracks).toHaveLength(2));
        const tracks = resource.getSnapshot().tracks;
        const selected = tracks[1]! as UnifiedSong;
        expect(selected.id).toBe(tracks[0]!.id);
        expect(selected.collectionRowId).toBeDefined();
        expect(selected.collectionRowId).not.toBe((tracks[0]! as UnifiedSong).collectionRowId);
        const other = provider.normalizeCollection!({ ...summary, ref: ref('kugou', 'PLAYLIST', 'other_gid') }, 'playlist');
        await expect(omni.updateCollectionTracks(other, 'del', [selected])).rejects.toMatchObject({ httpStatus: 409 });
        await expect(omni.updateCollectionTracks(playlist, 'del', [provider.normalizeSong(track('kugou', hash))]))
            .rejects.toMatchObject({ httpStatus: 409 });
        const entryKey = entryKeyAt(tracks, buildDuplicateOccurrences(tracks, null).occurrences, 1)!;
        expect(await controller.removeEntry({ track: selected, entryKey })).toEqual({ ok: true });
        await vi.waitFor(() => expect(resource.getSnapshot().tracks.map(song => (song as UnifiedSong).collectionRowId)).toEqual(['file-73']));
        expect(requests.slice(0, 3)).toEqual(['catalog:0', 'catalog:3', 'delete:3']);
        expect(requests.filter(request => request.startsWith('delete:'))).toEqual(['delete:3']);
    });

    it('offers the song heart action on the verified KuGou default list', () => {
        register(descriptor('kugou', ['TRACK_LIKE', 'PLAYLIST_ADD_TRACKS', 'PLAYLIST_REMOVE_TRACKS', 'PLAYLIST_SUBSCRIBE'], { canWrite: true }));
        const provider = getOnlineMusicProvider('kugou')!;
        const summary = { ref: ref('kugou', 'PLAYLIST', 'likes_gid'), title: 'Renamed favorites', ownedByCaller: true, playlistKind: 'LIKED' };
        const playlist = provider.normalizeCollection!(summary, 'playlist');
        expect(playlist.isLiked).toBe(true);
        expect(omni.canEditCollectionTracks(playlist)).toBe(true);
        expect(provider.mutations!.canAddToPlaylist!(playlist)).toBe(false);
        expect(omni.canSubscribeCollection(playlist)).toBe(false);
        const legacy = { title: 'Legacy favorites', ownedByCaller: true, ref: ref('kugou', 'PLAYLIST', '2') };
        expect(provider.normalizeCollection!(legacy, 'playlist').isLiked).toBe(true);
        expect(provider.normalizeCollection!({ ...legacy, ownedByCaller: false }, 'playlist').isLiked).toBeUndefined();
    });

    it.each(['1760000000', undefined])('uses the upstream fnOS row revision when present (%s)', async revision => {
        register(descriptor('fnmusic', ['PLAYLIST_TRACKS', 'PLAYLIST_REMOVE_TRACKS'], {
            serverId: 'nas-1', canPublicRead: false, canWrite: true,
        }));
        const playlistRef = ref('fnmusic', 'PLAYLIST', 'pl+1', 'nas-1');
        const summary = { ref: playlistRef, title: 'Favourites', ownedByCaller: true };
        const encodedPlaylist = encodeResourceRef(playlistRef);
        const row = {
            ...track('fnmusic', 'track/guid', 'nas-1'),
            opaqueIds: { playlistRowRef: encodedPlaylist, playlistRowIndex: '0', playlistRowRevision: revision },
        };
        const requests: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            if (url.pathname.endsWith(`/catalog/${encodedPlaylist}`)) {
                requests.push('read');
                return response({ summary, tracks: [row], hasMore: false, total: 1 });
            }
            expect(url.pathname).toBe(`${ucPath}/fnmusic/me/playlist-tracks`);
            expect(init?.method).toBe('DELETE');
            expect(url.searchParams.get('serverId')).toBe('nas-1');
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            expect(JSON.parse(String(init?.body))).toEqual({
                playlistId: 'pl+1', indices: [0], trackIds: ['track/guid'],
                ...(revision === undefined ? {} : { expectedPlaylistRevision: revision }),
            });
            requests.push('delete');
            return response({ ok: true });
        }));
        const playlist = getOnlineMusicProvider('fnmusic')!.normalizeCollection!(summary, 'playlist');
        const { items: [song] } = await omni.getCollectionTracks(playlist, { offset: 0, limit: 150 });
        await omni.updateCollectionTracks(playlist, 'del', [song!]);
        expect(requests).toEqual(['read', 'read', 'delete']);
    });

    it('passes explore cursors and rejects a failed section read', async () => {
        register(descriptor('qq', ['EXPLORE_FEED', 'EXPLORE_SECTION_ITEMS']));
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = requestUrl(input);
            if (url.pathname.endsWith('/feed')) return response({ sections: [{
                id: 'picks', title: 'Picks', moreCursor: 'opaque-more/1',
                items: [{ kind: 'song', song: track('qq', 'pick-1') }],
            }], nextCursor: 'opaque-feed/2' });
            expect(url.pathname).toBe('/music/v1/explore/qq/section');
            if (url.searchParams.get('cursor') === 'opaque-more/1') return response({
                items: [{ kind: 'collection', playlist: { ref: ref('qq', 'PLAYLIST', 'mix'), title: 'Mix' } }], moreCursor: 'opaque-more/2',
            });
            return response({ error: 'upstream_unavailable', message: 'Upstream unavailable' }, 503);
        }));
        const page = await omni.getExploreFeed();
        expect(page.nextCursor).toBe('opaque-feed/2');
        const more = await omni.getExploreSectionItems(page.sections[0]!.moreCursor!);
        expect(more.items[0]).toMatchObject({ kind: 'collection', collection: { name: 'Mix' } });
        await expect(omni.getExploreSectionItems(more.moreCursor!)).rejects.toMatchObject({ code: 'network', httpStatus: 503 });
    });

    it('sends the choice for a QQ station without exposing global FM modes', async () => {
        register(descriptor('qq', ['PERSONAL_FM', 'PERSONAL_FM_CATALOG', 'PERSONAL_FM_STATION_MODES', 'RECOMMENDED_COLLECTIONS']));
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = requestUrl(input);
            const view = url.pathname.split('/').at(-1);
            if (view === 'recommended-collections') return response({ items: [{
                ref: ref('qq', 'PLAYLIST', 'radio-guess'), title: 'Guess', metadata: { personalFm: { mode: 'DEFAULT', station: 'guess' } },
            }] });
            if (view === 'personal-fm-catalog') {
                expect(url.searchParams.get('station')).toBe('guess');
                return response({ name: { labelFallback: 'Guess' }, modes: [{ id: 'EXPLORE', label: 'Explore' }], scenes: [], categories: [] });
            }
            if (view === 'personal-fm') {
                const station = url.searchParams.get('station');
                if (!station) return response({ items: [track('qq', 'regular-fm')] });
                expect(station).toBe('guess');
                expect(url.searchParams.get('mode')).toBe('EXPLORE');
                return response({ items: [track('qq', 'guess-track')] });
            }
            throw new Error(`Unexpected QQ radio request ${url.pathname}`);
        }));
        expect(omni.getActiveCapabilities().personalFmModes).toBe(false);
        const [card] = (await omni.getHomeFeed()).recommendedCollections;
        expect(card).toMatchObject({ type: 'radio', personalFm: { station: 'guess', mode: 'DEFAULT' } });
        expect((await omni.getPersonalFmStationCatalog('qq', 'guess'))?.modes.map(mode => mode.id)).toEqual(['EXPLORE']);
        expect((await omni.getPersonalFm({ station: 'guess', mode: 'EXPLORE' }))[0]?.id).toBe('guess-track');
    });

    it('registers catalog lyrics as a Folia matching source and drops a response after a scope change', async () => {
        const desc = descriptor('netease', ['TRACK_DETAIL', 'SEARCH_TRACKS', 'LYRICS', 'LYRIC_CHORUS']);
        register(desc);
        expect(getLyricSource('netease')).toMatchObject({ platform: true, localMetadataIdentity: true });
        expect(getLyricSourceOwnAccess('netease')?.knownById?.('1042')).toBe('1042');
        expect(getLyricSourceOwnAccess('netease')?.knownById?.('cloud-1042')).toBeNull();
        let current = true;
        const provider = createHaloOnlineProvider(desc, { isCurrentScope: () => current });
        let answer!: (result: Response) => void;
        vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
            const url = requestUrl(input);
            expect(url.searchParams.get('expectedBindingId')).toBe('binding-1');
            expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('halo-owner-1');
            return new Promise<Response>(resolve => { answer = resolve; });
        }));
        const pending = provider.search!.searchSongs('before change', 20, 0);
        current = false;
        answer(response({ tracks: { items: [track('netease', 'old-account-song')], hasMore: false } }));
        await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
    });
});
