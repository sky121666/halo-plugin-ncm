// @vitest-environment jsdom
// AGPL-3.0 · Cloud track identities across catalog, direct links and playback handoff

import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { makeSongCurrent } from '../../../src/components/app/playback/currentSong';
import {
    handleHaloDirectRoute, restoreHaloSharedPlaybackSession,
    saveHaloSharedPlaybackSnapshot, sharedTrackToSongResult, type HaloRuntimeBridgeOptions, type SharedMiniTrack,
} from '../../../src/halo/haloDirectAndSession';
import { loadHaloPlaylistSongs, mapRawCatalogTracks } from '../../../src/halo/haloPlaylistPlayback';
import { serializeSongToLibraryTrack } from '../../../src/halo/haloLibrarySync';
import { buildScopeTag, resetHaloPrivacyScopeForTests, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { mapTrack } from '../../../src/halo/haloProviderResources';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { registerOnlineMusicProvider, unregisterOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { getSongResourceCacheKey } from '../../../src/services/onlineMusic/resourceKeys';
import { usePlaybackStore } from '../../../src/stores/usePlaybackStore';
import type { SongResult } from '../../../src/types';

vi.mock('../../../src/halo/entry', () => ({ whenHaloFrontstageReady: () => Promise.resolve(true) }));

const provider = 'netease';
const cloud = { provider, serverId: null, kind: 'CLOUD_TRACK', itemId: '123' } as const;
const encodedRef = encodeResourceRef(cloud);
const track = { ref: cloud, title: 'Cloud song' };
const publicTrack = { ref: { ...cloud, kind: 'TRACK' as const }, title: 'Public song' };
const shared = { ref: encodedRef, title: track.title };
const key = 'halo_music_shared_playback_v1';
const config = document.createElement('script');
const playSong = vi.fn<HaloRuntimeBridgeOptions['playSong']>();
const actions = {
    playSong, navigateToCollection: vi.fn(), navigateToSearch: vi.fn(),
    audioRef: { current: null }, pendingResumeTimeRef: { current: null },
};
const serialize = (song: SongResult) => serializeSongToLibraryTrack('online:netease:123', song);

function bind(bindingId: string | null, owner = 'listener') {
    setActivePrivacyScope(owner, { [provider]: { bindingId, serverId: null, authzEpoch: 1 } });
}

function expectCloud(song: SongResult) {
    expect(song).toMatchObject({
        id: encodedRef, itemKind: 'cloud',
        sourceRef: {
            kind: 'online', providerId: provider, mediaId: '123', variant: 'cloud',
            providerData: { encodedRef, haloBindingId: 'original' },
        },
    });
    expect(serialize(song)).toMatchObject({ encodedRef, opaqueIds: { haloBindingId: 'original' } });
    expect(getSongResourceCacheKey('audio', song)).not.toBe(getSongResourceCacheKey('audio', mapTrack(provider, publicTrack)));
}

function saveLegacyQueue(scopeTag: string, row: SharedMiniTrack = shared) {
    sessionStorage.setItem(key, JSON.stringify({
        version: 1, source: 'mini-player', scopeTag, queue: [row], index: 0, savedAt: Date.now(),
    }));
}

beforeEach(() => {
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ resumeAcrossPages: true });
    document.head.append(config);
    bind('original');
});

afterEach(() => {
    config.remove();
    unregisterOnlineMusicProvider(provider);
    resetHaloPrivacyScopeForTests();
    makeSongCurrent(null);
    usePlaybackStore.getState().setPlayQueue([]);
    sessionStorage.removeItem(key);
    vi.unstubAllGlobals();
    vi.clearAllMocks();
});

describe('Halo cloud playback identity', () => {
    it('keeps metadata and distinct identities for equal public and cloud media IDs across pages', async () => {
        const raw = { ...track, opaqueIds: { sourceId: 'abc' }, metadata: { aliases: ['alias'] } };
        const [song] = mapRawCatalogTracks([raw], 'cover');
        expectCloud(song);
        expect(song).toMatchObject({ aliases: ['alias'], album: { coverUrl: 'cover' }, sourceRef: { providerData: { sourceId: 'abc' } } });
        const playlist = encodeResourceRef({ ...cloud, kind: 'PLAYLIST' });
        vi.stubGlobal('fetch', vi.fn()
            .mockResolvedValueOnce(Response.json({ tracks: [publicTrack], hasMore: true, nextOffset: 2 }))
            .mockResolvedValueOnce(Response.json({ tracks: [track], hasMore: false })));
        const queue = await loadHaloPlaylistSongs(playlist, { personal: true });
        expect(queue.map(row => row.id)).toEqual(['123', encodedRef]);
        expectCloud(queue[1]);
    });

    it('requires verified scope for a shared ref and ignores opaque binding claims without a matching account', () => {
        expect(serialize(sharedTrackToSongResult(shared)!)).toBeNull();
        expectCloud(sharedTrackToSongResult({ ...shared, scopeTag: buildScopeTag() })!);
        expect(sharedTrackToSongResult({ ...shared, provider: 'other', scopeTag: buildScopeTag() })).toBeNull();
        expect(sharedTrackToSongResult({ ...shared, haloBindingId: 'original' })).toBeNull();
        expect(sharedTrackToSongResult({ ...shared, haloBindingId: 'stale' })).toBeNull();
        bind(null);
        const [song] = mapRawCatalogTracks([{ ...track, opaqueIds: { haloBindingId: 'stale' } }]);
        expect(serialize(song)).toBeNull();
        expect(song.sourceRef).toMatchObject({ variant: 'cloud' });
    });

    it('restores a legacy cloud queue only under the matching session scope', async () => {
        saveLegacyQueue(buildScopeTag());
        expect(await restoreHaloSharedPlaybackSession(actions, true)).toBe(true);
        expectCloud(playSong.mock.calls[0]![0]);
    });

    it('round trips the selected occurrence in a large queue and can save it to the library', async () => {
        const queue = mapRawCatalogTracks(Array.from({ length: 810 }, (_, i) => i === 40 || i === 650 ? track : publicTrack));
        makeSongCurrent(queue[650]);
        usePlaybackStore.getState().setPlayQueue(queue);
        saveHaloSharedPlaybackSnapshot(true);
        const saved = JSON.parse(sessionStorage.getItem(key)!);
        expect(saved.queue).toHaveLength(300);
        expect(saved.index).toBe(150);
        expect(saved.queue[150]).toMatchObject({ ref: encodedRef, haloBindingId: 'original' });
        expect(await restoreHaloSharedPlaybackSession(actions, true)).toBe(true);
        const [song, songs] = playSong.mock.calls[0]!;
        expect(song).toBe(songs![150]);
        expectCloud(song);
    });

    it('retains the position of a refreshed cloud song next to its public counterpart', async () => {
        const queue = mapRawCatalogTracks([publicTrack, track]);
        makeSongCurrent({ ...queue[1] });
        usePlaybackStore.getState().setPlayQueue(queue);
        saveHaloSharedPlaybackSnapshot(true);
        expect(await restoreHaloSharedPlaybackSession(actions, true)).toBe(true);
        const [song, songs] = playSong.mock.calls[0]!;
        expect(songs?.map(row => row.id)).toEqual(['123', encodedRef]);
        expect(song).toBe(songs![1]);
        expectCloud(song);
    });

    it.each(['owner', 'binding', 'unbound', 'stale row', 'missing scope'])('rejects a stale %s even with no personal flags', async reason => {
        saveLegacyQueue(reason === 'missing scope' ? '' : buildScopeTag(),
            reason === 'stale row' ? { ...shared, haloBindingId: 'stale' } : shared);
        if (reason === 'owner') bind('original', 'someone-else');
        if (reason === 'binding') bind('replacement');
        if (reason === 'unbound') bind(null);
        expect(await restoreHaloSharedPlaybackSession(actions, true)).toBe(false);
        expect(playSong).not.toHaveBeenCalled();
        expect(sessionStorage.getItem(key)).toBeNull();
    });

    it('never saves an old playing track under the replacement binding', () => {
        const song = mapTrack(provider, track, 'original');
        makeSongCurrent(song);
        bind('replacement');
        saveHaloSharedPlaybackSnapshot(true);
        expect(sessionStorage.getItem(key)).toBeNull();
    });

    it('does not resave legacy cloud rows that lost their variant and binding', () => {
        const song = mapTrack(provider, publicTrack);
        if (song.sourceRef?.kind !== 'online') throw new Error('Expected an online song');
        makeSongCurrent({ ...song, sourceRef: { ...song.sourceRef, providerData: { encodedRef } } });
        saveHaloSharedPlaybackSnapshot(true);
        expect(sessionStorage.getItem(key)).toBeNull();
    });

    it.each(['current', 'wrong ref', 'stale binding', 'rebound'])('checks cloud direct-link detail against the request and scope (%s)', async reason => {
        registerOnlineMusicProvider({
            id: provider, displayName: 'Fixture', capabilities: { songDetail: true },
            normalizeSong: (raw: unknown) => raw as SongResult,
            playback: { getSongDetail: async () => {
                if (reason === 'rebound') bind('replacement');
                return mapTrack(provider, reason === 'wrong ref' ? publicTrack : track,
                    reason === 'stale binding' ? 'stale' : 'original');
            } },
        } as never);
        await handleHaloDirectRoute(`/music/r/${encodedRef}`, actions);
        if (reason === 'current') expectCloud(playSong.mock.calls[0]![0]);
        else expect(playSong).not.toHaveBeenCalled();
    });
});
