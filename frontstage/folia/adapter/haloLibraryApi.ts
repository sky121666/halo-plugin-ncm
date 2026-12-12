// AGPL-3.0 · Halo user library wire types and HTTP operations
import { getHaloRuntimeConfig, haloFetchJson } from './haloApi';
import { getActivePrivacyScope, normalizeOwnerKey } from './haloPrivacyScope';
import { requestJson } from './haloLibraryJournal';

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
    generation?: number;
    clearing?: boolean;
    cleared?: boolean;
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
    generation?: number;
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
        resumeAfterClear?: true;
        playlists: LibraryManifestPlaylistDto[];
        tags: LibraryTagDto[];
    },
    expectedOwner?: string,
): Promise<LibraryManifestDocDto> {
    return haloFetchJson<LibraryManifestDocDto>(`${libraryBase()}/manifest/doc`, {
        method: 'PUT',
        headers: libraryOwnerHeaders(expectedOwner),
        body: requestJson(body),
    });
}

export async function deleteHaloLibraryManifest(expectedRevision: number, expectedOwner?: string): Promise<{ deleted: boolean; manifestRevision?: number | null }> {
    return haloFetchJson<{ deleted: boolean; manifestRevision?: number | null }>(`${libraryBase()}/manifest/doc`, {
        method: 'DELETE',
        headers: { ...libraryOwnerHeaders(expectedOwner), 'X-Music-Expected-Revision': String(expectedRevision) },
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
        expectedGeneration?: number;
        expectedRevision: number;
        name: string;
        isFavorite: boolean;
        rank: number;
        createdAt?: number;
        coverUrl?: string | null;
        updatedAt: number;
        origin: LibraryPlaylistOriginDto | null;
        entries: LibraryPlaylistEntryDto[];
    },
    expectedOwner?: string,
): Promise<LibraryPlaylistDocDto> {
    return haloFetchJson<LibraryPlaylistDocDto>(
        `${libraryBase()}/playlists/${encodeURIComponent(cloudId)}/doc`,
        { method: 'PUT', headers: libraryOwnerHeaders(expectedOwner), body: requestJson(body) },
    );
}

export async function deleteHaloLibraryPlaylist(
    cloudId: string,
    expectedRevision: number,
    expectedOwner?: string,
): Promise<{ deleted: boolean; manifestRevision?: number }> {
    return haloFetchJson<{ deleted: boolean; manifestRevision?: number }>(
        `${libraryBase()}/playlists/${encodeURIComponent(cloudId)}/doc`,
        { method: 'DELETE', headers: { ...libraryOwnerHeaders(expectedOwner), 'X-Music-Expected-Revision': String(expectedRevision) } },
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
        expectedGeneration?: number;
        expectedRevision: number;
        updatedAt: number;
        entries: LibraryScratchpadEntryDto[];
    },
    expectedOwner?: string,
): Promise<LibraryScratchpadDocDto> {
    return haloFetchJson<LibraryScratchpadDocDto>(`${libraryBase()}/scratchpad/doc`, {
        method: 'PUT',
        headers: libraryOwnerHeaders(expectedOwner),
        body: requestJson(body),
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
        expectedGeneration?: number;
        expectedRevision: number;
        updatedAt: number;
        songs: LibraryNoteSongDto[];
    },
    expectedOwner?: string,
): Promise<LibraryNotesShardDocDto> {
    return haloFetchJson<LibraryNotesShardDocDto>(`${libraryBase()}/notes/${shard}/doc`, {
        method: 'PUT',
        headers: libraryOwnerHeaders(expectedOwner),
        body: requestJson(body),
    });
}
