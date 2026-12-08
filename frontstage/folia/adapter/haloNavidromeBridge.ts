// AGPL-3.0 · Navidrome / OpenSubsonic localStorage secret & auto-scrobble interceptor for Halo mode

const RAW_CONFIG_KEY = 'navidrome_config';
const RAW_ENABLED_KEY = 'navidrome_enabled';
const RAW_ORIGIN_KEY = 'navidrome_config_origin';

let haloNavidromeManaged = false;

export function enableHaloNavidromeGuard(enabled = true): void {
    haloNavidromeManaged = enabled;
    if (enabled) {
        purgePlaintextNavidromeStorage();
    }
}

export function isHaloNavidromeManaged(): boolean {
    return haloNavidromeManaged;
}

/** Immediately purge any legacy plaintext password / passwordHash left in browser localStorage. */
export function purgePlaintextNavidromeStorage(): void {
    if (typeof localStorage === 'undefined') return;
    try {
        localStorage.removeItem(RAW_CONFIG_KEY);
        localStorage.removeItem(RAW_ORIGIN_KEY);
        localStorage.setItem(RAW_ENABLED_KEY, 'false');
    } catch {
        // ignore restricted storage
    }
}

/**
 * In Halo mode, OpenSubsonic/Navidrome runs strictly through the backend encrypted account pool
 * (`/music/v1/**` with same-origin ticketed `/music/v1/media/{ref}` proxy). Direct browser password
 * storage and unguarded auto-scrobble are blocked.
 */
export function blockDirectNavidromePasswordWrite(): boolean {
    if (!haloNavidromeManaged) return false;
    purgePlaintextNavidromeStorage();
    return true;
}

export function shouldBlockNavidromeAutoScrobble(): boolean {
    return haloNavidromeManaged;
}
