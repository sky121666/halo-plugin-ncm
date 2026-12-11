// AGPL-3.0 · Embedded <iframe data-ncm-folia-frame> bridge exposing FoliaPlayback to parent <ncm-mini-player>

import { useEffect, useRef } from 'react';
import type React from 'react';
import { dropPlaysInFlight, makeSongCurrent, playsDroppedSoFar, providerPlaysDroppedSoFar } from '../components/app/playback/currentSong';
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
import { PlayerState, type SongResult } from '../types';
import { shownLoopMode } from '../utils/loopMode';
import { whenHaloFrontstageReady } from './entry';
import { getHaloRuntimeConfig, haloFetchJson } from './haloApi';
import {
    handleHaloDirectRoute,
    invalidateHaloEntryPlaylist,
    mapRawCatalogTracks,
    owningFoliaFrame,
    playHaloEntryPlaylist,
    rememberHaloPlayedPlaylist,
    restoreHaloSharedPlaybackSession,
    sharedTrackToSongResult,
    type SharedMiniTrack,
} from './haloDirectAndSession';
import { buildScopeTag } from './haloPrivacyScope';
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
    playTrack(ref: string, meta?: Partial<Omit<SharedMiniTrack, 'ref'>>): Promise<void>;
    playQueue(items: SharedMiniTrack[], startIndex?: number): Promise<void>;
    playPlaylist(playlistRef: string, startIndex?: number): Promise<void>;
    playEntryPlaylist(fromEntry?: boolean, signal?: AbortSignal): Promise<void | 'binding-required' | 'empty'>;
    restoreSharedSession(autoplay: boolean): Promise<boolean>;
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
        options?: { shouldNavigateToPlayer?: boolean },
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

interface CatalogPlaylistResp {
    summary?: { coverUrl?: string | null };
    total?: number;
    hasMore?: boolean;
    tracks?: Array<{
        ref?: { provider: string; serverId: string | null; kind: 'TRACK' | 'ALBUM' | 'ARTIST' | 'PLAYLIST' | 'COVER'; itemId: string };
        title?: string;
        artists?: Array<{ ref?: { provider: string; serverId: string | null; kind: 'TRACK' | 'ALBUM' | 'ARTIST' | 'PLAYLIST' | 'COVER'; itemId: string }; name?: string }>;
        album?: { ref?: { provider: string; serverId: string | null; kind: 'TRACK' | 'ALBUM' | 'ARTIST' | 'PLAYLIST' | 'COVER'; itemId: string }; title?: string; coverUrl?: string | null } | null;
        durationMs?: number;
    }>;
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

export function useHaloEmbeddedPlayback(actions: HaloEmbeddedActions): void {
    const actionsRef = useRef(actions);
    actionsRef.current = actions;

    useEffect(() => {
        const frame = owningFoliaFrame();
        if (!frame) return;

        let disposed = false;
        // A selection may be invalidated while it waits for boot or a catalog response.
        const watchPlaybackCancellation = (providerId?: string) => {
            const drops = playsDroppedSoFar();
            const providerDrops = providerPlaysDroppedSoFar(providerId);
            return () => disposed || playsDroppedSoFar() !== drops
                || providerPlaysDroppedSoFar(providerId) !== providerDrops;
        };
        const listeners = new Set<() => void>();
        const changed = () => {
            for (const fn of Array.from(listeners)) {
                try { fn(); } catch { /* isolate */ }
            }
        };

        let cachedScopeTag = '';
        const likedCache = new Map<string, Set<string>>();
        const likedInFlight = new Map<string, Promise<Set<string> | null>>();

        const ensureLikeScope = () => {
            const scope = buildScopeTag();
            if (scope !== cachedScopeTag) {
                cachedScopeTag = scope;
                likedCache.clear();
                likedInFlight.clear();
            }
        };

        const fetchLikesIfNeeded = (pid: string): Set<string> | null => {
            ensureLikeScope();
            const existing = likedCache.get(pid);
            if (existing) return existing;
            if (!likedInFlight.has(pid)) {
                const cfg = getHaloRuntimeConfig();
                const req = haloFetchJson<{ ids?: Array<string | number> }>(
                    `${cfg.ucBase}/providers/${encodeURIComponent(pid)}/me/likes`,
                    { cache: 'no-store' },
                )
                    .then(res => {
                        const set = new Set((res.ids ?? []).map(x => String(x)));
                        if (cachedScopeTag === buildScopeTag()) {
                            likedCache.set(pid, set);
                        }
                        return set;
                    })
                    .catch(() => null)
                    .finally(() => {
                        likedInFlight.delete(pid);
                        if (!disposed) changed();
                    });
                likedInFlight.set(pid, req);
            }
            return null;
        };

        const canLikeSong = (song: SongResult | null): song is SongResult => {
            if (!song || song.sourceRef?.kind !== 'online') return false;
            const pid = String(song.sourceRef.providerId);
            return Boolean(getOnlineMusicProvider(pid)?.capabilities?.likes);
        };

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
            if (state.playQueue !== lastSource) {
                lastSource = state.playQueue;
                cachedQueue = Object.freeze(state.playQueue.map(toQueueTrack));
            }
            if (state.playQueue.length === 0) {
                lastIndex = 0;
            } else if (song !== lastSong || lastIndex >= state.playQueue.length) {
                lastSong = song;
                const found = song ? state.playQueue.findIndex(s => s.id === song.id && songProviderId(s) === songProviderId(song)) : -1;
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
                        const likes = fetchLikesIfNeeded(pid);
                        if (likes) {
                            liked = likes.has(String(song.sourceRef.mediaId ?? song.id));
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
                    const prov = getOnlineMusicProvider(pid);
                    if (prov?.mutations?.likeSong) {
                        await prov.mutations.likeSong(song, value);
                    } else {
                        const cfg = getHaloRuntimeConfig();
                        await haloFetchJson(`${cfg.ucBase}/providers/${encodeURIComponent(pid)}/me/like`, {
                            method: value ? 'POST' : 'DELETE',
                            body: JSON.stringify({ trackId: mediaId }),
                        });
                    }
                    ensureLikeScope();
                    let set = likedCache.get(pid);
                    if (!set) {
                        set = new Set<string>();
                        likedCache.set(pid, set);
                    }
                    if (value) set.add(mediaId);
                    else set.delete(mediaId);
                    changed();
                },
                playAt: (targetIndex: number) => {
                    const { playQueue, isFmMode } = usePlaybackStore.getState();
                    if (isFmMode || !Number.isInteger(targetIndex) || !playQueue[targetIndex]) return false;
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
                actionsRef.current.togglePlay();
            },
            pause: () => {
                if (!disposed) invalidateHaloEntryPlaylist();
                actionsRef.current.pausePlayback();
            },
            step: (direction: -1 | 1) => {
                if (direction < 0) actionsRef.current.handlePrevTrack();
                else void actionsRef.current.handleNextTrack();
            },
            seek: (seconds: number) => {
                if (Number.isFinite(seconds)) {
                    actionsRef.current.seekMainAudio(Math.max(0, seconds));
                }
            },
            clear: () => {
                if (disposed) return;
                invalidateHaloEntryPlaylist();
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
            playTrack: async (ref, meta) => {
                if (disposed) return;
                const isCancelled = watchPlaybackCancellation();
                invalidateHaloEntryPlaylist();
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
                await actionsRef.current.playSong(song, [song], false, { shouldNavigateToPlayer: false });
            },
            playQueue: async (items, startIndex = 0) => {
                if (disposed || !Array.isArray(items) || items.length === 0) return;
                const isCancelled = watchPlaybackCancellation();
                invalidateHaloEntryPlaylist();
                await whenHaloFrontstageReady();
                if (isCancelled()) return;
                const songs = items
                    .map(sharedTrackToSongResult)
                    .filter((s): s is SongResult => s !== null);
                if (songs.length === 0) return;
                const idx = Math.max(0, Math.min(songs.length - 1, startIndex));
                await actionsRef.current.playSong(songs[idx], songs, false, { shouldNavigateToPlayer: false });
            },
            playPlaylist: async (playlistRef, startIndex = 0) => {
                if (disposed) return;
                let providerId: string | undefined;
                try { providerId = decodeResourceRef(playlistRef).provider; } catch { /* catalog handles invalid refs */ }
                const isCancelled = watchPlaybackCancellation(providerId);
                invalidateHaloEntryPlaylist();
                await whenHaloFrontstageReady();
                if (isCancelled()) return;
                const cfg = getHaloRuntimeConfig();
                let page: CatalogPlaylistResp;
                try {
                    page = await haloFetchJson<CatalogPlaylistResp>(
                        `${cfg.apiBase}/catalog/${encodeURIComponent(playlistRef)}?offset=0&limit=100`,
                    );
                } catch (error) {
                    if (isCancelled()) return;
                    throw error;
                }
                if (isCancelled()) return;
                const songs = mapRawCatalogTracks(page.tracks ?? [], page.summary?.coverUrl);
                if (songs.length === 0) throw new Error('歌单为空');
                const isPersonal = Boolean(providerId && getOnlineMusicProvider(providerId)?.capabilities?.userLibrary);
                rememberHaloPlayedPlaylist(playlistRef, isPersonal);
                const idx = Math.max(0, Math.min(songs.length - 1, startIndex));
                await actionsRef.current.playSong(songs[idx], songs, false, { shouldNavigateToPlayer: false });
            },
            playEntryPlaylist: (fromEntry = true, signal) => {
                const isCancelled = () => disposed || signal?.aborted === true;
                return playHaloEntryPlaylist({
                    playSong: async (...args) => {
                        await actionsRef.current.playSong(...args);
                        if (!isCancelled()) checkBlockedNotice();
                    },
                }, {
                    autoplay: fromEntry === true,
                    shouldNavigateToPlayer: false,
                    isCancelled,
                });
            },
            restoreSharedSession: async (autoplay: boolean) => {
                const isCancelled = watchPlaybackCancellation();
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
                const stopPlayback = usePlaybackStore.subscribe(change);
                const stopStatus = useStatusMessageStore.subscribe(change);
                const stopAudio = useAudioSettingsStore.subscribe((next, prev) => {
                    if (next.volume !== prev.volume || next.isMuted !== prev.isMuted || next.loopMode !== prev.loopMode) {
                        change();
                    }
                });
                listeners.add(change);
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
            const cur = frame as unknown as { ncmPlayback?: FoliaPlayback };
            if (cur.ncmPlayback === engine) {
                delete cur.ncmPlayback;
            }
        };
    }, []);
}
