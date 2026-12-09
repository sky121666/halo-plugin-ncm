// AGPL-3.0 · Cross-tab immediate audio/cache revocation on logout, unbind, or account switch (#11)

import { appDatabase } from '../services/appDatabase';
import { removeCoverAsset } from '../services/binaryAssetStore';
import { usePlaybackStore } from '../stores/usePlaybackStore';
import { setStatusMessage } from '../stores/useStatusMessageStore';
import { PlayerState } from '../types';
import {
    buildProviderPurgePrefix,
    buildScopeTag,
    extractLogicalCacheKeyUnsafe,
    type HaloPrivacySnapshot,
} from './haloPrivacyScope';

export const AUTH_CHANGE_CHANNEL = 'halo-music-auth-change-v1';
export const AUTH_CHANGE_STORAGE = 'halo_music_auth_change_v1';
const SHARED_SESSION_KEY = 'halo_music_shared_playback_v1';
const LEGACY_SESSION_KEY = 'halo_music_mini_state_v1';

export type AuthChangeAction = 'bound' | 'unbound' | 'rebind' | 'logout';

export interface AuthChangeEvent {
    kind: 'auth-change';
    providerId?: string;
    action: AuthChangeAction;
    tabId: string;
    at: number;
}

const localTabId = `folia:${typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`}`;

const trackedBlobUrls = new Set<string>();
const activeControllers = new Set<AbortController>();
let broadcastInstalled = false;

export function trackHaloBlobUrl(url: string | null | undefined): void {
    if (url && url.startsWith('blob:')) {
        trackedBlobUrls.add(url);
    }
}

export function registerScopedAbortController(controller: AbortController): () => void {
    activeControllers.add(controller);
    return () => { activeControllers.delete(controller); };
}

export function broadcastHaloAuthChange(action: AuthChangeAction, providerId?: string): void {
    if (typeof window === 'undefined') return;
    const now = Date.now();
    const payload: AuthChangeEvent & { ts: number } = {
        kind: 'auth-change',
        providerId,
        action,
        tabId: localTabId,
        at: now,
        ts: now,
    };
    try {
        if (typeof BroadcastChannel !== 'undefined') {
            const ch = new BroadcastChannel(AUTH_CHANGE_CHANNEL);
            ch.postMessage(payload);
            ch.close();
        }
    } catch {
        // ignore
    }
    try {
        window.localStorage.setItem(AUTH_CHANGE_STORAGE, JSON.stringify(payload));
    } catch {
        // ignore
    }
}

function stopAndStripAllAudioElements(): void {
    if (typeof document === 'undefined') return;
    document.querySelectorAll('audio').forEach(el => {
        try {
            el.pause();
            const src = el.currentSrc || el.getAttribute('src') || '';
            if (src.startsWith('blob:')) {
                try { URL.revokeObjectURL(src); } catch { /* ignore */ }
            }
            el.removeAttribute('src');
            el.load();
        } catch {
            // ignore
        }
    });
}

function revokeAllTrackedBlobs(): void {
    trackedBlobUrls.forEach(url => {
        try { URL.revokeObjectURL(url); } catch { /* ignore */ }
    });
    trackedBlobUrls.clear();
}

function abortAllScopedRequests(): void {
    activeControllers.forEach(ctrl => {
        try { ctrl.abort(); } catch { /* ignore */ }
    });
    activeControllers.clear();
}

const HALO_CACHE_TABLES = ['api_cache', 'user_cache', 'media_cache', 'metadata_cache'] as const;

/** Delete IndexedDB cache entries matching any of `prefixes` and clean matching OPFS cover binaries. */
export async function purgeIndexedDbCacheByPrefixes(prefixes: readonly string[]): Promise<number> {
    const valid = prefixes.filter(Boolean);
    if (valid.length === 0) return 0;
    const removedCoverKeys: string[] = [];
    let removedCount = 0;
    try {
        const existingTables = HALO_CACHE_TABLES.filter(name => appDatabase.tables.some(t => t.name === name));
        if (existingTables.length === 0) return 0;
        await appDatabase.transaction('rw', existingTables, async () => {
            for (const tableName of existingTables) {
                const table = appDatabase.table(tableName);
                const keys = (await table.toCollection().primaryKeys())
                    .map(String)
                    .filter(k => valid.some(prefix => k.startsWith(prefix)));
                if (keys.length > 0) {
                    removedCount += keys.length;
                    if (tableName === 'media_cache') {
                        for (const rawKey of keys) {
                            if (extractLogicalCacheKeyUnsafe(rawKey).startsWith('cover_')) {
                                removedCoverKeys.push(rawKey);
                            }
                        }
                    }
                    await table.bulkDelete(keys);
                }
            }
        });
    } catch {
        // non-fatal cleanup error in private/restricted browsers
    }
    if (removedCoverKeys.length > 0) {
        await Promise.all(removedCoverKeys.map(rawKey => removeCoverAsset(rawKey).catch(() => undefined)));
    }
    return removedCount;
}

/** Surgically purge ONLY Tier-2 cache entries (`prov::<ownerSafe>::<pid>::*`) for one revoked provider. */
export async function purgeProviderIndexedDbCache(ownerKey: string, providerId: string): Promise<number> {
    if (!providerId) return 0;
    return purgeIndexedDbCacheByPrefixes([
        buildProviderPurgePrefix(ownerKey, providerId),
        buildProviderPurgePrefix(ownerKey, '_shared'),
    ]);
}

/** Purge ALL Tier-2 ephemeral provider caches for `ownerKey`, leaving Tier-1 owner artifacts intact. */
export async function purgeOwnerEphemeralIndexedDbCache(
    ownerKey: string,
    legacyScopeTag?: string,
): Promise<number> {
    const prefixes = [buildProviderPurgePrefix(ownerKey)];
    if (legacyScopeTag) {
        prefixes.push(`halo::${legacyScopeTag}::key::`);
    }
    return purgeIndexedDbCacheByPrefixes(prefixes);
}

/** Delete IndexedDB cache entries belonging to a specific legacy monolithic scope prefix asynchronously. */
export async function purgeScopeIndexedDbCache(revokedScopeTag: string): Promise<void> {
    if (!revokedScopeTag) return;
    await purgeIndexedDbCacheByPrefixes([`halo::${revokedScopeTag}::key::`]);
}

export function clearRevokedPlaybackState(options: {
    revokedProviders?: Set<string>;
    fullReset: boolean;
    prevScope?: HaloPrivacySnapshot;
    notice?: string;
}): void {
    const { revokedProviders, fullReset, prevScope, notice } = options;

    abortAllScopedRequests();

    const pb = usePlaybackStore.getState();
    const curProvider = pb.currentSong?.sourceRef?.kind === 'online'
        ? String(pb.currentSong.sourceRef.providerId)
        : null;
    const currentAffected = fullReset
        || (curProvider !== null && (revokedProviders?.has(curProvider) ?? false));

    if (currentAffected || fullReset) {
        stopAndStripAllAudioElements();
        if (pb.audioSrc?.startsWith('blob:')) {
            try { URL.revokeObjectURL(pb.audioSrc); } catch { /* ignore */ }
        }
        revokeAllTrackedBlobs();
        try { window.__HALO_MUSIC_AUDIO_LOCK__?.release(); } catch { /* ignore */ }
    }

    if (fullReset) {
        usePlaybackStore.setState({
            currentSong: null,
            audioSrc: null,
            lyrics: null,
            cachedCoverUrl: null,
            duration: 0,
            playerState: PlayerState.IDLE,
            isLoadingToPlay: false,
            playQueue: [],
            isFmMode: false,
        });
    } else if (revokedProviders && revokedProviders.size > 0) {
        const filteredQueue = pb.playQueue.filter(song => (
            song.sourceRef?.kind !== 'online' || !revokedProviders.has(String(song.sourceRef.providerId))
        ));
        if (currentAffected) {
            usePlaybackStore.setState({
                currentSong: null,
                audioSrc: null,
                lyrics: null,
                cachedCoverUrl: null,
                duration: 0,
                playerState: PlayerState.IDLE,
                isLoadingToPlay: false,
                playQueue: filteredQueue,
                isFmMode: false,
            });
        } else if (filteredQueue.length !== pb.playQueue.length) {
            usePlaybackStore.setState({ playQueue: filteredQueue });
        }
    }

    // Clear shared same-tab session resume snapshot so revoked private URLs/tracks never reload
    try {
        window.sessionStorage.removeItem(SHARED_SESSION_KEY);
        window.sessionStorage.removeItem(LEGACY_SESSION_KEY);
    } catch {
        // ignore
    }

    if (prevScope) {
        if (fullReset) {
            void purgeOwnerEphemeralIndexedDbCache(prevScope.ownerKey, buildScopeTag(prevScope));
        } else if (revokedProviders && revokedProviders.size > 0) {
            const prefixes = [
                ...Array.from(revokedProviders).map(pid => buildProviderPurgePrefix(prevScope.ownerKey, pid)),
                buildProviderPurgePrefix(prevScope.ownerKey, '_shared'),
            ];
            void purgeIndexedDbCacheByPrefixes(prefixes);
        }
    }

    if (notice && (currentAffected || fullReset)) {
        try {
            setStatusMessage({ type: 'info', text: notice });
        } catch {
            // ignore
        }
    }
}

export function diffRevokedProviders(
    prev: HaloPrivacySnapshot,
    next: HaloPrivacySnapshot,
): { ownerChanged: boolean; revoked: Set<string> } {
    const ownerChanged = prev.ownerKey !== next.ownerKey;
    const revoked = new Set<string>();
    const allIds = new Set([...Object.keys(prev.providers), ...Object.keys(next.providers)]);
    for (const pid of allIds) {
        const a = prev.providers[pid];
        const b = next.providers[pid];
        if (!a) continue;
        const wasBound = a.bindingId !== null;
        const nowBound = Boolean(b && b.bindingId !== null);
        if (wasBound && (!nowBound || b!.bindingId !== a.bindingId || b!.authzEpoch !== a.authzEpoch || b!.serverId !== a.serverId)) {
            revoked.add(pid);
        }
    }
    return { ownerChanged, revoked };
}

export function installHaloCrossTabAuthWatch(onRemoteChange: (ev: AuthChangeEvent) => void): void {
    if (broadcastInstalled || typeof window === 'undefined') return;
    broadcastInstalled = true;

    const handleRaw = (raw: unknown) => {
        if (!raw || typeof raw !== 'object') return;
        const ev = raw as Partial<AuthChangeEvent> & { ts?: number };
        if (ev.kind !== 'auth-change' || !ev.action) return;
        if (ev.tabId && ev.tabId === localTabId) return;
        onRemoteChange({
            kind: 'auth-change',
            providerId: typeof ev.providerId === 'string' ? ev.providerId : undefined,
            action: ev.action,
            tabId: typeof ev.tabId === 'string' ? ev.tabId : 'external',
            at: typeof ev.at === 'number' ? ev.at : (typeof ev.ts === 'number' ? ev.ts : Date.now()),
        });
    };

    try {
        if (typeof BroadcastChannel !== 'undefined') {
            const ch = new BroadcastChannel(AUTH_CHANGE_CHANNEL);
            ch.addEventListener('message', msg => handleRaw(msg.data));
            window.addEventListener('pagehide', () => {
                try { ch.close(); } catch { /* ignore */ }
            }, { once: true });
        }
    } catch {
        // ignore
    }

    window.addEventListener('storage', ev => {
        if (ev.key === AUTH_CHANGE_STORAGE && ev.newValue) {
            try { handleRaw(JSON.parse(ev.newValue)); } catch { /* ignore */ }
        }
    });
}
