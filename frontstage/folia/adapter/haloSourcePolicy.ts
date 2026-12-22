import type { FoliumSourceCovers } from '@folia/folium';
import type { SourceDeclaredAccess } from '../services/onlineMusic/sourceDeclarations';
import type { LyricData, SongResult } from '../types';
import type { JsonValue, MediaId, ProviderCollection } from '../types/onlineMusic';
import type { RawLyricSource } from '../utils/lyrics/types';
import type { HaloAuthFlowDto } from './haloAuthFlows';

// Each shipped Halo source declares its protocol rules and UI metadata in providers/<id>/source.ts.
export interface HaloCoverVariant {
    size?(requested: number): number;
    hasOriginal?(size: string | null, initial: number | null): boolean;
}

export interface BackendLyricTrackDto {
    language: string;
    role: string;
    format: string;
    content: string;
    fallbackText?: string;
    appliesTo?: 'wordByWord';
}

export interface HaloPreparedLyrics {
    raw(): RawLyricSource;
    translationText: string | null;
    romanizationText: string | null;
    parsedTranslationText?: string;
    parsedRomanizationText?: string;
}

export interface HaloLyricPolicy {
    normalizeId(id: MediaId): string | null;
    invalidIdMessage: string;
    prepare(
        tracks: BackendLyricTrackDto[], mainText: string | null, wordByWordText: string | null, wordByWordFormat: string,
    ): HaloPreparedLyrics;
    parseWithoutWorker(source: RawLyricSource): LyricData | null;
    chorusWithoutLines: boolean;
}

export interface HaloQrLoginPolicy {
    readFlows(apiBase: string, ownerKey: string, signal: AbortSignal): Promise<HaloAuthFlowDto[]>;
    describeReadError(error: unknown): string;
    readFailedMessage: string;
    methodUnavailableMessage: string;
    diagnostics: {
        discoveryLabel: string;
        channelSummary(flows: readonly HaloAuthFlowDto[], current: string): readonly string[] | undefined;
        upstreamCodes: ReadonlySet<string>;
        upstreamErrorKeys: ReadonlySet<string>;
    };
}

export interface HaloSourcePolicy {
    id: string;
    about: {
        order: number;
        name: string;
        credit?: { name: string; usage: string; license: string; href: string };
    };
    badgeColor?: string;
    covers?: { source: FoliumSourceCovers; variants: ReadonlyMap<string, HaloCoverVariant> };
    explore?: { seedId: RegExp; personalSeedsOnly?: boolean };
    federatedSearchAccess?: SourceDeclaredAccess;
    loginSelfCheck?: boolean;
    cookieLogin?: {
        requiredField: string;
        normalize(raw: string): string | undefined;
    };
    qrLogin?: HaloQrLoginPolicy;
    feeFromTrack?(opaqueIds: Record<string, string> | undefined): number | undefined;
    needsAlbumCatalogLookup?(data: Record<string, JsonValue>): boolean;
    songPage?: {
        origin: string;
        fallback(itemId: string, song: SongResult): string | null;
    };
    unavailableIsRestricted?: boolean;
    playlistKind?(playlist: ProviderCollection): string | undefined;
    preferPublicPlaylistById?(id: string): boolean;
    canEditPlaylistKind?(kind: string | undefined, id: MediaId): boolean;
    canSubscribeToPlaylistId?(id: MediaId): boolean;
    playlistRows?: {
        unscopedId(data: Record<string, JsonValue>): string | null;
        omitLiked: boolean;
    };
    lyrics?: HaloLyricPolicy;
}

const sourceModules = import.meta.glob<HaloSourcePolicy>('./providers/*/source.ts', { eager: true, import: 'default' });
export const HALO_SOURCE_POLICIES: readonly HaloSourcePolicy[] =
    Object.values(sourceModules).sort((a, b) => a.about.order - b.about.order);
const policiesById = new Map(HALO_SOURCE_POLICIES.map(policy => [policy.id, policy]));

export const getHaloSourcePolicy = (id: string): HaloSourcePolicy | undefined => policiesById.get(id);
