// AGPL-3.0 · Three-tier client-side cache, store & queue privacy partition for Halo /music
//
// Tier 1 · Owner Scope (`owner::<ownerSafe>`):
//   User-owned artifacts that survive single-provider bind/unbind (`last_song`, `last_queue`,
//   `last_theme`, `last_dual_theme`, `dual_theme_*`, `lyricSeg_*`, `lyric_*_state`,
//   `local_collection_cover_playlist:*`, plus FoliaPlaylistsDB, FoliaSongNotesDB, and personal
//   localStorage keys).
// Tier 2 · Provider-Binding Ephemeral Scope (`prov::<ownerSafe>::<pid>::<bindingId>::<epoch>::<serverId>`):
//   Provider-specific caches purged surgically when that single provider is unbound/rebound,
//   or purged across all providers for `prevOwner` on Halo account switch / logout.
// Tier 3 · Device Scope (unscoped physical media):
//   Local filesystem handles, scanned local tracks, `cover_local_*`, album/folder local covers,
//   and acoustic analysis caches shared across sessions on this device.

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

export type HaloCacheKeyTier =
    | { tier: 'device' }
    | { tier: 'owner' }
    | { tier: 'provider'; providerId: string | null };

export interface HaloScopeDescriptorLike {
    id: string;
    enabled?: boolean;
    playbackSurface?: string;
    effective?: {
        ownerKey?: string;
        bindingId?: string | null;
        authzEpoch?: number;
        serverId?: string | null;
    };
}

const HALO_SCOPE_PREFIX = 'halo::';
const SCOPE_SEP = '::key::';

const DEVICE_EXACT_KEYS = new Set([
    'local_music',
    'local_dir_handles',
    'local_library_entities',
    'local_library_assignments',
    'local_cover_assets',
]);

const DEVICE_PREFIXES = [
    'local_snapshot_',
    'cover_local_',
    'cover_local:',
    'audio_local_',
    'audio_local:',
    'replayGain_local:',
    'audioLevel_local:',
    'local_collection_cover_album:',
    'local_collection_cover_folder:',
];

const OWNER_EXACT_KEYS = new Set([
    'last_song',
    'last_queue',
    'last_theme',
    'last_dual_theme',
]);

const OWNER_PREFIXES = [
    'dual_theme_',
    'lyricSeg_',
    'local_collection_cover_playlist:',
];

const PROVIDER_GENERIC_PREFIXES = [
    'online_provider_',
    'user_',
    'playlist_tracks_',
    'playlist_detail_',
    'lyric_',
    'audio_',
    'cover_',
    'replayGain_',
    'audioLevel_',
];

const OWNER_LOCAL_STORAGE_KEYS = new Set([
    'folia_scratchpad_entries',
    'folia_recent_plays',
    'folia_search_history_v1',
    'folia_explore_memory',
    'halo_music_config_pending_v1',
]);

const ONLINE_RESOURCE_KEY_RE = /^(?:lyric|audio|cover|cover_v2|replayGain|audioLevel)_online:([^:]+):/;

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

export function normalizeOwnerKey(ownerKey: string | null | undefined): string {
    return (ownerKey || 'guest').trim() || 'guest';
}

export function encodeOwnerKey(ownerKey: string = currentScope.ownerKey): string {
    return encodeURIComponent(normalizeOwnerKey(ownerKey));
}

function buildProviderPartsFingerprint(scope: HaloPrivacySnapshot): string {
    return Object.keys(scope.providers)
        .sort()
        .map(pid => {
            const p = scope.providers[pid];
            return `${pid}=${p.bindingId ?? '-'}:${p.authzEpoch}:${p.serverId ?? '-'}`;
        })
        .join('|') || 'none';
}

/** Deterministic fingerprint of current user + sorted enabled audio provider binding/epoch tuples. */
export function buildScopeTag(scope: HaloPrivacySnapshot = currentScope): string {
    const ownerSafe = encodeOwnerKey(scope.ownerKey);
    return `${ownerSafe}__${encodeURIComponent(buildProviderPartsFingerprint(scope))}`;
}

/** Filters enabled audio providers matching mini-player & entry.ts so scope tags stay identical. */
export function filterEnabledAudioProviders<T extends HaloScopeDescriptorLike>(items: readonly T[]): T[] {
    return items.filter(p => p.enabled !== false && (!p.playbackSurface || p.playbackSurface === 'audio'));
}

/** Resolves effective ownerKey from descriptors, falling back to SSR ownerKey when descriptors omit owner. */
export function resolveOwnerKeyFromDescriptors(
    items: readonly HaloScopeDescriptorLike[],
    fallbackOwnerKey = 'guest',
): string {
    const active = filterEnabledAudioProviders(items);
    const hasAnyDescriptorOwner = active.some(
        d => typeof d.effective?.ownerKey === 'string' && d.effective.ownerKey.trim().length > 0,
    );
    let ownerKey = hasAnyDescriptorOwner ? 'guest' : normalizeOwnerKey(fallbackOwnerKey);
    for (const d of active) {
        const candidate = d.effective?.ownerKey?.trim();
        if (candidate && candidate !== 'guest') {
            ownerKey = candidate;
            break;
        }
    }
    return ownerKey;
}

/** Computes canonical cross-page scope tag directly from `/music/v1/providers` response items. */
export function buildScopeTagFromDescriptors(
    items: readonly HaloScopeDescriptorLike[],
    fallbackOwnerKey = 'guest',
): string {
    const active = filterEnabledAudioProviders(items);
    const providers: Record<string, ProviderBindingEpoch> = {};
    for (const d of active) {
        providers[d.id] = {
            bindingId: d.effective?.bindingId ?? null,
            authzEpoch: typeof d.effective?.authzEpoch === 'number' ? d.effective.authzEpoch : 0,
            serverId: d.effective?.serverId ?? null,
        };
    }
    return buildScopeTag({
        ownerKey: resolveOwnerKeyFromDescriptors(active, fallbackOwnerKey),
        providers,
        generation: 0,
    });
}

/** Tier 1 · Owner scope tag (`owner::<ownerSafe>`). Survives single-provider bind/unbind. */
export function buildOwnerScopeTag(scope: HaloPrivacySnapshot = currentScope): string {
    return `owner::${encodeOwnerKey(scope.ownerKey)}`;
}

/** Tier 2 · Per-provider binding ephemeral scope tag. */
export function buildProviderScopeTag(
    providerId: string,
    scope: HaloPrivacySnapshot = currentScope,
): string {
    const ownerSafe = encodeOwnerKey(scope.ownerKey);
    const pidSafe = encodeURIComponent(providerId);
    const p = scope.providers[providerId];
    const bindingSafe = encodeURIComponent(p?.bindingId ?? '-');
    const epoch = typeof p?.authzEpoch === 'number' ? p.authzEpoch : 0;
    const serverSafe = encodeURIComponent(p?.serverId ?? '-');
    return `prov::${ownerSafe}::${pidSafe}::${bindingSafe}::${epoch}::${serverSafe}`;
}

/** Tier 2 · Fallback tag for legacy provider-less private keys (`user_*`, `playlist_tracks_*`, etc.). */
export function buildSharedProviderScopeTag(scope: HaloPrivacySnapshot = currentScope): string {
    const ownerSafe = encodeOwnerKey(scope.ownerKey);
    return `prov::${ownerSafe}::_shared::${encodeURIComponent(buildProviderPartsFingerprint(scope))}::0::-`;
}

/** Primary-key prefix for surgical Tier-2 purge (either one provider or all providers of an owner). */
export function buildProviderPurgePrefix(ownerKey: string, providerId?: string): string {
    const ownerSafe = encodeOwnerKey(ownerKey);
    if (providerId) {
        return `${HALO_SCOPE_PREFIX}prov::${ownerSafe}::${encodeURIComponent(providerId)}::`;
    }
    return `${HALO_SCOPE_PREFIX}prov::${ownerSafe}::`;
}

/** Extract providerId from a structural online cache key without hardcoding any provider names. */
export function extractProviderIdFromCacheKey(
    rawKey: string,
    knownProviderIds: readonly string[] = Object.keys(currentScope.providers),
): string | null {
    if (rawKey.startsWith('online_provider_')) {
        const ordered = knownProviderIds.slice().sort((a, b) => b.length - a.length);
        for (const pid of ordered) {
            if (pid && rawKey.startsWith(`online_provider_${pid}_`)) {
                return pid;
            }
        }
        const m = /^online_provider_([^_]+)_/.exec(rawKey);
        return m ? m[1] : null;
    }
    const resMatch = ONLINE_RESOURCE_KEY_RE.exec(rawKey);
    return resMatch ? resMatch[1] : null;
}

/** Classify a logical KineticPlayerDB cache key into Tier 1 (owner), Tier 2 (provider), or Tier 3 (device). */
export function classifyCacheKeyTier(
    rawKey: string,
    scope: HaloPrivacySnapshot = currentScope,
): HaloCacheKeyTier {
    if (OWNER_EXACT_KEYS.has(rawKey) || OWNER_PREFIXES.some(prefix => rawKey.startsWith(prefix))) {
        return { tier: 'owner' };
    }
    // Manual lyric offsets / imported lyrics / online override state survive single-provider unbind.
    if (rawKey.startsWith('lyric_') && rawKey.endsWith('_state')) {
        return { tier: 'owner' };
    }
    if (
        DEVICE_EXACT_KEYS.has(rawKey)
        || DEVICE_PREFIXES.some(prefix => rawKey.startsWith(prefix))
        || rawKey.startsWith('lyric_local:')
        || rawKey.startsWith('lyric_local_')
    ) {
        return { tier: 'device' };
    }
    if (PROVIDER_GENERIC_PREFIXES.some(prefix => rawKey.startsWith(prefix))) {
        return {
            tier: 'provider',
            providerId: extractProviderIdFromCacheKey(rawKey, Object.keys(scope.providers)),
        };
    }
    return { tier: 'device' };
}

export function setActivePrivacyScope(
    ownerKey: string,
    providers: Record<string, ProviderBindingEpoch>,
): { changed: boolean; prev: HaloPrivacySnapshot; next: HaloPrivacySnapshot } {
    const normalizedOwner = normalizeOwnerKey(ownerKey);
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

/** Resolve Tier-1 owner-partitioned IndexedDB name (`baseName` for guest, `baseName::<ownerSafe>` for logged-in). */
export function getScopedDatabaseName(
    baseName: string,
    ownerKey: string = currentScope.ownerKey,
): string {
    if (!haloRuntimeEnabled) return baseName;
    const normalized = normalizeOwnerKey(ownerKey);
    if (normalized === 'guest') return baseName;
    return `${baseName}::${encodeURIComponent(normalized)}`;
}

/** Return the encoded owner for a Tier-1 localStorage key, or null for a device-local key. */
export function getScopedLocalStorageOwner(
    baseKey: string,
    ownerKey: string = currentScope.ownerKey,
): string | null {
    if (!haloRuntimeEnabled || !OWNER_LOCAL_STORAGE_KEYS.has(baseKey)) return null;
    const normalized = normalizeOwnerKey(ownerKey);
    return normalized === 'guest' ? null : encodeURIComponent(normalized);
}

/** Resolve Tier-1 owner-partitioned localStorage key (`baseKey` for guest, `baseKey::<ownerSafe>` for logged-in). */
export function getScopedLocalStorageKey(
    baseKey: string,
    ownerKey: string = currentScope.ownerKey,
): string {
    const owner = getScopedLocalStorageOwner(baseKey, ownerKey);
    return owner === null ? baseKey : `${baseKey}::${owner}`;
}

export function isScopedCacheKey(rawKey: string, scope: HaloPrivacySnapshot = currentScope): boolean {
    if (!haloRuntimeEnabled) return false;
    if (rawKey.startsWith(HALO_SCOPE_PREFIX)) return false;
    return classifyCacheKeyTier(rawKey, scope).tier !== 'device';
}

/** Prefix Tier-1 / Tier-2 keys with their respective Halo scope tag; Tier-3 device keys stay unscoped. */
export function toScopedCacheKey(rawKey: string, scope: HaloPrivacySnapshot = currentScope): string {
    if (!haloRuntimeEnabled || rawKey.startsWith(HALO_SCOPE_PREFIX)) return rawKey;
    const cls = classifyCacheKeyTier(rawKey, scope);
    if (cls.tier === 'device') return rawKey;
    if (cls.tier === 'owner') {
        return `${HALO_SCOPE_PREFIX}${buildOwnerScopeTag(scope)}${SCOPE_SEP}${rawKey}`;
    }
    const tag = cls.providerId !== null
        ? buildProviderScopeTag(cls.providerId, scope)
        : buildSharedProviderScopeTag(scope);
    return `${HALO_SCOPE_PREFIX}${tag}${SCOPE_SEP}${rawKey}`;
}

/**
 * Pure snapshot-based unwrapper usable from both main thread and Web Workers (`cacheUsage.worker.ts`).
 * Returns `null` for entries owned by another Halo user, rotated bindingId, old authzEpoch, or bare private keys.
 */
export function unwrapScopedCacheKeyForSnapshot(
    storedKey: string,
    scope: HaloPrivacySnapshot,
): string | null {
    if (storedKey.startsWith(HALO_SCOPE_PREFIX)) {
        const sepIdx = storedKey.indexOf(SCOPE_SEP, HALO_SCOPE_PREFIX.length);
        if (sepIdx < 0) return null;
        const tag = storedKey.slice(HALO_SCOPE_PREFIX.length, sepIdx);
        const logical = storedKey.slice(sepIdx + SCOPE_SEP.length);
        const cls = classifyCacheKeyTier(logical, scope);
        if (cls.tier === 'owner') {
            return tag === buildOwnerScopeTag(scope) ? logical : null;
        }
        if (cls.tier === 'provider') {
            const expectedTag = cls.providerId !== null
                ? buildProviderScopeTag(cls.providerId, scope)
                : buildSharedProviderScopeTag(scope);
            return tag === expectedTag ? logical : null;
        }
        return null;
    }
    // Reject bare legacy private keys while Halo privacy isolation is active.
    return classifyCacheKeyTier(storedKey, scope).tier === 'device' ? storedKey : null;
}

/** Extract logical key portion from any stored key (even for a revoked scope), used for OPFS cover cleanup. */
export function extractLogicalCacheKeyUnsafe(storedKey: string): string {
    if (!storedKey.startsWith(HALO_SCOPE_PREFIX)) return storedKey;
    const sepIdx = storedKey.indexOf(SCOPE_SEP, HALO_SCOPE_PREFIX.length);
    return sepIdx < 0 ? storedKey : storedKey.slice(sepIdx + SCOPE_SEP.length);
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
    return unwrapScopedCacheKeyForSnapshot(storedKey, scope);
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
