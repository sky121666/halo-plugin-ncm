// AGPL-3.0 · Embedded <iframe data-ncm-folia-frame> bridge exposing FoliaPlayback to parent <ncm-mini-player>

import { useEffect, useRef } from 'react';
import type React from 'react';
import { dropPlaysInFlight, makeSongCurrent, playsDroppedSoFar, playsStartedSoFar, providerPlaysDroppedSoFar, startRestore } from '../components/app/playback/currentSong';
import { queueStartsSoFar } from '../components/app/playback/start/queueStarts';
import type { OnlineGridViewCollectionDescriptor } from '../library/core/collection/collection.contract';
import { omni } from '../services/onlineMusic/omni';
import { getOnlineMusicProvider } from '../services/onlineMusic/providerRegistry';
import { currentTime } from '../stores/motionSignals';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import type { SearchReturnView, SearchSource } from '../stores/useSearchNavigationStore';
import {
    selectDisplayCoverUrl,
    selectDisplayDuration,
    selectDisplayPlayerState,
    selectDisplaySong,
    usePlaybackStore,
} from '../stores/usePlaybackStore';
import { setStatusMessage, useStatusMessageStore } from '../stores/useStatusMessageStore';
import { haloOccurrenceIndex } from '../utils/appPlaybackGuards';
import { markHaloPlaylistRow, streamHaloPlaylist } from './haloPlaylistPlayback';
import { PlayerState, type SongResult } from '../types';
import { shownLoopMode } from '../utils/loopMode';
import { whenHaloFrontstageReady } from './entry';
import { getHaloRuntimeConfig, HaloApiError, haloFetchJson } from './haloApi';
import { describeHaloFailure } from './haloPlaybackFailure';
import { clampHaloTrialPosition } from './haloTrialPlayback';
import {
    handleHaloDirectRoute,
    invalidateHaloEntryPlaylist,
    owningFoliaFrame,
    playHaloEntryPlaylist,
    rememberHaloPlayedPlaylist,
    restoreHaloSharedPlaybackSession,
    sharedTrackToSongResult,
    type SharedMiniTrack,
} from './haloDirectAndSession';
import { buildProviderScopeTag, getActivePrivacyScope, subscribePrivacyScope } from './haloPrivacyScope';
import { decodeResourceRef, encodeResourceRef } from './resourceRef';

type MiniPlayerPhase = 'idle' | 'loading' | 'playing' | 'paused' | 'error';
type LoopMode = 'off' | 'all' | 'one';

interface QueueTrack {
    readonly id: string;
    readonly title: string;
    readonly artist: string;
    readonly cover: string;
}

interface PlaybackView {
    track: {
        id: string;
        title: string;
        artist: string;
        cover?: string;
        provider?: string;
        pagePath?: string;
    };
    size: number;
    index: number;
    position: number;
    duration: number;
    phase: MiniPlayerPhase;
    trial: boolean;
    note: string;
}

interface FoliaControls {
    getQueue(): readonly QueueTrack[];
    getSettings(): {
        volume: number;
        loopMode: LoopMode;
        liked: boolean | null;
        canLike: boolean;
        canPlayAt: boolean;
    };
    setVolume(value: number): boolean;
    setLoopMode(mode: LoopMode): boolean;
    setLiked(value: boolean): Promise<void>;
    playAt(index: number): boolean;
}

interface FoliaPlayback {
    controls?: FoliaControls;
    view(): PlaybackView;
    resume(): Promise<void>;
    toggle(): void;
    pause(): void;
    step(direction: -1 | 1): void;
    seek(seconds: number): void;
    clear(): void;
    playTrack(ref: string, meta?: Partial<Omit<SharedMiniTrack, 'ref'>>, signal?: AbortSignal): Promise<void>;
    playQueue(items: SharedMiniTrack[], startIndex?: number, signal?: AbortSignal): Promise<void>;
    playPlaylist(playlistRef: string, startIndex?: number, signal?: AbortSignal): Promise<void>;
    playEntryPlaylist(fromEntry?: boolean, signal?: AbortSignal): Promise<void | 'binding-required' | 'empty'>;
    restoreSharedSession(autoplay: boolean, signal?: AbortSignal): Promise<boolean>;
    openLyrics(): void;
    navigateToRoute(pathname: string): void;
    subscribe(change: () => void): () => void;
}

export interface HaloEmbeddedActions {
    audioRef: React.RefObject<HTMLAudioElement | null>;
    pendingResumeTimeRef: React.MutableRefObject<number | null>;
    playSong: (
        song: SongResult,
        queue?: SongResult[],
        isFm?: boolean,
        options?: { shouldNavigateToPlayer?: boolean; haloCancelled?: () => boolean },
    ) => Promise<void> | void;
    resumePlayback: () => Promise<void>;
    pausePlayback: () => void;
    togglePlay: (event?: React.MouseEvent | KeyboardEvent) => void;
    handleNextTrack: (options?: {
        allowStopOnMissing?: boolean;
        playedToEnd?: boolean;
        shouldNavigateToPlayer?: boolean;
    }) => Promise<void> | void;
    handlePrevTrack: () => void;
    seekMainAudio: (time: number) => void;
    navigateToPlaybackView: () => void;
    navigateToCollection: (collection: OnlineGridViewCollectionDescriptor, origin: 'home' | 'search' | 'player') => void;
    navigateToSearch: (args: {
        query: string;
        sourceTab: SearchSource;
        replace?: boolean;
        returnView?: SearchReturnView;
    }) => void;
}

interface LikeState {
    scope: string;
    pending?: AbortController;
    retryAt: number;
    result?: { ids: Set<string>; whole: boolean };
    writes: Map<string, boolean>;
}

function likeRequest(pid: string, operation: 'likes' | 'like', init: RequestInit): Promise<{ ids?: unknown; whole?: boolean }> {
    const { ownerKey, providers } = getActivePrivacyScope();
    const binding = providers[pid];
    const query = new URLSearchParams();
    if (binding?.bindingId) query.set('expectedBindingId', binding.bindingId);
    if (binding?.serverId) query.set('serverId', binding.serverId);
    const base = `${getHaloRuntimeConfig().ucBase}/providers/${encodeURIComponent(pid)}/me/${operation}`;
    return haloFetchJson(query.size ? `${base}?${query}` : base, {
        ...init, cache: 'no-store', redirect: 'manual',
        headers: ownerKey !== 'guest' ? { 'X-Music-Expected-Owner': ownerKey } : undefined,
    });
}

function songEncodedRef(song: SongResult): string {
    if (song.sourceRef?.kind === 'online') {
        const pd = (song.sourceRef.providerData ?? {}) as Record<string, unknown>;
        if (typeof pd.encodedRef === 'string' && pd.encodedRef) return pd.encodedRef;
        const serverId = typeof pd.serverId === 'string' && pd.serverId ? pd.serverId : null;
        try {
            return encodeResourceRef({
                provider: String(song.sourceRef.providerId),
                serverId,
                kind: 'TRACK',
                itemId: String(song.sourceRef.mediaId ?? song.id),
            });
        } catch {
            // fallback below
        }
    }
    return String(song.id);
}

function songProviderId(song: SongResult | null): string | undefined {
    if (song?.sourceRef?.kind === 'online') return String(song.sourceRef.providerId);
    return undefined;
}

function songPagePath(song: SongResult | null, encodedId: string): string | undefined {
    if (song?.sourceRef?.kind !== 'online') return undefined;
    const pd = (song.sourceRef.providerData ?? {}) as Record<string, unknown>;
    const serverId = typeof pd.serverId === 'string' && pd.serverId ? pd.serverId : null;
    const pid = String(song.sourceRef.providerId);
    const mediaId = String(song.sourceRef.mediaId ?? song.id);
    return !serverId ? `/music/${pid}/track/${encodeURIComponent(mediaId)}` : `/music/r/${encodeURIComponent(encodedId)}`;
}

function toQueueTrack(song: SongResult): QueueTrack {
    const cover = song.album?.coverUrl ?? '';
    return Object.freeze({
        id: songEncodedRef(song),
        title: song.name || '未命名曲目',
        artist: Array.isArray(song.artists) ? song.artists.map(a => a.name).filter(Boolean).join(' / ') : '',
        cover,
    });
}

function filterMiniPlayerNote(
    status: { type?: string; text?: string } | null | undefined,
    loading: boolean,
    isError: boolean,
): string {
    if (loading) return '正在加载音源…';
    const raw = typeof status?.text === 'string' ? status.text.trim() : '';
    if (!raw) return '';
    if (/(?:AI|分词|循环|顺序|随机|单曲|列表|主题配色|同步)/i.test(raw)) return '';
    if (isError) return raw;
    if (/(?:播放|音源|登录|试听|点击|绑定|暂停|加载)/.test(raw)) return raw;
    return '';
}

function isBlockedAutoplayError(err: unknown): boolean {
    if (err instanceof DOMException && (err.name === 'NotAllowedError' || err.name === 'AbortError')) return true;
    if (err instanceof Error && /NotAllowedError|user didn't interact/i.test(err.message)) return true;
    return false;
}

type CardFailureReason = 'auth-required' | 'unavailable' | 'rate-limited' | 'network';

// This is an opaque, stable hand-off to the blog mini player. It deliberately
// never derives a reason from provider text, which may be localized or volatile.
function markCardPlaybackFailure(error: unknown): unknown {
    if (!error || typeof error !== 'object') return error;
    const target = error as { cardFailure?: CardFailureReason; status?: unknown };
    let reason: CardFailureReason | undefined;
    const detail = describeHaloFailure('audio', error);
    if (detail?.case === 'sign-in-needed') reason = 'auth-required';
    else if (detail?.case === 'retry-later') reason = 'rate-limited';
    else if (detail?.case === 'unreachable') reason = 'network';
    else if (detail?.case === 'no-audio' || detail?.case === 'taken-down'
        || detail?.case === 'access-denied' || detail?.case === 'entitlement-required'
        || detail?.case === 'subscription-required' || detail?.case === 'purchase-required'
        || detail?.case === 'region-restricted') reason = 'unavailable';
    else if (error instanceof HaloApiError) {
        if (error.status === 401 || error.code === 'auth_required') reason = 'auth-required';
        else if (error.status === 429) reason = 'rate-limited';
        else if (error.status === 404 || error.status === 410 || error.status === 403) reason = 'unavailable';
        else if (error.status >= 500) reason = 'network';
    }
    if (reason) target.cardFailure = reason;
    return error;
}

function unavailablePlaybackFailure(): Error & { cardFailure: CardFailureReason } {
    const error = new Error('曲目起播失败') as Error & { cardFailure: CardFailureReason };
    error.cardFailure = 'unavailable';
    return error;
}

export function useHaloEmbeddedPlayback(actions: HaloEmbeddedActions): void {
    const actionsRef = useRef(actions);
    actionsRef.current = actions;

    useEffect(() => {
        const frame = owningFoliaFrame();
        if (!frame) return;

        let disposed = false;
        let selection = new AbortController();
        const cancelSelection = () => {
            selection.abort();
            selection = new AbortController();
            invalidateHaloEntryPlaylist();
        };
        const linkSelection = (signal?: AbortSignal) => {
            const request = selection;
            const abort = () => request.abort();
            signal?.addEventListener('abort', abort, { once: true });
            return { signal: request.signal, abort, unlink: () => signal?.removeEventListener('abort', abort) };
        };
        // A selection may be invalidated while it waits for boot or a catalog response.
        const watchPlaybackCancellation = (providerId?: string, signal?: AbortSignal) => {
            const current = selection;
            const drops = playsDroppedSoFar();
            const providerDrops = providerPlaysDroppedSoFar(providerId);
            return () => disposed || current !== selection || signal?.aborted === true || playsDroppedSoFar() !== drops
                || providerPlaysDroppedSoFar(providerId) !== providerDrops;
        };
        const beginManualSelection = (signal?: AbortSignal, providerId?: string) => {
            cancelSelection();
            const cancelled = watchPlaybackCancellation(providerId, signal);
            const stillSelected = startRestore();
            const plays = playsStartedSoFar();
            const queues = queueStartsSoFar();
            return () => cancelled() || selection.signal.aborted || !stillSelected()
                || playsStartedSoFar() !== plays || queueStartsSoFar() !== queues;
        };
        // Folia reports some resolution failures in its own UI and fulfills playSong without
        // changing the track. Match the exact requested occurrence, even on a same-song retry.
        const playSelection = async (songs: SongResult[], index: number, signal?: AbortSignal) => {
            const queue = songs.map(markHaloPlaylistRow);
            const song = queue[index];
            const cancelled = watchPlaybackCancellation(song.sourceRef?.kind === 'online' ? song.sourceRef.providerId : undefined, signal);
            const plays = playsStartedSoFar();
            try {
                await actionsRef.current.playSong(song, queue, false, {
                    shouldNavigateToPlayer: false, haloCancelled: cancelled,
                });
            } catch (error) {
                throw markCardPlaybackFailure(error);
            }
            if (cancelled() || playsStartedSoFar() > plays + 1) return;
            const current = usePlaybackStore.getState().currentSong;
            if (!current || haloOccurrenceIndex(queue, current) !== index) throw unavailablePlaybackFailure();
        };
        const listeners = new Set<() => void>();
        const changed = () => {
            for (const fn of Array.from(listeners)) {
                try { fn(); } catch { /* isolate */ }
            }
        };

        const canLikeSong = (song: SongResult | null): song is SongResult => {
            if (!song || song.sourceRef?.kind !== 'online') return false;
            const pid = String(song.sourceRef.providerId);
            const bindingId = song.sourceRef.providerData?.haloBindingId;
            if (bindingId && bindingId !== getActivePrivacyScope().providers[pid]?.bindingId) return false;
            return Boolean(getOnlineMusicProvider(pid)?.capabilities?.likes);
        };

        const likes = new Map<string, LikeState>();
        const likeState = (pid: string): LikeState => {
            let state = likes.get(pid);
            if (!state) {
                state = { scope: buildProviderScopeTag(pid), retryAt: 0, writes: new Map() };
                likes.set(pid, state);
            }
            return state;
        };

        // Only subscriptions and playback changes initiate reads. Rendering a snapshot never retries.
        const loadCurrentLikes = async () => {
            if (disposed || listeners.size === 0) return;
            const song = selectDisplaySong(usePlaybackStore.getState());
            if (!canLikeSong(song) || song.sourceRef?.kind !== 'online') return;
            const pid = String(song.sourceRef.providerId);
            const state = likeState(pid);
            if (state.pending || state.result || Date.now() < state.retryAt) return;
            const request = state.pending = new AbortController();
            try {
                const response = await likeRequest(pid, 'likes', { signal: request.signal });
                if (disposed || likes.get(pid) !== state) return;
                if (!Array.isArray(response?.ids) || response.ids.some(id => typeof id !== 'string' && typeof id !== 'number')) {
                    throw new Error('无效的红心列表');
                }
                state.result = { ids: new Set(response.ids.map(String)), whole: response.whole === true };
                changed();
            } catch (error) {
                const delay = error instanceof HaloApiError ? error.retryAfterMs : undefined;
                state.retryAt = Date.now() + (delay ?? 30_000);
            } finally {
                state.pending = undefined;
            }
        };

        const stopScope = subscribePrivacyScope(next => {
            for (const [pid, state] of likes) {
                if (state.scope !== buildProviderScopeTag(pid, next)) {
                    likes.delete(pid);
                    state.pending?.abort();
                }
            }
            // Provider registration and revoked-song cleanup finish after the scope notification.
            queueMicrotask(() => {
                if (disposed) return;
                void loadCurrentLikes();
                changed();
            });
        });

        const checkBlockedNotice = () => {
            const pb = usePlaybackStore.getState();
            const st = useStatusMessageStore.getState().message;
            const audioEl = actionsRef.current.audioRef.current;
            if (pb.playerState === PlayerState.PAUSED && (!audioEl || audioEl.paused) && st?.type === 'info'
                && (st.text.includes('点击播放') || /click to play/i.test(st.text))) {
                frame.dispatchEvent(new Event('ncm:playback-blocked'));
            }
        };

        let lastSource: SongResult[] | undefined;
        let cachedQueue: readonly QueueTrack[] = Object.freeze([]);
        let lastSong: SongResult | null = null;
        let lastIndex = 0;

        const readQueue = () => {
            const state = usePlaybackStore.getState();
            const song = selectDisplaySong(state);
            const queueChanged = state.playQueue !== lastSource;
            if (queueChanged) {
                lastSource = state.playQueue;
                cachedQueue = Object.freeze(state.playQueue.map(toQueueTrack));
            }
            if (state.playQueue.length === 0) {
                lastIndex = 0;
            } else if (queueChanged || song !== lastSong || lastIndex >= state.playQueue.length) {
                lastSong = song;
                let found = song ? state.playQueue.indexOf(song) : -1;
                if (song && found < 0) found = haloOccurrenceIndex(state.playQueue, song);
                if (song && found < 0) {
                    const id = songEncodedRef(song);
                    found = cachedQueue.findIndex(track => track.id === id);
                }
                lastIndex = found >= 0 ? found : 0;
            }
            return { state, song };
        };

        const engine: FoliaPlayback = {
            controls: {
                getQueue: () => {
                    readQueue();
                    return cachedQueue;
                },
                getSettings: () => {
                    const state = usePlaybackStore.getState();
                    const song = selectDisplaySong(state);
                    const { volume, isMuted, loopMode } = useAudioSettingsStore.getState();
                    const canLike = canLikeSong(song);
                    let liked: boolean | null = null;
                    if (canLike && song?.sourceRef?.kind === 'online') {
                        const pid = String(song.sourceRef.providerId);
                        const cache = likes.get(pid);
                        if (cache && cache.scope === buildProviderScopeTag(pid)) {
                            const id = String(song.sourceRef.mediaId ?? song.id);
                            liked = cache.writes.get(id) ?? (cache.result?.ids.has(id) ? true : cache.result?.whole ? false : null);
                        }
                    }
                    return {
                        volume: isMuted ? 0 : volume,
                        loopMode: shownLoopMode(loopMode, state.isFmMode),
                        liked,
                        canLike,
                        canPlayAt: state.playQueue.length > 0 && !state.isFmMode,
                    };
                },
                setVolume: (value: number) => {
                    if (!Number.isFinite(value)) return false;
                    const clamped = Math.max(0, Math.min(1, value));
                    const audio = useAudioSettingsStore.getState();
                    audio.handleSetVolume(clamped);
                    if (clamped > 0 && audio.isMuted) audio.handleSetMuted(false);
                    return true;
                },
                setLoopMode: (mode: LoopMode) => {
                    if (mode !== 'off' && mode !== 'all' && mode !== 'one') return false;
                    if (mode === 'all' && usePlaybackStore.getState().isFmMode) return false;
                    useAudioSettingsStore.getState().handleSetLoopMode(mode);
                    return true;
                },
                setLiked: async (value: boolean) => {
                    const state = usePlaybackStore.getState();
                    const song = selectDisplaySong(state);
                    if (!canLikeSong(song) || song.sourceRef?.kind !== 'online') {
                        throw new Error('当前曲目不支持写入红心');
                    }
                    const pid = String(song.sourceRef.providerId);
                    const mediaId = String(song.sourceRef.mediaId ?? song.id);
                    const cache = likeState(pid);
                    const prov = getOnlineMusicProvider(pid);
                    if (prov?.mutations?.likeSong) {
                        await prov.mutations.likeSong(song, value);
                    } else {
                        await likeRequest(pid, 'like', {
                            method: value ? 'POST' : 'DELETE',
                            body: JSON.stringify({ trackId: mediaId }),
                        });
                    }
                    if (disposed || likes.get(pid) !== cache) return;
                    // An older in-flight list cannot undo a successful write or imply unrelated negatives.
                    cache.writes.set(mediaId, value);
                    changed();
                },
                playAt: (targetIndex: number) => {
                    const { playQueue, isFmMode } = usePlaybackStore.getState();
                    if (disposed || isFmMode || !Number.isInteger(targetIndex) || !playQueue[targetIndex]) return false;
                    cancelSelection();
                    void actionsRef.current.playSong(playQueue[targetIndex], playQueue, false, {
                        shouldNavigateToPlayer: false,
                    });
                    return true;
                },
            },
            view: (): PlaybackView => {
                const { state, song } = readQueue();
                const displayState = selectDisplayPlayerState(state);
                const status = useStatusMessageStore.getState().message;
                const audioEl = actionsRef.current.audioRef.current;
                const rawPos = currentTime.get();
                const pos = Number.isFinite(rawPos) && rawPos > 0
                    ? rawPos
                    : (audioEl && Number.isFinite(audioEl.currentTime) ? audioEl.currentTime : 0);
                const rawDur = selectDisplayDuration(state);
                const dur = Number.isFinite(rawDur) && rawDur > 0
                    ? rawDur
                    : (song?.durationMs ? song.durationMs / 1000 : 0);
                const trial = Boolean(state.audioSrc && !state.transitionDisplay && omni.isPreviewAudioSource(state.audioSrc));
                const loading = !state.transitionDisplay && state.isLoadingToPlay;
                const isError = displayState !== PlayerState.PLAYING && status?.type === 'error';
                const phase: MiniPlayerPhase = loading
                    ? 'loading'
                    : displayState === PlayerState.PLAYING
                        ? 'playing'
                        : isError
                            ? 'error'
                            : song
                                ? 'paused'
                                : 'idle';
                const encodedId = song ? songEncodedRef(song) : '';
                const displayCover = selectDisplayCoverUrl(state);
                const cover = (typeof displayCover === 'string' && displayCover.trim().length > 0)
                    ? displayCover.trim()
                    : (song?.album?.coverUrl || '');
                return {
                    track: song ? {
                        id: encodedId,
                        title: song.name || '未命名曲目',
                        artist: Array.isArray(song.artists) ? song.artists.map(a => a.name).filter(Boolean).join(' / ') : '',
                        cover: cover || undefined,
                        provider: songProviderId(song),
                        pagePath: songPagePath(song, encodedId),
                    } : {
                        id: '',
                        title: getHaloRuntimeConfig().title,
                        artist: '',
                    },
                    size: state.playQueue.length,
                    index: lastIndex,
                    position: Math.max(0, pos),
                    duration: Math.max(0, dur),
                    phase,
                    trial,
                    note: filterMiniPlayerNote(status, loading, isError),
                };
            },
            resume: async () => {
                if (disposed) return;
                cancelSelection();
                const state = usePlaybackStore.getState();
                try {
                    if (!state.audioSrc && state.currentSong) {
                        const resumePos = currentTime.get();
                        if (resumePos > 0.5) {
                            actionsRef.current.pendingResumeTimeRef.current = resumePos;
                        }
                        await actionsRef.current.playSong(state.currentSong, state.playQueue, state.isFmMode, {
                            shouldNavigateToPlayer: false,
                        });
                    } else {
                        await actionsRef.current.resumePlayback();
                    }
                    checkBlockedNotice();
                } catch (err) {
                    if (isBlockedAutoplayError(err)) {
                        frame.dispatchEvent(new Event('ncm:playback-blocked'));
                    }
                    throw err;
                }
            },
            toggle: () => {
                if (disposed) return;
                cancelSelection();
                actionsRef.current.togglePlay();
            },
            pause: () => {
                if (disposed) return;
                cancelSelection();
                actionsRef.current.pausePlayback();
            },
            step: (direction: -1 | 1) => {
                if (disposed) return;
                cancelSelection();
                if (direction < 0) actionsRef.current.handlePrevTrack();
                else void actionsRef.current.handleNextTrack();
            },
            seek: (seconds: number) => {
                if (disposed || !Number.isFinite(seconds)) return;
                const state = usePlaybackStore.getState();
                if (!state.currentSong || state.isLoadingToPlay) return;
                const actions = actionsRef.current;
                const target = Math.max(0, seconds);
                if (selectDisplayPlayerState(state) === PlayerState.PLAYING) {
                    actions.seekMainAudio(target);
                    return;
                }
                // Folia's own seek resumes playback. A theme slider must preserve a pause,
                // including a queue prepared before the audio deck has a source.
                if (state.transitionDisplay) return;
                const audio = actions.audioRef.current;
                const duration = selectDisplayDuration(state);
                const position = clampHaloTrialPosition(duration > 0 ? Math.min(target, duration) : target,
                    state.audioSrc && audio ? omni.previewDurationSecOfAudioSource(audio.currentSrc) : undefined);
                if (state.audioSrc && audio && audio.readyState >= 1) {
                    actions.pendingResumeTimeRef.current = null;
                    audio.currentTime = position;
                } else {
                    actions.pendingResumeTimeRef.current = position || null;
                }
                currentTime.set(position);
                changed();
            },
            clear: () => {
                if (disposed) return;
                cancelSelection();
                dropPlaysInFlight();
                const actions = actionsRef.current;
                actions.pausePlayback();
                actions.pendingResumeTimeRef.current = null;
                const audioEl = actions.audioRef.current;
                if (audioEl) {
                    audioEl.pause();
                    audioEl.removeAttribute('src');
                    try { audioEl.load(); } catch { /* ignore */ }
                }
                const playback = usePlaybackStore.getState();
                makeSongCurrent(null);
                playback.setPlayQueue([]);
                playback.setAudioSrc(null);
                playback.setPlayerState(PlayerState.IDLE);
                playback.setDuration(0);
                currentTime.set(0);
                setStatusMessage(null);
            },
            playTrack: async (ref, meta, signal) => {
                if (disposed || signal?.aborted) return;
                const isCancelled = beginManualSelection(signal, meta?.provider);
                await whenHaloFrontstageReady();
                if (isCancelled()) return;
                const song = sharedTrackToSongResult({
                    ref,
                    provider: meta?.provider,
                    itemId: meta?.itemId,
                    serverId: meta?.serverId ?? null,
                    title: meta?.title || '未命名曲目',
                    artist: meta?.artist,
                    coverUrl: meta?.coverUrl,
                    durationMs: meta?.durationMs,
                    pagePath: meta?.pagePath,
                    personal: meta?.personal,
                });
                if (!song) throw new Error('无效的曲目引用');
                await playSelection([song], 0, signal);
            },
            playQueue: async (items, startIndex = 0, signal) => {
                if (disposed || signal?.aborted || !Array.isArray(items) || items.length === 0) return;
                const isCancelled = beginManualSelection(signal);
                await whenHaloFrontstageReady();
                if (isCancelled()) return;
                const songs = items
                    .map(sharedTrackToSongResult)
                    .filter((s): s is SongResult => s !== null);
                if (songs.length === 0) throw new Error('无效的播放队列');
                const idx = Math.max(0, Math.min(songs.length - 1, Math.trunc(startIndex) || 0));
                await playSelection(songs, idx, signal);
            },
            playPlaylist: async (playlistRef, startIndex = 0, signal) => {
                if (disposed || signal?.aborted) return;
                let providerId: string | undefined;
                try { providerId = decodeResourceRef(playlistRef).provider; } catch { /* catalog handles invalid refs */ }
                const isCancelled = beginManualSelection(signal, providerId);
                const isObsolete = watchPlaybackCancellation(providerId, signal);
                const previous = usePlaybackStore.getState().playQueue;
                await whenHaloFrontstageReady();
                if (isCancelled() || previous !== usePlaybackStore.getState().playQueue) return;
                try {
                    const result = await streamHaloPlaylist(playlistRef, {
                        startIndex, signal, selection: selection.signal, isCancelled, isObsolete,
                        start: (song, songs, haloCancelled) => {
                            rememberHaloPlayedPlaylist(playlistRef, false);
                            return actionsRef.current.playSong(song, songs, false, { shouldNavigateToPlayer: false, haloCancelled });
                        },
                    });
                    if (result === 'empty') throw unavailablePlaybackFailure();
                } catch (error) {
                    throw markCardPlaybackFailure(error);
                }
            },
            playEntryPlaylist: async (fromEntry = true, signal) => {
                if (disposed || signal?.aborted) return;
                cancelSelection();
                const request = linkSelection(signal);
                const isCancelled = () => disposed || request.signal.aborted || signal?.aborted === true;
                return playHaloEntryPlaylist({
                    playSong: async (...args) => {
                        await actionsRef.current.playSong(...args);
                        if (!isCancelled()) checkBlockedNotice();
                    },
                }, {
                    autoplay: fromEntry === true,
                    shouldNavigateToPlayer: false,
                    isCancelled,
                    signal: request.signal,
                }).finally(request.unlink);
            },
            restoreSharedSession: async (autoplay, signal) => {
                const isCancelled = watchPlaybackCancellation(undefined, signal);
                await whenHaloFrontstageReady();
                if (isCancelled()) return false;
                const restored = await restoreHaloSharedPlaybackSession(actionsRef.current, autoplay, {
                    shouldNavigateToPlayer: false,
                    isCancelled,
                });
                if (autoplay && restored && !isCancelled()) checkBlockedNotice();
                return restored;
            },
            openLyrics: () => {
                if (!usePlaybackStore.getState().currentSong) {
                    const isCancelled = watchPlaybackCancellation();
                    void whenHaloFrontstageReady().then(() => {
                        if (!isCancelled() && !usePlaybackStore.getState().currentSong) {
                            return restoreHaloSharedPlaybackSession(actionsRef.current, false, {
                                shouldNavigateToPlayer: true,
                                isCancelled,
                            });
                        }
                        return false;
                    });
                }
                actionsRef.current.navigateToPlaybackView();
            },
            navigateToRoute: (pathname: string) => {
                const isCancelled = watchPlaybackCancellation();
                void whenHaloFrontstageReady().then(() => {
                    if (!isCancelled()) {
                        void handleHaloDirectRoute(pathname, actionsRef.current, isCancelled);
                    }
                });
            },
            subscribe: (change: () => void) => {
                const stopPlayback = usePlaybackStore.subscribe(() => {
                    void loadCurrentLikes();
                    change();
                });
                const stopStatus = useStatusMessageStore.subscribe(change);
                const stopAudio = useAudioSettingsStore.subscribe((next, prev) => {
                    if (next.volume !== prev.volume || next.isMuted !== prev.isMuted || next.loopMode !== prev.loopMode) {
                        change();
                    }
                });
                listeners.add(change);
                void loadCurrentLikes();
                const events = ['timeupdate', 'loadedmetadata', 'seeked', 'play', 'pause', 'error'] as const;
                events.forEach(type => document.addEventListener(type, change, true));
                return () => {
                    stopPlayback();
                    stopStatus();
                    stopAudio();
                    listeners.delete(change);
                    events.forEach(type => document.removeEventListener(type, change, true));
                };
            },
        };

        (frame as unknown as { ncmPlayback?: FoliaPlayback }).ncmPlayback = engine;
        frame.dispatchEvent(new Event('ncm:playback-ready'));

        return () => {
            disposed = true;
            selection.abort();
            stopScope();
            for (const state of likes.values()) state.pending?.abort();
            likes.clear();
            const cur = frame as unknown as { ncmPlayback?: FoliaPlayback };
            if (cur.ncmPlayback === engine) {
                delete cur.ncmPlayback;
            }
        };
    }, []);
}
