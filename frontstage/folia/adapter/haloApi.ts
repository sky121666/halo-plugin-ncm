// AGPL-3.0 · Same-origin typed HTTP client for Halo multi-provider music endpoints

export interface HaloRuntimeConfig {
    apiBase: string;
    ucBase: string;
    publicApiBase: string;
    title: string;
}

export interface HaloProviderDescriptorDto {
    id: string;
    displayName: string;
    badge: { glyph: string; color: string };
    order: number;
    enabled: boolean;
    playbackSurface: string;
    accessModel: string;
    serverModel: string;
    capabilities: string[];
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
        canWrite: boolean;
        ownerKey?: string;
        bindingId?: string | null;
        authzEpoch?: number;
        serverId?: string | null;
    };
}

export class HaloApiError extends Error {
    readonly status: number;
    readonly code: string;

    constructor(status: number, code: string, message: string) {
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
    title: '音乐',
};

export function hasHaloRuntimeConfig(): boolean {
    if (typeof document === 'undefined') return false;
    return document.getElementById('halo-music-config') !== null;
}

export function getHaloRuntimeConfig(): HaloRuntimeConfig {
    if (typeof document === 'undefined') return DEFAULT_CONFIG;
    const el = document.getElementById('halo-music-config');
    if (!el || !el.textContent) return DEFAULT_CONFIG;
    try {
        const parsed = JSON.parse(el.textContent) as Partial<HaloRuntimeConfig>;
        return {
            apiBase: typeof parsed.apiBase === 'string' && parsed.apiBase ? parsed.apiBase : DEFAULT_CONFIG.apiBase,
            ucBase: typeof parsed.ucBase === 'string' && parsed.ucBase ? parsed.ucBase : DEFAULT_CONFIG.ucBase,
            publicApiBase: typeof parsed.publicApiBase === 'string' && parsed.publicApiBase
                ? parsed.publicApiBase : DEFAULT_CONFIG.publicApiBase,
            title: typeof parsed.title === 'string' && parsed.title ? parsed.title : DEFAULT_CONFIG.title,
        };
    } catch {
        return DEFAULT_CONFIG;
    }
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
    const text = await resp.text();
    let payload: unknown = null;
    if (text) {
        try {
            payload = JSON.parse(text);
        } catch {
            payload = { message: text };
        }
    }
    if (!resp.ok) {
        const obj = (payload && typeof payload === 'object' ? payload : {}) as Record<string, unknown>;
        throw new HaloApiError(
            resp.status,
            typeof obj.error === 'string' ? obj.error : (typeof obj.code === 'string' ? obj.code : `HTTP_${resp.status}`),
            typeof obj.message === 'string' ? obj.message : `Request failed (${resp.status})`,
        );
    }
    return payload as T;
}

export async function fetchHaloProviders(): Promise<HaloProviderDescriptorDto[]> {
    const cfg = getHaloRuntimeConfig();
    const data = await haloFetchJson<{ items?: HaloProviderDescriptorDto[] }>(`${cfg.apiBase}/providers`);
    return Array.isArray(data.items) ? data.items : [];
}
