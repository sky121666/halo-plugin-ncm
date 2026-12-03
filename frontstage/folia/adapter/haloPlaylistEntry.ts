import type { NcmAccountView } from './generated/ncm-account-view';
import type { NcmMePlaylist } from './generated/ncm-me-playlist';
import { foliaBindingKey, foliaSessionSignal, personalPlaybackOwner, resolvePlaybackAccount } from './haloFoliaBinding';
import { isBindingFailure, libraryApi } from './haloLibraryApi';
import { playlistPageSize, readPlaylistTracks } from './haloPlaylistPages';
import { isPlaybackId } from './playbackSession';

const preferenceKey = (owner: string) => 'ncm-player:last-playlist:' + owner;

function preferredPlaylist(owner: string | null) {
    try { return owner && localStorage.getItem(preferenceKey(owner)); } catch { return null; }
}

export async function confirmedPlaylists(userId: number | string, signal: AbortSignal) {
    const list = await libraryApi.playlists(signal);
    signal.throwIfAborted();
    if (list?.userId !== String(userId)) throw new Error('个人曲库所属账号已变化，请重新读取。');
    if (!Array.isArray(list.items) || list.total !== list.items.length || list.items.some(row =>
        !isPlaybackId(row?.id) || typeof row.own !== 'boolean' || typeof row.likedSongs !== 'boolean')) {
        throw new Error('个人歌单列表不完整，请重新读取。');
    }
    return list.items;
}

function accountKey(account: NcmAccountView | null) {
    if (account === null) return 'guest';
    if (account.bound === false) return 'unbound';
    if (account.sessionExpired === true || account.readable === false) return 'rebind';
    const key = foliaBindingKey(account);
    if (!key) throw new Error('未能确认播放账号，请重试。');
    return key;
}

function priority(playlist: NcmMePlaylist, preferred: string | null) {
    if (playlist.id === preferred) return 0;
    if (playlist.own && playlist.likedSongs) return 1;
    return playlist.own ? 2 : 3;
}

export async function selectEntryPlaylist(publicId: string, request: AbortSignal, fromEntry: boolean) {
    request.throwIfAborted();
    const account = await resolvePlaybackAccount(request);
    request.throwIfAborted();
    const key = accountKey(account);
    const owner = personalPlaybackOwner();
    const signal = AbortSignal.any([request, foliaSessionSignal()]);
    const confirm = async () => {
        signal.throwIfAborted();
        // The confirmation itself may rotate the binding signal when it discovers a logout or rebind.
        const latest = accountKey(await resolvePlaybackAccount(request));
        request.throwIfAborted();
        if (latest !== key) {
            if (latest === 'unbound' || latest === 'rebind') return false;
            throw new Error('播放期间账号已变化，请重试。');
        }
        signal.throwIfAborted();
        return true;
    };
    if (key === 'rebind' || (key === 'unbound' && fromEntry)) return 'binding-required' as const;
    if (account?.bound) {
        try {
            const lists = await confirmedPlaylists(account.userId!, signal);
            signal.throwIfAborted();
            const last = preferredPlaylist(owner);
            for (const list of lists.sort((a, b) => priority(a, last) - priority(b, last))) {
                if (list.trackCount === 0) continue;
                const kind = list.own && list.likedSongs ? 'likes' : 'library';
                const { items: queue } = await readPlaylistTracks({id: list.id, kind}, 0, playlistPageSize, signal);
                if (queue.length) return await confirm() ? { queue, publicSelection: false } : 'binding-required' as const;
            }
        } catch (error) {
            signal.throwIfAborted();
            if (isBindingFailure(error)) return 'binding-required' as const;
            throw error;
        }
        if (!await confirm()) return 'binding-required' as const;
        if (fromEntry) return 'empty' as const;
    }
    if (!publicId) return 'empty' as const;
    const { items: queue } = await readPlaylistTracks({id: publicId, kind: 'public'}, 0, playlistPageSize, signal);
    if (!await confirm()) return 'binding-required' as const;
    return queue.length ? { queue, publicSelection: true } : 'empty' as const;
}

/** Only an audible start calls this. Recheck membership even when the song came from a public catalogue page. */
export async function rememberPlayedPlaylist(playlistId: string, signal: AbortSignal) {
    const account = await resolvePlaybackAccount(signal);
    signal.throwIfAborted();
    const owner = personalPlaybackOwner();
    if (!account?.bound || !foliaBindingKey(account) || !owner) return;
    if (preferredPlaylist(owner) === playlistId) return;
    const mine = await confirmedPlaylists(account.userId!, signal);
    if (!mine.some(item => item.id === playlistId)) return;
    const latest = await resolvePlaybackAccount(signal);
    signal.throwIfAborted();
    if (personalPlaybackOwner() !== owner || foliaBindingKey(latest ?? undefined) !== foliaBindingKey(account)) return;
    try { localStorage.setItem(preferenceKey(owner), playlistId); } catch { /* Playback is independent of browser storage. */ }
}
