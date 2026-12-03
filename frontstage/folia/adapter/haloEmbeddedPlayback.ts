import { useEffect, useRef } from 'react';
import {
    selectDisplayDuration, selectDisplayPlayerState, selectDisplaySong, usePlaybackStore,
} from '../stores/usePlaybackStore';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { shownLoopMode } from '../utils/loopMode';
import { observeCurrentLike } from './haloCurrentLike';
import { omni } from '../services/onlineMusic/omni';
import { PlayerState, type SongResult } from '../types';
import { readPlaylist, toSong } from './haloApi';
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
        const frame = owningFoliaFrame();
        if (!frame) return;
        const loadSelection = (position: PlaybackPosition, autoplay: boolean) => {
            const queue = position.queue.map(track => toSong({
                id: track.id, name: track.title, artistNames: track.artist, coverUrl: track.cover,
                durationMs: track.durationMs,
            }));
            const song = queue[position.index];
            if (song) current.current.play(song, queue, position.time, autoplay);
        };
        const listeners = new Set<() => void>();
        const like = observeCurrentLike(() => { for (const listener of listeners) listener(); });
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
                    current.current.play(playQueue[index], playQueue, 0, true);
                    return true;
                },
            },
            view: () => {
                readQueue();
                return playbackView(current.current.time(), index);
            },
            resume: () => current.current.resume(),
            toggle: () => current.current.toggle(),
            step: direction => current.current.step(direction),
            seek: time => current.current.seek(time),
            play: position => loadSelection(position, true),
            async playPlaylist(id, signal) {
                const playlist = await readPlaylist(id, 100, 0, signal);
                signal.throwIfAborted();
                const queue = (playlist.tracks ?? []).filter(track => isPlaybackId(track.id)).map(toSong);
                if (!queue.length) throw new Error('歌单暂无曲目');
                const legacy = readLegacySelection(id);
                const index = legacy ? queue.findIndex(song => song.id === legacy.id) : -1;
                const time = index >= 0 && legacy ? legacy.time : 0;
                current.current.play(queue[Math.max(0, index)], queue, time, true);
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
            like.dispose();
            if (frame.ncmPlayback === engine) delete frame.ncmPlayback;
        };
    }, []);
}
