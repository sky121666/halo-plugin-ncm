// AGPL-3.0 · One read from the Halo API already used by the music page.

import { diagnosticLine } from '../services/onlineMusic/login/loginDiagnosticReport';
import type { LoginDiagnosticLine, LoginSelfCheckResult } from '../types/onlineMusic';
import { getHaloRuntimeConfig, HaloApiError } from './haloApi';
import {
    getHaloProviderDescriptor, haloLoginProvidersEndpoint, type HaloAuthFlowDto, type HaloBindingPollDto,
} from './haloAuthFlows';
import { getHaloSourcePolicy, type HaloQrLoginPolicy } from './haloSourcePolicy';

const WEB_TIMEOUT_MS = 8000;
type BindingStatus = 'present' | 'absent' | 'unavailable' | 'sign-in-required' | 'session-changed' | 'unknown';
const BINDING_STATUSES: readonly BindingStatus[] = ['present', 'absent', 'unavailable', 'sign-in-required', 'session-changed', 'unknown'];
type Probe = NonNullable<NonNullable<LoginSelfCheckResult['backend']>['probe']>;

const PHASE_LABELS = {
    channels: 'Channel discovery', create: 'QR creation', poll: 'QR poll', shared: 'QR poll (shared)',
    confirm: 'Binding confirm', profile: 'Account profile', expiry: 'QR expiry',
} as const;
type Phase = keyof typeof PHASE_LABELS;
type Observation = Readonly<{ phase: Phase; code: string; durationMs: number; upstreamCode?: string }>;
type AttemptSnapshot = Readonly<{
    observations: readonly Observation[];
    channelSummary?: readonly string[];
}>;
type QrDiagnostics = HaloQrLoginPolicy['diagnostics'];

const API_CODES = new Set([
    'invalid_argument', 'invalid_response', 'auth_required', 'auth_expired', 'rebind_required',
    'forbidden', 'not_found', 'unsupported_operation', 'conflict', 'quota_exceeded', 'gone',
    'rate_limited', 'protocol_error', 'upstream_unavailable', 'pool_gc_backlog', 'secret_key_unavailable', 'timeout',
]);
const POLL_PROGRESS = new Set(['waiting', 'scanned', 'confirmed']);
const POLL_ERRORS = new Set(['expired', 'rejected', 'transient_error', 'channel_unavailable']);
const UPSTREAM_KEYS = new Set([
    'qr_expired', 'refused', 'missing_credential', 'missing_cookie', 'upstream_rejected', 'canceled', 'second_factor',
]);
const DIAGNOSTIC_CODES = new Set([
    ...API_CODES, ...POLL_PROGRESS, ...POLL_ERRORS, ...UPSTREAM_KEYS,
    'ok', 'expired_after_scan', 'profile_refresh_failed', 'http_error', 'network_error', 'unexpected_error',
]);

function loginApiError(error: unknown): HaloApiError | null {
    const cause = error instanceof Error ? error.cause : null;
    return error instanceof HaloApiError ? error : cause instanceof HaloApiError ? cause : null;
}

export const isHaloLoginExpired = (error: unknown): boolean => loginApiError(error)?.status === 410;

function haloLoginErrorCode(error: unknown): string {
    const apiError = loginApiError(error);
    if (apiError) {
        const code = apiError.code.toLowerCase();
        return API_CODES.has(code) ? code : 'http_error';
    }
    return error instanceof TypeError || error instanceof Error && error.cause instanceof TypeError
        ? 'network_error' : 'unexpected_error';
}

// Read codes only from the structured business-code field. Short canonical integers cover
// the login protocol codes without copying long numeric identifiers or opaque values.
function publicUpstreamCode(value: unknown, diagnostics?: QrDiagnostics): string | undefined {
    const code = typeof value === 'string' || typeof value === 'number' ? String(value) : '';
    if (code !== String(Number(code))) return undefined;
    if (/^(?:0|-?[1-9]\d{0,4})$/.test(code)) return code;
    return diagnostics?.upstreamCodes.has(code) ? code : undefined;
}

export function safeHaloQrLoginError(error: unknown, message: string): HaloApiError {
    const api = loginApiError(error);
    return new HaloApiError(api?.status ?? 0, haloLoginErrorCode(error), message, api?.retryAfterMs);
}

function haloQrPollCode(poll: HaloBindingPollDto, diagnostics?: QrDiagnostics): string {
    const state = typeof poll.state === 'string' ? poll.state.toLowerCase() : '';
    const key = poll.upstreamErrorKey;
    if (state === 'scanned' && key === 'second_factor') return key;
    if (POLL_PROGRESS.has(state)) return state;
    if (!POLL_ERRORS.has(state)) return 'invalid_response';
    return key && (UPSTREAM_KEYS.has(key) || diagnostics?.upstreamErrorKeys.has(key)) ? key : state;
}

export function createHaloWebLoginAttempt(providerId?: string) {
    const diagnostics = providerId ? getHaloSourcePolicy(providerId)?.qrLogin?.diagnostics : undefined;
    const startedAt = Date.now();
    const observations = new Map<string, Observation>();
    let channelSummary: AttemptSnapshot['channelSummary'];
    const save = (key: string, sample: Observation) => {
        observations.delete(key);
        observations.set(key, sample);
    };
    const record = (phase: Phase, code: string, phaseStarted: number, rawUpstreamCode?: unknown, phaseEnded = Date.now()) => {
        const upstreamCode = publicUpstreamCode(rawUpstreamCode, diagnostics);
        const sample = {
            phase, code: DIAGNOSTIC_CODES.has(code) || diagnostics?.upstreamErrorKeys.has(code) ? code : 'unexpected_error',
            durationMs: Math.max(0, phaseEnded - phaseStarted),
            ...(upstreamCode === undefined ? {} : { upstreamCode }),
        };
        if (phase === 'poll' || phase === 'shared') {
            if (code === 'scanned' || code === 'second_factor') save(`${phase}:scanned`, sample);
            else if (!POLL_PROGRESS.has(code)) save(`${phase}:error`, sample);
        }
        save(phase, sample);
    };
    return {
        has: (phase: Phase) => observations.has(phase),
        record,
        recordError(phase: Phase, error: unknown, phaseStarted: number, phaseEnded = Date.now()) {
            record(phase, haloLoginErrorCode(error), phaseStarted, loginApiError(error)?.upstreamCode, phaseEnded);
        },
        recordPoll(poll: HaloBindingPollDto, phaseStarted: number) {
            const code = haloQrPollCode(poll, diagnostics);
            record(poll.sharedReplicaRead ? 'shared' : 'poll', code, phaseStarted,
                code === 'invalid_response' ? undefined : poll.upstreamCode);
        },
        recordChannels(flows: readonly HaloAuthFlowDto[], current: string) {
            const summary = diagnostics?.channelSummary(flows, current);
            if (summary) channelSummary = summary;
        },
        expireAfterScan() {
            if (!observations.has('expiry')) record('expiry', 'expired_after_scan', startedAt);
        },
        snapshot(): AttemptSnapshot {
            return { observations: [...new Set(observations.values())], channelSummary };
        },
    };
}

export type HaloWebLoginAttempt = ReturnType<typeof createHaloWebLoginAttempt>;
export type HaloWebLoginSelfCheckResult = LoginSelfCheckResult & {
    bindingStatus: BindingStatus;
    attempt?: AttemptSnapshot;
};

const currentSourceAttempts = new Map<string, { ownerKey: string; attempt: HaloWebLoginAttempt }>();
const selfCheckOwners = new WeakMap<LoginSelfCheckResult, string>();

export function beginHaloSourceLoginAttempt(providerId: string, ownerKey: string): HaloWebLoginAttempt {
    const attempt = createHaloWebLoginAttempt(providerId);
    currentSourceAttempts.set(providerId, { ownerKey, attempt });
    return attempt;
}

export function haloSourceLoginObservations(providerId: string, ownerKey: string): AttemptSnapshot | undefined {
    const current = currentSourceAttempts.get(providerId);
    return current?.ownerKey === ownerKey ? current.attempt.snapshot() : undefined;
}

function sourceOwner(providerId: string): string {
    return getHaloProviderDescriptor(providerId)?.effective?.ownerKey ?? getHaloRuntimeConfig().ownerKey;
}

export function noteHaloSourceQrExpiry(providerId: string): void {
    const current = currentSourceAttempts.get(providerId);
    if (current?.ownerKey === sourceOwner(providerId)) current.attempt.expireAfterScan();
}

// Binding publication can replace the source adapter before the host reads the profile.
// Track just the pending read for the confirmed binding until it is consumed or the pane closes.
const pendingProfiles = new Map<string, { ownerKey: string; bindingId: string; attempt: HaloWebLoginAttempt }>();

export function trackHaloLoginProfile(providerId: string, ownerKey: string, bindingId: string, attempt: HaloWebLoginAttempt) {
    const pending = { ownerKey, bindingId, attempt };
    pendingProfiles.set(providerId, pending);
    return () => {
        if (pendingProfiles.get(providerId) === pending) pendingProfiles.delete(providerId);
    };
}

export function takeHaloLoginProfile(providerId: string, ownerKey: string, bindingId: string | null): HaloWebLoginAttempt | undefined {
    const pending = pendingProfiles.get(providerId);
    if (!pending || pending.ownerKey !== ownerKey || pending.bindingId !== bindingId) return undefined;
    pendingProfiles.delete(providerId);
    return pending.attempt;
}

export const supportsHaloWebLoginSelfCheck = (providerId: string): boolean => getHaloSourcePolicy(providerId)?.loginSelfCheck === true;

function attemptLines(providerId: string, attempt?: AttemptSnapshot): string[] {
    if (!attempt) return [];
    const discoveryLabel = getHaloSourcePolicy(providerId)?.qrLogin?.diagnostics.discoveryLabel;
    return [
        ...(attempt.channelSummary ?? []),
        ...attempt.observations.map(sample => {
            const upstream = sample.upstreamCode === undefined ? '' : ` [upstream ${sample.upstreamCode}]`;
            const label = sample.phase === 'channels' && discoveryLabel ? discoveryLabel : PHASE_LABELS[sample.phase];
            return `${label}: ${sample.code}${upstream} (${sample.durationMs} ms)`;
        }),
    ];
}

const canIncludeAttempt = (status: BindingStatus | null) => status !== 'session-changed' && status !== 'sign-in-required';

export function formatHaloWebLoginSelfCheck(result: Pick<HaloWebLoginSelfCheckResult, 'providerId' | 'bindingStatus' | 'backend' | 'attempt'> & {
    durationMs?: number;
}): string {
    const probe = result.backend?.probe;
    const httpStatus = probe?.httpStatus;
    const knownStatus = typeof httpStatus === 'number' && Number.isInteger(httpStatus) && httpStatus >= 100 && httpStatus <= 599;
    const connection = probe?.ok ? `reachable (HTTP ${knownStatus ? httpStatus : 'unknown'})`
        : probe?.error?.code === 'ETIMEDOUT' ? 'ETIMEDOUT' : probe ? 'NETWORK_ERROR' : 'unknown';
    return [
        `Halo Web login self-check (${result.providerId})`,
        `Halo API: ${connection}`,
        `Halo binding: ${result.bindingStatus}`,
        ...(result.durationMs === undefined ? [] : [`Duration: ${result.durationMs} ms`]),
        ...attemptLines(result.providerId, result.attempt),
    ].join('\n');
}

export function formatHaloSourceLoginReport(providerId: string, result: LoginSelfCheckResult | null): string {
    const check = result as HaloWebLoginSelfCheckResult | null;
    const ownerKey = sourceOwner(providerId);
    const checkedOwner = result ? selfCheckOwners.get(result) : undefined;
    const checkedBinding = result && 'bindingStatus' in result ? result.bindingStatus : null;
    const bindingStatus = checkedOwner !== undefined && checkedOwner !== ownerKey
        ? 'session-changed' : BINDING_STATUSES.find(status => status === checkedBinding) ?? 'unknown';
    return formatHaloWebLoginSelfCheck({
        providerId, backend: result?.backend ?? null, durationMs: result?.durationMs, bindingStatus,
        attempt: canIncludeAttempt(bindingStatus)
            ? check ? check.attempt : haloSourceLoginObservations(providerId, ownerKey) : undefined,
    });
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
    value !== null && typeof value === 'object' && !Array.isArray(value);

async function readBindingStatus(
    response: Response, providerId: string, ownerKey: string, signal: AbortSignal,
): Promise<BindingStatus> {
    if (response.status === 401) return 'sign-in-required';
    if (!response.ok || !response.headers.get('Content-Type')?.toLowerCase().includes('application/json')) return 'unknown';
    const data: unknown = await response.json().catch(error => {
        if (signal.aborted) throw error;
        return null;
    });
    if (!isRecord(data) || typeof data.ownerKey !== 'string' || !Array.isArray(data.items)) return 'unknown';
    if (data.ownerKey === 'guest') return 'sign-in-required';
    if (data.ownerKey !== ownerKey) return 'session-changed';

    const entry: unknown = data.items.find((item: unknown) => isRecord(item) && item.id === providerId);
    const effective = isRecord(entry) ? entry.effective : null;
    if (!isRecord(effective) || typeof effective.bound !== 'boolean') return 'unknown';
    if (typeof effective.ownerKey === 'string' && effective.ownerKey !== ownerKey) return 'session-changed';
    if (!effective.bound) return 'absent';
    return effective.canReadLibrary === false ? 'unavailable' : 'present';
}

export function createHaloWebLoginSelfCheck(
    providerId: string,
    pageApiBase: string,
    ownerKey: string,
    isCurrentScope = () => true,
    getAttempt: () => AttemptSnapshot | undefined = () => undefined,
) {
    let active: AbortController | null = null;
    let status: BindingStatus | null = null;

    const reset = () => {
        active?.abort();
        active = null;
        status = null;
    };

    return {
        canRunLoginSelfCheck: () => isCurrentScope() && haloLoginProvidersEndpoint(pageApiBase) !== null,
        reset,
        getLoginDiagnostics: async (): Promise<LoginDiagnosticLine[]> => isCurrentScope() ? [
            ...(status ? [diagnosticLine`Halo binding: ${status}`] : []),
            ...(canIncludeAttempt(status) ? attemptLines(providerId, getAttempt()).map(line => diagnosticLine`${line}`) : []),
        ] : [],
        runLoginSelfCheck: async (): Promise<HaloWebLoginSelfCheckResult | null> => {
            const endpoint = isCurrentScope() ? haloLoginProvidersEndpoint(pageApiBase) : null;
            if (!endpoint) return null;

            reset();
            const controller = new AbortController();
            active = controller;
            const startedAt = Date.now();
            const attempt = getAttempt();
            const timeout = setTimeout(() => controller.abort(), WEB_TIMEOUT_MS);
            let bindingStatus: BindingStatus = 'unknown';
            let probe: Probe;
            try {
                const response = await fetch(endpoint, {
                    method: 'GET', mode: 'same-origin', credentials: 'same-origin', redirect: 'manual',
                    cache: 'no-store', headers: { Accept: 'application/json' }, signal: controller.signal,
                });
                bindingStatus = await readBindingStatus(response, providerId, ownerKey, controller.signal);
                controller.signal.throwIfAborted();
                probe = { ok: true, httpStatus: response.status || null, durationMs: Date.now() - startedAt, error: null };
            } catch {
                const timedOut = controller.signal.aborted;
                probe = {
                    ok: false, httpStatus: null, durationMs: Date.now() - startedAt,
                    error: timedOut
                        ? { code: 'ETIMEDOUT', message: 'Halo API request timed out' }
                        : { code: 'NETWORK_ERROR', message: 'Halo API could not be reached' },
                };
            } finally {
                clearTimeout(timeout);
            }
            if (active !== controller) return null;
            active = null;
            if (!isCurrentScope()) return null;
            status = bindingStatus;
            const result: HaloWebLoginSelfCheckResult = {
                providerId, runtime: 'web', startedAt, durationMs: Date.now() - startedAt, bindingStatus,
                attempt: canIncludeAttempt(bindingStatus) ? attempt : undefined,
                backend: { status: 'remote', port: null, error: null, probe },
                proxy: null, hosts: [],
            };
            selfCheckOwners.set(result, ownerKey);
            return result;
        },
    };
}
