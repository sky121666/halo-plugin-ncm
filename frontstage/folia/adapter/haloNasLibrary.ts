// AGPL-3.0 · NAS library reads and playlist names scoped to the current Halo binding.

import { getHaloRuntimeConfig, haloFetchJson, hasHaloRuntimeConfig } from './haloApi';
import { getHaloProviderDescriptor } from './haloAuthFlows';
import { buildProviderScopeTag, getActivePrivacyScope } from './haloPrivacyScope';
import {
    invalidHaloResponse, mapAlbum, mapArtist, mapHaloPage, mapTrack, requiredItems, resourceData, toOnlineProviderError,
    type BackendAlbumSummaryDto, type BackendArtistSummaryDto, type BackendPageDto, type BackendPlaylistSummaryDto,
    type BackendTrackDto,
} from './haloProviderResources';
import { decodeResourceRef, type HaloResourceRef, type ResourceKindName } from './resourceRef';
import { OnlineProviderError, type ProviderCollection } from '../types/onlineMusic';

const HALO_NAS_PROVIDER = 'subsonic';

export interface HaloNasServerProfile {
    apiVersion?: string;
    serverType?: string;
    serverVersion?: string;
    openSubsonic: boolean;
    extensions: { name: string; versions: number[] }[];
    musicFolderCount?: number;
    username: string;
}

const views = {
    profile: 'BOUND_SERVER_PROFILE',
    albums: 'BOUND_ALBUMS',
    artists: 'BOUND_ARTISTS',
    random: 'BOUND_RANDOM_TRACKS',
} as const;
export type HaloNasView = keyof typeof views;

function currentBinding() {
    const descriptor = getHaloProviderDescriptor(HALO_NAS_PROVIDER);
    const scope = getActivePrivacyScope();
    const binding = scope.providers[HALO_NAS_PROVIDER];
    const effective = descriptor?.effective;
    if (!hasHaloRuntimeConfig() || !descriptor?.enabled || descriptor.serverModel !== 'ADMIN_MANAGED_SERVER'
        || !effective?.bound || !(effective.canReadLibrary ?? effective.canBind)
        || !binding?.bindingId || !binding.serverId || scope.ownerKey === 'guest'
        || effective.bindingId !== binding.bindingId || effective.serverId !== binding.serverId
        || (effective.ownerKey && effective.ownerKey !== scope.ownerKey)) return null;
    return {
        ownerKey: scope.ownerKey,
        bindingId: binding.bindingId,
        serverId: binding.serverId,
        scopeTag: buildProviderScopeTag(HALO_NAS_PROVIDER, scope),
        operations: descriptor.operations ?? [],
        canWrite: effective.canWrite,
    };
}

export function getHaloNasHomeKey(): string | null {
    const binding = currentBinding();
    return binding && Object.values(views).some(operation => binding.operations.includes(operation))
        ? binding.scopeTag : null;
}

function assertBoundRef(ref: HaloResourceRef | null | undefined, serverId: string, kind: ResourceKindName) {
    if (ref?.provider !== HALO_NAS_PROVIDER || ref.serverId !== serverId || ref.kind !== kind || !ref.itemId) {
        throw invalidHaloResponse(HALO_NAS_PROVIDER, 'bound NAS resource');
    }
}

function authorizedPlaylistRef(playlist: ProviderCollection, binding: NonNullable<ReturnType<typeof currentBinding>>) {
    const data = resourceData(playlist);
    if (!binding.canWrite || !binding.operations.includes('PLAYLIST_RENAME') || playlist.providerId !== HALO_NAS_PROVIDER
        || playlist.type !== 'playlist' || playlist.isOwned !== true || playlist.isLiked
        || data?.haloBindingId !== binding.bindingId || typeof data.encodedRef !== 'string') return null;
    try {
        const resource = decodeResourceRef(data.encodedRef);
        assertBoundRef(resource, binding.serverId, 'PLAYLIST');
        return data.encodedRef;
    } catch {
        return null;
    }
}

async function request<T>(binding: NonNullable<ReturnType<typeof currentBinding>>, view: string, operation: string,
    query: Record<string, string> = {}, body?: object, signal?: AbortSignal): Promise<T> {
    const assertScope = () => {
        const current = currentBinding();
        if (current?.scopeTag !== binding.scopeTag || !current.operations.includes(operation) || (body && !current.canWrite)) {
            throw new DOMException('Halo NAS binding changed', 'AbortError');
        }
    };
    assertScope();
    const params = new URLSearchParams({ ...query, serverId: binding.serverId, expectedBindingId: binding.bindingId });
    try {
        const result = await haloFetchJson<T>(`${getHaloRuntimeConfig().ucBase}/providers/${HALO_NAS_PROVIDER}/me/${view}?${params}`, {
            cache: 'no-store', redirect: 'manual', signal,
            headers: { 'X-Music-Expected-Owner': binding.ownerKey },
            ...(body ? { method: 'POST', body: JSON.stringify(body) } : {}),
        });
        assertScope();
        return result;
    } catch (error) {
        assertScope();
        throw toOnlineProviderError(HALO_NAS_PROVIDER, error);
    }
}

export function createHaloNasBrowser() {
    const binding = currentBinding();
    if (!binding) return null;
    const { serverId, bindingId } = binding;
    const isCurrent = () => currentBinding()?.scopeTag === binding.scopeTag;
    const read = <T>(path: string, view: HaloNasView, query?: Record<string, string>, signal?: AbortSignal) =>
        request<T>(binding, path, views[view], query, undefined, signal);
    const readCollections = async <T extends { ref?: HaloResourceRef }>(
        view: 'albums' | 'artists', offset: number, limit: number, signal: AbortSignal,
        map: (provider: string, row: T) => ProviderCollection,
    ) => {
        const page = await read<BackendPageDto<T>>(`bound-${view}`, view, { offset: String(offset), limit: String(limit) }, signal);
        return mapHaloPage(HALO_NAS_PROVIDER, page, offset, row => {
            assertBoundRef(row?.ref, serverId, view === 'albums' ? 'ALBUM' : 'ARTIST');
            const collection = map(HALO_NAS_PROVIDER, row);
            return { ...collection, providerData: { ...collection.providerData, haloBindingId: bindingId } };
        });
    };
    return {
        isCurrent,
        supports: (view: HaloNasView) => binding.operations.includes(views[view]),
        profile: async (signal: AbortSignal) => {
            const result = await read<HaloNasServerProfile>('bound-server', 'profile', undefined, signal);
            if (!result?.username || !Array.isArray(result.extensions)) throw invalidHaloResponse(HALO_NAS_PROVIDER, 'server profile');
            return result;
        },
        albums: (offset: number, limit: number, signal: AbortSignal) => (
            readCollections<BackendAlbumSummaryDto>('albums', offset, limit, signal, mapAlbum)
        ),
        artists: (offset: number, limit: number, signal: AbortSignal) => (
            readCollections<BackendArtistSummaryDto>('artists', offset, limit, signal, mapArtist)
        ),
        random: async (limit: number, signal: AbortSignal) => {
            const result = await read<{ items: BackendTrackDto[] }>('bound-random-tracks', 'random', { limit: String(limit) }, signal);
            return requiredItems(HALO_NAS_PROVIDER, result).map(row => {
                assertBoundRef(row?.ref, serverId, 'TRACK');
                return mapTrack(HALO_NAS_PROVIDER, row, bindingId);
            });
        },
    };
}

export function canRenameHaloNasPlaylist(playlist: ProviderCollection): boolean {
    const binding = currentBinding();
    return Boolean(binding && authorizedPlaylistRef(playlist, binding));
}

export async function renameHaloNasPlaylist(playlist: ProviderCollection, title: string): Promise<void> {
    const binding = currentBinding();
    const playlistRef = binding && authorizedPlaylistRef(playlist, binding);
    if (!binding || !playlistRef) throw new OnlineProviderError('unsupported', '这张 NAS 歌单无法改名', HALO_NAS_PROVIDER);
    const name = title.trim();
    const confirmed = await request<BackendPlaylistSummaryDto>(binding, 'playlist-rename', 'PLAYLIST_RENAME', {}, { playlistRef, title: name });
    assertBoundRef(confirmed?.ref, binding.serverId, 'PLAYLIST');
    if (confirmed.title !== name || confirmed.ownedByCaller !== true
        || confirmed.ref.itemId !== decodeResourceRef(playlistRef).itemId) {
        throw invalidHaloResponse(HALO_NAS_PROVIDER, 'renamed playlist');
    }
}
