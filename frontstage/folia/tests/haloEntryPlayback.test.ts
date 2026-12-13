// @vitest-environment jsdom

import 'fake-indexeddb/auto';
import { act, createElement, StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { askedSongKeyRef, askForSong, makeSongCurrent, showSong, startPlay, startRestore } from '../../../src/components/app/playback/currentSong';
import { clearRevokedPlaybackState } from '../../../src/halo/haloAuthRevocation';
import { resetHaloCoverRefresh } from '../../../src/halo/haloCoverRefresh';
import { hasHaloSharedPlaybackSession, playHaloEntryPlaylist, saveHaloSharedPlaybackSnapshot, useHaloRuntimeBridge, type SharedPlaybackSession } from '../../../src/halo/haloDirectAndSession';
import { useHaloEmbeddedPlayback } from '../../../src/halo/haloEmbeddedPlayback';
import { resetHaloPrivacyScopeForTests, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { registerOnlineMusicProvider, unregisterOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { currentTime } from '../../../src/stores/motionSignals';
import { usePlaybackStore } from '../../../src/stores/usePlaybackStore';
import { setStatusMessage } from '../../../src/stores/useStatusMessageStore';
import { replacePlaybackSongInQueue } from '../../../src/utils/appPlaybackGuards';
import { queueIndexOf } from '../../../src/utils/playbackNeighbors';
import { PlayerState, type SongResult } from '../../../src/types';

vi.mock('../../../src/halo/entry', () => ({ whenHaloFrontstageReady: () => Promise.resolve(true) }));

const provider = 'fixture-source';
const playlistRef = encodeResourceRef({ provider, serverId: null, kind: 'PLAYLIST', itemId: 'fixture-list' });
const manualPlaylistRef = encodeResourceRef({ provider, serverId: null, kind: 'PLAYLIST', itemId: 'manual-list' });
const sharedSessionKey = 'halo_music_shared_playback_v1';
const initialPlayback = usePlaybackStore.getState();
const config = document.createElement('script');
const catalogResponses: { ref: string; response: Promise<Response>; onRequest: (signal?: AbortSignal | null) => void }[] = [];

function catalogResponse(trackId: string, ref = playlistRef) {
    let resolve!: (response: Response) => void;
    let onRequest!: (signal?: AbortSignal | null) => void;
    const response = new Promise<Response>(done => { resolve = done; });
    const requested = new Promise<AbortSignal | null | undefined>(done => { onRequest = done; });
    catalogResponses.push({ ref, response, onRequest });
    return {
        requested,
        fail: () => resolve(new Response(null, { status: 429 })),
        resolve: (nextOffset?: number) => resolve(Response.json({
            ...(nextOffset === undefined ? {} : { hasMore: true, nextOffset }),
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
    controls: {
        getSettings(): { liked: boolean | null };
        setLiked(value: boolean): Promise<void>;
        playAt(index: number): boolean;
    };
    subscribe(listener: () => void): () => void;
    view(): { index: number; size: number; note: string; position: number; phase: string };
    seek(seconds: number): void;
    pause(): void;
    clear(): void;
    playEntryPlaylist(autoplay: boolean, signal?: AbortSignal): Promise<void | 'binding-required' | 'empty'>;
    playTrack(ref: string): Promise<void>;
    playQueue(items: { ref: string; title: string }[]): Promise<void>;
    playPlaylist(ref: string, startIndex?: number, signal?: AbortSignal): Promise<void>;
    restoreSharedSession(autoplay: boolean): Promise<boolean>;
    resume(): Promise<void>;
}

async function withEmbeddedBridge(test: (engine: FixtureEngine) => Promise<void>): Promise<void> {
    const frame = document.createElement('iframe') as HTMLIFrameElement & { ncmPlayback?: FixtureEngine };
    frame.dataset.ncmFoliaFrame = '';
    const frameElement = vi.spyOn(window, 'frameElement', 'get').mockReturnValue(frame);
    const root = createRoot(document.createElement('div'));
    function Bridge() {
        useHaloRuntimeBridge(bridgeActions);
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
    setStatusMessage(null);
    history.replaceState(null, '', '/music');
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ autoPlayOnEnter: true, resumeAcrossPages: false });
    document.head.append(config);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    vi.stubGlobal('fetch', async (input: RequestInfo | URL, init?: RequestInit) => {
        if (input === '/music/v1/providers') return Response.json({ items: [] });
        if (input === '/music/v1/featured') return Response.json({ items: [{ encodedRef: playlistRef, guestDefaultPlayer: true }] });
        if (typeof input === 'string' && input.startsWith('/music/v1/catalog/')) {
            const catalog = catalogResponses.shift();
            if (!catalog || !input.startsWith(`/music/v1/catalog/${catalog.ref}?`)) {
                throw new Error(`Unexpected catalog fixture request: ${input}`);
            }
            catalog.onRequest(init?.signal);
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

describe('Halo embedded likes', () => {
    const select = (id: string) => {
        const song: SongResult = {
            ...manualSong, id, sourceRef: { kind: 'online', providerId: provider, mediaId: id },
        };
        playSong(song, [song]);
    };

    beforeEach(() => {
        registerOnlineMusicProvider({
            id: provider, displayName: 'Fixture', capabilities: { likes: true },
            normalizeSong: (raw: unknown) => raw as SongResult,
        } as never);
        select('123');
    });

    it('keeps snapshots pure and honors Retry-After across renders and song changes', async () => {
        const now = vi.spyOn(Date, 'now').mockReturnValue(100_000);
        const fetchLikes = vi.fn()
            .mockResolvedValueOnce(Response.json({}, { status: 429, headers: { 'Retry-After': '60' } }))
            .mockResolvedValueOnce(Response.json({ ids: ['123'], whole: true }));
        vi.stubGlobal('fetch', fetchLikes);
        await withEmbeddedBridge(async engine => {
            const render = () => engine.controls.getSettings().liked;
            expect(render()).toBeNull();
            expect(fetchLikes).not.toHaveBeenCalled();
            const stop = engine.subscribe(render);
            await new Promise(resolve => setTimeout(resolve, 0));
            now.mockReturnValue(159_999);
            for (let i = 0; i < 100; i++) expect(render()).toBeNull();
            select('456');
            expect(fetchLikes).toHaveBeenCalledTimes(1);
            now.mockReturnValue(160_000);
            expect(render()).toBeNull();
            expect(fetchLikes).toHaveBeenCalledTimes(1);
            select('456');
            await vi.waitFor(() => expect(render()).toBe(false));
            select('123');
            expect(render()).toBe(true);
            expect(fetchLikes).toHaveBeenCalledTimes(2);
            stop();
        });
    });

    it('keeps missing ids unknown on partial reads and preserves writes made during the read', async () => {
        let complete!: (response: Response) => void;
        const pending = new Promise<Response>(resolve => { complete = resolve; });
        const fetchLikes = vi.fn().mockReturnValueOnce(pending).mockResolvedValueOnce(Response.json({}));
        vi.stubGlobal('fetch', fetchLikes);
        await withEmbeddedBridge(async engine => {
            const stop = engine.subscribe(() => {});
            await engine.controls.setLiked(false);
            complete(Response.json({ ids: [123, 456], whole: false }));
            select('456');
            await vi.waitFor(() => expect(engine.controls.getSettings().liked).toBe(true));
            select('789');
            expect(engine.controls.getSettings().liked).toBeNull();
            select('123');
            expect(engine.controls.getSettings().liked).toBe(false);
            stop();
        });
    });

    it('discards stale reads even when a binding changes back while both requests are pending', async () => {
        const bind = (bindingId: string) => setActivePrivacyScope('owner', {
            [provider]: { bindingId, authzEpoch: 1, serverId: null },
        });
        bind('first');
        let finish!: (value: Response) => void;
        const pending = new Promise<Response>(resolve => { finish = resolve; });
        const fetchLikes = vi.fn().mockReturnValueOnce(pending).mockResolvedValueOnce(Response.json({ ids: [], whole: true }));
        vi.stubGlobal('fetch', fetchLikes);
        await withEmbeddedBridge(async engine => {
            const stop = engine.subscribe(() => {});
            expect(fetchLikes.mock.calls[0][0]).toContain('expectedBindingId=first');
            bind('second');
            bind('first');
            expect(fetchLikes.mock.calls[0][1].signal.aborted).toBe(true);
            await vi.waitFor(() => expect(engine.controls.getSettings().liked).toBe(false));
            finish(Response.json({ ids: ['123'], whole: true }));
            await new Promise(resolve => setTimeout(resolve, 0));
            expect(engine.controls.getSettings().liked).toBe(false);
            expect(fetchLikes).toHaveBeenCalledTimes(2);
            stop();
        });
    });
});

describe('Halo embedded playback ownership', () => {
    it('plays by visible index across server cursors and retains duplicate queue positions', async () => {
        setActivePrivacyScope('owner', { [provider]: { bindingId: 'mine', authzEpoch: 1, serverId: null } });
        config.textContent = JSON.stringify({ resumeAcrossPages: true });
        let finish!: () => void;
        const tail = new Promise<void>(resolve => { finish = resolve; });
        playSong.mockImplementationOnce((song, queue) => {
            makeSongCurrent({ ...song });
            usePlaybackStore.getState().setPlayQueue(replacePlaybackSongInQueue(queue!, { ...song }));
        });
        const offsets: number[] = [];
        vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
            const query = new URL(url, location.href).searchParams;
            expect(query.has('expectedBindingId')).toBe(false);
            expect(new Headers(init.headers).has('X-Music-Expected-Owner')).toBe(false);
            const offset = Number(query.get('offset'));
            offsets.push(offset);
            const first = offset === 0 ? 0 : offset === 110 ? 100 : 200;
            if (first === 200) await tail;
            const tracks = Array.from({ length: first === 200 ? 30 : 100 }, (_, i) => ({
                ref: { provider, serverId: null, kind: 'TRACK', itemId: String(first + i === 150 ? 1 : first + i + 1) },
                title: `Song ${first + i + 1}`,
            }));
            return Response.json({ tracks, hasMore: first < 200, nextOffset: offset + tracks.length + 10 });
        });
        await withEmbeddedBridge(async engine => {
            await engine.playPlaylist(playlistRef, 150);
            expect(offsets).toEqual([0, 110, 220]);
            expect(engine.view()).toMatchObject({ index: 150, size: 200 });
            finish();
            await vi.waitFor(() => expect(engine.view().size).toBe(230));
            expect(playSong).toHaveBeenCalledTimes(1);
            expect(playSong.mock.calls[0][1]).toHaveLength(200);
            const state = usePlaybackStore.getState();
            expect(queueIndexOf(state.playQueue, state.currentSong)).toBe(150);
            expect(state.playQueue[0].name).toBe('Song 1');
            saveHaloSharedPlaybackSnapshot(true);
            expect(JSON.parse(sessionStorage.getItem(sharedSessionKey)!)).toMatchObject({ index: 150 });
            expect(engine.view()).toMatchObject({ index: 150, size: 230 });
            expect(usePlaybackStore.getState().currentSong?.name).toBe('Song 151');
            expect(engine.controls.playAt(200)).toBe(true);
            expect(usePlaybackStore.getState().currentSong?.name).toBe('Song 201');
        });
    });

    it.each(['pause', 'clear', 'parent', 'scope', 'edit', 'switch'] as const)('discards a late continuation after %s', async action => {
        await withEmbeddedBridge(async engine => {
            const head = catalogResponse('start');
            const tail = catalogResponse('late');
            const parent = new AbortController();
            head.resolve(100);
            await engine.playPlaylist(playlistRef, 0, parent.signal);
            const signal = await tail.requested;
            if (action === 'scope') setActivePrivacyScope('other', {});
            else if (action === 'parent') parent.abort();
            else if (action === 'edit') usePlaybackStore.getState().setPlayQueue(q => [...q, manualSong]);
            else if (action === 'switch') {
                catalogResponse('other', manualPlaylistRef).resolve();
                await engine.playPlaylist(manualPlaylistRef);
            } else engine[action]();
            expect(signal?.aborted).toBe(true);
            const expected = usePlaybackStore.getState().playQueue;
            tail.resolve(200);
            await new Promise(resolve => setTimeout(resolve, 0));
            expect(usePlaybackStore.getState().playQueue).toBe(expected);
            expect(engine.view().note).not.toContain('后续加载失败');
        });
    });

    it('rejects a failure before the requested index and reports a partial queue after landing', async () => {
        await withEmbeddedBridge(async engine => {
            catalogResponse('start').resolve(100);
            catalogResponse('target').fail();
            await expect(engine.playPlaylist(playlistRef, 1)).rejects.toMatchObject({ status: 429 });
            expect(playSong).not.toHaveBeenCalled();
            catalogResponse('start').resolve(100);
            const tail = catalogResponse('tail');
            await engine.playPlaylist(playlistRef);
            usePlaybackStore.getState().setPlayerState(PlayerState.PLAYING);
            tail.fail();
            await vi.waitFor(() => expect(engine.view().note).toContain('歌单后续加载失败，仅加载了 1 首'));
            expect(engine.view().size).toBe(1);
            expect(playSong).toHaveBeenCalledTimes(1);
        });
    });

    it('detects a swallowed failure for a single track and a preview queue even on same-song retries', async () => {
        const ref = encodeResourceRef({ provider, serverId: null, kind: 'TRACK', itemId: 'preview' });
        await withEmbeddedBridge(async engine => {
            await engine.playTrack(ref);
            playSong.mockImplementationOnce(() => {});
            await expect(engine.playTrack(ref)).rejects.toThrow('曲目起播失败');
            playSong.mockImplementationOnce(() => {});
            await expect(engine.playQueue([{ ref, title: 'Preview' }])).rejects.toThrow('曲目起播失败');
        });
    });

    it('rejects when Folia returns without starting the requested track', async () => {
        await withEmbeddedBridge(async engine => {
            catalogResponse('unavailable').resolve(100);
            playSong.mockImplementationOnce(() => {});
            await expect(engine.playPlaylist(playlistRef)).rejects.toThrow('歌单起播失败');
        });
    });

    it('aborts a superseded manual request and ignores its response even when fetch ignores abort', async () => {
        await withEmbeddedBridge(async engine => {
            const a = catalogResponse('A');
            const b = catalogResponse('B', manualPlaylistRef);
            const old = engine.playPlaylist(playlistRef);
            const signal = await a.requested;
            const current = engine.playPlaylist(manualPlaylistRef);
            expect(signal?.aborted).toBe(true);
            await b.requested;
            b.resolve();
            await current;
            a.resolve();
            await old;
            expect(playSong.mock.calls.map(([song]) => song.name)).toEqual(['B']);
        });
    });

    it.each(['pause', 'clear', 'parent', 'scope'] as const)('cancels manual catalog playback on %s', async action => {
        await withEmbeddedBridge(async engine => {
            const catalog = catalogResponse('late');
            const parent = new AbortController();
            const pending = engine.playPlaylist(playlistRef, 0, parent.signal);
            const signal = await catalog.requested;
            if (action === 'parent') parent.abort();
            else if (action === 'scope') setActivePrivacyScope('other', {});
            else engine[action]();
            expect(signal?.aborted).toBe(true);
            catalog.resolve();
            await pending;
            expect(playSong).not.toHaveBeenCalled();
        });
    });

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

    it('seeks a prepared queue without starting audio or carrying a stale resume position', async () => {
        saveSessionFixture();
        playbackAudioFixture();
        await withEmbeddedBridge(async engine => {
            expect(await engine.restoreSharedSession(false)).toBe(true);
            engine.seek(17.8);
            expect(engine.view()).toMatchObject({ phase: 'paused', position: 17.8 });
            expect(bridgeActions.pendingResumeTimeRef.current).toBe(17.8);
            window.dispatchEvent(new Event('pagehide'));
            expect(JSON.parse(sessionStorage.getItem(sharedSessionKey)!))
                .toMatchObject({ positionSec: 17.8, playing: false });
            engine.seek(0);
            expect(engine.view().position).toBe(0);
            expect(playSong).not.toHaveBeenCalled();
            await engine.resume();
            expect(playSong).toHaveBeenCalledOnce();
            expect(bridgeActions.pendingResumeTimeRef.current).toBeNull();
        });
    });

    it('leaves startup to the mini-player even without a tab snapshot', async () => {
        sessionStorage.removeItem(sharedSessionKey);
        expect(hasHaloSharedPlaybackSession()).toBe(false);
        await withEmbeddedBridge(async engine => {
            expect(hasHaloSharedPlaybackSession()).toBe(true);
            expect(await engine.restoreSharedSession(true)).toBe(false);
            expect(playSong).not.toHaveBeenCalled();
        });
    });

    it('keeps a paused handoff through two page loads and uses the deck after playback starts', async () => {
        saveSessionFixture();
        for (let page = 0; page < 2; page++) {
            makeSongCurrent(null);
            usePlaybackStore.setState(initialPlayback);
            currentTime.set(0);
            bridgeActions.pendingResumeTimeRef.current = null;
            const audio = playbackAudioFixture();
            expect(hasHaloSharedPlaybackSession()).toBe(true);
            await withEmbeddedBridge(async engine => {
                expect(await engine.restoreSharedSession(false)).toBe(true);
                expect(currentTime.get()).toBe(37);
                expect(usePlaybackStore.getState()).toMatchObject({ playerState: PlayerState.PAUSED, audioSrc: null });
                expect(playSong).not.toHaveBeenCalled();
                const saved = () => JSON.parse(sessionStorage.getItem(sharedSessionKey)!);
                expect(saved()).toMatchObject({ index: 1, positionSec: 37, playing: false });
                window.dispatchEvent(new Event('pagehide'));
                expect(saved()).toMatchObject({ index: 1, positionSec: 37, playing: false });
                if (page === 0) return;

                await engine.resume();
                currentTime.set(0);
                usePlaybackStore.getState().setAudioSrc('/fixture');
                window.dispatchEvent(new Event('pagehide'));
                expect(saved().positionSec).toBe(37);

                // Simulate App's loadedmetadata consuming the pending seek, then a real seek to zero.
                bridgeActions.pendingResumeTimeRef.current = null;
                currentTime.set(37);
                audio.currentTime = 49;
                usePlaybackStore.getState().setPlayerState(PlayerState.PLAYING);
                expect(saved()).toMatchObject({ positionSec: 49, playing: true });
                audio.currentTime = 0;
                usePlaybackStore.getState().setPlayerState(PlayerState.PAUSED);
                expect(saved()).toMatchObject({ positionSec: 0, playing: false });
            });
        }
    });

    it('keeps the pause when leaving the page while the playing deck is still fading out', async () => {
        saveSessionFixture();
        const audio = playbackAudioFixture();
        await withEmbeddedBridge(async engine => {
            expect(await engine.restoreSharedSession(false)).toBe(true);
            bridgeActions.pendingResumeTimeRef.current = null;
            Object.defineProperties(audio, {
                paused: { value: false },
                currentSrc: { value: '/fixture' },
            });
            audio.currentTime = 38;
            const playback = usePlaybackStore.getState();
            playback.setAudioSrc('/fixture');
            playback.setPlayerState(PlayerState.PLAYING);
            playback.setPlayerState(PlayerState.PAUSED);
            window.dispatchEvent(new Event('pagehide'));
            expect(JSON.parse(sessionStorage.getItem(sharedSessionKey)!))
                .toMatchObject({ playing: false, positionSec: 38, index: 1 });
        });
    });

    it('preserves the selected duplicate when a paused queue is saved again', async () => {
        saveSessionFixture();
        const session = JSON.parse(sessionStorage.getItem(sharedSessionKey)!) as SharedPlaybackSession;
        session.queue[1] = { ...session.queue[0], title: 'second copy' };
        sessionStorage.setItem(sharedSessionKey, JSON.stringify(session));
        await withEmbeddedBridge(async engine => {
            expect(await engine.restoreSharedSession(false)).toBe(true);
            const { playQueue, currentSong } = usePlaybackStore.getState();
            const refreshed = { ...currentSong!, replayGain: { trackGain: -3 } };
            makeSongCurrent(refreshed);
            usePlaybackStore.getState().setPlayQueue(replacePlaybackSongInQueue(playQueue, refreshed));
            expect(engine.view()).toMatchObject({ index: 1, size: 2 });
            const saved = JSON.parse(sessionStorage.getItem(sharedSessionKey)!) as SharedPlaybackSession;
            expect(saved).toMatchObject({ index: 1, positionSec: 37 });
            expect(saved.queue).toEqual([expect.objectContaining({ title: 'saved-first' }), expect.objectContaining({ title: 'second copy' })]);
        });
    });

    it('passes the autoplay seek to the selected play and never re-seeks a later song', async () => {
        saveSessionFixture();
        const audio = playbackAudioFixture();
        vi.spyOn(audio, 'duration', 'get').mockReturnValue(120);
        await withEmbeddedBridge(async engine => {
            expect(await engine.restoreSharedSession(true)).toBe(true);
            expect(playSong).toHaveBeenCalledWith(expect.objectContaining({ id: 'saved-second' }),
                expect.any(Array), false, expect.objectContaining({ startAtSec: 37 }));
            playSong(manualSong, [manualSong]);
            audio.currentTime = 8;
            audio.dispatchEvent(new Event('loadedmetadata'));
            expect(audio.currentTime).toBe(8);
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
