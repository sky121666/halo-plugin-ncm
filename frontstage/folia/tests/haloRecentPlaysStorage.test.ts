// @vitest-environment jsdom

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    noteSongPlayed,
    recentPlayRecordsOf,
    recentPlaysOf,
    resetRecentPlays,
    showRecordedSongsAs,
    watchRecentPlays,
} from '../../../src/components/app/home/explore/recentPlays';
import { enableHaloPrivacyScope, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import type { UnifiedSong } from '../../../src/types';

const NOW = Date.parse('2026-10-07T10:00:00Z');
const ACCOUNT = 'test-source-account';
const PLAY_SCOPE = 'netease:test-source-account';
const GUEST_KEY = 'folia_recent_plays';
const OWNER = 'fixture+owner@example.test';
const OWNER_KEY = 'folia_recent_plays::fixture%2Bowner%40example.test';
const OTHER_OWNER = 'other-owner';
const OTHER_KEY = 'folia_recent_plays::other-owner';

const song = (id: string): UnifiedSong => ({
    id, name: `Fixture ${id}`, durationMs: 180_000, artists: [], album: { id: '', name: '' },
    sourceRef: { kind: 'online', providerId: 'netease', mediaId: id },
});

const recentIds = () => recentPlaysOf('netease', ACCOUNT).map(play => play.id);
const storedIds = (key: string) => {
    const raw = localStorage.getItem(key);
    if (raw === null) return null;
    const stored = JSON.parse(raw) as Record<string, Array<{ song: UnifiedSong }>>;
    return stored[PLAY_SCOPE].map(play => play.song.id);
};

beforeEach(() => {
    vi.useFakeTimers({ toFake: ['Date'] });
    vi.setSystemTime(NOW);
    localStorage.clear();
});

afterEach(() => {
    enableHaloPrivacyScope(false);
    setActivePrivacyScope('guest', {});
    resetRecentPlays();
    vi.useRealTimers();
});

describe('Halo recent-play storage', () => {
    it.each([false, true])('reads and updates the Folia key under legacy formats (Halo enabled: %s)', enabled => {
        enableHaloPrivacyScope(enabled);
        if (!enabled) setActivePrivacyScope(OWNER, {});
        localStorage.setItem(GUEST_KEY, JSON.stringify({
            [PLAY_SCOPE]: [song('legacy')],
            '#local:': [{
                song: { ...song('local'), sourceRef: { kind: 'local', mediaId: 'local' }, localRef: { songId: 'local' } },
                at: NOW - 4000,
            }],
        }));

        expect(recentIds()).toEqual(['legacy']);
        expect(recentPlayRecordsOf({ kind: 'local' }).map(play => play.song.id)).toEqual(['local']);
        expect(JSON.parse(localStorage.getItem(GUEST_KEY)!)[PLAY_SCOPE][0]).toMatchObject({
            song: { id: 'legacy' }, at: NOW, heardAt: 0, days: [],
        });

        noteSongPlayed(song('new'), ACCOUNT);
        expect(storedIds(GUEST_KEY)).toEqual(['new', 'legacy']);
        expect(localStorage.getItem(OWNER_KEY)).toBeNull();
        resetRecentPlays();
        expect(recentIds()).toEqual(['new', 'legacy']);
    });

    it('updates the existing encoded owner key without reading or rewriting guest history', () => {
        const guest = JSON.stringify({ [PLAY_SCOPE]: [song('guest')] });
        localStorage.setItem(GUEST_KEY, guest);
        localStorage.setItem(OWNER_KEY, JSON.stringify({
            [PLAY_SCOPE]: [{ song: song('previous-owner-play'), at: NOW - 6000, heardAt: 0, days: [] }],
        }));
        enableHaloPrivacyScope();
        setActivePrivacyScope(OWNER, {});

        expect(recentIds()).toEqual(['previous-owner-play']);
        noteSongPlayed(song('new-owner-play'), ACCOUNT);
        expect(storedIds(OWNER_KEY)).toEqual(['new-owner-play', 'previous-owner-play']);
        expect(localStorage.getItem(GUEST_KEY)).toBe(guest);
        resetRecentPlays();
        expect(recentIds()).toEqual(['new-owner-play', 'previous-owner-play']);
    });

    it('updates visible history at the owner change, including logout', () => {
        enableHaloPrivacyScope();
        noteSongPlayed(song('guest-play'), ACCOUNT);
        setActivePrivacyScope(OWNER, {});
        noteSongPlayed(song('owner-play'), ACCOUNT);

        const visible: Array<Array<string | number>> = [];
        const stop = watchRecentPlays(() => visible.push(recentIds()));
        try {
            setActivePrivacyScope(OTHER_OWNER, {});
            expect(recentIds()).toEqual([]);
            noteSongPlayed(song('other-play'), ACCOUNT);
            setActivePrivacyScope('guest', {});
            expect(recentIds()).toEqual(['guest-play']);
            setActivePrivacyScope(OWNER, {});
            expect(recentIds()).toEqual(['owner-play']);
            setActivePrivacyScope(OWNER, { netease: { bindingId: 'new-binding', authzEpoch: 1, serverId: null } });
            expect(recentIds()).toEqual(['owner-play']);
            expect(visible).toEqual([[], ['other-play'], ['guest-play'], ['owner-play']]);
        } finally {
            stop();
        }

        expect(storedIds(GUEST_KEY)).toEqual(['guest-play']);
        expect(storedIds(OWNER_KEY)).toEqual(['owner-play']);
        expect(storedIds(OTHER_KEY)).toEqual(['other-play']);
    });

    it.each([OTHER_OWNER, OWNER])('drops an old catalogue response after switching to %s', async finalOwner => {
        enableHaloPrivacyScope();
        setActivePrivacyScope(OWNER, {});
        noteSongPlayed(song('shared-track-id'), ACCOUNT);
        let respond!: (answers: Map<string, UnifiedSong>) => void;
        const response = new Promise<Map<string, UnifiedSong>>(resolve => { respond = resolve; });
        const lookup = showRecordedSongsAs('netease', ACCOUNT, () => response);

        setActivePrivacyScope(OTHER_OWNER, {});
        noteSongPlayed(song('shared-track-id'), ACCOUNT);
        setActivePrivacyScope(finalOwner, {});
        respond(new Map([['shared-track-id', song('old-catalogue-result')]]));

        await expect(lookup).resolves.toBe(0);
        expect(recentIds()).toEqual(['shared-track-id']);
        expect(storedIds(OWNER_KEY)).toEqual(['shared-track-id']);
        expect(storedIds(OTHER_KEY)).toEqual(['shared-track-id']);
    });
});
