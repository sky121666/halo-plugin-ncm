// AGPL-3.0 · One-shot, short-lived, in-memory `/music/v1/providers` handoff between the
// owning mini-player frame and the Folia iframe it creates. Never touches storage or other tabs.

/** Property the frame owner sets on its own `iframe[data-ncm-folia-frame]`. Keep in sync with foliaPlayer.ts. */
export const HALO_PROVIDER_HANDOFF_KEY = 'ncmProviderHandoff';
export const HALO_PROVIDER_HANDOFF_VERSION = 1;
/** The frame boots right after append, so seconds are enough; anything older is treated as stale. */
export const HALO_PROVIDER_HANDOFF_TTL_MS = 5_000;
/** Upper bound for a parent refresh that was still in flight when the frame was appended. */
export const HALO_PROVIDER_HANDOFF_WAIT_MS = 1_500;

export interface HaloProviderHandoffClaim {
    items: unknown[];
    ownerKey: string;
    isCurrent: () => boolean;
}

export interface HaloProviderHandoffClaimOptions {
    now?: () => number;
    isVisible?: () => boolean;
    waitMs?: number;
    /** Test seam; defaults to the current same-origin `window.frameElement`. */
    frame?: HTMLIFrameElement | null;
}

function isRecord(value: unknown): value is Record<string, unknown> {
    return Boolean(value) && typeof value === 'object' && !Array.isArray(value);
}

function normalizedOwner(value: unknown): string | undefined {
    return typeof value === 'string' && value.trim() ? value.trim() : undefined;
}

/** Structural guard only: reject truncated/corrupt replies so the frame falls back to its own request. */
function isDescriptorLike(value: unknown): boolean {
    if (!isRecord(value)) return false;
    if (typeof value.id !== 'string' || !value.id.trim()) return false;
    if (value.enabled !== undefined && typeof value.enabled !== 'boolean') return false;
    if (value.playbackSurface !== undefined && typeof value.playbackSurface !== 'string') return false;
    if (value.effective !== undefined && !isRecord(value.effective)) return false;
    return true;
}

/** Validates protocol version, shape and expiry. Ownership/scope is checked by the adapter. */
export function parseHaloProviderHandoff(value: unknown, now: number): HaloProviderHandoffClaim | null {
    if (!isRecord(value)) return null;
    if (value.v !== HALO_PROVIDER_HANDOFF_VERSION) return null;
    if (!Array.isArray(value.items)) return null;
    // An empty provider list is a valid answer and must not trigger a second request.
    if (!value.items.every(isDescriptorLike)) return null;
    const { at, exp, isCurrent } = value;
    const ownerKey = normalizedOwner(value.ownerKey);
    if (!ownerKey || typeof at !== 'number' || !Number.isFinite(at) || at <= 0 || at > now
        || typeof exp !== 'number' || !Number.isFinite(exp) || exp <= now
        || exp - at > HALO_PROVIDER_HANDOFF_TTL_MS) return null;
    if (value.items.some(item => item.effective?.ownerKey !== undefined
        && normalizedOwner(item.effective.ownerKey) !== ownerKey)) return null;
    if (isCurrent !== undefined && (typeof isCurrent !== 'function' || !isCurrent())) return null;
    return {
        items: value.items,
        ownerKey,
        isCurrent: () => !isCurrent || isCurrent() === true,
    };
}

function ownerFrame(options: HaloProviderHandoffClaimOptions): HTMLIFrameElement | null {
    const frame = options.frame !== undefined
        ? options.frame
        : typeof window === 'undefined' ? null : window.frameElement;
    return frame?.matches('iframe[data-ncm-folia-frame]') ? frame as HTMLIFrameElement : null;
}

function waitFor<T>(value: PromiseLike<T>, ms: number): Promise<T | null> {
    return new Promise(resolve => {
        let settled = false;
        const timer = setTimeout(() => {
            if (settled) return;
            settled = true;
            resolve(null);
        }, Math.max(0, ms));
        Promise.resolve(value).then(next => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            resolve(next);
        }, () => {
            if (settled) return;
            settled = true;
            clearTimeout(timer);
            resolve(null);
        });
    });
}

/**
 * Claims the owner's pending reply exactly once. The slot is deleted before any await so a
 * retry, a second boot or a late delivery can never consume the same response twice.
 */
export async function claimHaloProviderHandoff(
    options: HaloProviderHandoffClaimOptions = {},
): Promise<HaloProviderHandoffClaim | null> {
    const now = options.now ?? (() => Date.now());
    const isVisible = options.isVisible
        ?? (() => typeof document === 'undefined' || document.visibilityState === 'visible');
    try {
        const frame = ownerFrame(options);
        if (!frame) return null;
        const slot = frame as unknown as Record<string, unknown>;
        if (!(HALO_PROVIDER_HANDOFF_KEY in slot)) return null;
        const pending = slot[HALO_PROVIDER_HANDOFF_KEY];
        delete slot[HALO_PROVIDER_HANDOFF_KEY];
        if (!isVisible()) return null;
        const isThenable = Boolean(pending)
            && (typeof pending === 'object' || typeof pending === 'function')
            && typeof (pending as PromiseLike<unknown>).then === 'function';
        const value = isThenable
            ? await waitFor(pending as PromiseLike<unknown>, options.waitMs ?? HALO_PROVIDER_HANDOFF_WAIT_MS)
            : pending;
        // The tab may have gone to the background while a pending refresh was awaited.
        return isVisible() ? parseHaloProviderHandoff(value, now()) : null;
    } catch {
        return null;
    }
}
