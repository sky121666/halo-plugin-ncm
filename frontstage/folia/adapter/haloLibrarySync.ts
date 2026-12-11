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
    replaceEntryRows,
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
    useScratchpadStore,
    type ScratchpadEntry,
} from '../stores/useScratchpadStore';
import type { SongResult } from '../types';
import type { FoliaPlaylistEntry, FoliaPlaylistOrigin } from '../types/foliaPlaylist';
import { getHaloRuntimeConfig, HaloApiError, haloFetchJson } from './haloApi';
import { refreshHaloSongCovers } from './haloCoverRefresh';
import {
    encodeOwnerKey,
    getActivePrivacyScope,
    getScopedDatabaseName,
    getScopedLocalStorageKey,
    normalizeOwnerKey,
} from './haloPrivacyScope';
import { decodeResourceRef, encodeResourceRef } from './resourceRef';

export const LIBRARY_SYNC_ENABLED_KEY = 'halo_music_library_sync_enabled';
const LIBRARY_REVS_PREFIX = 'halo_music_lib_revs_v1::';
const SYNC_DEBOUNCE_MS = 1200;
export const FAVORITES_CLOUD_ID = 'favorites';
const ALL_NOTE_SHARDS: readonly (0 | 1 | 2 | 3)[] = [0, 1, 2, 3];

// ---------- Exact backend wire DTOs ----------

export interface LibraryTrackItem {
    key: string;
    encodedRef: string;
    provider: string;
    serverId: string | null;
    mediaId: string;
    title: string;
    artists: Array<{ id: string; name: string }>;
    album: { id: string; title: string } | null;
    durationMs: number;
    coverUrl: string | null;
    coverRef?: string | null;
    opaqueIds?: Record<string, string>;
}

export interface LibraryPlaylistOriginDto {
    sourceId: string;
    collectionId: string;
    name: string;
    collectionType?: 'playlist' | 'album';
}

export interface LibraryManifestPlaylistDto {
    id: string;
    name: string;
    isFavorite: boolean;
    rank: number;
    trackCount: number;
    revision: number;
    createdAt: number;
    updatedAt: number;
    coverUrl: string | null;
    origin: LibraryPlaylistOriginDto | null;
}

export interface LibraryTagDto {
    key: string;
    name: string;
    order: number;
    createdAt: number;
}

export interface HaloLibraryStatusDto {
    enabled: boolean;
    allowed: boolean;
    audience: string;
    maxPlaylists: number;
    maxTracksPerPlaylist: number;
    maxBytes: number;
    usedBytes: number;
    playlistCount: number;
    manifestRevision: number;
    scratchpadRevision: number;
    notesRevisions: Record<string, number>;
}

export interface LibraryManifestDocDto {
    revision: number;
    updatedAt: number | string | null;
    playlists: LibraryManifestPlaylistDto[];
    tags: LibraryTagDto[];
    scratchpadRevision: number;
    notesRevisions: Record<string, number>;
    usedBytes: number;
}

export interface LibraryPlaylistEntryDto {
    key: string;
    pos: number;
    addedAt: number;
    fromOrigin?: boolean;
    track: LibraryTrackItem;
}

export interface LibraryPlaylistDocDto {
    id: string;
    revision: number;
    name: string;
    isFavorite: boolean;
    rank: number;
    updatedAt: number;
    origin: LibraryPlaylistOriginDto | null;
    entries: LibraryPlaylistEntryDto[];
    manifestRevision?: number;
}

export interface LibraryScratchpadEntryDto {
    key: string;
    addedAt: number;
    originLabel?: string | null;
    track: LibraryTrackItem;
}

export interface LibraryScratchpadDocDto {
    revision: number;
    updatedAt: number;
    entries: LibraryScratchpadEntryDto[];
}

export interface LibraryNoteCommentDto {
    id: string;
    text: string;
    at?: number | null;
    createdAt: number;
    editedAt?: number | null;
}

export interface LibraryNoteSongDto {
    key: string;
    tags: string[];
    tagAddedAt: Record<string, number>;
    updatedAt: number;
    track: LibraryTrackItem;
    comments: LibraryNoteCommentDto[];
}

export interface LibraryNotesShardDocDto {
    shard: number;
    revision: number;
    updatedAt: number;
    songs: LibraryNoteSongDto[];
}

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

interface CachedLibraryRevisions {
    hydrated: boolean;
    manifestRevision: number;
    playlistRevisions: Record<string, number>;
    scratchpadRevision: number;
    notesRevisions: Record<string, number>;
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
        if (typeof maxTracks === 'number' && maxTracks > 0 && out.length >= maxTracks) {
            break;
        }
    }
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
        if (out.length >= SCRATCHPAD_CAPACITY) break;
    }
    for (const entry of existing) {
        if (!isLocalEntryKey(entry.key) || seen.has(entry.key)) continue;
        if (out.length >= SCRATCHPAD_CAPACITY) break;
        seen.add(entry.key);
        out.push(entry);
    }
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

function emptyRevisions(): CachedLibraryRevisions {
    return {
        hydrated: false,
        manifestRevision: 0,
        playlistRevisions: {},
        scratchpadRevision: 0,
        notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
    };
}

function revStorageKey(ownerKey: string): string {
    return `${LIBRARY_REVS_PREFIX}${encodeOwnerKey(ownerKey)}`;
}

function readCachedRevisions(ownerKey: string): CachedLibraryRevisions {
    if (typeof window === 'undefined') return emptyRevisions();
    try {
        const raw = window.localStorage.getItem(revStorageKey(ownerKey));
        if (!raw) return emptyRevisions();
        const parsed = JSON.parse(raw) as Partial<CachedLibraryRevisions>;
        return {
            hydrated: parsed.hydrated === true,
            manifestRevision: typeof parsed.manifestRevision === 'number' ? parsed.manifestRevision : 0,
            playlistRevisions: parsed.playlistRevisions && typeof parsed.playlistRevisions === 'object'
                ? { ...parsed.playlistRevisions }
                : {},
            scratchpadRevision: typeof parsed.scratchpadRevision === 'number' ? parsed.scratchpadRevision : 0,
            notesRevisions: {
                '0': typeof parsed.notesRevisions?.['0'] === 'number' ? parsed.notesRevisions['0'] : 0,
                '1': typeof parsed.notesRevisions?.['1'] === 'number' ? parsed.notesRevisions['1'] : 0,
                '2': typeof parsed.notesRevisions?.['2'] === 'number' ? parsed.notesRevisions['2'] : 0,
                '3': typeof parsed.notesRevisions?.['3'] === 'number' ? parsed.notesRevisions['3'] : 0,
            },
        };
    } catch {
        return emptyRevisions();
    }
}

function writeCachedRevisions(ownerKey: string, revs: CachedLibraryRevisions): void {
    if (typeof window === 'undefined') return;
    try {
        window.localStorage.setItem(revStorageKey(ownerKey), JSON.stringify(revs));
    } catch {
        // ignore quota errors
    }
}

function readLibrarySyncEnabled(): boolean {
    if (typeof window === 'undefined') return true;
    try {
        return window.localStorage.getItem(LIBRARY_SYNC_ENABLED_KEY) !== 'false';
    } catch {
        return true;
    }
}

// ---------- Wire API helpers ----------

function libraryBase(): string {
    return `${getHaloRuntimeConfig().ucBase}/library`;
}

function libraryOwnerHeaders(expectedOwner?: string): HeadersInit {
    const owner = normalizeOwnerKey(expectedOwner ?? getActivePrivacyScope().ownerKey);
    return owner !== 'guest' ? { 'X-Music-Expected-Owner': owner } : {};
}

export async function fetchHaloLibraryStatus(expectedOwner?: string): Promise<HaloLibraryStatusDto> {
    return haloFetchJson<HaloLibraryStatusDto>(`${libraryBase()}/status/me`, {
        cache: 'no-store',
        headers: libraryOwnerHeaders(expectedOwner),
    });
}

export async function fetchHaloLibraryManifest(expectedOwner?: string): Promise<LibraryManifestDocDto> {
    return haloFetchJson<LibraryManifestDocDto>(`${libraryBase()}/manifest/doc`, {
        cache: 'no-store',
        headers: libraryOwnerHeaders(expectedOwner),
    });
}

export async function putHaloLibraryManifest(
    body: {
        expectedRevision: number;
        playlists: LibraryManifestPlaylistDto[];
        tags: LibraryTagDto[];
    },
    expectedOwner?: string,
): Promise<LibraryManifestDocDto> {
    return haloFetchJson<LibraryManifestDocDto>(`${libraryBase()}/manifest/doc`, {
        method: 'PUT',
        headers: libraryOwnerHeaders(expectedOwner),
        body: JSON.stringify(body),
    });
}

export async function deleteHaloLibraryManifest(expectedOwner?: string): Promise<{ deleted: boolean }> {
    return haloFetchJson<{ deleted: boolean }>(`${libraryBase()}/manifest/doc`, {
        method: 'DELETE',
        headers: libraryOwnerHeaders(expectedOwner),
    });
}

export async function fetchHaloLibraryPlaylist(cloudId: string, expectedOwner?: string): Promise<LibraryPlaylistDocDto> {
    return haloFetchJson<LibraryPlaylistDocDto>(
        `${libraryBase()}/playlists/${encodeURIComponent(cloudId)}/doc`,
        { cache: 'no-store', headers: libraryOwnerHeaders(expectedOwner) },
    );
}

export async function putHaloLibraryPlaylist(
    cloudId: string,
    body: {
        expectedRevision: number;
        name: string;
        isFavorite: boolean;
        rank: number;
        updatedAt: number;
        origin: LibraryPlaylistOriginDto | null;
        entries: LibraryPlaylistEntryDto[];
    },
    expectedOwner?: string,
): Promise<LibraryPlaylistDocDto> {
    return haloFetchJson<LibraryPlaylistDocDto>(
        `${libraryBase()}/playlists/${encodeURIComponent(cloudId)}/doc`,
        { method: 'PUT', headers: libraryOwnerHeaders(expectedOwner), body: JSON.stringify(body) },
    );
}

export async function deleteHaloLibraryPlaylist(
    cloudId: string,
    expectedOwner?: string,
): Promise<{ deleted: boolean; manifestRevision?: number }> {
    return haloFetchJson<{ deleted: boolean; manifestRevision?: number }>(
        `${libraryBase()}/playlists/${encodeURIComponent(cloudId)}/doc`,
        { method: 'DELETE', headers: libraryOwnerHeaders(expectedOwner) },
    );
}

export async function fetchHaloLibraryScratchpad(expectedOwner?: string): Promise<LibraryScratchpadDocDto> {
    return haloFetchJson<LibraryScratchpadDocDto>(`${libraryBase()}/scratchpad/doc`, {
        cache: 'no-store',
        headers: libraryOwnerHeaders(expectedOwner),
    });
}

export async function putHaloLibraryScratchpad(
    body: {
        expectedRevision: number;
        updatedAt: number;
        entries: LibraryScratchpadEntryDto[];
    },
    expectedOwner?: string,
): Promise<LibraryScratchpadDocDto> {
    return haloFetchJson<LibraryScratchpadDocDto>(`${libraryBase()}/scratchpad/doc`, {
        method: 'PUT',
        headers: libraryOwnerHeaders(expectedOwner),
        body: JSON.stringify(body),
    });
}

export async function fetchHaloLibraryNotesShard(shard: 0 | 1 | 2 | 3, expectedOwner?: string): Promise<LibraryNotesShardDocDto> {
    return haloFetchJson<LibraryNotesShardDocDto>(`${libraryBase()}/notes/${shard}/doc`, {
        cache: 'no-store',
        headers: libraryOwnerHeaders(expectedOwner),
    });
}

export async function putHaloLibraryNotesShard(
    shard: 0 | 1 | 2 | 3,
    body: {
        expectedRevision: number;
        updatedAt: number;
        songs: LibraryNoteSongDto[];
    },
    expectedOwner?: string,
): Promise<LibraryNotesShardDocDto> {
    return haloFetchJson<LibraryNotesShardDocDto>(`${libraryBase()}/notes/${shard}/doc`, {
        method: 'PUT',
        headers: libraryOwnerHeaders(expectedOwner),
        body: JSON.stringify(body),
    });
}

// ---------- Reactive singleton state ----------

let watchersInstalled = false;
let applyingRemote = false;
let debounceTimer: ReturnType<typeof setTimeout> | null = null;
let activeSyncPromise: Promise<void> | null = null;
let ownerGeneration = 0;

const dirtyPlaylistIds = new Set<string>();
let dirtyManifest = false;
let dirtyScratchpad = false;
const dirtyNoteShards = new Set<0 | 1 | 2 | 3>();
const lastPushedFingerprints = new Map<string, string>();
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
    snapshot = { ...snapshot, ...patch };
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

function clearDirtyState(): void {
    dirtyPlaylistIds.clear();
    dirtyManifest = false;
    dirtyScratchpad = false;
    dirtyNoteShards.clear();
}

function cancelDebounce(): void {
    if (debounceTimer !== null) {
        globalThis.clearTimeout(debounceTimer);
        debounceTimer = null;
    }
}

function hasDirtyWork(): boolean {
    return dirtyPlaylistIds.size > 0 || dirtyManifest || dirtyScratchpad || dirtyNoteShards.size > 0;
}

function isSyncActive(): boolean {
    return snapshot.authenticated && snapshot.enabledOnSite && snapshot.allowed && snapshot.syncEnabled;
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

async function withApplyingRemote<T>(fn: () => Promise<T>): Promise<T> {
    applyingRemote = true;
    try {
        return await fn();
    } finally {
        applyingRemote = false;
    }
}

async function applyRemotePlaylistDoc(
    ownerKey: string,
    gen: number,
    doc: LibraryPlaylistDocDto,
    manifestMeta?: LibraryManifestPlaylistDto,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    const expectedDbName = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, ownerKey);
    await withApplyingRemote(async () => {
        await writeFoliaPlaylists(async write => {
            const plDb = foliaPlaylistsDatabase;
            if (!isSessionStill(ownerKey, gen) || plDb.name !== expectedDbName) return;
            const rows = await readPlaylistRows();
            const isFav = doc.isFavorite === true || doc.id === FAVORITES_CLOUD_ID;
            const existing = isFav
                ? rows.find(r => r.isFavorite === true)
                : rows.find(r => r.id === doc.id);
            const localId = existing?.id ?? (isFav ? rows.find(r => r.isFavorite)?.id ?? FAVORITES_CLOUD_ID : doc.id);
            const existingEntries = existing ? await readEntryRows(localId) : [];
            const merged = mergeRemotePlaylistEntriesWithLocal(existingEntries, doc.entries ?? []);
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
                rank,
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
    });
}

async function reconcileDeletedRemotePlaylists(
    ownerKey: string,
    gen: number,
    remoteIds: ReadonlySet<string>,
    previouslySyncedIds: readonly string[],
): Promise<void> {
    const removedCloudIds = previouslySyncedIds.filter(
        id => id !== FAVORITES_CLOUD_ID && !remoteIds.has(id),
    );
    if (removedCloudIds.length === 0) return;
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    const expectedDbName = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, ownerKey);
    await withApplyingRemote(async () => {
        await writeFoliaPlaylists(async write => {
            const plDb = foliaPlaylistsDatabase;
            if (!isSessionStill(ownerKey, gen) || plDb.name !== expectedDbName) return;
            for (const cloudId of removedCloudIds) {
                const existing = await readPlaylistRow(cloudId);
                if (!existing || existing.isFavorite) continue;
                const entries = await readEntryRows(existing.id);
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
    await withApplyingRemote(async () => {
        // 1. Update local playlist ranks/names/origins when manifest updated without full entry fetch
        await writeFoliaPlaylists(async write => {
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
                const nextName = local.isFavorite ? local.name : (meta.name || local.name);
                const nextRank = typeof meta.rank === 'number' ? meta.rank : local.rank;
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
            for (const oldTag of existingTags) {
                if (localTagKeys.has(oldTag.key) && !nextTags.has(oldTag.key)) {
                    nextTags.set(oldTag.key, oldTag);
                }
            }
            await notesDb.tags.clear();
            if (nextTags.size > 0) {
                await notesDb.tags.bulkPut(Array.from(nextTags.values()));
            }
        });
        if (isSessionStill(ownerKey, gen)) {
            emitSongNotesChange('all');
        }
    });
}

async function applyRemoteScratchpadDoc(
    ownerKey: string,
    gen: number,
    doc: LibraryScratchpadDocDto,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen)) return;
    await withApplyingRemote(async () => {
        if (!isSessionStill(ownerKey, gen)) return;
        const current = useScratchpadStore.getState().entries;
        const merged = mergeRemoteScratchpadWithLocal(current, doc.entries ?? []);
        useScratchpadStore.setState({ entries: merged });
        try {
            const scopedKey = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, ownerKey);
            if (typeof window !== 'undefined' && window.localStorage) {
                window.localStorage.setItem(scopedKey, JSON.stringify({ version: 1, entries: merged }));
            } else {
                setStoredString(SCRATCHPAD_STORAGE_KEY, JSON.stringify({ version: 1, entries: merged }));
            }
        } catch {
            // ignore quota failure
        }
    });
}

async function applyRemoteNotesShardDoc(
    ownerKey: string,
    gen: number,
    shard: 0 | 1 | 2 | 3,
    doc: LibraryNotesShardDocDto,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen) || !isNotesDbPinned(ownerKey)) return;
    const expectedNotesDbName = getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey);
    await withApplyingRemote(async () => {
        if (!isSessionStill(ownerKey, gen)) return;
        const notesDb = songNotesDatabase();
        if (notesDb.name !== expectedNotesDbName) return;
        await notesDb.transaction('rw', notesDb.songs, notesDb.comments, notesDb.tags, async () => {
            if (!isSessionStill(ownerKey, gen)) return;
            const existingRows = await notesDb.songs.toArray();
            const dropKeys: string[] = [];
            for (const row of existingRows) {
                if (!isLocalEntryKey(row.key) && noteShardForKey(row.key) === shard) {
                    dropKeys.push(row.key);
                }
            }
            if (dropKeys.length > 0) {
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
                nextComments.push(...comments);
                nextRows.push({
                    key: s.key,
                    song: deserializeLibraryTrackToSong(s.track),
                    tags: Array.isArray(s.tags) ? s.tags.filter((tk): tk is string => typeof tk === 'string') : [],
                    tagAddedAt: s.tagAddedAt && typeof s.tagAddedAt === 'object' ? { ...s.tagAddedAt } : {},
                    ...summarizeComments(comments),
                    updatedAt: typeof s.updatedAt === 'number' ? s.updatedAt : 0,
                });
            }
            if (nextRows.length > 0) await notesDb.songs.bulkPut(nextRows);
            if (nextComments.length > 0) await notesDb.comments.bulkPut(nextComments);
        });
        if (isSessionStill(ownerKey, gen)) {
            emitSongNotesChange('all');
        }
    });
}

// ---------- Push / Pull routines ----------

async function buildLocalManifestPayload(
    ownerKey: string,
    gen: number,
    revs: CachedLibraryRevisions,
    maxPlaylists: number,
    maxTracks: number,
): Promise<{ playlists: LibraryManifestPlaylistDto[]; tags: LibraryTagDto[] } | null> {
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey) || !isNotesDbPinned(ownerKey)) {
        return null;
    }
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return null;
    const rows = await readPlaylistRows();
    const notesDb = songNotesDatabase();
    if (!isSessionStill(ownerKey, gen) || notesDb.name !== getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey)) {
        return null;
    }
    const [allTags, allNoteRows] = await Promise.all([
        notesDb.tags.orderBy('order').toArray(),
        notesDb.songs.toArray(),
    ]);
    if (!isSessionStill(ownerKey, gen)) return null;

    const playlists: LibraryManifestPlaylistDto[] = [];
    for (const row of rows) {
        const cloudId = canonicalCloudPlaylistId(row);
        const entryRows = await readEntryRows(row.id);
        if (!isSessionStill(ownerKey, gen)) return null;
        const onlineEntries = serializePlaylistEntriesForCloud(entryRows, maxTracks || undefined);
        playlists.push({
            id: cloudId,
            name: row.isFavorite ? FAVORITE_PLAYLIST_NAME : row.name,
            isFavorite: row.isFavorite === true,
            rank: row.rank,
            trackCount: onlineEntries.length,
            revision: revs.playlistRevisions[cloudId] ?? 0,
            createdAt: row.createdAt,
            updatedAt: row.updatedAt,
            coverUrl: sanitizeCoverUrlForCloud(row.coverUrl),
            origin: serializeOriginForCloud(row.origin),
        });
        if (maxPlaylists > 0 && playlists.length >= maxPlaylists) break;
    }

    const onlineTagKeys = new Set<string>();
    for (const row of allNoteRows) {
        if (!isLocalEntryKey(row.key)) {
            for (const tk of row.tags) onlineTagKeys.add(tk);
        }
    }
    const tags: LibraryTagDto[] = allTags
        .filter(tag => onlineTagKeys.has(tag.key))
        .map(tag => ({
            key: tag.key,
            name: tag.name,
            order: tag.order,
            createdAt: tag.createdAt,
        }));

    return { playlists, tags };
}

async function pushOnePlaylist(
    ownerKey: string,
    gen: number,
    localId: string,
    revs: CachedLibraryRevisions,
    maxTracks: number,
): Promise<{ conflict: boolean }> {
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return { conflict: false };
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return { conflict: false };
    const row = await readPlaylistRow(localId);
    if (!isSessionStill(ownerKey, gen)) return { conflict: false };
    if (!row) {
        // Playlist was deleted locally — remove from cloud if previously synced
        if (localId !== FAVORITES_CLOUD_ID && revs.playlistRevisions[localId] !== undefined) {
            try {
                const res = await deleteHaloLibraryPlaylist(localId, ownerKey);
                if (!isSessionStill(ownerKey, gen)) return { conflict: false };
                delete revs.playlistRevisions[localId];
                lastPushedFingerprints.delete(`pl:${ownerKey}:${localId}`);
                if (typeof res.manifestRevision === 'number') {
                    revs.manifestRevision = res.manifestRevision;
                }
            } catch (err) {
                if (!isSessionStill(ownerKey, gen)) return { conflict: false };
                if (err instanceof HaloApiError && err.status === 404) {
                    delete revs.playlistRevisions[localId];
                } else {
                    throw err;
                }
            }
        }
        return { conflict: false };
    }

    const cloudId = canonicalCloudPlaylistId(row);
    const entryRows = await readEntryRows(row.id);
    if (!isSessionStill(ownerKey, gen)) return { conflict: false };
    const entries = serializePlaylistEntriesForCloud(entryRows, maxTracks || undefined);
    const body = {
        name: row.isFavorite ? FAVORITE_PLAYLIST_NAME : row.name,
        isFavorite: row.isFavorite === true,
        rank: row.rank,
        updatedAt: row.updatedAt,
        origin: serializeOriginForCloud(row.origin),
        entries,
    };
    const fpKey = `pl:${ownerKey}:${cloudId}`;
    const fp = JSON.stringify({ ...body, updatedAt: 0 });
    if (lastPushedFingerprints.get(fpKey) === fp && revs.playlistRevisions[cloudId] !== undefined) {
        return { conflict: false };
    }

    try {
        const saved = await putHaloLibraryPlaylist(
            cloudId,
            { expectedRevision: revs.playlistRevisions[cloudId] ?? 0, ...body },
            ownerKey,
        );
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        revs.playlistRevisions[cloudId] = saved.revision;
        if (typeof saved.manifestRevision === 'number') {
            revs.manifestRevision = saved.manifestRevision;
        }
        lastPushedFingerprints.set(fpKey, fp);
        return { conflict: false };
    } catch (err) {
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        if (isRevisionConflictError(err)) {
            const latest = await fetchHaloLibraryPlaylist(cloudId, ownerKey);
            if (!isSessionStill(ownerKey, gen)) return { conflict: true };
            await applyRemotePlaylistDoc(ownerKey, gen, latest);
            if (!isSessionStill(ownerKey, gen)) return { conflict: true };
            revs.playlistRevisions[cloudId] = latest.revision;
            if (typeof latest.manifestRevision === 'number') {
                revs.manifestRevision = latest.manifestRevision;
            }
            lastPushedFingerprints.delete(fpKey);
            return { conflict: true };
        }
        throw err;
    }
}

async function pushManifestDoc(
    ownerKey: string,
    gen: number,
    revs: CachedLibraryRevisions,
    maxPlaylists: number,
    maxTracks: number,
): Promise<{ conflict: boolean }> {
    const payload = await buildLocalManifestPayload(ownerKey, gen, revs, maxPlaylists, maxTracks);
    if (!payload || !isSessionStill(ownerKey, gen)) return { conflict: false };
    const fpKey = `manifest:${ownerKey}`;
    const fp = JSON.stringify(payload);
    if (lastPushedFingerprints.get(fpKey) === fp && revs.manifestRevision > 0) {
        return { conflict: false };
    }
    try {
        const saved = await putHaloLibraryManifest(
            { expectedRevision: revs.manifestRevision, ...payload },
            ownerKey,
        );
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        revs.manifestRevision = saved.revision;
        for (const p of saved.playlists ?? []) {
            revs.playlistRevisions[p.isFavorite ? FAVORITES_CLOUD_ID : p.id] = p.revision;
        }
        lastPushedFingerprints.set(fpKey, fp);
        updateSnapshot({
            usedBytes: typeof saved.usedBytes === 'number' ? saved.usedBytes : snapshot.usedBytes,
            playlistCount: (saved.playlists ?? []).length,
            manifestRevision: saved.revision,
        });
        return { conflict: false };
    } catch (err) {
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        if (isRevisionConflictError(err)) {
            const latest = await fetchHaloLibraryManifest(ownerKey);
            if (!isSessionStill(ownerKey, gen)) return { conflict: true };
            await pullChangedFromManifest(ownerKey, gen, latest, revs);
            lastPushedFingerprints.delete(fpKey);
            return { conflict: true };
        }
        throw err;
    }
}

async function pushScratchpadDoc(
    ownerKey: string,
    gen: number,
    revs: CachedLibraryRevisions,
): Promise<{ conflict: boolean }> {
    if (!isSessionStill(ownerKey, gen)) return { conflict: false };
    const entries = serializeScratchpadEntriesForCloud(useScratchpadStore.getState().entries);
    const fpKey = `scratch:${ownerKey}`;
    const fp = JSON.stringify(entries);
    if (lastPushedFingerprints.get(fpKey) === fp && revs.scratchpadRevision > 0) {
        return { conflict: false };
    }
    try {
        const saved = await putHaloLibraryScratchpad(
            { expectedRevision: revs.scratchpadRevision, updatedAt: Date.now(), entries },
            ownerKey,
        );
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        revs.scratchpadRevision = saved.revision;
        lastPushedFingerprints.set(fpKey, fp);
        return { conflict: false };
    } catch (err) {
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        if (isRevisionConflictError(err)) {
            const latest = await fetchHaloLibraryScratchpad(ownerKey);
            if (!isSessionStill(ownerKey, gen)) return { conflict: true };
            await applyRemoteScratchpadDoc(ownerKey, gen, latest);
            if (!isSessionStill(ownerKey, gen)) return { conflict: true };
            revs.scratchpadRevision = latest.revision;
            lastPushedFingerprints.delete(fpKey);
            return { conflict: true };
        }
        throw err;
    }
}

async function pushNotesShardDoc(
    ownerKey: string,
    gen: number,
    shard: 0 | 1 | 2 | 3,
    revs: CachedLibraryRevisions,
): Promise<{ conflict: boolean }> {
    if (!isSessionStill(ownerKey, gen) || !isNotesDbPinned(ownerKey)) return { conflict: false };
    const notesDb = songNotesDatabase();
    if (notesDb.name !== getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey)) return { conflict: false };
    const [rows, comments] = await Promise.all([
        notesDb.songs.toArray(),
        notesDb.comments.toArray(),
    ]);
    if (!isSessionStill(ownerKey, gen)) return { conflict: false };
    const songs = serializeNotesShardForCloud(shard, rows, comments);
    const shardKey = String(shard);
    const fpKey = `notes:${ownerKey}:${shardKey}`;
    const fp = JSON.stringify(songs);
    if (lastPushedFingerprints.get(fpKey) === fp && (revs.notesRevisions[shardKey] ?? 0) > 0) {
        return { conflict: false };
    }
    try {
        const saved = await putHaloLibraryNotesShard(
            shard,
            { expectedRevision: revs.notesRevisions[shardKey] ?? 0, updatedAt: Date.now(), songs },
            ownerKey,
        );
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        revs.notesRevisions[shardKey] = saved.revision;
        lastPushedFingerprints.set(fpKey, fp);
        return { conflict: false };
    } catch (err) {
        if (!isSessionStill(ownerKey, gen)) return { conflict: false };
        if (isRevisionConflictError(err)) {
            const latest = await fetchHaloLibraryNotesShard(shard, ownerKey);
            if (!isSessionStill(ownerKey, gen)) return { conflict: true };
            await applyRemoteNotesShardDoc(ownerKey, gen, shard, latest);
            if (!isSessionStill(ownerKey, gen)) return { conflict: true };
            revs.notesRevisions[shardKey] = latest.revision;
            lastPushedFingerprints.delete(fpKey);
            return { conflict: true };
        }
        throw err;
    }
}

async function pullChangedFromManifest(
    ownerKey: string,
    gen: number,
    manifest: LibraryManifestDocDto,
    revs: CachedLibraryRevisions,
): Promise<void> {
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    const prevSyncedIds = Object.keys(revs.playlistRevisions);
    const localRows = await readPlaylistRows();
    if (!isSessionStill(ownerKey, gen)) return;
    const localCloudIds = new Set(localRows.map(canonicalCloudPlaylistId));
    const remoteIds = new Set<string>();
    const nextPlaylistRevs: Record<string, number> = {};

    for (const meta of manifest.playlists ?? []) {
        const cloudId = meta.isFavorite ? FAVORITES_CLOUD_ID : meta.id;
        remoteIds.add(cloudId);
        const needFetch = !revs.hydrated
            || revs.playlistRevisions[cloudId] !== meta.revision
            || !localCloudIds.has(cloudId);
        if (needFetch) {
            const doc = await fetchHaloLibraryPlaylist(cloudId, ownerKey);
            if (!isSessionStill(ownerKey, gen)) return;
            await applyRemotePlaylistDoc(ownerKey, gen, doc, meta);
            if (!isSessionStill(ownerKey, gen)) return;
            nextPlaylistRevs[cloudId] = doc.revision;
        } else {
            nextPlaylistRevs[cloudId] = meta.revision;
        }
    }

    await reconcileDeletedRemotePlaylists(ownerKey, gen, remoteIds, prevSyncedIds);
    await applyRemoteManifestMetadata(ownerKey, gen, manifest);
    if (!isSessionStill(ownerKey, gen)) return;

    revs.manifestRevision = manifest.revision;
    revs.playlistRevisions = nextPlaylistRevs;
    updateSnapshot({
        usedBytes: typeof manifest.usedBytes === 'number' ? manifest.usedBytes : snapshot.usedBytes,
        playlistCount: (manifest.playlists ?? []).length,
        manifestRevision: manifest.revision,
    });
}

async function hasAnyLocalOnlineLibraryData(ownerKey: string, gen: number): Promise<{
    hasPlaylists: boolean;
    hasScratchpad: boolean;
    nonEmptyShards: Array<0 | 1 | 2 | 3>;
    hasTags: boolean;
    playlistRows: FoliaPlaylistRow[];
}> {
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey) || !isNotesDbPinned(ownerKey)) {
        return { hasPlaylists: false, hasScratchpad: false, nonEmptyShards: [], hasTags: false, playlistRows: [] };
    }
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) {
        return { hasPlaylists: false, hasScratchpad: false, nonEmptyShards: [], hasTags: false, playlistRows: [] };
    }
    const playlistRows = await readPlaylistRows();
    let hasPlaylists = false;
    for (const row of playlistRows) {
        if (!row.isFavorite) {
            hasPlaylists = true;
            break;
        }
        const entries = await readEntryRows(row.id);
        if (entries.some(e => !isLocalEntryKey(e.key, e.localSongId) && isOnlineLibrarySong(e.song, e.key))) {
            hasPlaylists = true;
            break;
        }
    }
    const scratchOnline = serializeScratchpadEntriesForCloud(useScratchpadStore.getState().entries);
    const notesDb = songNotesDatabase();
    if (!isSessionStill(ownerKey, gen) || notesDb.name !== getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey)) {
        return { hasPlaylists: false, hasScratchpad: false, nonEmptyShards: [], hasTags: false, playlistRows: [] };
    }
    const [noteRows, tags] = await Promise.all([
        notesDb.songs.toArray(),
        notesDb.tags.toArray(),
    ]);
    const shardSet = new Set<0 | 1 | 2 | 3>();
    for (const row of noteRows) {
        if (!isLocalEntryKey(row.key) && isOnlineLibrarySong(row.song, row.key)) {
            shardSet.add(noteShardForKey(row.key));
        }
    }
    return {
        hasPlaylists,
        hasScratchpad: scratchOnline.length > 0,
        nonEmptyShards: Array.from(shardSet).sort(),
        hasTags: tags.length > 0 && shardSet.size > 0,
        playlistRows,
    };
}

function isCloudCompletelyEmpty(st: HaloLibraryStatusDto): boolean {
    const anyNotes = ALL_NOTE_SHARDS.some(s => (st.notesRevisions?.[String(s)] ?? 0) > 0);
    return (st.manifestRevision ?? 0) === 0 && (st.scratchpadRevision ?? 0) === 0 && !anyNotes;
}

async function runFullSync(ownerKey: string, gen: number = ownerGeneration): Promise<void> {
    if (!isSessionStill(ownerKey, gen)) return;
    if (typeof navigator !== 'undefined' && navigator.onLine === false) {
        updateSnapshot({ status: 'offline', message: '离线状态，联网后将自动同步。' });
        return;
    }

    updateSnapshot({ status: 'syncing', message: '正在同步资料库…' });
    let status: HaloLibraryStatusDto;
    try {
        status = await fetchHaloLibraryStatus(ownerKey);
    } catch (err) {
        if (!isSessionStill(ownerKey, gen)) return;
        if (err instanceof HaloApiError && err.status === 401) {
            updateSnapshot({
                authenticated: false,
                allowed: false,
                status: 'local',
                message: '登录状态已失效，资料库仅保存在当前浏览器。',
            });
            return;
        }
        if (err instanceof HaloApiError && (err.status === 403 || err.status === 404)) {
            updateSnapshot({
                enabledOnSite: false,
                allowed: false,
                status: 'disabled',
                message: '站点暂未启用或未对当前账号开通云端资料库。',
            });
            return;
        }
        updateSnapshot({
            status: 'offline',
            message: '暂无法连接站点备份服务，本机数据不受影响。',
        });
        return;
    }
    if (!isSessionStill(ownerKey, gen)) return;

    updateSnapshot({
        authenticated: true,
        enabledOnSite: status.enabled === true,
        allowed: status.allowed === true,
        maxPlaylists: status.maxPlaylists ?? 0,
        maxTracksPerPlaylist: status.maxTracksPerPlaylist ?? 0,
        maxBytes: status.maxBytes ?? 0,
        usedBytes: status.usedBytes ?? 0,
        playlistCount: status.playlistCount ?? 0,
        manifestRevision: status.manifestRevision ?? 0,
    });

    if (!status.enabled || !status.allowed) {
        updateSnapshot({
            status: 'disabled',
            message: !status.enabled ? '管理员未开启站点资料库存储。' : '当前账号无站点资料库存储权限。',
        });
        return;
    }
    if (!snapshot.syncEnabled) {
        updateSnapshot({
            status: 'local',
            message: '自动保存已关闭，歌单与笔记仅保存在当前浏览器。',
        });
        return;
    }

    const revs = readCachedRevisions(ownerKey);
    let hadConflict = false;
    // Only a write moves the quota counters; a pull-only sync is already told by the status above.
    let didWrite = false;

    try {
        if (isCloudCompletelyEmpty(status)) {
            const local = await hasAnyLocalOnlineLibraryData(ownerKey, gen);
            if (!isSessionStill(ownerKey, gen)) return;
            if (local.hasPlaylists) {
                const limit = status.maxPlaylists > 0 ? status.maxPlaylists : local.playlistRows.length;
                for (const row of local.playlistRows.slice(0, limit)) {
                    try {
                        const r = await pushOnePlaylist(ownerKey, gen, row.id, revs, status.maxTracksPerPlaylist);
                        if (!isSessionStill(ownerKey, gen)) return;
                        if (r.conflict) hadConflict = true;
                        didWrite = true;
                        dirtyPlaylistIds.delete(row.id);
                    } catch (err) {
                        if (isSessionStill(ownerKey, gen)) dirtyPlaylistIds.add(row.id);
                        throw err;
                    }
                }
            }
            if (local.hasPlaylists || local.hasTags) {
                try {
                    const r = await pushManifestDoc(ownerKey, gen, revs, status.maxPlaylists, status.maxTracksPerPlaylist);
                    if (!isSessionStill(ownerKey, gen)) return;
                    if (r.conflict) hadConflict = true;
                    didWrite = true;
                    dirtyManifest = false;
                } catch (err) {
                    if (isSessionStill(ownerKey, gen)) dirtyManifest = true;
                    throw err;
                }
            }
            if (local.hasScratchpad) {
                try {
                    const r = await pushScratchpadDoc(ownerKey, gen, revs);
                    if (!isSessionStill(ownerKey, gen)) return;
                    if (r.conflict) hadConflict = true;
                    didWrite = true;
                    dirtyScratchpad = false;
                } catch (err) {
                    if (isSessionStill(ownerKey, gen)) dirtyScratchpad = true;
                    throw err;
                }
            }
            for (const shard of local.nonEmptyShards) {
                try {
                    const r = await pushNotesShardDoc(ownerKey, gen, shard, revs);
                    if (!isSessionStill(ownerKey, gen)) return;
                    if (r.conflict) hadConflict = true;
                    didWrite = true;
                    dirtyNoteShards.delete(shard);
                } catch (err) {
                    if (isSessionStill(ownerKey, gen)) dirtyNoteShards.add(shard);
                    throw err;
                }
            }
            clearDirtyState();
        } else {
            // Pull changed remote shards first
            if (!revs.hydrated || status.manifestRevision !== revs.manifestRevision) {
                const manifest = await fetchHaloLibraryManifest(ownerKey);
                if (!isSessionStill(ownerKey, gen)) return;
                await pullChangedFromManifest(ownerKey, gen, manifest, revs);
                if (!isSessionStill(ownerKey, gen)) return;
            }
            if ((!revs.hydrated && status.scratchpadRevision > 0) || status.scratchpadRevision !== revs.scratchpadRevision) {
                const scratch = await fetchHaloLibraryScratchpad(ownerKey);
                if (!isSessionStill(ownerKey, gen)) return;
                await applyRemoteScratchpadDoc(ownerKey, gen, scratch);
                if (!isSessionStill(ownerKey, gen)) return;
                revs.scratchpadRevision = scratch.revision;
            }
            for (const shard of ALL_NOTE_SHARDS) {
                const sk = String(shard);
                const remoteRev = status.notesRevisions?.[sk] ?? 0;
                const localRev = revs.notesRevisions[sk] ?? 0;
                if ((!revs.hydrated && remoteRev > 0) || remoteRev !== localRev) {
                    const doc = await fetchHaloLibraryNotesShard(shard, ownerKey);
                    if (!isSessionStill(ownerKey, gen)) return;
                    await applyRemoteNotesShardDoc(ownerKey, gen, shard, doc);
                    if (!isSessionStill(ownerKey, gen)) return;
                    revs.notesRevisions[sk] = doc.revision;
                }
            }
            // Push any pending local dirty mutations accumulated on this tab
            if (hasDirtyWork()) {
                const res = await flushDirtyInternal(ownerKey, gen, revs, status.maxPlaylists, status.maxTracksPerPlaylist);
                if (!isSessionStill(ownerKey, gen)) return;
                if (res.conflict) hadConflict = true;
                didWrite = true;
            }
        }

        if (!isSessionStill(ownerKey, gen)) return;
        revs.hydrated = true;
        writeCachedRevisions(ownerKey, revs);

        // Read the quota back only where this sync wrote: the status read at the start is already
        // this account's, and a pull-only pass has not changed what it counts.
        const latestStatus = didWrite ? await fetchHaloLibraryStatus(ownerKey).catch(() => null) : null;
        if (!isSessionStill(ownerKey, gen)) return;
        updateSnapshot({
            usedBytes: latestStatus?.usedBytes ?? status.usedBytes ?? snapshot.usedBytes,
            playlistCount: latestStatus?.playlistCount ?? status.playlistCount ?? snapshot.playlistCount,
            manifestRevision: latestStatus?.manifestRevision ?? revs.manifestRevision,
            status: 'synced',
            message: hadConflict
                ? '检测到其他设备更新，已自动合并最新云端版本。'
                : '在线歌单、笔记与速记簿已与站点同步。',
        });
    } catch (err) {
        if (!isSessionStill(ownerKey, gen)) return;
        if (!(err instanceof HaloApiError && err.code === 'auth_expired')) {
            writeCachedRevisions(ownerKey, revs);
        }
        if (isQuotaExceededError(err)) {
            updateSnapshot({
                status: 'error',
                message: err instanceof HaloApiError && err.message
                    ? `${err.message}（本机修改已保留）`
                    : '超出站点资料库上限，本机修改已保留。',
            });
        } else if (err instanceof HaloApiError && err.status === 401) {
            updateSnapshot({
                authenticated: false,
                status: 'local',
                message: '登录状态已失效，资料库仅保存在当前浏览器。',
            });
        } else {
            updateSnapshot({
                status: 'error',
                message: '同步暂不可用，本机修改已保留。',
            });
        }
    }
}

async function flushDirtyInternal(
    ownerKey: string,
    gen: number,
    revs: CachedLibraryRevisions,
    maxPlaylists: number,
    maxTracks: number,
): Promise<{ conflict: boolean }> {
    const playlistIds = Array.from(dirtyPlaylistIds);
    const hadDirtyManifest = dirtyManifest;
    const hadDirtyScratchpad = dirtyScratchpad;
    const noteShards = Array.from(dirtyNoteShards);

    let conflict = false;
    for (const localId of playlistIds) {
        if (!isSessionStill(ownerKey, gen)) return { conflict };
        dirtyPlaylistIds.delete(localId);
        try {
            const res = await pushOnePlaylist(ownerKey, gen, localId, revs, maxTracks);
            if (!isSessionStill(ownerKey, gen)) return { conflict };
            if (res.conflict) conflict = true;
        } catch (err) {
            if (isSessionStill(ownerKey, gen)) dirtyPlaylistIds.add(localId);
            throw err;
        }
    }
    if (hadDirtyManifest || playlistIds.length > 0) {
        if (!isSessionStill(ownerKey, gen)) return { conflict };
        dirtyManifest = false;
        try {
            const res = await pushManifestDoc(ownerKey, gen, revs, maxPlaylists, maxTracks);
            if (!isSessionStill(ownerKey, gen)) return { conflict };
            if (res.conflict) conflict = true;
        } catch (err) {
            if (isSessionStill(ownerKey, gen)) dirtyManifest = true;
            throw err;
        }
    }
    if (hadDirtyScratchpad) {
        if (!isSessionStill(ownerKey, gen)) return { conflict };
        dirtyScratchpad = false;
        try {
            const res = await pushScratchpadDoc(ownerKey, gen, revs);
            if (!isSessionStill(ownerKey, gen)) return { conflict };
            if (res.conflict) conflict = true;
        } catch (err) {
            if (isSessionStill(ownerKey, gen)) dirtyScratchpad = true;
            throw err;
        }
    }
    for (const shard of noteShards) {
        if (!isSessionStill(ownerKey, gen)) return { conflict };
        dirtyNoteShards.delete(shard);
        try {
            const res = await pushNotesShardDoc(ownerKey, gen, shard, revs);
            if (!isSessionStill(ownerKey, gen)) return { conflict };
            if (res.conflict) conflict = true;
        } catch (err) {
            if (isSessionStill(ownerKey, gen)) dirtyNoteShards.add(shard);
            throw err;
        }
    }
    return { conflict };
}

async function flushDirtyQueue(): Promise<void> {
    if (!isSyncActive() || !hasDirtyWork()) return;
    if (activeSyncPromise) {
        await activeSyncPromise;
        if (!hasDirtyWork() || !isSyncActive()) return;
    }
    const ownerKey = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const gen = ownerGeneration;
    if (ownerKey === 'guest') return;
    if (typeof navigator !== 'undefined' && navigator.onLine === false) {
        updateSnapshot({ status: 'offline', message: '离线状态，修改将在联网后自动同步。' });
        return;
    }

    const work = (async () => {
        updateSnapshot({ status: 'syncing', message: '正在同步修改…' });
        const revs = readCachedRevisions(ownerKey);
        try {
            const { conflict } = await flushDirtyInternal(
                ownerKey,
                gen,
                revs,
                snapshot.maxPlaylists,
                snapshot.maxTracksPerPlaylist,
            );
            if (!isSessionStill(ownerKey, gen)) return;
            revs.hydrated = true;
            writeCachedRevisions(ownerKey, revs);
            updateSnapshot({
                status: 'synced',
                manifestRevision: revs.manifestRevision,
                message: conflict
                    ? '检测到其他设备更新，已自动拉取最新版本。'
                    : '已与站点同步。',
            });
        } catch (err) {
            if (!isSessionStill(ownerKey, gen)) return;
            if (!(err instanceof HaloApiError && err.code === 'auth_expired')) {
                writeCachedRevisions(ownerKey, revs);
            }
            if (isQuotaExceededError(err)) {
                updateSnapshot({
                    status: 'error',
                    message: err instanceof HaloApiError && err.message
                        ? `${err.message}（本机修改已保留）`
                        : '超出站点资料库上限，本机修改已保留。',
                });
            } else if (err instanceof HaloApiError && err.status === 401) {
                updateSnapshot({ authenticated: false, status: 'local', message: '登录状态已失效。' });
            } else {
                updateSnapshot({ status: 'error', message: '同步失败，本机修改已保留。' });
            }
        }
    })();

    activeSyncPromise = work;
    try {
        await work;
    } finally {
        if (activeSyncPromise === work) activeSyncPromise = null;
    }
}

function scheduleDirtyFlush(): void {
    if (!isSyncActive()) return;
    cancelDebounce();
    const ownerAtSchedule = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtSchedule = ownerGeneration;
    updateSnapshot({ status: 'pending', message: '已保存在本机，等待同步…' });
    if (typeof window !== 'undefined') {
        debounceTimer = globalThis.setTimeout(() => {
            debounceTimer = null;
            if (!isSessionStill(ownerAtSchedule, genAtSchedule)) return;
            void flushDirtyQueue();
        }, SYNC_DEBOUNCE_MS);
    }
}

function handleLocalPlaylistsChange(change: FoliaPlaylistsChange): void {
    if (applyingRemote || change.coverOnly || change.remote === true) return;
    if (!isSyncActive()) return;
    if (change.all) {
        dirtyManifest = true;
        void readPlaylistRows().then(rows => {
            for (const row of rows) dirtyPlaylistIds.add(row.id);
            scheduleDirtyFlush();
        });
        return;
    }
    for (const id of change.playlistIds) dirtyPlaylistIds.add(id);
    if (change.list) dirtyManifest = true;
    scheduleDirtyFlush();
}

function handleLocalNotesChange(songKeys: readonly string[] | 'all'): void {
    if (applyingRemote) return;
    if (!isSyncActive()) return;
    dirtyManifest = true;
    if (songKeys === 'all') {
        for (const s of ALL_NOTE_SHARDS) dirtyNoteShards.add(s);
    } else {
        let anyOnline = false;
        for (const key of songKeys) {
            if (isLocalEntryKey(key)) continue;
            anyOnline = true;
            dirtyNoteShards.add(noteShardForKey(key));
        }
        if (!anyOnline) return;
    }
    scheduleDirtyFlush();
}

function installLocalWatchers(): void {
    if (watchersInstalled) return;
    watchersInstalled = true;
    subscribeFoliaPlaylists(handleLocalPlaylistsChange);
    subscribeSongNotes(handleLocalNotesChange);
    useScratchpadStore.subscribe((next, prev) => {
        if (applyingRemote || next.entries === prev.entries) return;
        if (!isSyncActive()) return;
        dirtyScratchpad = true;
        scheduleDirtyFlush();
    });
    if (typeof window !== 'undefined') {
        window.addEventListener('online', () => {
            if (isSyncActive() && hasDirtyWork()) {
                void flushDirtyQueue();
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
        updateSnapshot({
            authenticated: false,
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
    updateSnapshot({ authenticated: true, syncEnabled, status: 'loading', message: '正在检查站点存储…' });
    const gen = ownerGeneration;
    const run = runFullSync(ownerKey, gen);
    activeSyncPromise = run;
    try {
        await run;
    } finally {
        if (activeSyncPromise === run) activeSyncPromise = null;
    }
}

export async function triggerHaloLibrarySyncNow(): Promise<void> {
    const ownerKey = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const gen = ownerGeneration;
    if (ownerKey === 'guest') return;
    cancelDebounce();
    if (activeSyncPromise) {
        await activeSyncPromise;
        if (!isSessionStill(ownerKey, gen)) return;
    }
    // Mark all local online items dirty when user explicitly requests sync after importing guest stash
    await ensureFoliaPlaylistStorage();
    if (!isSessionStill(ownerKey, gen) || !isPlaylistsDbPinned(ownerKey)) return;
    const rows = await readPlaylistRows();
    for (const row of rows) dirtyPlaylistIds.add(row.id);
    dirtyManifest = true;
    dirtyScratchpad = true;
    for (const s of ALL_NOTE_SHARDS) dirtyNoteShards.add(s);

    const run = runFullSync(ownerKey, gen);
    activeSyncPromise = run;
    try {
        await run;
    } finally {
        if (activeSyncPromise === run) activeSyncPromise = null;
    }
}

export function setHaloLibrarySyncEnabled(enabled: boolean): void {
    try {
        if (typeof window !== 'undefined') {
            window.localStorage.setItem(LIBRARY_SYNC_ENABLED_KEY, String(enabled));
        }
    } catch {
        // ignore
    }
    if (!enabled) {
        cancelDebounce();
        clearDirtyState();
        updateSnapshot({
            syncEnabled: false,
            status: 'local',
            message: '自动保存已关闭，歌单与笔记仅保存在当前浏览器。',
        });
        return;
    }
    updateSnapshot({ syncEnabled: true });
    const ownerKey = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const gen = ownerGeneration;
    if (ownerKey !== 'guest') {
        void runFullSync(ownerKey, gen);
    }
}

export async function clearHaloCloudLibrary(): Promise<void> {
    const ownerKey = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const gen = ownerGeneration;
    if (ownerKey === 'guest') return;
    cancelDebounce();
    clearDirtyState();
    if (activeSyncPromise) {
        await activeSyncPromise.catch(() => undefined);
        if (!isSessionStill(ownerKey, gen)) return;
    }
    updateSnapshot({ status: 'syncing', message: '正在清空站点备份…' });
    try {
        await deleteHaloLibraryManifest(ownerKey);
        if (!isSessionStill(ownerKey, gen)) return;
        writeCachedRevisions(ownerKey, { ...emptyRevisions(), hydrated: true });
        for (const k of Array.from(lastPushedFingerprints.keys())) {
            if (k.includes(`:${ownerKey}`)) lastPushedFingerprints.delete(k);
        }
        updateSnapshot({
            usedBytes: 0,
            playlistCount: 0,
            manifestRevision: 0,
            status: 'cleared',
            message: '已清空站点备份（本机歌单与笔记已保留）。',
        });
    } catch {
        if (!isSessionStill(ownerKey, gen)) return;
        updateSnapshot({
            status: 'error',
            message: '清空站点备份失败，请稍后重试。',
        });
    }
}

export async function handleHaloLibrarySyncOwnerChange(nextOwnerKey: string): Promise<void> {
    ownerGeneration += 1;
    cancelDebounce();
    clearDirtyState();
    lastPushedFingerprints.clear();
    const normalized = normalizeOwnerKey(nextOwnerKey);
    if (normalized === 'guest') {
        updateSnapshot({
            authenticated: false,
            enabledOnSite: false,
            allowed: false,
            status: 'local',
            message: '未登录 Halo，歌单与笔记仅保存在当前浏览器。',
            usedBytes: 0,
            playlistCount: 0,
            manifestRevision: 0,
        });
        return;
    }
    await initHaloLibrarySyncDriver();
}

export function resetHaloLibrarySyncForTests(): void {
    ownerGeneration += 1;
    cancelDebounce();
    clearDirtyState();
    lastPushedFingerprints.clear();
    activeSyncPromise = null;
    applyingRemote = false;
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
