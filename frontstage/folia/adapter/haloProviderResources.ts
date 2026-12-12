// AGPL-3.0 · Halo DTOs and Folia resource identities

import type { SongResult, UnifiedSong } from '../types';
import {
    OnlineProviderError,
    type JsonValue,
    type MediaId,
    type ProviderCollection,
    type ProviderErrorCode,
    type ProviderPage,
} from '../types/onlineMusic';
import type { PersonalFmLaunch } from '../types/personalFm';
import { getPlaybackSourceRef } from '../utils/appPlaybackGuards';
import { HaloApiError } from './haloApi';
import { getHaloSourcePolicy } from './haloSourcePolicy';
import { decodeResourceRef, encodeResourceRef, type HaloResourceRef, type ResourceKindName } from './resourceRef';

export interface BackendArtistSummaryDto {
    ref: HaloResourceRef;
    name: string;
    avatarUrl?: string | null;
    albumCount?: number | null;
    metadata?: BackendCollectionMetadata | null;
}

export interface BackendAlbumSummaryDto {
    ref: HaloResourceRef;
    title: string;
    coverUrl?: string | null;
    trackCount?: number | null;
    publishTimeMs?: number | null;
    metadata?: BackendCollectionMetadata | null;
}

export interface BackendTrackDto {
    ref: HaloResourceRef;
    title: string;
    artists?: BackendArtistSummaryDto[];
    album?: BackendAlbumSummaryDto | null;
    durationMs?: number;
    coverUrl?: string | null;
    coverProxyRef?: HaloResourceRef | null;
    availabilityHint?: string;
    availability?: string;
    opaqueIds?: Record<string, string>;
    listenCount?: number | null;
    metadata?: {
        aliases?: string[] | null;
        translatedTitles?: string[] | null;
        alternateArtistName?: string | null;
        listenCount?: number | null;
        pageUrl?: string | null;
        availabilityLabel?: string | null;
    } | null;
}

export interface BackendPlaylistSummaryDto {
    ref: HaloResourceRef;
    title: string;
    description?: string | null;
    coverUrl?: string | null;
    creatorName?: string | null;
    creatorId?: string | null;
    trackCount?: number;
    owned?: boolean;
    ownedByCaller?: boolean;
    isLiked?: boolean;
    isPrivate?: boolean;
    playlistKind?: string | null;
    metadata?: BackendCollectionMetadata | null;
}

interface BackendCollectionMetadata {
    trackCount?: number | null;
    albumCount?: number | null;
    aliases?: string[] | null;
    publisher?: string | null;
    playCount?: number | null;
    updatedAt?: number | null;
    tracksUpdatedAt?: number | null;
    liked?: boolean | null;
    personalFm?: { mode: PersonalFmLaunch['mode']; submode?: string | null; station?: string | null } | null;
}

export interface BackendPageDto<T> {
    items: T[];
    total?: number;
    hasMore?: boolean;
    nextOffset?: number | null;
}

export const invalidHaloResponse = (providerId: string, field: string): OnlineProviderError => (
    new OnlineProviderError('invalid-response', `Invalid Halo response: ${field}`, providerId)
);

export function toOnlineProviderError(providerId: string, err: unknown): OnlineProviderError {
    if (err instanceof OnlineProviderError) return err;
    if (err instanceof HaloApiError) {
        const error = (code: ProviderErrorCode) => new OnlineProviderError(
            code, err.message, providerId, err, err.status, err.retryAfterMs,
        );
        if (err.code === 'invalid_response') return error('invalid-response');
        if (err.status === 401 || err.code === 'rebind_required' || err.code === 'auth_expired' || err.code === 'auth_required') {
            return error('auth-required');
        }
        if (err.code === 'unsupported_operation') return error('unsupported');
        if (err.status === 403 && err.code === 'not_public') {
            return error('not-public');
        }
        return error(err.status >= 500 || err.status === 0 ? 'network' : 'unavailable');
    }
    return new OnlineProviderError('network', err instanceof Error ? err.message : String(err), providerId, err);
}

export function requiredItems<T>(providerId: string, page: { items: T[] } | null | undefined): T[] {
    if (!Array.isArray(page?.items)) throw invalidHaloResponse(providerId, 'items');
    return page.items;
}

export function mapHaloPage<T, R>(
    providerId: string,
    page: BackendPageDto<T> | null | undefined,
    offset: number,
    map: (item: T) => R,
): ProviderPage<R> {
    const items = requiredItems(providerId, page).map(map);
    const total = typeof page?.total === 'number' && page.total >= 0 ? page.total : undefined;
    const nextOffset = page?.nextOffset ?? offset + items.length;
    if (!Number.isSafeInteger(nextOffset) || nextOffset < offset) throw invalidHaloResponse(providerId, 'nextOffset');
    const hasMore = page?.hasMore ?? (total !== undefined && nextOffset < total);
    if (hasMore && nextOffset <= offset) throw invalidHaloResponse(providerId, 'nextOffset');
    return { items, ...(total === undefined ? {} : { total }), hasMore, nextOffset };
}

export function sliceHaloPage<T>(items: T[], offset: number, limit: number): BackendPageDto<T> {
    const nextOffset = Math.min(offset + limit, items.length);
    return { items: items.slice(offset, nextOffset), total: items.length, hasMore: nextOffset < items.length };
}

type ResourceInput = MediaId | SongResult | ProviderCollection;

export function resourceData(input?: ResourceInput): Record<string, JsonValue> | undefined {
    if (typeof input !== 'object' || input === null) return undefined;
    if ('sourceRef' in input && input.sourceRef?.kind === 'online') return input.sourceRef.providerData;
    return 'providerData' in input ? input.providerData : undefined;
}

function valueId(input: ResourceInput): string {
    if (typeof input === 'string' || typeof input === 'number') return String(input);
    if ('sourceRef' in input && input.sourceRef?.kind === 'online') return input.sourceRef.mediaId;
    return String(input.id);
}

function scopedCatalogId(ref: HaloResourceRef): string {
    return ref.serverId ? encodeResourceRef(ref) : ref.itemId;
}

function decodedRef(id: unknown): HaloResourceRef | null {
    if (typeof id !== 'string') return null;
    try { return decodeResourceRef(id); } catch { return null; }
}

export function haloResourceRef(
    providerId: string, kind: ResourceKindName, input: ResourceInput, defaultServerId: string | null,
): HaloResourceRef {
    if (typeof input === 'object') {
        const source = 'providerId' in input ? input.providerId
            : 'sourceRef' in input && input.sourceRef?.kind === 'online' ? input.sourceRef.providerId : undefined;
        if (source && source !== providerId) throw new OnlineProviderError('unavailable', 'Resource belongs to another music source', providerId);
    }
    const id = valueId(input);
    const data = resourceData(input);
    const storedRef = decodedRef(data?.encodedRef);
    // Older Folia entries have a bare id and stored serverId. Album and artist navigation can carry only an id.
    const idRef = decodedRef(id);
    const ref = storedRef?.itemId === id ? storedRef : idRef?.serverId || idRef?.kind === 'CLOUD_TRACK' ? idRef : null;
    if (ref) {
        if (ref.provider !== providerId || ref.kind !== kind || (idRef && storedRef && idRef.itemId !== storedRef.itemId)) {
            throw new OnlineProviderError('unavailable', 'Resource belongs to another music source', providerId);
        }
        return ref;
    }
    const serverId = typeof data?.serverId === 'string' || data?.serverId === null ? data.serverId : defaultServerId;
    return { provider: providerId, serverId, kind, itemId: id };
}

export function haloTrackRef(providerId: string, input: SongResult | MediaId, serverId: string | null): HaloResourceRef {
    const storedRef = decodedRef(resourceData(input)?.encodedRef) ?? decodedRef(valueId(input));
    const kind = storedRef?.kind === 'CLOUD_TRACK' || (typeof input === 'object' && input.sourceRef?.kind === 'online'
        && input.sourceRef.variant === 'cloud') ? 'CLOUD_TRACK' : 'TRACK';
    return haloResourceRef(providerId, kind, input, serverId);
}

function httpsSongPage(value: JsonValue | undefined, origin: string | undefined): string | null {
    if (typeof value !== 'string' || !/^https:\/\//i.test(value)) return null;
    try {
        const url = new URL(value);
        return !url.username && !url.password && (origin === undefined || url.origin === origin) ? value : null;
    } catch {
        return null;
    }
}

export function haloSongPageUrl(providerId: string, song: SongResult, defaultServerId: string | null): string | null {
    const data = resourceData(song);
    const source = getPlaybackSourceRef(song);
    if (source.kind !== 'online' || source.variant === 'cloud' || song.itemKind === 'cloud' || song.sourceType === 'cloud'
        || data?.isPrivate === true) return null;
    let ref: HaloResourceRef;
    try {
        ref = haloTrackRef(providerId, song, defaultServerId);
    } catch {
        return null;
    }
    if (ref.kind !== 'TRACK' || ref.serverId !== null) return null;

    const page = getHaloSourcePolicy(providerId)?.songPage;
    const supplied = httpsSongPage(data?.pageUrl, page?.origin);
    if (supplied || typeof data?.haloBindingId === 'string') return supplied;
    return page?.fallback(ref.itemId, song) ?? null;
}

/** Absolute positions from the bound provider's playlist snapshot, independent of the visible sort order. */
export function haloPlaylistRow(song: SongResult, playlist: HaloResourceRef) {
    const data = resourceData(song);
    const track = decodedRef(data?.encodedRef);
    const unscopedRows = playlist.serverId === null ? getHaloSourcePolicy(playlist.provider)?.playlistRows : undefined;
    if ((!playlist.serverId && !unscopedRows) || track?.kind !== 'TRACK' || track.provider !== playlist.provider
        || track.serverId !== playlist.serverId || data?.playlistRowRef !== encodeResourceRef(playlist)) return null;
    const indexText = data.playlistRowIndex;
    if (typeof indexText !== 'string' || !/^\d+$/.test(indexText)) return null;
    const index = Number(indexText);
    if (!Number.isSafeInteger(index) || index > 2_147_483_647) return null;
    const revision = typeof data.playlistRowRevision === 'string' && data.playlistRowRevision ? data.playlistRowRevision : null;
    const id = unscopedRows?.unscopedId(data) ?? null;
    if (unscopedRows && !id) return null;
    return { index, revision, id, trackId: track.itemId, key: id ?? JSON.stringify([data.playlistRowRef, revision, index]) };
}

function collectionMetadata(meta?: BackendCollectionMetadata | null): Partial<ProviderCollection> {
    return {
        trackCount: meta?.trackCount ?? undefined,
        albumCount: meta?.albumCount ?? undefined,
        aliases: meta?.aliases ?? undefined,
        publisher: meta?.publisher ?? undefined,
        playCount: meta?.playCount ?? undefined,
        updatedAt: meta?.updatedAt ?? undefined,
        tracksUpdatedAt: meta?.tracksUpdatedAt ?? undefined,
    };
}

// Catalog previews can omit nested artist and album identifiers.
export type CatalogTrack = Omit<BackendTrackDto, 'artists' | 'album'> & {
    artists?: Partial<BackendArtistSummaryDto>[];
    album?: Partial<BackendAlbumSummaryDto> | null;
};

export function mapTrack(providerId: string, raw: CatalogTrack, bindingId?: string): UnifiedSong {
    if (!raw?.ref?.itemId) throw invalidHaloResponse(providerId, 'track.ref');
    const { itemId, serverId } = raw.ref;
    const sourceId = raw.ref.provider;
    const cloud = raw.ref.kind === 'CLOUD_TRACK';
    const coverUrl = raw.coverUrl ?? raw.album?.coverUrl ?? undefined;
    const artists = (raw.artists ?? []).map(artist => ({
        id: artist.ref?.itemId ?? artist.name ?? 'unknown',
        name: artist.name ?? '未知歌手',
        catalogRef: !cloud && artist.ref?.itemId
            ? { providerId: sourceId, kind: 'artist' as const, id: scopedCatalogId(artist.ref) }
            : undefined,
    }));
    const albumRef = raw.album?.ref;
    const availability = raw.availabilityHint ?? raw.availability;
    const availabilityLabel = typeof raw.metadata?.availabilityLabel === 'string'
        ? raw.metadata.availabilityLabel.trim() : '';
    const fee = getHaloSourcePolicy(sourceId)?.feeFromTrack?.(raw.opaqueIds);
    const listenCount = raw.metadata?.listenCount ?? raw.listenCount;
    const encodedRef = encodeResourceRef(raw.ref);
    // Only the caller's verified context can supply a Halo binding.
    const opaqueIds = { ...raw.opaqueIds };
    delete opaqueIds.haloBindingId;
    return {
        id: cloud ? encodedRef : itemId,
        name: raw.title ?? '',
        aliases: raw.metadata?.aliases ?? undefined,
        translatedNames: raw.metadata?.translatedTitles ?? undefined,
        artists: artists.length > 0 ? artists : [{ id: 'unknown', name: '未知歌手' }],
        album: {
            id: albumRef?.itemId || 'unknown',
            name: raw.album?.title ?? '',
            coverUrl,
            catalogRef: !cloud && albumRef?.itemId ? { providerId: sourceId, kind: 'album', id: scopedCatalogId(albumRef) } : undefined,
        },
        durationMs: typeof raw.durationMs === 'number' ? raw.durationMs : 0,
        sourceRef: {
            kind: 'online', providerId: sourceId, mediaId: itemId,
            ...(cloud ? { variant: 'cloud' } : {}),
            providerData: {
                ...opaqueIds,
                encodedRef,
                serverId,
                ...(raw.coverProxyRef ? { coverRef: encodeResourceRef(raw.coverProxyRef) } : {}),
                ...(bindingId ? { haloBindingId: bindingId } : {}),
                ...(availability ? { availability } : {}),
                ...(availability === 'TAKEN_DOWN' && availabilityLabel ? { availabilityLabel } : {}),
                ...(raw.metadata?.pageUrl ? { pageUrl: raw.metadata.pageUrl } : {}),
                ...(raw.metadata?.alternateArtistName ? { alternateArtistName: raw.metadata.alternateArtistName } : {}),
            },
        },
        ...(cloud ? { itemKind: 'cloud' } : {}),
        fee: fee ?? (availability === 'VIP_OR_PAID' ? 1 : 0),
        ...(typeof listenCount === 'number' && listenCount >= 0 ? { listenCount } : {}),
    };
}

export function haloPlaylistKind(playlist: ProviderCollection): string | undefined {
    const sourceKind = getHaloSourcePolicy(playlist.providerId)?.playlistKind?.(playlist);
    const kind = playlist.providerData?.playlistKind;
    return sourceKind ?? (typeof kind === 'string' ? kind : undefined);
}

export function mapPlaylist(providerId: string, raw: BackendPlaylistSummaryDto, bindingId?: string): ProviderCollection {
    if (!raw?.ref?.itemId) throw invalidHaloResponse(providerId, 'playlist.ref');
    const fm = raw.metadata?.personalFm;
    const playlist: ProviderCollection = {
        ...collectionMetadata(raw.metadata),
        providerId,
        id: scopedCatalogId(raw.ref),
        name: raw.title ?? '',
        type: fm ? 'radio' : 'playlist',
        coverUrl: raw.coverUrl ?? undefined,
        description: raw.description ?? undefined,
        trackCount: raw.metadata?.trackCount ?? raw.trackCount,
        isOwned: raw.ownedByCaller ?? raw.owned,
        isLiked: raw.metadata?.liked ?? raw.isLiked,
        ...(fm ? { personalFm: { mode: fm.mode, scene: fm.submode ?? null, station: fm.station } } : {}),
        creator: raw.creatorName ? { id: raw.creatorId || raw.creatorName, nickname: raw.creatorName } : undefined,
        providerData: {
            serverId: raw.ref.serverId,
            encodedRef: encodeResourceRef(raw.ref),
            ...(raw.playlistKind ? { playlistKind: raw.playlistKind } : {}),
            ...(bindingId ? { haloBindingId: bindingId } : {}),
            ...(raw.isPrivate ? { isPrivate: true } : {}),
        },
    };
    return haloPlaylistKind(playlist) === 'LIKED' ? { ...playlist, isLiked: true } : playlist;
}

export function mapAlbum(providerId: string, raw: BackendAlbumSummaryDto): ProviderCollection {
    if (!raw?.ref?.itemId) throw invalidHaloResponse(providerId, 'album.ref');
    return {
        ...collectionMetadata(raw.metadata),
        providerId,
        id: scopedCatalogId(raw.ref),
        name: raw.title ?? '',
        type: 'album',
        coverUrl: raw.coverUrl ?? undefined,
        trackCount: raw.metadata?.trackCount ?? raw.trackCount ?? undefined,
        publishedAt: raw.publishTimeMs ?? undefined,
        providerData: { serverId: raw.ref.serverId, encodedRef: encodeResourceRef(raw.ref) },
    };
}

export function mapArtist(providerId: string, raw: BackendArtistSummaryDto, description?: string | null): ProviderCollection {
    if (!raw?.ref?.itemId) throw invalidHaloResponse(providerId, 'artist.ref');
    return {
        ...collectionMetadata(raw.metadata),
        providerId,
        id: scopedCatalogId(raw.ref),
        name: raw.name ?? '',
        type: 'artist',
        coverUrl: raw.avatarUrl ?? undefined,
        description: description ?? undefined,
        albumCount: raw.metadata?.albumCount ?? raw.albumCount ?? undefined,
        providerData: { serverId: raw.ref.serverId, encodedRef: encodeResourceRef(raw.ref) },
    };
}
