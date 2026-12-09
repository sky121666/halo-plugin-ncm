// AGPL-3.0 · Direct Halo share-route resolution (#6) & seamless 2-way playback handoff (#10)

import { useEffect, useRef } from 'react';
import type { OnlineGridViewCollectionDescriptor } from '../library/core/collection/collection.contract';
import { getOnlineMusicProvider } from '../services/onlineMusic/providerRegistry';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { usePlaybackStore } from '../stores/usePlaybackStore';
import { useSearchNavigationStore } from '../stores/useSearchNavigationStore';
import { openSettings } from '../stores/useSettingsModalStore';
import { setStatusMessage } from '../stores/useStatusMessageStore';
import { PlayerState, type SongResult } from '../types';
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

function sharedTrackToSongResult(t: SharedMiniTrack): SongResult | null {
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

function mapRawCatalogTracks(tracks: NonNullable<CatalogPlaylistResp['tracks']>, fallbackCover?: string | null): SongResult[] {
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
    navigateToSearch: (source?: any, query?: string) => void;
    playSong: (
        song: SongResult,
        queue?: SongResult[],
        isFm?: boolean,
        options?: { shouldNavigateToPlayer?: boolean },
    ) => Promise<void> | void;
}

/**
 * Mounted once inside App.tsx when running under Halo `/music`:
 * 1. Resolves direct share URLs (`/music/r/{ref}`, `/music/{provider}/{kind}/{id}`, `/music/{section}`).
 * 2. Restores seamless same-tab playback handed off from `mini-player` (up to 300 tracks, scope-checked).
 * 3. Continuously snapshots playback back to `sessionStorage` so returning to `/` keeps music flowing.
 * 4. Seeds identity-appropriate default playlist (bound personal playlist first, else guest featured) when `autoPlayOnEnter` is on.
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

    // One-time startup: direct route -> seamless mini-player handoff -> identity entry playlist
    useEffect(() => {
        if (initializedRef.current || !hasHaloRuntimeConfig()) return;
        initializedRef.current = true;
        let cancelled = false;

        const run = async () => {
            const cfg = getHaloRuntimeConfig();
            const route = parseHaloMusicPathname(window.location.pathname);

            // A. Seamless handoff from blog mini-player (`source === 'mini-player'`)
            let handedOff = false;
            if (cfg.resumeAcrossPages) {
                try {
                    const raw = window.sessionStorage.getItem(SHARED_SESSION_KEY);
                    if (raw) {
                        const saved = JSON.parse(raw) as Partial<SharedPlaybackSession>;
                        const fresh = typeof saved.savedAt === 'number' && Date.now() - saved.savedAt < 3_600_000;
                        const hasPersonal = Boolean(saved.playlistPersonal) || (saved.queue ?? []).some(t => t?.personal);
                        const scopeOk = !hasPersonal
                            || (typeof saved.scopeTag === 'string' && saved.scopeTag.length > 0 && saved.scopeTag === buildScopeTag());
                        if (saved.source === 'mini-player' && fresh && scopeOk && Array.isArray(saved.queue) && saved.queue.length > 0) {
                            const songs = saved.queue
                                .map(sharedTrackToSongResult)
                                .filter((s): s is SongResult => s !== null);
                            if (songs.length > 0 && !cancelled) {
                                const idx = Math.max(0, Math.min(songs.length - 1, saved.index ?? 0));
                                const audioSettings = useAudioSettingsStore.getState();
                                if (typeof saved.volume === 'number' && Number.isFinite(saved.volume)) {
                                    audioSettings.handleSetVolume(saved.volume);
                                }
                                if (saved.loopMode === 'off' || saved.loopMode === 'all' || saved.loopMode === 'one') {
                                    audioSettings.handleSetLoopMode(saved.loopMode);
                                }
                                const resumeSec = typeof saved.positionSec === 'number' && saved.positionSec > 0.5
                                    ? saved.positionSec : 0;
                                if (resumeSec > 0) {
                                    latestRef.current.pendingResumeTimeRef.current = resumeSec;
                                }
                                if (saved.playing) {
                                    handedOff = true;
                                    await latestRef.current.playSong(songs[idx], songs, false, {
                                        shouldNavigateToPlayer: route.kind === 'home',
                                    });
                                    if (resumeSec > 0 && latestRef.current.audioRef.current) {
                                        const el = latestRef.current.audioRef.current;
                                        const applyTime = () => {
                                            if (Number.isFinite(el.duration) && resumeSec < el.duration - 0.8) {
                                                el.currentTime = resumeSec;
                                            }
                                        };
                                        if (el.readyState >= 1) applyTime();
                                        else el.addEventListener('loadedmetadata', applyTime, { once: true });
                                    }
                                } else {
                                    handedOff = true;
                                    usePlaybackStore.setState({
                                        currentSong: songs[idx],
                                        playQueue: songs,
                                        playerState: PlayerState.PAUSED,
                                    });
                                }
                            }
                        }
                    }
                } catch {
                    // ignore corrupted sessionStorage
                }
            }

            if (cancelled) return;

            // B. Direct URL routes (/music/r/{ref}, /music/{provider}/{kind}/{id}, /music/{section})
            if (route.kind === 'section') {
                if (route.section === 'settings') {
                    openSettings('options');
                } else if (route.section === 'search') {
                    latestRef.current.navigateToSearch();
                } else if (route.section === 'explore') {
                    setHaloFeaturedTabActive(false);
                    noteHaloUserSelectedTab();
                    useSearchNavigationStore.getState().setHomeViewTab('explore');
                } else if (route.section === 'library') {
                    setHaloFeaturedTabActive(false);
                    noteHaloUserSelectedTab();
                    useSearchNavigationStore.getState().setHomeViewTab('folia');
                }
                return;
            }

            if (route.kind === 'resource') {
                const { ref, encodedRef } = route;
                try {
                    if (ref.kind === 'TRACK') {
                        const card = await haloFetchJson<CardResp>(`${cfg.apiBase}/cards/${encodeURIComponent(encodedRef)}`);
                        if (cancelled) return;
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
                        await latestRef.current.playSong(song, [song], false, { shouldNavigateToPlayer: true });
                        return;
                    }
                    const catalog = await haloFetchJson<CatalogPlaylistResp>(
                        `${cfg.apiBase}/catalog/${encodeURIComponent(encodedRef)}?offset=0&limit=1`,
                    ).catch(() => null);
                    if (cancelled) return;
                    const desc = buildOnlineCollectionDescriptor(ref, {
                        title: catalog?.summary?.title,
                        coverUrl: catalog?.summary?.coverUrl,
                        description: catalog?.summary?.description,
                        trackCount: catalog?.total ?? catalog?.summary?.trackCount,
                        encodedRef,
                    });
                    latestRef.current.navigateToCollection(desc, 'home');
                } catch {
                    if (!cancelled) {
                        setStatusMessage({ type: 'error', text: '无法打开该分享链接，资源可能已下架或需要绑定对应音源账号。' });
                    }
                }
                return;
            }

            // C. Identity-aware entry playlist auto-seed when empty and autoPlayOnEnter is enabled (#6)
            if (!handedOff && cfg.autoPlayOnEnter && !usePlaybackStore.getState().currentSong) {
                try {
                    const providers = await fetchHaloProviders();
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
                            const picked = (pls?.items ?? []).find(x => (x.trackCount ?? 1) > 0 && x.ref) ?? (pls?.items ?? []).find(x => x.ref);
                            if (picked?.ref) {
                                targetRef = encodeResourceRef(picked.ref);
                                isPersonal = true;
                            }
                        }
                    }

                    if (!targetRef) {
                        const featured = await fetchHaloFeatured().catch(() => []);
                        const picked = featured.find(f => f.guestDefaultPlayer && f.encodedRef) ?? featured.find(f => f.encodedRef);
                        if (picked?.encodedRef) targetRef = picked.encodedRef;
                    }

                    if (targetRef && !cancelled) {
                        const page = await haloFetchJson<CatalogPlaylistResp>(
                            `${cfg.apiBase}/catalog/${encodeURIComponent(targetRef)}?offset=0&limit=${PAGE_SIZE}`,
                        );
                        const songs = mapRawCatalogTracks(page.tracks ?? [], page.summary?.coverUrl);
                        if (songs.length > 0 && !cancelled && !usePlaybackStore.getState().currentSong) {
                            rememberHaloPlayedPlaylist(targetRef, isPersonal);
                            await latestRef.current.playSong(songs[0], songs, false, { shouldNavigateToPlayer: false });
                        }
                    }
                } catch {
                    // non-fatal autoplay fallback
                }
            }
        };

        // Wait one tick so bootHaloFrontstage providers & Folia state finish hydrating
        const timer = window.setTimeout(() => { void run(); }, 180);
        return () => {
            cancelled = true;
            window.clearTimeout(timer);
        };
    }, []);
}
