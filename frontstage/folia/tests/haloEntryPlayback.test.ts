// @vitest-environment jsdom

import 'fake-indexeddb/auto';
import { act, createElement, StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { askedSongKeyRef, askForSong, makeSongCurrent, showSong, startPlay, startRestore } from '../../../src/components/app/playback/currentSong';
import { clearRevokedPlaybackState } from '../../../src/halo/haloAuthRevocation';
import { resetHaloCoverRefresh } from '../../../src/halo/haloCoverRefresh';
import { playHaloEntryPlaylist, useHaloRuntimeBridge, type SharedPlaybackSession } from '../../../src/halo/haloDirectAndSession';
import { useHaloEmbeddedPlayback } from '../../../src/halo/haloEmbeddedPlayback';
import { resetHaloPrivacyScopeForTests, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { registerOnlineMusicProvider, unregisterOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { currentTime } from '../../../src/stores/motionSignals';
import { usePlaybackStore } from '../../../src/stores/usePlaybackStore';
import { PlayerState, type SongResult } from '../../../src/types';

vi.mock('../../../src/halo/entry', () => ({ whenHaloFrontstageReady: () => Promise.resolve(true) }));

const provider = 'fixture-source';
const playlistRef = encodeResourceRef({ provider, serverId: null, kind: 'PLAYLIST', itemId: 'fixture-list' });
const manualPlaylistRef = encodeResourceRef({ provider, serverId: null, kind: 'PLAYLIST', itemId: 'manual-list' });
const sharedSessionKey = 'halo_music_shared_playback_v1';
const initialPlayback = usePlaybackStore.getState();
const config = document.createElement('script');
const catalogResponses: { ref: string; response: Promise<Response>; onRequest: () => void }[] = [];

function catalogResponse(trackId: string, ref = playlistRef) {
    let resolve!: (response: Response) => void;
    let onRequest!: () => void;
    const response = new Promise<Response>(done => { resolve = done; });
    const requested = new Promise<void>(done => { onRequest = done; });
    catalogResponses.push({ ref, response, onRequest });
    return {
        requested,
        resolve: () => resolve(Response.json({
            tracks: [{ ref: { provider, serverId: null, kind: 'TRACK', itemId: trackId }, title: trackId, durationMs: 120000 }],
        })),
    };
}

const manualSong: SongResult = {
    id: 'manual-track', name: 'Manual track', artists: [], album: { id: 'album', name: 'Album', coverUrl: '' }, durationMs: 90000,
};

const playSong = vi.fn((song: SongResult, queue?: SongResult[]) => {
    makeSongCurrent(song);
    usePlaybackStore.getState().setPlayQueue(queue ?? []);
});

const bridgeActions = {
    audioRef: { current: null as HTMLAudioElement | null }, pendingResumeTimeRef: { current: null as number | null }, playSong,
    navigateToCollection: () => {}, navigateToSearch: () => {},
};

interface FixtureEngine {
    clear(): void;
    playEntryPlaylist(autoplay: boolean, signal?: AbortSignal): Promise<void | 'binding-required' | 'empty'>;
    playPlaylist(ref: string): Promise<void>;
    restoreSharedSession(autoplay: boolean): Promise<boolean>;
    resume(): Promise<void>;
}

async function withEmbeddedBridge(test: (engine: FixtureEngine) => Promise<void>): Promise<void> {
    const frame = document.createElement('iframe') as HTMLIFrameElement & { ncmPlayback?: FixtureEngine };
    frame.dataset.ncmFoliaFrame = '';
    const frameElement = vi.spyOn(window, 'frameElement', 'get').mockReturnValue(frame);
    const root = createRoot(document.createElement('div'));
    function Bridge() {
        useHaloEmbeddedPlayback({
            ...bridgeActions,
            resumePlayback: async () => {}, pausePlayback: () => {}, togglePlay: () => {},
            handleNextTrack: () => {}, handlePrevTrack: () => {}, seekMainAudio: () => {},
            navigateToPlaybackView: () => {},
        });
        return null;
    }

    try {
        await act(async () => { root.render(createElement(Bridge)); });
        if (!frame.ncmPlayback) throw new Error('Folia did not publish its embedded player');
        await test(frame.ncmPlayback);
    } finally {
        await act(async () => { root.unmount(); });
        frameElement.mockRestore();
    }
}

beforeEach(() => {
    resetHaloPrivacyScopeForTests();
    makeSongCurrent(null);
    usePlaybackStore.setState(initialPlayback);
    currentTime.set(0);
    bridgeActions.audioRef.current = null;
    bridgeActions.pendingResumeTimeRef.current = null;
    catalogResponses.length = 0;
    playSong.mockClear();
    history.replaceState(null, '', '/music');
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ autoPlayOnEnter: true, resumeAcrossPages: false });
    document.head.append(config);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    vi.stubGlobal('fetch', async (input: RequestInfo | URL) => {
        if (input === '/music/v1/providers') return Response.json({ items: [] });
        if (input === '/music/v1/featured') return Response.json({ items: [{ encodedRef: playlistRef, guestDefaultPlayer: true }] });
        if (typeof input === 'string' && input.startsWith('/music/v1/catalog/')) {
            const catalog = catalogResponses.shift();
            if (!catalog || !input.startsWith(`/music/v1/catalog/${catalog.ref}?`)) {
                throw new Error(`Unexpected catalog fixture request: ${input}`);
            }
            catalog.onRequest();
            return catalog.response;
        }
        throw new Error(`Unexpected fixture request: ${String(input)}`);
    });
});

afterEach(() => {
    unregisterOnlineMusicProvider(provider);
    resetHaloCoverRefresh();
    sessionStorage.removeItem(sharedSessionKey);
    config.remove();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    vi.clearAllMocks();
});

describe('Halo Web entry playlist lifecycle', () => {
    it('seeds the paused mini-player queue when the request is current', async () => {
        const catalog = catalogResponse('initial-entry-track');
        const play = playHaloEntryPlaylist({ playSong }, { autoplay: false });
        await catalog.requested;
        setActivePrivacyScope('guest', {});
        catalog.resolve();
        await play;

        expect(usePlaybackStore.getState().currentSong?.id).toBe('initial-entry-track');
        expect(askedSongKeyRef.current).toBe(`online:${provider}:initial-entry-track`);
        expect(usePlaybackStore.getState().playQueue.map(song => song.id)).toEqual(['initial-entry-track']);
        expect(usePlaybackStore.getState().playerState).toBe(PlayerState.PAUSED);
        expect(usePlaybackStore.getState().duration).toBe(120);
        expect(currentTime.get()).toBe(0);
        expect(playSong).not.toHaveBeenCalled();
    });

    it('discards an earlier response as soon as a newer entry request is pending', async () => {
        const oldCatalog = catalogResponse('older-entry-track');
        const oldPlay = playHaloEntryPlaylist({ playSong }, { autoplay: false });
        await oldCatalog.requested;
        const newCatalog = catalogResponse('newer-entry-track');
        const newPlay = playHaloEntryPlaylist({ playSong }, { autoplay: false });
        await newCatalog.requested;

        oldCatalog.resolve();
        await oldPlay;
        expect(usePlaybackStore.getState().playQueue).toEqual([]);
        newCatalog.resolve();
        await newPlay;

        expect(usePlaybackStore.getState().playQueue.map(song => song.id)).toEqual(['newer-entry-track']);
    });

    it('leaves a manual playback attempt in charge before it has shown its song', async () => {
        const catalog = catalogResponse('default-track');
        const play = playHaloEntryPlaylist({ playSong });
        await catalog.requested;
        const manualPlay = startPlay();

        catalog.resolve();
        await play;
        expect(usePlaybackStore.getState().currentSong).toBeNull();
        expect(playSong).not.toHaveBeenCalled();
        expect(manualPlay()).toBe(true);
        if (manualPlay()) playSong(manualSong, [manualSong]);
        expect(usePlaybackStore.getState().currentSong?.id).toBe('manual-track');
    });

    it('keeps the song and queue already selected manually', async () => {
        const catalog = catalogResponse('default-track');
        const play = playHaloEntryPlaylist({ playSong }, { autoplay: false });
        await catalog.requested;
        playSong(manualSong, [manualSong]);
        currentTime.set(12);

        catalog.resolve();
        await play;
        expect(usePlaybackStore.getState().playQueue.map(song => song.id)).toEqual(['manual-track']);
        expect(currentTime.get()).toBe(12);
    });

    it('does not replace the ask of a manual play already waiting to show its song', async () => {
        const manualPlay = startPlay();
        askForSong(manualSong);
        const catalog = catalogResponse('default-track');
        catalog.resolve();

        await playHaloEntryPlaylist({ playSong }, { autoplay: false });
        expect(manualPlay()).toBe(true);
        expect(askedSongKeyRef.current).toBe('online:netease:manual-track');
        showSong(manualSong);
        expect(usePlaybackStore.getState().currentSong).toBe(manualSong);
    });

    it('drops the catalog result when the privacy scope changes and returns', async () => {
        const catalog = catalogResponse('old-scope-track');
        const play = playHaloEntryPlaylist({ playSong });
        await catalog.requested;
        setActivePrivacyScope('fixture-other-owner', {});
        setActivePrivacyScope('guest', {});

        catalog.resolve();
        await play;
        expect(usePlaybackStore.getState().currentSong).toBeNull();
        expect(playSong).not.toHaveBeenCalled();
    });

    it('discards the catalog result after the invoking bridge is disposed', async () => {
        const catalog = catalogResponse('disposed-track');
        let disposed = false;
        const play = playHaloEntryPlaylist({ playSong }, { isCancelled: () => disposed });
        await catalog.requested;
        disposed = true;

        catalog.resolve();
        await play;
        expect(usePlaybackStore.getState().playQueue).toEqual([]);
        expect(playSong).not.toHaveBeenCalled();
    });

    it('yields to a manual playlist selection before its catalog request completes', async () => {
        await withEmbeddedBridge(async engine => {
            const entry = catalogResponse('default-track');
            const entryPlay = engine.playEntryPlaylist(false);
            await entry.requested;
            const manual = catalogResponse('manual-list-track', manualPlaylistRef);
            const manualPlay = engine.playPlaylist(manualPlaylistRef);
            await manual.requested;

            entry.resolve();
            await entryPlay;
            expect(usePlaybackStore.getState().playQueue).toEqual([]);
            manual.resolve();
            await manualPlay;
            expect(usePlaybackStore.getState().playQueue.map(song => song.id)).toEqual(['manual-list-track']);
        });
    });

    it('drops a default playlist when the parent cancels it while waiting for the catalog', async () => {
        await withEmbeddedBridge(async engine => {
            const catalog = catalogResponse('cancelled-track');
            const parent = new AbortController();
            const play = engine.playEntryPlaylist(true, parent.signal);
            await catalog.requested;
            parent.abort();

            catalog.resolve();
            await play;
            expect(usePlaybackStore.getState().currentSong).toBeNull();
            expect(playSong).not.toHaveBeenCalled();
        });
    });

    it('starts the standalone player on an initial StrictMode mount', async () => {
        const catalog = catalogResponse('initial-autoplay-track');
        const root = createRoot(document.createElement('div'));
        function Bridge() {
            useHaloRuntimeBridge(bridgeActions);
            return null;
        }

        try {
            await act(async () => { root.render(createElement(StrictMode, {}, createElement(Bridge))); });
            expect(catalogResponses).toHaveLength(0);
            await act(async () => { catalog.resolve(); });
            expect(usePlaybackStore.getState().currentSong?.id).toBe('initial-autoplay-track');
        } finally {
            await act(async () => { root.unmount(); });
        }
    });
});

function saveSessionFixture(coverUrl?: string): void {
    config.textContent = JSON.stringify({ resumeAcrossPages: true });
    const queue = ['saved-first', 'saved-second'].map(itemId => ({
        ref: encodeResourceRef({ provider, serverId: null, kind: 'TRACK', itemId }),
        title: itemId,
        coverUrl,
        durationMs: 120000,
    }));
    const saved: SharedPlaybackSession = {
        version: 1, source: 'mini-player', scopeTag: '', playlistRef: null, playlistPersonal: false,
        playlistTotal: 2, playlistNextOffset: 2, queue, index: 1, positionSec: 37,
        volume: 0.5, loopMode: 'one', playing: false, savedAt: Date.now(),
    };
    sessionStorage.setItem(sharedSessionKey, JSON.stringify(saved));
}

function playbackAudioFixture(): HTMLAudioElement {
    const audio = document.createElement('audio');
    vi.spyOn(audio, 'pause').mockImplementation(() => {});
    vi.spyOn(audio, 'load').mockImplementation(() => {});
    bridgeActions.audioRef.current = audio;
    return audio;
}

describe('Halo embedded playback ownership', () => {
    it('restores a paused session with the selected track, queue and resume position', async () => {
        saveSessionFixture();
        await withEmbeddedBridge(async engine => {
            expect(await engine.restoreSharedSession(false)).toBe(true);
            const playback = usePlaybackStore.getState();
            expect(playback.currentSong?.id).toBe('saved-second');
            expect(askedSongKeyRef.current).toBe(`online:${provider}:saved-second`);
            expect(playback.playQueue.map(song => song.id)).toEqual(['saved-first', 'saved-second']);
            expect(playback.playerState).toBe(PlayerState.PAUSED);
            expect(playback.duration).toBe(120);
            expect(currentTime.get()).toBe(37);
            expect(playSong).not.toHaveBeenCalled();

            await engine.resume();
            expect(bridgeActions.pendingResumeTimeRef.current).toBe(37);
            expect(playSong).toHaveBeenCalledWith(playback.currentSong, playback.playQueue, false, {
                shouldNavigateToPlayer: false,
            });
        });
    });

    it('re-reads saved queue covers past the renewal window before they are drawn', async () => {
        const artworkKey = 'A'.repeat(43);
        const coverRef = encodeResourceRef({ provider, serverId: null, kind: 'COVER', itemId: 'u:fixture' });
        const staleCover = `/music/v1/media/${coverRef}?ticket=old&size=512`
            + `#halo-cover=kugou&key=${artworkKey}&initial=512`;
        const freshCover = `/music/v1/media/${coverRef}?ticket=fresh&size=512`
            + `#halo-cover=kugou&key=${artworkKey}&initial=512&exp=${Math.floor(Date.now() / 1000) + 3600}`;
        const getSongDetail = vi.fn(async (item: string): Promise<SongResult> => {
            const encodedRef = encodeResourceRef({ provider, serverId: null, kind: 'TRACK', itemId: item });
            return {
                id: item, name: item, artists: [],
                album: { id: 'album', name: 'Album', coverUrl: freshCover },
                durationMs: 120000,
                sourceRef: { kind: 'online', providerId: provider, mediaId: item, providerData: { encodedRef } },
            };
        });
        registerOnlineMusicProvider({
            id: provider, displayName: 'Fixture', capabilities: { songDetail: true },
            normalizeSong: (raw: unknown) => raw as SongResult,
            playback: { getSongDetail, getAudioSource: async () => null },
        } as never);
        saveSessionFixture(staleCover);

        await withEmbeddedBridge(async engine => {
            expect(await engine.restoreSharedSession(false)).toBe(true);
            const playback = usePlaybackStore.getState();
            expect(getSongDetail).toHaveBeenCalledTimes(2);
            expect(playback.currentSong?.album?.coverUrl).toBe(freshCover);
            expect(playback.playQueue.map(song => song.album?.coverUrl)).toEqual([freshCover, freshCover]);
            expect(playback.playerState).toBe(PlayerState.PAUSED);
        });
    });

    it.each(['clear', 'revocation'])('does not seek a new track when a session restore returns after %s', async cancellation => {
        saveSessionFixture();
        const audio = playbackAudioFixture();
        vi.spyOn(audio, 'readyState', 'get').mockReturnValue(1);
        vi.spyOn(audio, 'duration', 'get').mockReturnValue(120);
        let notifyStarted!: () => void;
        let finish!: () => void;
        const started = new Promise<void>(resolve => { notifyStarted = resolve; });
        const finished = new Promise<void>(resolve => { finish = resolve; });
        playSong.mockImplementationOnce(() => {
            notifyStarted();
            return finished;
        });

        await withEmbeddedBridge(async engine => {
            const restore = engine.restoreSharedSession(true);
            await started;
            if (cancellation === 'clear') engine.clear();
            else clearRevokedPlaybackState({ fullReset: false, revokedProviders: new Set([provider]) });
            playSong(manualSong, [manualSong]);
            audio.currentTime = 8;
            finish();

            await restore;
            expect(audio.currentTime).toBe(8);
        });
    });

    it('clears the active track, audio and position and invalidates pending Folia playback', async () => {
        const audio = playbackAudioFixture();
        audio.src = '/fixture.mp3';
        bridgeActions.pendingResumeTimeRef.current = 12;
        playSong(manualSong, [manualSong]);
        usePlaybackStore.getState().setAudioSrc('/fixture.mp3');
        usePlaybackStore.getState().setDuration(90);
        currentTime.set(12);
        const pending = startPlay(provider);
        const restoring = startRestore();

        await withEmbeddedBridge(async engine => { engine.clear(); });

        expect(pending()).toBe(false);
        expect(restoring()).toBe(false);
        expect(askedSongKeyRef.current).toBeNull();
        expect(usePlaybackStore.getState()).toMatchObject({
            currentSong: null, playQueue: [], audioSrc: null, playerState: PlayerState.IDLE, duration: 0,
        });
        expect(audio.hasAttribute('src')).toBe(false);
        expect(currentTime.get()).toBe(0);
        expect(bridgeActions.pendingResumeTimeRef.current).toBeNull();
    });

    it('keeps an embedded clear in effect if a manual playlist returns late', async () => {
        await withEmbeddedBridge(async engine => {
            const catalog = catalogResponse('late-manual-track', manualPlaylistRef);
            const pending = engine.playPlaylist(manualPlaylistRef);
            await catalog.requested;
            engine.clear();
            catalog.resolve();
            await pending;

            expect(askedSongKeyRef.current).toBeNull();
            expect(usePlaybackStore.getState().currentSong).toBeNull();
            expect(usePlaybackStore.getState().playQueue).toEqual([]);
            expect(playSong).not.toHaveBeenCalled();
        });
    });

    it('does not replace another source with a playlist that returned after its binding was revoked', async () => {
        playSong(manualSong, [manualSong]);
        usePlaybackStore.getState().setPlayerState(PlayerState.PLAYING);
        currentTime.set(15);

        await withEmbeddedBridge(async engine => {
            const catalog = catalogResponse('revoked-track', manualPlaylistRef);
            const pending = engine.playPlaylist(manualPlaylistRef);
            await catalog.requested;
            clearRevokedPlaybackState({ fullReset: false, revokedProviders: new Set([provider]) });
            catalog.resolve();
            await pending;

            expect(usePlaybackStore.getState()).toMatchObject({
                currentSong: manualSong, playQueue: [manualSong], playerState: PlayerState.PLAYING,
            });
            expect(askedSongKeyRef.current).toBe('online:netease:manual-track');
            expect(currentTime.get()).toBe(15);
        });
    });
});
