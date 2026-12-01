import { OnlineProviderError, type MediaId, type ProviderUser } from '../types/onlineMusic';
import type { NcmAccountView } from './generated/ncm-account-view';

let account: NcmAccountView | undefined;
let session = new AbortController();
let bindingObserved = false;
export const haloSessionChanges = new EventTarget();

export function foliaBindingKey(binding?: NcmAccountView) {
    return binding?.bound && binding.readable !== false && binding.sessionExpired !== true && binding.userId
        ? JSON.stringify([binding.userId, binding.boundAt]) : '';
}

function rotateSession() {
    const previousSession = session;
    session = new AbortController();
    previousSession.abort();
    haloSessionChanges.dispatchEvent(new Event('identitychange'));
}

export function invalidateFoliaBinding() {
    account = undefined;
    // Requests started after a confirmed change already use the new browser session.
    bindingObserved = false;
    rotateSession();
}

export function setFoliaBinding(binding?: NcmAccountView, forceChange = false) {
    const previous = foliaBindingKey(account);
    const next = foliaBindingKey(binding);
    const initialRead = !bindingObserved;
    bindingObserved = true;
    account = next ? binding : undefined;
    if (previous === next && !forceChange) return false;
    // The initial read describes the same Halo session already used by in-flight public playback requests.
    if (!initialRead || forceChange) rotateSession();
    return true;
}

export function foliaUser(): ProviderUser | null {
    return account?.userId ? {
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
