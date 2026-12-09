// AGPL-3.0 · Direct Halo share-route resolution (#6) & seamless 2-way playback handoff (#10)

import { useEffect, useRef } from 'react';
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
import { whenHaloFrontstageReady } from './entry';
import {
    fetchHaloFeatured,
    fetchHaloProviders,
    getHaloRuntimeConfig,
    haloFetchJson,
    hasHaloRuntimeConfig,
} from './haloApi';
import { noteHaloUserSelectedTab, setHaloFeaturedTabActive } from './haloFeaturedStore';
import { buildScopeTag, getActivePrivacyScope } from './haloPrivacyScope';
import { decodeResourceRef, encodeResourceRef, type HaloResourceRef, type ResourceKindName } from './resourceRef';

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
    let ref = typeof pd.encodedRef === 'string' && pd.encodedRef ? pd.encodedRef : '';
    if (!ref) {
        try {
            ref = encodeResourceRef({ provider, serverId, kind: 'TRACK', itemId });
        } catch {
            return null;
        }
    }
    const artist = Array.isArray(song.artists)
        ? song.artists.map(a => a?.name || '').filter(Boolean).join(' / ')
        : '';
    const scope = getActivePrivacyScope();
    const isPersonal = Boolean(scope.providers[provider]?.bindingId);
    return {
        ref,
        provider,
        itemId,
        serverId,
        title: song.name || '未命名曲目',
        artist,
        coverUrl: song.album?.coverUrl || undefined,
        durationMs: typeof song.durationMs === 'number' ? song.durationMs : undefined,
        pagePath: !serverId ? `/music/${provider}/track/${encodeURIComponent(itemId)}` : `/music/r/${encodeURIComponent(ref)}`,
        personal: isPersonal,
    };
}

export function sharedTrackToSongResult(t: SharedMiniTrack): SongResult | null {
    let provider = t.provider;
    let itemId = t.itemId;
    let serverId = t.serverId ?? null;
    if ((!provider || !itemId) && t.ref) {
        try {
            const dec = decodeResourceRef(t.ref);
            provider = provider || dec.provider;
            itemId = itemId || dec.itemId;
            serverId = serverId ?? dec.serverId;
        } catch {
            return null;
        }
    }
    if (!provider || !itemId) return null;
    const encodedRef = t.ref || encodeResourceRef({ provider, serverId, kind: 'TRACK', itemId });
    const artistNames = (t.artist || '')
        .split(/\s*\/\s*/)
        .map(s => s.trim())
        .filter(Boolean);
    return {
        id: itemId,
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
            providerData: {
                encodedRef,
                serverId,
            },
        },
    };
}

function windowQueueAround<T>(items: T[], activeIndex: number, maxLen: number): { items: T[]; index: number } {
    if (items.length <= maxLen) return { items: items.slice(), index: activeIndex };
    const half = Math.floor(maxLen / 2);
    const safeIdx = Math.max(0, Math.min(items.length - 1, activeIndex));
    const start = Math.max(0, Math.min(items.length - maxLen, safeIdx - half));
    return { items: items.slice(start, start + maxLen), index: safeIdx - start };
}

let activeAudioEl: HTMLAudioElement | null = null;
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
    const mapped: SharedMiniTrack[] = [];
    let mappedIndex = -1;
    for (const s of rawQueue) {
        const mt = songToSharedTrack(s);
        if (!mt) continue;
        if (mappedIndex < 0 && String(s.id) === String(cur.id)
            && s.sourceRef?.kind === 'online'
            && s.sourceRef.providerId === cur.sourceRef.providerId) {
            mappedIndex = mapped.length;
        }
        mapped.push(mt);
    }
    if (mapped.length === 0) return;
    if (mappedIndex < 0) {
        const curMapped = songToSharedTrack(cur);
        if (!curMapped) return;
        mapped.unshift(curMapped);
        mappedIndex = 0;
    }

    const windowed = windowQueueAround(mapped, mappedIndex, MAX_PERSISTED_TRACKS);
    const audioSettings = useAudioSettingsStore.getState();
    const audioEl = activeAudioEl ?? document.querySelector('audio');
    const pos = audioEl && Number.isFinite(audioEl.currentTime) ? audioEl.currentTime : 0;
    const playing = pb.playerState === PlayerState.PLAYING
        || Boolean(audioEl && !audioEl.paused && !audioEl.ended && audioEl.currentSrc);

    const payload: SharedPlaybackSession = {
        version: 1,
        source: 'folia',
        scopeTag: buildScopeTag(),
        playlistRef: null,
        playlistPersonal: windowed.items.some(t => t.personal),
        playlistTotal: windowed.items.length,
        playlistNextOffset: windowed.items.length,
        queue: windowed.items,
        index: windowed.index,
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
        id: ref.itemId,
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
    summary?: { title?: string; coverUrl?: string | null; description?: string; trackCount?: number };
    total?: number;
    hasMore?: boolean;
    tracks?: Array<{
        ref?: HaloResourceRef;
        title?: string;
        artists?: Array<{ ref?: HaloResourceRef; name?: string }>;
        album?: { ref?: HaloResourceRef; title?: string; coverUrl?: string | null } | null;
        durationMs?: number;
    }>;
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

export function mapRawCatalogTracks(tracks: NonNullable<CatalogPlaylistResp['tracks']>, fallbackCover?: string | null): SongResult[] {
    const out: SongResult[] = [];
    for (const raw of tracks) {
        if (!raw.ref?.provider || !raw.ref?.itemId) continue;
        const encodedRef = encodeResourceRef(raw.ref);
        out.push({
            id: raw.ref.itemId,
            name: raw.title || '未命名曲目',
            artists: Array.isArray(raw.artists) && raw.artists.length > 0
                ? raw.artists.map(a => ({ id: a.ref?.itemId || a.name || 'unknown', name: a.name || '未知歌手' }))
                : [{ id: 'unknown', name: '未知歌手' }],
            album: {
                id: raw.album?.ref?.itemId || 'unknown',
                name: raw.album?.title || '',
                coverUrl: raw.album?.coverUrl || fallbackCover || '',
            },
            durationMs: typeof raw.durationMs === 'number' ? raw.durationMs : 0,
            sourceRef: {
                kind: 'online',
                providerId: raw.ref.provider,
                mediaId: raw.ref.itemId,
                providerData: {
                    encodedRef,
                    serverId: raw.ref.serverId ?? null,
                },
            },
        });
    }
    return out;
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
        options?: { shouldNavigateToPlayer?: boolean },
    ) => Promise<void> | void;
}

export async function restoreHaloSharedPlaybackSession(
    opts: Pick<HaloRuntimeBridgeOptions, 'audioRef' | 'pendingResumeTimeRef' | 'playSong' | 'navigateToPlaybackView'>,
    autoplay: boolean | 'auto' = 'auto',
    options?: { shouldNavigateToPlayer?: boolean; isCancelled?: () => boolean },
): Promise<boolean> {
    if (typeof window === 'undefined' || !hasHaloRuntimeConfig()) return false;
    const cfg = getHaloRuntimeConfig();
    if (!cfg.resumeAcrossPages) return false;
    try {
        const raw = window.sessionStorage.getItem(SHARED_SESSION_KEY);
        if (!raw) return false;
        const saved = JSON.parse(raw) as Partial<SharedPlaybackSession>;
        if (saved.source !== 'mini-player' && saved.source !== 'folia') return false;
        const fresh = typeof saved.savedAt === 'number' && Date.now() - saved.savedAt < 3_600_000;
        if (!fresh || !Array.isArray(saved.queue) || saved.queue.length === 0) return false;
        const hasPersonal = Boolean(saved.playlistPersonal) || saved.queue.some(t => t?.personal);
        const scopeOk = !hasPersonal
            || (typeof saved.scopeTag === 'string' && saved.scopeTag.length > 0 && saved.scopeTag === buildScopeTag());
        if (!scopeOk) {
            window.sessionStorage.removeItem(SHARED_SESSION_KEY);
            return false;
        }
        const songs = saved.queue
            .map(sharedTrackToSongResult)
            .filter((s): s is SongResult => s !== null);
        if (songs.length === 0 || options?.isCancelled?.()) return false;

        const idx = Math.max(0, Math.min(songs.length - 1, saved.index ?? 0));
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
        const resumeSec = typeof saved.positionSec === 'number' && saved.positionSec > 0.5
            ? saved.positionSec : 0;
        if (resumeSec > 0) {
            opts.pendingResumeTimeRef.current = resumeSec;
        }

        const shouldPlay = autoplay === 'auto' ? Boolean(saved.playing) : autoplay;
        if (shouldPlay) {
            await opts.playSong(songs[idx], songs, false, {
                shouldNavigateToPlayer: Boolean(options?.shouldNavigateToPlayer),
            });
            if (resumeSec > 0 && opts.audioRef.current) {
                const el = opts.audioRef.current;
                const applyTime = () => {
                    if (Number.isFinite(el.duration) && resumeSec < el.duration - 0.8) {
                        el.currentTime = resumeSec;
                    }
                };
                if (el.readyState >= 1) applyTime();
                else el.addEventListener('loadedmetadata', applyTime, { once: true });
            }
        } else {
            const durSec = songs[idx].durationMs ? songs[idx].durationMs / 1000 : 0;
            usePlaybackStore.setState({
                currentSong: songs[idx],
                playQueue: songs,
                playerState: PlayerState.PAUSED,
                duration: durSec,
            });
            currentTime.set(resumeSec);
            if (options?.shouldNavigateToPlayer) {
                opts.navigateToPlaybackView?.();
            }
        }
        return true;
    } catch {
        return false;
    }
}

export async function playHaloEntryPlaylist(
    opts: Pick<HaloRuntimeBridgeOptions, 'playSong'>,
    options?: { autoplay?: boolean; shouldNavigateToPlayer?: boolean; isCancelled?: () => boolean },
): Promise<void | 'binding-required' | 'empty'> {
    if (!hasHaloRuntimeConfig()) return 'empty';
    const cfg = getHaloRuntimeConfig();
    try {
        const providers = await fetchHaloProviders();
        if (options?.isCancelled?.()) return;
        const bound = providers.find(
            p => p.enabled && p.effective?.bound && p.capabilities?.includes('LIBRARY_READ') && getOnlineMusicProvider(p.id),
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
                const pls = await haloFetchJson<{
                    items?: Array<{ ref?: HaloResourceRef; trackCount?: number }>;
                }>(`${cfg.ucBase}/providers/${encodeURIComponent(bound.id)}/me/playlists`, { cache: 'no-store' }).catch(() => null);
                if (options?.isCancelled?.()) return;
                const picked = (pls?.items ?? []).find(x => (x.trackCount ?? 1) > 0 && x.ref)
                    ?? (pls?.items ?? []).find(x => x.ref);
                if (picked?.ref) {
                    targetRef = encodeResourceRef(picked.ref);
                    isPersonal = true;
                }
            }
        }

        if (!targetRef) {
            const featured = await fetchHaloFeatured().catch(() => []);
            if (options?.isCancelled?.()) return;
            const picked = featured.find(f => f.guestDefaultPlayer && f.encodedRef) ?? featured.find(f => f.encodedRef);
            if (picked?.encodedRef) targetRef = picked.encodedRef;
        }

        if (!targetRef) {
            const needsBind = !bound && providers.some(p => p.enabled && p.capabilities?.includes('AUTH'));
            return needsBind ? 'binding-required' : 'empty';
        }
        const page = await haloFetchJson<CatalogPlaylistResp>(
            `${cfg.apiBase}/catalog/${encodeURIComponent(targetRef)}?offset=0&limit=${PAGE_SIZE}`,
        );
        if (options?.isCancelled?.()) return;
        const songs = mapRawCatalogTracks(page.tracks ?? [], page.summary?.coverUrl);
        if (songs.length === 0) return 'empty';
        rememberHaloPlayedPlaylist(targetRef, isPersonal);
        if (options?.autoplay !== false) {
            await opts.playSong(songs[0], songs, false, {
                shouldNavigateToPlayer: Boolean(options?.shouldNavigateToPlayer),
            });
        } else {
            const durSec = songs[0].durationMs ? songs[0].durationMs / 1000 : 0;
            usePlaybackStore.setState({
                currentSong: songs[0],
                playQueue: songs,
                playerState: PlayerState.PAUSED,
                duration: durSec,
            });
            currentTime.set(0);
        }
    } catch {
        return 'empty';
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
                title: catalog?.summary?.title,
                coverUrl: catalog?.summary?.coverUrl,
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
    const initializedRef = useRef(false);
    const latestRef = useRef(opts);
    latestRef.current = opts;

    // Keep audioRef tracked and periodically persist shared playback session (#10)
    useEffect(() => {
        if (!hasHaloRuntimeConfig()) return;
        const cfg = getHaloRuntimeConfig();
        if (!cfg.resumeAcrossPages) return;

        activeAudioEl = latestRef.current.audioRef.current;
        const onFlush = () => {
            activeAudioEl = latestRef.current.audioRef.current;
            saveHaloSharedPlaybackSnapshot(true);
        };
        const timer = window.setInterval(() => {
            activeAudioEl = latestRef.current.audioRef.current;
            if (usePlaybackStore.getState().playerState === PlayerState.PLAYING) {
                saveHaloSharedPlaybackSnapshot(false);
            }
        }, 2500);
        const unsub = usePlaybackStore.subscribe((next, prev) => {
            if (next.currentSong?.id !== prev.currentSong?.id
                || next.playerState !== prev.playerState
                || next.playQueue.length !== prev.playQueue.length) {
                activeAudioEl = latestRef.current.audioRef.current;
                saveHaloSharedPlaybackSnapshot(true);
            }
        });
        const onVis = () => { if (document.hidden) onFlush(); };
        window.addEventListener('pagehide', onFlush);
        window.addEventListener('beforeunload', onFlush);
        document.addEventListener('visibilitychange', onVis);
        return () => {
            window.clearInterval(timer);
            unsub();
            window.removeEventListener('pagehide', onFlush);
            window.removeEventListener('beforeunload', onFlush);
            document.removeEventListener('visibilitychange', onVis);
        };
    }, []);

    // One-time startup: standalone direct route -> seamless handoff -> identity entry playlist
    useEffect(() => {
        if (initializedRef.current || !hasHaloRuntimeConfig()) return;
        initializedRef.current = true;
        if (owningFoliaFrame()) return;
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
