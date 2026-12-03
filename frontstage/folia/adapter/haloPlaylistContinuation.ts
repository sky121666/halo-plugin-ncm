import { PlayerState, type SongResult, type StatusMessage } from '../types';
import { usePlaybackStore } from '../stores/usePlaybackStore';
import { setStatusMessage } from '../stores/useStatusMessageStore';
import { foliaBindingKey, foliaSessionSignal, haloSessionChanges, resolvePlaybackAccount } from './haloFoliaBinding';
import { confirmedPlaylists, rememberPlayedPlaylist } from './haloPlaylistEntry';
import { playlistOrigin, playlistPageSize, readHaloPlaylistPage } from './haloPlaylistPages';

type Origin = NonNullable<ReturnType<typeof playlistOrigin>>;
const sameSource = (a: Origin, b: Origin) => a.id === b.id && (a.kind === 'public') === (b.kind === 'public');
type Tail = {
    queue: SongResult[];
    origin: Origin;
    first: number;
    done: boolean;
    request: AbortController;
    pending?: Promise<boolean>;
    failure?: StatusMessage;
};

function orderedTail(queue: SongResult[]): Tail | undefined {
    const origin = playlistOrigin(queue.at(-1));
    if (!origin) return;
    let first = queue.length - 1, offset = origin.offset;
    while (first > 0) {
        const previous = playlistOrigin(queue[first - 1]);
        if (!previous || !sameSource(previous, origin)) break;
        if (previous.offset >= offset) return; // A listener-reordered queue has no reliable continuation point.
        offset = previous.offset;
        first--;
    }
    return { queue, origin, first, done: origin.next !== undefined && origin.next === origin.total, request: new AbortController() };
}

function selectedIndex(tail: Tail, song: SongResult | null) {
    const exact = song ? tail.queue.indexOf(song) : -1;
    if (exact >= 0) return exact;
    const point = playlistOrigin(song);
    return point && sameSource(point, tail.origin)
        ? tail.queue.findIndex(item => item.id === song?.id && playlistOrigin(item)?.offset === point.offset) : -1;
}

async function continuation(tail: Tail, signal: AbortSignal) {
    const origin = tail.origin;
    const account = origin.kind === 'public' ? null : await resolvePlaybackAccount(signal);
    signal.throwIfAborted();
    const owner = foliaBindingKey(account ?? undefined);
    if (origin.kind !== 'public' && !owner) throw new Error('个人歌单需要有效的网易云绑定。');
    let source = origin;
    if (origin.kind === 'library' && origin.next === undefined && account?.userId) {
        // A restored private window retains its numeric playlist ID. The likes feed has its own order.
        const lists = await confirmedPlaylists(account.userId, signal);
        if (lists.some(item => item.id === origin.id && item.own && item.likedSongs)) source = { ...origin, kind: 'likes' };
    }

    // Sessions keep only the track's playlist and offset. A detail page may have omitted IDs, so
    // reconcile the last saved song before appending. The public server slices at most 200 IDs at once.
    let anchor = origin.next === undefined ? String(tail.queue[tail.queue.length - 1].id) : undefined;
    let offset = origin.next ?? origin.offset;
    for (;;) {
        const page = await readHaloPlaylistPage(source, offset, playlistPageSize, signal);
        let tracks = page.items;
        if (anchor !== undefined) {
            const found = tracks.findIndex(track => track.id === anchor);
            if (found >= 0) {
                anchor = undefined;
                tracks = tracks.slice(found + 1);
            } else {
                if (!page.hasMore || page.nextOffset >= origin.offset + 200) {
                    throw new Error('歌单顺序已变化，请从歌单重新选歌。');
                }
                tracks = [];
            }
        }
        if (tracks.length || !page.hasMore) {
            if (owner && foliaBindingKey((await resolvePlaybackAccount(signal)) ?? undefined) !== owner) throw new Error('播放账号已变化。');
            signal.throwIfAborted();
            return tracks;
        }
        offset = page.nextOffset;
    }
}

/** App installs one observer in a Folia document, including a standalone /music visit. */
export function observeHaloPlaylistQueue(change: () => void) {
    let tail: Tail | undefined;
    let queueSeen: SongResult[] | undefined;
    const invalidatedPrivateQueues = new WeakSet<SongResult[]>();
    let preference: { id: string; request: AbortController } | undefined;
    let advancing: Tail | undefined;
    let disposed = false;

    function clearFailure(target: Tail) {
        const failure = target.failure;
        if (!failure) return;
        target.failure = undefined;
        setStatusMessage(message => message === failure ? null : message);
        change();
    }

    function extend(target: Tail, retry = false): Promise<boolean> {
        if (target.done) return Promise.resolve(true);
        if (target.pending) return target.pending;
        if (target.failure && !retry) return Promise.resolve(false);
        clearFailure(target);
        const signal = AbortSignal.any([target.request.signal, foliaSessionSignal()]);
        target.pending = continuation(target, signal).then(tracks => {
            signal.throwIfAborted();
            const state = usePlaybackStore.getState();
            if (disposed || target !== tail || state.playQueue !== target.queue || selectedIndex(target, state.currentSong) < target.first) return false;
            if (tracks.length) state.setPlayQueue([...target.queue, ...tracks]);
            else target.done = true;
            return true;
        }).catch((error: unknown) => {
            if (!signal.aborted && tail === target && !disposed) {
                target.failure = { type: 'error', text: '歌单后续曲目未载入',
                    note: error instanceof Error ? error.message : '请重试。', actionLabel: '重新读取',
                    onAction: () => { if (tail === target) void extend(target, true); } };
                setStatusMessage(target.failure);
                change();
            }
            return false;
        }).finally(() => { target.pending = undefined; });
        return target.pending;
    }

    function reset() {
        if (tail) { tail.request.abort(); clearFailure(tail); }
        tail = undefined;
        queueSeen = undefined;
    }

    function sync(retry = false) {
        const { playQueue, currentSong, playerState, isFmMode } = usePlaybackStore.getState();
        if (isFmMode) { reset(); return; }
        if (queueSeen !== playQueue) {
            reset();
            queueSeen = playQueue;
            tail = orderedTail(playQueue);
            if (tail && tail.origin.kind !== 'public' && invalidatedPrivateQueues.has(playQueue)) tail = undefined;
        }
        if (!tail || tail.done) return;
        const index = selectedIndex(tail, currentSong);
        if (index < tail.first) {
            if (tail.pending) reset();
            return;
        }
        if (playerState === PlayerState.PLAYING && playQueue.length - index <= playlistPageSize) void extend(tail, retry);
    }

    const onPlaying = (event: Event) => {
        const { currentSong, audioSrc, isFmMode } = usePlaybackStore.getState();
        const deck = event.target;
        if (!(deck instanceof HTMLAudioElement) || !deck.hasAttribute('data-playback-deck') || !audioSrc
            || (deck.currentSrc !== audioSrc && deck.getAttribute('src') !== audioSrc)) return;
        sync(true);
        const id = isFmMode ? undefined : playlistOrigin(currentSong)?.id;
        if (preference?.id === id) return;
        preference?.request.abort();
        preference = undefined;
        if (!id) return;
        const request = new AbortController();
        preference = { id, request };
        const signal = AbortSignal.any([request.signal, foliaSessionSignal()]);
        void rememberPlayedPlaylist(id, signal).catch(() => {
            // A failed preference read must never interrupt the audio; the next audible start can retry.
            if (preference?.request === request) preference = undefined;
        });
    };
    const onIdentity = () => {
        invalidatedPrivateQueues.add(usePlaybackStore.getState().playQueue);
        preference?.request.abort();
        preference = undefined;
        reset();
    };
    const online = () => sync(true);
    const stop = usePlaybackStore.subscribe((next, prev) => {
        if (next.playQueue !== prev.playQueue || next.currentSong !== prev.currentSong
            || next.playerState !== prev.playerState || next.isFmMode !== prev.isFmMode) sync();
    });
    haloSessionChanges.addEventListener('identitychange', onIdentity);
    document.addEventListener('playing', onPlaying, true);
    window.addEventListener('online', online);
    sync();
    return {
        note: () => tail?.failure ? [tail.failure.text, tail.failure.note].join('，') : '',
        stepNext(step: () => void, play: (song: SongResult, queue: SongResult[]) => void) {
            const state = usePlaybackStore.getState(), song = state.currentSong;
            if (!tail || tail.done || selectedIndex(tail, song) !== tail.queue.length - 1) { step(); return; }
            const target = tail;
            if (advancing === target) return;
            advancing = target;
            void extend(target, true).then(ready => {
                if (advancing !== target) return;
                advancing = undefined;
                const live = usePlaybackStore.getState();
                if (!ready || disposed || live.currentSong !== song) return;
                const next = live.playQueue[target.queue.length];
                const origin = playlistOrigin(next);
                if (next && origin && sameSource(origin, target.origin)) play(next, live.playQueue);
                else if (live.playQueue === target.queue) step();
            });
        },
        dispose() {
            disposed = true;
            stop();
            haloSessionChanges.removeEventListener('identitychange', onIdentity);
            document.removeEventListener('playing', onPlaying, true);
            window.removeEventListener('online', online);
            preference?.request.abort();
            reset();
        },
    };
}
