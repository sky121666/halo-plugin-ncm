import { useEffect, useRef, type RefObject } from 'react';
import { dropPlaysInFlight, makeSongCurrent } from '../components/app/playback/currentSong';
import { findPlaybackDecks } from '../components/hifi/useWebEngineYield';
import { clearPrefetchRuntime } from '../services/prefetchService';
import { PlayerState, type SongResult } from '../types';
import type { PlaybackNavigationOptions } from '../types/appPlayback';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { usePlaybackStore } from '../stores/usePlaybackStore';
import { haloSettings, haloTrackId, toSong } from './haloApi';
import { isRevokedHaloAudioSource } from './haloAudioSource';
import { displayedLyricOwner } from '../utils/onlineLyricsState';
import { lyricOwnerChanges } from './haloLyricScope';
import { isPersonalPlaybackSong, withoutPersonalLyrics } from './haloPlaybackPrivacy';
import { haloSessionChanges } from './haloFoliaBinding';
import {
    canResumePlayback, forgetPlayback, isNewerPlaybackSession, playbackOwnership,
    owningFoliaFrame, playbackTime, readPlaybackSession, rememberPlayback, type PlaybackTrack,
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
    const saved = readPlaybackSession();
    if (!saved) return null;
    if ('closed' in saved) return 'closed' as const;
    const queue = saved.queue.map((track, index) => toSong({
        id: track.id, name: track.title, artistNames: track.artist, coverUrl: track.cover,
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
    return {
        id,
        title: song.name,
        artist: song.artists.map(artist => artist.name).join(' / '),
        cover: song.album?.coverUrl,
        durationMs: playbackTime(song.durationMs),
    };
}

type PlaybackControls = {
    playSong: (song: SongResult, queue: SongResult[], isFm: boolean, options: PlaybackNavigationOptions) => Promise<void>;
    abortTransition: () => void;
    getDisplayElement: () => HTMLAudioElement | null;
    keepDisplayedTrack: (resume: boolean) => HTMLAudioElement | null;
};

export function invalidateHaloPlaybackIdentity(
    active: HTMLAudioElement | null, controls: Omit<PlaybackControls, 'playSong'>,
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
        let departing = false;
        let privateMarkerWritten = false;
        let lastWrittenAt = 0;
        const ownership = playbackOwnership(() => {
            ownsPlayback = false;
            if (audioRef.current && !audioRef.current.paused) latest.current.pausePlayback();
        });
        const save = (force: boolean) => {
            const media = audioRef.current;
            if (!ownsPlayback || departing) return;
            const now = Date.now();
            if (!force && now - lastWrittenAt < 2000) return;
            const { currentSong, playQueue } = usePlaybackStore.getState();
            if (currentSong && isPersonalPlaybackSong(currentSong)) {
                // 私人队列随当前文档播放，跨文档只保存无曲目内容的会话标记。
                if (!privateMarkerWritten) {
                    forgetPlayback();
                    privateMarkerWritten = true;
                    lastWrittenAt = now;
                }
                return;
            }
            if (!media || media.readyState < 1) return;
            privateMarkerWritten = false;
            const selected = currentSong && snapshotTrack(currentSong);
            if (!selected) return;
            const queue = playQueue.map(snapshotTrack).filter(track => track !== null);
            let index = queue.findIndex(track => track.id === selected.id);
            if (index < 0) {
                queue.unshift(selected);
                index = 0;
            }
            lastWrittenAt = rememberPlayback({
                queue, index, time: media.currentTime, duration: media.duration, playing: !media.paused && !media.ended,
            });
        };
        const onMedia = (event: Event) => {
            if (event.target !== audioRef.current || departing) return;
            if (event.type === 'playing') {
                ownsPlayback = true;
                ownership.claim();
            }
            save(event.type !== 'timeupdate');
        };
        let renewing: ReturnType<typeof invalidateHaloPlaybackIdentity> = null;
        const onIdentityChange = () => {
            const controls = latest.current.controls;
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
        const onHide = () => { save(true); departing = true; };
        const onVisibility = () => { if (document.visibilityState === 'hidden') save(true); };
        const onShow = (event: PageTransitionEvent) => {
            departing = false;
            if (!event.persisted) return;
            // 同一标签页在另一文档上写过进度时，用它重新建立本页的会话。
            const saved = readPlaybackSession();
            if (saved && isNewerPlaybackSession(saved, lastWrittenAt)) location.reload();
        };
        const events = ['playing', 'pause', 'seeked', 'timeupdate'] as const;
        events.forEach(type => document.addEventListener(type, onMedia, true));
        document.addEventListener('visibilitychange', onVisibility);
        window.addEventListener('pagehide', onHide);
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
        return () => {
            events.forEach(type => document.removeEventListener(type, onMedia, true));
            document.removeEventListener('visibilitychange', onVisibility);
            window.removeEventListener('pagehide', onHide);
            window.removeEventListener('pageshow', onShow);
            lyricOwnerChanges.removeEventListener('change', clearPersonalLyrics);
            haloSessionChanges.removeEventListener('identitychange', onIdentityChange);
            ownership.close();
        };
    }, [audioRef]);
}
