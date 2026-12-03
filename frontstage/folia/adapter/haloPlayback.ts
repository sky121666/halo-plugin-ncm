import { useEffect, useRef, type RefObject } from 'react';
import { dropPlaysInFlight, makeSongCurrent, playsDroppedSoFar, playsStartedSoFar } from '../components/app/playback/currentSong';
import { findPlaybackDecks } from '../components/hifi/useWebEngineYield';
import { clearPrefetchRuntime } from '../services/prefetchService';
import { PlayerState, type SongResult } from '../types';
import type { PlaybackNavigationOptions } from '../types/appPlayback';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { usePlaybackStore } from '../stores/usePlaybackStore';
import { haloSettings, haloTrackId } from './haloApi';
import { isRevokedHaloAudioSource } from './haloAudioSource';
import { displayedLyricOwner } from '../utils/onlineLyricsState';
import { lyricOwnerChanges } from './haloLyricScope';
import { isPersonalPlaybackSong, withoutPersonalLyrics } from './haloPlaybackPrivacy';
import { foliaSessionSignal, haloSessionChanges, personalPlaybackOwner, resolvePlaybackAccount } from './haloFoliaBinding';
import { clearPersonalPlayback, hasPersonalPlaybackRecord, playlistPosition, readPersonalPlayback, rememberPersonalPlayback,
    songFromPlaybackTrack } from './haloPersonalPlayback';
import {
    canResumePlayback, forgetPlayback, isNewerPlaybackSession, playbackOwnership,
    owningFoliaFrame, pauseTabResume, playbackTime, readPersonalPlaybackHint, readPlaybackSession,
    rememberPlayback, shouldResumePlayback, whenPlaybackIsFree, type PlaybackTrack,
} from './playbackSession';

const prefsKey = 'ncm-player:prefs';

function read(key: string) {
    try {
        return localStorage.getItem(key);
    } catch {
        return null;
    }
}

function decode<T>(key: string): T | undefined {
    try {
        return JSON.parse(read(key) ?? 'null') ?? undefined;
    } catch {
        return undefined;
    }
}

type LegacyPlaybackPreferences = { volume?: number; muted?: boolean; mode?: 'loop' | 'order' | 'single' | 'shuffle' };

/** 仅在配置同步初始化前恢复原浏览器的播放设置。 */
export function applyHaloPlaybackPreferences() {
    const prefs = decode<LegacyPlaybackPreferences>(prefsKey);
    const store = useAudioSettingsStore;
    const native = store.getState();
    const mode = prefs?.mode;
    const volume = prefs?.volume;
    store.setState({
        volume: typeof volume === 'number' && Number.isFinite(volume) ? Math.min(1, Math.max(0, volume))
            : read('player_volume') === null ? haloSettings.volume : native.volume,
        loopMode: mode === 'order' ? 'off' : mode === 'single' ? 'one' : mode === 'loop' || mode === 'shuffle' ? 'all'
            : read('player_loop_mode') !== null ? native.loopMode
                : haloSettings.mode === 'single' ? 'one' : haloSettings.mode === 'order' ? 'off' : 'all',
        isMuted: typeof prefs?.muted === 'boolean' ? prefs.muted : native.isMuted,
    });
}

export function readHaloPlaybackSession() {
    if (readPersonalPlaybackHint() && hasPersonalPlaybackRecord()) return 'closed' as const;
    const saved = readPlaybackSession(true);
    if (!saved) return null;
    if ('closed' in saved) return 'closed' as const;
    const queue = saved.queue.map((track, index) => songFromPlaybackTrack({
        ...track,
        durationMs: track.durationMs || (index === saved.index ? saved.duration * 1000 : 0),
    }));
    return {
        song: queue[saved.index], queue, time: saved.time,
        autoplay: !owningFoliaFrame() && haloSettings.resume && canResumePlayback(saved),
    };
}

function snapshotTrack(song: SongResult): PlaybackTrack | null {
    const id = haloTrackId(song);
    if (!id || isPersonalPlaybackSong(song)) return null;
    const data = song.sourceRef?.kind === 'online' ? song.sourceRef.providerData : undefined;
    return {
        id,
        title: song.name,
        artist: song.artists.map(artist => artist.name).join(' / '),
        cover: song.album?.coverUrl,
        durationMs: playbackTime(song.durationMs),
        ...playlistPosition(data?.haloPlaylistId, data?.haloPlaylistOffset),
    };
}

type PlaybackControls = {
    playSong: (song: SongResult, queue: SongResult[], isFm: boolean, options: PlaybackNavigationOptions) => Promise<void>;
    cancelAutoplay: () => void;
    abortTransition: () => void;
    getDisplayElement: () => HTMLAudioElement | null;
    keepDisplayedTrack: (resume: boolean) => HTMLAudioElement | null;
};

type PlaySelection = (song: SongResult, queue: SongResult[], time: number, autoplay: boolean) => void | Promise<void>;

async function verifiedPersonalSelection(signal?: AbortSignal) {
    signal?.throwIfAborted();
    if (!hasPersonalPlaybackRecord()) return null;
    const session = foliaSessionSignal();
    await resolvePlaybackAccount(signal);
    signal?.throwIfAborted();
    const owner = personalPlaybackOwner();
    if (!owner || session.aborted) return null;
    const saved = readPersonalPlayback(owner);
    return saved && { ...saved, session };
}

type Selection = { song: SongResult; queue: SongResult[]; time: number };
let cancelLoading: (() => void) | undefined;
async function loadSelection(saved: Selection, play: PlaySelection, autoplay: boolean, signal?: AbortSignal) {
    signal?.throwIfAborted();
    const loading = play(saved.song, saved.queue, saved.time, autoplay);
    const starts = playsStartedSoFar();
    const abort = () => { if (playsStartedSoFar() === starts) cancelLoading?.(); };
    signal?.addEventListener('abort', abort, { once: true });
    try {
        if (signal?.aborted) abort();
        await loading;
        signal?.throwIfAborted();
    } finally { signal?.removeEventListener('abort', abort); }
}

let requested: { autoplay: boolean; signal?: AbortSignal; result: Promise<boolean> } | undefined;

/** Recheck the live account before even decoding song titles. True means the selection was handed to Folia. */
export async function restorePersonalPlayback(autoplay: boolean, play: PlaySelection, signal?: AbortSignal): Promise<boolean> {
    signal?.throwIfAborted();
    if (requested && !requested.signal?.aborted && ((!autoplay && requested.autoplay)
        || (requested.autoplay === autoplay && requested.signal === signal))) {
        const result = await requested.result;
        signal?.throwIfAborted();
        return result;
    }
    const starts = playsStartedSoFar(), drops = playsDroppedSoFar();
    const result: Promise<boolean> = verifiedPersonalSelection(signal).then(async saved => {
        signal?.throwIfAborted();
        if (!saved || saved.session.aborted || requested?.result !== result
            || playsStartedSoFar() !== starts || playsDroppedSoFar() !== drops) return false;
        await loadSelection(saved, play, autoplay, signal);
        return !saved.session.aborted;
    });
    requested = { autoplay, signal, result };
    try { return await result; }
    finally { if (requested?.result === result) requested = undefined; }
}

async function restoreStandalonePlayback(play: PlaySelection, signal: AbortSignal) {
    const starts = playsStartedSoFar();
    const personal = readPersonalPlaybackHint() && hasPersonalPlaybackRecord();
    const saved = personal ? await verifiedPersonalSelection(signal) : readHaloPlaybackSession();
    if (!saved || saved === 'closed') return;
    const valid = () => !signal.aborted && !('session' in saved && saved.session.aborted);
    const untouched = () => valid() && playsStartedSoFar() === starts && !usePlaybackStore.getState().currentSong;
    let restored = false;
    let ownStart = starts;
    const start = async (autoplay: boolean, gate: AbortSignal) => {
        if (!untouched() || gate.aborted) return;
        const loading = loadSelection(saved, play, autoplay && shouldResumePlayback(), gate);
        ownStart = playsStartedSoFar();
        try {
            await loading;
            restored = true;
        } catch (error) {
            if (!gate.aborted) throw error;
        }
    };
    if (haloSettings.resume && shouldResumePlayback()) {
        await whenPlaybackIsFree(gate => start(true, AbortSignal.any([signal, gate])));
    }
    if (!restored && valid() && playsStartedSoFar() === ownStart && !usePlaybackStore.getState().currentSong) {
        await loadSelection(saved, play, false, signal);
    }
}

export function invalidateHaloPlaybackIdentity(
    active: HTMLAudioElement | null, controls: Omit<PlaybackControls, 'playSong' | 'cancelAutoplay'>,
) {
    dropPlaysInFlight();
    clearPrefetchRuntime();
    const state = usePlaybackStore.getState();
    const { currentSong, transitionDisplay, audioSrc, playQueue } = state;
    const queue = playQueue.filter(song => !isPersonalPlaybackSong(song));
    const tail = controls.getDisplayElement();
    const revoked = new Set(findPlaybackDecks(active).filter(deck =>
        isRevokedHaloAudioSource(deck.currentSrc) || isRevokedHaloAudioSource(deck.getAttribute('src'))));
    const privateCurrent = Boolean(currentSong && isPersonalPlaybackSong(currentSong));
    const privateTail = Boolean(transitionDisplay?.song && isPersonalPlaybackSong(transitionDisplay.song));
    const currentDeck = tail && audioSrc && (tail.currentSrc === audioSrc || tail.getAttribute('src') === audioSrc)
        ? tail : active;
    if (privateCurrent && currentDeck) revoked.add(currentDeck);
    if (privateTail && tail) revoked.add(tail);
    const currentRevoked = privateCurrent || isRevokedHaloAudioSource(audioSrc) || Boolean(active && revoked.has(active));
    const tailRevoked = privateTail || Boolean(tail && revoked.has(tail));
    const time = playbackTime(currentDeck?.currentTime);
    const autoplay = Boolean(currentDeck && !currentDeck.ended && state.playerState !== PlayerState.PAUSED &&
        (!currentDeck.paused || state.playerState === PlayerState.PLAYING));

    // If only the arriving deck lost access, Folia can keep the outgoing track on the same element.
    const keptTail = currentRevoked && !tailRevoked && tail?.currentSrc && !tail.ended
        && controls.keepDisplayedTrack(!tail.paused);
    if (!keptTail && (currentRevoked || tailRevoked)) controls.abortTransition();
    for (const deck of revoked) {
        deck.pause();
        deck.removeAttribute('src');
        deck.load();
    }

    if (!currentRevoked || keptTail) {
        if (queue.length !== playQueue.length) state.setPlayQueue(queue);
        return null;
    }

    const song = privateCurrent ? null : currentSong;
    // A recovery for the old source must give up even when the same song is selected again.
    makeSongCurrent(song);
    usePlaybackStore.setState({
        playQueue: queue, audioSrc: null, lyrics: null,
        cachedCoverUrl: null, duration: 0, currentLineIndex: -1, handoffLineIndex: -1,
        playerState: PlayerState.IDLE, isLoadingToPlay: false, transitionDisplay: null,
        activePlaybackContext: 'main',
    });
    return song ? { song, startAtSec: time, autoplay } : null;
}

export function useHaloPlaybackSession(
    audioRef: RefObject<HTMLAudioElement | null>, pausePlayback: () => void, controls: PlaybackControls,
) {
    const latest = useRef({ pausePlayback, controls });
    latest.current = { pausePlayback, controls };
    useEffect(() => {
        // Embedding can restore a paused selection before the parent makes a resume request.
        // Acquire ownership on actual playback so that passive restore cannot clear that intent.
        let ownsPlayback = !owningFoliaFrame();
        const heard = new WeakMap<HTMLMediaElement, string>();
        const sounding = (media: HTMLMediaElement | null) => Boolean(media && !media.paused && !media.ended
            && heard.get(media) === (media.currentSrc || media.src));
        const hasSound = () => sounding(audioRef.current) || sounding(latest.current.controls.getDisplayElement());
        let departing = false;
        let privateMarkerWritten = false;
        let lastWrittenAt = 0;
        let checkedQueue: SongResult[] | undefined;
        let hasPrivateTracks = false;
        const lifetime = new AbortController();
        const cancel = () => {
            dropPlaysInFlight();
            latest.current.controls.cancelAutoplay();
            latest.current.controls.abortTransition();
            latest.current.pausePlayback();
        };
        const cancelPending = () => { if (!hasSound()) cancel(); };
        cancelLoading = cancelPending;
        const ownership = playbackOwnership(() => {
            // A request from another page cannot interrupt the established audible deck.
            if (hasSound()) return;
            ownsPlayback = false;
            ownership.release();
            pauseTabResume();
            cancel();
        });
        const save = (force: boolean, justStarted = false) => {
            if (departing) return;
            const now = Date.now();
            if (!force && now - lastWrittenAt < 2000) return;
            const { currentSong, playQueue, transitionDisplay, audioSrc, playerState } = usePlaybackStore.getState();
            const song = transitionDisplay?.song ?? currentSong;
            const media = transitionDisplay ? latest.current.controls.getDisplayElement() : audioRef.current;
            if (!song || !media || media.readyState < 1 || (!transitionDisplay &&
                (!audioSrc || audioSrc !== (media.currentSrc || media.getAttribute('src'))))) return;
            const playing = sounding(media) && (justStarted || playerState !== PlayerState.PAUSED);
            if (checkedQueue !== playQueue) {
                checkedQueue = playQueue;
                hasPrivateTracks = playQueue.some(isPersonalPlaybackSong);
            }
            if (hasPrivateTracks || isPersonalPlaybackSong(song)) {
                if (!privateMarkerWritten) {
                    forgetPlayback();
                    privateMarkerWritten = true;
                }
                const owner = personalPlaybackOwner();
                if (owner) lastWrittenAt = rememberPersonalPlayback(owner, song, playQueue, media.currentTime, playing);
                return;
            }
            if (!ownsPlayback) return;
            if (privateMarkerWritten || readPersonalPlaybackHint()) clearPersonalPlayback();
            privateMarkerWritten = false;
            const selected = snapshotTrack(song);
            if (!selected) return;
            const queue = playQueue.map(snapshotTrack).filter(track => track !== null);
            let index = queue.findIndex(track => track.id === selected.id
                && track.playlistId === selected.playlistId && track.playlistOffset === selected.playlistOffset);
            if (index < 0) {
                queue.unshift(selected);
                index = 0;
            }
            lastWrittenAt = rememberPlayback({
                queue, index, time: media.currentTime, duration: media.duration, playing,
            });
        };
        const onMedia = (event: Event) => {
            const media = audioRef.current;
            if (!media || event.target !== media || departing) return;
            if (event.type === 'playing') {
                ownsPlayback = true;
                heard.set(media, media.currentSrc || media.src);
                ownership.claim();
            } else if (event.type === 'timeupdate') {
                ownership.touch();
            } else if (event.type === 'pause' || event.type === 'ended') {
                if (heard.has(media)) pauseTabResume();
                heard.delete(media);
                ownership.release();
            }
            save(event.type !== 'timeupdate', event.type === 'playing');
        };
        let renewing: ReturnType<typeof invalidateHaloPlaybackIdentity> = null;
        const onIdentityChange = () => {
            privateMarkerWritten = false;
            const controls = latest.current.controls;
            controls.cancelAutoplay();
            const replacement = invalidateHaloPlaybackIdentity(audioRef.current, controls);
            const { currentSong, playQueue, audioSrc, isFmMode } = usePlaybackStore.getState();
            // A second change while taking a new address still needs to resolve the same selection.
            const pending = !audioSrc && renewing?.song === currentSong ? renewing : null;
            const selection = replacement ?? pending;
            renewing = selection && { ...selection };
            if (!renewing) return;
            const attempt = renewing;
            const { song, startAtSec, autoplay } = attempt;
            const complete = () => { if (renewing === attempt) renewing = null; };
            void controls.playSong(song, playQueue, isFmMode, { startAtSec, autoplay, shouldNavigateToPlayer: false })
                .then(complete, complete);
        };
        const onHide = () => {
            if (departing) return;
            save(true);
            if (!hasSound() || usePlaybackStore.getState().playerState === PlayerState.PAUSED) pauseTabResume();
            departing = true;
            lifetime.abort();
            dropPlaysInFlight();
            latest.current.controls.cancelAutoplay();
            ownership.release();
        };
        const onVisibility = () => { if (document.visibilityState === 'hidden') save(true); };
        const onShow = (event: PageTransitionEvent) => {
            departing = false;
            if (!event.persisted) return;
            // 同一标签页在另一文档上写过进度时，用它重新建立本页的会话。
            const saved = readPlaybackSession(true);
            const { currentSong, playQueue } = usePlaybackStore.getState();
            if (privateMarkerWritten || readPersonalPlaybackHint() || (currentSong && isPersonalPlaybackSong(currentSong))
                || playQueue.some(isPersonalPlaybackSong) || (saved && isNewerPlaybackSession(saved, lastWrittenAt))) location.reload();
        };
        const events = ['playing', 'pause', 'ended', 'seeked', 'timeupdate'] as const;
        events.forEach(type => document.addEventListener(type, onMedia, true));
        document.addEventListener('visibilitychange', onVisibility);
        // The parent document leaves before its embedded frame in Chromium. Sample once while the deck is audible.
        const host = owningFoliaFrame()?.ownerDocument.defaultView;
        host?.addEventListener('pagehide', onHide, true);
        window.addEventListener('ncm:playback-pagehide', onHide);
        window.addEventListener('pagehide', onHide, true);
        window.addEventListener('pageshow', onShow);
        const clearPersonalLyrics = () => {
            const { currentSong, playQueue, transitionDisplay, lyrics } = usePlaybackStore.getState();
            const personal = currentSong?.onlineLyricsState;
            const tail = transitionDisplay?.song?.onlineLyricsState || displayedLyricOwner(transitionDisplay?.lyrics);
            usePlaybackStore.setState({
                ...(personal && currentSong ? { currentSong: withoutPersonalLyrics(currentSong) } : {}),
                ...(displayedLyricOwner(lyrics) || personal?.lyricsSource === 'imported' || personal?.hasOnlineOverride
                    ? { lyrics: null, currentLineIndex: -1, handoffLineIndex: -1 } : {}),
                ...(tail && transitionDisplay?.song ? { transitionDisplay: {
                    ...transitionDisplay, song: withoutPersonalLyrics(transitionDisplay.song), lyrics: null,
                } } : {}),
                ...(playQueue.some(song => song.onlineLyricsState)
                    ? { playQueue: playQueue.map(withoutPersonalLyrics) } : {}),
            });
        };
        lyricOwnerChanges.addEventListener('change', clearPersonalLyrics);
        haloSessionChanges.addEventListener('identitychange', onIdentityChange);
        const stopStore = usePlaybackStore.subscribe((state, previous) => {
            if (departing) return;
            if (!state.currentSong && !state.playQueue.length && (previous.currentSong || previous.playQueue.length)) {
                clearPersonalPlayback();
                forgetPlayback();
            } else if (state.currentSong && state.playerState === PlayerState.PAUSED && previous.playerState !== PlayerState.PAUSED) {
                // A manual pause can still be fading out when pagehide arrives.
                pauseTabResume();
                save(true);
            } else if (state.currentSong === previous.currentSong && state.playQueue !== previous.playQueue) {
                save(true);
            }
        });
        if (!owningFoliaFrame()) {
            void restoreStandalonePlayback((song, queue, time, autoplay) => latest.current.controls.playSong(song, queue, false,
                { startAtSec: time, autoplay, shouldNavigateToPlayer: false }), lifetime.signal)
                .catch(() => { /* An unverifiable account stays silent. The next explicit restore can retry. */ });
        }
        return () => {
            lifetime.abort();
            if (cancelLoading === cancelPending) cancelLoading = undefined;
            stopStore();
            events.forEach(type => document.removeEventListener(type, onMedia, true));
            document.removeEventListener('visibilitychange', onVisibility);
            host?.removeEventListener('pagehide', onHide, true);
            window.removeEventListener('ncm:playback-pagehide', onHide);
            window.removeEventListener('pagehide', onHide, true);
            window.removeEventListener('pageshow', onShow);
            lyricOwnerChanges.removeEventListener('change', clearPersonalLyrics);
            haloSessionChanges.removeEventListener('identitychange', onIdentityChange);
            ownership.close();
        };
    }, [audioRef]);
}
