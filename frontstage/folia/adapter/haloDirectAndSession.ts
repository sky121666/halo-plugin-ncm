// AGPL-3.0 · Direct Halo share-route resolution (#6) & seamless 2-way playback handoff (#10)

import { useEffect, useRef } from 'react';
import {
    askedSongKeyRef,
    makeSongCurrent,
    playsDroppedSoFar,
    playsStartedSoFar,
    providerPlaysDroppedSoFar,
    startRestore,
} from '../components/app/playback/currentSong';
import { queueStartsSoFar } from '../components/app/playback/start/queueStarts';
import type { OnlineGridViewCollectionDescriptor } from '../library/core/collection/collection.contract';
import { getOnlineMusicProvider } from '../services/onlineMusic/providerRegistry';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { usePlaybackStore } from '../stores/usePlaybackStore';
import { currentTime } from '../stores/motionSignals';
import {
    useSearchNavigationStore,
    type SearchReturnView,
    type SearchSource,
} from '../stores/useSearchNavigationStore';
import { openSettings } from '../stores/useSettingsModalStore';
import { setStatusMessage } from '../stores/useStatusMessageStore';
import { PlayerState, type SongResult } from '../types';
import { getOnlineProviderIdForSong, getPlaybackSongKey, playbackQueueIndex } from '../utils/appPlaybackGuards';
import { whenHaloFrontstageReady } from './entry';
import {
    fetchHaloProviders,
    getHaloRuntimeConfig,
    haloFetchJson,
    hasHaloRuntimeConfig,
} from './haloApi';
import { getHaloProviderDescriptor, getHaloProviderDescriptors } from './haloAuthFlows';
import { omitUnrenewableHaloCover, refreshHaloRestoredCovers } from './haloCoverRefresh';
import { loadHaloFeaturedPlaylists, noteHaloUserSelectedTab, setHaloFeaturedTabActive } from './haloFeaturedStore';
import { activeHaloBinding, markHaloPlaylistRow, streamHaloPlaylist } from './haloPlaylistPlayback';
import { buildScopeTag, getActivePrivacyScope } from './haloPrivacyScope';
import { decodeResourceRef, encodeResourceRef, type HaloResourceRef, type ResourceKindName } from './resourceRef';

export { loadHaloPlaylistSongs, mapRawCatalogTracks } from './haloPlaylistPlayback';

export interface FoliaFrameLike extends HTMLIFrameElement {
    ncmPlayback?: unknown;
    ncmReturnToBlog?: () => void;
    ncmDocumentOwner?: string;
}

export function owningFoliaFrame(): FoliaFrameLike | null {
    if (typeof window === 'undefined') return null;
    try {
        const frame = window.frameElement;
        if (frame?.matches('iframe[data-ncm-folia-frame]')) {
            return frame as FoliaFrameLike;
        }
    } catch {
        // cross-origin frame access
    }
    return null;
}

const SHARED_SESSION_KEY = 'halo_music_shared_playback_v1';
const LAST_PLAYLIST_KEY = 'halo_music_last_playlist_v1';
const MAX_PERSISTED_TRACKS = 300;
const PAGE_SIZE = 100;
let entryPlaylistRequest = 0;

export interface SharedMiniTrack {
    ref: string;
    provider?: string;
    itemId?: string;
    serverId?: string | null;
    title: string;
    artist?: string;
    coverUrl?: string;
    durationMs?: number;
    pagePath?: string;
    personal?: boolean;
    haloBindingId?: string;
    scopeTag?: string;
}

export interface SharedPlaybackSession {
    version: 1;
    source: 'mini-player' | 'folia';
    scopeTag: string;
    playlistRef: string | null;
    playlistPersonal: boolean;
    playlistTotal: number;
    playlistNextOffset: number;
    queue: SharedMiniTrack[];
    index: number;
    positionSec: number;
    volume: number;
    loopMode: 'off' | 'all' | 'one';
    playing: boolean;
    savedAt: number;
}

export type ParsedHaloRoute =
    | { kind: 'home' }
    | { kind: 'section'; section: 'library' | 'search' | 'explore' | 'settings' }
    | { kind: 'resource'; ref: HaloResourceRef; encodedRef: string };

const SLUG_TO_KIND: Record<string, ResourceKindName> = {
    track: 'TRACK',
    album: 'ALBUM',
    artist: 'ARTIST',
    playlist: 'PLAYLIST',
};

export function parseHaloMusicPathname(pathname: string): ParsedHaloRoute {
    const clean = pathname.replace(/\/+$/, '') || '/music';
    if (clean === '/music') return { kind: 'home' };
    const sectionMatch = /^\/music\/(library|search|explore|settings)$/.exec(clean);
    if (sectionMatch) {
        return { kind: 'section', section: sectionMatch[1] as 'library' | 'search' | 'explore' | 'settings' };
    }
    const refMatch = /^\/music\/r\/([A-Za-z0-9_-]{8,683})$/.exec(clean);
    if (refMatch) {
        try {
            const decoded = decodeResourceRef(refMatch[1]);
            return { kind: 'resource', ref: decoded, encodedRef: refMatch[1] };
        } catch {
            return { kind: 'home' };
        }
    }
    const shareMatch = /^\/music\/([a-z0-9_-]{1,64})\/(track|album|artist|playlist)\/([^/]+)$/.exec(clean);
    if (shareMatch) {
        const provider = shareMatch[1];
        const kind = SLUG_TO_KIND[shareMatch[2]];
        let itemId = shareMatch[3];
        try { itemId = decodeURIComponent(itemId); } catch { /* keep raw */ }
        if (kind && itemId) {
            const ref: HaloResourceRef = { provider, serverId: null, kind, itemId };
            try {
                return { kind: 'resource', ref, encodedRef: encodeResourceRef(ref) };
            } catch {
                return { kind: 'home' };
            }
        }
    }
    return { kind: 'home' };
}

function songToSharedTrack(song: SongResult): SharedMiniTrack | null {
    if (song.sourceRef?.kind !== 'online') return null;
    const provider = String(song.sourceRef.providerId);
    const itemId = String(song.sourceRef.mediaId ?? song.id);
    const pd = (song.sourceRef.providerData ?? {}) as Record<string, unknown>;
    const serverId = typeof pd.serverId === 'string' && pd.serverId ? pd.serverId : null;
    const cloud = song.sourceRef.variant === 'cloud';
    const bound = cloud || pd.haloBindingId !== undefined;
    const binding = bound ? activeHaloBinding(provider, serverId) : undefined;
    if (bound && (!binding || pd.haloBindingId !== binding)) return null;
    let ref: string;
    try {
        ref = encodeResourceRef({ provider, serverId, kind: cloud ? 'CLOUD_TRACK' : 'TRACK', itemId });
    } catch {
        return null;
    }
    // Older entry queues could carry a cloud ref on an otherwise public song, with no binding.
    if (pd.encodedRef && pd.encodedRef !== ref) return null;
    const artist = Array.isArray(song.artists)
        ? song.artists.map(a => a?.name || '').filter(Boolean).join(' / ')
        : '';
    const scope = getActivePrivacyScope();
    const isPersonal = cloud || Boolean(scope.providers[provider]?.bindingId);
    return {
        ref,
        provider,
        itemId,
        serverId,
        title: song.name || '未命名曲目',
        artist,
        coverUrl: song.album?.coverUrl || undefined,
        durationMs: typeof song.durationMs === 'number' ? song.durationMs : undefined,
        pagePath: !serverId && !cloud ? `/music/${provider}/track/${encodeURIComponent(itemId)}` : `/music/r/${encodeURIComponent(ref)}`,
        personal: isPersonal,
        ...(binding ? { haloBindingId: binding } : {}),
    };
}

export function sharedTrackToSongResult(t: SharedMiniTrack): SongResult | null {
    let provider = t.provider;
    let itemId = t.itemId;
    let serverId = t.serverId ?? null;
    let cloud = false;
    if (t.ref) {
        try {
            const dec = decodeResourceRef(t.ref);
            if (dec.kind !== 'TRACK' && dec.kind !== 'CLOUD_TRACK') return null;
            if ((provider && provider !== dec.provider) || (itemId && itemId !== dec.itemId)
                || (serverId && serverId !== dec.serverId)) return null;
            cloud = dec.kind === 'CLOUD_TRACK';
            ({ provider, itemId, serverId } = dec);
        } catch {
            return null;
        }
    }
    if (!provider || !itemId) return null;
    // A bare cloud ref contains no account identity. Never infer its old owner from a new login.
    let binding: string | undefined;
    if ((cloud && t.scopeTag !== undefined) || t.haloBindingId !== undefined) {
        binding = activeHaloBinding(provider, serverId);
        if (!binding || t.scopeTag !== buildScopeTag()
            || (t.haloBindingId !== undefined && t.haloBindingId !== binding)) return null;
    }
    const encodedRef = t.ref || encodeResourceRef({ provider, serverId, kind: 'TRACK', itemId });
    const artistNames = (t.artist || '')
        .split(/\s*\/\s*/)
        .map(s => s.trim())
        .filter(Boolean);
    return {
        id: cloud ? encodedRef : itemId,
        name: t.title || '未命名曲目',
        artists: artistNames.length > 0
            ? artistNames.map((name, idx) => ({ id: `${itemId}-a${idx}`, name }))
            : [{ id: 'unknown', name: '未知歌手' }],
        album: {
            id: 'unknown',
            name: '',
            coverUrl: t.coverUrl || '',
        },
        durationMs: typeof t.durationMs === 'number' ? t.durationMs : 0,
        sourceRef: {
            kind: 'online',
            providerId: provider,
            mediaId: itemId,
            ...(cloud ? { variant: 'cloud' } : {}),
            providerData: {
                encodedRef,
                serverId,
                ...(binding ? { haloBindingId: binding } : {}),
            },
        },
        ...(cloud ? { itemKind: 'cloud' } : {}),
    };
}

function windowQueueAround<T>(items: T[], activeIndex: number, maxLen: number): { items: T[]; index: number } {
    if (items.length <= maxLen) return { items: items.slice(), index: activeIndex };
    const half = Math.floor(maxLen / 2);
    const safeIdx = Math.max(0, Math.min(items.length - 1, activeIndex));
    const start = Math.max(0, Math.min(items.length - maxLen, safeIdx - half));
    return { items: items.slice(start, start + maxLen), index: safeIdx - start };
}

let activeBridge: React.RefObject<HaloRuntimeBridgeOptions> | null = null;
let lastPersistedAt = 0;

export function saveHaloSharedPlaybackSnapshot(force = false): void {
    if (typeof window === 'undefined' || !hasHaloRuntimeConfig()) return;
    const cfg = getHaloRuntimeConfig();
    if (!cfg.resumeAcrossPages) return;
    const now = Date.now();
    if (!force && now - lastPersistedAt < 1800) return;

    const pb = usePlaybackStore.getState();
    const cur = pb.currentSong;
    if (!cur || cur.sourceRef?.kind !== 'online') return;

    const rawQueue = pb.playQueue.length > 0 ? pb.playQueue : [cur];
    const currentIndex = playbackQueueIndex(rawQueue, cur);
    // Bound the work on each periodic save, including for a many-thousand-song queue.
    const windowed = windowQueueAround(rawQueue, currentIndex, MAX_PERSISTED_TRACKS);
    const mapped: SharedMiniTrack[] = [];
    let mappedIndex = -1;
    for (const [index, song] of windowed.items.entries()) {
        const current = currentIndex >= 0 && index === windowed.index;
        const mt = songToSharedTrack(current ? cur : song);
        if (current && !mt) return;
        if (!mt) continue;
        if (current) mappedIndex = mapped.length;
        mapped.push(mt);
    }
    if (mappedIndex < 0) {
        const curMapped = songToSharedTrack(cur);
        if (!curMapped) return;
        mapped.unshift(curMapped);
        if (mapped.length > MAX_PERSISTED_TRACKS) mapped.pop();
        mappedIndex = 0;
    }

    const audioSettings = useAudioSettingsStore.getState();
    const audioEl = activeBridge?.current.audioRef.current ?? document.querySelector('audio');
    const pending = activeBridge?.current.pendingResumeTimeRef.current;
    // A paused handoff has only the displayed clock. While the new deck loads, its initial
    // zero is a placeholder. Once the seek is consumed the deck owns even a real zero.
    const waiting = !pb.audioSrc || !audioEl || (pending != null && audioEl.readyState < 1);
    const seconds = waiting ? pending ?? currentTime.get() : audioEl.currentTime;
    const pos = Number.isFinite(seconds) ? Math.max(0, seconds) : 0;
    // The transport enters PAUSED at the start of a fade. The deck can still be
    // sounding when pagehide saves the session, even though the user pressed pause.
    const playing = pb.playerState === PlayerState.PLAYING
        || (pb.playerState === PlayerState.IDLE
            && Boolean(pb.audioSrc && audioEl && !audioEl.paused && !audioEl.ended && audioEl.currentSrc));

    const payload: SharedPlaybackSession = {
        version: 1,
        source: 'folia',
        scopeTag: buildScopeTag(),
        playlistRef: null,
        playlistPersonal: mapped.some(t => t.personal),
        playlistTotal: mapped.length,
        playlistNextOffset: mapped.length,
        queue: mapped,
        index: mappedIndex,
        positionSec: pos,
        volume: audioSettings.volume,
        loopMode: audioSettings.loopMode,
        playing,
        savedAt: now,
    };
    try {
        window.sessionStorage.setItem(SHARED_SESSION_KEY, JSON.stringify(payload));
        lastPersistedAt = now;
    } catch {
        // ignore quota errors
    }
}

export function rememberHaloPlayedPlaylist(encodedRef: string, personal: boolean): void {
    if (typeof window === 'undefined' || !encodedRef) return;
    try {
        window.localStorage.setItem(LAST_PLAYLIST_KEY, JSON.stringify({
            scopeTag: buildScopeTag(),
            ref: encodedRef,
            personal,
            at: Date.now(),
        }));
    } catch {
        // ignore
    }
}

export function buildOnlineCollectionDescriptor(
    ref: HaloResourceRef,
    meta: { title?: string; coverUrl?: string | null; description?: string; trackCount?: number; encodedRef?: string },
): OnlineGridViewCollectionDescriptor {
    const typeSlug = ref.kind === 'ALBUM' ? 'album' : ref.kind === 'ARTIST' ? 'artist' : 'playlist';
    const encodedRef = meta.encodedRef || encodeResourceRef(ref);
    return {
        source: 'online',
        providerId: ref.provider,
        id: ref.serverId ? encodedRef : ref.itemId,
        name: meta.title || (typeSlug === 'album' ? '专辑' : typeSlug === 'artist' ? '歌手' : '歌单'),
        type: typeSlug,
        coverUrl: meta.coverUrl || undefined,
        description: meta.description,
        trackCount: meta.trackCount,
        providerData: {
            encodedRef,
            serverId: ref.serverId,
        },
    };
}

interface CatalogPlaylistResp {
    summary?: { title?: string; name?: string; coverUrl?: string | null; avatarUrl?: string | null; description?: string; trackCount?: number };
    total?: number;
}

interface CardResp {
    ref?: string;
    provider?: string;
    type?: string;
    id?: string;
    title?: string;
    artists?: string[];
    album?: string;
    coverUrl?: string | null;
    durationMs?: number;
    trackCount?: number;
}

export interface HaloRuntimeBridgeOptions {
    audioRef: React.RefObject<HTMLAudioElement | null>;
    pendingResumeTimeRef: React.MutableRefObject<number | null>;
    navigateToCollection: (collection: OnlineGridViewCollectionDescriptor, origin: 'home' | 'search' | 'player') => void;
    navigateToSearch: (args: {
        query: string;
        sourceTab: SearchSource;
        replace?: boolean;
        returnView?: SearchReturnView;
    }) => void;
    navigateToPlaybackView?: () => void;
    playSong: (
        song: SongResult,
        queue?: SongResult[],
        isFm?: boolean,
        options?: { shouldNavigateToPlayer?: boolean; haloCancelled?: () => boolean; startAtSec?: number },
    ) => Promise<void> | void;
}

function loadPausedPlayback(
    song: SongResult, queue: SongResult[], positionSec: number,
    pending = activeBridge?.current.pendingResumeTimeRef,
): void {
    const playback = usePlaybackStore.getState();
    // Publishing the song and queue synchronously notifies the snapshot subscription.
    playback.setAudioSrc(null);
    if (pending) pending.current = positionSec || null;
    currentTime.set(positionSec);
    makeSongCurrent(song);
    playback.setPlayQueue(queue);
    playback.setDuration(song.durationMs ? song.durationMs / 1000 : 0);
    playback.setPlayerState(PlayerState.PAUSED);
}

function readSharedPlaybackSession(removeInvalid: boolean) {
    if (typeof window === 'undefined' || !hasHaloRuntimeConfig()) return null;
    const cfg = getHaloRuntimeConfig();
    if (!cfg.resumeAcrossPages) return null;
    try {
        const raw = window.sessionStorage.getItem(SHARED_SESSION_KEY);
        if (!raw) return null;
        const saved = JSON.parse(raw) as Partial<SharedPlaybackSession>;
        if (saved.source !== 'mini-player' && saved.source !== 'folia') return null;
        const fresh = typeof saved.savedAt === 'number' && Date.now() - saved.savedAt < 3_600_000;
        if (!fresh || !Array.isArray(saved.queue) || saved.queue.length === 0) return null;
        const hasPersonal = Boolean(saved.playlistPersonal) || saved.queue.some(t => t?.personal);
        const scopeOk = !hasPersonal
            || (typeof saved.scopeTag === 'string' && saved.scopeTag.length > 0 && saved.scopeTag === buildScopeTag());
        if (!scopeOk) {
            if (removeInvalid) window.sessionStorage.removeItem(SHARED_SESSION_KEY);
            return null;
        }
        const restored: SongResult[] = [];
        for (const track of saved.queue) {
            // Old mini-player snapshots only carried the scope on the enclosing queue. A cloud
            // row always requires that scope, even when the old personal flags are absent.
            const song = !track || (track.scopeTag !== undefined && track.scopeTag !== saved.scopeTag)
                ? null : sharedTrackToSongResult({ ...track, scopeTag: saved.scopeTag ?? '' });
            if (!song) {
                if (removeInvalid) window.sessionStorage.removeItem(SHARED_SESSION_KEY);
                return null;
            }
            restored.push(song);
        }
        return { saved, restored };
    } catch {
        return null;
    }
}

// The host owns the frame's startup even if this tab has no saved queue yet.
// Restoring IndexedDB concurrently can replace its first play with another tab's paused song.
export function hasHaloSharedPlaybackSession(): boolean {
    return owningFoliaFrame() !== null || readSharedPlaybackSession(false) !== null;
}

export async function restoreHaloSharedPlaybackSession(
    opts: Pick<HaloRuntimeBridgeOptions, 'audioRef' | 'pendingResumeTimeRef' | 'playSong' | 'navigateToPlaybackView'>,
    autoplay: boolean | 'auto' = 'auto',
    options?: { shouldNavigateToPlayer?: boolean; isCancelled?: () => boolean },
): Promise<boolean> {
    const session = readSharedPlaybackSession(true);
    if (!session) return false;
    const { saved, restored } = session;
    try {
        if (options?.isCancelled?.()) return false;

        const idx = Math.max(0, Math.min(restored.length - 1, Math.trunc(saved.index ?? 0) || 0));
        const generation = getActivePrivacyScope().generation;
        const playsAtStart = playsStartedSoFar();
        const restoreCancelled = () => options?.isCancelled?.() === true
            || getActivePrivacyScope().generation !== generation || playsStartedSoFar() !== playsAtStart;
        const songs = await refreshHaloRestoredCovers(restored, idx, {
            isCancelled: restoreCancelled,
        });
        if (restoreCancelled()) return false;
        const displayQueue = songs.map(song => markHaloPlaylistRow(omitUnrenewableHaloCover(song)));
        const patchAudio: Partial<{ volume: number; isMuted: boolean; loopMode: 'off' | 'all' | 'one' }> = {};
        if (typeof saved.volume === 'number' && Number.isFinite(saved.volume)) {
            const clampedVol = Math.max(0, Math.min(1, saved.volume));
            patchAudio.volume = clampedVol;
            patchAudio.isMuted = clampedVol === 0;
            if (opts.audioRef.current) {
                opts.audioRef.current.volume = clampedVol;
                opts.audioRef.current.muted = clampedVol === 0;
            }
        }
        if (saved.loopMode === 'off' || saved.loopMode === 'all' || saved.loopMode === 'one') {
            patchAudio.loopMode = saved.loopMode;
        }
        if (Object.keys(patchAudio).length > 0) {
            useAudioSettingsStore.setState(patchAudio);
        }
        const resumeSec = typeof saved.positionSec === 'number' && Number.isFinite(saved.positionSec) && saved.positionSec > 0
            ? saved.positionSec : 0;

        const shouldPlay = autoplay === 'auto' ? Boolean(saved.playing) : autoplay;
        if (shouldPlay) {
            const song = displayQueue[idx];
            const providerId = getOnlineProviderIdForSong(song);
            const drops = playsDroppedSoFar();
            const providerDrops = providerPlaysDroppedSoFar(providerId);
            const isCancelled = () => options?.isCancelled?.() || playsDroppedSoFar() !== drops
                || getActivePrivacyScope().generation !== generation || providerPlaysDroppedSoFar(providerId) !== providerDrops;
            // The active deck consumes this once on loadedmetadata, even if playSong is
            // still waiting for lyrics. A late callback must never seek the next track.
            await opts.playSong(song, displayQueue, false, {
                shouldNavigateToPlayer: Boolean(options?.shouldNavigateToPlayer),
                startAtSec: resumeSec, haloCancelled: isCancelled,
            });
            if (isCancelled()) return false;
        } else {
            loadPausedPlayback(displayQueue[idx], displayQueue, resumeSec, opts.pendingResumeTimeRef);
            if (options?.shouldNavigateToPlayer) {
                opts.navigateToPlaybackView?.();
            }
        }
        return true;
    } catch {
        return false;
    }
}

export function invalidateHaloEntryPlaylist(): void {
    entryPlaylistRequest += 1;
}

export async function playHaloEntryPlaylist(
    opts: Pick<HaloRuntimeBridgeOptions, 'playSong'>,
    options?: { autoplay?: boolean; shouldNavigateToPlayer?: boolean; isCancelled?: () => boolean; signal?: AbortSignal },
): Promise<void | 'binding-required' | 'empty'> {
    if (options?.signal?.aborted || options?.isCancelled?.()) return;
    if (!hasHaloRuntimeConfig()) return 'empty';
    const request = ++entryPlaylistRequest;
    const plays = playsStartedSoFar();
    const queueStarts = queueStartsSoFar();
    const isSongSelectionCurrent = startRestore();
    const initialPlayback = usePlaybackStore.getState();
    const shownSong = initialPlayback.currentSong;
    const shownKey = shownSong ? getPlaybackSongKey(shownSong) : null;
    // Paused startup seeding also yields to a play that asked for its song before this request.
    if (options?.autoplay === false && askedSongKeyRef.current !== shownKey) return;
    const hasNewerRequest = () => options?.signal?.aborted || options?.isCancelled?.() || request !== entryPlaylistRequest;
    const hasNewerPlayback = () => {
        const playback = usePlaybackStore.getState();
        return !isSongSelectionCurrent()
            || playsStartedSoFar() !== plays || queueStartsSoFar() !== queueStarts
            || playback.currentSong !== initialPlayback.currentSong || playback.playQueue !== initialPlayback.playQueue;
    };

    if (!(await whenHaloFrontstageReady()) || hasNewerRequest() || hasNewerPlayback()) return;
    const scope = getActivePrivacyScope().generation;
    const isObsolete = () => hasNewerRequest() || scope !== getActivePrivacyScope().generation;
    const isCancelled = () => isObsolete() || hasNewerPlayback();
    const cfg = getHaloRuntimeConfig();
    try {
        // The boot read already synchronized this list (entry.ts), and every refresh or owner change
        // replaces it whole, so reading it here is reading the list the current owner has. The
        // request stays only for a boot that never landed.
        const providers = getHaloProviderDescriptors() ?? await fetchHaloProviders();
        if (isCancelled()) return;
        const bound = providers.find(
            p => p.enabled && p.effective?.bound && (p.effective.canReadLibrary ?? p.effective.canBind)
                && (p.operations ? p.operations.some(op => op === 'USER_PLAYLIST_PAGE' || op === 'USER_PLAYLISTS')
                    : p.capabilities?.includes('LIBRARY_READ')) && getOnlineMusicProvider(p.id),
        );
        let targetRef: string | null = null;
        let isPersonal = false;

        if (bound) {
            try {
                const rawLast = window.localStorage.getItem(LAST_PLAYLIST_KEY);
                if (rawLast) {
                    const parsed = JSON.parse(rawLast) as { scopeTag?: string; ref?: string; personal?: boolean };
                    if (parsed.scopeTag === buildScopeTag() && parsed.ref) {
                        targetRef = parsed.ref;
                        isPersonal = Boolean(parsed.personal);
                    }
                }
            } catch { /* ignore */ }
            if (!targetRef) {
                const query = new URLSearchParams(bound.operations?.includes('USER_PLAYLIST_PAGE') ? { offset: '0', limit: String(PAGE_SIZE) } : {});
                if (bound.effective.serverId) query.set('serverId', bound.effective.serverId);
                if (bound.effective.bindingId) query.set('expectedBindingId', bound.effective.bindingId);
                const search = query.size ? `?${query}` : '';
                const headers = bound.effective.ownerKey ? { 'X-Music-Expected-Owner': bound.effective.ownerKey } : undefined;
                const pls = await haloFetchJson<{
                    items?: Array<{ ref?: HaloResourceRef; trackCount?: number }>;
                }>(`${cfg.ucBase}/providers/${encodeURIComponent(bound.id)}/me/playlists${search}`, {
                    cache: 'no-store', headers, redirect: 'manual', signal: options?.signal,
                }).catch(() => null);
                if (isCancelled()) return;
                const picked = (pls?.items ?? []).find(x => (x.trackCount ?? 1) > 0 && x.ref)
                    ?? (pls?.items ?? []).find(x => x.ref);
                if (picked?.ref) {
                    targetRef = encodeResourceRef(picked.ref);
                    isPersonal = true;
                }
            }
        }

        if (!targetRef) {
            // Boot's featured read is single-flighted by the store and already settled here, so this
            // is its answer rather than a second request.
            const featured = await loadHaloFeaturedPlaylists().catch(() => []);
            if (isCancelled()) return;
            const picked = featured.find(f => f.guestDefaultPlayer && f.encodedRef) ?? featured.find(f => f.encodedRef);
            if (picked?.encodedRef) targetRef = picked.encodedRef;
        }

        if (!targetRef) {
            const needsBind = !bound && providers.some(p => p.enabled && p.capabilities?.includes('AUTH'));
            return needsBind ? 'binding-required' : 'empty';
        }
        const playlistRef = targetRef;
        return await streamHaloPlaylist(playlistRef, {
            personal: isPersonal, isCancelled, isObsolete, signal: options?.signal,
            start: (song, songs, haloCancelled) => {
                rememberHaloPlayedPlaylist(playlistRef, isPersonal);
                if (options?.autoplay === false) return loadPausedPlayback(song, songs, 0);
                return opts.playSong(song, songs, false, {
                    shouldNavigateToPlayer: Boolean(options?.shouldNavigateToPlayer), haloCancelled,
                });
            },
        });
    } catch {
        if (!isObsolete()) return 'empty';
    }
}

export async function handleHaloDirectRoute(
    pathname: string,
    opts: Pick<HaloRuntimeBridgeOptions, 'navigateToCollection' | 'navigateToSearch' | 'playSong'>,
    isCancelled?: () => boolean,
): Promise<boolean> {
    if (!hasHaloRuntimeConfig()) return false;
    const cfg = getHaloRuntimeConfig();
    const route = parseHaloMusicPathname(pathname);
    if (route.kind === 'section') {
        if (route.section === 'settings') {
            openSettings('options');
        } else if (route.section === 'search') {
            const sourceTab = useSearchNavigationStore.getState().searchSourceTab || 'local';
            opts.navigateToSearch({ query: '', sourceTab, returnView: 'home' });
        } else if (route.section === 'explore') {
            setHaloFeaturedTabActive(false);
            noteHaloUserSelectedTab();
            useSearchNavigationStore.getState().setHomeViewTab('explore');
        } else if (route.section === 'library') {
            setHaloFeaturedTabActive(false);
            noteHaloUserSelectedTab();
            useSearchNavigationStore.getState().setHomeViewTab('folia');
        }
        return true;
    }

    if (route.kind === 'resource') {
        const { ref, encodedRef } = route;
        try {
            // Article cards use publication scope. The dedicated player can also use a matching NAS binding.
            const nasSource = ref.kind === 'TRACK' && ref.serverId ? getHaloProviderDescriptor(ref.provider) : null;
            const access = nasSource?.effective;
            const cloud = ref.kind === 'CLOUD_TRACK';
            const nasBinding = nasSource?.enabled && nasSource.serverModel === 'ADMIN_MANAGED_SERVER'
                && access?.bound && (access.canReadLibrary ?? access.canBind) && access.serverId === ref.serverId
                ? access.bindingId : null;
            if (cloud || nasBinding) {
                const bindingId = activeHaloBinding(ref.provider, ref.serverId);
                if (!bindingId || (nasBinding && nasBinding !== bindingId)) throw new Error('Track binding mismatch');
                const generation = getActivePrivacyScope().generation;
                let song = await getOnlineMusicProvider(ref.provider)?.playback?.getSongDetail(encodedRef);
                if (isCancelled?.() || generation !== getActivePrivacyScope().generation) return true;
                if (!song) throw new Error('Track unavailable');
                const source = song.sourceRef;
                if (source?.kind !== 'online' || source.providerData?.encodedRef !== encodedRef
                    || source.providerId !== ref.provider || source.mediaId !== ref.itemId
                    || (source.variant === 'cloud') !== cloud
                    || (source.providerData.haloBindingId != null && source.providerData.haloBindingId !== bindingId)) {
                    throw new Error('Track reference mismatch');
                }
                song = {
                    ...song,
                    sourceRef: { ...source, providerData: { ...source.providerData, haloBindingId: bindingId } },
                };
                await opts.playSong(song, [song], false, { shouldNavigateToPlayer: true });
                return true;
            }
            if (ref.kind === 'TRACK') {
                const card = await haloFetchJson<CardResp>(`${cfg.apiBase}/cards/${encodeURIComponent(encodedRef)}`);
                if (isCancelled?.()) return true;
                const song: SongResult = {
                    id: ref.itemId,
                    name: card.title || '未命名曲目',
                    artists: Array.isArray(card.artists) && card.artists.length > 0
                        ? card.artists.map((name, i) => ({ id: `${ref.itemId}-a${i}`, name }))
                        : [{ id: 'unknown', name: '未知歌手' }],
                    album: { id: 'unknown', name: card.album || '', coverUrl: card.coverUrl || '' },
                    durationMs: typeof card.durationMs === 'number' ? card.durationMs : 0,
                    sourceRef: {
                        kind: 'online',
                        providerId: ref.provider,
                        mediaId: ref.itemId,
                        providerData: { encodedRef, serverId: ref.serverId },
                    },
                };
                await opts.playSong(song, [song], false, { shouldNavigateToPlayer: true });
                return true;
            }
            const catalog = await haloFetchJson<CatalogPlaylistResp>(
                `${cfg.apiBase}/catalog/${encodeURIComponent(encodedRef)}?offset=0&limit=1`,
            ).catch(() => null);
            if (isCancelled?.()) return true;
            const desc = buildOnlineCollectionDescriptor(ref, {
                title: catalog?.summary?.title ?? catalog?.summary?.name,
                coverUrl: catalog?.summary?.coverUrl ?? catalog?.summary?.avatarUrl,
                description: catalog?.summary?.description,
                trackCount: catalog?.total ?? catalog?.summary?.trackCount,
                encodedRef,
            });
            opts.navigateToCollection(desc, 'home');
        } catch {
            if (!isCancelled?.()) {
                setStatusMessage({ type: 'error', text: '无法打开该分享链接，资源可能已下架或需要绑定对应音源账号。' });
            }
        }
        return true;
    }
    return false;
}

/**
 * Mounted once inside App.tsx when running under Halo `/music`:
 * 1. Continuously snapshots playback back to `sessionStorage` so returning to `/` keeps music flowing.
 * 2. When standalone (not inside `<dialog><iframe>`), restores seamless same-tab playback,
 *    resolves direct share routes (`/music/r/{ref}`, `/music/{provider}/{kind}/{id}`, `/music/{section}`),
 *    and seeds identity-appropriate default playlist when `autoPlayOnEnter` is on.
 */
export function useHaloRuntimeBridge(opts: HaloRuntimeBridgeOptions): void {
    const latestRef = useRef(opts);
    latestRef.current = opts;

    // Keep audioRef tracked and periodically persist shared playback session (#10)
    useEffect(() => {
        if (!hasHaloRuntimeConfig()) return;
        const cfg = getHaloRuntimeConfig();
        if (!cfg.resumeAcrossPages) return;

        activeBridge = latestRef;
        const onFlush = () => saveHaloSharedPlaybackSnapshot(true);
        const timer = window.setInterval(() => {
            if (usePlaybackStore.getState().playerState === PlayerState.PLAYING) {
                saveHaloSharedPlaybackSnapshot(false);
            }
        }, 2500);
        const unsub = usePlaybackStore.subscribe((next, prev) => {
            if (next.currentSong?.id !== prev.currentSong?.id
                || next.playerState !== prev.playerState
                || next.playQueue !== prev.playQueue) {
                onFlush();
            }
        });
        const onVis = () => { if (document.hidden) onFlush(); };
        window.addEventListener('pagehide', onFlush);
        window.addEventListener('beforeunload', onFlush);
        document.addEventListener('visibilitychange', onVis);
        return () => {
            if (activeBridge === latestRef) activeBridge = null;
            window.clearInterval(timer);
            unsub();
            window.removeEventListener('pagehide', onFlush);
            window.removeEventListener('beforeunload', onFlush);
            document.removeEventListener('visibilitychange', onVis);
        };
    }, []);

    // One-time startup: standalone direct route -> seamless handoff -> identity entry playlist
    useEffect(() => {
        if (!hasHaloRuntimeConfig() || owningFoliaFrame()) return;
        let cancelled = false;

        const run = async () => {
            await whenHaloFrontstageReady();
            if (cancelled) return;
            const cfg = getHaloRuntimeConfig();
            const route = parseHaloMusicPathname(window.location.pathname);
            const wantsLyrics = new URLSearchParams(window.location.search).get('view') === 'lyrics';

            const handedOff = await restoreHaloSharedPlaybackSession(latestRef.current, 'auto', {
                shouldNavigateToPlayer: route.kind === 'home' && wantsLyrics,
                isCancelled: () => cancelled,
            });
            if (cancelled) return;

            const handledRoute = await handleHaloDirectRoute(window.location.pathname, latestRef.current, () => cancelled);
            if (handledRoute || cancelled) return;

            if (!handedOff && cfg.autoPlayOnEnter && !usePlaybackStore.getState().currentSong) {
                await playHaloEntryPlaylist(latestRef.current, {
                    autoplay: true,
                    shouldNavigateToPlayer: wantsLyrics,
                    isCancelled: () => cancelled,
                });
            }
        };

        void run();
        return () => {
            cancelled = true;
        };
    }, []);
}
