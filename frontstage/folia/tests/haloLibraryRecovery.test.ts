// @vitest-environment jsdom
// AGPL-3.0 · Real Folia transactions and sync driver, with a revision-checked HTTP peer.
import 'fake-indexeddb/auto';
import { afterEach, expect, it, vi } from 'vitest';
import { enableHaloPrivacyScope, getActivePrivacyScope, getScopedLocalStorageKey, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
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
import { LibraryJournal } from '../../../src/halo/haloLibraryJournal';
import { useScratchpadStore, SCRATCHPAD_STORAGE_KEY } from '../../../src/stores/useScratchpadStore';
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
        manifest: 0, generation: 0, clearing: false, cleared: false as boolean | undefined, maxPlaylists: 50, limit: 500,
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
            state.generation++;
            state.cleared = true;
            state.manifest++;
        }
    };
    const handle = async (url: string, options: RequestInit) => {
        const path = String(url).split('/library/')[1];
        const body = options.body ? JSON.parse(String(options.body)) : null;
        if (path === 'status/me') return json({
            enabled: true, allowed: true, generation: state.generation, clearing: state.clearing, cleared: state.cleared, maxPlaylists: state.maxPlaylists,
            maxTracksPerPlaylist: state.limit, maxBytes: 1048576, usedBytes: 0, playlistCount: state.playlists.size,
            manifestRevision: state.manifest, scratchpadRevision: state.scratchRev, notesRevisions: { [shard]: state.notesRev },
        });
        const deletionRevision = new Headers(options.headers).get('X-Music-Expected-Revision');
        const conflict = () => json({ error: 'conflict' }, 409);
        if (options.method === 'PUT') {
            state.puts.push({ path, body, expectedRevision: body.expectedRevision });
            await state.beforeWrite?.(path);
            if (path !== 'manifest/doc' && body.expectedGeneration !== state.generation) return conflict();
            if (state.cleared && !body.resumeAfterClear) return conflict();
        }
        if (path === 'manifest/doc') {
            if (options.method === 'DELETE') {
                if (deletionRevision !== String(state.manifest)) return conflict();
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
            return json({ revision: state.manifest, generation: state.generation, tags: state.tags, playlists: Array.from(state.playlists, ([id, doc]) => ({
                id, name: id, isFavorite: id === 'favorites', rank: doc.rank, revision: doc.revision,
                trackCount: doc.entries.length, createdAt: 1, updatedAt: 1,
            })) });
        }
        if (path?.startsWith('playlists/')) {
            const id = path.split('/')[1];
            if (options.method === 'DELETE') {
                if (deletionRevision !== String(state.playlists.get(id)?.revision)) return conflict();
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

async function selectOwner(name: string) {
    setActivePrivacyScope(name, {});
    syncFoliaPlaylistsDatabaseScope();
    syncSongNotesDatabaseScope();
    await resetFoliaPlaylistStorage({ keepData: true });
    await handleHaloLibrarySyncOwnerChange(name);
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
    expect(view().conflict).toMatchObject({
        localCount: 2, remoteCount: 2, localOnly: ['Track 2'], remoteOnly: ['Track 3'], more: false,
    });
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
    const bob = peer();
    await selectOwner('audit-bob');
    expect(bob.state.puts).toHaveLength(0);
    expect(await keys()).toEqual([]);
    await add(8);
    await sync();
    expect(bob.cloudKeys()).toEqual([entry(8).key]);
    await foliaPlaylistsDatabase.delete();
    await songNotesDatabase().delete();
    vi.stubGlobal('fetch', alice.handle);
    await selectOwner(owner);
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
        expect(view().quota).toMatchObject({ count: 501, limit: 500, playlistId: (await favorite()).id });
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

it.each([true, false])('pauses after missing a full clear and restore cycle, pending=%s', async dirty => {
    const { state, wipe, setPlaylist, cloudKeys } = await fixture();
    await boot();
    if (dirty) await add(2);
    wipe();
    state.cleared = false;
    setPlaylist('favorites', tracks(3));
    state.puts.length = 0;
    reset();
    await boot();
    expect(view().status).toBe('cleared');
    expect(cloudKeys()).toEqual([entry(3).key]);
    if (!dirty) await add(2);
    await sync();
    expect(state.puts).toHaveLength(0);
    expect(await keys()).toEqual([entry(1).key, entry(2).key]);
    await resumeHaloLibraryBackup();
    expect(view().status).toBe('synced');
    expect(state.puts[0].body.expectedGeneration).toBe(1);
    expect(cloudKeys()).toEqual([entry(1).key, entry(2).key, entry(3).key]);
});

it('recognizes a generation change even after submitting the old revision', async () => {
    const { state, wipe, setPlaylist, cloudKeys } = await fixture();
    await boot();
    await add(2);
    state.beforeWrite = async () => {
        wipe();
        state.cleared = false;
        setPlaylist('favorites', tracks(4));
    };
    await sync();
    expect(view().status).toBe('cleared');
    expect(cloudKeys()).toEqual([entry(4).key]);
    expect(await keys()).toEqual([entry(1).key, entry(2).key]);
});

it('cannot clear an edit made while the confirmation was open', async () => {
    const { state, setPlaylist, cloudKeys } = await fixture();
    await boot();
    const old = view().manifestRevision;
    setPlaylist('favorites', tracks(7));
    await clearHaloCloudLibrary(old);
    expect(view().status).toBe('error');
    expect(view().message).toContain('重新确认');
    expect(view().manifestRevision).toBe(state.manifest);
    expect(cloudKeys()).toEqual([entry(7).key]);
    await clearHaloCloudLibrary(view().manifestRevision);
    expect(view().status).toBe('cleared');
    expect(state.cleared).toBe(true);
});

it('offers a retry after interrupted cleanup without uploading pending edits', async () => {
    const { state } = await fixture();
    await boot();
    await add(2);
    state.puts.length = 0;
    state.clearing = true;
    await sync();
    expect(view().status).toBe('error');
    expect(view().message).toContain('清空尚未完成');
    expect(state.puts).toHaveLength(0);
});

it('requires an updated preview if the cloud playlist changed during confirmation', async () => {
    const { setPlaylist, cloudKeys } = await fixture();
    await boot();
    await add(2);
    setPlaylist('favorites', tracks(1, 3));
    await sync();
    expect(view().conflict?.remoteOnly).toEqual(['Track 3']);
    setPlaylist('favorites', tracks(1, 4));
    await resolveHaloLibraryConflict();
    expect(view().conflict?.remoteOnly).toEqual(['Track 4']);
    expect(cloudKeys()).toEqual([entry(1).key, entry(4).key]);
    await resolveHaloLibraryConflict();
    expect(cloudKeys()).toEqual([entry(1).key, entry(2).key, entry(4).key]);
});

it('uploads the other tab’s current scratchpad instead of the empty in-memory store', async () => {
    const { state } = await fixture();
    await boot();
    const owner = getActivePrivacyScope().ownerKey;
    localStorage.setItem(getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, owner), JSON.stringify({
        version: 1, entries: [entry(42)],
    }));
    new LibraryJournal(owner).mark(['scratchpad']);
    expect(useScratchpadStore.getState().entries).toHaveLength(0);
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(42).key]);
    expect(new LibraryJournal(owner).pending.size).toBe(0);
});

const scratchKeys = () => useScratchpadStore.getState().entries.map(item => item.key);
const scratchStorageKey = () => getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY);
const savedScratchKeys = () => JSON.parse(localStorage.getItem(scratchStorageKey())!).entries.map((item: { key: string }) => item.key);

// Simulate the other page between this page's reads, before its storage event is delivered.
function editOtherScratchpad(state: ReturnType<typeof peer>['state'], ids: number[], uploaded = true) {
    const other = new LibraryJournal(getActivePrivacyScope().ownerKey);
    const entries = ids.map(id => entry(id));
    other.mark(['scratchpad']);
    localStorage.setItem(scratchStorageKey(), JSON.stringify({ version: 1, entries }));
    if (uploaded) {
        state.scratchpad = serializeScratchpadEntriesForCloud(entries);
        other.revisions.scratchpadRevision = ++state.scratchRev;
        state.manifest++;
        other.acknowledge(new Map(other.pending), 'scratchpad');
    }
}

it('edits the acknowledged scratchpad even before the other page’s storage event arrives', async () => {
    const { state } = await fixture(0);
    await boot();
    editOtherScratchpad(state, [1]);
    expect(new LibraryJournal(getActivePrivacyScope().ownerKey).pending.size).toBe(0);
    useScratchpadStore.getState().add([entry(2).song]);
    expect(savedScratchKeys()).toEqual([entry(1).key, entry(2).key]);
    await sync();
    expect(state.puts.at(-1)?.expectedRevision).toBe(1);
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(1).key, entry(2).key]);

    // A removed 1 and added 3. B only meant to remove 2.
    editOtherScratchpad(state, [2, 3]);
    useScratchpadStore.getState().remove([entry(2).key]);
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(3).key]);
    expect(savedScratchKeys()).toEqual([entry(3).key]);
    editOtherScratchpad(state, []);
    useScratchpadStore.getState().add([entry(4).song]);
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(4).key]);
    useScratchpadStore.getState().clear();
    await sync();
    expect(state.scratchpad).toEqual([]);
});

it('preserves offline scratchpad edits, including changes made while uploading', async () => {
    const { state } = await fixture(0);
    await boot();
    const online = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    editOtherScratchpad(state, [1], false);
    useScratchpadStore.getState().add([entry(2).song]);
    expect(savedScratchKeys()).toEqual([entry(1).key, entry(2).key]);
    await sync();
    expect(view().status).toBe('offline');
    online.mockReturnValue(true);
    state.beforeWrite = async () => {
        state.beforeWrite = undefined;
        useScratchpadStore.getState().remove([entry(1).key]);
    };
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(1).key, entry(2).key]);
    expect(view().status).toBe('pending');
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(2).key]);
    expect(scratchKeys()).toEqual(savedScratchKeys());
});

it('checks duplicates and reorders against the current list before publishing work to other tabs', async () => {
    const { state } = await fixture(0);
    await boot();
    const store = useScratchpadStore.getState();
    editOtherScratchpad(state, [1, 2]);
    expect(store.add([entry(2).song])).toMatchObject({ added: 0, duplicates: 1 });
    expect(new LibraryJournal(getActivePrivacyScope().ownerKey).pending.size).toBe(0);
    editOtherScratchpad(state, [2, 3]);
    const writes = vi.spyOn(localStorage, 'setItem');
    store.move('online:netease', [entry(3).key], 0);
    expect(savedScratchKeys()).toEqual([entry(3).key, entry(2).key]);
    const keys = writes.mock.calls.map(([key]) => key);
    expect(keys.indexOf(scratchStorageKey())).toBeGreaterThanOrEqual(0);
    expect(keys.findIndex(key => key.includes('::work::'))).toBeGreaterThan(keys.indexOf(scratchStorageKey()));
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual(savedScratchKeys());
    // A second tab can return to the exact bytes this page read before its last action.
    editOtherScratchpad(state, [2, 3]);
    store.add([entry(4).song]);
    expect(savedScratchKeys()).toEqual([entry(2).key, entry(3).key, entry(4).key]);
});

it('reads a scratchpad edit discovered during a manifest pull before acknowledging it', async () => {
    const { state, handle, setPlaylist } = await fixture(0);
    await boot();
    setPlaylist('road', tracks(4));
    vi.stubGlobal('fetch', (url: string, options: RequestInit) => {
        if (String(url).endsWith('/library/manifest/doc')) editOtherScratchpad(state, [5], false);
        return handle(url, options);
    });
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(5).key]);
    expect(new LibraryJournal(getActivePrivacyScope().ownerKey).pending.size).toBe(0);
});

it('does not mistake a following tab’s write for its own saved list', async () => {
    const { state } = await fixture(0);
    await boot();
    const save = localStorage.setItem.bind(localStorage);
    vi.spyOn(localStorage, 'setItem').mockImplementationOnce((key, value) => {
        save(key, value);
        editOtherScratchpad(state, [1, 2], false);
    });
    const store = useScratchpadStore.getState();
    store.add([entry(1).song]);
    store.add([entry(3).song]);
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(1).key, entry(2).key, entry(3).key]);
});

it('keeps an unsaved local addition for the next edit without announcing stale work', async () => {
    const { state } = await fixture(0);
    await boot();
    vi.spyOn(console, 'warn').mockImplementation(() => {});
    vi.spyOn(localStorage, 'setItem').mockImplementationOnce(() => { throw new Error('quota'); });
    const store = useScratchpadStore.getState();
    expect(store.add([entry(1).song]).unsaved).toBe(true);
    expect(view().status).toBe('error');
    expect(new LibraryJournal(getActivePrivacyScope().ownerKey).pending.size).toBe(0);
    store.add([entry(2).song]);
    await sync();
    expect(state.scratchpad.map(item => item.key)).toEqual([entry(1).key, entry(2).key]);
});

it.each([false, true])('keeps an offline scratchpad private across account changes, corrupt destination=%s', async corrupt => {
    const alice = await fixture(0);
    await boot();
    const owner = getActivePrivacyScope().ownerKey;
    useScratchpadStore.getState().add([entry(1).song]);
    const online = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    await sync();
    expect(view().status).toBe('offline');
    const bob = peer();
    const bobKey = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, 'bob-scratch');
    if (corrupt) localStorage.setItem(bobKey, 'bad data');
    await selectOwner('bob-scratch');
    expect(scratchKeys()).toEqual([]);
    expect(bob.state.puts).toHaveLength(0);
    const result = useScratchpadStore.getState().add([entry(2).song]);
    online.mockReturnValue(true);
    if (corrupt) {
        expect(result.unsaved).toBe(true);
        expect(localStorage.getItem(bobKey)).toBe('bad data');
    } else {
        await sync();
        expect(bob.state.scratchpad.map(item => item.key)).toEqual([entry(2).key]);
    }
    await foliaPlaylistsDatabase.delete();
    await songNotesDatabase().delete();
    vi.stubGlobal('fetch', alice.handle);
    await selectOwner(owner);
    expect(scratchKeys()).toEqual([entry(1).key]);
    expect(alice.state.scratchpad.map(item => item.key)).toEqual([entry(1).key]);
});

it('reflects only current-owner scratchpad events without echoing them or applying delayed values', async () => {
    const { state } = await fixture(0);
    await boot();
    editOtherScratchpad(state, [1]);
    const key = scratchStorageKey();
    const old = localStorage.getItem(key);
    window.dispatchEvent(new StorageEvent('storage', { key, newValue: old }));
    expect(scratchKeys()).toEqual([entry(1).key]);
    useScratchpadStore.getState().add([entry(2).song]);
    window.dispatchEvent(new StorageEvent('storage', { key, newValue: old }));
    await sync();
    expect(scratchKeys()).toEqual([entry(1).key, entry(2).key]);
    editOtherScratchpad(state, []);
    window.dispatchEvent(new StorageEvent('storage', { key, newValue: old }));
    expect(scratchKeys()).toEqual([]);
    expect(new LibraryJournal(getActivePrivacyScope().ownerKey).pending.size).toBe(0);
    const foreign = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, 'other-owner');
    localStorage.setItem(foreign, old!);
    window.dispatchEvent(new StorageEvent('storage', { key: foreign, newValue: old }));
    expect(scratchKeys()).toEqual([]);
});

it('reviews all overlapping playlists, changed song notes and scratchpad entries before merging', async () => {
    const { state, setPlaylist } = await fixture();
    await create('road');
    await boot();
    state.puts.length = 0;
    await add(2);
    await writeFoliaPlaylists(w => deletePlaylistRows(w, 'road'));
    setPlaylist('favorites', tracks(1, 3));
    setPlaylist('road', tracks(22, 24));
    const { key, song } = entry(7);
    await songNotesDatabase().songs.put({ key, song, tags: ['home'], tagAddedAt: {}, commentCount: 0, timedCount: 0, updatedAt: 1 });
    emitSongNotesChange([key]);
    state.notes = [{ key, track: serializeSongToLibraryTrack(key, song)!, tags: ['away'], tagAddedAt: {}, updatedAt: 1, comments: [] }];
    state.notesRev++;
    useScratchpadStore.setState({ entries: [entry(4), entry(6)] });
    state.scratchpad = serializeScratchpadEntriesForCloud([entry(5), entry(6)]);
    state.scratchRev++;
    state.manifest++;
    await sync();
    expect(view().review?.playlists).toHaveLength(2);
    expect(view().review?.playlists.find(p => p.name === 'road')).toMatchObject({ deleted: 'local', remoteCount: 2 });
    expect(view().review).toMatchObject({ noteCount: 1, scratchpadCount: 2 });
    expect(state.puts).toHaveLength(0);
    expect(await readEntryRows('road')).toHaveLength(0);
    await resolveHaloLibraryConflict();
    expect(view().status).toBe('synced');
    expect(await readEntryRows('road')).toHaveLength(2);
});

it('rechecks local edits arriving in another tab after the conflict preview', async () => {
    const { setPlaylist, cloudKeys } = await fixture();
    await boot();
    await add(2);
    setPlaylist('favorites', tracks(1, 3));
    await sync();
    new LibraryJournal(getActivePrivacyScope().ownerKey).mark([`playlist:${(await favorite()).id}`]);
    await resolveHaloLibraryConflict();
    expect(view().status).toBe('conflict');
    expect(cloudKeys()).toEqual([entry(1).key, entry(3).key]);
    await resolveHaloLibraryConflict();
    expect(cloudKeys()).toHaveLength(3);
});

it('asks again when another device restores the backup during resume confirmation', async () => {
    const { state, cloudKeys, setPlaylist } = await fixture();
    await boot();
    await clearHaloCloudLibrary();
    expect(view().remoteRestored).toBe(false);
    state.cleared = false;
    setPlaylist('favorites', tracks(6));
    await resumeHaloLibraryBackup();
    expect(view()).toMatchObject({ status: 'cleared', remoteRestored: true });
    expect(cloudKeys()).toEqual([entry(6).key]);
    await resumeHaloLibraryBackup();
    expect(cloudKeys()).toEqual([entry(1).key, entry(6).key]);
});

it('stores the last successful sync per owner, preserving it through offline reload and clearing it on reset', async () => {
    const { handle } = await fixture();
    await boot();
    const at = view().lastSyncedAt;
    expect(at).toBeGreaterThan(0);
    expect(new LibraryJournal('different').lastSyncedAt).toBeUndefined();
    reset();
    vi.stubGlobal('fetch', async () => { throw new Error('offline'); });
    await boot();
    expect(view()).toMatchObject({ status: 'offline', lastSyncedAt: at });
    vi.stubGlobal('fetch', handle);
    await sync();
    await clearHaloCloudLibrary();
    expect(view().lastSyncedAt).toBeUndefined();
    expect(new LibraryJournal(getActivePrivacyScope().ownerKey).lastSyncedAt).toBeUndefined();
});

it('preserves sequential edits from two independent drivers sharing one browser profile', async () => {
    const { state } = await fixture(0);
    const owner = getActivePrivacyScope().ownerKey;
    await boot();
    // Keep this tab's imports alive and load a second set of Zustand stores and sync singletons.
    vi.resetModules();
    const scope = await import('../../../src/halo/haloPrivacyScope');
    scope.enableHaloPrivacyScope(true);
    scope.setActivePrivacyScope(owner, {});
    const other = await import('../../../src/halo/haloLibrarySync');
    const { useScratchpadStore: otherScratchpad } = await import('../../../src/stores/useScratchpadStore');
    const playlists = await import('../../../src/services/foliaPlaylist/foliaPlaylistDatabase');
    const notes = await import('../../../src/components/song-notes/songNotesDatabase');
    try {
        await other.initHaloLibrarySyncDriver();
        expect(other.getHaloLibrarySyncSnapshot().status).toBe('synced');
        otherScratchpad.getState().add([entry(1).song]);
        await other.triggerHaloLibrarySyncNow();
        expect(state.scratchpad.map(item => item.key)).toEqual([entry(1).key]);
        expect(scratchKeys()).toEqual([]);
        useScratchpadStore.getState().add([entry(2).song]);
        await sync();
        expect(state.scratchpad.map(item => item.key)).toEqual([entry(1).key, entry(2).key]);
        otherScratchpad.getState().remove([entry(1).key]);
        await other.triggerHaloLibrarySyncNow();
        useScratchpadStore.getState().add([entry(3).song]);
        await sync();
        expect(savedScratchKeys()).toEqual([entry(2).key, entry(3).key]);
        expect(state.scratchpad.map(item => item.key)).toEqual(savedScratchKeys());
        expect(state.puts.map(p => p.expectedRevision)).toEqual([0, 1, 2, 3]);
    } finally {
        other.resetHaloLibrarySyncForTests();
        playlists.foliaPlaylistsDatabase.close();
        notes.songNotesDatabase().close();
    }
});
