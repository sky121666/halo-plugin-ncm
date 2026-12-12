// @vitest-environment jsdom
// AGPL-3.0 · Real Folia transactions and sync driver, with a revision-checked HTTP peer.
import 'fake-indexeddb/auto';
import { afterEach, expect, it, vi } from 'vitest';
import { enableHaloPrivacyScope, getActivePrivacyScope, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import {
    clearHaloCloudLibrary, getHaloLibrarySyncSnapshot as view, initHaloLibrarySyncDriver as boot,
    handleHaloLibrarySyncOwnerChange,
    noteShardForKey, resetHaloLibrarySyncForTests as reset, resolveHaloLibraryConflict,
    resumeHaloLibraryBackup, serializePlaylistEntriesForCloud, serializeScratchpadEntriesForCloud,
    serializeSongToLibraryTrack, triggerHaloLibrarySyncNow as sync,
    type LibraryTagDto, type LibraryPlaylistEntryDto, type LibraryNoteSongDto, type LibraryScratchpadEntryDto,
} from '../../../src/halo/haloLibrarySync';
import { foliaPlaylistsDatabase, syncFoliaPlaylistsDatabaseScope } from '../../../src/services/foliaPlaylist/foliaPlaylistDatabase';
import {
    appendEntryRows, createPlaylistRows, deletePlaylistRows, ensureFoliaPlaylistStorage, readEntryRows,
    readPlaylistRows, reorderPlaylistRows, resetFoliaPlaylistStorage, writeFoliaPlaylists,
} from '../../../src/services/foliaPlaylist/foliaPlaylistStorage';
import { songNotesDatabase, syncSongNotesDatabaseScope } from '../../../src/components/song-notes/songNotesDatabase';
import { emitSongNotesChange } from '../../../src/components/song-notes/songNotesService';
import { useScratchpadStore } from '../../../src/stores/useScratchpadStore';
import type { SongResult } from '../../../src/types';

function entry(i: number, title = `Track ${i}`) {
    const song: SongResult = {
        id: String(i), name: title, artists: [], album: { id: '0', name: 'Album' }, durationMs: 1000,
        sourceRef: { kind: 'online', providerId: 'netease', mediaId: String(i) },
    };
    return { key: `online:netease:${i}`, song, addedAt: i, pos: i, playlistId: 'favorites' };
}

const tracks = (...ids: number[]) => serializePlaylistEntriesForCloud(ids.map(i => entry(i)));
const favorite = async () => (await readPlaylistRows()).find(p => p.isFavorite)!;
const keys = async () => (await readEntryRows((await favorite()).id)).map(e => e.key);
const add = async (i: number, n = 1, title?: string) => {
    const row = await favorite();
    await writeFoliaPlaylists(w => appendEntryRows(w, row, Array.from({ length: n }, (_, j) => entry(i + j, title))));
};
const create = (id: string) => writeFoliaPlaylists(w => createPlaylistRows(w, {
    id, name: id, createdAt: 1, updatedAt: 1, entries: [entry(22)],
}));

const shard = noteShardForKey(entry(7).key);
const tag = { key: 'remote', name: 'Remote', order: 2, createdAt: 1 };
const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status });

function peer() {
    const state = {
        manifest: 0, cleared: false as boolean | undefined, maxPlaylists: 50, limit: 500,
        playlists: new Map<string, { revision: number; entries: LibraryPlaylistEntryDto[]; rank: number }>(),
        tags: [] as LibraryTagDto[], scratchpad: [] as LibraryScratchpadEntryDto[], scratchRev: 0,
        notes: [] as LibraryNoteSongDto[], notesRev: 0,
        beforeWrite: undefined as undefined | ((path: string) => Promise<void>),
        puts: [] as { path: string; expectedRevision: number; body: Record<string, unknown> }[],
    };
    const setPlaylist = (id: string, entries: LibraryPlaylistEntryDto[], rank = 0) => {
        state.playlists.set(id, { revision: (state.playlists.get(id)?.revision ?? 0) + 1, entries, rank });
        state.manifest++;
    };
    const wipe = () => {
        state.playlists.clear();
        state.tags = [];
        state.scratchpad = [];
        state.scratchRev = 0;
        state.notes = [];
        state.notesRev = 0;
        if (state.cleared === undefined) state.manifest = 0;
        else {
            state.cleared = true;
            state.manifest++;
        }
    };
    const handle = async (url: string, options: RequestInit) => {
        const path = String(url).split('/library/')[1];
        const body = options.body ? JSON.parse(String(options.body)) : null;
        if (path === 'status/me') return json({
            enabled: true, allowed: true, cleared: state.cleared, maxPlaylists: state.maxPlaylists,
            maxTracksPerPlaylist: state.limit, maxBytes: 1048576, usedBytes: 0, playlistCount: state.playlists.size,
            manifestRevision: state.manifest, scratchpadRevision: state.scratchRev, notesRevisions: { [shard]: state.notesRev },
        });
        const conflict = () => json({ error: 'conflict' }, 409);
        if (options.method === 'PUT') {
            state.puts.push({ path, body, expectedRevision: body.expectedRevision });
            await state.beforeWrite?.(path);
            if (state.cleared && !body.resumeAfterClear) return conflict();
        }
        if (path === 'manifest/doc') {
            if (options.method === 'DELETE') {
                wipe();
                return json({ deleted: true, manifestRevision: state.manifest });
            }
            if (body) {
                if (body.expectedRevision !== state.manifest) return conflict();
                if (body.resumeAfterClear) state.cleared = false;
                state.tags = body.tags;
                const next: typeof state.playlists = new Map();
                for (const meta of body.playlists) {
                    const doc = state.playlists.get(meta.id);
                    if (doc) next.set(meta.id, { ...doc, rank: meta.rank });
                }
                state.playlists = next;
                state.manifest++;
            }
            return json({ revision: state.manifest, tags: state.tags, playlists: Array.from(state.playlists, ([id, doc]) => ({
                id, name: id, isFavorite: id === 'favorites', rank: doc.rank, revision: doc.revision,
                trackCount: doc.entries.length, createdAt: 1, updatedAt: 1,
            })) });
        }
        if (path?.startsWith('playlists/')) {
            const id = path.split('/')[1];
            if (options.method === 'DELETE') {
                state.playlists.delete(id);
                return json({ deleted: true, manifestRevision: ++state.manifest });
            }
            if (body) {
                if (body.expectedRevision !== (state.playlists.get(id)?.revision ?? 0)) return conflict();
                setPlaylist(id, body.entries, body.rank);
            }
            return json({ id, name: id, isFavorite: id === 'favorites', ...state.playlists.get(id), manifestRevision: state.manifest });
        }
        if (path === 'scratchpad/doc') {
            if (body) {
                if (body.expectedRevision !== state.scratchRev) return conflict();
                state.scratchpad = body.entries;
                state.scratchRev++;
                state.manifest++;
            }
            return json({ revision: state.scratchRev, entries: state.scratchpad });
        }
        if (path === `notes/${shard}/doc`) {
            if (body) {
                if (body.expectedRevision !== state.notesRev) return conflict();
                state.notes = body.songs;
                state.notesRev++;
                state.manifest++;
            }
            return json({ revision: state.notesRev, songs: state.notes });
        }
        throw new Error(`Unexpected request ${url}`);
    };
    vi.stubGlobal('fetch', handle);
    return { state, handle, setPlaylist, wipe, cloudKeys: () => state.playlists.get('favorites')?.entries.map(t => t.key) };
}

let serial = 0;
async function fixture(count = 1) {
    reset();
    window.localStorage.clear();
    const owner = `audit-${++serial}`;
    enableHaloPrivacyScope(true);
    document.body.innerHTML = `<script id="halo-music-config" type="application/json">${JSON.stringify({ authenticated: true, ownerKey: owner })}</script>`;
    setActivePrivacyScope(owner, {});
    syncFoliaPlaylistsDatabaseScope();
    syncSongNotesDatabaseScope();
    await resetFoliaPlaylistStorage({ keepData: true });
    await ensureFoliaPlaylistStorage();
    useScratchpadStore.setState({ entries: [] });
    if (count) await add(1, count);
    return peer();
}

afterEach(async () => {
    reset();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    await foliaPlaylistsDatabase.delete();
    await songNotesDatabase().delete();
});

it('does not replace an unread manifest after a playlist PUT and preserves remote headers and tags during reorder', async () => {
    const { state, setPlaylist } = await fixture();
    await boot();
    state.puts.length = 0;
    state.beforeWrite = async () => {
        state.beforeWrite = undefined;
        setPlaylist('other', tracks(9), 5);
        state.tags = [tag];
    };
    await add(2);
    await sync();
    expect(state.puts.map(p => p.path)).toEqual(['playlists/favorites/doc']);
    reset();
    await boot();
    expect((await readEntryRows('other')).map(e => e.key)).toEqual([entry(9).key]);
    await writeFoliaPlaylists(async w => reorderPlaylistRows(w, ['other', (await favorite()).id]));
    setPlaylist('new', tracks(3), 8);
    state.tags.push({ ...tag, key: 'new', name: 'New' });
    const revision = state.manifest;
    await sync();
    expect(state.puts.at(-1)).toMatchObject({ path: 'manifest/doc', expectedRevision: revision });
    expect([...state.playlists.keys()].sort()).toEqual(['favorites', 'new', 'other']);
    expect(state.tags.map(t => t.key)).toEqual(['remote', 'new']);
    expect(state.playlists.get('other')?.rank).toBe(0);
    await writeFoliaPlaylists(w => deletePlaylistRows(w, 'other'));
    await sync();
    expect([...state.playlists.keys()].sort()).toEqual(['favorites', 'new']);
});

it('restores dirty revisions before a pull and explicitly merges both devices after a refresh', async () => {
    const { setPlaylist, cloudKeys } = await fixture();
    await boot();
    await add(2);
    setPlaylist('favorites', tracks(1, 3));
    reset();
    await boot();
    expect(view().status).toBe('conflict');
    expect(await keys()).toEqual([entry(1).key, entry(2).key]);
    expect(cloudKeys()).toEqual([entry(1).key, entry(3).key]);
    await resolveHaloLibraryConflict();
    expect(view().status).toBe('synced');
    expect(cloudKeys()).toEqual([entry(1).key, entry(2).key, entry(3).key]);
    expect(await keys()).toEqual(cloudKeys());
});

it('keeps a pending playlist when another device deletes it', async () => {
    const { state } = await fixture();
    await create('mine');
    await boot();
    const list = (await readPlaylistRows()).find(r => r.id === 'mine')!;
    await writeFoliaPlaylists(w => appendEntryRows(w, list, [entry(23)]));
    state.playlists.delete('mine');
    state.manifest++;
    await sync();
    expect(view().status).toBe('conflict');
    expect(await readEntryRows('mine')).toHaveLength(2);
    await resolveHaloLibraryConflict();
    expect(state.playlists.get('mine')?.entries).toHaveLength(2);
});

it('keeps comments with colliding IDs and scratchpad entries through a 409, reload and merge', async () => {
    const { state } = await fixture();
    await boot();
    const { key, song } = entry(7);
    const db = songNotesDatabase();
    await db.songs.put({ key, song, tags: [], tagAddedAt: {}, commentCount: 1, timedCount: 0, updatedAt: 1 });
    await db.comments.put({ id: 'same', songKey: key, text: 'local', createdAt: 1 });
    emitSongNotesChange([key]);
    useScratchpadStore.setState({ entries: [entry(4)] });
    state.beforeWrite = async () => {
        state.beforeWrite = undefined;
        state.scratchpad = serializeScratchpadEntriesForCloud([entry(5)]);
        state.scratchRev++;
        state.notes = [{ key, track: serializeSongToLibraryTrack(key, song)!, tags: [], tagAddedAt: {}, updatedAt: 1,
            comments: [{ id: 'same', text: 'remote', createdAt: 1 }] }];
        state.notesRev++;
        state.manifest++;
    };
    await sync();
    expect(view().status).toBe('conflict');
    reset();
    await boot();
    expect(view().status).toBe('conflict');
    expect((await db.comments.get('same'))?.text).toBe('local');
    expect(useScratchpadStore.getState().entries.map(e => e.key)).toEqual([entry(4).key]);
    await resolveHaloLibraryConflict();
    expect(view().status).toBe('synced');
    expect(state.notes[0].comments.map(c => c.text).sort()).toEqual(['local', 'remote']);
    expect(state.scratchpad.map(e => e.key)).toEqual([entry(4).key, entry(5).key]);
});

it('replays an edit before debounce, then an offline edit on the online event', async () => {
    const { cloudKeys } = await fixture();
    await boot();
    await add(2);
    expect(view().status).toBe('pending');
    reset();
    await boot();
    expect(cloudKeys()).toHaveLength(2);
    const online = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    reset();
    await boot();
    await add(3);
    reset();
    await boot();
    expect(view().status).toBe('offline');
    online.mockReturnValue(true);
    window.dispatchEvent(new Event('online'));
    await vi.waitFor(() => expect(view().status).toBe('synced'));
    expect(cloudKeys()).toHaveLength(3);
});

it('acknowledges only the version submitted when a second edit arrives in flight', async () => {
    const { state, cloudKeys } = await fixture();
    await boot();
    await add(2);
    state.beforeWrite = async () => {
        state.beforeWrite = undefined;
        await add(3);
    };
    await sync();
    expect(view().status).toBe('pending');
    expect(cloudKeys()).toHaveLength(2);
    reset();
    await boot();
    expect(cloudKeys()).toHaveLength(3);
    expect(state.puts.map(p => p.expectedRevision)).toEqual([0, 1, 2]);
});

it('keeps pending edits and their bases private across owner switches', async () => {
    const alice = await fixture();
    const owner = getActivePrivacyScope().ownerKey;
    await boot();
    await add(2);
    const select = async (name: string) => {
        setActivePrivacyScope(name, {});
        syncFoliaPlaylistsDatabaseScope();
        syncSongNotesDatabaseScope();
        await resetFoliaPlaylistStorage({ keepData: true });
        await handleHaloLibrarySyncOwnerChange(name);
    };
    const bob = peer();
    await select('audit-bob');
    expect(bob.state.puts).toHaveLength(0);
    expect(await keys()).toEqual([]);
    await add(8);
    await sync();
    expect(bob.cloudKeys()).toEqual([entry(8).key]);
    await foliaPlaylistsDatabase.delete();
    await songNotesDatabase().delete();
    vi.stubGlobal('fetch', alice.handle);
    await select(owner);
    expect(alice.state.puts.map(p => p.expectedRevision)).toEqual([0, 1]);
    expect(alice.cloudKeys()).toEqual([entry(1).key, entry(2).key]);
});

it('retries only unacknowledged documents after an interrupted first backup', async () => {
    const { state } = await fixture();
    useScratchpadStore.setState({ entries: [entry(3)] });
    state.beforeWrite = async path => {
        if (path === 'scratchpad/doc') throw new Error('offline');
    };
    await boot();
    expect(view().status).toBe('error');
    state.beforeWrite = undefined;
    state.puts.length = 0;
    reset();
    await boot();
    expect(state.puts.map(p => p.path)).toEqual(['scratchpad/doc']);
    expect(state.scratchpad.map(e => e.key)).toEqual([entry(3).key]);
    expect(view().status).toBe('synced');
});

it('does not overwrite a manifest updated between GET and PUT, including new tags', async () => {
    const { state, setPlaylist } = await fixture();
    await create('mine');
    await boot();
    await writeFoliaPlaylists(async w => reorderPlaylistRows(w, ['mine', (await favorite()).id]));
    state.beforeWrite = async () => {
        state.beforeWrite = undefined;
        setPlaylist('theirs', tracks(90), 9);
        state.tags = [tag];
    };
    await sync();
    expect(view().status).toBe('conflict');
    reset();
    await boot();
    expect(state.tags).toEqual([tag]);
    expect(state.playlists.get('theirs')?.entries).toEqual(tracks(90));
    expect(state.playlists.get('mine')?.rank).toBe(0);
    expect(view().status).toBe('synced');
});

it.each([499, 500, 501])('checks %i synchronizable tracks without truncation', async count => {
    const { state, cloudKeys } = await fixture(count);
    await boot();
    expect(await keys()).toHaveLength(count);
    if (count > 500) {
        expect(view().status).toBe('error');
        expect(view().message).toContain('501');
        expect(state.puts).toHaveLength(0);
    } else {
        expect(view().status).toBe('synced');
        expect(cloudKeys()).toHaveLength(count);
    }
});

it('rechecks a lowered limit and retries the unchanged pending work after quota increases', async () => {
    const { state, cloudKeys } = await fixture(2);
    await boot();
    state.limit = 1;
    await add(3);
    await sync();
    expect(view().status).toBe('error');
    expect(cloudKeys()).toHaveLength(2);
    state.limit = 3;
    reset();
    await boot();
    expect(cloudKeys()).toHaveLength(3);
});

it('checks playlist count before the first write', async () => {
    const { state } = await fixture();
    await create('first');
    state.maxPlaylists = 1;
    await boot();
    expect(view().message).toContain('歌单共 2');
    expect(state.puts).toHaveLength(0);
});

it('preflights actual UTF-8 bytes before the first write', async () => {
    const { state } = await fixture(0);
    await create('first');
    await add(1, 300, '歌'.repeat(160));
    await boot();
    const payload = JSON.stringify(serializePlaylistEntriesForCloud(await readEntryRows((await favorite()).id)));
    expect(payload.length).toBeLessThan(204800);
    expect(new TextEncoder().encode(payload).length).toBeGreaterThan(204800);
    expect(view().message).toContain('200 KiB');
    expect(state.puts).toHaveLength(0);
});

it.each(['local', 'remote', 'legacy'])('pauses on %s clear until explicit resume and includes edits while paused', async mode => {
    const { state, cloudKeys, wipe } = await fixture(3);
    if (mode === 'legacy') state.cleared = undefined;
    await boot();
    state.puts.length = 0;
    await add(4);
    if (mode === 'local') {
        await clearHaloCloudLibrary();
        expect(view().manifestRevision).toBe(state.manifest);
    } else wipe();
    const revision = state.manifest;
    reset();
    await boot();
    expect(view().status).toBe('cleared');
    await add(5);
    await sync();
    expect(await keys()).toHaveLength(5);
    expect(state.puts).toHaveLength(0);
    await resumeHaloLibraryBackup();
    if (mode !== 'legacy') {
        expect(state.puts[0].path).toBe('manifest/doc');
        expect(state.puts[0].body).toEqual({ expectedRevision: revision, resumeAfterClear: true, playlists: [], tags: [] });
    }
    expect(view().status).toBe('synced');
    expect(cloudKeys()).toHaveLength(5);
});

it('keeps a second device paused when the remote library has already been restored', async () => {
    const { state, cloudKeys, setPlaylist } = await fixture(1);
    await boot();
    await clearHaloCloudLibrary();
    state.cleared = false;
    setPlaylist('favorites', serializePlaylistEntriesForCloud([entry(2)]));
    state.puts.length = 0;
    reset();
    await boot();
    expect(view().status).toBe('cleared');
    expect(view().message).toContain('站点已有备份');
    expect(state.puts).toHaveLength(0);
    await resumeHaloLibraryBackup();
    expect(state.puts.some(put => put.body.resumeAfterClear)).toBe(false);
    expect(cloudKeys()).toEqual(['online:netease:1', 'online:netease:2']);
});
