import { appDatabase } from '../services/appDatabase';
import { configApi, ConfigRequestError } from './haloConfigApi';
import { haloSessionChanges } from './haloFoliaBinding';

export type HaloLyricScope = { key: string; signal: AbortSignal };
export const lyricOwnerChanges = new EventTarget();
let scope: HaloLyricScope | null = null;
let lifetime = new AbortController();
let pending: { controller: AbortController; result: Promise<HaloLyricScope | null> } | undefined;
const guestSlot = 'ncm:folia:lyric-guest';
let guestKey: string | undefined;

// A confirmed guest may revisit their imports in this tab. Once a Halo user signs in,
// a later guest cannot inherit that anonymous session.
function ownerKey(profile: string | null) {
    if (profile === 'guest') {
        if (!guestKey) {
            let stored: string | null = null;
            try { stored = sessionStorage.getItem(guestSlot); } catch { /* memory-only guest */ }
            const bytes = crypto.getRandomValues(new Uint8Array(16));
            guestKey = stored && /^guest-[a-f0-9]{32}$/.test(stored)
                ? stored : 'guest-' + Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
            try { sessionStorage.setItem(guestSlot, guestKey); } catch { /* memory-only guest */ }
        }
        return guestKey;
    }
    if (profile) {
        guestKey = undefined;
        try { sessionStorage.removeItem(guestSlot); } catch { /* memory-only guest */ }
    }
    return profile;
}

function adopt(key: string | null) {
    if ((scope?.key ?? null) === key) return scope;
    const previous = scope;
    lifetime.abort();
    lifetime = new AbortController();
    scope = key ? { key, signal: lifetime.signal } : null;
    if (previous) lyricOwnerChanges.dispatchEvent(new Event('change'));
    return scope;
}

// An authoritative profile read also covers Halo users who have no music binding.
export function observeLyricProfile(profile: string | null) {
    const key = ownerKey(profile);
    if (scope?.key === key) return;
    pending?.controller.abort();
    pending = undefined;
    adopt(key);
}

haloSessionChanges.addEventListener('identitychange', () => observeLyricProfile(null));

function refresh() {
    if (pending) return pending.result;
    const controller = new AbortController();
    const result = configApi.mine(controller.signal)
        .then(viewer => viewer.profileKey)
        .catch((error: unknown) => error instanceof ConfigRequestError && error.status === 401 ? 'guest' : null)
        .then(profile => controller.signal.aborted ? scope : adopt(ownerKey(profile)))
        .finally(() => { if (pending?.controller === controller) pending = undefined; });
    pending = { controller, result };
    return result;
}

export const currentLyricScope = () => scope;
export async function confirmLyricScope(expected: HaloLyricScope | null = scope) {
    expected?.signal.throwIfAborted();
    const verified = await refresh();
    expected?.signal.throwIfAborted();
    if (expected && verified !== expected) throw new DOMException('歌词所属身份已变化', 'AbortError');
    return verified;
}

export async function requireLyricScope(expected: HaloLyricScope | null = scope) {
    const verified = await confirmLyricScope(expected);
    if (!verified) throw new Error('暂时无法确认歌词所属身份，请重试。');
    return verified;
}

export const lyricStateRoot = 'lyric_halo_v1:';
export const lyricSongPrefix = (songKey: string) => lyricStateRoot + songKey + '_state:';
export const hasScopedLyricState = (songKey: string) =>
    appDatabase.metadata_cache.where(':id').startsWith(lyricSongPrefix(songKey)).limit(1).count();

// Cache maintenance may clear someone's own imports. An old unscoped override cannot
// be attributed to the person clearing the browser's public music cache.
export function mayClearLyricKey(key: string, owner: HaloLyricScope | null) {
    if (key.startsWith(lyricStateRoot)) {
        return Boolean(owner && !owner.signal.aborted && key.endsWith('_state:' + owner.key));
    }
    return !(key.startsWith('lyric_') && key.endsWith('_state'));
}
