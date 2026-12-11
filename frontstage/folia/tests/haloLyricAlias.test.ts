// @vitest-environment jsdom
// AGPL-3.0 · A track that already lists its aliases — even an empty list — has nothing to ask for.
import { afterEach, describe, expect, it, vi } from 'vitest';
import { createHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import type { SongResult } from '../../../src/types';

const descriptor: HaloProviderDescriptorDto = {
    id: 'qq',
    displayName: 'QQ 音乐',
    badge: { glyph: 'Q', color: '#31C27C' },
    order: 10,
    enabled: true,
    playbackSurface: 'audio',
    accessModel: 'ACCOUNT_ONLY',
    serverModel: 'ADMIN_MANAGED_SERVER',
    capabilities: ['CATALOG', 'PLAYBACK', 'LYRICS'],
    operations: ['LYRICS', 'LYRIC_SEARCH_ALIAS'],
    authFlows: [],
    lyricFormats: ['lrc'],
    supportsGuestPreflight: false,
    effective: {
        canPublicRead: true,
        canBind: true,
        bound: true,
        canReadLibrary: true,
        canWrite: false,
        ownerKey: 'alice',
        bindingId: 'bind-1',
        authzEpoch: 1,
        serverId: 'srv-1',
    },
};

const song = (extra: Partial<SongResult>): SongResult => ({
    id: 'track-1',
    name: 'Original Title',
    artists: [{ id: 'a1', name: 'Singer' }],
    album: { id: 'al1', name: 'Album' },
    durationMs: 200000,
    sourceRef: { kind: 'online', providerId: 'qq', mediaId: 'track-1', providerData: { serverId: 'srv-1' } },
    ...extra,
});

const aliasRequest = () => new Response(JSON.stringify({
    item: { title: 'Backend Title', artist: 'Backend Singer' },
}), { status: 200, headers: { 'Content-Type': 'application/json' } });

afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
});

describe('Lyric search alias', () => {
    it('uses the alias the track already lists, without asking Halo', async () => {
        const fetchMock = vi.fn(async () => aliasRequest());
        vi.stubGlobal('fetch', fetchMock);
        const getSearchAlias = createHaloOnlineProvider(descriptor).lyrics!.getSearchAlias!;

        await expect(getSearchAlias(song({ aliases: ['Alternate Title'] }))).resolves.toMatchObject({
            title: 'Alternate Title',
        });
        expect(fetchMock).not.toHaveBeenCalled();
    });

    it('treats an empty alias list as the whole answer', async () => {
        const fetchMock = vi.fn(async () => aliasRequest());
        vi.stubGlobal('fetch', fetchMock);
        const getSearchAlias = createHaloOnlineProvider(descriptor).lyrics!.getSearchAlias!;

        await expect(getSearchAlias(song({ aliases: [] }))).resolves.toBeNull();
        expect(fetchMock).not.toHaveBeenCalled();
    });

    it('asks once for a track whose alias metadata is missing', async () => {
        const fetchMock = vi.fn(async () => aliasRequest());
        vi.stubGlobal('fetch', fetchMock);
        const getSearchAlias = createHaloOnlineProvider(descriptor).lyrics!.getSearchAlias!;

        await expect(getSearchAlias(song({}))).resolves.toMatchObject({
            title: 'Backend Title',
            artist: 'Backend Singer',
        });
        expect(fetchMock).toHaveBeenCalledTimes(1);
    });
});
