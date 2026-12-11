// @vitest-environment jsdom
// AGPL-3.0 · The number of automatic address refreshes one play may spend is bounded.
//
// Two addresses that both fail used to take turns: every failure asked for a "new" address, the new
// address failed too, and the loop went on for as long as the listener left the player open. The
// count belongs to the play (its song and start), not to the address, so alternating addresses no
// longer restart it. A retry the listener asks for starts a fresh allowance.
import 'fake-indexeddb/auto';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { SongResult } from '../../../src/types';

let addressCount = 0;
let addressExpiry: number | undefined;
const resolutions: string[] = [];

vi.mock('../../../src/components/app/playback/source/songAudioSource', () => ({
    loadOnlineSongAudio: vi.fn(async () => {
        addressCount += 1;
        // Two different origins, both bad: exactly the shape that used to loop.
        const audioSrc = addressCount % 2 === 0
            ? `https://cdn-a.example.invalid/one.mp3?grant=${addressCount}`
            : `https://cdn-b.example.invalid/one.mp3?grant=${addressCount}`;
        resolutions.push(audioSrc);
        return { kind: 'ok', audioSrc, fetchedAt: 1 };
    }),
    onlineAudioAddressExpiresAt: (url: string | null | undefined) => (
        url && addressExpiry !== undefined ? addressExpiry : undefined
    ),
}));

import {
    ONLINE_AUTO_RECOVERY_LIMIT,
    createOnlineRecoveryController,
    type OnlinePlaybackRecoveryAttempts,
} from '../../../src/components/app/playback/restore/createOnlineRecoveryController';
import { askForSong } from '../../../src/components/app/playback/currentSong';

const song = {
    id: 'one',
    name: 'One',
    artists: [],
    album: { id: '', name: '' },
    durationMs: 1,
    sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'one' },
} as SongResult;

const element = () => document.createElement('audio');

type Refs = {
    attempts: { current: OnlinePlaybackRecoveryAttempts | null };
    lastFailed: { current: string | null };
    fetchedAt: { current: number | null };
    blobUrl: { current: string | null };
    pendingResume: { current: number | null };
    autoPlay: { current: boolean };
    inFlight: { current: Map<string, Promise<unknown>> };
};

function controller(refs: Refs, audioSrc: string | null = 'https://cdn-a.example.invalid/one.mp3?grant=0') {
    return createOnlineRecoveryController({
        audioQuality: 'auto' as never,
        currentSong: song,
        audioSrc,
        audioRef: { current: element() },
        blobUrlRef: refs.blobUrl as never,
        shouldAutoPlayRef: refs.autoPlay as never,
        pendingResumeTimeRef: refs.pendingResume as never,
        onlinePlaybackRecoveryRef: refs.inFlight as never,
        lastAudioRecoverySourceRef: refs.lastFailed as never,
        onlinePlaybackRecoveryAttemptsRef: refs.attempts as never,
        currentOnlineAudioUrlFetchedAtRef: refs.fetchedAt as never,
        persistLastPlaybackCache: async () => {},
        onlineAudioUrlTtlMs: 1_200_000,
        onlineAudioUrlRefreshBufferMs: 60_000,
    });
}

const makeRefs = (): Refs => ({
    attempts: { current: null },
    lastFailed: { current: null },
    fetchedAt: { current: null },
    blobUrl: { current: null },
    pendingResume: { current: null },
    autoPlay: { current: true },
    inFlight: { current: new Map() },
});

beforeEach(() => {
    addressCount = 0;
    addressExpiry = undefined;
    resolutions.length = 0;
    askForSong(song);
});

describe('Online playback recovery count', () => {
    it('stops asking for new addresses after the play spent its automatic refreshes', async () => {
        const refs = makeRefs();
        const playback = controller(refs);

        const results = [];
        for (let i = 0; i < ONLINE_AUTO_RECOVERY_LIMIT + 3; i += 1) {
            results.push(await playback.recoverOnlinePlaybackSource({ failedSrc: `https://cdn-${i}.example.invalid/one.mp3`, autoplay: true }));
        }

        expect(resolutions).toHaveLength(ONLINE_AUTO_RECOVERY_LIMIT);
        expect(results.slice(0, ONLINE_AUTO_RECOVERY_LIMIT).every(result => result.recovered)).toBe(true);
        expect(results.slice(ONLINE_AUTO_RECOVERY_LIMIT).every(result => !result.recovered)).toBe(true);
    });

    it('lets a retry the listener asked for start the count over', async () => {
        const refs = makeRefs();
        const playback = controller(refs);
        for (let i = 0; i < ONLINE_AUTO_RECOVERY_LIMIT + 1; i += 1) {
            await playback.recoverOnlinePlaybackSource({ failedSrc: `https://cdn-${i}.example.invalid/one.mp3`, autoplay: true });
        }
        expect(resolutions).toHaveLength(ONLINE_AUTO_RECOVERY_LIMIT);

        await expect(playback.recoverOnlinePlaybackSource({
            failedSrc: 'https://cdn-9.example.invalid/one.mp3',
            autoplay: true,
            force: true,
        })).resolves.toEqual({ recovered: true });
        expect(refs.attempts.current?.count).toBe(1);
        expect(resolutions).toHaveLength(ONLINE_AUTO_RECOVERY_LIMIT + 1);

        // The forced retry is the first of the new round, so the rest of the allowance is still there.
        await expect(playback.recoverOnlinePlaybackSource({ failedSrc: 'https://cdn-8.example.invalid/one.mp3', autoplay: true }))
            .resolves.toEqual({ recovered: true });
        expect(refs.attempts.current?.count).toBe(2);
    });

    it('starts a new count when the listener plays the song again', async () => {
        const refs = makeRefs();
        const playback = controller(refs);
        for (let i = 0; i < ONLINE_AUTO_RECOVERY_LIMIT + 1; i += 1) {
            await playback.recoverOnlinePlaybackSource({ failedSrc: `https://cdn-${i}.example.invalid/one.mp3`, autoplay: true });
        }
        expect(resolutions).toHaveLength(ONLINE_AUTO_RECOVERY_LIMIT);

        askForSong(song);
        await expect(playback.recoverOnlinePlaybackSource({ failedSrc: 'https://cdn-7.example.invalid/one.mp3', autoplay: true }))
            .resolves.toEqual({ recovered: true });
        expect(resolutions).toHaveLength(ONLINE_AUTO_RECOVERY_LIMIT + 1);
    });

    it('believes the address expiry the provider gave over the generic TTL', () => {
        const refs = makeRefs();
        addressExpiry = Date.now() + 30_000;
        const playback = controller(refs, 'https://cdn-a.example.invalid/one.mp3?grant=0');
        // 30 s left with a 60 s buffer: the address is about to be refused, refresh now.
        expect(playback.shouldRefreshCurrentOnlineAudioSource()).toBe(true);

        addressExpiry = Date.now() + 600_000;
        expect(playback.shouldRefreshCurrentOnlineAudioSource()).toBe(false);
    });

    it('keeps a newly resolved address with a short stated lifetime', () => {
        const refs = makeRefs();
        refs.fetchedAt.current = Date.now();
        addressExpiry = refs.fetchedAt.current + 30_000;

        expect(controller(refs).shouldRefreshCurrentOnlineAudioSource()).toBe(false);
    });

    it('keeps the generic TTL where the provider said no expiry', () => {
        const refs = makeRefs();
        refs.fetchedAt.current = Date.now() - 1_200_000;
        const playback = controller(refs);
        expect(playback.shouldRefreshCurrentOnlineAudioSource()).toBe(true);

        refs.fetchedAt.current = Date.now();
        expect(playback.shouldRefreshCurrentOnlineAudioSource()).toBe(false);
    });
});
