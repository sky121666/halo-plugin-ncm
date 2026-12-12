// AGPL-3.0 · Whole-queue catalog reads for the default and embedded players

import type { SongResult } from '../types';
import { getHaloRuntimeConfig, haloFetchJson } from './haloApi';
import { getActivePrivacyScope } from './haloPrivacyScope';
import { invalidHaloResponse, mapHaloPage, mapTrack, type BackendPageDto, type CatalogTrack } from './haloProviderResources';
import { decodeResourceRef } from './resourceRef';

// MusicAccessService limits. Some providers cap a page at 100 even when asked for 500.
const PAGE_SIZE = 500;
const MAX_OFFSET = 10_000;
const MAX_PAGES = MAX_OFFSET / 100 + 1;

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

export async function loadHaloPlaylistSongs(
    encodedRef: string,
    options: { personal?: boolean; isCancelled?: () => boolean; signal?: AbortSignal } = {},
): Promise<SongResult[]> {
    const scope = getActivePrivacyScope();
    const cancelled = () => options.signal?.aborted || options.isCancelled?.()
        || getActivePrivacyScope().generation !== scope.generation;
    if (cancelled()) return [];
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

    const songs: SongResult[] = [];
    let cover: string | null | undefined;
    let offset = 0;
    // Follow the server cursor even across filtered pages. Duplicate rows are real queue positions.
    // Read serially and propagate failures (including 429) without retrying or playing a partial queue.
    for (let page = 0; page < MAX_PAGES && offset <= MAX_OFFSET; page++) {
        if (cancelled()) return [];
        query.set('offset', String(offset));
        let result: PlaylistPage;
        try {
            result = await haloFetchJson<PlaylistPage>(`${base}?${query}`, init);
        } catch (error) {
            if (cancelled()) return [];
            throw error;
        }
        if (cancelled()) return [];
        cover ??= result.summary?.coverUrl;
        const tracks = mapHaloPage(ref.provider, { ...result, items: result.tracks }, offset, row => {
            if (row?.ref?.kind === 'CLOUD_TRACK' && (row.ref.provider !== ref.provider || row.ref.serverId !== ref.serverId)) {
                throw invalidHaloResponse(ref.provider, 'cloud track source');
            }
            return catalogSong(row, cover);
        });
        for (const song of tracks.items) if (song) songs.push(song);
        if (!tracks.hasMore) return songs;
        offset = tracks.nextOffset;
    }
    throw invalidHaloResponse(ref.provider, 'playlist page limit');
}
