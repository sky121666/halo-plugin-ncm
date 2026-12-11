// @vitest-environment jsdom
// AGPL-3.0 · The default playlist starts from what startup already read, not from a second read.
//
// Boot reads the provider list and the featured playlists once. The autoplay that follows waits for
// that boot to settle (`whenHaloFrontstageReady`), so it reuses those answers: the synchronized
// provider list and the featured store's single-flight result. Only a boot that never landed leaves
// the request to happen here. The owner/binding version check stays in the entry path itself.
import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getHaloProviderDescriptors, setHaloProviderDescriptors } from '../../../src/halo/haloAuthFlows';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { loadHaloFeaturedPlaylists } from '../../../src/halo/haloFeaturedStore';
import { playHaloEntryPlaylist } from '../../../src/halo/haloDirectAndSession';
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
    setHaloProviderDescriptors([]);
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

        // Featured still comes from the store loaded by the test above; the provider list is the
        // one that had no boot answer here, so it is read.
        expect(calls.filter(url => url === '/music/v1/providers')).toHaveLength(1);
    });

    it('forgets a synchronized list once the listening owner changes', () => {
        setHaloProviderDescriptors([descriptor()]);
        expect(getHaloProviderDescriptors()).toHaveLength(1);

        setActivePrivacyScope('someone-else', {});

        expect(getHaloProviderDescriptors()).toEqual([]);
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
