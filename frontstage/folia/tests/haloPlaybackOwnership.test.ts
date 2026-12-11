// @vitest-environment jsdom

import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    askedSongKeyRef,
    askForSong,
    keepSongsOfProvidersStanding,
    makeSongCurrent,
    providerDropsSoFar,
    showSong,
    startPlay,
    startRestore,
} from '../../../src/components/app/playback/currentSong';
import { clearRevokedPlaybackState } from '../../../src/halo/haloAuthRevocation';
import { currentTime } from '../../../src/stores/motionSignals';
import { usePlaybackStore } from '../../../src/stores/usePlaybackStore';
import { PlayerState, type SongResult } from '../../../src/types';

function fixtureSong(providerId: string): SongResult {
    return {
        id: 'track', name: providerId, artists: [], album: { id: 'album', name: 'Album', coverUrl: '' }, durationMs: 90000,
        sourceRef: { kind: 'online', providerId, mediaId: 'track' },
    };
}

const revoked = fixtureSong('source-a');
const retained = fixtureSong('source-b');
const revokedProviders = new Set(['source-a']);
const initialPlayback = usePlaybackStore.getState();

beforeEach(() => {
    makeSongCurrent(null);
    usePlaybackStore.setState(initialPlayback);
    currentTime.set(0);
});

afterEach(() => { vi.restoreAllMocks(); });

describe('Halo playback when a binding is revoked', () => {
    it('keeps the other source playing while its queue loses the revoked entry', async () => {
        makeSongCurrent(retained);
        const playback = usePlaybackStore.getState();
        playback.setPlayQueue([revoked, retained]);
        playback.setAudioSrc('/source-b.mp3');
        playback.setPlayerState(PlayerState.PLAYING);
        playback.setDuration(90);
        currentTime.set(24);

        const audio = document.createElement('audio');
        audio.src = '/source-b.mp3';
        const pause = vi.spyOn(audio, 'pause').mockImplementation(() => {});
        vi.spyOn(audio, 'load').mockImplementation(() => {});
        document.body.append(audio);
        try {
            const stillWanted = startPlay('source-a');
            const latePlay = Promise.resolve().then(() => {
                if (stillWanted()) makeSongCurrent(revoked);
            });
            clearRevokedPlaybackState({ fullReset: false, revokedProviders });
            await latePlay;

            expect(usePlaybackStore.getState()).toMatchObject({
                currentSong: retained, playQueue: [retained], audioSrc: '/source-b.mp3', playerState: PlayerState.PLAYING,
                duration: 90,
            });
            expect(askedSongKeyRef.current).toBe('online:source-b:track');
            expect(currentTime.get()).toBe(24);
            expect(pause).not.toHaveBeenCalled();
            expect(audio.getAttribute('src')).toBe('/source-b.mp3');
        } finally {
            audio.remove();
        }
    });

    it('removes the revoked current track while a newer ask from the other source lands', async () => {
        const queue = [revoked, retained];
        makeSongCurrent(revoked);
        const playback = usePlaybackStore.getState();
        playback.setPlayQueue(queue);
        playback.setAudioSrc('/source-a.mp3');
        playback.setPlayerState(PlayerState.PLAYING);
        const dropMark = providerDropsSoFar();
        const stillWanted = startPlay('source-b');
        askForSong(retained);
        const pending = Promise.resolve().then(() => {
            if (!stillWanted()) return;
            showSong(retained);
            playback.setPlayQueue(keepSongsOfProvidersStanding(queue, dropMark));
        });

        clearRevokedPlaybackState({ fullReset: false, revokedProviders });
        expect(usePlaybackStore.getState()).toMatchObject({
            currentSong: null, playQueue: [retained], audioSrc: null, playerState: PlayerState.IDLE,
        });
        expect(askedSongKeyRef.current).toBe('online:source-b:track');
        await pending;
        expect(usePlaybackStore.getState().currentSong).toBe(retained);
        expect(usePlaybackStore.getState().playQueue).toEqual([retained]);
    });

    it('clears the asked song and invalidates all pending playback when the owner changes', () => {
        makeSongCurrent(revoked);
        usePlaybackStore.getState().replacePlayQueue([revoked, retained], true);
        usePlaybackStore.getState().startLoadingToPlay();
        currentTime.set(24);
        const pending = startPlay('source-b');
        const restoring = startRestore();

        clearRevokedPlaybackState({ fullReset: true });

        expect(pending()).toBe(false);
        expect(restoring()).toBe(false);
        expect(askedSongKeyRef.current).toBeNull();
        expect(usePlaybackStore.getState()).toMatchObject({
            currentSong: null, playQueue: [], isFmMode: false, playerState: PlayerState.IDLE, isLoadingToPlay: false,
        });
        expect(currentTime.get()).toBe(0);
    });
});
