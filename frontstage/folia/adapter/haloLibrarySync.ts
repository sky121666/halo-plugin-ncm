// AGPL-3.0 · Halo user-center personal library cloud sync driver
// Synchronizes online-only entries of FoliaPlaylistsDB, FoliaSongNotesDB (4 FNV-1a shards),
// tags, and Scratchpad with `/apis/uc.api.music.5ee.net/v1alpha1/library/...`.
// Local-disk entries (`local:*`) are strictly excluded from uploads and preserved on remote pulls.

import { useSyncExternalStore } from 'react';
import Dexie from 'dexie';
import {
    SONG_NOTES_DATABASE_NAME,
    songNotesDatabase,
} from '../components/song-notes/songNotesDatabase';
import {
    summarizeComments,
    type SongNoteComment,
    type SongNoteRow,
    type SongNoteTag,
} from '../components/song-notes/songNotesModel';
import { emitSongNotesChange, subscribeSongNotes } from '../components/song-notes/songNotesService';
import {
    FOLIA_PLAYLISTS_DATABASE_NAME,
    foliaPlaylistsDatabase,
    type FoliaPlaylistEntryRow,
    type FoliaPlaylistRow,
} from '../services/foliaPlaylist/foliaPlaylistDatabase';
import { renumberedPositions } from '../services/foliaPlaylist/foliaPlaylistPositions';
import { FAVORITE_PLAYLIST_NAME } from '../services/foliaPlaylist/foliaPlaylistRows';
import {
    ensureFoliaPlaylistStorage,
    fromEntryRow,
    putPlaylistRow,
    readEntryRows,
    readPlaylistRow,
    readPlaylistRows,
    subscribeFoliaPlaylists,
    toEntryRow,
    withFreshCover,
    writeFoliaPlaylists,
    type FoliaPlaylistsChange,
} from '../services/foliaPlaylist/foliaPlaylistStorage';
import { setStoredString } from '../stores/storagePrimitives';
import {
    SCRATCHPAD_CAPACITY,
    SCRATCHPAD_STORAGE_KEY,
    parseStoredScratchpad,
    useScratchpadStore,
    type ScratchpadEntry,
} from '../stores/useScratchpadStore';
import type { SongResult } from '../types';
import type { FoliaPlaylistEntry, FoliaPlaylistOrigin } from '../types/foliaPlaylist';
import { getHaloRuntimeConfig, HaloApiError } from './haloApi';
import { refreshHaloSongCovers } from './haloCoverRefresh';
import {
    getActivePrivacyScope,
    getScopedDatabaseName,
    getScopedLocalStorageKey,
    normalizeOwnerKey,
} from './haloPrivacyScope';
import { decodeResourceRef, encodeResourceRef } from './resourceRef';
import {
    checkCount, emptyRevisions, LibraryConflict, LibraryJournal, LibrarySyncError, requestJson,
    type LibraryWork,
} from './haloLibraryJournal';

import {
    type LibraryTrackItem,
    type LibraryPlaylistOriginDto,
    type LibraryManifestPlaylistDto,
    type HaloLibraryStatusDto,
    type LibraryManifestDocDto,
    type LibraryPlaylistEntryDto,
    type LibraryPlaylistDocDto,
    type LibraryScratchpadEntryDto,
    type LibraryScratchpadDocDto,
    type LibraryNoteSongDto,
    type LibraryNotesShardDocDto,
    fetchHaloLibraryStatus,
    fetchHaloLibraryManifest,
    putHaloLibraryManifest,
    deleteHaloLibraryManifest,
    fetchHaloLibraryPlaylist,
    putHaloLibraryPlaylist,
    deleteHaloLibraryPlaylist,
    fetchHaloLibraryScratchpad,
    putHaloLibraryScratchpad,
    fetchHaloLibraryNotesShard,
    putHaloLibraryNotesShard,
} from './haloLibraryApi';
import { checkLibraryConflicts, type LibraryReview, PlaylistLimitError, ReviewRequired, sameEdits } from './haloLibraryReview';
export * from './haloLibraryApi';

export const LIBRARY_SYNC_ENABLED_KEY = 'halo_music_library_sync_enabled';
const SYNC_DEBOUNCE_MS = 1200;
export const FAVORITES_CLOUD_ID = 'favorites';
const ALL_NOTE_SHARDS: readonly (0 | 1 | 2 | 3)[] = [0, 1, 2, 3];

export type LibrarySyncStatusKind =
    | 'local'
    | 'disabled'
    | 'loading'
    | 'syncing'
    | 'synced'
    | 'pending'
    | 'offline'
    | 'conflict'
    | 'cleared'
    | 'error';

export interface HaloLibrarySyncSnapshot {
    canRemoveBackup?: boolean;
    conflict?: LibraryReview['playlists'][number];
    review?: LibraryReview;
    lastSyncedAt?: number;
    clearing?: boolean;
    remoteRestored?: boolean;
    quota?: PlaylistLimitError['details'];
    authenticated: boolean;
    enabledOnSite: boolean;
    allowed: boolean;
    syncEnabled: boolean;
    status: LibrarySyncStatusKind;
    message: string;
    maxPlaylists: number;
    maxTracksPerPlaylist: number;
    maxBytes: number;
    usedBytes: number;
    playlistCount: number;
    manifestRevision: number;
}

// ---------- Deterministic FNV-1a 32-bit shard mapping (matches Java noteShardForKey byte-for-byte) ----------

export function noteShardForKey(key: string): 0 | 1 | 2 | 3 {
    const bytes = new TextEncoder().encode(key);
    let h = 0x811c9dc5;
    for (let i = 0; i < bytes.length; i++) {
        h ^= bytes[i]!;
        h = Math.imul(h, 0x01000193);
    }
    return (h & 3) as 0 | 1 | 2 | 3;
}

// ---------- Pure serialization & merge helpers ----------

export function canonicalCloudPlaylistId(row: Pick<FoliaPlaylistRow, 'id' | 'isFavorite'>): string {
    return row.isFavorite === true ? FAVORITES_CLOUD_ID : row.id;
}

export function isLocalEntryKey(key: string | null | undefined, localSongId?: string): boolean {
    if (localSongId) return true;
    if (!key) return false;
    return key.startsWith('local:');
}

export function isOnlineLibrarySong(song: SongResult | null | undefined, key?: string): boolean {
    if (!song) return false;
    if (key && (key.startsWith('local:') || key.startsWith('navidrome:') || key.startsWith('stage:'))) {
        return false;
    }
    return song.sourceRef?.kind === 'online'
        && Boolean(song.sourceRef.providerId)
        && Boolean(song.sourceRef.mediaId);
}

const DISALLOWED_COVER_SUFFIXES = [
    '.local',
    '.internal',
    '.lan',
    '.home',
    '.home.arpa',
    '.corp',
    '.localdomain',
    '.intranet',
    '.private',
    '.localhost',
];

function isDisallowedCoverHost(rawHost: string): boolean {
    let bare = rawHost.trim().toLowerCase();
    if (bare.startsWith('[') && bare.endsWith(']')) {
        bare = bare.slice(1, -1);
    }
    const zoneIdx = bare.indexOf('%');
    if (zoneIdx >= 0) return true;
    while (bare.endsWith('.')) bare = bare.slice(0, -1);
    if (!bare) return true;
    if (bare === 'localhost' || DISALLOWED_COVER_SUFFIXES.some(s => bare.endsWith(s))) return true;
    if (!bare.includes('.') && !bare.includes(':')) return true; // Reject single-label LAN hostnames (nas, router, metadata)
    if (/^0x[0-9a-f.]+$/i.test(bare)) return true;

    const ipv4 = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(bare);
    if (ipv4) {
        const a = Number(ipv4[1]);
        const b = Number(ipv4[2]);
        const c = Number(ipv4[3]);
        const d = Number(ipv4[4]);
        if ([a, b, c, d].some(n => !Number.isInteger(n) || n < 0 || n > 255)) return true;
        if (a === 0 || a === 10 || a === 127) return true;
        if (a === 169 && b === 254) return true;
        if (a === 172 && b >= 16 && b <= 31) return true;
        if (a === 192 && b === 168) return true;
        if (a === 100 && b >= 64 && b <= 127) return true;
        if (a >= 224) return true;
    }
    if (bare.includes(':')) {
        if (bare === '::' || bare === '::1' || bare.startsWith('fe80:') || bare.startsWith('fc') || bare.startsWith('fd') || bare.startsWith('::ffff:')) {
            return true;
        }
    }
    return false;
}

/**
 * Strips temporary expiring `/music/v1/media/...?ticket=...`, `blob:`/`data:`, non-HTTPS, single-label/LAN hosts,
 * and credentialed URLs before persisting track or playlist metadata to the backend.
 */
export function sanitizeCoverUrlForCloud(raw: string | null | undefined): string | null {
    if (typeof raw !== 'string') return null;
    const trimmed = raw.trim();
    if (!trimmed) return null;
    if (trimmed.startsWith('blob:') || trimmed.startsWith('data:')) return null;
    if (/\/music\/v1\/media\/[^?#]*(?:\?(?:[^#]*&)?ticket=|$)/i.test(trimmed)) return null;
    if (trimmed.startsWith('/music/v1/media/')) return null;
    if (!/^https:\/\//i.test(trimmed)) return null;
    try {
        const u = new URL(trimmed);
        if (u.protocol !== 'https:' || u.username || u.password) return null;
        if (isDisallowedCoverHost(u.hostname)) return null;
        if (u.hash.startsWith('#halo-cover-read=')) {
            u.hash = '';
            return u.toString();
        }
        return trimmed;
    } catch {
        return null;
    }
}

export function serializeSongToLibraryTrack(key: string, song: SongResult): LibraryTrackItem | null {
    if (!isOnlineLibrarySong(song, key)) return null;
    const sourceRef = song.sourceRef;
    if (!sourceRef || sourceRef.kind !== 'online') return null;

    const provider = String(sourceRef.providerId);
    const mediaId = String(sourceRef.mediaId);
    const pd = (sourceRef.providerData ?? {}) as Record<string, unknown>;
    const serverId = typeof pd.serverId === 'string' && pd.serverId.trim().length > 0 ? pd.serverId.trim() : null;
    let encodedRef = typeof pd.encodedRef === 'string' && pd.encodedRef.trim().length > 0 ? pd.encodedRef.trim() : '';
    const cloud = sourceRef.variant === 'cloud';
    if (cloud && (typeof pd.haloBindingId !== 'string' || !pd.haloBindingId)) return null;
    if (!encodedRef) {
        try {
            encodedRef = encodeResourceRef({ provider, serverId, kind: cloud ? 'CLOUD_TRACK' : 'TRACK', itemId: mediaId });
        } catch {
            return null;
        }
    }
    const coverRef = typeof pd.coverRef === 'string' && pd.coverRef.trim().length > 0 ? pd.coverRef.trim() : null;
    const opaqueIds: Record<string, string> = {};
    for (const [k, v] of Object.entries(pd)) {
        if (k === 'encodedRef' || k === 'serverId' || k === 'coverRef') continue;
        if (typeof v === 'string' && v.length > 0) {
            opaqueIds[k] = v;
        }
    }
    const artists = Array.isArray(song.artists)
        ? song.artists.map(a => ({ id: String(a?.id ?? ''), name: String(a?.name ?? '') }))
        : [];
    const album = song.album
        ? { id: String(song.album.id ?? ''), title: String(song.album.name ?? '') }
        : null;
    const durationMs = typeof song.durationMs === 'number' && Number.isFinite(song.durationMs) && song.durationMs >= 0
        ? Math.round(song.durationMs)
        : 0;

    return {
        key,
        encodedRef,
        provider,
        serverId,
        mediaId,
        title: String(song.name ?? ''),
        artists,
        album,
        durationMs,
        coverUrl: sanitizeCoverUrlForCloud(song.album?.coverUrl),
        ...(coverRef ? { coverRef } : {}),
        ...(Object.keys(opaqueIds).length > 0 ? { opaqueIds } : {}),
    };
}

export function deserializeLibraryTrackToSong(item: LibraryTrackItem): SongResult {
    const provider = String(item.provider);
    const mediaId = String(item.mediaId);
    const serverId = item.serverId ?? null;
    let encodedRef = item.encodedRef || '';
    if (!encodedRef) {
        try {
            encodedRef = encodeResourceRef({ provider, serverId, kind: 'TRACK', itemId: mediaId });
        } catch {
            encodedRef = '';
        }
    }
    let cloud = false;
    try { cloud = decodeResourceRef(encodedRef).kind === 'CLOUD_TRACK'; } catch { /* legacy track */ }
    const artists = Array.isArray(item.artists) && item.artists.length > 0
        ? item.artists.map(a => ({ id: a.id || a.name || 'unknown', name: a.name || '' }))
        : [{ id: 'unknown', name: '未知歌手' }];
    return {
        id: cloud ? encodedRef : mediaId,
        name: item.title || '',
        artists,
        album: {
            id: item.album?.id || 'unknown',
            name: item.album?.title || '',
            ...(item.coverUrl ? { coverUrl: item.coverUrl } : {}),
        },
        durationMs: typeof item.durationMs === 'number' && Number.isFinite(item.durationMs) ? item.durationMs : 0,
        sourceRef: {
            kind: 'online',
            providerId: provider,
            mediaId,
            ...(cloud ? { variant: 'cloud' } : {}),
            providerData: {
                ...(item.opaqueIds ?? {}),
                encodedRef,
                serverId,
                ...(item.coverRef ? { coverRef: item.coverRef } : {}),
            },
        },
        ...(cloud ? { itemKind: 'cloud' } : {}),
    };
}

export function serializeOriginForCloud(origin: FoliaPlaylistOrigin | undefined): LibraryPlaylistOriginDto | null {
    if (!origin || !origin.sourceId || !origin.collectionId) return null;
    return {
        sourceId: origin.sourceId,
        collectionId: origin.collectionId,
        name: origin.name || '',
        ...(origin.collectionType === 'playlist' || origin.collectionType === 'album'
            ? { collectionType: origin.collectionType }
            : {}),
    };
}

function mergeOriginFromCloud(
    remote: LibraryPlaylistOriginDto | null | undefined,
    existing: FoliaPlaylistOrigin | undefined,
    fallbackSavedAt: number,
): FoliaPlaylistOrigin | undefined {
    if (!remote || !remote.sourceId || !remote.collectionId) return undefined;
    const same = existing && existing.sourceId === remote.sourceId && existing.collectionId === remote.collectionId;
    return {
        ...(same ? existing : {}),
        sourceId: remote.sourceId,
        collectionId: remote.collectionId,
        name: remote.name || (same ? existing.name : ''),
        savedAt: same && existing.savedAt ? existing.savedAt : fallbackSavedAt,
        ...(remote.collectionType ? { collectionType: remote.collectionType } : {}),
    };
}

export function serializePlaylistEntriesForCloud(
    rows: readonly FoliaPlaylistEntryRow[],
    maxTracks?: number,
): LibraryPlaylistEntryDto[] {
    const out: LibraryPlaylistEntryDto[] = [];
    const seen = new Set<string>();
    const sorted = rows.slice().sort((a, b) => a.pos - b.pos);
    for (const row of sorted) {
        if (isLocalEntryKey(row.key, row.localSongId)) continue;
        if (seen.has(row.key)) continue;
        const track = serializeSongToLibraryTrack(row.key, row.song);
        if (!track) continue;
        seen.add(row.key);
        out.push({
            key: row.key,
            pos: row.pos,
            addedAt: typeof row.addedAt === 'number' ? row.addedAt : 0,
            ...(row.fromOrigin === true ? { fromOrigin: true } : {}),
            track,
        });
    }
    checkCount('歌单可同步曲目', out.length, maxTracks ?? 0);
    return out;
}

/**
 * Merges remote online playlist entries with existing local-disk (`local:*` / `localSongId`) entries on this device.
 * Online tracks follow the authoritative remote document; local-disk files on this device are never wiped.
 */
export function mergeRemotePlaylistEntriesWithLocal(
    existingRows: readonly FoliaPlaylistEntryRow[],
    remoteEntries: readonly LibraryPlaylistEntryDto[],
): FoliaPlaylistEntry[] {
    const combined: Array<{ pos: number; order: number; entry: FoliaPlaylistEntry }> = [];
    const seen = new Set<string>();
    let order = 0;

    const sortedRemote = remoteEntries.slice().sort((a, b) => a.pos - b.pos);
    for (const re of sortedRemote) {
        if (!re?.key || isLocalEntryKey(re.key) || seen.has(re.key)) continue;
        if (!re.track?.provider || !re.track?.mediaId) continue;
        seen.add(re.key);
        combined.push({
            pos: typeof re.pos === 'number' && Number.isFinite(re.pos) ? re.pos : order,
            order: order++,
            entry: {
                key: re.key,
                song: deserializeLibraryTrackToSong(re.track),
                addedAt: typeof re.addedAt === 'number' ? re.addedAt : 0,
                ...(re.fromOrigin === true ? { fromOrigin: true } : {}),
            },
        });
    }

    const localRows = existingRows
        .filter(row => isLocalEntryKey(row.key, row.localSongId))
        .sort((a, b) => a.pos - b.pos);
    for (const row of localRows) {
        if (seen.has(row.key)) continue;
        seen.add(row.key);
        combined.push({
            pos: typeof row.pos === 'number' && Number.isFinite(row.pos) ? row.pos : Number.MAX_SAFE_INTEGER,
            order: order++,
            entry: fromEntryRow(row),
        });
    }

    combined.sort((a, b) => (a.pos - b.pos) || (a.order - b.order));
    return combined.map(item => item.entry);
}

export function serializeScratchpadEntriesForCloud(
    entries: readonly ScratchpadEntry[],
): LibraryScratchpadEntryDto[] {
    const out: LibraryScratchpadEntryDto[] = [];
    const seen = new Set<string>();
    for (const entry of entries) {
        if (isLocalEntryKey(entry.key) || seen.has(entry.key)) continue;
        const track = serializeSongToLibraryTrack(entry.key, entry.song);
        if (!track) continue;
        seen.add(entry.key);
        out.push({
            key: entry.key,
            addedAt: typeof entry.addedAt === 'number' ? entry.addedAt : 0,
            ...(entry.origin?.label ? { originLabel: entry.origin.label } : {}),
            track,
        });
    }
    return out;
}

export function mergeRemoteScratchpadWithLocal(
    existing: readonly ScratchpadEntry[],
    remoteEntries: readonly LibraryScratchpadEntryDto[],
): ScratchpadEntry[] {
    const out: ScratchpadEntry[] = [];
    const seen = new Set<string>();
    for (const re of remoteEntries) {
        if (!re?.key || isLocalEntryKey(re.key) || seen.has(re.key)) continue;
        if (!re.track?.provider || !re.track?.mediaId) continue;
        seen.add(re.key);
        out.push({
            key: re.key,
            song: deserializeLibraryTrackToSong(re.track),
            addedAt: typeof re.addedAt === 'number' ? re.addedAt : 0,
            ...(typeof re.originLabel === 'string' && re.originLabel ? { origin: { label: re.originLabel } } : {}),
        });
    }
    for (const entry of existing) {
        if (!isLocalEntryKey(entry.key) || seen.has(entry.key)) continue;
        seen.add(entry.key);
        out.push(entry);
    }
    checkCount('本机速记簿', out.length, SCRATCHPAD_CAPACITY);
    return out;
}

export function serializeNotesShardForCloud(
    shard: 0 | 1 | 2 | 3,
    rows: readonly SongNoteRow[],
    comments: readonly SongNoteComment[],
): LibraryNoteSongDto[] {
    const commentsByKey = new Map<string, SongNoteComment[]>();
    for (const c of comments) {
        const list = commentsByKey.get(c.songKey);
        if (list) list.push(c);
        else commentsByKey.set(c.songKey, [c]);
    }
    const out: LibraryNoteSongDto[] = [];
    const sortedRows = rows.slice().sort((a, b) => a.key.localeCompare(b.key));
    for (const row of sortedRows) {
        if (isLocalEntryKey(row.key)) continue;
        if (noteShardForKey(row.key) !== shard) continue;
        const track = serializeSongToLibraryTrack(row.key, row.song);
        if (!track) continue;
        const rowComments = (commentsByKey.get(row.key) ?? [])
            .slice()
            .sort((a, b) => (a.createdAt - b.createdAt) || a.id.localeCompare(b.id))
            .map(c => ({
                id: c.id,
                text: c.text,
                at: typeof c.at === 'number' && Number.isFinite(c.at) ? c.at : null,
                createdAt: c.createdAt,
                editedAt: typeof c.editedAt === 'number' && Number.isFinite(c.editedAt) ? c.editedAt : null,
            }));
        out.push({
            key: row.key,
            tags: row.tags.slice(),
            tagAddedAt: { ...row.tagAddedAt },
            updatedAt: row.updatedAt,
            track,
            comments: rowComments,
        });
    }
    return out;
}

// ---------- Local preference & revision cache ----------

function readLibrarySyncEnabled(): boolean {
    if (typeof window === 'undefined') return true;
    try {
        return window.localStorage.getItem(LIBRARY_SYNC_ENABLED_KEY) !== 'false';
    } catch {
        return true;
    }
}

// ---------- Reactive singleton state ----------

let watchersInstalled = false;
let journal: LibraryJournal | undefined;
let applyingNotes = false;
let applyingScratchpad = false;
let scratchpadSource: { key: string; raw: string | null } | undefined;
let debounceTimer: ReturnType<typeof setTimeout> | null = null;
let activeSyncPromise: Promise<void> | null = null;
let ownerGeneration = 0;

const snapListeners = new Set<() => void>();

let snapshot: HaloLibrarySyncSnapshot = {
    authenticated: false,
    enabledOnSite: false,
    allowed: false,
    syncEnabled: readLibrarySyncEnabled(),
    status: 'local',
    message: '登录 Halo 后可自动备份在线歌单、笔记与速记簿。',
    maxPlaylists: 0,
    maxTracksPerPlaylist: 0,
    maxBytes: 0,
    usedBytes: 0,
    playlistCount: 0,
    manifestRevision: 0,
};

function updateSnapshot(patch: Partial<HaloLibrarySyncSnapshot>): void {
    snapshot = { ...snapshot, ...(patch.status && { conflict: undefined, review: undefined, quota: undefined, clearing: false, remoteRestored: false }), ...patch };
    snapListeners.forEach(fn => {
        try { fn(); } catch { /* isolate */ }
    });
}

export function getHaloLibrarySyncSnapshot(): HaloLibrarySyncSnapshot {
    return snapshot;
}

export function subscribeHaloLibrarySync(listener: () => void): () => void {
    snapListeners.add(listener);
    return () => { snapListeners.delete(listener); };
}

export function useHaloLibrarySync(): HaloLibrarySyncSnapshot {
    return useSyncExternalStore(subscribeHaloLibrarySync, getHaloLibrarySyncSnapshot, getHaloLibrarySyncSnapshot);
}

function cancelDebounce(): void {
    if (debounceTimer !== null) {
        globalThis.clearTimeout(debounceTimer);
        debounceTimer = null;
    }
}

function isOwnerStill(ownerKey: string): boolean {
    return normalizeOwnerKey(getActivePrivacyScope().ownerKey) === normalizeOwnerKey(ownerKey);
}

function isSessionStill(ownerKey: string, gen: number): boolean {
    return gen === ownerGeneration && isOwnerStill(ownerKey);
}

function isPlaylistsDbPinned(ownerKey: string): boolean {
    return foliaPlaylistsDatabase.name === getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, ownerKey);
}

function isNotesDbPinned(ownerKey: string): boolean {
    return songNotesDatabase().name === getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey);
}

function isQuotaExceededError(err: unknown): boolean {
    return err instanceof HaloApiError && (err.status === 413 || err.code === 'quota_exceeded');
}

function isRevisionConflictError(err: unknown): boolean {
    return err instanceof HaloApiError && err.status === 409 && err.code !== 'quota_exceeded';
}

// ---------- Applying remote documents locally (with echo suppression & local:* preservation) ----------

function notifyRemoteNotes(): void {
    applyingNotes = true;
    try {
        emitSongNotesChange('all');
    } finally {
        applyingNotes = false;
    }
}

// This per-transaction flag suppresses only this tab's sync listener. A global flag
// spanning an IndexedDB await would also hide unrelated edits.
const writeRemotePlaylists = (operation: Parameters<typeof writeFoliaPlaylists>[0]) =>
    writeFoliaPlaylists(operation, { coverOnly: true });

type MergePermit = ReadonlyMap<LibraryWork, number> | undefined;

function shouldMerge(key: LibraryWork, resolve: MergePermit): boolean {
    journal?.refreshPending();
    if (!journal?.pending.has(key) && !(key.startsWith('playlist:') && journal?.pending.has('all'))) return false;
    if (!resolve || !journal || !sameEdits(resolve, journal.pending)) throw new LibraryConflict();
    return true;
}

async function applyRemotePlaylistDoc(
    ownerKey: string,
    gen: number,
    doc: LibraryPlaylistDocDto,
    resolve: MergePermit,
    manifestMeta?: LibraryManifestPlaylistDto,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    const expectedDbName = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, ownerKey);
    await writeRemotePlaylists(async write => {
        const plDb = foliaPlaylistsDatabase;
        if (!isSessionStill(ownerKey, gen) || plDb.name !== expectedDbName) return;
        const rows = await readPlaylistRows();
        const isFav = doc.isFavorite === true || doc.id === FAVORITES_CLOUD_ID;
        const existing = isFav
            ? rows.find(r => r.isFavorite === true)
            : rows.find(r => r.id === doc.id);
        const localId = existing?.id ?? (isFav ? rows.find(r => r.isFavorite)?.id ?? FAVORITES_CLOUD_ID : doc.id);
        const existingEntries = existing ? await readEntryRows(localId) : [];
        const combine = shouldMerge(`playlist:${localId}`, resolve);
        const remote = mergeRemotePlaylistEntriesWithLocal(combine ? [] : existingEntries, doc.entries ?? []);
        const seen = new Set(existingEntries.map(e => e.key));
        const merged = combine
            ? [...existingEntries.map(row => fromEntryRow(row)), ...remote.filter(e => !seen.has(e.key))]
            : remote;
        const positions = renumberedPositions(merged.length);

        await plDb.entries
            .where('[playlistId+key]')
            .between([localId, Dexie.minKey], [localId, Dexie.maxKey])
            .delete();
        if (merged.length > 0) {
            await plDb.entries.bulkPut(
                merged.map((entry, idx) => toEntryRow(localId, entry, positions[idx]!)),
            );
        }

        const now = Date.now();
        const updatedAt = typeof doc.updatedAt === 'number' && doc.updatedAt > 0
            ? doc.updatedAt
            : (manifestMeta?.updatedAt ?? existing?.updatedAt ?? now);
        const createdAt = existing?.createdAt ?? manifestMeta?.createdAt ?? updatedAt;
        const rank = typeof doc.rank === 'number'
            ? doc.rank
            : (typeof manifestMeta?.rank === 'number'
                ? manifestMeta.rank
                : (existing?.rank ?? rows.reduce((m, r) => Math.max(m, r.rank), -1) + 1));
        const origin = mergeOriginFromCloud(doc.origin ?? manifestMeta?.origin, existing?.origin, createdAt);
        const baseRow: FoliaPlaylistRow = {
            id: localId,
            name: isFav
                ? (existing?.name || FAVORITE_PLAYLIST_NAME)
                : (doc.name || manifestMeta?.name || existing?.name || 'Untitled Playlist'),
            createdAt,
            updatedAt,
            ...(isFav ? { isFavorite: true } : {}),
            ...(origin ? { origin } : {}),
            rank: existing && journal?.pending.has('order') ? existing.rank : rank,
            ...(combine && existing ? { name: existing.name, origin: existing.origin } : {}),
            entryCount: merged.length,
        };
        const withCover = await withFreshCover(baseRow);
        if (!isSessionStill(ownerKey, gen) || foliaPlaylistsDatabase !== plDb) return;
        await plDb.playlists.put(withCover);
        write.touched.add(localId);
        if (!existing || existing.name !== withCover.name || existing.rank !== withCover.rank) {
            write.list = true;
        }
    });
}

async function reconcileDeletedRemotePlaylists(
    ownerKey: string,
    gen: number,
    remoteIds: ReadonlySet<string>,
    previouslySyncedIds: readonly string[],
    resolve: MergePermit,
): Promise<void> {
    const removedCloudIds = previouslySyncedIds.filter(
        id => id !== FAVORITES_CLOUD_ID && !remoteIds.has(id),
    );
    if (removedCloudIds.length === 0) return;
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    const expectedDbName = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, ownerKey);
    await writeRemotePlaylists(async write => {
        const plDb = foliaPlaylistsDatabase;
        if (!isSessionStill(ownerKey, gen) || plDb.name !== expectedDbName) return;
        for (const cloudId of removedCloudIds) {
            const existing = await readPlaylistRow(cloudId);
            if (!existing || existing.isFavorite) continue;
            const entries = await readEntryRows(existing.id);
            if (shouldMerge(`playlist:${existing.id}`, resolve)) continue;
            const localOnly = entries.filter(row => isLocalEntryKey(row.key, row.localSongId));
            if (localOnly.length === 0) {
                await plDb.entries
                    .where('[playlistId+key]')
                    .between([existing.id, Dexie.minKey], [existing.id, Dexie.maxKey])
                    .delete();
                await plDb.playlists.delete(existing.id);
                write.touched.add(existing.id);
                write.list = true;
            } else if (localOnly.length < entries.length) {
                const dropKeys = entries
                    .filter(row => !isLocalEntryKey(row.key, row.localSongId))
                    .map((row): [string, string] => [existing.id, row.key]);
                await plDb.entries.bulkDelete(dropKeys);
                const nextRow = await withFreshCover({ ...existing, entryCount: localOnly.length });
                if (!isSessionStill(ownerKey, gen) || foliaPlaylistsDatabase !== plDb) return;
                await plDb.playlists.put(nextRow);
                write.touched.add(existing.id);
            }
        }
    });
}

async function applyRemoteManifestMetadata(
    ownerKey: string,
    gen: number,
    manifest: LibraryManifestDocDto,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    const expectedPlDbName = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, ownerKey);
    const expectedNotesDbName = getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey);
    // 1. Update local playlist ranks/names/origins when manifest updated without full entry fetch
    await writeRemotePlaylists(async write => {
        const plDb = foliaPlaylistsDatabase;
        if (!isSessionStill(ownerKey, gen) || plDb.name !== expectedPlDbName) return;
        const rows = await readPlaylistRows();
        const byCloudId = new Map<string, FoliaPlaylistRow>();
        for (const row of rows) {
            byCloudId.set(canonicalCloudPlaylistId(row), row);
        }
        for (const meta of manifest.playlists ?? []) {
            const local = byCloudId.get(meta.isFavorite ? FAVORITES_CLOUD_ID : meta.id);
            if (!local) continue;
            const edited = journal?.pending.has(`playlist:${local.id}`);
            const nextName = local.isFavorite || edited ? local.name : (meta.name || local.name);
            const nextRank = typeof meta.rank === 'number' && !journal?.pending.has('order') ? meta.rank : local.rank;
            if (nextName !== local.name || nextRank !== local.rank) {
                await plDb.playlists.put({
                    ...local,
                    name: nextName,
                    rank: nextRank,
                });
                write.touched.add(local.id);
                write.list = true;
            }
        }
    });

    // 2. Sync song-note tag table while preserving tags still used by local:* songs on this device
    if (!isSessionStill(ownerKey, gen)) return;
    const notesDb = songNotesDatabase();
    if (notesDb.name !== expectedNotesDbName) return;
    await notesDb.transaction('rw', notesDb.songs, notesDb.tags, async () => {
        if (!isSessionStill(ownerKey, gen)) return;
        const [allSongs, existingTags] = await Promise.all([
            notesDb.songs.toArray(),
            notesDb.tags.toArray(),
        ]);
        const localTagKeys = new Set<string>();
        for (const row of allSongs) {
            if (isLocalEntryKey(row.key)) {
                for (const tk of row.tags) localTagKeys.add(tk);
            }
        }
        const nextTags = new Map<string, SongNoteTag>();
        for (const tag of manifest.tags ?? []) {
            if (!tag?.key || !tag.name) continue;
            nextTags.set(tag.key, {
                key: tag.key,
                name: tag.name,
                order: typeof tag.order === 'number' ? tag.order : nextTags.size + 1,
                createdAt: typeof tag.createdAt === 'number' ? tag.createdAt : 0,
            });
        }
        if (journal?.pending.has('tags')) {
            // Preserve unsent definitions and explicit deletions. Import only unknown remote keys.
            for (const key of journal.tagKeys) nextTags.delete(key);
        }
        for (const oldTag of existingTags) {
            if (journal?.pending.has('tags') || (localTagKeys.has(oldTag.key) && !nextTags.has(oldTag.key))) {
                nextTags.set(oldTag.key, oldTag);
            }
        }
        await notesDb.tags.clear();
        if (nextTags.size > 0) {
            await notesDb.tags.bulkPut(Array.from(nextTags.values()));
        }
    });
    if (isSessionStill(ownerKey, gen)) {
        notifyRemoteNotes();
    }
}

function withoutScratchpadEcho<T>(apply: () => T): T {
    const previous = applyingScratchpad;
    applyingScratchpad = true;
    try {
        return apply();
    } finally {
        applyingScratchpad = previous;
    }
}

// A completed upload removes the work ID, but other pages may still hold an older list.
// Compare the owner-scoped document itself, including an explicit empty list or removal.
function refreshSharedScratchpad(): ScratchpadEntry[] {
    const current = useScratchpadStore.getState().entries;
    if (typeof window === 'undefined') return current;
    const key = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY);
    const raw = window.localStorage.getItem(key);
    if (scratchpadSource?.key === key && scratchpadSource.raw === raw) return current;
    // On first boot Folia has already loaded this owner's store, possibly only in memory.
    if (!scratchpadSource && raw === null) {
        scratchpadSource = { key, raw };
        return current;
    }
    let entries: ScratchpadEntry[] = [];
    if (raw !== null) {
        const saved = JSON.parse(raw);
        entries = parseStoredScratchpad(raw);
        if (saved?.version !== 1 || !Array.isArray(saved.entries) || saved.entries.length !== entries.length) {
            throw new LibrarySyncError('无法读取其他页面的速记簿，请在原页面检查。');
        }
    }
    scratchpadSource = { key, raw };
    withoutScratchpadEcho(() => useScratchpadStore.setState({ entries }));
    return entries;
}

function tryRefreshScratchpad(): boolean {
    try {
        refreshSharedScratchpad();
        return true;
    } catch {
        const key = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY);
        if (scratchpadSource?.key !== key) {
            // Even an unreadable destination must not expose the previous owner's list.
            scratchpadSource = { key, raw: null };
            withoutScratchpadEcho(() => useScratchpadStore.setState({ entries: [] }));
        }
        updateSnapshot({ status: 'error', message: '无法读取本机速记簿，已暂停写入。' });
        return false;
    }
}

// Folia calculates each operation from get().entries, notifies subscribers, then writes
// the calculated array. Refresh before calculation and publish work only after that write.
function installScratchpadActions(): void {
    const { add, remove, move, clear } = useScratchpadStore.getState();
    function edit<T>(run: () => T, failed: T): T {
        if (!tryRefreshScratchpad()) return failed;
        const before = useScratchpadStore.getState().entries;
        const result = withoutScratchpadEcho(run);
        const entries = useScratchpadStore.getState().entries;
        if (before === entries || !scratchpadSource) return result;
        const { key, raw: previous } = scratchpadSource;
        try {
            const raw = JSON.stringify({ version: 1, entries });
            if (raw === previous) return result;
            const stored = window.localStorage.getItem(key);
            if (stored === previous) throw new Error('Scratchpad write failed');
            // Another tab may already have written again. Never cache its bytes as our entries.
            scratchpadSource = { key, raw };
            if (stored !== raw) tryRefreshScratchpad();
            else recordChanges(['scratchpad']);
        } catch {
            updateSnapshot({ status: 'error', message: '无法在本机保存速记簿，请释放浏览器存储空间后重试。' });
        }
        return result;
    }
    useScratchpadStore.setState({
        add: (songs, origin) => edit(() => add(songs, origin), { added: 0, duplicates: 0, rejected: songs.length, unsaved: true }),
        remove: keys => edit(() => remove(keys), undefined),
        move: (group, keys, index) => edit(() => move(group, keys, index), undefined),
        clear: () => edit(clear, undefined),
    });
}

async function applyRemoteScratchpadDoc(
    ownerKey: string,
    gen: number,
    doc: LibraryScratchpadDocDto,
    resolve: MergePermit,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen)) return;
    const combine = shouldMerge('scratchpad', resolve);
    const current = refreshSharedScratchpad();
    const seen = new Set(current.map(e => e.key));
    const merged = combine
        ? [...current, ...mergeRemoteScratchpadWithLocal([], doc.entries ?? []).filter(e => !seen.has(e.key))]
        : mergeRemoteScratchpadWithLocal(current, doc.entries ?? []);
    checkCount('本机速记簿', merged.length, SCRATCHPAD_CAPACITY);
    try {
        const scopedKey = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, ownerKey);
        const raw = JSON.stringify({ version: 1, entries: merged });
        if (typeof window !== 'undefined' && window.localStorage) {
            window.localStorage.setItem(scopedKey, raw);
        } else {
            setStoredString(SCRATCHPAD_STORAGE_KEY, raw);
        }
        scratchpadSource = { key: scopedKey, raw };
    } catch {
        throw new LibrarySyncError('无法在本机保存速记簿，请释放浏览器存储空间后重试。');
    }
    withoutScratchpadEcho(() => useScratchpadStore.setState({ entries: merged }));
}

async function applyRemoteNotesShardDoc(
    ownerKey: string,
    gen: number,
    shard: 0 | 1 | 2 | 3,
    doc: LibraryNotesShardDocDto,
    resolve: MergePermit,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen) || !isNotesDbPinned(ownerKey)) return;
    const expectedNotesDbName = getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey);
    const notesDb = songNotesDatabase();
    if (notesDb.name !== expectedNotesDbName) return;
    await notesDb.transaction('rw', notesDb.songs, notesDb.comments, notesDb.tags, async () => {
        if (!isSessionStill(ownerKey, gen)) return;
        const existingRows = await notesDb.songs.toArray();
        const combine = shouldMerge(`notes:${shard}`, resolve);
        const byKey = new Map(existingRows.map(row => [row.key, row]));
        const dropKeys: string[] = [];
        for (const row of existingRows) {
            if (!isLocalEntryKey(row.key) && noteShardForKey(row.key) === shard) {
                dropKeys.push(row.key);
            }
        }
        if (!combine && dropKeys.length > 0) {
            await notesDb.songs.bulkDelete(dropKeys);
            await notesDb.comments.where('songKey').anyOf(dropKeys).delete();
        }

        const nextRows: SongNoteRow[] = [];
        const nextComments: SongNoteComment[] = [];
        for (const s of doc.songs ?? []) {
            if (!s?.key || isLocalEntryKey(s.key) || !s.track?.provider || !s.track?.mediaId) continue;
            const comments: SongNoteComment[] = (Array.isArray(s.comments) ? s.comments : []).map(c => ({
                id: c.id,
                songKey: s.key,
                text: String(c.text ?? ''),
                ...(typeof c.at === 'number' && Number.isFinite(c.at) ? { at: c.at } : {}),
                createdAt: typeof c.createdAt === 'number' ? c.createdAt : 0,
                ...(typeof c.editedAt === 'number' && Number.isFinite(c.editedAt) ? { editedAt: c.editedAt } : {}),
            }));
            const existing = combine ? byKey.get(s.key) : undefined;
            if (existing) {
                const local = await notesDb.comments.where('songKey').equals(s.key).toArray();
                const ids = new Map(local.map(c => [c.id, c]));
                for (const comment of comments) {
                    let id = comment.id;
                    for (let n = 1; ids.has(id); n++) {
                        const other = ids.get(id)!;
                        if (comment.text === other.text && comment.at === other.at) break;
                        id = `${comment.id.slice(0, 52)}-copy-${n}`;
                    }
                    if (!ids.has(id)) ids.set(id, { ...comment, id });
                }
                comments.splice(0, comments.length, ...ids.values());
            }
            nextComments.push(...comments);
            nextRows.push({
                key: s.key,
                song: deserializeLibraryTrackToSong(s.track),
                tags: [...new Set([...(existing?.tags ?? []), ...(s.tags ?? [])])],
                tagAddedAt: { ...s.tagAddedAt, ...existing?.tagAddedAt },
                ...summarizeComments(comments),
                updatedAt: typeof s.updatedAt === 'number' ? s.updatedAt : 0,
            });
        }
        if (nextRows.length > 0) await notesDb.songs.bulkPut(nextRows);
        if (nextComments.length > 0) await notesDb.comments.bulkPut(nextComments);
    });
    if (isSessionStill(ownerKey, gen)) {
        notifyRemoteNotes();
    }
}

// ---------- Pull first, then preflight and commit a snapshot of the outbox ----------

type SyncAction = 'sync' | 'resolve' | 'resume';

function isEmpty(status: HaloLibraryStatusDto): boolean {
    return !status.manifestRevision && !status.playlistCount && !status.scratchpadRevision
        && !ALL_NOTE_SHARDS.some(s => status.notesRevisions?.[s]);
}

function hasBeenCleared(status: HaloLibraryStatusDto, state: LibraryJournal): boolean {
    return status.cleared ?? (isEmpty(status) && state.hasBackup);
}

function requireCurrent(state: LibraryJournal): void {
    if (journal !== state || !isOwnerStill(state.owner) || !isPlaylistsDbPinned(state.owner)
        || !isNotesDbPinned(state.owner) || !snapshot.syncEnabled) throw new Error('Library session changed');
}

async function enqueueInitialBackup(state: LibraryJournal): Promise<void> {
    const rows = await readPlaylistRows();
    const work: LibraryWork[] = [];
    for (const row of rows) {
        if (!row.isFavorite || serializePlaylistEntriesForCloud(await readEntryRows(row.id)).length) {
            work.push(`playlist:${row.id}`);
        }
    }
    requireCurrent(state);
    if (serializeScratchpadEntriesForCloud(refreshSharedScratchpad()).length) work.push('scratchpad');
    const notes = await songNotesDatabase().songs.toArray();
    requireCurrent(state);
    const shards = new Set(notes.filter(n => !isLocalEntryKey(n.key) && isOnlineLibrarySong(n.song, n.key))
        .map(n => noteShardForKey(n.key)));
    if (shards.size) work.push('tags');
    for (const shard of shards) work.push(`notes:${shard}`);
    state.mark(work);
}

async function reviewOverlap(state: LibraryJournal, status: HaloLibraryStatusDto,
    manifest: LibraryManifestDocDto | undefined, local: FoliaPlaylistRow[]) {
    const notes = songNotesDatabase();
    let data: [SongNoteRow[], SongNoteComment[]] | undefined;
    await checkLibraryConflicts(state, status, manifest, {
        rows: local, check: () => requireCurrent(state),
        playlist: async id => serializePlaylistEntriesForCloud(await readEntryRows(id)),
        scratchpad: () => serializeScratchpadEntriesForCloud(refreshSharedScratchpad()),
        notes: async shard => {
            data ??= await Promise.all([notes.songs.toArray(), notes.comments.toArray()]);
            return serializeNotesShardForCloud(shard, ...data);
        },
    });
    requireCurrent(state);
}

async function latestReview(state: LibraryJournal, latest: HaloLibraryStatusDto, error: unknown) {
    try {
        requireCurrent(state);
        state.refreshPending();
        if (error instanceof ReviewRequired && sameEdits(error.review.pending, state.pending)
            && latest.manifestRevision === snapshot.manifestRevision && latest.generation === error.review.generation) {
            return error.review;
        }
        // A PUT can lose a race after the initial check. Re-read the winning versions for
        // the preview without retrying the write or applying any of the documents.
        if (!state.pending.size || !latest.allowed || !latest.enabled) return;
        const manifest = await fetchHaloLibraryManifest(state.owner);
        requireCurrent(state);
        if (manifest.revision !== latest.manifestRevision || manifest.generation !== latest.generation) return;
        const rows = await readPlaylistRows();
        requireCurrent(state);
        await reviewOverlap(state, latest, manifest, rows);
    } catch (err) {
        // Without a complete, current preview the only action is to recheck.
        if (err instanceof ReviewRequired) return err.review;
    }
}

async function pullChanges(state: LibraryJournal, status: HaloLibraryStatusDto, resolve: MergePermit) {
    const { owner, revisions: base, pending } = state;
    const gen = ownerGeneration;
    let manifest: LibraryManifestDocDto | undefined;
    if (!base.hydrated || resolve || base.manifestRevision !== status.manifestRevision
        || pending.has('order') || pending.has('tags') || pending.has('all')) {
        manifest = await fetchHaloLibraryManifest(owner);
        requireCurrent(state);
        // A deletion between status and manifest must never look like individual playlist removals.
        if (manifest.generation !== status.generation || manifest.revision !== status.manifestRevision) {
            throw new LibraryConflict();
        }
    }
    const local = manifest ? await readPlaylistRows() : [];
    requireCurrent(state);
    if (!resolve) await reviewOverlap(state, status, manifest, local);
    if (manifest) {
        const localIds = new Set(local.map(canonicalCloudPlaylistId));
        const remoteIds = new Set<string>();
        const previous = Object.keys(base.playlistRevisions);
        for (const meta of manifest.playlists) {
            const id = meta.isFavorite ? FAVORITES_CLOUD_ID : meta.id;
            remoteIds.add(id);
            // A missing local row may be an explicit pending deletion.
            if (base.playlistRevisions[id] === meta.revision && (localIds.has(id) || pending.has(`playlist:${id}`))) continue;
            const doc = await fetchHaloLibraryPlaylist(id, owner);
            requireCurrent(state);
            if (doc.revision !== meta.revision) throw new LibraryConflict();
            await applyRemotePlaylistDoc(owner, gen, doc, resolve, meta);
            requireCurrent(state);
            base.playlistRevisions[id] = doc.revision;
            state.save();
        }
        await reconcileDeletedRemotePlaylists(owner, gen, remoteIds, previous, resolve);
        requireCurrent(state);
        for (const id of previous) if (!remoteIds.has(id)) delete base.playlistRevisions[id];
        await applyRemoteManifestMetadata(owner, gen, manifest);
        requireCurrent(state);
        base.manifestRevision = manifest.revision;
        if (!pending.has('tags')) state.tagKeys = manifest.tags.map(t => t.key);
        state.save();
    }
    if (status.scratchpadRevision !== base.scratchpadRevision) {
        const doc = await fetchHaloLibraryScratchpad(owner);
        requireCurrent(state);
        if (doc.revision !== status.scratchpadRevision) throw new LibraryConflict();
        await applyRemoteScratchpadDoc(owner, gen, doc, resolve);
        requireCurrent(state);
        base.scratchpadRevision = doc.revision;
        state.save();
    }
    for (const shard of ALL_NOTE_SHARDS) {
        if ((status.notesRevisions?.[shard] ?? 0) === (base.notesRevisions[shard] ?? 0)) continue;
        const doc = await fetchHaloLibraryNotesShard(shard, owner);
        requireCurrent(state);
        if (doc.revision !== (status.notesRevisions?.[shard] ?? 0)) throw new LibraryConflict();
        await applyRemoteNotesShardDoc(owner, gen, shard, doc, resolve);
        requireCurrent(state);
        base.notesRevisions[shard] = doc.revision;
        state.save();
    }
    base.hydrated = true;
    state.save();
    return manifest;
}

async function prepareUploads(state: LibraryJournal, status: HaloLibraryStatusDto, manifest?: LibraryManifestDocDto) {
    const { owner, revisions: base } = state;
    const batch = new Map(state.pending);
    const writes: Array<() => Promise<void>> = [];
    if (!batch.size) return writes;
    const rows = await readPlaylistRows();
    requireCurrent(state);
    const local = new Map(rows.map(row => [row.id, row]));
    const projected = new Set(Object.keys(base.playlistRevisions));
    const noteDb = songNotesDatabase();
    const needNotes = batch.has('tags') || ALL_NOTE_SHARDS.some(s => batch.has(`notes:${s}`));
    const [notes, comments, tags] = needNotes ? await Promise.all([
        noteDb.songs.toArray(), noteDb.comments.toArray(), noteDb.tags.orderBy('order').toArray(),
    ]) : [[], [], []];
    requireCurrent(state);

    // Never construct a replacement manifest out of local rows. Only patch the fields
    // touched by the user, on top of a real GET with its own optimistic lock.
    if (batch.has('order') || batch.has('tags')) {
        // Metadata may have been edited while a different document was being pulled.
        // Defer to a pass with a fresh manifest instead of assuming an empty one.
        if (!manifest && !isEmpty(status) && !status.cleared) return writes;
        const latest = manifest ?? { revision: 0, playlists: [], tags: [] };
        const ranks = new Map(rows.map(row => [canonicalCloudPlaylistId(row), row.rank]));
        const playlists = batch.has('order') ? latest.playlists.map(p => ({ ...p, rank: ranks.get(p.id) ?? p.rank })) : latest.playlists;
        const tagMap = new Map(latest.tags.map(t => [t.key, t]));
        if (batch.has('tags')) {
            const used = new Set(notes.filter(n => !isLocalEntryKey(n.key)).flatMap(n => n.tags));
            const known = new Set(state.tagKeys);
            for (const key of known) if (!used.has(key) && !tags.some(t => t.key === key)) tagMap.delete(key);
            for (const tag of tags) if (used.has(tag.key) && (known.has(tag.key) || !tagMap.has(tag.key))) {
                tagMap.set(tag.key, { key: tag.key, name: tag.name, order: tag.order, createdAt: tag.createdAt });
            }
        }
        const nextTags = [...tagMap.values()];
        const changed = playlists.some((p, i) => p.rank !== latest.playlists[i].rank)
            || JSON.stringify(nextTags) !== JSON.stringify(latest.tags);
        const expectedRevision = status.cleared ? status.manifestRevision + 1 : latest.revision;
        const body = { expectedRevision, playlists, tags: nextTags };
        if (changed) {
            checkCount('歌单', playlists.length, status.maxPlaylists);
            checkCount('标签', nextTags.length, 200);
            requestJson(body);
        }
        writes.push(async () => {
            if (changed) {
                // A successful resume returns the actual revision of the newly empty manifest.
                if (status.cleared) body.expectedRevision = base.manifestRevision;
                const saved = await putHaloLibraryManifest(body, owner);
                requireCurrent(state);
                base.manifestRevision = saved.revision;
            }
            state.tagKeys = nextTags.map(t => t.key);
            state.acknowledge(batch, 'order', 'tags');
        });
    }

    for (const key of batch.keys()) {
        if (!key.startsWith('playlist:')) continue;
        const localId = key.slice('playlist:'.length);
        const row = local.get(localId);
        if (!row) {
            projected.delete(localId);
            writes.push(async () => {
                if (localId !== FAVORITES_CLOUD_ID && base.playlistRevisions[localId] !== undefined) {
                    try {
                        await deleteHaloLibraryPlaylist(localId, base.playlistRevisions[localId], owner);
                    } catch (err) {
                        if (!(err instanceof HaloApiError && err.status === 404)) throw err;
                    }
                    requireCurrent(state);
                    delete base.playlistRevisions[localId];
                }
                state.acknowledge(batch, key);
            });
            continue;
        }
        const id = canonicalCloudPlaylistId(row);
        projected.add(id);
        const entries = serializePlaylistEntriesForCloud(await readEntryRows(row.id));
        if (status.maxTracksPerPlaylist > 0 && entries.length > status.maxTracksPerPlaylist) {
            throw new PlaylistLimitError({ name: row.name, playlistId: row.id, count: entries.length, limit: status.maxTracksPerPlaylist });
        }
        requireCurrent(state);
        const body = {
            expectedGeneration: status.generation, expectedRevision: base.playlistRevisions[id] ?? 0,
            name: row.isFavorite ? FAVORITE_PLAYLIST_NAME : row.name,
            isFavorite: row.isFavorite === true, rank: row.rank, createdAt: row.createdAt, updatedAt: row.updatedAt,
            coverUrl: sanitizeCoverUrlForCloud(row.coverUrl), origin: serializeOriginForCloud(row.origin), entries,
        };
        requestJson(body);
        writes.push(async () => {
            const saved = await putHaloLibraryPlaylist(id, body, owner);
            requireCurrent(state);
            // A document PUT tells us nothing about other headers, tags or their revisions.
            base.playlistRevisions[id] = saved.revision;
            state.acknowledge(batch, key);
        });
    }
    checkCount('歌单', projected.size, status.maxPlaylists);
    if (batch.has('scratchpad')) {
        const entries = serializeScratchpadEntriesForCloud(refreshSharedScratchpad());
        checkCount('速记簿', entries.length, 500);
        const body = { expectedGeneration: status.generation, expectedRevision: base.scratchpadRevision, updatedAt: Date.now(), entries };
        requestJson(body);
        writes.push(async () => {
            const saved = await putHaloLibraryScratchpad(body, owner);
            requireCurrent(state);
            base.scratchpadRevision = saved.revision;
            state.acknowledge(batch, 'scratchpad');
        });
    }
    for (const shard of ALL_NOTE_SHARDS) {
        const key = `notes:${shard}` as const;
        if (!batch.has(key)) continue;
        const songs = serializeNotesShardForCloud(shard, notes, comments);
        checkCount('笔记分片', songs.length, 250);
        for (const song of songs) {
            checkCount('单曲标签', song.tags.length, 32);
            checkCount('单曲评论', song.comments.length, 50);
        }
        const body = { expectedGeneration: status.generation, expectedRevision: base.notesRevisions[shard] ?? 0, updatedAt: Date.now(), songs };
        requestJson(body);
        writes.push(async () => {
            const saved = await putHaloLibraryNotesShard(shard, body, owner);
            requireCurrent(state);
            base.notesRevisions[shard] = saved.revision;
            state.acknowledge(batch, key);
        });
    }
    return writes;
}

function generationChanged(state: LibraryJournal, status: HaloLibraryStatusDto): boolean {
    if (status.generation === undefined) return false;
    return state.hasOlderEdits(status.generation)
        || (state.revisions.generation !== status.generation
            && (state.revisions.hydrated || state.hasBackup || state.pending.size > 0));
}

function interruptedClear(status: HaloLibraryStatusDto): boolean {
    if (!status.clearing) return false;
    cancelDebounce();
    updateSnapshot({ status: 'error', clearing: true, canRemoveBackup: true, manifestRevision: status.manifestRevision,
        message: '清空尚未完成，上传已暂停。本机资料保留。' });
    return true;
}

function pauseBackup(state: LibraryJournal, status?: HaloLibraryStatusDto): void {
    cancelDebounce();
    state.paused = true;
    state.lastSyncedAt = undefined;
    state.save();
    updateSnapshot({
        status: 'cleared', canRemoveBackup: false, lastSyncedAt: undefined,
        remoteRestored: Boolean(status && !hasBeenCleared(status, state)),
        ...(status && { usedBytes: status.usedBytes, playlistCount: status.playlistCount, manifestRevision: status.manifestRevision }),
        message: status && !hasBeenCleared(status, state)
            ? '本机仍暂停上传。站点已有备份，点击「恢复备份」将合并两端资料，可能恢复已删除的条目。'
            : '站点备份已清空，自动上传已暂停。本机数据已保留，点击「恢复备份」后再上传。',
    });
}

async function runSync(state: LibraryJournal, action: SyncAction, reviewed: HaloLibrarySyncSnapshot): Promise<void> {
    const { owner } = state;
    let checking = true;
    try {
        if (journal !== state || !isOwnerStill(owner)) return;
        state.refreshForSync();
        updateSnapshot({ lastSyncedAt: state.lastSyncedAt });
        if (typeof navigator !== 'undefined' && navigator.onLine === false) throw new Error('Offline');
        updateSnapshot({ status: 'syncing', message: '正在同步资料库…' });
        const status = await fetchHaloLibraryStatus(owner);
        if (journal !== state || !isOwnerStill(owner)) return;
        checking = false;
        updateSnapshot({
            authenticated: true, enabledOnSite: status.enabled, allowed: status.allowed,
            canRemoveBackup: !status.cleared && Boolean(status.clearing || status.usedBytes || status.playlistCount),
            maxPlaylists: status.maxPlaylists, maxTracksPerPlaylist: status.maxTracksPerPlaylist,
            maxBytes: status.maxBytes, usedBytes: status.usedBytes, playlistCount: status.playlistCount,
            manifestRevision: status.manifestRevision,
        });
        if (interruptedClear(status)) return;
        if (!status.enabled || !status.allowed) {
            updateSnapshot({ status: 'disabled', message: '站点暂未启用或未对当前账号开通云端资料库。' });
            return;
        }
        if (action === 'resume' && (!state.paused || reviewed.status !== 'cleared'
            || reviewed.manifestRevision !== status.manifestRevision
            || reviewed.remoteRestored !== !hasBeenCleared(status, state))) action = 'sync';
        if ((hasBeenCleared(status, state) || state.paused || generationChanged(state, status)) && action !== 'resume') {
            return pauseBackup(state, status);
        }
        if (!snapshot.syncEnabled) {
            updateSnapshot({ status: 'local', message: '自动保存已关闭，歌单与笔记仅保存在当前浏览器。' });
            return;
        }
        await ensureFoliaPlaylistStorage();
        requireCurrent(state);
        // Refresh the preview when a different edit arrived while the confirmation was open.
        if (action === 'resolve' && (!reviewed.review || reviewed.manifestRevision !== status.manifestRevision
            || reviewed.review.generation !== status.generation || !sameEdits(reviewed.review.pending, state.pending))) {
            action = 'sync';
        }
        refreshSharedScratchpad();
        const initial = isEmpty(status) || status.cleared;
        if (action === 'resume') {
            state.revisions = emptyRevisions();
            state.tagKeys = [];
        }
        state.revisions.generation = status.generation ?? 0;
        if (initial || action === 'resume') await enqueueInitialBackup(state);
        requireCurrent(state);
        if (state.pending.has('all')) {
            const batch = new Map(state.pending);
            const rows = await readPlaylistRows();
            requireCurrent(state);
            state.mark(rows.map(r => `playlist:${r.id}` as const));
            state.acknowledge(batch, 'all');
        }
        const permit = action === 'resume' ? new Map(state.pending) : action === 'resolve' ? reviewed.review?.pending : undefined;
        const manifest = initial ? undefined : await pullChanges(state, status, permit);
        requireCurrent(state);
        const writes = await prepareUploads(state, status, manifest);
        requireCurrent(state);
        if (action === 'resume') {
            if (status.cleared) {
                const saved = await putHaloLibraryManifest({ expectedRevision: status.manifestRevision,
                    resumeAfterClear: true, playlists: [], tags: [] }, owner);
                requireCurrent(state);
                state.revisions.manifestRevision = saved.revision;
            }
            state.paused = false;
            state.save();
        }
        for (const write of writes) {
            requireCurrent(state);
            await write();
        }
        requireCurrent(state);
        state.revisions.hydrated = true;
        state.save();
        const latest = writes.length || (action === 'resume' && status.cleared)
            ? await fetchHaloLibraryStatus(owner) : null;
        requireCurrent(state);
        if (latest && interruptedClear(latest)) return;
        if (latest && (hasBeenCleared(latest, state) || generationChanged(state, latest))) return pauseBackup(state, latest);
        state.refreshPending();
        if (state.pending.size) return scheduleDirtyFlush();
        state.lastSyncedAt = Date.now();
        state.save();
        updateSnapshot({
            lastSyncedAt: state.lastSyncedAt,
            usedBytes: latest?.usedBytes ?? status.usedBytes, playlistCount: latest?.playlistCount ?? status.playlistCount,
            manifestRevision: latest?.manifestRevision ?? status.manifestRevision,
            status: 'synced', message: '在线歌单、笔记与速记簿已与站点同步。',
        });
    } catch (err) {
        if (journal !== state || !isOwnerStill(owner)) return;
        if (!snapshot.syncEnabled) {
            updateSnapshot({ status: 'local', message: '自动保存已关闭，歌单与笔记仅保存在当前浏览器。' });
            return;
        }
        if (err instanceof LibraryConflict || isRevisionConflictError(err)) {
            const latest = await fetchHaloLibraryStatus(owner).catch(() => null);
            if (journal !== state || !isOwnerStill(owner)) return;
            if (latest && interruptedClear(latest)) return;
            if (latest && (hasBeenCleared(latest, state) || generationChanged(state, latest))) return pauseBackup(state, latest);
            const review = latest ? await latestReview(state, latest, err) : undefined;
            if (journal !== state || !isOwnerStill(owner)) return;
            updateSnapshot({ status: 'conflict', message: review ? new LibraryConflict().message : '资料有更新，请重新检查。',
                manifestRevision: latest?.manifestRevision ?? snapshot.manifestRevision,
                review, conflict: review?.playlists[0] });
        } else if (err instanceof LibrarySyncError) {
            updateSnapshot({ status: 'error', message: err.message,
                quota: err instanceof PlaylistLimitError ? err.details : undefined });
        } else if (isQuotaExceededError(err)) {
            updateSnapshot({ status: 'error', message: '超出站点资料库上限，本机修改已保留。' });
        } else if (err instanceof HaloApiError && err.status === 401) {
            updateSnapshot({ authenticated: false, allowed: false, status: 'local', message: '登录状态已失效，资料库仅保存在当前浏览器。' });
        } else if (checking && err instanceof HaloApiError && (err.status === 403 || err.status === 404)) {
            updateSnapshot({ enabledOnSite: false, allowed: false, status: 'disabled', message: '站点暂未启用或未对当前账号开通云端资料库。' });
        } else {
            updateSnapshot({ status: checking ? 'offline' : 'error', message: '同步暂不可用，本机修改已保留，联网后可重试。' });
        }
    }
}

function scheduleDirtyFlush(): void {
    const state = journal;
    if (!state || state.paused || snapshot.clearing || !snapshot.syncEnabled || !snapshot.authenticated || snapshot.status === 'disabled') return;
    cancelDebounce();
    updateSnapshot({ status: 'pending', message: '已保存在本机，等待同步…' });
    debounceTimer = globalThis.setTimeout(() => {
        debounceTimer = null;
        if (journal === state && state.pending.size) void triggerHaloLibrarySyncNow();
    }, SYNC_DEBOUNCE_MS);
}

function recordChanges(keys: LibraryWork[]): void {
    if (!keys.length || !journal || !isOwnerStill(journal.owner)) return;
    try {
        journal.mark(keys);
        if (!activeSyncPromise) scheduleDirtyFlush();
    } catch {
        updateSnapshot({ status: 'error', message: '无法保存待同步记录，请释放浏览器存储空间后重试。' });
    }
}

function installLocalWatchers(): void {
    if (watchersInstalled) return;
    watchersInstalled = true;
    subscribeFoliaPlaylists((change: FoliaPlaylistsChange) => {
        if (change.coverOnly || change.remote) return;
        const keys = change.playlistIds.map<LibraryWork>(id => `playlist:${id}`);
        if (change.all) keys.push('all');
        if (change.list && !change.playlistIds.length) keys.push('order');
        recordChanges(keys);
    });
    subscribeSongNotes(songKeys => {
        if (applyingNotes) return;
        const shards = songKeys === 'all' ? ALL_NOTE_SHARDS
            : [...new Set(songKeys.filter(k => !isLocalEntryKey(k)).map(noteShardForKey))];
        if (shards.length) recordChanges(['tags', ...shards.map(s => `notes:${s}` as const)]);
    });
    useScratchpadStore.subscribe((next, prev) => {
        if (!applyingScratchpad && next.entries !== prev.entries) recordChanges(['scratchpad']);
    });
    if (typeof window !== 'undefined') {
        installScratchpadActions();
        window.addEventListener('storage', event => {
            // Events can arrive after another write. Read the current value, never event.newValue.
            if (event.key === getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY)) tryRefreshScratchpad();
        });
        window.addEventListener('online', () => {
            if (journal && snapshot.syncEnabled && (snapshot.status === 'offline' || journal.pending.size)) {
                void triggerHaloLibrarySyncNow();
            }
        });
    }
}

// ---------- Public driver API ----------

const FAVORITE_COVER_REPAIR_LIMIT = 50;

/**
 * Local favorites are the one playlist the adapter can repair on its own: it is a Folia row with
 * the full song snapshots, so a ticket written days ago would be drawn exactly as stored. Re-read
 * a bounded head of it through the current owner. Update only covers still matching the snapshot
 * read before the request, since items can be reordered, edited or removed while it is in flight.
 */
export async function repairHaloFavoriteCovers(): Promise<number> {
    const generation = getActivePrivacyScope().generation;
    const database = foliaPlaylistsDatabase;
    const isCurrent = () => getActivePrivacyScope().generation === generation && database === foliaPlaylistsDatabase;
    try {
        await ensureFoliaPlaylistStorage();
        if (!isCurrent()) return 0;
        const rows = await readPlaylistRows();
        const favorite = rows.find(row => row.isFavorite === true && row.entryCount > 0);
        if (!favorite || !isCurrent()) return 0;
        const entries = await readEntryRows(favorite.id, FAVORITE_COVER_REPAIR_LIMIT);
        if (entries.length === 0 || !isCurrent()) return 0;
        const refreshed = await refreshHaloSongCovers(entries.map(entry => entry.song), {
            isCancelled: () => !isCurrent(),
        });
        const updates = entries.flatMap((entry, index) => {
            const coverUrl = refreshed[index]?.album?.coverUrl;
            return coverUrl && coverUrl !== entry.song.album?.coverUrl ? [{ entry, coverUrl }] : [];
        });
        if (updates.length === 0 || !isCurrent()) return 0;

        return await writeFoliaPlaylists(async write => {
            if (!isCurrent()) return 0;
            const playlist = await readPlaylistRow(favorite.id);
            if (!playlist?.isFavorite || !isCurrent()) return 0;
            const currentRows = await database.entries.bulkGet(updates.map(update => [favorite.id, update.entry.key]));
            const changed = currentRows.flatMap((row, index) => {
                const { entry, coverUrl } = updates[index];
                if (!row || row.song.album?.coverUrl !== entry.song.album?.coverUrl) return [];
                return [{ ...row, song: { ...row.song, album: { ...row.song.album, coverUrl } } }];
            });
            if (changed.length === 0 || !isCurrent()) return 0;
            await database.entries.bulkPut(changed);
            if (!isCurrent()) throw new Error('Cover refresh owner changed');
            const currentSummary = await withFreshCover(playlist);
            if (!isCurrent()) throw new Error('Cover refresh owner changed');
            await putPlaylistRow(write, currentSummary);
            return changed.length;
        }, { coverOnly: true });
    } catch {
        return 0;
    }
}

export async function initHaloLibrarySyncDriver(): Promise<void> {
    installLocalWatchers();
    // Boot repair runs for guests too: their favorites never come back through a cloud pull.
    void repairHaloFavoriteCovers();
    const ownerKey = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const rt = getHaloRuntimeConfig();
    const syncEnabled = readLibrarySyncEnabled();
    const isAuthed = ownerKey !== 'guest' || rt.authenticated;
    if (!isAuthed || ownerKey === 'guest') {
        tryRefreshScratchpad();
        updateSnapshot({
            authenticated: false, lastSyncedAt: undefined,
            enabledOnSite: false,
            allowed: false,
            syncEnabled,
            status: 'local',
            message: '未登录 Halo，歌单与笔记仅保存在当前浏览器。',
            usedBytes: 0,
            playlistCount: 0,
            manifestRevision: 0,
        });
        return;
    }
    updateSnapshot({ authenticated: true, syncEnabled, allowed: false, canRemoveBackup: false, lastSyncedAt: undefined, status: 'loading', message: '正在检查站点存储…' });
    const scratchpadReady = tryRefreshScratchpad();
    try {
        if (journal?.owner !== ownerKey) journal = new LibraryJournal(ownerKey);
    } catch {
        updateSnapshot({ status: 'error', message: '无法读取本机待同步记录，已暂停同步。' });
        return;
    }
    if (scratchpadReady) await startSync('sync');
}

// Serialize tabs sharing the same IndexedDB. Server revisions remain authoritative without Web Locks.
function withLibraryLock(state: LibraryJournal, operation: () => Promise<void>): Promise<void> {
    if (typeof navigator === 'undefined' || !navigator.locks) return operation();
    return navigator.locks.request(`halo-library:${state.owner}`, operation);
}

async function startSync(action: SyncAction): Promise<void> {
    const reviewed = snapshot;
    const state = journal;
    if (!state || !isOwnerStill(state.owner)) return;
    while (activeSyncPromise) {
        await activeSyncPromise;
        if (journal !== state || !isOwnerStill(state.owner)) return;
    }
    cancelDebounce();
    const run = withLibraryLock(state, () => runSync(state, action, reviewed));
    activeSyncPromise = run;
    try {
        await run;
    } finally {
        if (activeSyncPromise === run) activeSyncPromise = null;
    }
}

export function triggerHaloLibrarySyncNow(): Promise<void> {
    return startSync('sync');
}

export function resolveHaloLibraryConflict(): Promise<void> {
    return startSync('resolve');
}

export function resumeHaloLibraryBackup(): Promise<void> {
    if (!journal?.paused) return Promise.resolve();
    if (!snapshot.syncEnabled) {
        try { window.localStorage.setItem(LIBRARY_SYNC_ENABLED_KEY, 'true'); } catch { /* session only */ }
        updateSnapshot({ syncEnabled: true });
    }
    return startSync('resume');
}

export function setHaloLibrarySyncEnabled(enabled: boolean): void {
    try {
        window.localStorage.setItem(LIBRARY_SYNC_ENABLED_KEY, String(enabled));
    } catch {
        // The preference still applies to this session.
    }
    updateSnapshot({ syncEnabled: enabled });
    if (!enabled) {
        cancelDebounce();
        updateSnapshot({ status: 'local', message: '自动保存已关闭，歌单与笔记仅保存在当前浏览器。' });
    } else if (journal?.paused) {
        pauseBackup(journal);
    } else {
        void triggerHaloLibrarySyncNow();
    }
}

export async function clearHaloCloudLibrary(expectedRevision = snapshot.manifestRevision): Promise<void> {
    const state = journal;
    if (!state || !isOwnerStill(state.owner)) return;
    while (activeSyncPromise) {
        await activeSyncPromise;
        if (journal !== state || !isOwnerStill(state.owner)) return;
    }
    cancelDebounce();
    updateSnapshot({ status: 'syncing', message: '正在清空站点备份…' });
    const run = withLibraryLock(state, async () => {
        if (journal !== state || !isOwnerStill(state.owner)) return;
        state.refreshForSync();
        const result = await deleteHaloLibraryManifest(expectedRevision, state.owner);
        if (journal !== state || !isOwnerStill(state.owner)) return;
        updateSnapshot({ usedBytes: 0, playlistCount: 0, manifestRevision: result.manifestRevision ?? 0 });
        pauseBackup(state);
    }).catch(async err => {
        if (journal !== state || !isOwnerStill(state.owner)) return;
        const latest = await fetchHaloLibraryStatus(state.owner).catch(() => null);
        if (journal !== state || !isOwnerStill(state.owner)) return;
        if (latest && interruptedClear(latest)) return;
        if (latest?.cleared) return pauseBackup(state, latest);
        updateSnapshot({ status: 'error', manifestRevision: latest?.manifestRevision ?? expectedRevision,
            message: isRevisionConflictError(err) ? '站点备份已更新，请重新确认清空。' : '清空失败，请稍后重试。' });
    });
    activeSyncPromise = run;
    try {
        await run;
    } finally {
        if (activeSyncPromise === run) activeSyncPromise = null;
    }
}

export async function handleHaloLibrarySyncOwnerChange(nextOwnerKey: string): Promise<void> {
    ownerGeneration += 1;
    cancelDebounce();
    journal = undefined;
    activeSyncPromise = null;
    if (normalizeOwnerKey(nextOwnerKey) === 'guest') {
        tryRefreshScratchpad();
        updateSnapshot({
            authenticated: false, enabledOnSite: false, allowed: false, lastSyncedAt: undefined, status: 'local',
            message: '未登录 Halo，歌单与笔记仅保存在当前浏览器。',
            usedBytes: 0, playlistCount: 0, manifestRevision: 0,
        });
        return;
    }
    await initHaloLibrarySyncDriver();
}


export function resetHaloLibrarySyncForTests(): void {
    ownerGeneration += 1;
    cancelDebounce();
    journal = undefined;
    scratchpadSource = undefined;
    activeSyncPromise = null;
    snapshot = {
        authenticated: false,
        enabledOnSite: false,
        allowed: false,
        syncEnabled: true,
        status: 'local',
        message: '',
        maxPlaylists: 0,
        maxTracksPerPlaylist: 0,
        maxBytes: 0,
        usedBytes: 0,
        playlistCount: 0,
        manifestRevision: 0,
    };
}
