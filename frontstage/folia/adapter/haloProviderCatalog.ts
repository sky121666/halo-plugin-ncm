// AGPL-3.0 · Halo catalog, search and explore for Folia Web

import type { SongResult, UnifiedSong } from '../types';
import {
    OnlineProviderError,
    type MediaId,
    type OnlineCatalogProvider,
    type OnlineExploreProvider,
    type OnlineSearchProvider,
    type ProviderCollection,
    type ProviderExploreItem,
    type ProviderPage,
} from '../types/onlineMusic';
import { HaloApiError } from './haloApi';
import { haloExploreHeaders } from './haloExploreRequest';
import {
    haloPlaylistRow, haloResourceRef, invalidHaloResponse, mapAlbum, mapArtist, mapHaloPage, mapPlaylist, mapTrack, resourceData, sliceHaloPage,
    type BackendAlbumSummaryDto, type BackendArtistSummaryDto, type BackendPageDto, type BackendPlaylistSummaryDto, type BackendTrackDto,
} from './haloProviderResources';
import { getHaloSourcePolicy } from './haloSourcePolicy';
import type { HaloResourceRef } from './resourceRef';

interface BackendPlaylistDetailDto extends Omit<BackendPageDto<BackendTrackDto>, 'items'> {
    summary: BackendPlaylistSummaryDto;
    tracks: BackendTrackDto[];
}

interface BackendAlbumDetailDto {
    summary: BackendAlbumSummaryDto;
    artists?: BackendArtistSummaryDto[];
    description?: string | null;
    tracks?: BackendTrackDto[];
}

interface BackendArtistDetailDto {
    summary: BackendArtistSummaryDto;
    bio?: string | null;
    hotTracks?: BackendTrackDto[];
    albums?: BackendAlbumSummaryDto[];
}

type BackendExploreItem = {
    kind: 'song' | 'collection';
    song?: BackendTrackDto | null;
    playlist?: BackendPlaylistSummaryDto | null;
    album?: BackendAlbumSummaryDto | null;
    wideCoverUrl?: string | null;
    isMix?: boolean;
    subtitle?: string | null;
};

export type HaloQuery = URLSearchParams | Record<string, string>;

interface HaloCatalogClient {
    providerId: string;
    serverId: string | null;
    legacy: boolean;
    canSearch: boolean;
    canReadCatalog: boolean;
    canExplore: boolean;
    authenticated: boolean;
    canReadPersonalExplore(): boolean;
    bindingId(): string | null;
    supports(operation: string): boolean;
    read<T>(path: string, query?: HaloQuery, headers?: Record<string, string>): Promise<T>;
    readRef<T>(view: string, ref: HaloResourceRef, suffix?: string, query?: HaloQuery, input?: MediaId | SongResult | ProviderCollection): Promise<T>;
}

export function absentHaloResource(error: unknown): boolean {
    return error instanceof OnlineProviderError && error.cause instanceof HaloApiError && error.cause.code === 'not_found';
}

function pageQuery(limit: number, offset: number, max: number): Record<string, string> {
    return { offset: String(offset), limit: String(Math.max(1, Math.min(max, limit))) };
}

export function createHaloCatalog(client: HaloCatalogClient): {
    catalog: OnlineCatalogProvider;
    search?: OnlineSearchProvider;
    explore?: OnlineExploreProvider;
} {
    const { providerId, serverId, supports } = client;
    const rowPolicy = getHaloSourcePolicy(providerId)?.playlistRows;
    const track = (row: BackendTrackDto) => mapTrack(providerId, row);
    const album = (row: BackendAlbumSummaryDto) => mapAlbum(providerId, row);
    const playlist = (row: BackendPlaylistSummaryDto) => mapPlaylist(providerId, row);
    const searchPath = `/search/${encodeURIComponent(providerId)}`;
    const explorePath = `/explore/${encodeURIComponent(providerId)}`;
    const resource = <T>(kind: 'PLAYLIST' | 'ALBUM' | 'ARTIST', id: MediaId, collection?: ProviderCollection, suffix = '', query?: HaloQuery) => (
        client.readRef<T>('catalog', haloResourceRef(providerId, kind, collection ?? id, serverId), suffix, query, collection)
    );
    const readSearch = async <T, R>(scope: 'TRACK' | 'ALBUM' | 'PLAYLIST', query: string, limit: number, offset: number, map: (row: T) => R): Promise<ProviderPage<R>> => {
        const params = { q: query, scope, ...pageQuery(limit, offset, 100), ...(serverId ? { serverId } : {}) };
        const result = await client.read<{ tracks?: BackendPageDto<T>; albums?: BackendPageDto<T>; playlists?: BackendPageDto<T> }>(searchPath, params);
        const page = scope === 'TRACK' ? result?.tracks : scope === 'ALBUM' ? result?.albums : result?.playlists;
        return mapHaloPage(providerId, page, offset, map);
    };
    const search: OnlineSearchProvider | undefined = client.canSearch && supports('SEARCH_TRACKS') ? {
        searchSongs: (query, limit, offset) => readSearch('TRACK', query, limit, offset, track),
        searchAlbums: supports('SEARCH_ALBUMS') && supports('ALBUM_TRACKS')
            ? (query, limit, offset) => readSearch('ALBUM', query, limit, offset, album) : undefined,
        searchPlaylists: supports('SEARCH_PLAYLISTS') && supports('PLAYLIST_TRACKS')
            ? (query, limit, offset) => readSearch('PLAYLIST', query, limit, offset, playlist) : undefined,
    } : undefined;

    const catalog: OnlineCatalogProvider = client.canReadCatalog ? {
        getPlaylistDetail: supports('PLAYLIST_DETAIL') ? async (id, collection) => {
            const result = await resource<BackendPlaylistDetailDto>('PLAYLIST', id, collection, '', pageQuery(1, 0, 500))
                .catch(error => { if (absentHaloResource(error)) return null; throw error; });
            if (!result) return null;
            const bindingId = resourceData(collection)?.haloBindingId;
            return mapPlaylist(providerId, result.summary, typeof bindingId === 'string' ? bindingId : undefined);
        } : undefined,
        getPlaylistTracks: supports('PLAYLIST_TRACKS') ? async (id, limit, offset, collection) => {
            const ref = haloResourceRef(providerId, 'PLAYLIST', collection ?? id, serverId);
            const bindingId = client.bindingId();
            const result = await client.readRef<BackendPlaylistDetailDto>('catalog', ref, '', pageQuery(limit, offset, 500), collection);
            const page = result && { items: result.tracks, total: result.total, hasMore: result.hasMore, nextOffset: result.nextOffset };
            const tracksPage = mapHaloPage(providerId, page, offset, row => {
                const song = mapTrack(providerId, row, row.ref?.kind === 'CLOUD_TRACK' ? bindingId ?? undefined : undefined);
                const position = rowPolicy?.omitLiked && (collection?.isLiked || result?.summary?.playlistKind === 'LIKED')
                    ? null : haloPlaylistRow(song, ref);
                return position ? { ...song, collectionRowId: position.key } : song;
            });
            // The first page's own answer carries the collection summary: the detail comes with the
            // tracks instead of being read again for its cover and description.
            if (offset !== 0 || !result?.summary) return tracksPage;
            const storedBinding = resourceData(collection)?.haloBindingId;
            const personalBinding = result.summary.isPrivate || result.summary.ownedByCaller ? bindingId : null;
            const detailBinding = typeof storedBinding === 'string' ? storedBinding : personalBinding ?? undefined;
            return { ...tracksPage, detail: mapPlaylist(providerId, result.summary, detailBinding) };
        } : undefined,
        getAlbumDetail: supports('ALBUM_DETAIL') ? async (id, collection) => {
            const result = await resource<BackendAlbumDetailDto>('ALBUM', id, collection)
                .catch(error => { if (absentHaloResource(error)) return null; throw error; });
            if (!result) return null;
            return {
                ...album(result.summary),
                description: result.description ?? undefined,
                artists: result.artists?.map(row => ({ id: mapArtist(providerId, row).id, name: row.name })),
            };
        } : undefined,
        getAlbumTracks: supports('ALBUM_TRACKS') ? async (id, limit = 100, offset = 0, collection) => {
            if (client.legacy) {
                const result = await resource<BackendAlbumDetailDto>('ALBUM', id, collection);
                if (!Array.isArray(result?.tracks)) throw invalidHaloResponse(providerId, 'album tracks');
                return mapHaloPage(providerId, sliceHaloPage(result.tracks, offset, limit), offset, track);
            }
            const page = await resource<BackendPageDto<BackendTrackDto>>('ALBUM', id, collection, '/tracks', pageQuery(limit, offset, 200));
            return mapHaloPage(providerId, page, offset, track);
        } : undefined,
        getArtistDetail: supports('ARTIST_DETAIL') ? async id => {
            const result = await resource<BackendArtistDetailDto>('ARTIST', id)
                .catch(error => { if (absentHaloResource(error)) return null; throw error; });
            return result ? mapArtist(providerId, result.summary, result.bio) : null;
        } : undefined,
        getArtistSongs: supports('ARTIST_TRACKS') ? async (id, limit, offset) => {
            const page = await resource<BackendPageDto<BackendTrackDto>>('ARTIST', id, undefined, '/tracks', pageQuery(limit, offset, 200));
            return mapHaloPage(providerId, page, offset, track);
        } : undefined,
        getArtistAlbums: supports('ARTIST_ALBUMS') ? async (id, limit, offset) => {
            const page = await resource<BackendPageDto<BackendAlbumSummaryDto>>('ARTIST', id, undefined, '/albums', pageQuery(limit, offset, 200));
            return mapHaloPage(providerId, page, offset, album);
        } : undefined,
        artistSongsUseNextOffset: supports('ARTIST_TRACKS'),
    } : {};

    const exploreItem = (item: BackendExploreItem): ProviderExploreItem => {
        const detail = { wideCoverUrl: item.wideCoverUrl ?? undefined, subtitle: item.subtitle ?? undefined };
        if (item.kind === 'song' && item.song) return { ...detail, kind: 'song', song: track(item.song) };
        if (item.kind === 'collection' && (item.playlist || item.album)) {
            return { ...detail, kind: 'collection', collection: item.playlist ? playlist(item.playlist) : album(item.album!), isMix: item.isMix };
        }
        throw invalidHaloResponse(providerId, 'explore item');
    };
    const exploreParams = (cursor?: string) => ({
        ...(cursor ? { cursor } : {}), ...(serverId ? { serverId } : {}),
    });
    const exploreHeaders = (cursor?: string, listened?: UnifiedSong[]) =>
        haloExploreHeaders(providerId, client.authenticated, client.canReadPersonalExplore(), cursor, listened);
    const hasSections = supports('EXPLORE_SECTION_ITEMS');
    let explore: OnlineExploreProvider | undefined;
    if (client.canExplore && supports('EXPLORE_FEED')) {
        explore = {
            getFeed: async (cursor, listened) => {
                const result = await client.read<{
                    sections: Array<{ id: string; title: string; items: BackendExploreItem[]; moreCursor?: string | null; changesWithRead?: boolean }>;
                    nextCursor?: string | null;
                    refreshReadsAnew?: boolean;
                }>(`${explorePath}/feed`, exploreParams(cursor), exploreHeaders(cursor, listened));
                if (!Array.isArray(result?.sections)) throw invalidHaloResponse(providerId, 'explore sections');
                return {
                    sections: result.sections.map(section => ({
                        id: section.id, title: section.title, items: section.items.map(exploreItem),
                        moreCursor: hasSections ? section.moreCursor ?? undefined : undefined,
                        changesWithRead: section.changesWithRead,
                    })),
                    nextCursor: result.nextCursor ?? undefined, refreshReadsAnew: result.refreshReadsAnew,
                };
            },
            getSectionItems: hasSections ? async cursor => {
                const page = await client.read<{ items: BackendExploreItem[]; moreCursor?: string | null }>(
                    `${explorePath}/section`, exploreParams(cursor), exploreHeaders(cursor));
                if (!Array.isArray(page?.items)) throw invalidHaloResponse(providerId, 'explore section items');
                return { items: page.items.map(exploreItem), moreCursor: page.moreCursor ?? undefined };
            } : undefined,
        };
    } else if (client.canExplore && supports('EXPLORE_HOME')) {
        explore = {
            getFeed: async () => {
                const result = await client.read<{
                    blocks: Array<{ id: string; title: string; playlists: BackendPlaylistSummaryDto[]; tracks: BackendTrackDto[]; albums: BackendAlbumSummaryDto[] }>;
                }>(explorePath, { limit: '12' });
                if (!Array.isArray(result?.blocks)) throw invalidHaloResponse(providerId, 'explore blocks');
                const sections = result.blocks.map(({ id, title, playlists, tracks, albums }) => ({
                    id, title,
                    items: [
                        ...(playlists ?? []).map(row => ({ kind: 'collection' as const, collection: playlist(row) })),
                        ...(albums ?? []).map(row => ({ kind: 'collection' as const, collection: album(row) })),
                        ...(tracks ?? []).map(row => ({ kind: 'song' as const, song: track(row) })),
                    ],
                }));
                return { sections, refreshReadsAnew: true };
            },
        };
    }
    return { catalog, search, explore };
}
