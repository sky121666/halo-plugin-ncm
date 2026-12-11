// @vitest-environment jsdom
// AGPL-3.0 · A local favorites row can outlive its cover ticket; a boot repair re-reads it once.
import 'fake-indexeddb/auto';
import { afterEach, expect, it } from 'vitest';
import type { SongResult } from '../../../src/types';
import { repairHaloFavoriteCovers } from '../../../src/halo/haloLibrarySync';
import { resetHaloCoverRefresh } from '../../../src/halo/haloCoverRefresh';
import { resetHaloPrivacyScopeForTests, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { registerOnlineMusicProvider, unregisterOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import {
    appendEntryRows,
    ensureFoliaPlaylistStorage,
    readEntryRows,
    readPlaylistRow,
    readPlaylistRows,
    subscribeFoliaPlaylists,
    writeFoliaPlaylists,
    type FoliaPlaylistsChange,
} from '../../../src/services/foliaPlaylist/foliaPlaylistStorage';

const KEY = 'A'.repeat(43);
const NOW = 1_600_000_000_000;
const COVER_REF = encodeResourceRef({ provider: 'kugou', serverId: null, kind: 'COVER', itemId: 'u:fixture' });
const staleCover = `/music/v1/media/${COVER_REF}?ticket=old.favorite&size=512#halo-cover=kugou&key=${KEY}&initial=512&exp=${Math.floor((NOW - 11 * 60_000) / 1000)}`;
const freshCover = `/music/v1/media/${COVER_REF}?ticket=fresh.favorite&size=512#halo-cover=kugou&key=${KEY}&initial=512&exp=${Math.floor(Date.now() / 1000) + 3600}`;

const favoriteSong = (): SongResult => {
    const encodedRef = encodeResourceRef({ provider: 'kugou', serverId: null, kind: 'TRACK', itemId: 'one' });
    return {
        id: 'one',
        name: 'one',
        artists: [],
        album: { id: 0, name: '', coverUrl: staleCover },
        durationMs: 1000,
        sourceRef: {
            kind: 'online',
            providerId: 'kugou',
            mediaId: 'one',
            providerData: { encodedRef, serverId: null },
        },
    } as SongResult;
};

afterEach(() => {
    unregisterOnlineMusicProvider('kugou');
    resetHaloCoverRefresh();
    resetHaloPrivacyScopeForTests();
});

it('updates only the cover in a local favorite while another write appends a song', async () => {
    setActivePrivacyScope('guest', {});
    let begin!: () => void;
    let finish!: () => void;
    const requested = new Promise<void>(resolve => { begin = resolve; });
    const response = new Promise<void>(resolve => { finish = resolve; });
    registerOnlineMusicProvider({
        id: 'kugou',
        displayName: 'Kugou',
        capabilities: {},
        normalizeSong: (raw: unknown) => raw as SongResult,
        playback: {
            getSongDetail: async () => {
                begin();
                await response;
                return { ...favoriteSong(), album: { id: 0, name: '', coverUrl: freshCover } };
            },
            getAudioSource: async () => null,
        },
    } as never);
    await ensureFoliaPlaylistStorage();
    const favorite = (await readPlaylistRows()).find(row => row.isFavorite === true);
    expect(favorite).toBeTruthy();
    const song = favoriteSong();
    await writeFoliaPlaylists(write => appendEntryRows(write, favorite!, [
        { key: 'online:kugou:one', song, addedAt: 1 },
    ]));
    expect((await readEntryRows(favorite!.id))[0]?.song.album?.coverUrl).toContain('ticket=old.');
    const changes: FoliaPlaylistsChange[] = [];
    const unsubscribe = subscribeFoliaPlaylists(change => changes.push(change));
    try {
        const repair = repairHaloFavoriteCovers();
        await requested;
        await writeFoliaPlaylists(async write => {
            const latest = (await readPlaylistRow(favorite!.id))!;
            const next = { ...song, id: 'two', name: 'new song', album: { ...song.album, coverUrl: undefined } };
            await appendEntryRows(write, latest, [{ key: 'online:kugou:two', song: next, addedAt: 2 }]);
        });
        const updatedAt = (await readPlaylistRow(favorite!.id))?.updatedAt;
        finish();
        await expect(repair).resolves.toBe(1);

        const rows = await readEntryRows(favorite!.id);
        expect(rows.map(row => row.key)).toEqual(['online:kugou:one', 'online:kugou:two']);
        expect(rows[0]?.song.album?.coverUrl).toContain('ticket=fresh.favorite');
        const row = await readPlaylistRow(favorite!.id);
        expect(row?.coverUrl).toContain('ticket=fresh.favorite');
        expect(row?.entryCount).toBe(2);
        expect(row?.updatedAt).toBe(updatedAt);
        expect(changes.map(change => change.coverOnly)).toEqual([undefined, true]);
    } finally {
        finish();
        unsubscribe();
    }
});
