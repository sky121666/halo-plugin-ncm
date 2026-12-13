// @vitest-environment jsdom
// AGPL-3.0 · Personal library: notes-shard retry, shard isolation, merge and offline-reopen cases.
import 'fake-indexeddb/auto';
import { afterEach, expect, it, vi } from 'vitest';
import { enableHaloPrivacyScope, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import {
    getHaloLibrarySyncSnapshot as view, initHaloLibrarySyncDriver as boot,
    noteShardForKey, resetHaloLibrarySyncForTests as reset, resolveHaloLibraryConflict,
    serializePlaylistEntriesForCloud, serializeSongToLibraryTrack, triggerHaloLibrarySyncNow as sync,
    type LibraryNoteSongDto, type LibraryScratchpadEntryDto,
} from '../../../src/halo/haloLibrarySync';
import { foliaPlaylistsDatabase, syncFoliaPlaylistsDatabaseScope } from '../../../src/services/foliaPlaylist/foliaPlaylistDatabase';
import {
    appendEntryRows, ensureFoliaPlaylistStorage, readEntryRows,
    readPlaylistRows, resetFoliaPlaylistStorage, writeFoliaPlaylists,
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
const favorite = async () => (await readPlaylistRows()).find(p => p.isFavorite)!;
const keys = async () => (await readEntryRows((await favorite()).id)).map(e => e.key);
const add = async (i: number) => { const row = await favorite(); await writeFoliaPlaylists(w => appendEntryRows(w, row, [entry(i)])); };
const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status });

function peer() {
    const state = {
        manifest: 0, generation: 0, cleared: false as boolean | undefined, maxPlaylists: 50, limit: 500,
        playlists: new Map<string, { revision: number; entries: unknown[]; rank: number }>(),
        scratchpad: [] as LibraryScratchpadEntryDto[], scratchRev: 0,
        // The real backend stores each song in the shard of its key, never a foreign shard.
        notesByShard: new Map<number, { songs: LibraryNoteSongDto[]; revision: number }>(),
        beforeWrite: undefined as undefined | ((path: string) => Promise<void>),
        puts: [] as { path: string; expectedRevision: number; body: Record<string, unknown> }[],
    };
    const notesFor = (shard: number) => state.notesByShard.get(shard) ?? { songs: [] as LibraryNoteSongDto[], revision: 0 };
    const setNotes = (shard: number, songs: LibraryNoteSongDto[]) => {
        const prev = notesFor(shard);
        state.notesByShard.set(shard, { songs, revision: prev.revision + 1 });
        state.manifest++;
    };
    const setPlaylist = (id: string, entries: unknown[], rank = 0) => {
        state.playlists.set(id, { revision: (state.playlists.get(id)?.revision ?? 0) + 1, entries, rank });
        state.manifest++;
    };
    const handle = async (url: string, options: RequestInit) => {
        const path = String(url).split('/library/')[1];
        const body = options.body ? JSON.parse(String(options.body)) : null;
        if (path === 'status/me') {
            const notesRevisions: Record<string, number> = {};
            for (const [shard, doc] of state.notesByShard) notesRevisions[shard] = doc.revision;
            return json({
                enabled: true, allowed: true, generation: state.generation, cleared: state.cleared,
                maxPlaylists: state.maxPlaylists, maxTracksPerPlaylist: state.limit, maxBytes: 1048576,
                usedBytes: 0, playlistCount: state.playlists.size, manifestRevision: state.manifest,
                scratchpadRevision: state.scratchRev, notesRevisions,
            });
        }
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
                state.playlists.clear(); state.scratchpad = []; state.scratchRev = 0;
                state.notesByShard.clear(); state.generation++; state.cleared = true; state.manifest++;
                return json({ deleted: true, manifestRevision: state.manifest });
            }
            if (body) { if (body.expectedRevision !== state.manifest) return conflict(); state.manifest++; }
            return json({ revision: state.manifest, generation: state.generation, tags: [], playlists: [] });
        }
        if (path?.startsWith('playlists/')) {
            const id = path.split('/')[1];
            if (body) { if (body.expectedRevision !== (state.playlists.get(id)?.revision ?? 0)) return conflict(); setPlaylist(id, body.entries, body.rank); }
            return json({ id, name: id, isFavorite: id === 'favorites', ...state.playlists.get(id), manifestRevision: state.manifest });
        }
        if (path === 'scratchpad/doc') {
            if (body) { if (body.expectedRevision !== state.scratchRev) return conflict(); state.scratchpad = body.entries; state.scratchRev++; state.manifest++; }
            return json({ revision: state.scratchRev, entries: state.scratchpad });
        }
        if (path?.startsWith('notes/') && path.endsWith('/doc')) {
            const shard = Number(path.split('/')[1]);
            const doc = notesFor(shard);
            if (body) { if (body.expectedRevision !== doc.revision) return conflict(); setNotes(shard, body.songs); }
            return json({ revision: notesFor(shard).revision, songs: notesFor(shard).songs });
        }
        throw new Error(`Unexpected request ${url}`);
    };
    vi.stubGlobal('fetch', handle);
    return { state, setPlaylist, notesFor, setNotes };
}

let serial = 0;
async function fixture(count = 1) {
    reset();
    window.localStorage.clear();
    const owner = `qa-${++serial}`;
    enableHaloPrivacyScope(true);
    document.body.innerHTML = `<script id="halo-music-config" type="application/json">${JSON.stringify({ authenticated: true, ownerKey: owner })}</script>`;
    setActivePrivacyScope(owner, {});
    syncFoliaPlaylistsDatabaseScope();
    syncSongNotesDatabaseScope();
    await resetFoliaPlaylistStorage({ keepData: true });
    await ensureFoliaPlaylistStorage();
    useScratchpadStore.setState({ entries: [] });
    if (count) { const row = await favorite(); await writeFoliaPlaylists(w => appendEntryRows(w, row, Array.from({ length: count }, (_, j) => entry(1 + j)))); }
    return peer();
}

afterEach(async () => {
    reset();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    await foliaPlaylistsDatabase.delete();
    await songNotesDatabase().delete();
});

const noteKey = entry(7).key;

async function putLocalNote(tags: string[], commentText = 'local comment') {
    const { song } = entry(7);
    const db = songNotesDatabase();
    await db.songs.put({ key: noteKey, song, tags, tagAddedAt: {}, commentCount: 1, timedCount: 0, updatedAt: 1 });
    await db.comments.put({ id: 'c1', songKey: noteKey, text: commentText, createdAt: 1 });
    emitSongNotesChange([noteKey]);
}

it('QA-LIB-01 retries only the failed notes shard after an offline reload, without duplicating tags', async () => {
    const { state, notesFor } = await fixture();
    await putLocalNote(['home']);
    const shard = noteShardForKey(noteKey);
    state.beforeWrite = async path => { if (path === `notes/${shard}/doc`) throw new Error('offline'); };
    await boot();
    expect(view().status).toBe('error');
    expect(state.puts.some(p => p.path.startsWith('notes/'))).toBe(true);
    state.beforeWrite = undefined;
    state.puts.length = 0;
    reset();
    await boot();
    expect(view().status).toBe('synced');
    expect(state.puts.filter(p => p.path.startsWith('notes/'))).toHaveLength(1);
    expect(notesFor(shard).songs[0]?.tags).toEqual(['home']);
});

it('QA-LIB-02 keeps local and remote edits on different note shards without a conflict', async () => {
    const { setNotes, notesFor } = await fixture();
    await boot();
    const shardA = noteShardForKey(noteKey);
    let remoteKey = entry(11).key;
    let shardB = noteShardForKey(remoteKey);
    if (shardB === shardA) {
        for (let i = 12; i < 40; i++) {
            const k = entry(i).key;
            if (noteShardForKey(k) !== shardA) { remoteKey = k; shardB = noteShardForKey(k); break; }
        }
    }
    expect(shardB).not.toBe(shardA);

    setNotes(shardB, [{ key: remoteKey, track: serializeSongToLibraryTrack(remoteKey, entry(11).song)!,
        tags: ['remote-tag'], tagAddedAt: {}, updatedAt: 2, comments: [] }]);
    await putLocalNote(['local-tag']);
    await sync();
    expect(view().status).toBe('synced');
    expect(notesFor(shardA).songs.map(s => s.key)).toContain(noteKey);
    expect(notesFor(shardB).songs.map(s => s.key)).toContain(remoteKey);
    expect(notesFor(shardA).songs[0]?.tags).toEqual(['local-tag']);
    expect(notesFor(shardB).songs[0]?.tags).toEqual(['remote-tag']);
});

it('QA-LIB-05 merging two devices editing the same note keeps both tags and comment versions', async () => {
    const { setNotes, notesFor } = await fixture();
    await boot();
    const shard = noteShardForKey(noteKey);
    await putLocalNote(['local-tag'], 'local-only');
    setNotes(shard, [{ key: noteKey, track: serializeSongToLibraryTrack(noteKey, entry(7).song)!,
        tags: ['remote-tag'], tagAddedAt: {}, updatedAt: 2,
        comments: [{ id: 'c2', text: 'remote-only', createdAt: 2 }] }]);
    await sync();
    expect(view().status).toBe('conflict');
    expect(view().review?.notesChanged).toBe(true);
    await resolveHaloLibraryConflict();
    expect(view().status).toBe('synced');
    const doc = notesFor(shard).songs[0]!;
    expect(new Set(doc.tags)).toEqual(new Set(['local-tag', 'remote-tag']));
    expect(new Set(doc.comments.map(c => c.text))).toEqual(new Set(['local-only', 'remote-only']));
});

it('QA-LIB-06 a remote note revision with no content difference is presented as a resolvable conflict', async () => {
    const { setNotes, notesFor } = await fixture();
    await boot();
    const shard = noteShardForKey(noteKey);
    await putLocalNote(['same-tag'], 'same-text');
    // Remote bumps the shard revision but the noteValue fingerprint (tags + comment id/text/at) is identical.
    setNotes(shard, [{ key: noteKey, track: serializeSongToLibraryTrack(noteKey, entry(7).song)!,
        tags: ['same-tag'], tagAddedAt: {}, updatedAt: 999,
        comments: [{ id: 'c1', text: 'same-text', createdAt: 1 }] }]);
    await sync();
    expect(view().status).toBe('conflict');
    // A conflict must offer either a review to merge or a way to resolve; a bare 'recheck' loops forever.
    expect(view().review).toBeDefined();
    await resolveHaloLibraryConflict();
    expect(view().status).toBe('synced');
    expect(notesFor(shard).songs[0]?.tags).toEqual(['same-tag']);
});

it('QA-LIB-03 dismissing a merge keeps the cloud untouched until resolve is called', async () => {
    const { state, setPlaylist } = await fixture();
    await boot();
    await add(2);
    setPlaylist('favorites', serializePlaylistEntriesForCloud([entry(1), entry(3)]));
    await sync();
    expect(view().status).toBe('conflict');
    // Simulate the user dismissing the confirmation (no resolve call).
    const before = JSON.stringify(state.playlists.get('favorites')?.entries);
    await new Promise(r => setTimeout(r, 10));
    expect(JSON.stringify(state.playlists.get('favorites')?.entries)).toBe(before);
    expect(await keys()).toEqual([entry(1).key, entry(2).key]);
});

it('QA-LIB-04 offline playlist/scratchpad/notes edits survive reload and upload in one pass', async () => {
    const { state, notesFor } = await fixture();
    const online = vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
    await boot();
    await add(2);
    useScratchpadStore.getState().add([entry(4).song]);
    await putLocalNote(['offline-tag']);
    await sync();
    expect(view().status).toBe('offline');
    expect(state.puts).toHaveLength(0);
    online.mockReturnValue(true);
    reset();
    await boot();
    await vi.waitFor(() => expect(view().status).toBe('synced'));
    expect(state.playlists.get('favorites')?.entries).toHaveLength(2);
    expect(state.scratchpad.map(e => e.key)).toEqual([entry(4).key]);
    expect(notesFor(noteShardForKey(noteKey)).songs[0]?.tags).toEqual(['offline-tag']);
});
