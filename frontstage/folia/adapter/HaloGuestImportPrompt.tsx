// AGPL-3.0 · Low-noise floating pill offering one-click import of `owner::guest` stash after Halo sign-in

import React, { useEffect, useState } from 'react';
import Dexie from 'dexie';
import {
    SONG_NOTES_DATABASE_NAME,
    SongNotesDatabase,
    songNotesDatabase,
} from '../components/song-notes/songNotesDatabase';
import type {
    SongNoteComment,
    SongNoteRow,
    SongNoteTag,
} from '../components/song-notes/songNotesModel';
import { importSongNotes, type SongNotesImportSongInput } from '../components/song-notes/songNotesService';
import {
    FOLIA_PLAYLISTS_DATABASE_NAME,
    FoliaPlaylistsDatabase,
    foliaPlaylistsDatabase,
    type FoliaPlaylistRow,
} from '../services/foliaPlaylist/foliaPlaylistDatabase';
import {
    appendEntryRows,
    createPlaylistRows,
    fromEntryRow,
    readPlaylistRow,
    readPlaylistRows,
    writeFoliaPlaylists,
} from '../services/foliaPlaylist/foliaPlaylistStorage';
import { useFoliaPlaylistsStore } from '../stores/useFoliaPlaylistsStore';
import {
    SCRATCHPAD_CAPACITY,
    SCRATCHPAD_STORAGE_KEY,
    parseStoredScratchpad,
    useScratchpadStore,
    type ScratchpadEntry,
} from '../stores/useScratchpadStore';
import { setStoredString } from '../stores/storagePrimitives';
import { setStatusMessage } from '../stores/useStatusMessageStore';
import { hasHaloRuntimeConfig } from './haloApi';
import { getHaloLibrarySyncSnapshot, triggerHaloLibrarySyncNow } from './haloLibrarySync';
import {
    encodeOwnerKey,
    getActivePrivacyScope,
    getScopedDatabaseName,
    getScopedLocalStorageKey,
    normalizeOwnerKey,
    subscribePrivacyScope,
} from './haloPrivacyScope';

const DISMISS_PREFIX = 'halo_music_guest_import_dismissed_v1::';

export interface GuestStashSummary {
    playlistCount: number;
    favoriteEntriesCount: number;
    songNotesCount: number;
    scratchpadCount: number;
    totalItems: number;
}

function dismissKeyFor(ownerKey: string): string {
    return `${DISMISS_PREFIX}${encodeOwnerKey(ownerKey)}`;
}

function isDismissedFor(ownerKey: string): boolean {
    if (typeof window === 'undefined') return false;
    try {
        return window.localStorage.getItem(dismissKeyFor(ownerKey)) === '1';
    } catch {
        return false;
    }
}

function markDismissedFor(ownerKey: string): void {
    if (typeof window === 'undefined') return;
    try {
        window.localStorage.setItem(dismissKeyFor(ownerKey), '1');
    } catch {
        // ignore
    }
}

function readRawGuestScratchpad(): ScratchpadEntry[] {
    if (typeof window === 'undefined') return [];
    try {
        const guestKey = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, 'guest');
        return parseStoredScratchpad(window.localStorage.getItem(guestKey));
    } catch {
        return [];
    }
}

/** Inspects `owner::guest` IndexedDB & localStorage without creating empty databases if missing. */
export async function inspectGuestStash(): Promise<GuestStashSummary | null> {
    if (typeof window === 'undefined') return null;
    const guestPlaylistsName = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, 'guest');
    const guestNotesName = getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, 'guest');

    let playlistCount = 0;
    let favoriteEntriesCount = 0;
    let songNotesCount = 0;

    try {
        if (await Dexie.exists(guestPlaylistsName)) {
            const db = new FoliaPlaylistsDatabase(guestPlaylistsName);
            try {
                const rows = await db.playlists.toArray();
                for (const row of rows) {
                    if (row.isFavorite) {
                        favoriteEntriesCount += row.entryCount ?? 0;
                    } else {
                        playlistCount += 1;
                    }
                }
            } finally {
                db.close();
            }
        }
    } catch {
        // ignore restricted IndexedDB errors
    }

    try {
        if (await Dexie.exists(guestNotesName)) {
            const db = new SongNotesDatabase(guestNotesName);
            try {
                songNotesCount = await db.songs.count();
            } finally {
                db.close();
            }
        }
    } catch {
        // ignore restricted IndexedDB errors
    }

    const scratchpadCount = readRawGuestScratchpad().length;
    const totalItems = playlistCount + (favoriteEntriesCount > 0 ? 1 : 0) + songNotesCount + scratchpadCount;
    if (totalItems === 0) return null;
    return {
        playlistCount,
        favoriteEntriesCount,
        songNotesCount,
        scratchpadCount,
        totalItems,
    };
}

/**
 * Merges `owner::guest` playlists, song notes/#tags, and scratchpad into the active logged-in owner's
 * Tier-1 stores with deduplication, wipes `owner::guest` so subsequent users on a shared computer never
 * inherit those items, and triggers cloud sync when enabled.
 */
export async function importGuestStashIntoCurrentOwner(): Promise<boolean> {
    const ownerKey = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    if (ownerKey === 'guest') return false;

    const guestPlaylistsName = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, 'guest');
    const guestNotesName = getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, 'guest');
    const guestScratchKey = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, 'guest');
    const expectedPlaylistsDb = getScopedDatabaseName(FOLIA_PLAYLISTS_DATABASE_NAME, ownerKey);
    const expectedNotesDb = getScopedDatabaseName(SONG_NOTES_DATABASE_NAME, ownerKey);
    const expectedScratchKey = getScopedLocalStorageKey(SCRATCHPAD_STORAGE_KEY, ownerKey);

    // Safety guard: never read/wipe if target DB aliases guest DB
    if (expectedPlaylistsDb === guestPlaylistsName) {
        return false;
    }

    const isStillOwnerAndPinned = (): boolean => (
        normalizeOwnerKey(getActivePrivacyScope().ownerKey) === ownerKey
        && foliaPlaylistsDatabase.name === expectedPlaylistsDb
        && songNotesDatabase().name === expectedNotesDb
    );

    // 1. Merge guest playlists into pinned owner's FoliaPlaylistsDB
    if (await Dexie.exists(guestPlaylistsName)) {
        if (!isStillOwnerAndPinned()) return false;
        const guestDb = new FoliaPlaylistsDatabase(guestPlaylistsName);
        let guestRows: FoliaPlaylistRow[] = [];
        const guestEntriesByPlaylist = new Map<string, ReturnType<typeof fromEntryRow>[]>();
        try {
            guestRows = (await guestDb.playlists.toArray()).sort((a, b) => a.rank - b.rank);
            for (const row of guestRows) {
                const entryRows = await guestDb.entries
                    .where('[playlistId+pos]')
                    .between([row.id, Dexie.minKey], [row.id, Dexie.maxKey])
                    .toArray();
                guestEntriesByPlaylist.set(row.id, entryRows.map(fromEntryRow));
            }
        } finally {
            guestDb.close();
        }

        if (!isStillOwnerAndPinned()) return false;
        if (guestRows.length > 0) {
            await writeFoliaPlaylists(async write => {
                if (!isStillOwnerAndPinned()) return;
                const currentRows = await readPlaylistRows();
                const currentFav = currentRows.find(r => r.isFavorite);
                for (const gRow of guestRows) {
                    const entries = guestEntriesByPlaylist.get(gRow.id) ?? [];
                    if (gRow.isFavorite) {
                        if (currentFav && entries.length > 0) {
                            await appendEntryRows(write, currentFav, entries);
                        }
                        continue;
                    }
                    const existingSameId = await readPlaylistRow(gRow.id);
                    if (existingSameId && !existingSameId.isFavorite) {
                        if (entries.length > 0) {
                            await appendEntryRows(write, existingSameId, entries);
                        }
                    } else {
                        await createPlaylistRows(write, {
                            id: gRow.id,
                            name: gRow.name,
                            createdAt: gRow.createdAt,
                            updatedAt: gRow.updatedAt,
                            ...(gRow.origin ? { origin: gRow.origin } : {}),
                            entries,
                        });
                    }
                }
            });
            if (!isStillOwnerAndPinned()) return false;
            void useFoliaPlaylistsStore.getState().refresh();
        }
    }

    // 2. Merge guest song notes & #tags into pinned owner's FoliaSongNotesDB
    if (!isStillOwnerAndPinned()) return false;
    if (await Dexie.exists(guestNotesName)) {
        const guestNotesDb = new SongNotesDatabase(guestNotesName);
        let gTags: SongNoteTag[] = [];
        let gSongs: SongNoteRow[] = [];
        let gComments: SongNoteComment[] = [];
        try {
            [gTags, gSongs, gComments] = await Promise.all([
                guestNotesDb.tags.orderBy('order').toArray(),
                guestNotesDb.songs.toArray(),
                guestNotesDb.comments.toArray(),
            ]);
        } finally {
            guestNotesDb.close();
        }
        if (!isStillOwnerAndPinned()) return false;
        if (gSongs.length > 0 || gTags.length > 0) {
            const tagNameByKey = new Map(gTags.map(t => [t.key, t.name]));
            const commentsByKey = new Map<string, typeof gComments>();
            for (const c of gComments) {
                const list = commentsByKey.get(c.songKey);
                if (list) list.push(c);
                else commentsByKey.set(c.songKey, [c]);
            }
            const songsInput: SongNotesImportSongInput[] = gSongs.map(row => ({
                song: row.song,
                tags: row.tags.map(tk => ({
                    name: tagNameByKey.get(tk) ?? tk,
                    addedAt: row.tagAddedAt[tk] ?? row.updatedAt,
                })),
                comments: (commentsByKey.get(row.key) ?? []).map(c => ({
                    text: c.text,
                    ...(c.at !== undefined ? { at: c.at } : {}),
                    createdAt: c.createdAt,
                    ...(c.editedAt !== undefined ? { editedAt: c.editedAt } : {}),
                })),
                updatedAt: row.updatedAt,
            }));
            await importSongNotes({
                tags: gTags.map(t => ({ name: t.name, createdAt: t.createdAt })),
                songs: songsInput,
            });
            if (!isStillOwnerAndPinned()) return false;
        }
    }

    // 3. Merge guest scratchpad entries (preserving original addedAt & origin, deduplicated by key)
    if (!isStillOwnerAndPinned()) return false;
    const guestScratch = readRawGuestScratchpad();
    if (guestScratch.length > 0) {
        const current = useScratchpadStore.getState().entries;
        const seen = new Set(current.map(e => e.key));
        const merged = current.slice();
        for (const entry of guestScratch) {
            if (seen.has(entry.key) || merged.length >= SCRATCHPAD_CAPACITY) continue;
            seen.add(entry.key);
            merged.push(entry);
        }
        if (merged.length !== current.length) {
            useScratchpadStore.setState({ entries: merged });
            try {
                if (typeof window !== 'undefined' && window.localStorage) {
                    window.localStorage.setItem(expectedScratchKey, JSON.stringify({ version: 1, entries: merged }));
                } else {
                    setStoredString(SCRATCHPAD_STORAGE_KEY, JSON.stringify({ version: 1, entries: merged }));
                }
            } catch {
                // ignore quota error
            }
        }
    }

    // 4. Wipe owner::guest stash atomically; propagate failures so caller keeps retryable prompt
    if (!isStillOwnerAndPinned()) return false;
    await Promise.all([
        Dexie.delete(guestPlaylistsName),
        Dexie.delete(guestNotesName),
    ]);
    if (await Dexie.exists(guestPlaylistsName) || await Dexie.exists(guestNotesName)) {
        throw new Error('Failed to wipe guest IndexedDB databases');
    }
    if (typeof window !== 'undefined' && window.localStorage) {
        window.localStorage.removeItem(guestScratchKey);
    }

    // 5. Trigger Halo cloud library sync if still active for same owner
    if (!isStillOwnerAndPinned()) return true;
    const libSnap = getHaloLibrarySyncSnapshot();
    if (libSnap.authenticated && libSnap.allowed && libSnap.syncEnabled) {
        void triggerHaloLibrarySyncNow();
    }

    return true;
}

interface HaloGuestImportPromptProps {
    isDaylight?: boolean;
}

export const HaloGuestImportPrompt: React.FC<HaloGuestImportPromptProps> = ({ isDaylight = false }) => {
    const [ownerKey, setOwnerKey] = useState<string>(() => normalizeOwnerKey(getActivePrivacyScope().ownerKey));
    const [summary, setSummary] = useState<GuestStashSummary | null>(null);
    const [importing, setImporting] = useState(false);

    useEffect(() => {
        if (!hasHaloRuntimeConfig()) return;
        return subscribePrivacyScope(next => {
            setOwnerKey(normalizeOwnerKey(next.ownerKey));
        });
    }, []);

    useEffect(() => {
        if (!hasHaloRuntimeConfig() || ownerKey === 'guest' || isDismissedFor(ownerKey)) {
            setSummary(null);
            return;
        }
        let cancelled = false;
        void inspectGuestStash().then(found => {
            if (!cancelled) setSummary(found);
        });
        return () => { cancelled = true; };
    }, [ownerKey]);

    if (!summary || ownerKey === 'guest') return null;

    const handleImport = async () => {
        if (importing) return;
        setImporting(true);
        try {
            const ok = await importGuestStashIntoCurrentOwner();
            if (ok) {
                setSummary(null);
                setStatusMessage({ type: 'success', text: '已导入未登录时的本地歌单与笔记，并清理游客暂存。' });
            } else {
                const remaining = await inspectGuestStash();
                setSummary(remaining);
            }
        } catch {
            const remaining = await inspectGuestStash().catch(() => null);
            setSummary(remaining);
            setStatusMessage({ type: 'error', text: '导入或清理游客暂存未完成，请重试。' });
        } finally {
            setImporting(false);
        }
    };

    const handleDismiss = () => {
        markDismissedFor(ownerKey);
        setSummary(null);
    };

    const shellTone = isDaylight
        ? 'bg-white/85 border-black/10 text-zinc-900 shadow-black/10'
        : 'bg-zinc-900/80 border-white/15 text-zinc-100 shadow-black/40';
    const primaryTone = isDaylight
        ? 'bg-zinc-900 text-white hover:bg-zinc-800'
        : 'bg-white text-zinc-950 hover:bg-white/90';
    const quietTone = isDaylight
        ? 'text-zinc-600 hover:bg-black/5 hover:text-zinc-900'
        : 'text-zinc-300 hover:bg-white/10 hover:text-white';

    return (
        <div
            role="status"
            data-halo-guest-import-prompt
            className={`fixed top-3 left-1/2 z-50 flex max-w-[calc(100vw-1.5rem)] -translate-x-1/2 items-center gap-2 rounded-full border px-3.5 py-1.5 text-xs shadow-lg backdrop-blur-xl ${shellTone}`}
        >
            <span className="truncate font-medium">
                检测到未登录时的本地歌单/笔记（{summary.totalItems} 项）
            </span>
            <button
                type="button"
                disabled={importing}
                onClick={() => void handleImport()}
                className={`shrink-0 rounded-full px-2.5 py-1 text-[11px] font-semibold transition-colors disabled:opacity-50 ${primaryTone}`}
            >
                {importing ? '导入中…' : '导入到当前账号'}
            </button>
            <button
                type="button"
                disabled={importing}
                onClick={handleDismiss}
                className={`shrink-0 rounded-full px-2 py-1 text-[11px] font-medium transition-colors disabled:opacity-50 ${quietTone}`}
            >
                忽略
            </button>
        </div>
    );
};

export default HaloGuestImportPrompt;
