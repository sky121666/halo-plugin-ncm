// AGPL-3.0 · Map Halo playback and collection failures into Folia's page actions.

import {
    OnlineProviderError, type OnlineFailureCaseId, type OnlineFailureDetail, type OnlineFailureOperation,
    type ProviderErrorCode, type ProviderSongAvailability,
} from '../types/onlineMusic';
import { HaloApiError } from './haloApi';
import { getHaloSourcePolicy } from './haloSourcePolicy';

export interface HaloPlaybackOutcome {
    status: string;
    failure?: {
        reason?: string;
        likelyCause?: string | null;
        retryAfterSeconds?: number | null;
        upstreamCode?: number;
    } | null;
}

type HaloFailureCase = OnlineFailureCaseId | 'access-denied' | 'unsupported';
type HaloFailureDetail = Omit<OnlineFailureDetail, 'case'> & { case: HaloFailureCase };

const PLAY_CASES = new Map<string, HaloFailureCase>([
    ['UNKNOWN', 'unknown'],
    ['NO_AUDIO', 'no-audio'],
    ['AUTH_REQUIRED', 'sign-in-needed'],
    ['AUTH_EXPIRED', 'sign-in-needed'],
    ['REBIND_REQUIRED', 'sign-in-needed'],
    ['FORBIDDEN', 'access-denied'],
    ['ENTITLEMENT_REQUIRED', 'entitlement-required'],
    ['SUBSCRIPTION_REQUIRED', 'subscription-required'],
    ['PURCHASE_REQUIRED', 'purchase-required'],
    ['REGION_RESTRICTED', 'region-restricted'],
    ['TAKEN_DOWN', 'taken-down'],
    ['RATE_LIMITED', 'retry-later'],
    ['UPSTREAM_ERROR', 'unreachable'],
]);

const LIKELY_CAUSES = new Map<string, NonNullable<OnlineFailureDetail['likelyCause']>>([
    ['SIGN_IN', 'sign-in'], ['SUBSCRIPTION', 'subscription'], ['REGION', 'region'], ['PURCHASE', 'purchase'],
]);

const PLAY_ERROR_CODES: Partial<Record<HaloFailureCase, ProviderErrorCode>> = {
    'sign-in-needed': 'auth-required',
    'subscription-required': 'subscription-required',
    'region-restricted': 'region-restricted',
    'taken-down': 'not-playable',
    'no-audio': 'not-playable',
    unreachable: 'network',
};

class HaloPlaybackError extends OnlineProviderError {
    constructor(providerId: string, readonly detail: HaloFailureDetail) {
        super(PLAY_ERROR_CODES[detail.case] ?? 'unavailable', `Halo playback: ${detail.case}`,
            providerId, undefined, undefined, detail.retryAfterMs);
    }
}

export function haloPlaybackError(providerId: string, outcome: HaloPlaybackOutcome): OnlineProviderError {
    const reason = outcome.failure?.reason ?? (outcome.status === 'UNAVAILABLE' ? 'NO_AUDIO' : outcome.status);
    let failureCase = PLAY_CASES.get(reason) ?? 'unknown';
    const delay = outcome.failure?.retryAfterSeconds;
    const retryAfterMs = typeof delay === 'number' && delay > 0 && Number.isSafeInteger(delay * 1000)
        ? delay * 1000 : undefined;
    if (failureCase === 'unreachable' && retryAfterMs !== undefined) failureCase = 'retry-later';
    const likelyCause = failureCase === 'unknown' || failureCase === 'no-audio' || failureCase === 'entitlement-required'
        ? LIKELY_CAUSES.get(outcome.failure?.likelyCause ?? '') : undefined;
    const upstreamCode = outcome.failure?.upstreamCode;
    return new HaloPlaybackError(providerId, {
        case: failureCase,
        likelyCause,
        code: Number.isSafeInteger(upstreamCode) ? String(upstreamCode) : undefined,
        retryAfterMs: failureCase === 'retry-later' ? retryAfterMs : undefined,
        signedOut: failureCase === 'sign-in-needed' ? reason === 'AUTH_REQUIRED' : undefined,
    });
}

export function describeHaloFailure(operation: OnlineFailureOperation, error: unknown): OnlineFailureDetail | null {
    if (error instanceof HaloPlaybackError) return operation === 'audio' ? error.detail : null;
    if (!(error instanceof OnlineProviderError)) return null;
    const apiError = error.cause instanceof HaloApiError ? error.cause : undefined;
    const code = apiError?.upstreamCode === undefined ? undefined : String(apiError.upstreamCode);
    const status = error.httpStatus;
    if (error.code === 'auth-required') {
        const signedOut = apiError?.code === 'auth_required' ? true
            : apiError?.code === 'auth_expired' || apiError?.code === 'rebind_required' ? false : undefined;
        return { case: 'sign-in-needed', signedOut, code };
    }
    if (error.code === 'not-public' && operation === 'collection') return { case: 'not-public' };
    if (error.code === 'unsupported') return { case: 'unsupported' };
    if (status === 403) return { case: 'access-denied', code };
    if (status === 429 || (status !== undefined && status >= 500 && error.retryAfterMs !== undefined)) {
        return { case: 'retry-later', retryAfterMs: error.retryAfterMs, code };
    }
    if (status === 502 && apiError?.code === 'protocol_error' && code !== undefined) {
        return { case: 'refused', code };
    }
    if (status === 404 || status === 410) return { case: 'unknown', code };
    return operation === 'audio' && code !== undefined ? { code } : null;
}

const PLAYABLE: ProviderSongAvailability = { state: 'playable' };
const RESTRICTED: ProviderSongAvailability = { state: 'unknown', reason: 'restricted' };
const TAKEN_DOWN: ProviderSongAvailability = { state: 'unavailable', reason: 'taken-down' };
const UNKNOWN: ProviderSongAvailability = { state: 'unknown' };

export function haloSongAvailability(hint: unknown, providerId: string, label?: unknown): ProviderSongAvailability {
    switch (hint) {
        case 'FREE_FULL': return PLAYABLE;
        case 'VIP_OR_PAID':
        case 'TRIAL_ONLY': return RESTRICTED;
        case 'UNAVAILABLE': return getHaloSourcePolicy(providerId)?.unavailableIsRestricted ? RESTRICTED : UNKNOWN;
        case 'TAKEN_DOWN': return typeof label === 'string' && label ? { ...TAKEN_DOWN, label } : TAKEN_DOWN;
        default: return UNKNOWN;
    }
}
