// @vitest-environment jsdom
// AGPL-3.0 · The default playlist starts from what startup already read, not from a second read.
//
// Boot reads the provider list and the featured playlists once. The autoplay that follows waits for
// that boot to settle (`whenHaloFrontstageReady`), so it reuses those answers: the synchronized
// provider list and the featured store's single-flight result. Only a boot that never landed leaves
// the request to happen here. The owner/binding version check stays in the entry path itself.
import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getHaloProviderDescriptor, getHaloProviderDescriptors, setHaloProviderDescriptors } from '../../../src/halo/haloAuthFlows';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { loadHaloFeaturedPlaylists, resetHaloFeaturedStoreForTests } from '../../../src/halo/haloFeaturedStore';
import { playHaloEntryPlaylist } from '../../../src/halo/haloDirectAndSession';
import { loadHaloPlaylistSongs } from '../../../src/halo/haloPlaylistPlayback';
import { resetHaloPrivacyScopeForTests, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { makeSongCurrent } from '../../../src/components/app/playback/currentSong';
import { usePlaybackStore } from '../../../src/stores/usePlaybackStore';
import type { SongResult } from '../../../src/types';

vi.mock('../../../src/halo/entry', () => ({ whenHaloFrontstageReady: () => Promise.resolve(true) }));

const provider = 'fixture-source';
const playlistRef = encodeResourceRef({ provider, serverId: null, kind: 'PLAYLIST', itemId: 'fixture-list' });
const config = document.createElement('script');
const calls: string[] = [];

function track(index: number) {
    return { ref: { provider, serverId: null, kind: 'TRACK', itemId: String(index) }, title: `Song ${index}` };
}

const descriptor = (overrides: Partial<HaloProviderDescriptorDto> = {}): HaloProviderDescriptorDto => ({
    id: provider,
    enabled: true,
    displayName: provider,
    order: 10,
    capabilities: [],
    operations: [],
    authFlows: [],
    lyricFormats: [],
    supportsGuestPreflight: false,
    effective: { bound: false, canBind: false, canWrite: false, canPublicRead: true },
    ...overrides,
} as HaloProviderDescriptorDto);

const playSong = vi.fn((song: SongResult, queue?: SongResult[]) => {
    makeSongCurrent(song);
    usePlaybackStore.getState().setPlayQueue(queue ?? []);
});

beforeEach(() => {
    resetHaloPrivacyScopeForTests();
    resetHaloFeaturedStoreForTests();
    setHaloProviderDescriptors(null);
    makeSongCurrent(null);
    usePlaybackStore.getState().setPlayQueue([]);
    calls.length = 0;
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ autoPlayOnEnter: true });
    document.head.append(config);
    vi.stubGlobal('fetch', async (input: RequestInfo | URL) => {
        const url = String(input);
        calls.push(url);
        if (url === '/music/v1/providers') return Response.json({ items: [] });
        if (url === '/music/v1/featured') {
            return Response.json({ items: [{ encodedRef: playlistRef, guestDefaultPlayer: true }] });
        }
        if (url.startsWith(`/music/v1/catalog/${playlistRef}?`)) {
            return Response.json({
                tracks: [{ ref: { provider, serverId: null, kind: 'TRACK', itemId: 'first-track' }, title: 'First track', durationMs: 120000 }],
                summary: { id: 'fixture-list', name: 'Fixture list', trackCount: 1 },
            });
        }
        throw new Error(`Unexpected fixture request: ${url}`);
    });
});

afterEach(() => {
    resetHaloFeaturedStoreForTests();
    config.remove();
    vi.unstubAllGlobals();
    vi.clearAllMocks();
});

describe('Halo entry playlist reuses the startup reads', () => {
    it('starts from the synchronized provider list and the featured single-flight, without asking again', async () => {
        // What boot left behind: the provider list synchronized into the store and the featured
        // playlists loaded through the store's single flight.
        setHaloProviderDescriptors([descriptor()]);
        await loadHaloFeaturedPlaylists();
        calls.length = 0;

        const play = playHaloEntryPlaylist({ playSong });
        await vi.waitFor(() => expect(usePlaybackStore.getState().currentSong?.id).toBe('first-track'));
        await play;

        expect(calls.some(url => url === '/music/v1/providers')).toBe(false);
        expect(calls.some(url => url === '/music/v1/featured')).toBe(false);
        expect(calls.filter(url => url.startsWith('/music/v1/catalog/'))).toHaveLength(1);
        expect(playSong).toHaveBeenCalledTimes(1);
    });

    it('still reads the list when boot never synchronized one', async () => {
        const play = playHaloEntryPlaylist({ playSong });
        await vi.waitFor(() => expect(usePlaybackStore.getState().currentSong?.id).toBe('first-track'));
        await play;

        expect(calls.filter(url => url === '/music/v1/providers')).toHaveLength(1);
        expect(calls.filter(url => url === '/music/v1/featured')).toHaveLength(1);
    });

    it('does not retry a successful snapshot with no enabled audio providers', async () => {
        setHaloProviderDescriptors([]);
        await playHaloEntryPlaylist({ playSong });
        expect(calls).not.toContain('/music/v1/providers');
    });

    it('forgets a synchronized list once the listening owner changes', () => {
        setHaloProviderDescriptors([descriptor()]);
        expect(getHaloProviderDescriptors()).toHaveLength(1);
        expect(getHaloProviderDescriptor(provider)?.id).toBe(provider);

        setActivePrivacyScope('someone-else', {});

        expect(getHaloProviderDescriptors()).toBeNull();
        expect(getHaloProviderDescriptor(provider)).toBeNull();
    });

    it('drops the answer when the owner changed while the catalog page was on its way', async () => {
        setHaloProviderDescriptors([descriptor()]);
        await loadHaloFeaturedPlaylists();
        let resolveCatalog!: (response: Response) => void;
        vi.stubGlobal('fetch', async (input: RequestInfo | URL) => {
            const url = String(input);
            calls.push(url);
            if (url.startsWith(`/music/v1/catalog/${playlistRef}?`)) {
                return new Promise<Response>(done => { resolveCatalog = done; });
            }
            throw new Error(`Unexpected fixture request: ${url}`);
        });

        const play = playHaloEntryPlaylist({ playSong });
        await vi.waitFor(() => expect(resolveCatalog).toBeTypeOf('function'));
        setActivePrivacyScope('someone-else', {});
        resolveCatalog(Response.json({ tracks: [{ ref: { provider, serverId: null, kind: 'TRACK', itemId: 'late-track' }, title: 'Late', durationMs: 1000 }] }));
        await play;

        expect(playSong).not.toHaveBeenCalled();
        expect(usePlaybackStore.getState().currentSong).toBeNull();
    });
});

describe('Halo whole-playlist playback', () => {
    it('starts the default playlist at 100 rows and appends the remaining pages once', async () => {
        setHaloProviderDescriptors([descriptor()]);
        await loadHaloFeaturedPlaylists();
        const offsets: number[] = [];
        vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
            const url = new URL(input, location.href);
            expect(url.pathname).toBe(`/music/v1/catalog/${playlistRef}`);
            expect(url.searchParams.has('expectedBindingId')).toBe(false);
            expect(new Headers(init.headers).has('X-Music-Expected-Owner')).toBe(false);
            const start = Number(url.searchParams.get('offset'));
            offsets.push(start);
            const nextOffset = Math.min(230, start + 100);
            const tracks = Array.from({ length: nextOffset - start }, (_, i) => track(start + i + 1));
            return Response.json({ tracks, total: 230, hasMore: nextOffset < 230, nextOffset });
        });

        await playHaloEntryPlaylist({ playSong });

        expect(playSong.mock.calls[0]![1]).toHaveLength(100);
        await vi.waitFor(() => expect(usePlaybackStore.getState().playQueue).toHaveLength(230));
        expect(offsets).toEqual([0, 100, 200]);
        expect(playSong).toHaveBeenCalledTimes(1);
        const queue = usePlaybackStore.getState().playQueue;
        expect(queue).toHaveLength(230);
        expect(queue[150].name).toBe('Song 151');
        expect(queue[229].name).toBe('Song 230');
    });

    it('pins personal requests to one owner and binding across empty pages and duplicate rows', async () => {
        setActivePrivacyScope('listener', { [provider]: { bindingId: 'bound', serverId: null, authzEpoch: 1 } });
        const offsets: number[] = [];
        const responses = [
            { summary: { coverUrl: 'cover' }, tracks: [track(1)], hasMore: true, nextOffset: 5 },
            { tracks: [], hasMore: true, nextOffset: 19 },
            { tracks: [track(1), track(2)], hasMore: false, total: 200 },
        ];
        vi.stubGlobal('fetch', async (input: string, init: RequestInit) => {
            const query = new URL(input, location.href).searchParams;
            expect(query.get('expectedBindingId')).toBe('bound');
            expect(new Headers(init.headers).get('X-Music-Expected-Owner')).toBe('listener');
            expect(init).toMatchObject({ cache: 'no-store', redirect: 'manual' });
            offsets.push(Number(query.get('offset')));
            return Response.json(responses.shift());
        });

        const songs = await loadHaloPlaylistSongs(playlistRef, { personal: true });

        expect(offsets).toEqual([0, 5, 19]);
        expect(songs.map(song => song.id)).toEqual(['1', '1', '2']);
        expect(songs[2].album?.coverUrl).toBe('cover');
    });

    it('uses the maximum catalog page size for large lists and honors total without hasMore', async () => {
        const fetch = vi.fn(async (input: string) => {
            const query = new URL(input, location.href).searchParams;
            const offset = Number(query.get('offset'));
            const count = Math.min(5001 - offset, Number(query.get('limit')));
            return Response.json({ tracks: Array.from({ length: count }, (_, i) => track(offset + i)), total: 5001 });
        });
        vi.stubGlobal('fetch', fetch);
        const queue = await loadHaloPlaylistSongs(playlistRef);
        expect(queue).toHaveLength(5001);
        expect(fetch).toHaveBeenCalledTimes(11);
    });

    it.each([0, -1, 0.5, 10_001])('rejects a stalled or invalid cursor %s without looping', async nextOffset => {
        const fetch = vi.fn(async () => Response.json({ tracks: [], hasMore: true, nextOffset }));
        vi.stubGlobal('fetch', fetch);
        await expect(loadHaloPlaylistSongs(playlistRef)).rejects.toThrow();
        expect(fetch).toHaveBeenCalledTimes(1);
    });

    it('propagates rate limiting without retries or a truncated queue', async () => {
        const fetch = vi.fn()
            .mockResolvedValueOnce(Response.json({ tracks: [track(1)], hasMore: true }))
            .mockResolvedValueOnce(Response.json({}, { status: 429, headers: { 'Retry-After': '10' } }));
        vi.stubGlobal('fetch', fetch);
        await expect(loadHaloPlaylistSongs(playlistRef)).rejects.toMatchObject({ status: 429, retryAfterMs: 10_000 });
        expect(fetch).toHaveBeenCalledTimes(2);
    });

    it.each(['abort', 'cancel', 'rebind'])('discards all pages on %s during a later fetch', async reason => {
        const controller = new AbortController();
        let cancelled = false;
        const binding = { serverId: null, authzEpoch: 1, bindingId: 'original' };
        setActivePrivacyScope('listener', { [provider]: binding });
        const fetch = vi.fn(async (input: string, init: RequestInit) => {
            expect(init.signal).toBe(controller.signal);
            if (new URL(input, location.href).searchParams.get('offset') === '1') {
                if (reason === 'abort') {
                    controller.abort();
                    throw controller.signal.reason;
                }
                if (reason === 'cancel') cancelled = true;
                if (reason === 'rebind') {
                    setActivePrivacyScope('listener', { [provider]: { ...binding, bindingId: 'replacement' } });
                    setActivePrivacyScope('listener', { [provider]: binding });
                }
            }
            return Response.json({ tracks: [track(1)], hasMore: true });
        });
        vi.stubGlobal('fetch', fetch);
        await expect(loadHaloPlaylistSongs(playlistRef, {
            personal: true, signal: controller.signal, isCancelled: () => cancelled,
        })).resolves.toEqual([]);
        expect(fetch).toHaveBeenCalledTimes(2);
    });
});
