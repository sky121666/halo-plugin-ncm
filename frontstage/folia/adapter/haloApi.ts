// AGPL-3.0 · Same-origin typed HTTP client for Halo multi-provider music endpoints

export interface HaloRuntimeConfig {
    apiBase: string;
    ucBase: string;
    publicApiBase: string;
    consoleUrl: string;
    sourceUrl: string;
    repositoryUrl: string;
    icon: string;
    version: string;
    title: string;
    subtitle: string;
    defaultHomeTab: 'auto' | 'featured' | 'online' | 'folia' | 'local';
    showMyPlaylistsTab: boolean;
    showLocalTab: boolean;
    authenticated: boolean;
    isAdmin: boolean;
    ownerKey: string;
    aiAvailable: boolean;
    autoPlayOnEnter: boolean;
    resumeAcrossPages: boolean;
    publicSearchAudience: string;
}

export interface HaloProviderDescriptorDto {
    id: string;
    displayName: string;
    badge: { glyph: string; color: string };
    order: number;
    enabled: boolean;
    playbackSurface: string;
    cloudPlaybackEnabled?: boolean;
    cloudTrackDelivery?: 'DIRECT' | 'PROXY';
    accessModel: string;
    serverModel: string;
    capabilities: string[];
    operations?: string[];
    recommendationPreferenceEntries?: string[];
    trackDetailsPerRequest?: number;
    audioQualityLevels?: string[];
    authFlows: Array<{
        id: string;
        kind: string;
        label: string;
        multiReplicaStateless: boolean;
        requiresUpstreamServer: boolean;
        fields: string[];
    }>;
    lyricFormats: string[];
    supportsGuestPreflight: boolean;
    effective: {
        canPublicRead: boolean;
        canBind: boolean;
        bound: boolean;
        canReadLibrary?: boolean;
        canWrite: boolean;
        ownerKey?: string;
        bindingId?: string | null;
        bindingStatus?: string;
        authFlowId?: string | null;
        verifiedAt?: string | null;
        authzEpoch?: number;
        serverId?: string | null;
    };
}

export interface HaloFeaturedPlaylistDto {
    name?: string;
    encodedRef?: string;
    provider?: string;
    title?: string;
    description?: string;
    coverUrl?: string | null;
    trackCount?: number;
    guestDefaultPlayer?: boolean;
    published?: boolean;
    order?: number;
    pagePath?: string;
}

export class HaloApiError extends Error {
    readonly status: number;
    readonly code: string;

    constructor(
        status: number, code: string, message: string,
        readonly retryAfterMs?: number, readonly upstreamCode?: number,
    ) {
        super(message);
        this.name = 'HaloApiError';
        this.status = status;
        this.code = code;
    }
}

const DEFAULT_CONFIG: HaloRuntimeConfig = {
    apiBase: '/music/v1',
    ucBase: '/apis/uc.api.music.5ee.net/v1alpha1',
    publicApiBase: '/apis/api.music.5ee.net/v1alpha1',
    consoleUrl: '/console/tools/music',
    sourceUrl: '/plugins/plugin-ncm/assets/static/folia/source/halo-folia-source.tar.gz',
    repositoryUrl: 'https://github.com/sky121666/halo-plugin-ncm',
    icon: '/plugins/plugin-ncm/assets/static/brand-mark.png',
    version: '1.0.0',
    title: '网抑云',
    subtitle: '',
    defaultHomeTab: 'auto',
    showMyPlaylistsTab: true,
    showLocalTab: true,
    authenticated: false,
    isAdmin: false,
    ownerKey: 'guest',
    aiAvailable: false,
    autoPlayOnEnter: false,
    resumeAcrossPages: true,
    publicSearchAudience: 'ALL',
};

export function hasHaloRuntimeConfig(): boolean {
    if (typeof document === 'undefined') return false;
    return document.getElementById('halo-music-config') !== null;
}

function readStr(val: unknown, fallback: string): string {
    return typeof val === 'string' && val.trim().length > 0 ? val : fallback;
}

function normalizeDefaultHomeTab(val: unknown): HaloRuntimeConfig['defaultHomeTab'] {
    const s = typeof val === 'string' ? val.trim().toLowerCase() : '';
    if (s === 'featured' || s === 'online' || s === 'folia' || s === 'local') return s;
    return 'auto';
}

export function getHaloRuntimeConfig(): HaloRuntimeConfig {
    if (typeof document === 'undefined') return DEFAULT_CONFIG;
    const el = document.getElementById('halo-music-config');
    if (!el || !el.textContent) return DEFAULT_CONFIG;
    try {
        const parsed = JSON.parse(el.textContent) as Partial<HaloRuntimeConfig>;
        return {
            apiBase: readStr(parsed.apiBase, DEFAULT_CONFIG.apiBase),
            ucBase: readStr(parsed.ucBase, DEFAULT_CONFIG.ucBase),
            publicApiBase: readStr(parsed.publicApiBase, DEFAULT_CONFIG.publicApiBase),
            consoleUrl: readStr(parsed.consoleUrl, DEFAULT_CONFIG.consoleUrl),
            sourceUrl: readStr(parsed.sourceUrl, DEFAULT_CONFIG.sourceUrl),
            repositoryUrl: readStr(parsed.repositoryUrl, DEFAULT_CONFIG.repositoryUrl),
            icon: readStr(parsed.icon, DEFAULT_CONFIG.icon),
            version: readStr(parsed.version, DEFAULT_CONFIG.version),
            title: readStr(parsed.title, DEFAULT_CONFIG.title),
            subtitle: typeof parsed.subtitle === 'string' ? parsed.subtitle.trim() : DEFAULT_CONFIG.subtitle,
            defaultHomeTab: normalizeDefaultHomeTab(parsed.defaultHomeTab),
            showMyPlaylistsTab: parsed.showMyPlaylistsTab !== false,
            showLocalTab: parsed.showLocalTab !== false,
            authenticated: parsed.authenticated === true,
            isAdmin: parsed.isAdmin === true,
            ownerKey: readStr(parsed.ownerKey, DEFAULT_CONFIG.ownerKey),
            aiAvailable: parsed.aiAvailable === true,
            autoPlayOnEnter: parsed.autoPlayOnEnter === true,
            resumeAcrossPages: parsed.resumeAcrossPages !== false,
            publicSearchAudience: readStr(parsed.publicSearchAudience, DEFAULT_CONFIG.publicSearchAudience),
        };
    } catch {
        return DEFAULT_CONFIG;
    }
}

function retryAfterMs(header: string | null, seconds: unknown): number | undefined {
    const value = header?.trim() ?? '';
    if (value) {
        const delay = /^\d+$/.test(value) ? Number(value) * 1000 : Date.parse(value) - Date.now();
        if (Number.isSafeInteger(delay) && delay > 0) return delay;
    }
    if (typeof seconds === 'number' && seconds > 0 && Number.isSafeInteger(seconds * 1000)) {
        return seconds * 1000;
    }
    return undefined;
}

export async function haloFetchJson<T>(url: string, init: RequestInit = {}): Promise<T> {
    const method = (init.method ?? 'GET').toUpperCase();
    const headers = new Headers(init.headers);
    headers.set('Accept', 'application/json');
    if (method !== 'GET' && method !== 'HEAD') {
        headers.set('X-Music-Request', '1');
        if (init.body && !headers.has('Content-Type')) {
            headers.set('Content-Type', 'application/json');
        }
    }
    const resp = await fetch(url, {
        ...init,
        method,
        credentials: 'same-origin',
        headers,
    });
    if (init.redirect === 'manual' && (resp.type === 'opaqueredirect' || (resp.status >= 300 && resp.status < 400))) {
        throw new HaloApiError(401, 'auth_required', 'Halo sign-in required');
    }
    const text = await resp.text();
    let payload: unknown = null;
    if (text) {
        try {
            payload = JSON.parse(text);
        } catch {
            if (resp.ok) throw new HaloApiError(resp.status, 'invalid_response', 'Halo did not return JSON');
            payload = { message: text };
        }
    }
    if (!resp.ok) {
        const obj = (payload && typeof payload === 'object' ? payload : {}) as Record<string, unknown>;
        throw new HaloApiError(
            resp.status,
            typeof obj.error === 'string' ? obj.error : (typeof obj.code === 'string' ? obj.code : `HTTP_${resp.status}`),
            typeof obj.message === 'string' ? obj.message : `Request failed (${resp.status})`,
            retryAfterMs(resp.headers.get('Retry-After'), obj.retryAfterSeconds),
            typeof obj.upstreamCode === 'number' && Number.isSafeInteger(obj.upstreamCode) ? obj.upstreamCode : undefined,
        );
    }
    return payload as T;
}

export async function fetchHaloProvidersWithOwner(): Promise<{
    items: HaloProviderDescriptorDto[];
    ownerKey?: string;
}> {
    const cfg = getHaloRuntimeConfig();
    const data = await haloFetchJson<{ items?: HaloProviderDescriptorDto[]; ownerKey?: string }>(`${cfg.apiBase}/providers`, {
        cache: 'no-store',
    });
    return {
        items: Array.isArray(data.items) ? data.items : [],
        ownerKey: typeof data.ownerKey === 'string' && data.ownerKey.trim().length > 0
            ? data.ownerKey.trim()
            : undefined,
    };
}

export async function fetchHaloProviders(): Promise<HaloProviderDescriptorDto[]> {
    const res = await fetchHaloProvidersWithOwner();
    return res.items;
}

export async function fetchHaloFeatured(): Promise<HaloFeaturedPlaylistDto[]> {
    const cfg = getHaloRuntimeConfig();
    const data = await haloFetchJson<{ items?: HaloFeaturedPlaylistDto[] }>(`${cfg.apiBase}/featured`);
    return Array.isArray(data.items) ? data.items : [];
}
