import { omni } from '../services/onlineMusic/omni';
import { useOnlineProviderAccountStore } from '../stores/useOnlineProviderAccountStore';
import { selectDisplaySong, usePlaybackStore } from '../stores/usePlaybackStore';
import { haloTrackId } from './haloApi';
import { foliaSessionSignal, foliaUser, haloSessionChanges } from './haloFoliaBinding';
import { confirmedSongLikes, libraryApi } from './haloLibraryApi';

// Read only the displayed song. A partial or failed read of the account's liked list
// cannot establish that an absent id is unliked.
export function observeCurrentLike(notify: () => void) {
    const accounts = useOnlineProviderAccountStore;
    let id: string | undefined;
    let owner: string | undefined;
    let confirmed: boolean | null = null;
    let request: AbortController | undefined;

    function accept(value: boolean) {
        confirmed = value;
        const account = accounts.getState().accounts.netease;
        if (id && account && account.wantedLikes[id] === undefined) {
            const ids = account.likedSongIds;
            if (ids.some(item => String(item) === id) !== value) {
                accounts.getState().updateAccount('netease', {
                    likedSongIds: value ? [...ids, id] : ids.filter(item => String(item) !== id),
                });
            }
        }
        notify();
    }

    function sync(retry = false) {
        const song = selectDisplaySong(usePlaybackStore.getState());
        const account = accounts.getState().accounts.netease;
        const user = foliaUser();
        const nextOwner = user && account?.status === 'authenticated' && String(account.user?.id) === String(user.id)
            ? String(user.id) : undefined;
        const nextId = nextOwner && song ? haloTrackId(song) : undefined;
        if (id === nextId && owner === nextOwner && !retry) return;
        request?.abort();
        owner = nextOwner;
        id = nextId;
        confirmed = null;
        notify();
        if (!nextId) return;
        request = new AbortController();
        const signal = AbortSignal.any([request.signal, foliaSessionSignal()]);
        void libraryApi.checkLikes([nextId], signal).then(result => {
            if (!signal.aborted && typeof result.liked[nextId] === 'boolean') accept(result.liked[nextId]);
        }).catch(() => { /* An unknown heart stays disabled; focus or a new selection retries the read. */ });
    }

    const stopPlayback = usePlaybackStore.subscribe((state, previous) => {
        if (selectDisplaySong(state) !== selectDisplaySong(previous)) sync();
    });
    const stopAccounts = accounts.subscribe((state, previous) => {
        sync();
        const next = state.accounts.netease, prev = previous.accounts.netease;
        if (!id || !next || confirmed === null) return;
        if (next.likedSongIds !== prev?.likedSongIds) {
            const contains = (list: typeof next.likedSongIds) => list.some(item => String(item) === id);
            if (contains(next.likedSongIds) !== contains(prev?.likedSongIds ?? [])) confirmed = contains(next.likedSongIds);
        }
        notify();
    });
    const onWrite = (event: Event) => {
        const change = (event as CustomEvent<{id: string; liked: boolean}>).detail;
        if (!id || id !== change.id) return;
        request?.abort();
        accept(change.liked);
    };
    const onIdentity = () => sync(true);
    const onFocus = () => { if (confirmed === null) sync(true); };
    haloSessionChanges.addEventListener('identitychange', onIdentity);
    confirmedSongLikes.addEventListener('change', onWrite);
    window.addEventListener('focus', onFocus);
    sync();
    return {
        value() {
            if (!id || confirmed === null) return null;
            return accounts.getState().accounts.netease?.wantedLikes[id] ?? confirmed;
        },
        async set(value: boolean) {
            sync();
            const song = selectDisplaySong(usePlaybackStore.getState());
            if (!song || !id || confirmed === null) throw new Error('当前账号或曲目的红心状态不可用');
            const signal = foliaSessionSignal();
            try {
                await omni.likeSong(song, value);
                signal.throwIfAborted();
            } catch (error) {
                if (!signal.aborted && id === haloTrackId(song)) sync(true);
                throw error;
            }
        },
        dispose() {
            request?.abort();
            stopAccounts();
            stopPlayback();
            haloSessionChanges.removeEventListener('identitychange', onIdentity);
            confirmedSongLikes.removeEventListener('change', onWrite);
            window.removeEventListener('focus', onFocus);
        },
    };
}
