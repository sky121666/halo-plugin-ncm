import { OnlineProviderError, type MediaId, type ProviderUser } from '../types/onlineMusic';
import { sha256Hex } from '../utils/sha256';
import type { NcmAccountView } from './generated/ncm-account-view';
import type { NcmMeProfile } from './generated/ncm-me-profile';
import { libraryApi, LibraryRequestError, readOwnMusic } from './haloLibraryApi';
import { clearPersonalPlayback, reconcilePersonalPlayback } from './haloPersonalPlayback';
import { owningFoliaFrame } from './playbackSession';

let account: NcmAccountView | undefined;
let bindingKey = '';
let session = new AbortController();
let bindingObserved = false;
let owner: string | null = null;
let rotating = false;
let pending: { controller: AbortController; result: Promise<NcmAccountView | null> } | undefined;
export const haloSessionChanges = new EventTarget();

export function foliaBindingKey(binding?: NcmAccountView) {
    return binding?.bound && binding.readable !== false && !binding.sessionExpired
        && typeof binding.userId === 'number' && Number.isSafeInteger(binding.userId) && binding.userId > 0
        ? sha256Hex(JSON.stringify([binding.bindingContext, binding.userId, binding.boundAt])) : '';
}

function rotateSession() {
    const previousSession = session;
    session = new AbortController();
    // Revoking lyrics and audio can synchronously publish store updates for the departing user.
    rotating = true;
    try {
        previousSession.abort();
        haloSessionChanges.dispatchEvent(new Event('identitychange'));
    } finally { rotating = false; }
    if (typeof window !== 'undefined') owningFoliaFrame()?.dispatchEvent(new Event('ncm:playback-identity'));
}

export function cancelPlaybackAccountRead() {
    const previous = pending;
    pending = undefined;
    previous?.controller.abort();
}

export function invalidateFoliaBinding() {
    cancelPlaybackAccountRead();
    account = undefined;
    bindingKey = '';
    owner = null;
    clearPersonalPlayback();
    // Requests started after a confirmed change already use the new browser session.
    bindingObserved = false;
    rotateSession();
    haloSessionChanges.dispatchEvent(new Event('bindingchange'));
}

function adoptBinding(binding?: NcmAccountView, forceChange = false) {
    const previous = bindingKey;
    const next = foliaBindingKey(binding);
    const initialRead = !bindingObserved;
    const haloChanged = !initialRead && (Boolean(account) !== Boolean(binding)
        || account?.bindingContext !== binding?.bindingContext);
    bindingObserved = true;
    account = binding;
    bindingKey = next;
    // bindingContext is tied by Halo to WebSession + username + account creation time.
    // Only the digest of that context and this particular binding may reach the tab's storage.
    owner = next && binding?.bindingContext && binding.boundAt ? next : null;
    if (forceChange || (!initialRead && (haloChanged || previous !== next))) clearPersonalPlayback();
    else reconcilePersonalPlayback(owner);
    if (previous === next && !haloChanged && !forceChange) return false;
    // The initial read describes the same Halo session already used by in-flight public playback requests.
    if (!initialRead || forceChange) rotateSession();
    haloSessionChanges.dispatchEvent(new Event('bindingchange'));
    return true;
}

export function setFoliaBinding(binding?: NcmAccountView, forceChange = false) {
    cancelPlaybackAccountRead();
    return adoptBinding(binding, forceChange);
}

export const personalPlaybackOwner = () => rotating ? null : owner;

async function bindingStatus(signal: AbortSignal) {
    try {
        const view = await libraryApi.binding(signal);
        if (typeof view?.bound !== 'boolean') throw new Error('暂时无法确认绑定状态。');
        return view;
    } catch (error) {
        if (error instanceof LibraryRequestError && error.status === 401) return null;
        throw error;
    }
}

async function readBinding(signal: AbortSignal) {
    const binding = await bindingStatus(signal);
    if (!binding?.bound || binding.readable === false || binding.sessionExpired || binding.userId) return binding;
    // Older bindings may lack the music UID. Never combine a profile with a different login or rebind.
    let userId: number | undefined;
    try {
        const profile = await readOwnMusic<NcmMeProfile>('profile', {}, signal);
        userId = Number(profile.userId);
    } catch (error) {
        if (!(error instanceof LibraryRequestError && (error.status === 401 || error.status === 403))) throw error;
    }
    const latest = await bindingStatus(signal);
    if (latest?.bound && latest.readable !== false && !latest.sessionExpired && !latest.userId
        && binding.bindingContext && binding.bindingContext === latest.bindingContext && binding.boundAt === latest.boundAt
        && Number.isSafeInteger(userId) && userId! > 0) return { ...latest, userId };
    return latest;
}

/** A new no-store read, shared by concurrent UI and playback callers. Only a confirmed guest returns null. */
export async function resolvePlaybackAccount(signal?: AbortSignal): Promise<NcmAccountView | null> {
    signal?.throwIfAborted();
    if (!pending) {
        const controller = new AbortController();
        const result = readBinding(controller.signal).then(binding => {
            controller.signal.throwIfAborted();
            if (adoptBinding(binding ?? undefined)) haloSessionChanges.dispatchEvent(new Event('accountread'));
            return binding;
        }, (error: unknown) => {
            controller.signal.throwIfAborted();
            if (error instanceof LibraryRequestError && error.status === 403 && adoptBinding()) {
                haloSessionChanges.dispatchEvent(new Event('accountread'));
            }
            throw error;
        }).finally(() => { if (pending?.controller === controller) pending = undefined; });
        pending = { controller, result };
    }
    const { result } = pending;
    if (!signal) return result;
    // Cancelling a panel read cannot cancel the same verification on behalf of a playback request.
    return new Promise((resolve, reject) => {
        const abort = () => reject(signal.reason);
        signal.addEventListener('abort', abort, { once: true });
        result.then(resolve, reject).finally(() => signal.removeEventListener('abort', abort));
    });
}

export function foliaUser(): ProviderUser | null {
    return bindingKey && account?.userId ? {
        id: String(account.userId),
        nickname: account.nickname?.trim() || '网易云账号',
        avatarUrl: account.avatarUrl,
        vipType: account.vipType,
    } : null;
}

export const foliaSessionSignal = () => session.signal;

export function requireFoliaBinding(userId?: MediaId) {
    const user = foliaUser();
    if (!user || (userId !== undefined && String(userId) !== user.id)) {
        throw new OnlineProviderError('auth-required', '请先绑定网易云账号。', 'netease');
    }
    return session.signal;
}
