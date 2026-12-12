// @vitest-environment jsdom
// AGPL-3.0 · Queue identity through recovery and the structured-clone boundary.
import 'fake-indexeddb/auto';
import { act, createElement } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { usePlaybackTransportController } from '../../../src/components/app/playback/bridges/usePlaybackTransportController';
import { seekExternalSongIfNotLoaded, startExternalSong } from '../../../src/components/app/playback/start/externalSongStart';
import { omni } from '../../../src/services/onlineMusic/omni';
import { makeSongCurrent } from '../../../src/components/app/playback/currentSong';
import { persistPlaybackCache } from '../../../src/components/app/playback/persistPlaybackCache';
import { createOnlineRecoveryController } from '../../../src/components/app/playback/restore/createOnlineRecoveryController';
import { useSessionRestoreController } from '../../../src/components/app/playback/restore/useSessionRestoreController';
import { markHaloPlaylistRow } from '../../../src/halo/haloPlaylistPlayback';
import { enableHaloPrivacyScope, resetHaloPrivacyScopeForTests, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { mapTrack } from '../../../src/halo/haloProviderResources';
import { PlayerState } from '../../../src/types';
import { usePlaybackStore } from '../../../src/stores/usePlaybackStore';
import { getPlaybackSongKey, replacePlaybackSongInQueue, replacePlaybackSongWhereQueued } from '../../../src/utils/appPlaybackGuards';
import { queueIndexOf } from '../../../src/utils/playbackNeighbors';

const cache = vi.hoisted(() => new Map<string, unknown>());
vi.mock('../../../src/services/db', async importOriginal => ({
    ...await importOriginal<typeof import('../../../src/services/db')>(),
    saveToCache: async (key: string, data: unknown) => cache.set(key, structuredClone(data)),
    getFromCache: async (key: string) => structuredClone(cache.get(key) ?? null),
}));
vi.mock('../../../src/components/app/playback/source/songAudioSource', () => ({
    loadOnlineSongAudio: async () => ({ kind: 'ok', audioSrc: '/fixture', fetchedAt: 1, replayGain: { trackGain: -3 } }),
}));
vi.mock('../../../src/components/app/playback/restore/restorePlaybackSource', () => ({
    restorePlaybackSourceForSong: async () => 'stale',
}));
vi.mock('../../../src/components/app/playback/playableSong', () => ({ isRestoredSongPlayable: () => true }));
vi.mock('../../../src/services/onlineMusic/sourceReadiness', () => ({ builtinSourcesSettled: async () => {}, isSourceEnabled: () => true }));

const initial = usePlaybackStore.getState();
const row = (title: string, kind: 'TRACK' | 'CLOUD_TRACK', binding = 'original', serverId: string | null = null) =>
    mapTrack('netease', { title, ref: { provider: 'netease', itemId: '123', serverId, kind } },
        kind === 'CLOUD_TRACK' ? binding : undefined);
const queue = () => [row('public', 'TRACK'), row('cloud 1', 'CLOUD_TRACK'), row('cloud 2', 'CLOUD_TRACK')].map(markHaloPlaylistRow);

beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    enableHaloPrivacyScope();
    setActivePrivacyScope('listener', { netease: { bindingId: 'original', serverId: null, authzEpoch: 1 } });
});
afterEach(() => {
    cache.clear();
    makeSongCurrent(null);
    usePlaybackStore.setState(initial);
    resetHaloPrivacyScopeForTests();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
});

async function restoreCache() {
    const root = createRoot(document.createElement('div'));
    function Restore() {
        useSessionRestoreController({
            blobUrlRef: { current: null }, currentOnlineAudioUrlFetchedAtRef: { current: null },
            setLyrics: vi.fn(), restoreCachedThemeForSong: async () => 'none',
            persistLastPlaybackCache: persistPlaybackCache, clearPersistedStagePlaybackCache: vi.fn(),
            loadLocalSongs: vi.fn(), loadFoliaPlaylists: vi.fn(), shouldAutoPlayRef: { current: false },
        });
        return null;
    }
    try {
        await act(async () => { root.render(createElement(Restore)); });
        return usePlaybackStore.getState();
    } finally {
        await act(async () => { root.unmount(); });
    }
}

describe('Halo queue recovery', () => {
    it.each([1, 2])('applies gain only to cloud row %i, without changing global keys', async selected => {
        const songs = queue().slice(0, selected + 1);
        const current = { ...songs[selected] };
        expect(getPlaybackSongKey(current)).toBe(getPlaybackSongKey(songs[0]));
        makeSongCurrent(current);
        usePlaybackStore.getState().setPlayQueue(songs);
        const pendingResumeTimeRef = { current: 37 };
        const playback = createOnlineRecoveryController({
            currentSong: current, audioSrc: null, audioQuality: 'standard',
            audioRef: { current: document.createElement('audio') }, blobUrlRef: { current: null },
            shouldAutoPlayRef: { current: false }, pendingResumeTimeRef,
            onlinePlaybackRecoveryRef: { current: new Map() }, lastAudioRecoverySourceRef: { current: null },
            currentOnlineAudioUrlFetchedAtRef: { current: null }, persistLastPlaybackCache: persistPlaybackCache,
            onlineAudioUrlTtlMs: 1200000, onlineAudioUrlRefreshBufferMs: 60000,
        });
        const resumeAt = selected === 1 ? 0 : 49;
        expect(await playback.recoverOnlinePlaybackSource({ autoplay: false, resumeAt })).toEqual({ recovered: true });
        expect(pendingResumeTimeRef.current).toBe(resumeAt || 37);
        const { playQueue, currentSong } = usePlaybackStore.getState();
        expect(playQueue[0]).toBe(songs[0]);
        if (selected === 2) expect(playQueue[1]).toBe(songs[1]);
        expect(playQueue[selected].replayGain?.trackGain).toBe(-3);
        expect(queueIndexOf(playQueue, currentSong)).toBe(selected);
        expect(replacePlaybackSongWhereQueued(playQueue.slice(0, selected), current)).toBeNull();
        expect(cache.get('last_song')).toMatchObject({ haloQueueIndex: selected });
    });

    it('distinguishes unmarked legacy rows by resource, server and binding', () => {
        const songs = [row('public', 'TRACK'), row('private', 'CLOUD_TRACK')];
        const refreshed = { ...songs[1], name: 'fresh' };
        expect(queueIndexOf(songs, refreshed)).toBe(1);
        expect(replacePlaybackSongInQueue(songs, refreshed)).toEqual([songs[0], refreshed]);
        expect(replacePlaybackSongWhereQueued(songs, row('rebound', 'CLOUD_TRACK', 'other'))).toBeNull();
        expect(replacePlaybackSongWhereQueued([row('NAS', 'TRACK', '', 'one')], row('NAS', 'TRACK', '', 'two'))).toBeNull();
    });

    it.each([false, true])('restores the cached position after serialization (legacy = %s)', async legacy => {
        const songs = queue();
        const selected = legacy ? 1 : 2;
        if (legacy) {
            cache.set('last_song', structuredClone(songs[selected]));
            cache.set('last_queue', structuredClone(songs));
        } else {
            await persistPlaybackCache({ ...songs[selected] }, songs);
        }
        const { playQueue, currentSong } = await restoreCache();
        expect(playQueue.map(song => song.name)).toEqual(['public', 'cloud 1', 'cloud 2']);
        expect(queueIndexOf(playQueue, currentSong)).toBe(selected);
        const updated = replacePlaybackSongWhereQueued(playQueue, { ...currentSong!, name: 'fresh' });
        expect(updated?.map(song => song.name)).toEqual(songs.map((song, i) => i === selected ? 'fresh' : song.name));
    });

    it('keeps the selected duplicate when an earlier row belongs to an old binding', async () => {
        const songs = [row('old', 'CLOUD_TRACK', 'expired'), ...queue()];
        await persistPlaybackCache(songs[3], songs);
        const { playQueue, currentSong } = await restoreCache();
        expect(playQueue.map(song => song.name)).toEqual(['public', 'cloud 1', 'cloud 2']);
        expect(queueIndexOf(playQueue, currentSong)).toBe(2);
    });

    it('does not revive a private cached row under the new binding', async () => {
        const songs = queue();
        await persistPlaybackCache(songs[2], songs);
        setActivePrivacyScope('listener', { netease: { bindingId: 'new', serverId: null, authzEpoch: 2 } });
        const { playQueue, currentSong } = await restoreCache();
        expect(playQueue).toEqual([]);
        expect(currentSong).toBeNull();
    });

    it('validates an obsolete saved index before replacing any row', async () => {
        const songs = queue();
        cache.set('last_song', structuredClone({ ...songs[1], haloQueueIndex: 0 }));
        cache.set('last_queue', structuredClone(songs));
        const { playQueue, currentSong } = await restoreCache();
        expect(queueIndexOf(playQueue, currentSong)).toBe(1);
        expect(playQueue[0].name).toBe('public');
    });

    it('loads a paused row only on play or an explicit seek, even without a known duration', async () => {
        const songs = queue();
        makeSongCurrent(songs[2]);
        usePlaybackStore.setState({ playQueue: songs, audioSrc: null, playerState: PlayerState.PAUSED });
        const audio = document.createElement('audio');
        const play = vi.spyOn(audio, 'play').mockResolvedValue(undefined);
        const playSong = vi.fn(async () => {});
        vi.spyOn(omni, 'isSourceSwitchedOn').mockReturnValue(true);
        vi.spyOn(omni, 'canPlayExternally').mockReturnValue(false);
        const root = createRoot(document.createElement('div'));
        let resume!: () => Promise<void>;
        function Transport() {
            const actions = usePlaybackTransportController({
                stageActiveEntryKind: null, isNowPlayingStageActive: false, audioRef: { current: audio },
                audioContextRef: { current: null }, setupAudioAnalyzer: vi.fn(), syncOutputGain: vi.fn(),
                stageLyricsClockRef: { current: { startTimeSec: 0, endTimeSec: 0, baseTimeSec: 0, startedAtMs: null } },
                getTargetPlaybackVolume: () => 1, shouldRefreshCurrentOnlineAudioSource: () => false,
                recoverOnlinePlaybackSource: vi.fn(), getSyntheticStageLyricsTime: () => 0, syncStageLyricsClock: vi.fn(),
                startExternalSong: () => startExternalSong(playSong),
            });
            resume = actions.resumePlayback;
            return null;
        }
        try {
            await act(async () => { root.render(createElement(Transport)); });
            expect(playSong).not.toHaveBeenCalled();
            await act(async () => { await resume(); });
            expect(play).not.toHaveBeenCalled();
            expect(playSong).toHaveBeenCalledWith(songs[2], songs, false, { shouldNavigateToPlayer: false });
            expect(seekExternalSongIfNotLoaded(0, playSong)).toBe(true);
            expect(playSong).toHaveBeenLastCalledWith(songs[2], songs, false, { shouldNavigateToPlayer: false, startAtSec: 0 });
        } finally {
            await act(async () => { root.unmount(); });
        }
    });
});
