// @vitest-environment jsdom
// AGPL-3.0 · A pull-only library sync is already told its quota by the status it starts with.
import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { resetHaloPrivacyScopeForTests, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import {
    getHaloLibrarySyncSnapshot,
    initHaloLibrarySyncDriver,
    resetHaloLibrarySyncForTests,
} from '../../../src/halo/haloLibrarySync';

const ownerStatus = (revision: number) => ({
    enabled: true,
    allowed: true,
    audience: 'AUTHENTICATED',
    maxPlaylists: 50,
    maxTracksPerPlaylist: 1000,
    maxBytes: 1024 * 1024,
    usedBytes: 64,
    playlistCount: 0,
    manifestRevision: revision,
    scratchpadRevision: 0,
    notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
});

describe('Library sync quota reads', () => {
    beforeEach(() => {
        resetHaloPrivacyScopeForTests();
        resetHaloLibrarySyncForTests();
        vi.stubGlobal('document', {
            getElementById: (id: string) => id === 'halo-music-config'
                ? { textContent: JSON.stringify({ authenticated: true, ownerKey: 'alice' }) }
                : null,
        });
        setActivePrivacyScope('alice', {});
    });

    afterEach(() => {
        resetHaloPrivacyScopeForTests();
        resetHaloLibrarySyncForTests();
        vi.unstubAllGlobals();
        vi.restoreAllMocks();
    });

    it('reads the quota once when the sync only pulls', async () => {
        const statusReads = vi.fn();
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = String(input);
            const method = (init?.method ?? 'GET').toUpperCase();
            if (url.endsWith('/library/status/me')) {
                statusReads();
                return new Response(JSON.stringify(ownerStatus(1)), { status: 200 });
            }
            if (url.endsWith('/library/manifest/doc') && method === 'GET') {
                return new Response(JSON.stringify({
                    revision: 1,
                    updatedAt: 1,
                    playlists: [],
                    tags: [],
                    scratchpadRevision: 0,
                    notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
                    usedBytes: 64,
                }), { status: 200 });
            }
            if (url.endsWith('/library/scratchpad/doc') && method === 'GET') {
                return new Response(JSON.stringify({ revision: 0, updatedAt: 1, entries: [] }), { status: 200 });
            }
            if (url.includes('/library/notes/') && method === 'GET') {
                return new Response(JSON.stringify({ revision: 0, updatedAt: 1, songs: [] }), { status: 200 });
            }
            return new Response(JSON.stringify({}), { status: 200 });
        }));

        await initHaloLibrarySyncDriver();

        expect(statusReads).toHaveBeenCalledTimes(1);
        const snapshot = getHaloLibrarySyncSnapshot();
        expect(snapshot.status).toBe('synced');
        expect(snapshot.usedBytes).toBe(64);
        expect(snapshot.manifestRevision).toBe(1);
    });
});
