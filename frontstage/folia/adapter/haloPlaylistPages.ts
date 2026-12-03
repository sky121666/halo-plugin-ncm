import type { SongResult, UnifiedSong } from '../types';
import type { NcmMeSongPage } from './generated/ncm-me-song-page';
import { readPlaylist, toSong } from './haloApi';
import { libraryApi, toPrivateSong } from './haloLibraryApi';
import { isPlaybackId } from './playbackSession';

export type PlaylistSource = { id: string; kind: 'public' | 'library' | 'likes' };
export const playlistPageSize = 100;
const index = (value: unknown): value is number => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;

export function playlistOrigin(song: SongResult | null | undefined) {
    const ref = song?.sourceRef;
    if (ref?.kind !== 'online' || ref.providerId !== 'netease') return;
    const data = ref.providerData;
    if (!isPlaybackId(data?.haloPlaylistId) || !index(data.haloPlaylistOffset)) return;
    const personal = data.haloPrivate === true || data.haloPersonalQueue === true;
    const kind: PlaylistSource['kind'] = data.haloPlaylistLikes === true ? 'likes' : personal ? 'library' : 'public';
    const offset = data.haloPlaylistOffset;
    const next = index(data.haloPlaylistNext) && data.haloPlaylistNext > offset ? data.haloPlaylistNext : undefined;
    return { id: data.haloPlaylistId, kind, offset, next, total: index(data.haloPlaylistTotal) ? data.haloPlaylistTotal : undefined };
}

function playlistPage(source: PlaylistSource, offset: number, limit: number, total: number | undefined, tracks: UnifiedSong[]) {
    if (!isPlaybackId(source.id) || !index(total) || !index(offset) || !index(limit) || !limit || tracks.length > limit
        || tracks.length > Math.max(0, total - offset) || tracks.some(track => !isPlaybackId(track.id))) {
        throw new Error('歌单分页数据无效，请重新读取。');
    }
    // Both Halo endpoints slice the ordered IDs first. Missing song details can make even a middle page empty.
    const nextOffset = Math.min(offset + limit, total);
    const items = tracks.map((track, i): UnifiedSong => {
        const ref = track.sourceRef;
        if (ref.kind !== 'online') throw new Error('歌单返回了无效的网易云曲目。');
        return { ...track, sourceRef: { ...ref, providerData: {
            ...ref.providerData, haloPlaylistId: source.id, haloPlaylistOffset: offset + i,
            ...(source.kind === 'likes' ? {haloPlaylistLikes: true} : {}),
            ...(i === tracks.length - 1 ? {haloPlaylistNext: nextOffset, haloPlaylistTotal: total} : {}),
        } } };
    });
    return { items, total, nextOffset, hasMore: nextOffset < total };
}

export function personalPlaylistPage(source: PlaylistSource, offset: number, limit: number, page: NcmMeSongPage) {
    if (!Array.isArray(page?.items) || page.offset !== offset || page.limit !== limit) {
        throw new Error('个人歌单返回了错误的分页，请重新读取。');
    }
    return playlistPage(source, offset, limit, page.total, page.items.map(toPrivateSong));
}

export async function readHaloPlaylistPage(source: PlaylistSource, offset: number, requested: number, signal: AbortSignal) {
    signal.throwIfAborted();
    if (!isPlaybackId(source.id) || !index(offset) || !Number.isSafeInteger(requested) || requested <= 0
        || offset > (source.kind === 'public' ? 20000 : 100000)) throw new Error('歌单分页超出服务可读取的范围。');
    const limit = Math.min(requested, source.kind === 'public' ? 200 : 100);
    if (source.kind === 'public') {
        const page = await readPlaylist(source.id, limit, offset, signal);
        signal.throwIfAborted();
        if (page?.id !== source.id || !Array.isArray(page.tracks)) throw new Error('公开歌单返回的数据无效。');
        return playlistPage(source, offset, limit, page.trackCount, page.tracks.map(toSong));
    }
    if (source.kind === 'likes') {
        const page = await libraryApi.likes(offset, limit, signal);
        signal.throwIfAborted();
        return personalPlaylistPage(source, offset, limit, page);
    }
    const page = await libraryApi.playlist(source.id, offset, limit, signal);
    signal.throwIfAborted();
    if (page?.playlist?.id !== source.id) throw new Error('个人歌单返回的 ID 不匹配。');
    return personalPlaylistPage(source, offset, limit, page);
}

/** Folia's catalogue stops on an empty batch, even when the server has more raw ID slots. */
export async function readPlaylistTracks(source: PlaylistSource, offset: number, limit: number, signal: AbortSignal) {
    let page = await readHaloPlaylistPage(source, offset, limit, signal);
    while (!page.items.length && page.hasMore) {
        page = await readHaloPlaylistPage(source, page.nextOffset, limit, signal);
    }
    if (offset === 0 && !page.items.length && page.total > 0) throw new Error('歌单包含曲目，但未能读取曲目信息。');
    return page;
}
