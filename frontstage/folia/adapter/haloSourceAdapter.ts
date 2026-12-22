// AGPL-3.0 · Dynamic capability-driven OnlineMusicProvider factory backed by Halo /music/v1 & uc.api

import type { LyricData, SongResult, UnifiedSong } from '../types';
import {
    OnlineProviderError,
    type AudioQualityPreference,
    type ChorusRange,
    type LoginMethod,
    type LoginState,
    type MediaId,
    type OnlineAuthProvider,
    type OnlineMusicProvider,
    type ProviderAudioSource,
    type ProviderCollection,
    type ProviderLyricsResult,
    type ProviderUser,
} from '../types/onlineMusic';
import {
    fetchHaloProviders,
    getHaloRuntimeConfig,
    HaloApiError,
    haloFetchJson,
    type HaloProviderDescriptorDto,
} from './haloApi';
import {
    cancelHaloBinding,
    confirmHaloBinding,
    haloQrDeadline,
    issueHaloRiskAck,
    pollHaloBinding,
    renderHaloQrDataUrl,
    startHaloBinding,
    type HaloAuthFlowDto,
    type HaloBindingPollDto,
} from './haloAuthFlows';
import {
    beginHaloSourceLoginAttempt,
    createHaloWebLoginSelfCheck,
    haloSourceLoginObservations,
    safeHaloQrLoginError,
    supportsHaloWebLoginSelfCheck,
    takeHaloLoginProfile,
    trackHaloLoginProfile,
    type HaloWebLoginAttempt,
} from './haloWebLoginSelfCheck';
import { registerHaloProviderBadgeColor } from './haloHomeTabs';
import { registerHaloProviderCovers } from './haloProviderCovers';
import { canHaloReadPublicCatalog } from './haloFeaturedStore';
import {
    getOnlineMusicProvider,
    registerOnlineMusicProvider,
    unregisterOnlineMusicProvider,
} from '../services/onlineMusic/providerRegistry';
import { declareSource } from '../services/onlineMusic/sourceDeclarations';
import { encodeResourceRef, type HaloResourceRef } from './resourceRef';
import { absentHaloResource, createHaloCatalog, type HaloQuery } from './haloProviderCatalog';
import { createHaloPersonalLibrary } from './haloProviderLibrary';
import { describeHaloFailure, haloPlaybackError, haloSongAvailability, type HaloPlaybackOutcome } from './haloPlaybackFailure';
import {
    getHaloSourcePolicy, type BackendLyricTrackDto, type HaloLyricPolicy, type HaloPreparedLyrics, type HaloQrLoginPolicy,
} from './haloSourcePolicy';
import {
    haloSongPageUrl, haloTrackRef, invalidHaloResponse, mapAlbum, mapArtist, mapPlaylist, mapTrack, requiredItems,
    resourceData, toOnlineProviderError, type BackendAlbumSummaryDto, type BackendArtistSummaryDto,
    type BackendPlaylistSummaryDto, type BackendTrackDto,
} from './haloProviderResources';
import { LyricParserFactory } from '../utils/lyrics/LyricParserFactory';
import { applyLineTextChorus } from '../utils/lyrics/chorusResolver';
import { detectTimedLyricFormat } from '../utils/lyrics/formatDetection';
import { parseLyricsByFormat } from '../utils/lyrics/parserCore';
import { ensureLyricDataRenderHints } from '../utils/lyrics/renderHints';
import { registerLyricSource, registerLyricSourceAccess, unregisterLyricSourceAccess } from '../utils/lyrics/lyricSources';
import type { RawLyricSource } from '../utils/lyrics/types';

interface BackendPlayDto extends HaloPlaybackOutcome {
    url?: string;
    actualQuality?: string;
    replayGainDb?: number | null;
    expiresAt?: string | null;
    trial?: {
        originStartMs: number | null;
        originEndMs: number | null;
        durationMs: number | null;
    } | null;
}

interface BackendLyricDocDto {
    pureMusic?: boolean;
    instrumental?: boolean;
    tracks?: BackendLyricTrackDto[];
}

// The Halo track enrichment API returns milliseconds. Folia consumes seconds on the lyric clock.
interface BackendChorusRangeDto {
    startTime: number;
    endTime: number;
}

function mapQualityToBackend(quality: AudioQualityPreference): string {
    switch (quality) {
        case 'hires':
            return 'hires';
        case 'lossless':
            return 'lossless';
        case 'ultra':
        case 'high':
            return 'exhigh';
        default:
            return 'standard';
    }
}

function mapQualityFromBackend(raw?: string): AudioQualityPreference {
    switch ((raw ?? '').toLowerCase()) {
        case 'hires':
            return 'hires';
        case 'lossless':
        case 'flac':
            return 'lossless';
        case 'exhigh':
        case 'higher':
        case 'high':
        case '320':
            return 'high';
        default:
            return 'standard';
    }
}

type HaloQrRound = { deadline: number; scanned: boolean; attempt?: HaloWebLoginAttempt };

export interface HaloOnlineProviderOptions {
    authenticated?: boolean;
    isCurrentScope?: () => boolean;
    onBindingChanged?: (action?: 'bound' | 'unbound', providerId?: string) => Promise<void> | void;
    renderQrDataUrl?: (text: string) => Promise<string>;
}

function parseSyncFallback(
    source: RawLyricSource,
    romanizationOverride?: string,
): LyricData | null {
    if (source.type === 'qrc') {
        if (!source.qrcContent?.trim()) return null;
        return ensureLyricDataRenderHints(
            parseLyricsByFormat('qrc', source.qrcContent, source.translationContent ?? '', {}, romanizationOverride ?? ''),
        );
    }
    if (source.type === 'local') {
        if (!source.lrcContent?.trim()) return null;
        const fmt = source.formatHint || detectTimedLyricFormat(source.lrcContent);
        return ensureLyricDataRenderHints(
            parseLyricsByFormat(fmt, source.lrcContent, source.tLrcContent ?? '', {}, source.rLrcContent ?? romanizationOverride ?? ''),
        );
    }
    return null;
}

async function parseRawLyricSource(
    source: RawLyricSource,
    romanizationOverride?: string,
    parseWithoutWorker?: HaloLyricPolicy['parseWithoutWorker'],
): Promise<LyricData | null> {
    if (typeof Worker !== 'undefined') {
        const parsed = await LyricParserFactory.parse(source);
        return parsed ?? null;
    }
    return parseWithoutWorker?.(source) ?? parseSyncFallback(source, romanizationOverride);
}

function prepareLyrics(
    tracks: BackendLyricTrackDto[], mainText: string | null, wordByWordText: string | null, wordByWordFormat: string,
): HaloPreparedLyrics {
    const translationText = tracks.find(track => track.role === 'translation')?.content ?? null;
    const romanizationText = tracks.find(track => track.role === 'romanization')?.content ?? null;
    const raw = (): RawLyricSource => wordByWordFormat === 'qrc' && wordByWordText ? {
        type: 'qrc',
        qrcContent: wordByWordText,
        ...(translationText ? { translationContent: translationText } : {}),
    } : {
        type: 'local',
        lrcContent: (wordByWordFormat === 'krc' ? wordByWordText : mainText) ?? mainText ?? wordByWordText ?? '',
        ...(translationText ? { tLrcContent: translationText } : {}),
        ...(romanizationText ? { rLrcContent: romanizationText } : {}),
        ...(wordByWordFormat === 'krc' ? { formatHint: 'krc' } : {}),
    };
    return { raw, translationText, romanizationText };
}

/** Empty or whitespace-only content is a missing track, so the backend's fallback text may supply it. */
function lyricTextWithFallback(content: string | null | undefined, fallback: string | null | undefined): string | null {
    if (typeof content === 'string' && content.trim()) return content;
    if (typeof fallback === 'string' && fallback.trim()) return fallback;
    return content ?? fallback ?? null;
}

/** Parses backend `LyricDocument` tracks via Folia's `LyricParserFactory` (falling back safely in non-Worker runtimes). */
export async function parseHaloBackendLyrics(
    providerId: string,
    doc: BackendLyricDocDto,
): Promise<ProviderLyricsResult> {
    const tracks = doc.tracks ?? [];
    const wbw = tracks.find(t => t.role === 'main' && ['yrc', 'qrc', 'krc'].includes((t.format ?? '').toLowerCase()));
    const main = tracks.find(t => t.role === 'main' && !['yrc', 'qrc', 'krc'].includes((t.format ?? '').toLowerCase()))
        ?? tracks.find(t => t.role === 'main');
    const policy = getHaloSourcePolicy(providerId)?.lyrics;
    const mainText = lyricTextWithFallback(main?.content, main?.fallbackText);
    const wordByWordText = lyricTextWithFallback(wbw?.content, wbw?.fallbackText);
    const wordByWordFormat = (wbw?.format ?? '').toLowerCase();
    const prepared = (policy?.prepare ?? prepareLyrics)(tracks, mainText, wordByWordText, wordByWordFormat);
    const { translationText, romanizationText } = prepared;
    const isPureMusic = Boolean(doc.pureMusic ?? doc.instrumental);

    let parsedLyrics: LyricData | null = null;
    let parsedPrimary = false;
    if (!isPureMusic && (mainText?.trim() || wordByWordText?.trim())) {
        const raw = prepared.raw();
        try {
            const primary = await parseRawLyricSource(raw, romanizationText ?? undefined, policy?.parseWithoutWorker);
            if (primary && primary.lines.length > 0) {
                parsedLyrics = primary;
                parsedPrimary = true;
            }
        } catch {
            // Fall through to plain LRC fallback if available
        }

        if (!parsedLyrics && mainText?.trim() && raw.type !== 'local') {
            try {
                const fallback = await parseRawLyricSource({
                    type: 'local',
                    lrcContent: mainText,
                    ...(translationText ? { tLrcContent: translationText } : {}),
                    ...(romanizationText ? { rLrcContent: romanizationText } : {}),
                }, romanizationText ?? undefined);
                if (fallback && fallback.lines.length > 0) {
                    parsedLyrics = fallback;
                }
            } catch {
                // Keep raw text fields even when parser rejects malformed lines
            }
        }
    }

    return {
        lyrics: parsedLyrics,
        mainText,
        wordByWordText,
        translationText: parsedPrimary ? prepared.parsedTranslationText ?? translationText : translationText,
        romanizationText: parsedPrimary ? prepared.parsedRomanizationText ?? romanizationText : romanizationText,
        isPureMusic,
    };
}

/** Registers the Halo source and its search access in Folia's provider and search registries. */
export function registerHaloOnlineProvider(
    desc: HaloProviderDescriptorDto,
    options?: HaloOnlineProviderOptions,
): () => void {
    const provider = createHaloOnlineProvider(desc, options);
    const policy = getHaloSourcePolicy(desc.id);
    const publicCatalog = canHaloReadPublicCatalog(desc);
    const access = publicCatalog ? 'anonymous' : 'account';
    const federatedSearchAccess = policy?.federatedSearchAccess ?? access;
    const lyricMatch = Boolean(provider.lyrics && provider.search && desc.accessModel === 'PUBLIC_GUEST_AND_ACCOUNT');
    const undeclare = declareSource(desc.id, {
        checksAvailability: true,
        search: provider.search ? { access: federatedSearchAccess, directAccess: access } : undefined,
        songs: provider.capabilities.songDetail ? { access, metadataMatch: publicCatalog } : undefined,
        lyrics: provider.lyrics ? { access, crossSource: lyricMatch ? { linesOnly: false } : null } : undefined,
    });
    const removeLyricSource = lyricMatch ? registerLyricSource({
        id: desc.id,
        labelKey: desc.displayName,
        platform: true,
        needsAccount: !publicCatalog,
        needsConfiguredProvider: true,
        localMetadataIdentity: provider.capabilities.songDetail,
    }) : undefined;
    const lyricAccess = lyricMatch ? {
        sharesChorusRanges: Boolean(provider.lyrics?.getChorusRanges),
        ...(policy?.lyrics ? { knownById: policy.lyrics.normalizeId } : {}),
    } : undefined;
    if (lyricAccess) registerLyricSourceAccess(desc.id, lyricAccess);
    const removeCoverRules = registerHaloProviderCovers(desc.id);
    registerOnlineMusicProvider(provider);
    return () => {
        removeCoverRules?.();
        undeclare();
        removeLyricSource?.();
        if (lyricAccess) unregisterLyricSourceAccess(desc.id, lyricAccess);
        if (getOnlineMusicProvider(desc.id) === provider) unregisterOnlineMusicProvider(desc.id);
    };
}

export function createHaloOnlineProvider(
    desc: HaloProviderDescriptorDto,
    options: HaloOnlineProviderOptions = {},
): OnlineMusicProvider {
    const providerId = desc.id;
    const policy = getHaloSourcePolicy(providerId);
    registerHaloProviderBadgeColor(providerId, desc.badge?.color || '#2563EB');
    const caps = new Set(desc.capabilities ?? []);
    const operations = desc.operations ? new Set(desc.operations) : null;
    const defaultServerId = desc.effective?.serverId ?? null;
    const cfg = getHaloRuntimeConfig();
    const ownerKey = desc.effective?.ownerKey ?? cfg.ownerKey;
    const authenticated = options.authenticated ?? (ownerKey ? ownerKey !== 'guest' : cfg.authenticated);
    const canReadPublicCatalog = canHaloReadPublicCatalog(desc);
    const canReadPersonalCatalog = Boolean(desc.enabled && authenticated && desc.effective?.bound
        && (desc.effective.canReadLibrary ?? desc.effective.canBind)
        && (desc.serverModel !== 'ADMIN_MANAGED_SERVER' || defaultServerId));
    const canReadPublishedShowcase = desc.enabled && desc.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE'
        && desc.effective?.canPublicRead === true;
    const canReadCatalog = canReadPublicCatalog || canReadPersonalCatalog || canReadPublishedShowcase;
    const searchAllowedBySite = authenticated || cfg.publicSearchAudience.toUpperCase() !== 'AUTHENTICATED';
    const providerPath = encodeURIComponent(providerId);
    const ucProviderBase = `${cfg.ucBase}/providers/${providerPath}`;
    const qrRenderer = options.renderQrDataUrl ?? renderHaloQrDataUrl;

    // Only the explicit site denial updates this provider instance. Visibility refresh replaces it.
    let cloudPlaybackEnabled = desc.cloudPlaybackEnabled;
    let latestBound = Boolean(desc.effective?.bound);
    let latestBindingId: string | null = desc.effective?.bindingId ?? null;
    let latestAccountId: string | null = null;
    let latestQrRound: HaloQrRound | null = null;
    const activeQrSessions = new Map<string, {
        round: HaloQrRound; qrUrl: string; qrImageDataUrl: string; controller: AbortController;
    }>();

    // Older plugin servers do not publish operations. Keep their established entry points and response shapes.
    const legacyFamilies: Record<string, string> = {
        AUTH: 'AUTH', PLAYBACK: 'PLAYBACK', LYRICS: 'LYRICS',
        TRACK_DETAIL: 'CATALOG', PLAYLIST_DETAIL: 'CATALOG', PLAYLIST_TRACKS: 'CATALOG',
        ALBUM_DETAIL: 'CATALOG', ALBUM_TRACKS: 'CATALOG', ARTIST_DETAIL: 'CATALOG',
        SEARCH_TRACKS: 'SEARCH', SEARCH_ALBUMS: 'SEARCH', SEARCH_PLAYLISTS: 'SEARCH', EXPLORE_HOME: 'EXPLORE',
        PROFILE: 'LIBRARY_READ', USER_PLAYLISTS: 'LIBRARY_READ', SAVED_ALBUMS: 'LIBRARY_READ', LIKED_TRACK_IDS: 'LIBRARY_READ',
        TRACK_LIKE: 'LIBRARY_WRITE', PLAYLIST_CREATE: 'LIBRARY_WRITE', PLAYLIST_ADD_TRACKS: 'LIBRARY_WRITE',
        PLAYLIST_REMOVE_TRACKS: 'LIBRARY_WRITE', PLAYLIST_SUBSCRIBE: 'LIBRARY_WRITE',
    };
    const supports = (operation: string) => desc.enabled && (operations?.has(operation) ?? caps.has(legacyFamilies[operation] ?? ''));
    const readOperation = (operation: string) => canReadPersonalCatalog && supports(operation);
    const writeOperation = (operation: string) => readOperation(operation) && desc.effective.canWrite;
    const unsupported = (operation: string) => new OnlineProviderError('unsupported', `${providerId}: ${operation}`, providerId);
    const rebinding = () => new OnlineProviderError('auth-required', 'Music account binding changed', providerId);
    const ownerHeaders = (): HeadersInit | undefined => ownerKey && ownerKey !== 'guest' ? { 'X-Music-Expected-Owner': ownerKey } : undefined;
    const assertCurrentScope = () => {
        if (options.isCurrentScope?.() === false) throw new DOMException('Halo music account scope changed', 'AbortError');
    };

    const request = async <T>(base: string, path: string, query?: HaloQuery, init?: RequestInit): Promise<T> => {
        assertCurrentScope();
        const search = query && new URLSearchParams(query).toString();
        let result: T;
        try {
            result = await haloFetchJson<T>(`${base}${path}${search ? `?${search}` : ''}`, init);
        } catch (error) {
            assertCurrentScope();
            if (error instanceof HaloApiError && error.status === 403 && error.code === 'cloud_playback_disabled') {
                cloudPlaybackEnabled = false;
            }
            throw toOnlineProviderError(providerId, error);
        }
        assertCurrentScope();
        if (!result || typeof result !== 'object') throw invalidHaloResponse(providerId, path);
        return result;
    };
    const personalRequest = async <T>(view: string, query?: HaloQuery, init?: RequestInit): Promise<T> => {
        if (!latestBound) throw rebinding();
        const bindingId = latestBindingId;
        const params = new URLSearchParams(query);
        if (defaultServerId && operations) params.set('serverId', defaultServerId);
        if (bindingId && operations) params.set('expectedBindingId', bindingId);
        const result = await request<T>(ucProviderBase, `/me/${view}`, params, { ...init, headers: ownerHeaders(), cache: 'no-store', redirect: 'manual' });
        if (!latestBound || bindingId !== latestBindingId) throw rebinding();
        return result;
    };
    const read = <T>(path: string, query?: HaloQuery, extraHeaders?: Record<string, string>) => {
        const alreadyBound = operations && canReadPersonalCatalog && latestBound && path !== `/explore/${providerPath}`;
        const params = new URLSearchParams(query);
        if (alreadyBound && latestBindingId) params.set('expectedBindingId', latestBindingId);
        let init: RequestInit | undefined;
        if (alreadyBound || extraHeaders) {
            const headers = new Headers(ownerHeaders());
            for (const [name, value] of Object.entries(extraHeaders ?? {})) headers.set(name, value);
            init = { headers, cache: 'no-store', redirect: 'manual' };
        }
        return request<T>(cfg.apiBase, path, params, init);
    };
    const readRef = async <T>(
        view: string, ref: HaloResourceRef, suffix = '', query?: HaloQuery, input?: MediaId | SongResult | ProviderCollection,
    ): Promise<T> => {
        const data = resourceData(input);
        const storedBinding = data?.haloBindingId;
        const prefersPublicPlaylist = view === 'catalog' && ref.kind === 'PLAYLIST' && policy?.preferPublicPlaylistById?.(ref.itemId);
        const personalPlaylist = prefersPublicPlaylist && (data?.isPrivate === true
            || (typeof input === 'object' && input !== null && 'isOwned' in input && input.isOwned === true));
        const preferBinding = !prefersPublicPlaylist || !canReadPublicCatalog;
        const useBinding = Boolean(preferBinding && operations && canReadPersonalCatalog && latestBound && latestBindingId
            && ref.serverId === defaultServerId);
        const isPrivate = useBinding || ref.kind === 'CLOUD_TRACK' || typeof storedBinding === 'string' || personalPlaylist;
        const bindingId = latestBindingId;
        const params = new URLSearchParams(query);
        if (isPrivate) {
            if (!latestBound || (storedBinding && storedBinding !== bindingId)) throw rebinding();
            if (personalPlaylist && !bindingId) throw rebinding();
            if (ref.serverId !== defaultServerId) throw rebinding();
            if (bindingId) params.set('expectedBindingId', bindingId);
        }
        const result = await request<T>(cfg.apiBase, `/${view}/${encodeResourceRef(ref)}${suffix}`, params,
            isPrivate ? { headers: ownerHeaders(), cache: 'no-store', redirect: 'manual' } : undefined);
        if (isPrivate && (!latestBound || bindingId !== latestBindingId)) throw rebinding();
        return result;
    };

    const buildAuthProvider = (): OnlineAuthProvider => {
        const qrFlows = (desc.authFlows ?? []).filter(f => f.kind === 'QR' && !f.requiresUpstreamServer);
        const qrLogin = policy?.qrLogin;
        const canBindQr = Boolean(desc.effective?.canBind) && (qrLogin !== undefined || qrFlows.length > 0);
        const loginMethods = (flows: readonly HaloAuthFlowDto[]): LoginMethod[] => flows.length > 1
            ? flows.map((f, idx) => ({
                id: f.id,
                labelKey: f.label,
                iconKey: '',
                preferred: idx === 0,
            }))
            : [];

        const supportsSelfCheck = supportsHaloWebLoginSelfCheck(providerId);
        const qrError = (err: unknown, message: string) => toOnlineProviderError(
            providerId, supportsSelfCheck ? safeHaloQrLoginError(err, message) : err,
        );
        const { reset: resetSelfCheck, ...selfCheck } = supportsSelfCheck
            ? createHaloWebLoginSelfCheck(providerId, cfg.apiBase, ownerKey, options.isCurrentScope,
                () => haloSourceLoginObservations(providerId, ownerKey))
            : {};
        let stopProfileTracking: (() => void) | undefined;
        const baseAuth: OnlineAuthProvider = {
            ...selfCheck,
            getLoginStatus: async () => {
                if (!latestBound || (desc.effective?.canReadLibrary === false
                    && latestBindingId === (desc.effective.bindingId ?? null))) return null;
                const attempt = takeHaloLoginProfile(providerId, ownerKey, latestBindingId);
                const startedAt = Date.now();
                try {
                    if (!supports('PROFILE')) throw unsupported('profile');
                    const profile = await personalRequest<{ accountId: string; nickname: string; avatarUrl?: string; vip?: boolean }>('profile');
                    if (typeof profile?.accountId !== 'string' || !profile.accountId) throw invalidHaloResponse(providerId, 'profile account id');
                    latestAccountId = profile.accountId;
                    attempt?.record('profile', 'ok', startedAt);
                    return { id: profile.accountId, nickname: profile.nickname, avatarUrl: profile.avatarUrl, vipType: profile.vip ? 1 : 0 };
                } catch (error) {
                    attempt?.recordError('profile', error, startedAt);
                    throw attempt ? qrError(error, '读取账号资料失败') : error;
                }
            },
            signInRanOut: () => {
                latestBound = false;
                latestAccountId = null;
            },
            logout: async () => {
                const bindingId = latestBindingId;
                if (!bindingId) return;
                await haloFetchJson(`${ucProviderBase}/binding/unbind`, {
                    method: 'POST',
                    body: JSON.stringify({ expectedBindingId: bindingId }),
                });
                latestBound = false;
                latestBindingId = null;
                latestAccountId = null;
                await options.onBindingChanged?.('unbound', providerId);
            },
            submitLoginForm: async (values: Record<string, string>) => {
                // Fast-path handoff when HaloProviderLogin has already executed /binding/confirm
                if (Object.prototype.hasOwnProperty.call(values, '__haloConfirmedBindingId')) {
                    latestBound = true;
                    const bid = values.__haloConfirmedBindingId;
                    if (bid) latestBindingId = bid;
                    await options.onBindingChanged?.('bound', providerId);
                    return { bindingId: latestBindingId };
                }
                const flowId = (values.flowId ?? '').trim()
                    || (desc.authFlows ?? []).find(f => f.kind !== 'QR')?.id
                    || '';
                const flow = (desc.authFlows ?? []).find(f => f.id === flowId);
                if (!flow || !desc.effective?.canBind) {
                    throw new OnlineProviderError('unsupported', 'No bindable form flow available', providerId);
                }
                const serverId = (values.serverId ?? '').trim() || undefined;
                const input: Record<string, string> = {};
                let riskToken = (values.riskToken ?? '').trim() || undefined;
                if (flow.kind === 'COOKIE') {
                    // A non-interactive caller must bring its own explicit acknowledgement.
                    if (!riskToken) throw new OnlineProviderError('unsupported', 'Cookie consent required', providerId);
                    const cookie = policy?.cookieLogin?.normalize(values.cookie ?? '');
                    if (!cookie) throw new OnlineProviderError('unavailable', 'Invalid Cookie format', providerId);
                    input.cookie = cookie;
                } else {
                    for (const key of flow.fields ?? []) {
                        const val = (values[key] ?? '').trim();
                        if (val) input[key] = val;
                    }
                }
                let createdOpId: string | null = (values.opId ?? '').trim() || null;
                try {
                    if (flow.requiresUpstreamServer && !riskToken) {
                        riskToken = await issueHaloRiskAck(providerId);
                    }
                    if (!createdOpId) {
                        const started = await startHaloBinding(providerId, {
                            flowId: flow.id,
                            serverId,
                            input,
                        }, ownerKey);
                        if (!started.opId) {
                            throw new OnlineProviderError('invalid-response', 'Missing binding opId', providerId);
                        }
                        createdOpId = started.opId;
                        if (flow.kind === 'COOKIE' && (started.flowId !== flow.id || !started.immediateConfirmReady)) {
                            throw new OnlineProviderError('invalid-response', 'Unexpected Cookie login session', providerId);
                        }
                    }
                    const confirmed = await confirmHaloBinding(providerId, {
                        opId: createdOpId,
                        riskToken,
                        input,
                        previousBindingId: latestBindingId,
                    }, ownerKey);
                    latestBound = true;
                    latestBindingId = confirmed.bindingId ?? latestBindingId;
                    await options.onBindingChanged?.('bound', providerId);
                    return confirmed;
                } catch (err) {
                    if (createdOpId) {
                        void cancelHaloBinding(providerId, createdOpId, ownerKey);
                    }
                    throw toOnlineProviderError(providerId, flow.kind === 'COOKIE'
                        ? safeHaloQrLoginError(err, 'Cookie verification failed') : err);
                }
            },
        };

        if (canBindQr) {
            let resolvedMethods: LoginMethod[] = qrLogin ? [] : loginMethods(qrFlows);
            let pendingQrWrite: Promise<void> | null = null;
            let pendingQrCancel: Promise<void> | null = null;
            type Discovery = { controller: AbortController; startedAt: number; finishedAt: number; result: Promise<HaloAuthFlowDto[]> };
            let currentDiscovery: Discovery | null = null;
            const discoverFlows = (login: HaloQrLoginPolicy, signal?: AbortSignal) => {
                currentDiscovery?.controller.abort();
                resolvedMethods = [];
                const controller = new AbortController();
                const startedAt = Date.now();
                const abort = () => controller.abort();
                if (signal?.aborted) abort();
                else signal?.addEventListener('abort', abort, { once: true });
                const result = login.readFlows(cfg.apiBase, ownerKey, controller.signal).then(flows => {
                    assertCurrentScope();
                    if (currentDiscovery?.controller === controller) resolvedMethods = loginMethods(flows);
                    return flows;
                }).finally(() => {
                    discovery.finishedAt = Date.now();
                    signal?.removeEventListener('abort', abort);
                });
                const discovery = { controller, startedAt, finishedAt: startedAt, result };
                currentDiscovery = discovery;
                return discovery;
            };
            const removeSession = (key: string) => {
                activeQrSessions.get(key)?.controller.abort();
                activeQrSessions.delete(key);
            };
            const cancelSession = (key: string) => {
                removeSession(key);
                const canceled = cancelHaloBinding(providerId, key, ownerKey);
                pendingQrCancel = canceled;
                void canceled.then(() => {
                    if (pendingQrCancel === canceled) pendingQrCancel = null;
                });
                return canceled;
            };

            return {
                ...baseAuth,
                getLoginMethods: () => resolvedMethods,
                ...(qrLogin ? { resolveLoginMethods: async (signal?: AbortSignal) => {
                    const discovery = discoverFlows(qrLogin, signal);
                    // The native controller starts its single-step path when no picker is
                    // needed. Let that round report a failed read without issuing a POST.
                    const flows = await discovery.result.catch(() => []);
                    return currentDiscovery === discovery ? loginMethods(flows) : [];
                } } : {}),
                getLoginTtlMs: () => latestQrRound ? Math.max(1, latestQrRound.deadline - Date.now()) : 180_000,
                startLogin: async (methodId?: string, signal?: AbortSignal) => {
                    resetSelfCheck?.();
                    stopProfileTracking?.();
                    const round: HaloQrRound = {
                        deadline: Date.now() + 180_000, scanned: false,
                        attempt: supportsSelfCheck ? beginHaloSourceLoginAttempt(providerId, ownerKey) : undefined,
                    };
                    latestQrRound = round;
                    const assertCurrentRound = () => {
                        signal?.throwIfAborted();
                        assertCurrentScope();
                        if (latestQrRound !== round) throw new DOMException('Login round changed', 'AbortError');
                    };
                    let flows = qrFlows;
                    if (qrLogin) {
                        const discovery = currentDiscovery ?? discoverFlows(qrLogin, signal);
                        try {
                            flows = await discovery.result;
                            assertCurrentRound();
                            if (currentDiscovery !== discovery) throw new DOMException('Login methods changed', 'AbortError');
                            round.attempt?.record('channels', 'ok', discovery.startedAt, undefined, discovery.finishedAt);
                        } catch (error) {
                            round.attempt?.recordError('channels', error, discovery.startedAt, discovery.finishedAt);
                            throw qrError(error, qrLogin.readFailedMessage);
                        } finally {
                            if (latestQrRound === round && currentDiscovery === discovery) currentDiscovery = null;
                        }
                    }
                    const explicitFlow = methodId && flows.find(flow => flow.id === methodId);
                    if (qrLogin && methodId && !explicitFlow) {
                        const error = new HaloApiError(409, 'unsupported_operation', qrLogin.methodUnavailableMessage);
                        round.attempt?.recordError('channels', error, Date.now());
                        throw toOnlineProviderError(providerId, error);
                    }
                    const chosenFlow = explicitFlow || flows[0]!;
                    if (qrLogin) round.attempt?.recordChannels(flows, chosenFlow.id);
                    try {
                        assertCurrentRound();
                        await Promise.all([pendingQrWrite, pendingQrCancel, ...Array.from(activeQrSessions.keys(), cancelSession)]);
                        assertCurrentRound();
                    } catch (error) {
                        throw qrError(error, '扫码登录已结束');
                    }
                    const startedAt = Date.now();
                    try {
                        const request = startHaloBinding(providerId, { flowId: chosenFlow.id }, ownerKey).then(async started => {
                            if (signal?.aborted || latestQrRound !== round || options.isCurrentScope?.() === false) {
                                if (started?.opId) await cancelSession(started.opId);
                                assertCurrentRound();
                            }
                            if (!started?.opId) throw new HaloApiError(500, 'invalid_response', 'Missing binding opId');
                            round.deadline = haloQrDeadline(started.slotDeadline);
                            activeQrSessions.set(started.opId, {
                                round,
                                qrUrl: started.qrUrl ?? '',
                                qrImageDataUrl: started.qrImageDataUrl ?? '',
                                controller: new AbortController(),
                            });
                            round.attempt?.record('create', 'ok', startedAt);
                            return started.opId;
                        });
                        const settled = request.then(() => undefined, () => undefined);
                        pendingQrWrite = settled;
                        return await request.finally(() => {
                            if (pendingQrWrite === settled) pendingQrWrite = null;
                        });
                    } catch (err) {
                        round.attempt?.recordError('create', err, startedAt);
                        throw qrError(err, '获取二维码失败');
                    }
                },
                createQr: async (key: string) => {
                    const session = activeQrSessions.get(key);
                    const startedAt = Date.now();
                    try {
                        assertCurrentScope();
                        if (!session || session.round !== latestQrRound || Date.now() >= session.round.deadline) {
                            throw new HaloApiError(410, 'gone', '登录会话已过期');
                        }
                        const image = session.qrImageDataUrl.startsWith('data:image/') ? session.qrImageDataUrl
                            : session.qrUrl ? await qrRenderer(session.qrUrl) : '';
                        assertCurrentScope();
                        if (activeQrSessions.get(key) !== session || session.round !== latestQrRound
                            || Date.now() >= session.round.deadline) {
                            throw new HaloApiError(410, 'gone', '登录会话已过期');
                        }
                        if (!image) throw new HaloApiError(502, 'invalid_response', '未获取到二维码');
                        return image;
                    } catch (error) {
                        session?.round.attempt?.recordError('create', error, startedAt);
                        if (session && activeQrSessions.get(key) === session) await cancelSession(key);
                        throw qrError(error, '获取二维码失败');
                    }
                },
                checkLogin: async (key: string): Promise<LoginState> => {
                    const session = activeQrSessions.get(key);
                    const expired = (): LoginState => ({ state: 'expired' });
                    const expire = (): LoginState => {
                        if (session?.round.scanned) session.round.attempt?.expireAfterScan();
                        removeSession(key);
                        return session?.round.scanned && supportsSelfCheck
                            ? { state: 'expired', failure: { case: 'expired-after-scan' } } : expired();
                    };
                    if (!session || session.round !== latestQrRound) return expired();
                    if (Date.now() >= session.round.deadline) return expire();
                    const { round } = session;
                    const current = () => activeQrSessions.get(key) === session && latestQrRound === round
                        && options.isCurrentScope?.() !== false;
                    const startedAt = Date.now();
                    let res: HaloBindingPollDto;
                    try {
                        assertCurrentScope();
                        res = await pollHaloBinding(providerId, key, ownerKey, session.controller.signal);
                        assertCurrentScope();
                    } catch (err) {
                        if (!current()) return expired();
                        round.attempt?.recordError('poll', err, startedAt);
                        if (Date.now() >= round.deadline || err instanceof HaloApiError && err.status === 410) return expire();
                        if (err instanceof HaloApiError && err.status === 429 && policy?.cookieLogin
                            && desc.authFlows.some(flow => flow.kind === 'COOKIE')) {
                            await cancelSession(key);
                            throw qrError(err, '扫码请求过于频繁，请稍后重试或切换到 Cookie。');
                        }
                        if (err instanceof TypeError || err instanceof HaloApiError && (err.status >= 500 || err.status === 429)) {
                            return { state: 'error', transient: true };
                        }
                        throw qrError(err, '检查扫码状态失败');
                    }
                    if (!current()) return expired();
                    if (Date.now() >= round.deadline) return expire();
                    round.deadline = haloQrDeadline(res.slotDeadline, round.deadline);
                    round.attempt?.recordPoll(res, startedAt);
                    if (res.state === 'SCANNED' || res.state === 'CONFIRMED') round.scanned = true;
                    if (Date.now() >= round.deadline) return expire();
                    switch (res.state) {
                        case 'WAITING': return { state: 'waiting' };
                        case 'SCANNED': return { state: 'scanned' };
                        case 'CONFIRMED': {
                            const confirmStarted = Date.now();
                            try {
                                const confirmed = await confirmHaloBinding(providerId, { opId: key }, ownerKey);
                                if (!current()) return expired();
                                round.attempt?.record('confirm', 'ok', confirmStarted);
                                removeSession(key);
                                latestBound = true;
                                latestBindingId = confirmed.bindingId ?? latestBindingId;
                                if (round.attempt && confirmed.bindingId) {
                                    stopProfileTracking = trackHaloLoginProfile(providerId, ownerKey, confirmed.bindingId, round.attempt);
                                }
                                await options.onBindingChanged?.('bound', providerId);
                                return { state: 'confirmed' };
                            } catch (err) {
                                if (latestQrRound !== round || options.isCurrentScope?.() === false) return expired();
                                round.attempt?.recordError('confirm', err, confirmStarted);
                                if (err instanceof HaloApiError && err.status === 410) return expire();
                                throw qrError(err, '确认绑定失败');
                            }
                        }
                        case 'EXPIRED': return expire();
                        case 'TRANSIENT_ERROR':
                            return { state: 'error', transient: true, message: supportsSelfCheck
                                ? '检查扫码状态暂时失败' : res.message || res.failureHint || undefined };
                        default:
                            removeSession(key);
                            return { state: 'error', message: supportsSelfCheck
                                ? '扫码登录未完成' : res.failureHint || res.message || undefined };
                    }
                },
                cancelLogin: cancelSession,
            };
        }

        // Non-QR providers (e.g. NAS password / API key with explicit risk acknowledgement)
        // and unauthenticated guests complete sign-in/binding in Halo User Center (/uc/music).
        const ucTargetUrl = `/uc/music?provider=${encodeURIComponent(providerId)}`;
        return {
            ...baseAuth,
            startLogin: async () => `uc-${providerId}-${Date.now()}`,
            openLoginPage: async () => {
                if (typeof window === 'undefined') return;
                const popup = window.open(ucTargetUrl, '_blank', 'noopener,noreferrer');
                if (!popup) {
                    throw new OnlineProviderError('unavailable', `请在新标签页打开 ${ucTargetUrl} 完成绑定`, providerId);
                }
            },
            checkLogin: async (): Promise<LoginState> => {
                try {
                    const list = await fetchHaloProviders();
                    const matched = list.find(item => item.id === providerId);
                    if (matched?.effective?.bound) {
                        latestBound = true;
                        latestBindingId = matched.effective.bindingId ?? latestBindingId;
                        await options.onBindingChanged?.('bound', providerId);
                        return { state: 'confirmed' };
                    }
                    return { state: 'waiting' };
                } catch (err) {
                    return {
                        state: 'error',
                        transient: true,
                        message: err instanceof Error ? err.message : undefined,
                    };
                }
            },
            cancelLogin: async () => undefined,
        };
    };

    const parts = createHaloCatalog({
        providerId,
        serverId: defaultServerId,
        legacy: operations === null,
        canSearch: searchAllowedBySite && (canReadPublicCatalog || canReadPersonalCatalog),
        canReadCatalog,
        canExplore: canReadPublicCatalog || (canReadPersonalCatalog && supports('EXPLORE_FEED')),
        authenticated,
        canReadPersonalExplore: () => canReadPersonalCatalog && latestBound,
        bindingId: () => latestBindingId,
        supports,
        read,
        readRef,
    });
    const personal = createHaloPersonalLibrary({
        providerId,
        serverId: defaultServerId,
        legacy: operations === null,
        preferenceEntries: desc.recommendationPreferenceEntries,
        get cloudPlaybackEnabled() { return cloudPlaybackEnabled; },
        cloudTrackDelivery: desc.cloudTrackDelivery,
        readOperation,
        writeOperation,
        read: personalRequest,
        write: (action, body, method = 'POST') => personalRequest(action, undefined, { method, body: JSON.stringify(body) }),
        accountId: () => latestAccountId,
        bindingId: () => latestBindingId,
        getPlaylistTracks: parts.catalog.getPlaylistTracks,
    });
    const catalog = { ...parts.catalog, ...personal.catalog };
    const hasPlayback = canReadCatalog && supports('PLAYBACK');
    const hasLyrics = canReadCatalog && supports('LYRICS');
    const hasSongDetail = canReadCatalog && supports('TRACK_DETAIL');
    const wordByWord = hasLyrics && (desc.lyricFormats ?? []).some(f => ['yrc', 'qrc', 'krc'].includes(f));
    const trackOf = (raw: BackendTrackDto) => mapTrack(providerId, raw,
        raw.ref?.kind === 'CLOUD_TRACK' ? latestBindingId ?? undefined : undefined);
    const enrichment = <T>(song: SongResult | MediaId, view: string) => {
        const ref = haloTrackRef(providerId, song, defaultServerId);
        return readRef<T>('tracks', ref, `/${view}`, undefined, song);
    };
    const lyricRefOf = (input: SongResult | MediaId): HaloResourceRef | null => {
        const ref = haloTrackRef(providerId, input, defaultServerId);
        if (!policy?.lyrics || ref.kind === 'CLOUD_TRACK') return ref;
        const itemId = policy.lyrics.normalizeId(ref.itemId);
        return itemId ? { ...ref, itemId } : null;
    };
    const getChorusRanges = supports('LYRIC_CHORUS') ? async (input: SongResult | MediaId): Promise<ChorusRange[]> => {
        const ref = lyricRefOf(input);
        if (!ref || ref.kind === 'CLOUD_TRACK') return [];
        const wasBound = latestBound;
        const bindingId = latestBindingId;
        try {
            const result = await readRef<{ items: Array<BackendChorusRangeDto | null> }>('tracks', ref, '/chorus', undefined, input);
            return requiredItems(providerId, result).flatMap(range => {
                if (!range) return [];
                const { startTime, endTime } = range;
                return Number.isFinite(startTime) && Number.isFinite(endTime) && startTime >= 0 && endTime > startTime
                    ? [{ startTime: startTime / 1000, endTime: endTime / 1000 }]
                    : [];
            });
        } catch (error) {
            assertCurrentScope();
            if (wasBound !== latestBound || bindingId !== latestBindingId) throw error;
            return [];
        }
    } : undefined;
    const getSongDetail = async (id: MediaId) => {
        const ref = haloTrackRef(providerId, id, defaultServerId);
        if (ref.kind === 'CLOUD_TRACK' ? !readOperation('CLOUD_TRACK_DETAIL') : !hasSongDetail) throw unsupported('song detail');
        const result = await readRef<BackendTrackDto>('catalog', ref)
            .catch(error => { if (absentHaloResource(error)) return null; throw error; });
        return result ? trackOf(result) : null;
    };
    const catalogRefs = canReadCatalog && supports('TRACK_CATALOG_REFS');
    if (catalogRefs) {
        catalog.canUseEmbeddedSongCatalogRef = (song, kind) =>
            kind !== 'album' || !policy?.needsAlbumCatalogLookup?.(resourceData(song) ?? {});
        catalog.resolveSongCatalogRefs = async song => {
            if (haloTrackRef(providerId, song, defaultServerId).kind === 'CLOUD_TRACK') return song;
            const result = await enrichment<{ item?: BackendTrackDto }>(song, 'catalog-refs');
            if (!result?.item) return song;
            const resolved = trackOf(result.item);
            return { ...song, album: { ...song.album, ...resolved.album }, artists: resolved.artists };
        };
    }
    const batchSize = Math.max(1, Math.min(50, desc.trackDetailsPerRequest ?? 50));
    const hasBatch = canReadCatalog && supports('TRACK_DETAILS');
    const qualityLevels = desc.audioQualityLevels?.length
        ? Array.from(new Set(desc.audioQualityLevels.map(mapQualityFromBackend))) : undefined;
    const recommendationMethods = personal.recommendations;

    return {
        id: providerId,
        displayName: desc.displayName,
        shortName: desc.displayName,
        mark: {
            letter: desc.badge?.glyph || providerId.slice(0, 1).toUpperCase(),
            color: desc.badge?.color || '#2563EB',
        },
        describeFailure: describeHaloFailure,
        getAvailability: () => ({
            configured: desc.enabled,
            reason: desc.enabled ? undefined : 'not-configured',
        }),
        capabilities: {
            search: Boolean(parts.search),
            playback: hasPlayback,
            lyrics: hasLyrics,
            auth: supports('AUTH'),
            userLibrary: Boolean(personal.library),
            userPlaylists: readOperation('USER_PLAYLIST_PAGE') || readOperation('USER_PLAYLISTS'),
            playlists: Boolean(catalog.getPlaylistTracks),
            albums: Boolean(catalog.getAlbumTracks),
            artists: Boolean(catalog.getArtistDetail && (catalog.getArtistSongs || !operations)),
            songDetail: hasSongDetail,
            recommendations: Boolean(recommendationMethods && (
                recommendationMethods.getDailySongs || recommendationMethods.getPersonalFm || recommendationMethods.getRecommendedCollections
            )),
            personalFmModes: Boolean(recommendationMethods?.getPersonalFm && recommendationMethods.getPersonalFmCatalog && readOperation('PERSONAL_FM_MODES')),
            historyRecommendations: Boolean(recommendationMethods?.getHistoryEntries && recommendationMethods.getHistorySongs),
            dailyStyleRecommendations: Boolean(recommendationMethods?.getDailyStyleGroups && recommendationMethods.getDailyStyleSongs && recommendationMethods.setDailyStyle),
            recommendationPreferences: Boolean(recommendationMethods?.getRecommendationPreferences && recommendationMethods.saveRecommendationPreferences),
            mutations: Boolean(personal.mutations),
            wordByWordLyrics: wordByWord,
            playlistSubscription: Boolean(personal.mutations?.subscribePlaylist || personal.mutations?.subscribeAlbum),
            playlistTrackMutations: Boolean(personal.mutations?.updatePlaylistTracks),
            playlistAddTracks: writeOperation('PLAYLIST_ADD_TRACKS'),
            likes: Boolean(personal.mutations?.likeSong || personal.library?.getLikedSongIds || personal.library?.areSongsLiked),
            userAlbums: Boolean(personal.library?.getUserAlbums),
            userCloud: Boolean(personal.library?.getCloudCollection && catalog.getCloudTracks),
            listeningRank: Boolean(personal.library?.getListeningRankCollections && catalog.getListeningRankTracks),
            // Halo has no authorized listening report operation.
            playbackReports: false,
            explore: Boolean(parts.explore),
        },
        itemKinds: { cloud: { likable: false, lyrics: 'own', reported: false } },
        normalizeSong: raw => trackOf(raw as BackendTrackDto),
        normalizeUser: (raw: unknown): ProviderUser => {
            const u = (raw ?? {}) as Record<string, unknown>;
            return {
                id: String(u.accountId ?? u.id ?? ''),
                nickname: String(u.nickname ?? ''),
                avatarUrl: typeof u.avatarUrl === 'string' ? u.avatarUrl : undefined,
                vipType: typeof u.vipType === 'number' ? u.vipType : u.vip ? 1 : 0,
            };
        },
        normalizeCollection: (raw, type) => {
            const kept = raw as Partial<ProviderCollection> | null;
            if (kept?.providerId === providerId && kept.type && typeof kept.name === 'string'
                && (typeof kept.id === 'number' || typeof kept.id === 'string')) return kept as ProviderCollection;
            if (type === 'album') return mapAlbum(providerId, raw as BackendAlbumSummaryDto);
            if (type === 'artist') return mapArtist(providerId, raw as BackendArtistSummaryDto);
            return mapPlaylist(providerId, raw as BackendPlaylistSummaryDto);
        },
        getSongPageUrl: song => haloSongPageUrl(providerId, song, defaultServerId),
        search: parts.search,
        playback: hasPlayback ? {
            getSongDetail,
            getSongDetails: hasBatch ? async ids => {
                if (ids.length === 0) return [];
                const refs = ids.map(id => haloTrackRef(providerId, id, defaultServerId));
                if (refs.some(ref => ref.kind !== 'TRACK' || ref.serverId !== defaultServerId)) return Promise.all(ids.map(getSongDetail));
                const query = new URLSearchParams(refs.map(ref => ['id', ref.itemId]));
                if (defaultServerId) query.set('serverId', defaultServerId);
                const rows = requiredItems(providerId, await read<{ items: Array<BackendTrackDto | null> }>(`/tracks/${providerPath}`, query));
                if (rows.length !== ids.length) throw invalidHaloResponse(providerId, 'track details count');
                return rows.map(row => row ? trackOf(row) : null);
            } : undefined,
            songDetailsPerRequest: hasBatch ? batchSize : undefined,
            audioQualityLevels: qualityLevels,
            getAvailability: song => {
                if (cloudPlaybackEnabled === false && song.sourceRef?.kind === 'online' && song.sourceRef.variant === 'cloud') {
                    return { state: 'unknown', reason: 'restricted', label: '云盘仅可浏览' };
                }
                const data = resourceData(song);
                return haloSongAvailability(data?.availability, providerId, data?.availabilityLabel);
            },
            getReplacement: supports('TRACK_REPLACEMENT') ? async song => {
                if (haloTrackRef(providerId, song, defaultServerId).kind === 'CLOUD_TRACK') return null;
                const result = await enrichment<{ item?: { song: BackendTrackDto; label?: string } }>(song, 'replacement');
                return result?.item ? { song: trackOf(result.item.song), label: result.item.label } : null;
            } : undefined,
            getAudioSource: async (song, quality): Promise<ProviderAudioSource | null> => {
                const ref = haloTrackRef(providerId, song, defaultServerId);
                if (ref.kind === 'CLOUD_TRACK') {
                    if (!readOperation('CLOUD_PLAYBACK')) throw unsupported('cloud playback');
                    if (cloudPlaybackEnabled === false) {
                        throw new OnlineProviderError('unavailable', '站点已关闭云盘播放', providerId, undefined, 403);
                    }
                }
                const dto = await readRef<BackendPlayDto>('play', ref, '', { quality: mapQualityToBackend(quality) }, song);
                if (typeof dto.status !== 'string' || !dto.status) throw invalidHaloResponse(providerId, 'playback status');
                if (dto.failure || (dto.status !== 'FULL' && dto.status !== 'TRIAL')) {
                    throw haloPlaybackError(providerId, dto);
                }
                if (typeof dto.url !== 'string' || !dto.url.trim()) throw invalidHaloResponse(providerId, 'playback URL');
                const expiresAt = dto.expiresAt ? Date.parse(dto.expiresAt) : undefined;
                const trial = dto.status === 'TRIAL' ? dto.trial : null;
                return {
                    url: dto.url,
                    fetchedAt: Date.now(),
                    expiresAt: Number.isFinite(expiresAt) ? expiresAt : undefined,
                    quality: mapQualityFromBackend(dto.actualQuality),
                    replayGain: typeof dto.replayGainDb === 'number'
                        ? { trackGain: dto.replayGainDb }
                        : undefined,
                    preview: dto.status === 'TRIAL',
                    // Never fabricate 0 when upstream trial originStartMs is unknown (null)
                    clipStartMs: typeof trial?.originStartMs === 'number' ? trial.originStartMs : undefined,
                    clipDurationMs: typeof trial?.durationMs === 'number' && trial.durationMs > 0 ? trial.durationMs : undefined,
                };
            },
        } : undefined,
        lyrics: hasLyrics ? {
            getLyrics: async (song): Promise<ProviderLyricsResult> => {
                const ref = lyricRefOf(song);
                if (!ref) throw new OnlineProviderError('unavailable', policy?.lyrics?.invalidIdMessage ?? 'Invalid lyric song id', providerId);
                if (ref.kind === 'CLOUD_TRACK' && !readOperation('CLOUD_LYRICS')) throw unsupported('cloud lyrics');
                const bindingId = latestBindingId;
                const wasBound = latestBound;
                const doc = await readRef<BackendLyricDocDto>('lyrics', ref, '', undefined, song);
                const result = await parseHaloBackendLyrics(providerId, doc);
                assertCurrentScope();
                if (wasBound !== latestBound || bindingId !== latestBindingId) throw rebinding();
                if (!getChorusRanges || result.isPureMusic || ref.kind === 'CLOUD_TRACK') return result;
                if (!result.lyrics && !policy?.lyrics?.chorusWithoutLines) return result;

                const chorusRanges = await getChorusRanges(song);
                if (chorusRanges.length > 0) return { ...result, chorusRanges };
                // Word-timed-only documents have no LRC text for Folia's chorus resolver to read.
                return result.lyrics && result.wordByWordText && result.mainText === result.wordByWordText
                    ? { ...result, chorusRanges, lyrics: applyLineTextChorus(result.lyrics) }
                    : result;
            },
            prefersOwnWordByWord: wordByWord,
            getSearchAlias: supports('LYRIC_SEARCH_ALIAS') ? async song => {
                if (haloTrackRef(providerId, song, defaultServerId).kind === 'CLOUD_TRACK') return null;
                const originalName = resourceData(song)?.originalName;
                const aliases = [originalName, ...(Array.isArray(song.aliases) ? song.aliases : [])];
                const currentTitle = song.name?.trim();
                const title = aliases.find(value => typeof value === 'string' && value.trim() && value.trim() !== currentTitle);
                if (typeof title === 'string') {
                    const artist = (song.artists ?? []).map(item => item.name).join(', ');
                    return { song, title: title.trim(), artist, album: song.album?.name || undefined };
                }
                // The track carries its alias list, so an empty answer here is the whole answer: it
                // has no other title. Only a track with no alias metadata at all is asked about.
                if (Array.isArray(song.aliases)) return null;
                const result = await enrichment<{ item?: { title: string; artist: string; album?: string | null } }>(song, 'lyric-alias');
                return result?.item ? { song, title: result.item.title, artist: result.item.artist, album: result.item.album ?? undefined } : null;
            } : undefined,
            getChorusRanges,
            getAlternateArtistName: supports('LYRIC_ALTERNATE_ARTIST') ? async song => {
                const name = resourceData(song)?.alternateArtistName;
                if (typeof name === 'string') return name;
                if (haloTrackRef(providerId, song, defaultServerId).kind === 'CLOUD_TRACK') return null;
                const result = await enrichment<{ item?: string }>(song, 'alternate-artist');
                return result?.item ?? null;
            } : undefined,
        } : undefined,
        auth: supports('AUTH') ? buildAuthProvider() : undefined,
        library: personal.library,
        catalog: Object.values(catalog).some(value => typeof value === 'function') ? catalog : undefined,
        recommendations: recommendationMethods,
        explore: parts.explore,
        mutations: personal.mutations,
    };
}
