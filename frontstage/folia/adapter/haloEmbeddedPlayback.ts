import { useEffect, useRef } from 'react';
import { playsStartedSoFar } from '../components/app/playback/currentSong';
import {
    selectDisplayDuration, selectDisplayPlayerState, selectDisplaySong, usePlaybackStore,
} from '../stores/usePlaybackStore';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { shownLoopMode } from '../utils/loopMode';
import { observeCurrentLike } from './haloCurrentLike';
import { restorePersonalPlayback } from './haloPlayback';
import { omni } from '../services/onlineMusic/omni';
import { PlayerState, type SongResult } from '../types';
import { songFromPlaybackTrack } from './haloPersonalPlayback';
import { selectEntryPlaylist } from './haloPlaylistEntry';
import { observeHaloPlaylistQueue } from './haloPlaylistContinuation';
import { useHaloTrackFeedback } from './haloProvider';
import {
    isPlaybackId, owningFoliaFrame, playbackTime, readPlaybackSession,
    type FoliaPlayback, type PlaybackPosition, type PlaybackView, type QueueTrack,
} from './playbackSession';

interface FoliaActions {
    time(): number;
    resume(): Promise<void>;
    toggle(): void;
    step(direction: -1 | 1): void;
    seek(time: number): void;
    play(song: SongResult, queue: SongResult[], time: number, autoplay: boolean): void;
    openLyrics(): void;
}

function queueTrack(song: SongResult): QueueTrack {
    return {
        id: String(song.id), title: song.name, artist: song.artists.map(artist => artist.name).join(' / '),
        cover: song.album?.coverUrl ?? '',
    };
}

function playbackView(time: number, index: number): PlaybackView {
    const state = usePlaybackStore.getState();
    const song = selectDisplaySong(state);
    const feedback = song && useHaloTrackFeedback.getState().get(String(song.id));
    const note = feedback?.text ?? '';
    const trial = state.audioSrc && !state.transitionDisplay
        ? omni.isPreviewAudioSource(state.audioSrc) : feedback?.trial === true;
    const playing = selectDisplayPlayerState(state) === PlayerState.PLAYING;
    const loading = !state.transitionDisplay && state.isLoadingToPlay;
    const phase = loading ? 'loading' : playing ? 'playing' : feedback?.failed ? 'error'
        : song ? 'paused' : 'idle';
    return {
        track: song ? queueTrack(song) : {id: '', title: '网抑云', artist: ''},
        size: state.playQueue.length,
        index,
        position: playbackTime(time), duration: playbackTime(selectDisplayDuration(state)),
        phase, trial, note: loading ? '加载音源…' : note,
    };
}

function readLegacySelection(playlist: string): { id: string; time: number } | null {
    if (readPlaybackSession()) return null;
    try {
        const saved = JSON.parse(sessionStorage.getItem('ncm-mini-player:v1') ?? 'null');
        if (saved?.version === 1 && saved.playlist === playlist && isPlaybackId(saved.id)
            && typeof saved.position === 'number' && Number.isFinite(saved.position) && saved.position >= 0) {
            return { id: saved.id, time: saved.position };
        }
    } catch {
        // A blocked or invalid legacy session can start from the selected playlist.
    }
    return null;
}

export function useHaloEmbeddedPlayback(actions: FoliaActions) {
    const current = useRef(actions);
    current.current = actions;
    useEffect(() => {
        const listeners = new Set<() => void>();
        const changed = () => { for (const listener of listeners) listener(); };
        const pages = observeHaloPlaylistQueue(changed);
        const frame = owningFoliaFrame();
        if (!frame) return () => pages.dispose();
        let starting: AbortController | undefined;
        const loadSelection = (position: PlaybackPosition, autoplay: boolean) => {
            starting?.abort();
            const queue = position.queue.map(track => songFromPlaybackTrack(track));
            const song = queue[position.index];
            if (song) current.current.play(song, queue, position.time, autoplay);
        };
        const like = observeCurrentLike(changed);
        let source: SongResult[] | undefined;
        let queue: readonly QueueTrack[] = Object.freeze([]);
        let index = 0;
        let displayed: SongResult | null = null;
        function readQueue() {
            const state = usePlaybackStore.getState();
            const song = selectDisplaySong(state);
            const changed = state.playQueue !== source;
            if (changed) {
                const next = state.playQueue.map((song, i) => {
                    const previous = queue[i];
                    if (source?.[i] === song) return previous;
                    const item = queueTrack(song);
                    return previous && previous.id === item.id && previous.title === item.title
                        && previous.artist === item.artist && previous.cover === item.cover ? previous : Object.freeze(item);
                });
                if (next.length !== queue.length || next.some((item, i) => item !== queue[i])) queue = Object.freeze(next);
                source = state.playQueue;
            }
            if (changed || song !== displayed) {
                displayed = song;
                const exact = song ? state.playQueue.indexOf(song) : -1;
                index = exact >= 0 ? exact : Math.max(0, state.playQueue.findIndex(item => item.id === song?.id));
            }
            return queue;
        }
        const engine: FoliaPlayback = {
            controls: {
                getQueue: readQueue,
                getSettings() {
                    const { volume, isMuted, loopMode } = useAudioSettingsStore.getState();
                    const state = usePlaybackStore.getState();
                    const liked = like.value();
                    return { volume: isMuted ? 0 : volume, loopMode: shownLoopMode(loopMode, state.isFmMode),
                        liked, canLike: liked !== null, canPlayAt: state.playQueue.length > 0 && !state.isFmMode };
                },
                setVolume(value) {
                    const audio = useAudioSettingsStore.getState();
                    audio.handleSetVolume(value);
                    if (value > 0 && audio.isMuted) audio.handleSetMuted(false);
                    return true;
                },
                setLoopMode(mode) {
                    if (mode === 'all' && usePlaybackStore.getState().isFmMode) return false;
                    useAudioSettingsStore.getState().handleSetLoopMode(mode);
                    return true;
                },
                setLiked: value => like.set(value),
                playAt(index) {
                    const { playQueue, isFmMode } = usePlaybackStore.getState();
                    if (isFmMode || !Number.isInteger(index) || !playQueue[index]) return false;
                    starting?.abort();
                    current.current.play(playQueue[index], playQueue, 0, true);
                    return true;
                },
            },
            view: () => {
                readQueue();
                const view = playbackView(current.current.time(), index);
                const pagingNote = pages.note();
                return pagingNote ? { ...view, note: [view.note, pagingNote].filter(Boolean).join(' · ') } : view;
            },
            resume: () => current.current.resume(),
            toggle: () => current.current.toggle(),
            step: direction => {
                if (direction === 1) pages.stepNext(() => current.current.step(1),
                    (song, queue) => current.current.play(song, queue, 0, true));
                else current.current.step(direction);
            },
            seek: time => current.current.seek(time),
            play: position => loadSelection(position, true),
            restorePersonal: (autoplay, signal) => restorePersonalPlayback(autoplay,
                (song, queue, time, resume) => current.current.play(song, queue, time, resume), signal),
            async playPlaylist(id, signal, fromEntry = false) {
                starting?.abort();
                const request = starting = new AbortController();
                const active = AbortSignal.any([signal, request.signal]);
                const starts = playsStartedSoFar();
                try {
                    const selected = await selectEntryPlaylist(id, active, fromEntry);
                    active.throwIfAborted();
                    if (playsStartedSoFar() !== starts) return;
                    if (typeof selected === 'string') return selected;
                    const { queue } = selected;
                    const legacy = selected.publicSelection ? readLegacySelection(id) : null;
                    const index = legacy ? queue.findIndex(song => song.id === legacy.id) : -1;
                    current.current.play(queue[Math.max(0, index)], queue, index >= 0 && legacy ? legacy.time : 0, true);
                } finally {
                    if (starting === request) starting = undefined;
                }
            },
            openLyrics: selection => {
                current.current.openLyrics();
                const state = usePlaybackStore.getState();
                if (selection && !selectDisplaySong(state) && !state.isLoadingToPlay) loadSelection(selection, false);
            },
            subscribe: change => {
                const stopPlayback = usePlaybackStore.subscribe(change);
                const stopFeedback = useHaloTrackFeedback.subscribe(change);
                const stopAudio = useAudioSettingsStore.subscribe((next, prev) => {
                    if (next.volume !== prev.volume || next.isMuted !== prev.isMuted || next.loopMode !== prev.loopMode) change();
                });
                listeners.add(change);
                const events = ['timeupdate', 'loadedmetadata', 'seeked'] as const;
                events.forEach(type => document.addEventListener(type, change, true));
                return () => {
                    stopPlayback();
                    stopFeedback();
                    stopAudio();
                    listeners.delete(change);
                    events.forEach(type => document.removeEventListener(type, change, true));
                };
            },
        };
        frame.ncmPlayback = engine;
        frame.dispatchEvent(new Event('ncm:playback-ready'));
        return () => {
            starting?.abort();
            pages.dispose();
            like.dispose();
            if (frame.ncmPlayback === engine) delete frame.ncmPlayback;
        };
    }, []);
}
