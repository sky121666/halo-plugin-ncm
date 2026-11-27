import { beforeEach, describe, expect, it, vi } from 'vitest';
import { usePlaybackStore } from '../../../src/stores/usePlaybackStore';
import { PlayerState, type SongResult } from '../../../src/types';
import {
    inheritHaloAudioSource, noteHaloAudioSource, playableHaloAudioSource,
} from '../../../src/halo/haloAudioSource';
import { invalidateHaloPlaybackIdentity } from '../../../src/halo/haloPlayback';

const media = vi.hoisted(() => ({ decks: [] as HTMLAudioElement[] }));
vi.mock('../../../src/components/hifi/useWebEngineYield', () => ({
    findPlaybackDecks: (active: HTMLAudioElement | null) =>
        [...new Set([...media.decks, ...(active ? [active] : [])])],
}));
vi.mock('../../../src/services/prefetchService', () => ({ clearPrefetchRuntime: vi.fn() }));

const song: SongResult = { id: '42', name: '公开歌曲', artists: [], album: { id: '1', name: '专辑' }, durationMs: 180000 };
const cloud: SongResult = {
    ...song, id: '43',
    sourceRef: { kind: 'online', providerId: 'netease', mediaId: '43', variant: 'cloud', providerData: { haloPrivate: true } },
};
const accountUrl = 'https://media.example.test/account.mp3';
const guestUrl = 'https://media.example.test/guest.mp3';
const cachedUrl = 'blob:https://example.test/cached';

function deck(url: string, currentTime = 23, paused = false) {
    let src: string | null = url;
    return {
        currentSrc: url, currentTime, paused, ended: false,
        getAttribute: vi.fn(() => src),
        removeAttribute: vi.fn(() => { src = null; }),
        pause: vi.fn(), load: vi.fn(),
    } as unknown as HTMLAudioElement;
}

function controls(tail: HTMLAudioElement | null = null) {
    return {
        abortTransition: vi.fn(),
        getDisplayElement: () => tail,
        keepDisplayedTrack: vi.fn(() => tail),
    };
}

beforeEach(() => {
    media.decks = [];
    usePlaybackStore.setState(usePlaybackStore.getInitialState());
});

describe('Halo 播放身份变更', () => {
    it('公开曲目正在使用旧账号的音源时，清空旧地址并保留续播条件', () => {
        const scope = new AbortController();
        noteHaloAudioSource(accountUrl, scope.signal);
        const active = deck(accountUrl);
        usePlaybackStore.setState({ currentSong: song, audioSrc: accountUrl, playQueue: [song, cloud] });
        scope.abort();

        expect(invalidateHaloPlaybackIdentity(active, controls())).toEqual({ song, startAtSec: 23, autoplay: true });
        expect(active.pause).toHaveBeenCalledOnce();
        expect(active.load).toHaveBeenCalledOnce();
        expect(usePlaybackStore.getState()).toMatchObject({ audioSrc: null, playQueue: [song] });
        expect(playableHaloAudioSource(accountUrl)).toBeUndefined();
    });

    it('已暂停曲目的浏览器缓存也继承旧权限，重新取址时保持暂停', () => {
        const scope = new AbortController();
        noteHaloAudioSource(accountUrl, scope.signal);
        inheritHaloAudioSource(accountUrl, cachedUrl);
        const active = deck(cachedUrl, 71, true);
        usePlaybackStore.setState({ currentSong: song, audioSrc: cachedUrl, playQueue: [song], playerState: PlayerState.PAUSED });
        scope.abort();

        expect(invalidateHaloPlaybackIdentity(active, controls())).toEqual({ song, startAtSec: 71, autoplay: false });
        expect(active.load).toHaveBeenCalledOnce();
        expect(playableHaloAudioSource(cachedUrl)).toBeUndefined();
    });

    it('用户已按暂停、淡出期间换绑也不会恢复播放', () => {
        const scope = new AbortController();
        const active = deck(accountUrl);
        noteHaloAudioSource(accountUrl, scope.signal);
        usePlaybackStore.setState({ currentSong: song, audioSrc: accountUrl, playerState: PlayerState.PAUSED });
        scope.abort();

        expect(invalidateHaloPlaybackIdentity(active, controls())?.autoplay).toBe(false);
    });

    it('同一个地址被账号预取时，保留已经在播放的游客音源，只移除旧账号的预加载', () => {
        const scope = new AbortController();
        noteHaloAudioSource(guestUrl, null);
        const active = deck(guestUrl);
        const warm = deck(accountUrl);
        media.decks = [active, warm];
        usePlaybackStore.setState({ currentSong: song, audioSrc: guestUrl, playQueue: [song] });
        noteHaloAudioSource(guestUrl, scope.signal);
        noteHaloAudioSource(accountUrl, scope.signal);
        scope.abort();
        const transport = controls();

        expect(invalidateHaloPlaybackIdentity(active, transport)).toBeNull();
        expect(active.pause).not.toHaveBeenCalled();
        expect(active.load).not.toHaveBeenCalled();
        expect(transport.abortTransition).not.toHaveBeenCalled();
        expect(warm.load).toHaveBeenCalledOnce();
        expect(usePlaybackStore.getState().audioSrc).toBe(guestUrl);
    });

    it('混音进入的曲目使用旧账号时，保留仍在播放的游客曲目', () => {
        const scope = new AbortController();
        noteHaloAudioSource(accountUrl, scope.signal);
        const active = deck(accountUrl);
        const tail = deck(guestUrl);
        media.decks = [active, tail];
        usePlaybackStore.setState({ currentSong: song, audioSrc: accountUrl, playQueue: [song] });
        scope.abort();
        const transport = controls(tail);

        expect(invalidateHaloPlaybackIdentity(active, transport)).toBeNull();
        expect(transport.keepDisplayedTrack).toHaveBeenCalledWith(true);
        expect(tail.pause).not.toHaveBeenCalled();
        expect(tail.load).not.toHaveBeenCalled();
        expect(active.load).toHaveBeenCalledOnce();
    });

    it('私人曲目在换绑后清空，且不会拿它重新取址', () => {
        const active = deck(accountUrl);
        usePlaybackStore.setState({ currentSong: cloud, audioSrc: accountUrl, playQueue: [cloud, song] });

        expect(invalidateHaloPlaybackIdentity(active, controls())).toBeNull();
        expect(active.load).toHaveBeenCalledOnce();
        expect(usePlaybackStore.getState()).toMatchObject({ currentSong: null, audioSrc: null, playQueue: [song] });
    });
});
