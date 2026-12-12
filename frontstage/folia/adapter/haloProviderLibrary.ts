// AGPL-3.0 · Bound Halo libraries and recommendations

import i18n from '../i18n/config';
import type { SongResult } from '../types';
import {
    OnlineProviderError,
    type DailyStyleGroup,
    type DailyStyleSelection,
    type ListeningRankRange,
    type MediaId,
    type OnlineCatalogProvider,
    type OnlineLibraryProvider,
    type OnlineMutationProvider,
    type OnlineRecommendationProvider,
    type ProviderCollection,
    type ProviderHistoryEntry,
    type ProviderUser,
    type RecommendationPreferences,
} from '../types/onlineMusic';
import type { PersonalFmCatalog, PersonalFmModeId } from '../types/personalFm';
import { DEFAULT_PERSONAL_FM_CATALOG } from '../services/onlineMusic/fmModes';
import { getHaloSourcePolicy } from './haloSourcePolicy';
import { readRecommendationPreferenceEntries } from '../services/onlineMusic/recommendationPreferences';
import { createResumableNasPlaylistWriter } from './haloNasPlaylistCreation';
import {
    haloPlaylistKind, haloPlaylistRow, haloResourceRef, haloTrackRef, invalidHaloResponse, mapAlbum, mapHaloPage, mapPlaylist, mapTrack, requiredItems,
    resourceData, sliceHaloPage,
    type BackendAlbumSummaryDto, type BackendPageDto, type BackendPlaylistSummaryDto, type BackendTrackDto,
} from './haloProviderResources';

type Query = Record<string, string> | URLSearchParams;

export interface HaloPersonalClient {
    providerId: string;
    serverId: string | null;
    legacy: boolean;
    preferenceEntries?: string[];
    cloudPlaybackEnabled?: boolean;
    cloudTrackDelivery?: 'DIRECT' | 'PROXY';
    readOperation(operation: string): boolean;
    writeOperation(operation: string): boolean;
    read<T>(view: string, query?: Query): Promise<T>;
    write<T>(action: string, body: unknown, method?: 'POST' | 'DELETE'): Promise<T>;
    bindingId(): string | null;
    accountId(): string | null;
    getPlaylistTracks?: OnlineCatalogProvider['getPlaylistTracks'];
}

interface BackendCloudCollectionDto {
    id: string;
    title: string;
    description?: string | null;
    coverUrl?: string | null;
    trackCount?: number | null;
}

interface BackendListeningRankDto extends Omit<BackendCloudCollectionDto, 'id'> {
    range: ListeningRankRange;
}

interface BackendPersonalFmCatalog {
    name?: { labelKey?: string; labelFallback: string } | null;
    modes: { id: PersonalFmModeId; label: string; keywords?: string[] }[];
    scenes: { id: string; category: string; label: string; keywords?: string[] }[];
    categories: { id: string; label: string }[];
}

function mapPersonalFmCatalog(dto: BackendPersonalFmCatalog): PersonalFmCatalog {
    return {
        ...(dto.name ? { name: { labelKey: dto.name.labelKey ?? '', labelFallback: dto.name.labelFallback } } : {}),
        modes: dto.modes.map(row => ({
            id: row.id,
            labelKey: DEFAULT_PERSONAL_FM_CATALOG.modes.find(mode => mode.id === row.id)?.labelKey ?? '',
            labelFallback: row.label,
            keywords: row.keywords ?? [],
        })),
        scenes: dto.scenes.map(row => ({
            id: row.id,
            category: row.category,
            labelKey: DEFAULT_PERSONAL_FM_CATALOG.scenes.find(scene => scene.id === row.id)?.labelKey ?? '',
            labelFallback: row.label,
            keywords: row.keywords ?? [],
        })),
        categories: dto.categories.map(row => ({
            id: row.id,
            labelKey: DEFAULT_PERSONAL_FM_CATALOG.categories.find(category => category.id === row.id)?.labelKey ?? '',
            labelFallback: row.label,
        })),
    };
}

export function createHaloPersonalLibrary(client: HaloPersonalClient): {
    library?: OnlineLibraryProvider;
    catalog: OnlineCatalogProvider;
    recommendations?: OnlineRecommendationProvider;
    mutations?: OnlineMutationProvider;
} {
    const { providerId, serverId, readOperation, writeOperation } = client;
    const policy = getHaloSourcePolicy(providerId);
    const unsupported = (operation: string) => new OnlineProviderError('unsupported', `${providerId}: ${operation}`, providerId);
    const bindingMismatch = () => new OnlineProviderError('auth-required', 'Music account binding changed', providerId);
    const assertAccount = (userId?: MediaId) => {
        const accountId = client.accountId();
        if (accountId && userId !== undefined && String(userId) !== accountId) throw bindingMismatch();
    };
    const matchesBinding = (resource?: ProviderCollection | SongResult) => {
        const data = resourceData(resource);
        return (!data?.haloBindingId || data.haloBindingId === client.bindingId())
            && (typeof data?.serverId !== 'string' || data.serverId === serverId);
    };
    const assertPersonalResource = (resource?: ProviderCollection | SongResult) => {
        if (!matchesBinding(resource)) throw bindingMismatch();
        const data = resourceData(resource);
        if (typeof data?.haloAccountId === 'string') assertAccount(data.haloAccountId);
    };
    const readItems = async <T>(view: string, query?: Query): Promise<T[]> => (
        requiredItems(providerId, await client.read<{ items: T[] }>(view, query))
    );
    const readSongs = async (view: string, query?: Query) => (
        (await readItems<BackendTrackDto>(view, query)).map(row => mapTrack(providerId, row))
    );
    const readTrackPage = async (view: string, limit: number, offset: number, query?: Record<string, string>) => {
        const page = await client.read<BackendPageDto<BackendTrackDto>>(view, { ...query, ...personalPageQuery(limit, offset) });
        return mapHaloPage(providerId, page, offset, row => (
            mapTrack(providerId, row, row.ref?.kind === 'CLOUD_TRACK' ? client.bindingId() ?? undefined : undefined)
        ));
    };
    const write = async (action: string, body: unknown, method?: 'POST' | 'DELETE'): Promise<void> => {
        const answer = await client.write<{ ok: boolean }>(action, body, method);
        if (answer?.ok !== true) throw invalidHaloResponse(providerId, action);
    };
    const personalPlaylist = (row: BackendPlaylistSummaryDto) => mapPlaylist(providerId, row, client.bindingId() ?? undefined);
    const personalCollectionData = (userId?: MediaId) => ({
        serverId,
        haloBindingId: client.bindingId(),
        haloAccountId: userId === undefined ? client.accountId() : String(userId),
    });
    const playlistPage = readOperation('USER_PLAYLIST_PAGE');
    const playlistList = readOperation('USER_PLAYLISTS');
    const cloud = readOperation('CLOUD_COLLECTION') && readOperation('CLOUD_TRACKS');
    const ranks = readOperation('LISTENING_RANK_COLLECTIONS') && readOperation('LISTENING_RANK_TRACKS');
    const playlistStatus = readOperation('PLAYLIST_SUBSCRIPTION_STATUS');
    const albumStatus = readOperation('ALBUM_SUBSCRIPTION_STATUS');

    const library: OnlineLibraryProvider = {
        getUserPlaylists: async (userId, limit, offset) => {
            if (!playlistPage && !playlistList) throw unsupported('read playlists');
            assertAccount(userId);
            const page = playlistPage
                ? await client.read<BackendPageDto<BackendPlaylistSummaryDto>>('playlists', personalPageQuery(limit, offset))
                : sliceHaloPage(await readItems<BackendPlaylistSummaryDto>('playlists'), offset, limit);
            return mapHaloPage(providerId, page, offset, personalPlaylist);
        },
        getUserAlbums: readOperation('SAVED_ALBUMS') ? async (userId, limit, offset) => {
            assertAccount(userId);
            const query = personalPageQuery(limit, offset);
            const page = await client.read<BackendPageDto<BackendAlbumSummaryDto>>('albums', query);
            if (client.legacy && Array.isArray(page?.items)) {
                const next = page.nextOffset;
                if (typeof next === 'number' && next <= offset) {
                    return mapHaloPage(providerId, { ...page, nextOffset: offset, hasMore: false }, offset, row => mapAlbum(providerId, row));
                }
                if (page.hasMore === undefined && page.total === undefined) {
                    const hasMore = page.items.length >= Number(query.limit);
                    return mapHaloPage(providerId, { ...page, hasMore, total: hasMore ? undefined : offset + page.items.length },
                        offset, row => mapAlbum(providerId, row));
                }
            }
            return mapHaloPage(providerId, page, offset, row => mapAlbum(providerId, row));
        } : undefined,
        getLikedSongIds: readOperation('LIKED_TRACK_IDS') ? async userId => {
            assertAccount(userId);
            const result = await client.read<{ ids: string[]; whole?: boolean }>('likes');
            if (!Array.isArray(result?.ids) || result.ids.some(id => typeof id !== 'string')) {
                throw invalidHaloResponse(providerId, 'liked song ids');
            }
            return { ids: result.ids, whole: result.whole === true || (client.legacy && result.whole === undefined) };
        } : undefined,
        getLikedSongCount: readOperation('LIKED_TRACK_COUNT') ? async userId => {
            assertAccount(userId);
            const result = await client.read<{ count?: number | null }>('liked-count');
            if (result?.count === null) return null;
            if (typeof result?.count !== 'number' || !Number.isSafeInteger(result.count) || result.count < 0) {
                throw invalidHaloResponse(providerId, 'liked song count');
            }
            return result.count;
        } : undefined,
        areSongsLiked: readOperation('TRACK_LIKE_STATUS') ? async ids => {
            if (ids.length === 0) return {};
            const query = new URLSearchParams(ids.map(id => ['id', String(id)]));
            const result = await client.read<{ states: Record<string, boolean> }>('like-status', query);
            if (!result?.states || typeof result.states !== 'object' || Array.isArray(result.states)) {
                throw invalidHaloResponse(providerId, 'liked song states');
            }
            return Object.fromEntries(ids.flatMap(id => {
                const state = result.states[String(id)];
                return typeof state === 'boolean' ? [[String(id), state]] : [];
            }));
        } : undefined,
        getCloudCollection: cloud ? async user => {
            assertAccount(user?.id);
            const result = await client.read<{ item?: BackendCloudCollectionDto | null }>('cloud');
            if (!result || typeof result !== 'object') throw invalidHaloResponse(providerId, 'cloud collection');
            const item = result.item;
            if (!item) return null;
            if (!item.id) throw invalidHaloResponse(providerId, 'cloud collection id');
            const notice = client.cloudPlaybackEnabled === false ? '站点已关闭云盘播放，仍可浏览'
                : client.cloudTrackDelivery === 'PROXY' ? '云盘音频由站点转发' : undefined;
            return {
                providerId, id: `cloud-${user?.id ?? client.accountId() ?? client.bindingId()}-${item.id}`, type: 'cloud',
                name: item.title || i18n.t('home.cloud'), description: notice ?? item.description ?? undefined,
                coverUrl: item.coverUrl ?? undefined, trackCount: item.trackCount ?? undefined,
                creator: user, isOwned: false, providerData: personalCollectionData(user?.id),
            };
        } : undefined,
        getListeningRankCollections: ranks ? async (user: ProviderUser) => {
            assertAccount(user.id);
            const items = await readItems<BackendListeningRankDto>('listening-ranks');
            return items.map(item => {
                if (item.range !== 'week' && item.range !== 'all') throw invalidHaloResponse(providerId, 'listening rank range');
                return {
                    providerId, id: `listening-rank-${item.range}-${String(user.id)}`, type: 'listening_rank', listeningRank: item.range,
                    name: item.title || i18n.t(`listeningRank.${item.range}`),
                    description: item.description ?? i18n.t('listeningRank.description'),
                    coverUrl: item.coverUrl ?? user.avatarUrl, trackCount: item.trackCount ?? undefined,
                    creator: user, isOwned: false, providerData: personalCollectionData(user.id),
                };
            });
        } : undefined,
    };
    const catalog: OnlineCatalogProvider = {
        getCloudTracks: cloud ? async (limit, offset, collection) => {
            assertPersonalResource(collection);
            return readTrackPage('cloud-tracks', limit, offset);
        } : undefined,
        getListeningRankTracks: ranks ? async (range, limit, offset, collection) => {
            assertPersonalResource(collection);
            return readTrackPage('listening-rank-tracks', limit, offset, { range });
        } : undefined,
        getSubscriptionStatus: playlistStatus || albumStatus ? async (kind, id, collection) => {
            assertPersonalResource(collection);
            if (kind === 'playlist' ? !playlistStatus : !albumStatus) throw unsupported(`${kind} subscription status`);
            const ref = haloResourceRef(providerId, kind === 'album' ? 'ALBUM' : 'PLAYLIST', collection ?? id, serverId);
            if (ref.serverId !== serverId) throw bindingMismatch();
            const result = await client.read<{ subscribed: boolean }>('subscription-status', { kind, itemId: ref.itemId });
            if (typeof result?.subscribed !== 'boolean') throw invalidHaloResponse(providerId, 'subscription status');
            return result.subscribed;
        } : undefined,
    };

    const readHistory = readOperation('HISTORY_ENTRIES')
        ? () => readItems<ProviderHistoryEntry>('history-entries') : undefined;
    const recommendations: OnlineRecommendationProvider = {
        getDailySongs: readOperation('DAILY_TRACKS') ? (refresh) => readSongs('recommendations', refresh ? { refresh: 'true' } : undefined) : undefined,
        getPersonalFm: readOperation('PERSONAL_FM') ? (options) => {
            const query: Record<string, string> = {};
            if (readOperation('PERSONAL_FM_MODES') || (options?.station && readOperation('PERSONAL_FM_STATION_MODES'))) {
                if (options?.mode) query.mode = options.mode;
                if (options?.submode) query.submode = options.submode;
            }
            if (options?.station) query.station = options.station;
            return readSongs('personal-fm', query);
        } : undefined,
        getPersonalFmCatalog: readOperation('PERSONAL_FM_CATALOG') ? async station => mapPersonalFmCatalog(
            await client.read<BackendPersonalFmCatalog>('personal-fm-catalog', station ? { station } : undefined),
        ) : undefined,
        getRecommendedCollections: readOperation('RECOMMENDED_COLLECTIONS') ? async limit => (
            (await readItems<BackendPlaylistSummaryDto>('recommended-collections', { limit: String(limit) })).map(row => mapPlaylist(providerId, row))
        ) : undefined,
        getHistoryEntries: readHistory,
        getHistoryDates: readHistory ? async () => (await readHistory()).map(entry => entry.id) : undefined,
        getHistorySongs: readOperation('HISTORY_TRACKS') ? entry => (
            readSongs('history-tracks', { entryId: typeof entry === 'string' ? entry : entry.id })
        ) : undefined,
        dislikeSong: writeOperation('DAILY_DISLIKE') ? async id => {
            const answer = await client.write<{ replacement?: BackendTrackDto | null; limitReached: boolean; removed: boolean }>(
                'dislike-daily-track', { trackId: String(id) },
            );
            if (typeof answer?.removed !== 'boolean' || typeof answer.limitReached !== 'boolean') {
                throw invalidHaloResponse(providerId, 'daily dislike');
            }
            return { limitReached: answer.limitReached, removed: answer.removed, replacement: answer.replacement ? mapTrack(providerId, answer.replacement) : undefined };
        } : undefined,
        getDailyStyleGroups: readOperation('DAILY_STYLE_GROUPS') ? () => readItems<DailyStyleGroup>('daily-style-groups') : undefined,
        getDailyStyleSongs: readOperation('DAILY_STYLE_TRACKS') ? async () => {
            const result = await client.read<{ songs: BackendTrackDto[]; selection: DailyStyleSelection | null }>('daily-style-tracks');
            return { songs: requiredItems(providerId, result && { items: result.songs }).map(row => mapTrack(providerId, row)), selection: result.selection ?? null };
        } : undefined,
        setDailyStyle: writeOperation('DAILY_STYLE_SAVE') ? selection => write('daily-style', selection) : undefined,
        preferenceEntries: readRecommendationPreferenceEntries(client.preferenceEntries ?? ['explore', 'personal-fm', 'daily']),
        getRecommendationPreferences: readOperation('RECOMMENDATION_PREFERENCES') ? () => client.read<RecommendationPreferences>('recommendation-preferences') : undefined,
        saveRecommendationPreferences: writeOperation('RECOMMENDATION_PREFERENCES_SAVE') ? async changes => {
            const result = await client.write<{ confirmed: boolean }>('recommendation-preferences', changes);
            if (typeof result?.confirmed !== 'boolean') throw invalidHaloResponse(providerId, 'recommendation preference save');
            return result;
        } : undefined,
    };

    const addTracks = writeOperation('PLAYLIST_ADD_TRACKS');
    const removeTracks = writeOperation('PLAYLIST_REMOVE_TRACKS');
    const playlistSubscribe = writeOperation('PLAYLIST_SUBSCRIBE');
    const albumSubscribe = writeOperation('ALBUM_SUBSCRIBE');
    const mayEdit = (playlist: ProviderCollection) => {
        if (playlist.type !== 'playlist' || playlist.isOwned !== true || playlist.isLiked || !matchesBinding(playlist)) return false;
        const kind = haloPlaylistKind(playlist);
        return policy?.canEditPlaylistKind?.(kind, playlist.id) ?? (kind === undefined || kind === 'OWNED_ORDINARY');
    };
    const maySubscribePlaylist = (playlist: ProviderCollection) => {
        if (playlist.type !== 'playlist' || playlist.isOwned || playlist.isLiked || !matchesBinding(playlist)) return false;
        const kind = haloPlaylistKind(playlist);
        return (kind === undefined || kind === 'ALGORITHMIC')
            && (policy?.canSubscribeToPlaylistId?.(playlist.id) ?? true);
    };
    const playlistRefOf = (playlist: MediaId | ProviderCollection) => {
        if (typeof playlist === 'object') assertPersonalResource(playlist);
        const ref = haloResourceRef(providerId, 'PLAYLIST', playlist, serverId);
        if (ref.serverId !== serverId) throw bindingMismatch();
        return ref;
    };
    const trackIdOf = (song: MediaId | SongResult) => {
        if (typeof song === 'object') assertPersonalResource(song);
        const ref = haloTrackRef(providerId, song, serverId);
        if (ref.serverId !== serverId) throw bindingMismatch();
        if (ref.kind === 'CLOUD_TRACK') throw unsupported('private cloud track mutation');
        return ref.itemId;
    };
    const writesInProgress = new Map<string, Promise<void>>();
    const serialPlaylistWrite = (id: string, send: () => Promise<void>): Promise<void> => {
        const previous = writesInProgress.get(id) ?? Promise.resolve();
        const pending = previous.catch(() => undefined).then(send).finally(() => {
            if (writesInProgress.get(id) === pending) writesInProgress.delete(id);
        });
        writesInProgress.set(id, pending);
        return pending;
    };
    const playlistChanged = () => new OnlineProviderError('unavailable', '歌单已变化，请刷新后重新选择歌曲', providerId, undefined, 409);
    const createPlaylist = writeOperation('PLAYLIST_CREATE') ? async (name: string) => personalPlaylist(
        await client.write<BackendPlaylistSummaryDto>('playlist', { title: name, isPrivate: false }),
    ) : undefined;
    const readNasPlaylist = client.getPlaylistTracks;
    const createPlaylistWithSongs = providerId === 'subsonic' && serverId && readOperation('BOUND_SERVER_PROFILE')
        && createPlaylist && addTracks && readNasPlaylist ? createResumableNasPlaylistWriter({
            trackId: song => {
                if (resourceData(song)?.serverId !== serverId) throw bindingMismatch();
                return trackIdOf(song);
            },
            create: createPlaylist,
            read: (playlist, limit, offset) => readNasPlaylist(playlist.id, limit, offset, playlist),
            append: (playlist, songs) => mutations.updatePlaylistTracks!('add', playlist, songs),
        }) : undefined;
    const mutations: OnlineMutationProvider = {
        canAddSongToPlaylist: song => addTracks && matchesBinding(song)
            && !(song.sourceRef?.kind === 'online' && song.sourceRef.variant === 'cloud'),
        canAddToPlaylist: playlist => addTracks && mayEdit(playlist),
        canEditPlaylistTracks: playlist => removeTracks && mayEdit(playlist),
        canSubscribe: collection => collection.type === 'album' ? albumSubscribe && matchesBinding(collection)
            : playlistSubscribe && maySubscribePlaylist(collection),
        likeSong: writeOperation('TRACK_LIKE') ? (song, liked) => (
            write('like', { trackId: trackIdOf(song) }, liked ? 'POST' : 'DELETE')
        ) : undefined,
        createPlaylist,
        createPlaylistWithSongs,
        updatePlaylistTracks: addTracks || removeTracks ? async (operation, playlist, tracks) => {
            if (operation === 'add' ? !addTracks : !removeTracks) throw unsupported(`${operation} playlist tracks`);
            const ref = playlistRefOf(playlist);
            if (typeof playlist === 'object' && !mayEdit(playlist)) throw unsupported('edit playlist tracks');
            const body = { playlistId: ref.itemId, trackIds: tracks.map(trackIdOf) };
            if (operation === 'del' && policy?.playlistRows && tracks.some(track => typeof track === 'object')) {
                const rows = tracks.map(track => {
                    const row = typeof track === 'object' && haloPlaylistRow(track, ref);
                    if (!row || !row.id) throw playlistChanged();
                    return { index: row.index, revision: row.revision, id: row.id };
                });
                const indices = rows.map(row => row.index);
                const ids = rows.map(row => row.id);
                if (new Set(indices).size !== rows.length || new Set(ids).size !== rows.length
                    || new Set(rows.map(row => row.revision)).size > 1) throw playlistChanged();
                return serialPlaylistWrite(ref.itemId, () => write('playlist-tracks', {
                    ...body, indices, expectedPlaylistRowIds: ids, expectedPlaylistRevision: rows[0]?.revision ?? undefined,
                }, 'DELETE'));
            }
            if (operation === 'add' || !serverId || client.legacy) {
                const send = () => write('playlist-tracks', body, operation === 'add' ? 'POST' : 'DELETE');
                return serverId && !client.legacy ? serialPlaylistWrite(ref.itemId, send) : send();
            }
            const getTracks = client.getPlaylistTracks;
            if (!getTracks) throw unsupported('verify playlist rows');
            const rows = tracks.map(track => {
                const row = typeof track === 'object' && haloPlaylistRow(track, ref);
                if (!row || (providerId === 'subsonic' && row.revision === null)) throw playlistChanged();
                return row;
            });
            const indices = rows.map(row => row.index);
            if (new Set(indices).size !== rows.length || new Set(rows.map(row => row.revision)).size > 1) throw playlistChanged();
            return serialPlaylistWrite(ref.itemId, async () => {
                for (const row of rows) {
                    const page = await getTracks(ref.itemId, 1, row.index, typeof playlist === 'object' ? playlist : undefined);
                    const current = page.items[0] && haloPlaylistRow(page.items[0], ref);
                    if (!current || current.key !== row.key || current.trackId !== row.trackId) throw playlistChanged();
                }
                await write('playlist-tracks', {
                    ...body, indices, expectedPlaylistRevision: rows[0]?.revision ?? undefined,
                }, 'DELETE');
            });
        } : undefined,
        subscribePlaylist: playlistSubscribe ? async (playlist, subscribed) => {
            const ref = playlistRefOf(playlist);
            if (typeof playlist === 'object' && !maySubscribePlaylist(playlist)) throw unsupported('subscribe to playlist');
            await write('subscribe', { playlistId: ref.itemId }, subscribed ? 'POST' : 'DELETE');
        } : undefined,
        subscribeAlbum: albumSubscribe ? (id, subscribed) => {
            const ref = haloResourceRef(providerId, 'ALBUM', id, serverId);
            if (ref.serverId !== serverId) return Promise.reject(bindingMismatch());
            return write('subscribe-album', { albumId: ref.itemId }, subscribed ? 'POST' : 'DELETE');
        } : undefined,
    };
    return {
        library: playlistPage || playlistList || [library.getUserAlbums, library.getLikedSongIds, library.getLikedSongCount,
            library.areSongsLiked, library.getCloudCollection, library.getListeningRankCollections].some(Boolean) ? library : undefined,
        catalog,
        recommendations: Object.values(recommendations).some(value => typeof value === 'function') ? recommendations : undefined,
        mutations: [mutations.likeSong, mutations.createPlaylist, mutations.updatePlaylistTracks, mutations.subscribePlaylist, mutations.subscribeAlbum].some(Boolean)
            ? mutations : undefined,
    };
}

function personalPageQuery(limit: number, offset: number): Record<string, string> {
    return { offset: String(offset), limit: String(Math.max(1, Math.min(200, limit))) };
}
