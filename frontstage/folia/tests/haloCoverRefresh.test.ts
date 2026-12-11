// AGPL-3.0 · A restored queue must not draw cover tickets that are past the renewal window.
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { SongResult } from '../../../src/types';
import {
    registerOnlineMusicProvider,
    unregisterOnlineMusicProvider,
} from '../../../src/services/onlineMusic/providerRegistry';
import { setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import {
    HALO_COVER_RENEWAL_WINDOW_MS,
    haloCoverTicketExpiry,
    isHaloCoverWithinRenewalWindow,
    needsHaloCoverRefresh,
    preserveHaloCoverSize,
    refreshHaloRestoredCovers,
    refreshHaloSongCover,
    refreshHaloSongCovers,
    resetHaloCoverRefresh,
} from '../../../src/halo/haloCoverRefresh';

const NOW = 1_600_000_000_000;
const LIVE_EXP = Date.now() + 60 * 60 * 1000;
const KEY = 'A'.repeat(43);
const COVER = (id: string) => encodeResourceRef({ provider: 'kugou', serverId: null, kind: 'COVER', itemId: `u:${id}` });

const cover = (id: string, expiresAtMs = LIVE_EXP, size = 512) =>
    `/music/v1/media/${COVER(id)}?ticket=fresh.${id}&size=${size}`
    + `#halo-cover=kugou&key=${KEY}&initial=${size}&exp=${Math.floor(expiresAtMs / 1000)}`;

const staleCover = (id: string, size = 512) =>
    `/music/v1/media/${COVER(id)}?ticket=old.${id}&size=${size}`
    + `#halo-cover=kugou&key=${KEY}&initial=${size}&exp=${Math.floor((NOW - 11 * 60 * 1000) / 1000)}`;

const song = (id: string, coverUrl?: string, provider = 'kugou'): SongResult => {
    const encodedRef = encodeResourceRef({ provider, serverId: null, kind: 'TRACK', itemId: id });
    return {
        id,
        name: `song ${id}`,
        artists: [],
        album: { id: 0, name: '', coverUrl },
        durationMs: 1000,
        sourceRef: {
            kind: 'online',
            providerId: provider,
            mediaId: id,
            providerData: { encodedRef, serverId: null },
        },
    } as SongResult;
};

type Playback = {
    detailCalls: string[];
    batchCalls: string[][];
    detail: (id: string) => Partial<SongResult> | null | Promise<Partial<SongResult> | null>;
};

function installProvider(playback: Playback): void {
    registerOnlineMusicProvider({
        id: 'kugou',
        displayName: 'Kugou',
        capabilities: {},
        normalizeSong: (raw: unknown) => raw as SongResult,
        playback: {
            getSongDetail: vi.fn(async (id: string) => {
                playback.detailCalls.push(id);
                return playback.detail(id);
            }),
            getSongDetails: vi.fn(async (ids: string[]) => {
                playback.batchCalls.push(ids);
                return Promise.all(ids.map(id => playback.detail(id)));
            }),
            getAudioSource: async () => null,
        },
    } as never);
}

function recorder(detail?: Playback['detail']): Playback {
    return {
        detailCalls: [],
        batchCalls: [],
        detail: async id => detail?.(id) ?? { album: { id: 0, name: '', coverUrl: cover(`fresh-${id}`) } },
    };
}

afterEach(() => {
    unregisterOnlineMusicProvider('kugou');
    resetHaloCoverRefresh();
    setActivePrivacyScope('guest', {});
    vi.useRealTimers();
});

describe('Halo cover freshness', () => {
    it('renews only Halo COVER tickets still inside exp + 10 minutes', () => {
        expect(haloCoverTicketExpiry(cover('a'))).toBe(Math.floor(LIVE_EXP / 1000) * 1000);
        expect(isHaloCoverWithinRenewalWindow(cover('a'), NOW)).toBe(true);
        expect(isHaloCoverWithinRenewalWindow(cover('a', NOW + HALO_COVER_RENEWAL_WINDOW_MS - 1), NOW)).toBe(true);
        expect(isHaloCoverWithinRenewalWindow(cover('a', NOW - HALO_COVER_RENEWAL_WINDOW_MS - 1), NOW)).toBe(false);
        expect(isHaloCoverWithinRenewalWindow(staleCover('a'), NOW)).toBe(false);
        expect(needsHaloCoverRefresh(staleCover('a'), NOW)).toBe(true);
        // An old snapshot written before `exp` existed cannot be renewed either.
        expect(needsHaloCoverRefresh(staleCover('a').replace(/&exp=\d+/, ''), NOW)).toBe(true);
        expect(needsHaloCoverRefresh(cover('a'), NOW)).toBe(false);
        expect(needsHaloCoverRefresh('https://p2.music.126.net/hash/example.jpg?param=300y300', NOW)).toBe(false);
        expect(needsHaloCoverRefresh(null, NOW)).toBe(false);
    });

    it('keeps the size the restored picture asked for', () => {
        const fresh = '/music/v1/media/abc?ticket=new#halo-cover=kugou&key=' + KEY;
        const preserved = preserveHaloCoverSize(fresh, staleCover('a', 512));
        expect(preserved).toContain('size=512');
        expect(preserved).toContain('#halo-cover=kugou&key=');
        expect(preserved).toContain('initial=512');
        expect(preserveHaloCoverSize('/music/v1/media/abc?ticket=new&size=300#exp=1', '/music/v1/media/old?size=1024#exp=1'))
            .toBe('/music/v1/media/abc?ticket=new&size=300#exp=1');
    });
});

describe('Refreshing restored Halo covers', () => {
    it('re-reads a stale song through the current provider and leaves fresh ones alone', async () => {
        const playback = recorder();
        installProvider(playback);
        const old = song('one', staleCover('one'));
        const fresh = song('two', cover('two'));

        const [refreshed, untouched] = await refreshHaloSongCovers([old, fresh], { now: NOW });

        expect(playback.detailCalls).toHaveLength(1);
        expect(playback.batchCalls).toEqual([]);
        expect(refreshed.album?.coverUrl).toContain('ticket=fresh.');
        expect(refreshed.album?.coverUrl).toContain('size=512');
        expect(untouched).toBe(fresh);
    });

    it('asks once for a track listed several times', async () => {
        const playback = recorder();
        installProvider(playback);
        const rows = Array.from({ length: 4 }, () => song('same', staleCover('same')));

        const refreshed = await refreshHaloSongCovers(rows, { now: NOW });

        expect(playback.batchCalls).toEqual([]);
        expect(playback.detailCalls).toEqual(['same']);
        for (const row of refreshed) expect(row.album?.coverUrl).toContain('ticket=fresh.');
    });

    it('refreshes the current track and at most 50 rows around it, never the whole 120 song queue', async () => {
        const playback = recorder();
        installProvider(playback);
        const queue = Array.from({ length: 120 }, (_, i) => song(`s${i}`, staleCover(`s${i}`)));

        const refreshed = await refreshHaloRestoredCovers(queue, 60, { now: NOW });

        expect(playback.batchCalls).toHaveLength(1);
        expect(playback.batchCalls[0]).toHaveLength(50);
        const ids = playback.batchCalls[0]!;
        expect(ids).toContain('s60');
        expect(ids).not.toContain('s0');
        expect(refreshed[60]!.album?.coverUrl).toContain('ticket=fresh.');
        expect(refreshed[60]!.album?.coverUrl).not.toContain('ticket=old.');
        expect(refreshed[0]).toBe(queue[0]);
        expect(refreshed.length).toBe(queue.length);
    });

    it('keeps the old picture when the owner changes before the answer arrives', async () => {
        let answer: (value: Partial<SongResult>) => void = () => undefined;
        const slow = recorder(() => new Promise<Partial<SongResult>>(resolve => { answer = resolve; }) as never);
        installProvider(slow);
        setActivePrivacyScope('alice', {});
        const old = song('one', staleCover('one'));

        const refreshing = refreshHaloSongCover(old, { now: NOW });
        setActivePrivacyScope('bob', {});
        answer({ album: { id: 0, name: '', coverUrl: cover('alice-answer') } });

        await expect(refreshing).resolves.toBe(old);
    });

    it('does not read old private metadata using the new source binding', async () => {
        const playback = recorder();
        installProvider(playback);
        setActivePrivacyScope('alice', { kugou: { bindingId: 'new', authzEpoch: 2, serverId: null } });
        const old = song('one', staleCover('one'));
        if (old.sourceRef?.kind === 'online') {
            old.sourceRef.providerData = { ...old.sourceRef.providerData, haloBindingId: 'old' };
        }

        await expect(refreshHaloSongCover(old)).resolves.toBe(old);
        expect(playback.detailCalls).toEqual([]);
    });

    it('does not turn a refused batch into more metadata requests', async () => {
        const playback = recorder(() => { throw new Error('offline'); });
        installProvider(playback);
        const rows = ['first', 'second'].map(id => song(id, staleCover(id)));
        await expect(refreshHaloSongCovers(rows)).resolves.toEqual(rows);
        expect(playback.batchCalls).toEqual([['first', 'second']]);
        expect(playback.detailCalls).toEqual([]);
    });

    it('returns the queue on time when a provider never finishes finding artwork', async () => {
        vi.useFakeTimers();
        installProvider(recorder(() => new Promise(() => undefined)));
        const old = song('one', staleCover('one'));
        const restoring = refreshHaloRestoredCovers([old], 0);

        await vi.advanceTimersByTimeAsync(2000);
        await expect(restoring).resolves.toEqual([old]);
    });

    it('negative-caches a failed read briefly, then tries again', async () => {
        const playback = recorder(() => { throw new Error('offline'); });
        installProvider(playback);
        const old = song('one', staleCover('one'));

        expect((await refreshHaloSongCover(old)).album?.coverUrl).toBe(old.album?.coverUrl);
        const calls = playback.detailCalls.length;
        expect((await refreshHaloSongCover(old)).album?.coverUrl).toBe(old.album?.coverUrl);
        expect(playback.detailCalls).toHaveLength(calls);

        playback.detail = async id => ({ album: { id: 0, name: '', coverUrl: cover(`late-${id}`) } });
        const later = await refreshHaloSongCover(old, { now: Date.now() + 31_000 });
        expect(later.album?.coverUrl).toContain('ticket=fresh.');
        expect(later.album?.coverUrl).not.toContain('ticket=old.');
    });
});
