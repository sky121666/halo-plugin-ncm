// AGPL-3.0 · Dynamic capability-driven OnlineMusicProvider factory backed by Halo /music/v1 & uc.api

import type { LyricData, SongResult, UnifiedSong } from '../types';
import {
    OnlineProviderError,
    type AudioQualityPreference,
    type LoginMethod,
    type LoginState,
    type MediaId,
    type OnlineAuthProvider,
    type OnlineMusicProvider,
    type ProviderAudioSource,
    type ProviderCollection,
    type ProviderExploreItem,
    type ProviderExplorePage,
    type ProviderLyricsResult,
    type ProviderPage,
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
    issueHaloRiskAck,
    renderHaloQrDataUrl,
    startHaloBindingWithRetry,
} from './haloAuthFlows';
import { registerHaloProviderBadgeColor } from './haloHomeTabs';
import { encodeResourceRef, type HaloResourceRef, type ResourceKindName } from './resourceRef';
import { LyricParserFactory } from '../utils/lyrics/LyricParserFactory';
import { detectTimedLyricFormat } from '../utils/lyrics/formatDetection';
import { parseLyricsByFormat } from '../utils/lyrics/parserCore';
import { ensureLyricDataRenderHints } from '../utils/lyrics/renderHints';
import type { RawLyricSource } from '../utils/lyrics/types';

interface BackendTrackDto {
    ref: HaloResourceRef;
    title: string;
    artists?: Array<{ ref: HaloResourceRef; name: string }>;
    album?: { ref: HaloResourceRef; title: string; coverUrl?: string | null } | null;
    durationMs?: number;
    coverUrl?: string | null;
    coverProxyRef?: HaloResourceRef | null;
    availability?: string;
    opaqueIds?: Record<string, string>;
}

interface BackendPlaylistSummaryDto {
    ref: HaloResourceRef;
    title: string;
    description?: string | null;
    coverUrl?: string | null;
    creatorName?: string | null;
    creatorId?: string | null;
    trackCount?: number;
    owned?: boolean;
    ownedByCaller?: boolean;
}

interface BackendAlbumSummaryDto {
    ref: HaloResourceRef;
    title: string;
    coverUrl?: string | null;
    trackCount?: number | null;
}

interface BackendPlayDto {
    status: string;
    url?: string;
    actualQuality?: string;
    replayGainDb?: number | null;
    expiresAt?: string | null;
    trial?: {
        originStartMs: number | null;
        originEndMs: number | null;
        durationMs: number | null;
    } | null;
    message?: string | null;
}

interface BackendLyricDocDto {
    pureMusic?: boolean;
    tracks?: Array<{
        language: string;
        role: string;
        format: string;
        content: string;
        fallbackText?: string;
    }>;
}

interface BackendPageDto<T> {
    items?: T[];
    offset?: number;
    limit?: number;
    total?: number;
    hasMore?: boolean;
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

function extractItemId(input: MediaId | SongResult | ProviderCollection): string {
    if (typeof input === 'string' || typeof input === 'number') return String(input);
    if ('sourceRef' in input && input.sourceRef && input.sourceRef.kind === 'online') {
        return input.sourceRef.mediaId;
    }
    return String(input.id);
}

function extractServerId(
    input: unknown,
    fallback: string | null,
): string | null {
    if (input && typeof input === 'object') {
        const obj = input as { sourceRef?: { providerData?: Record<string, unknown> }; providerData?: Record<string, unknown> };
        const pd = obj.sourceRef?.providerData ?? obj.providerData;
        if (pd && typeof pd.serverId === 'string' && pd.serverId.length > 0) {
            return pd.serverId;
        }
    }
    return fallback;
}

function mapTrack(providerId: string, raw: BackendTrackDto): UnifiedSong {
    const itemId = raw.ref?.itemId ?? '';
    const serverId = raw.ref?.serverId ?? null;
    const coverUrl = raw.coverUrl ?? raw.album?.coverUrl ?? undefined;
    const artists = (raw.artists ?? []).map(a => ({
        id: a.ref?.itemId ?? a.name,
        name: a.name ?? '',
        catalogRef: a.ref?.itemId
            ? { providerId, kind: 'artist' as const, id: a.ref.itemId }
            : undefined,
    }));
    const albumId = raw.album?.ref?.itemId ?? '';
    const encodedRef = raw.ref ? encodeResourceRef(raw.ref) : '';
    const coverRef = raw.coverProxyRef ? encodeResourceRef(raw.coverProxyRef) : null;
    return {
        id: itemId,
        name: raw.title ?? '',
        artists: artists.length > 0 ? artists : [{ id: 'unknown', name: '未知歌手' }],
        album: {
            id: albumId || 'unknown',
            name: raw.album?.title ?? '',
            coverUrl,
            catalogRef: albumId ? { providerId, kind: 'album', id: albumId } : undefined,
        },
        durationMs: typeof raw.durationMs === 'number' ? raw.durationMs : 0,
        sourceRef: {
            kind: 'online',
            providerId,
            mediaId: itemId,
            providerData: {
                encodedRef,
                serverId,
                ...(coverRef ? { coverRef } : {}),
                ...(raw.opaqueIds ?? {}),
            },
        },
        fee: raw.availability === 'VIP_OR_PAID' ? 1 : 0,
    };
}

function mapPlaylist(providerId: string, raw: BackendPlaylistSummaryDto): ProviderCollection {
    return {
        providerId,
        id: raw.ref?.itemId ?? '',
        name: raw.title ?? '',
        type: 'playlist',
        coverUrl: raw.coverUrl ?? undefined,
        description: raw.description ?? undefined,
        trackCount: raw.trackCount ?? undefined,
        isOwned: Boolean(raw.owned ?? raw.ownedByCaller),
        creator: raw.creatorName
            ? { id: raw.creatorId || raw.creatorName, nickname: raw.creatorName }
            : undefined,
        providerData: {
            serverId: raw.ref?.serverId ?? null,
            encodedRef: raw.ref ? encodeResourceRef(raw.ref) : '',
        },
    };
}

function mapAlbum(providerId: string, raw: BackendAlbumSummaryDto): ProviderCollection {
    return {
        providerId,
        id: raw.ref?.itemId ?? '',
        name: raw.title ?? '',
        type: 'album',
        coverUrl: raw.coverUrl ?? undefined,
        trackCount: raw.trackCount ?? undefined,
        providerData: {
            serverId: raw.ref?.serverId ?? null,
            encodedRef: raw.ref ? encodeResourceRef(raw.ref) : '',
        },
    };
}

interface BackendBindingStartDto {
    opId: string;
    flowId?: string;
    qrUrl?: string;
    qrImageDataUrl?: string;
    slotDeadline?: string;
    message?: string;
}

interface BackendBindingPollDto {
    opId: string;
    state: string;
    message?: string;
    failureHint?: string;
}

interface BackendBindingStatusDto {
    provider: string;
    bound: boolean;
    denied: boolean;
    binding?: { bindingId?: string } | null;
    activeReservation?: { opId?: string } | null;
}

interface BackendBindingConfirmDto {
    bindingId?: string;
}

export interface HaloOnlineProviderOptions {
    onBindingChanged?: (action?: 'bound' | 'unbound', providerId?: string) => Promise<void> | void;
    renderQrDataUrl?: (text: string) => Promise<string>;
}

function toOnlineAuthError(providerId: string, err: unknown): OnlineProviderError {
    if (err instanceof OnlineProviderError) return err;
    if (err instanceof HaloApiError) {
        const code = err.status === 401 || err.status === 403
            ? 'auth-required'
            : err.status === 410
                ? 'not-playable'
                : (err.status >= 500 || err.status === 0 ? 'network' : 'unavailable');
        return new OnlineProviderError(code, err.message, providerId, err, err.status);
    }
    return new OnlineProviderError('network', err instanceof Error ? err.message : String(err), providerId, err);
}

/**
 * Dynamically wraps any backend `ProviderDescriptor` (`playbackSurface === 'audio'`) as a native
 * Folium 2.0 `OnlineMusicProvider` — zero hardcoded `if (provider === ...)` branching.
 */
function parseSyncFallback(
    source: RawLyricSource,
    romanizationOverride?: string,
): LyricData | null {
    if (source.type === 'netease') {
        const yrc = source.yrc?.lyric?.trim();
        const lrc = source.lrc?.lyric?.trim();
        const trans = source.tlyric?.lyric ?? '';
        const roma = romanizationOverride ?? source.romalrc?.lyric ?? '';
        if (yrc) {
            const parsed = parseLyricsByFormat('yrc', yrc, trans, {}, roma);
            parsed.isWordByWord = true;
            return ensureLyricDataRenderHints(parsed);
        }
        if (lrc) {
            return ensureLyricDataRenderHints(parseLyricsByFormat(detectTimedLyricFormat(lrc), lrc, trans, {}, roma));
        }
        return null;
    }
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
): Promise<LyricData | null> {
    if (typeof Worker !== 'undefined') {
        const parsed = await LyricParserFactory.parse(source);
        return parsed ?? null;
    }
    return parseSyncFallback(source, romanizationOverride);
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
    const trans = tracks.find(t => t.role === 'translation');
    const roma = tracks.find(t => t.role === 'romanization');

    const mainText = main?.content ?? main?.fallbackText ?? null;
    const wordByWordText = wbw?.content ?? null;
    const translationText = trans?.content ?? null;
    const romanizationText = roma?.content ?? null;
    const isPureMusic = Boolean(doc.pureMusic);

    let parsedLyrics: LyricData | null = null;
    if (!isPureMusic && (mainText?.trim() || wordByWordText?.trim())) {
        const wbwFmt = (wbw?.format ?? '').toLowerCase();
        const detectedYrcInMain = !wordByWordText && mainText
            ? /^\[\d+,\d+\]\(\d+,\d+,\d+\)/m.test(mainText)
            : false;
        const primaryRawSource: RawLyricSource = providerId === 'netease'
            ? {
                type: 'netease',
                ...(wbwFmt === 'yrc' && wordByWordText
                    ? { yrc: { lyric: wordByWordText } }
                    : (detectedYrcInMain && mainText ? { yrc: { lyric: mainText } } : {})),
                ...(mainText && !detectedYrcInMain ? { lrc: { lyric: mainText } } : {}),
                ...(translationText ? { tlyric: { lyric: translationText } } : {}),
                ...(romanizationText ? { romalrc: { lyric: romanizationText } } : {}),
                pureMusic: false,
            }
            : (wbwFmt === 'qrc' && wordByWordText
                ? {
                    type: 'qrc',
                    qrcContent: wordByWordText,
                    ...(translationText ? { translationContent: translationText } : {}),
                }
                : {
                    type: 'local',
                    lrcContent: (wbwFmt === 'krc' ? wordByWordText : mainText) ?? mainText ?? wordByWordText ?? '',
                    ...(translationText ? { tLrcContent: translationText } : {}),
                    ...(romanizationText ? { rLrcContent: romanizationText } : {}),
                    ...(wbwFmt === 'krc' ? { formatHint: 'krc' as const } : {}),
                });

        try {
            const primary = await parseRawLyricSource(primaryRawSource, romanizationText ?? undefined);
            if (primary && primary.lines.length > 0) {
                parsedLyrics = primary;
            }
        } catch {
            // Fall through to plain LRC fallback if available
        }

        if (!parsedLyrics && mainText?.trim() && primaryRawSource.type !== 'local') {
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
        translationText,
        romanizationText,
        isPureMusic,
    };
}

export function createHaloOnlineProvider(
    desc: HaloProviderDescriptorDto,
    options: HaloOnlineProviderOptions = {},
): OnlineMusicProvider {
    const providerId = desc.id;
    registerHaloProviderBadgeColor(providerId, desc.badge?.color || '#2563EB');
    const caps = new Set(desc.capabilities ?? []);
    const defaultServerId = desc.effective?.serverId ?? null;
    const cfg = getHaloRuntimeConfig();
    const ucProviderBase = `${cfg.ucBase}/providers/${encodeURIComponent(providerId)}`;
    const qrRenderer = options.renderQrDataUrl ?? renderHaloQrDataUrl;

    let latestBound = Boolean(desc.effective?.bound);
    let latestBindingId: string | null = desc.effective?.bindingId ?? null;
    let latestTtlMs = 180_000;
    const activeQrSessions = new Map<string, { opId: string; qrUrl: string; qrImageDataUrl: string }>();

    const buildAuthProvider = (): OnlineAuthProvider => {
        const qrFlows = (desc.authFlows ?? []).filter(f => f.kind === 'QR' && !f.requiresUpstreamServer);
        const canBindQr = Boolean(desc.effective?.canBind) && qrFlows.length > 0;
        const loginMethods: LoginMethod[] = canBindQr && qrFlows.length > 1
            ? qrFlows.map((f, idx) => ({
                id: f.id,
                labelKey: f.label,
                iconKey: '',
                preferred: idx === 0,
            }))
            : [];

        const baseAuth: OnlineAuthProvider = {
            getLoginStatus: async () => {
                if (!latestBound) return null;
                try {
                    const p = await haloFetchJson<{ accountId: string; nickname: string; avatarUrl?: string; vip?: boolean }>(
                        `${ucProviderBase}/me/profile`,
                    );
                    return {
                        id: p.accountId,
                        nickname: p.nickname,
                        avatarUrl: p.avatarUrl,
                        vipType: p.vip ? 1 : 0,
                    };
                } catch {
                    return null;
                }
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
                for (const key of flow.fields ?? []) {
                    const val = (values[key] ?? '').trim();
                    if (val) input[key] = val;
                }
                let createdOpId: string | null = (values.opId ?? '').trim() || null;
                try {
                    let riskToken = (values.riskToken ?? '').trim() || undefined;
                    if (flow.requiresUpstreamServer && !riskToken) {
                        riskToken = await issueHaloRiskAck(providerId);
                    }
                    if (!createdOpId) {
                        const started = await startHaloBindingWithRetry(providerId, {
                            flowId: flow.id,
                            serverId,
                            input,
                        });
                        if (!started.opId) {
                            throw new OnlineProviderError('invalid-response', 'Missing binding opId', providerId);
                        }
                        createdOpId = started.opId;
                    }
                    const confirmed = await confirmHaloBinding(providerId, {
                        opId: createdOpId,
                        riskToken,
                        input,
                    });
                    latestBound = true;
                    latestBindingId = confirmed.bindingId ?? latestBindingId;
                    await options.onBindingChanged?.('bound', providerId);
                    return confirmed;
                } catch (err) {
                    if (createdOpId) {
                        void cancelHaloBinding(providerId, createdOpId);
                    }
                    throw toOnlineAuthError(providerId, err);
                }
            },
        };

        if (canBindQr) {
            const startBindingOnce = async (flowId: string): Promise<BackendBindingStartDto> => (
                await haloFetchJson<BackendBindingStartDto>(`${ucProviderBase}/binding/start`, {
                    method: 'POST',
                    body: JSON.stringify({ flowId, input: {} }),
                })
            );

            return {
                ...baseAuth,
                getLoginMethods: () => loginMethods,
                getLoginTtlMs: () => latestTtlMs,
                startLogin: async (methodId?: string) => {
                    const chosenFlow = (methodId && qrFlows.find(f => f.id === methodId)) || qrFlows[0]!;
                    try {
                        let started: BackendBindingStartDto;
                        try {
                            started = await startBindingOnce(chosenFlow.id);
                        } catch (err) {
                            // If a leftover pending reservation exists for this caller, release it and retry once.
                            if (err instanceof HaloApiError && err.status === 409) {
                                const st = await haloFetchJson<BackendBindingStatusDto>(`${ucProviderBase}/binding/status`);
                                if (st.activeReservation?.opId) {
                                    await haloFetchJson(`${ucProviderBase}/binding/cancel`, {
                                        method: 'POST',
                                        body: JSON.stringify({ opId: st.activeReservation.opId }),
                                    }).catch(() => undefined);
                                    started = await startBindingOnce(chosenFlow.id);
                                } else {
                                    throw err;
                                }
                            } else {
                                throw err;
                            }
                        }
                        if (!started.opId) {
                            throw new OnlineProviderError('invalid-response', 'Missing binding opId', providerId);
                        }
                        if (started.slotDeadline) {
                            const remaining = Date.parse(started.slotDeadline) - Date.now();
                            if (Number.isFinite(remaining) && remaining > 5_000) {
                                latestTtlMs = Math.min(300_000, Math.max(30_000, remaining));
                            }
                        }
                        activeQrSessions.set(started.opId, {
                            opId: started.opId,
                            qrUrl: started.qrUrl ?? '',
                            qrImageDataUrl: started.qrImageDataUrl ?? '',
                        });
                        return started.opId;
                    } catch (err) {
                        throw toOnlineAuthError(providerId, err);
                    }
                },
                createQr: async (key: string) => {
                    const sess = activeQrSessions.get(key);
                    if (!sess) {
                        throw new OnlineProviderError('unavailable', 'Login session not found', providerId);
                    }
                    if (sess.qrImageDataUrl.startsWith('data:image/')) {
                        return sess.qrImageDataUrl;
                    }
                    if (sess.qrUrl) {
                        try {
                            return await qrRenderer(sess.qrUrl);
                        } catch (err) {
                            throw toOnlineAuthError(providerId, err);
                        }
                    }
                    throw new OnlineProviderError('invalid-response', 'Provider returned empty QR payload', providerId);
                },
                checkLogin: async (key: string): Promise<LoginState> => {
                    try {
                        const res = await haloFetchJson<BackendBindingPollDto>(
                            `${ucProviderBase}/binding/poll?opId=${encodeURIComponent(key)}`,
                        );
                        switch (res.state) {
                            case 'WAITING':
                                return { state: 'waiting' };
                            case 'SCANNED':
                                return { state: 'scanned' };
                            case 'CONFIRMED': {
                                const confirmed = await haloFetchJson<BackendBindingConfirmDto>(
                                    `${ucProviderBase}/binding/confirm`,
                                    {
                                        method: 'POST',
                                        body: JSON.stringify({ opId: key, input: {} }),
                                    },
                                );
                                activeQrSessions.delete(key);
                                latestBound = true;
                                latestBindingId = confirmed.bindingId ?? latestBindingId;
                                await options.onBindingChanged?.('bound', providerId);
                                return { state: 'confirmed' };
                            }
                            case 'EXPIRED':
                                activeQrSessions.delete(key);
                                return { state: 'expired' };
                            case 'TRANSIENT_ERROR':
                                return {
                                    state: 'error',
                                    transient: true,
                                    message: res.message || res.failureHint || undefined,
                                };
                            default:
                                activeQrSessions.delete(key);
                                return {
                                    state: 'error',
                                    message: res.failureHint || res.message || undefined,
                                };
                        }
                    } catch (err) {
                        if (err instanceof HaloApiError && err.status === 410) {
                            activeQrSessions.delete(key);
                            return { state: 'expired' };
                        }
                        throw toOnlineAuthError(providerId, err);
                    }
                },
                cancelLogin: async (key: string) => {
                    activeQrSessions.delete(key);
                    await haloFetchJson(`${ucProviderBase}/binding/cancel`, {
                        method: 'POST',
                        body: JSON.stringify({ opId: key }),
                    }).catch(() => undefined);
                },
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

    const makeRef = (kind: ResourceKindName, itemId: string, serverId: string | null = defaultServerId): string =>
        encodeResourceRef({ provider: providerId, serverId, kind, itemId });

    const toPage = <T, R>(page: BackendPageDto<T> | null | undefined, mapFn: (x: T) => R, offset: number): ProviderPage<R> => {
        const items = Array.isArray(page?.items) ? page.items.map(mapFn) : [];
        return {
            items,
            total: typeof page?.total === 'number' ? page.total : items.length,
            hasMore: Boolean(page?.hasMore),
            nextOffset: offset + items.length,
        };
    };

    const hasSearch = caps.has('SEARCH');
    const hasPlayback = caps.has('PLAYBACK');
    const hasLyrics = caps.has('LYRICS');
    const hasAuth = caps.has('AUTH');
    const hasLibRead = caps.has('LIBRARY_READ');
    const hasLibWrite = caps.has('LIBRARY_WRITE') && Boolean(desc.effective?.canWrite);
    const hasCatalog = caps.has('CATALOG');
    const hasExplore = caps.has('EXPLORE');
    const wordByWord = (desc.lyricFormats ?? []).some(f => ['yrc', 'qrc', 'krc'].includes(f));

    return {
        id: providerId,
        displayName: desc.displayName,
        shortName: desc.displayName,
        mark: {
            letter: desc.badge?.glyph || providerId.slice(0, 1).toUpperCase(),
            color: desc.badge?.color || '#2563EB',
        },
        getAvailability: () => ({
            configured: desc.enabled,
            reason: desc.enabled ? undefined : 'not-configured',
        }),
        capabilities: {
            search: hasSearch,
            playback: hasPlayback,
            lyrics: hasLyrics,
            auth: hasAuth,
            userLibrary: hasLibRead,
            playlists: hasCatalog,
            albums: hasCatalog,
            artists: hasCatalog,
            recommendations: false,
            mutations: hasLibWrite,
            wordByWordLyrics: wordByWord,
            playlistSubscription: hasLibWrite,
            playlistTrackMutations: hasLibWrite,
            likes: hasLibWrite,
            userAlbums: hasLibRead,
            playbackReports: false, // Halo never auto-scrobbles behind the user's back
            explore: hasExplore,
        },
        normalizeSong: (raw: unknown) => mapTrack(providerId, raw as BackendTrackDto),
        normalizeUser: (raw: unknown): ProviderUser => {
            const u = (raw ?? {}) as Record<string, unknown>;
            return {
                id: String(u.accountId ?? u.id ?? ''),
                nickname: String(u.nickname ?? ''),
                avatarUrl: typeof u.avatarUrl === 'string' ? u.avatarUrl : undefined,
                vipType: u.vip ? 1 : 0,
            };
        },
        normalizeCollection: (raw: unknown, type?: string): ProviderCollection => {
            if (type === 'album') return mapAlbum(providerId, raw as BackendAlbumSummaryDto);
            return mapPlaylist(providerId, raw as BackendPlaylistSummaryDto);
        },
        search: hasSearch ? {
            searchSongs: async (query, limit, offset) => {
                const params = new URLSearchParams({ q: query, scope: 'TRACK', limit: String(limit), offset: String(offset) });
                if (defaultServerId) params.set('serverId', defaultServerId);
                const res = await haloFetchJson<{ tracks?: BackendPageDto<BackendTrackDto> }>(
                    `${cfg.apiBase}/search/${encodeURIComponent(providerId)}?${params.toString()}`,
                );
                return toPage(res.tracks, t => mapTrack(providerId, t), offset);
            },
            searchAlbums: async (query, limit, offset) => {
                const params = new URLSearchParams({ q: query, scope: 'ALBUM', limit: String(limit), offset: String(offset) });
                if (defaultServerId) params.set('serverId', defaultServerId);
                const res = await haloFetchJson<{ albums?: BackendPageDto<BackendAlbumSummaryDto> }>(
                    `${cfg.apiBase}/search/${encodeURIComponent(providerId)}?${params.toString()}`,
                );
                return toPage(res.albums, a => mapAlbum(providerId, a), offset);
            },
            searchPlaylists: async (query, limit, offset) => {
                const params = new URLSearchParams({ q: query, scope: 'PLAYLIST', limit: String(limit), offset: String(offset) });
                if (defaultServerId) params.set('serverId', defaultServerId);
                const res = await haloFetchJson<{ playlists?: BackendPageDto<BackendPlaylistSummaryDto> }>(
                    `${cfg.apiBase}/search/${encodeURIComponent(providerId)}?${params.toString()}`,
                );
                return toPage(res.playlists, p => mapPlaylist(providerId, p), offset);
            },
        } : undefined,
        playback: hasPlayback ? {
            getSongDetail: async (id) => {
                const encoded = makeRef('TRACK', String(id));
                const t = await haloFetchJson<BackendTrackDto>(`${cfg.apiBase}/catalog/${encoded}`);
                return t ? mapTrack(providerId, t) : null;
            },
            getAudioSource: async (song, quality): Promise<ProviderAudioSource | null> => {
                const itemId = extractItemId(song);
                const serverId = extractServerId(song, defaultServerId);
                const encoded = makeRef('TRACK', itemId, serverId);
                const q = encodeURIComponent(mapQualityToBackend(quality));
                let dto: BackendPlayDto;
                try {
                    dto = await haloFetchJson<BackendPlayDto>(`${cfg.apiBase}/play/${encoded}?quality=${q}`);
                } catch (err) {
                    throw toOnlineAuthError(providerId, err);
                }
                if (!dto.url || (dto.status !== 'FULL' && dto.status !== 'TRIAL')) {
                    throw new OnlineProviderError(
                        dto.status === 'REBIND_REQUIRED' ? 'auth-required' : 'not-playable',
                        dto.message || `Track ${dto.status}`,
                        providerId,
                    );
                }
                const expiresAt = dto.expiresAt ? Date.parse(dto.expiresAt) : undefined;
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
                    clipStartMs: typeof dto.trial?.originStartMs === 'number' ? dto.trial.originStartMs : undefined,
                };
            },
        } : undefined,
        lyrics: hasLyrics ? {
            getLyrics: async (song): Promise<ProviderLyricsResult> => {
                const itemId = extractItemId(song);
                const serverId = extractServerId(song, defaultServerId);
                const encoded = makeRef('TRACK', itemId, serverId);
                const doc = await haloFetchJson<BackendLyricDocDto>(`${cfg.apiBase}/lyrics/${encoded}`);
                return parseHaloBackendLyrics(providerId, doc);
            },
        } : undefined,
        auth: hasAuth ? buildAuthProvider() : undefined,
        library: hasLibRead ? {
            getUserPlaylists: async (_userId, limit, offset) => {
                const res = await haloFetchJson<{ items?: BackendPlaylistSummaryDto[] }>(
                    `${cfg.ucBase}/providers/${encodeURIComponent(providerId)}/me/playlists?offset=${offset}&limit=${limit}`,
                );
                const items = (res.items ?? []).map(p => mapPlaylist(providerId, p));
                const baseOffset = offset ?? 0;
                return { items, total: items.length, hasMore: false, nextOffset: baseOffset + items.length };
            },
            getLikedSongIds: async () => {
                const res = await haloFetchJson<{ ids?: string[] }>(
                    `${cfg.ucBase}/providers/${encodeURIComponent(providerId)}/me/likes`,
                );
                return { ids: res.ids ?? [], whole: true };
            },
            getUserAlbums: async (_userId, limit, offset) => {
                const pageLimit = Math.max(1, Math.min(limit || 50, 200));
                const baseOffset = Math.max(0, offset ?? 0);
                const res = await haloFetchJson<{ items?: BackendAlbumSummaryDto[] }>(
                    `${cfg.ucBase}/providers/${encodeURIComponent(providerId)}/me/albums?offset=${baseOffset}&limit=${pageLimit}`,
                );
                const items = (res.items ?? []).map(a => mapAlbum(providerId, a));
                return {
                    items,
                    total: baseOffset + items.length,
                    hasMore: items.length >= pageLimit && items.length > 0,
                    nextOffset: baseOffset + items.length,
                };
            },
        } : undefined,
        catalog: hasCatalog ? {
            getPlaylistDetail: async (id, collection) => {
                const encoded = makeRef('PLAYLIST', String(id), extractServerId(collection, defaultServerId));
                const res = await haloFetchJson<{ summary?: BackendPlaylistSummaryDto }>(
                    `${cfg.apiBase}/catalog/${encoded}?offset=0&limit=1`,
                );
                return res.summary ? mapPlaylist(providerId, res.summary) : null;
            },
            getPlaylistTracks: async (id, limit, offset, collection) => {
                const encoded = makeRef('PLAYLIST', String(id), extractServerId(collection, defaultServerId));
                const res = await haloFetchJson<{ tracks?: BackendTrackDto[]; hasMore?: boolean; total?: number }>(
                    `${cfg.apiBase}/catalog/${encoded}?offset=${offset}&limit=${limit}`,
                );
                const items = (res.tracks ?? []).map(t => mapTrack(t.ref?.provider || providerId, t));
                return {
                    items,
                    total: typeof res.total === 'number' ? res.total : items.length,
                    hasMore: Boolean(res.hasMore),
                    nextOffset: offset + items.length,
                };
            },
            getAlbumDetail: async (id, collection) => {
                const encoded = makeRef('ALBUM', String(id), extractServerId(collection, defaultServerId));
                const res = await haloFetchJson<{ summary?: BackendAlbumSummaryDto }>(`${cfg.apiBase}/catalog/${encoded}`);
                return res.summary ? mapAlbum(providerId, res.summary) : null;
            },
            getAlbumTracks: async (id, _limit, offset, collection) => {
                const encoded = makeRef('ALBUM', String(id), extractServerId(collection, defaultServerId));
                const res = await haloFetchJson<{ tracks?: BackendTrackDto[] }>(`${cfg.apiBase}/catalog/${encoded}`);
                const items = (res.tracks ?? []).map(t => mapTrack(t.ref?.provider || providerId, t));
                const baseOffset = offset ?? 0;
                return { items, total: items.length, hasMore: false, nextOffset: baseOffset + items.length };
            },
        } : undefined,
        explore: hasExplore ? {
            getFeed: async (): Promise<ProviderExplorePage> => {
                const res = await haloFetchJson<{
                    blocks?: Array<{
                        id: string;
                        title: string;
                        playlists?: BackendPlaylistSummaryDto[];
                        tracks?: BackendTrackDto[];
                        albums?: BackendAlbumSummaryDto[];
                    }>;
                }>(`${cfg.apiBase}/explore/${encodeURIComponent(providerId)}?limit=12`);
                const sections = (res.blocks ?? []).map(block => {
                    const items: ProviderExploreItem[] = [];
                    for (const pl of block.playlists ?? []) {
                        items.push({ kind: 'collection', collection: mapPlaylist(providerId, pl) });
                    }
                    for (const al of block.albums ?? []) {
                        items.push({ kind: 'collection', collection: mapAlbum(providerId, al) });
                    }
                    for (const tr of block.tracks ?? []) {
                        items.push({ kind: 'song', song: mapTrack(providerId, tr) });
                    }
                    return { id: block.id, title: block.title, items };
                });
                return { sections, refreshReadsAnew: true };
            },
        } : undefined,
        mutations: hasLibWrite ? {
            likeSong: async (song, liked) => {
                await haloFetchJson(`${cfg.ucBase}/providers/${encodeURIComponent(providerId)}/me/like`, {
                    method: liked ? 'POST' : 'DELETE',
                    body: JSON.stringify({ trackId: extractItemId(song) }),
                });
            },
            createPlaylist: async (name) => {
                const res = await haloFetchJson<BackendPlaylistSummaryDto>(
                    `${cfg.ucBase}/providers/${encodeURIComponent(providerId)}/me/playlist`,
                    { method: 'POST', body: JSON.stringify({ title: name, isPrivate: false }) },
                );
                return mapPlaylist(providerId, res);
            },
            updatePlaylistTracks: async (operation, playlist, tracks) => {
                await haloFetchJson(`${cfg.ucBase}/providers/${encodeURIComponent(providerId)}/me/playlist-tracks`, {
                    method: operation === 'add' ? 'POST' : 'DELETE',
                    body: JSON.stringify({
                        playlistId: extractItemId(playlist),
                        trackIds: tracks.map(extractItemId),
                    }),
                });
            },
            subscribePlaylist: async (playlist, subscribed) => {
                await haloFetchJson(`${cfg.ucBase}/providers/${encodeURIComponent(providerId)}/me/subscribe`, {
                    method: subscribed ? 'POST' : 'DELETE',
                    body: JSON.stringify({ playlistId: extractItemId(playlist) }),
                });
            },
        } : undefined,
    };
}
