// AGPL-3.0 · Read-only conflict preview. Do not retain local files or comment bodies in the UI.
import {
    fetchHaloLibraryNotesShard, fetchHaloLibraryPlaylist, fetchHaloLibraryScratchpad,
    type HaloLibraryStatusDto, type LibraryManifestDocDto, type LibraryNoteSongDto,
    type LibraryPlaylistEntryDto, type LibraryScratchpadEntryDto,
} from './haloLibraryApi';
import { LibraryConflict, LibrarySyncError, type LibraryJournal, type LibraryWork, type NoteShard } from './haloLibraryJournal';

function difference(left: LibraryPlaylistEntryDto[], right: LibraryPlaylistEntryDto[]) {
    const keys = new Set(right.map(row => row.key));
    return left.filter(row => !keys.has(row.key)).map(row => row.track.title);
}

function playlistDifference(name: string, local: LibraryPlaylistEntryDto[], remote: LibraryPlaylistEntryDto[],
    deleted?: 'local' | 'remote', remoteName?: string) {
    const ours = difference(local, remote);
    const theirs = difference(remote, local);
    const limit = 5;
    return {
        name, deleted, remoteName, localCount: local.length, remoteCount: remote.length,
        localOnly: ours.slice(0, limit), remoteOnly: theirs.slice(0, limit),
        more: ours.length > limit || theirs.length > limit,
    };
}

export interface LibraryReview {
    playlists: ReturnType<typeof playlistDifference>[];
    noteCount: number;
    scratchpadCount: number;
    notesChanged: boolean;
    scratchpadChanged: boolean;
    pending: ReadonlyMap<LibraryWork, number>;
    generation?: number;
}

export class ReviewRequired extends LibraryConflict {
    constructor(readonly review: LibraryReview) { super(); }
}

export function sameEdits(left: ReadonlyMap<LibraryWork, number>, right: ReadonlyMap<LibraryWork, number>) {
    return left.size === right.size && [...left].every(([key, token]) => right.get(key) === token);
}

function changedCount<T extends { key: string }>(local: T[], remote: T[], value: (item: T) => string) {
    const values = new Map(local.map(row => [row.key, value(row)]));
    let count = 0;
    for (const row of remote) {
        if (values.get(row.key) !== value(row)) count++;
        values.delete(row.key);
    }
    return count + values.size;
}

function noteValue(song: LibraryNoteSongDto) {
    const comments = song.comments.map(c => JSON.stringify([c.id, c.text, c.at ?? null])).sort();
    return JSON.stringify([[...song.tags].sort(), comments]);
}

type LocalRow = { id: string; name: string; isFavorite?: boolean };
type ReviewSource = {
    rows: LocalRow[];
    playlist: (id: string) => Promise<LibraryPlaylistEntryDto[]>;
    notes: (shard: NoteShard) => Promise<LibraryNoteSongDto[]>;
    scratchpad: () => LibraryScratchpadEntryDto[];
    check: () => void;
};

// Check the entire overlap before changing IndexedDB. Only fetch documents with edits on both
// sides. Unchanged documents and a normal pull with an empty outbox need no extra network reads.
export async function checkLibraryConflicts(state: LibraryJournal, status: HaloLibraryStatusDto,
    manifest: LibraryManifestDocDto | undefined, source: ReviewSource) {
    state.refreshPending();
    if (!state.pending.size) return;
    const pending = new Map(state.pending);
    const { revisions: base, owner } = state;
    const review: LibraryReview = {
        playlists: [], noteCount: 0, scratchpadCount: 0, notesChanged: false, scratchpadChanged: false,
        pending, generation: status.generation,
    };
    if (manifest) {
        const local = new Map(source.rows.map(row => [row.isFavorite ? 'favorites' : row.id, row]));
        const remote = new Map(manifest.playlists.map(row => [row.isFavorite ? 'favorites' : row.id, row]));
        for (const id of new Set([...remote.keys(), ...Object.keys(base.playlistRevisions)])) {
            const row = local.get(id);
            const meta = remote.get(id);
            if (base.playlistRevisions[id] === meta?.revision || (!meta && (!row || row.isFavorite))) continue;
            if (!pending.has(`playlist:${row?.id ?? id}`) && !pending.has('all')) continue;
            const doc = meta ? await fetchHaloLibraryPlaylist(id, owner) : undefined;
            source.check();
            if (doc?.revision !== meta?.revision) throw new LibraryConflict();
            const entries = row ? await source.playlist(row.id) : [];
            source.check();
            const name = row?.name || meta?.name || id;
            review.playlists.push(playlistDifference(name, entries, doc?.entries ?? [],
                !row ? 'local' : !meta ? 'remote' : undefined,
                !row?.isFavorite && meta?.name !== name ? meta?.name : undefined));
        }
    }
    if (pending.has('scratchpad') && status.scratchpadRevision !== base.scratchpadRevision) {
        const doc = await fetchHaloLibraryScratchpad(owner);
        source.check();
        if (doc.revision !== status.scratchpadRevision) throw new LibraryConflict();
        review.scratchpadChanged = true;
        review.scratchpadCount = changedCount(source.scratchpad(), doc.entries, item => item.key);
    }
    for (const shard of [0, 1, 2, 3] as const) {
        const revision = status.notesRevisions?.[shard] ?? 0;
        if (!pending.has(`notes:${shard}`) || revision === (base.notesRevisions[shard] ?? 0)) continue;
        const doc = await fetchHaloLibraryNotesShard(shard, owner);
        source.check();
        if (doc.revision !== revision) throw new LibraryConflict();
        const songs = await source.notes(shard);
        source.check();
        review.notesChanged = true;
        review.noteCount += changedCount(songs, doc.songs, noteValue);
    }
    if (!review.playlists.length && !review.notesChanged && !review.scratchpadChanged) return;
    state.refreshPending();
    if (!sameEdits(pending, state.pending)) throw new LibraryConflict();
    throw new ReviewRequired(review);
}

export class PlaylistLimitError extends LibrarySyncError {
    constructor(readonly details: { name: string; count: number; limit: number; playlistId?: string }) {
        super(`《${details.name}》共 ${details.count} 首，超过上限 ${details.limit} 首。本机修改已保留。`);
    }
}
