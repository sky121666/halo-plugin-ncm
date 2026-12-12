// AGPL-3.0 · Cursor-based catalog reads for the default and embedded players

import { playsStartedSoFar, startRestore } from '../components/app/playback/currentSong';
import { queueStartsSoFar } from '../components/app/playback/start/queueStarts';
import { wholeQueueWritesSoFar } from '../services/wholeQueueWrites';
import { usePlaybackStore } from '../stores/usePlaybackStore';
import { setStatusMessage } from '../stores/useStatusMessageStore';
import { PlayerState, type SongResult } from '../types';
import { haloOccurrence, haloOccurrenceIndex } from '../utils/appPlaybackGuards';
import { getHaloRuntimeConfig, haloFetchJson } from './haloApi';
import { getActivePrivacyScope, subscribePrivacyScope } from './haloPrivacyScope';
import { invalidHaloResponse, mapHaloPage, mapTrack, type BackendPageDto, type CatalogTrack } from './haloProviderResources';
import { decodeResourceRef } from './resourceRef';

// MusicAccessService limits. Some providers cap a page at 100 even when asked for 500.
const PAGE_SIZE = 500;
const MAX_OFFSET = 10_000;
const MAX_PAGES = MAX_OFFSET / 100 + 1;

function unavailablePlaylistError(): Error & { cardFailure: 'unavailable' } {
    const error = new Error('歌单起播失败') as Error & { cardFailure: 'unavailable' };
    error.cardFailure = 'unavailable';
    return error;
}

function markCatalogNetworkFailure(error: unknown): unknown {
    // This catch wraps only haloFetchJson, so a TypeError here is the Fetch API's
    // network failure rather than a message-based provider guess.
    if (error instanceof TypeError && typeof error === 'object') {
        (error as TypeError & { cardFailure?: 'network' }).cardFailure = 'network';
    }
    return error;
}

interface PlaylistPage extends Omit<BackendPageDto<CatalogTrack>, 'items'> {
    tracks: CatalogTrack[];
    summary?: { coverUrl?: string | null };
}

export function activeHaloBinding(provider: string, serverId: string | null): string | undefined {
    const scope = getActivePrivacyScope();
    const binding = scope.providers[provider];
    return scope.ownerKey !== 'guest' && binding?.bindingId && binding.serverId === serverId
        ? binding.bindingId : undefined;
}

function catalogSong(raw: Partial<CatalogTrack>, fallbackCover?: string | null): SongResult | null {
    const ref = raw?.ref;
    if (!ref?.provider || !ref.itemId || (ref.kind !== 'TRACK' && ref.kind !== 'CLOUD_TRACK')) return null;
    const binding = ref.kind === 'CLOUD_TRACK' ? activeHaloBinding(ref.provider, ref.serverId) : undefined;
    return mapTrack(ref.provider, {
        ...raw, ref,
        title: raw.title || '未命名曲目',
        coverUrl: raw.coverUrl || raw.album?.coverUrl || fallbackCover,
    }, binding);
}

export function mapRawCatalogTracks(tracks: Partial<CatalogTrack>[], fallbackCover?: string | null): SongResult[] {
    return tracks.map(track => catalogSong(track, fallbackCover)).filter((song): song is SongResult => song !== null);
}

interface ReadOptions { personal?: boolean; isCancelled?: () => boolean; signal?: AbortSignal }

async function* playlistPages(encodedRef: string, options: ReadOptions) {
    const scope = getActivePrivacyScope();
    const cancelled = () => options.signal?.aborted || options.isCancelled?.()
        || getActivePrivacyScope().generation !== scope.generation;
    if (cancelled()) return;
    const ref = decodeResourceRef(encodedRef);
    if (ref.kind !== 'PLAYLIST') throw new Error('无效的歌单引用');
    const binding = options.personal ? activeHaloBinding(ref.provider, ref.serverId) : undefined;
    if (options.personal && !binding) throw new Error('请重新绑定歌单所属音源');
    const base = `${getHaloRuntimeConfig().apiBase}/catalog/${encodeURIComponent(encodedRef)}`;
    const query = new URLSearchParams({ offset: '0', limit: String(PAGE_SIZE) });
    const init: RequestInit = { signal: options.signal };
    if (binding) {
        query.set('expectedBindingId', binding);
        init.cache = 'no-store';
        init.redirect = 'manual';
        init.headers = { 'X-Music-Expected-Owner': scope.ownerKey };
    }

    let cover: string | null | undefined;
    let offset = 0;
    // Follow the server cursor even across filtered pages. Duplicate rows are real queue positions.
    // Read serially and propagate failures (including 429) without retrying.
    for (let page = 0; page < MAX_PAGES && offset <= MAX_OFFSET; page++) {
        if (cancelled()) return;
        query.set('offset', String(offset));
        let result: PlaylistPage;
        try {
            result = await haloFetchJson<PlaylistPage>(`${base}?${query}`, init);
        } catch (error) {
            if (cancelled()) return;
            throw markCatalogNetworkFailure(error);
        }
        if (cancelled()) return;
        cover ??= result.summary?.coverUrl;
        const tracks = mapHaloPage(ref.provider, { ...result, items: result.tracks }, offset, row => {
            if (row?.ref?.kind === 'CLOUD_TRACK' && (row.ref.provider !== ref.provider || row.ref.serverId !== ref.serverId)) {
                throw invalidHaloResponse(ref.provider, 'cloud track source');
            }
            return catalogSong(row, cover);
        });
        yield { songs: tracks.items.filter((song): song is SongResult => !!song), hasMore: tracks.hasMore };
        if (!tracks.hasMore) return;
        offset = tracks.nextOffset;
    }
    throw invalidHaloResponse(ref.provider, 'playlist page limit');
}

export async function loadHaloPlaylistSongs(encodedRef: string, options: ReadOptions = {}): Promise<SongResult[]> {
    const songs: SongResult[] = [];
    for await (const page of playlistPages(encodedRef, options)) {
        songs.push(...page.songs);
        if (!page.hasMore) return songs;
    }
    return [];
}

interface StreamOptions extends ReadOptions {
    startIndex?: number;
    selection?: AbortSignal;
    isObsolete: () => boolean;
    start: (song: SongResult, queue: SongResult[], haloCancelled: () => boolean) => Promise<void> | void;
}

export function markHaloPlaylistRow(song: SongResult): SongResult {
    return Object.assign(song, { [haloOccurrence]: Symbol() });
}

// Resolve once the requested visible row lands. The cursor and cancellation hooks stay with
// the background reader. Never mutate the array handed to playSong or replace a listener edit.
export async function streamHaloPlaylist(encodedRef: string, options: StreamOptions): Promise<void | 'empty'> {
    const controller = new AbortController();
    const abort = () => controller.abort();
    const signals = [options.signal, options.selection];
    for (const signal of signals) signal?.addEventListener('abort', abort, { once: true });
    const stopScope = subscribePrivacyScope(abort);
    let stopPlayback = usePlaybackStore.subscribe((next, prev) => {
        if (next.playQueue !== prev.playQueue || (next.playerState === PlayerState.PAUSED && prev.playerState !== PlayerState.PAUSED)) abort();
    });
    const release = () => {
        stopPlayback();
        stopScope();
        for (const signal of signals) signal?.removeEventListener('abort', abort);
    };
    const writes = wholeQueueWritesSoFar();
    const obsolete = () => controller.signal.aborted || signals.some(signal => signal?.aborted)
        || options.isObsolete() || wholeQueueWritesSoFar() !== writes;
    const initial = usePlaybackStore.getState().playQueue;
    let cancelled = () => obsolete() || !!options.isCancelled?.() || usePlaybackStore.getState().playQueue !== initial;
    const pages = playlistPages(encodedRef, { ...options, signal: controller.signal, isCancelled: () => cancelled() });
    const target = Math.max(0, Math.trunc(options.startIndex ?? 0) || 0);
    const queue: SongResult[] = [];
    let background = false;
    try {
        while (!cancelled()) {
            const page = await pages.next();
            if (cancelled() || page.done) return;
            queue.push(...page.value.songs.map(markHaloPlaylistRow));
            if (queue.length <= target && page.value.hasMore) continue;
            if (!queue.length) return 'empty';
            const index = Math.min(target, queue.length - 1);
            const song = queue[index];
            // Folia spreads the resolved song and copies the queue. Capture that first write,
            // including edits made while playSong is still fetching covers or lyrics.
            let owned = initial;
            stopPlayback();
            stopPlayback = usePlaybackStore.subscribe((next, prev) => {
                if (next.playerState === PlayerState.PAUSED && prev.playerState !== PlayerState.PAUSED
                    && (background || prev.playerState === PlayerState.PLAYING)) abort();
                if (background && next.currentSong !== prev.currentSong
                    && (!next.currentSong || haloOccurrenceIndex(owned, next.currentSong) !== index)) abort();
                if (next.playQueue === prev.playQueue || next.playQueue === owned) return;
                if (owned === initial && next.playQueue.length === queue.length
                    && haloOccurrenceIndex(next.playQueue, song) === index) owned = next.playQueue;
                else abort();
            });
            cancelled = obsolete;
            const plays = playsStartedSoFar();
            const starting = options.start(song, queue, obsolete);
            const starts = queueStartsSoFar();
            // An installed beforePlay hook can defer Folia's own startPlay call.
            cancelled = () => obsolete() || playsStartedSoFar() > plays + 1 || queueStartsSoFar() !== starts;
            await starting;
            if (cancelled()) return;
            const current = usePlaybackStore.getState().currentSong;
            if (owned === initial || !current || haloOccurrenceIndex(owned, current) !== index) {
                throw unavailablePlaylistError();
            }
            if (!page.value.hasMore) return;
            const stillCurrent = startRestore();
            const landedPlay = playsStartedSoFar();
            const superseded = cancelled;
            cancelled = () => superseded() || playsStartedSoFar() !== landedPlay || !stillCurrent()
                || usePlaybackStore.getState().playQueue !== owned;
            const append = async () => {
                for await (const tail of pages) {
                    if (cancelled()) return;
                    if (!tail.songs.length) continue;
                    owned = owned.concat(tail.songs.map(markHaloPlaylistRow));
                    usePlaybackStore.getState().setPlayQueue(owned);
                }
            };
            background = true;
            void append().catch(() => {
                if (!cancelled()) setStatusMessage({ type: 'error', text: `歌单后续加载失败，仅加载了 ${owned.length} 首，请重新打开歌单。` });
            }).finally(release);
            return;
        }
    } catch (error) {
        if (!cancelled()) throw error;
    } finally {
        if (!background) release();
    }
}
