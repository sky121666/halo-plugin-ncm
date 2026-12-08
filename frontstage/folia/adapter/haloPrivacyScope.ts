// AGPL-3.0 · Strict client-side cache & queue privacy partition per Halo owner + bindingId + authzEpoch

export interface ProviderBindingEpoch {
    bindingId: string | null;
    authzEpoch: number;
    serverId: string | null;
}

export interface HaloPrivacySnapshot {
    ownerKey: string; // Halo username or 'guest'
    providers: Record<string, ProviderBindingEpoch>;
    generation: number;
}

const HALO_SCOPE_PREFIX = 'halo::';
const SCOPE_SEP = '::key::';

const PRIVATE_EXACT_KEYS = new Set(['last_song', 'last_queue', 'last_theme']);
const PRIVATE_PREFIXES = [
    'lyric_',
    'audio_',
    'cover_',
    'online_provider_',
    'playlist_tracks_',
    'playlist_detail_',
    'user_',
    'replayGain_',
    'audioLevel_',
];

let haloRuntimeEnabled = false;
let currentScope: HaloPrivacySnapshot = {
    ownerKey: 'guest',
    providers: {},
    generation: 0,
};
const listeners = new Set<(next: HaloPrivacySnapshot, prev: HaloPrivacySnapshot) => void>();

export function enableHaloPrivacyScope(enabled = true): void {
    haloRuntimeEnabled = enabled;
}

export function isHaloPrivacyScopeEnabled(): boolean {
    return haloRuntimeEnabled;
}

export function getActivePrivacyScope(): HaloPrivacySnapshot {
    return currentScope;
}

/** Deterministic fingerprint of current user + sorted provider binding/epoch tuples. */
export function buildScopeTag(scope: HaloPrivacySnapshot = currentScope): string {
    const providerParts = Object.keys(scope.providers)
        .sort()
        .map(pid => {
            const p = scope.providers[pid];
            return `${pid}=${p.bindingId ?? '-'}:${p.authzEpoch}:${p.serverId ?? '-'}`;
        })
        .join('|');
    const ownerSafe = encodeURIComponent(scope.ownerKey || 'guest');
    return `${ownerSafe}__${encodeURIComponent(providerParts || 'none')}`;
}

export function setActivePrivacyScope(
    ownerKey: string,
    providers: Record<string, ProviderBindingEpoch>,
): { changed: boolean; prev: HaloPrivacySnapshot; next: HaloPrivacySnapshot } {
    const normalizedOwner = (ownerKey || 'guest').trim() || 'guest';
    const nextCandidate: HaloPrivacySnapshot = {
        ownerKey: normalizedOwner,
        providers: { ...providers },
        generation: currentScope.generation,
    };
    const prevTag = buildScopeTag(currentScope);
    const nextTag = buildScopeTag(nextCandidate);
    if (prevTag === nextTag) {
        return { changed: false, prev: currentScope, next: currentScope };
    }
    const prev = currentScope;
    const next: HaloPrivacySnapshot = {
        ...nextCandidate,
        generation: prev.generation + 1,
    };
    currentScope = next;
    listeners.forEach(fn => {
        try {
            fn(next, prev);
        } catch {
            // isolate subscriber failure
        }
    });
    return { changed: true, prev, next };
}

export function subscribePrivacyScope(
    listener: (next: HaloPrivacySnapshot, prev: HaloPrivacySnapshot) => void,
): () => void {
    listeners.add(listener);
    return () => listeners.delete(listener);
}

export function isScopedCacheKey(rawKey: string): boolean {
    if (!haloRuntimeEnabled) return false;
    if (rawKey.startsWith(HALO_SCOPE_PREFIX)) return false;
    if (PRIVATE_EXACT_KEYS.has(rawKey)) return true;
    return PRIVATE_PREFIXES.some(prefix => rawKey.startsWith(prefix));
}

/** Prefix private cache keys with active Halo owner + binding + epoch so another user can never read them. */
export function toScopedCacheKey(rawKey: string, scope: HaloPrivacySnapshot = currentScope): string {
    if (!isScopedCacheKey(rawKey)) return rawKey;
    return `${HALO_SCOPE_PREFIX}${buildScopeTag(scope)}${SCOPE_SEP}${rawKey}`;
}

/**
 * Unwrap a stored primary key only if it belongs to `scope`.
 * Returns `null` for entries owned by a different Halo user, old bindingId, or old authzEpoch!
 * Unscoped legacy keys (`lyric_online:...`) are rejected while Halo scope is enabled to prevent cross-user leakage.
 */
export function unwrapScopedCacheKey(
    storedKey: string,
    scope: HaloPrivacySnapshot = currentScope,
): string | null {
    if (!haloRuntimeEnabled) return storedKey;
    const expectedPrefix = `${HALO_SCOPE_PREFIX}${buildScopeTag(scope)}${SCOPE_SEP}`;
    if (storedKey.startsWith(expectedPrefix)) {
        return storedKey.slice(expectedPrefix.length);
    }
    if (storedKey.startsWith(HALO_SCOPE_PREFIX)) {
        return null; // owned by another user / rotated binding / old authzEpoch
    }
    // Reject bare private keys when Halo isolation is active
    if (PRIVATE_EXACT_KEYS.has(storedKey) || PRIVATE_PREFIXES.some(p => storedKey.startsWith(p))) {
        return null;
    }
    return storedKey;
}

export interface ScopedQueueEnvelope<T> {
    scopeTag: string;
    ownerKey: string;
    savedAt: number;
    items: T[];
    activeIndex: number;
    positionSec: number;
}

export function wrapQueueForCurrentScope<T>(
    items: T[],
    activeIndex: number,
    positionSec: number,
    scope: HaloPrivacySnapshot = currentScope,
): ScopedQueueEnvelope<T> {
    return {
        scopeTag: buildScopeTag(scope),
        ownerKey: scope.ownerKey,
        savedAt: Date.now(),
        items: items.slice(),
        activeIndex,
        positionSec,
    };
}

/** Returns null if the persisted queue belongs to a different Halo user, binding, or revoked authzEpoch. */
export function restoreQueueIfScopeMatches<T>(
    envelope: unknown,
    scope: HaloPrivacySnapshot = currentScope,
): ScopedQueueEnvelope<T> | null {
    if (!envelope || typeof envelope !== 'object') return null;
    const candidate = envelope as Partial<ScopedQueueEnvelope<T>>;
    if (typeof candidate.scopeTag !== 'string' || !Array.isArray(candidate.items)) return null;
    if (candidate.scopeTag !== buildScopeTag(scope)) return null;
    return candidate as ScopedQueueEnvelope<T>;
}

/** Throws if Halo user identity / binding / authzEpoch changed while a batch export (e.g. collectOnlineLyrics) ran. */
export function assertExportScopeStable(capturedGeneration: number, capturedTag: string): void {
    if (!haloRuntimeEnabled) return;
    if (currentScope.generation !== capturedGeneration || buildScopeTag(currentScope) !== capturedTag) {
        throw new Error('HALO_SCOPE_CHANGED: Batch lyric export aborted because the active account session changed');
    }
}

export function resetHaloPrivacyScopeForTests(): void {
    haloRuntimeEnabled = false;
    currentScope = { ownerKey: 'guest', providers: {}, generation: 0 };
    listeners.clear();
}
