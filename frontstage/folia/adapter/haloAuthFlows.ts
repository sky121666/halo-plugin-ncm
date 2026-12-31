// AGPL-3.0 · Data-driven multi-method auth flow helpers & descriptor registry for Halo /music frontstage
// QR, SMS, password, cookie and server forms use the deployment's provider descriptors.

import {
    getHaloRuntimeConfig,
    HaloApiError,
    haloFetchJson,
    type HaloProviderDescriptorDto,
} from './haloApi';
import { getActivePrivacyScope } from './haloPrivacyScope';

export type HaloAuthFlowDto = HaloProviderDescriptorDto['authFlows'][number];

export interface HaloUcNasServerDto {
    serverId: string;
    displayName: string;
    hostHint: string;
}

export interface HaloBindingStartDto {
    opId: string;
    flowId?: string;
    kind?: string;
    qrKey?: string;
    qrUrl?: string;
    qrImageDataUrl?: string;
    smsSent?: boolean;
    immediateConfirmReady?: boolean;
    slotDeadline?: string;
    message?: string;
}

export interface HaloBindingPollDto {
    opId: string;
    flowId?: string;
    state: string;
    upstreamCode?: string | number | null;
    upstreamErrorKey?: string | null;
    message?: string | null;
    failureHint?: string | null;
    nickname?: string | null;
    avatarUrl?: string | null;
    switchChannelSuggested?: boolean;
    sharedReplicaRead?: boolean;
    slotDeadline?: string;
}

export interface HaloBindingConfirmDto {
    bindingId?: string;
    provider?: string;
    status?: string;
    accountId?: string;
    serverId?: string | null;
}

interface HaloRiskAckDto {
    riskToken: string;
    expiresAt?: string;
}

// ---- Live descriptor store synchronized from entry.ts ----

const descriptorMap = new Map<string, HaloProviderDescriptorDto>();
let descriptorVersion = 0;
// The listener scope this map was synchronized for: an owner switch replaces the whole map, so a
// list remembered under a previous owner is never read as that owner's providers.
let descriptorOwnerKey: string | null = null;
const descriptorListeners = new Set<() => void>();

export function setHaloProviderDescriptors(descriptors: readonly HaloProviderDescriptorDto[] | null): void {
    descriptorMap.clear();
    for (const desc of descriptors ?? []) {
        descriptorMap.set(desc.id, desc);
    }
    descriptorOwnerKey = descriptors === null ? null : getActivePrivacyScope().ownerKey;
    descriptorVersion += 1;
    descriptorListeners.forEach(listener => listener());
}

export function getHaloProviderDescriptor(providerId: string): HaloProviderDescriptorDto | null {
    if (descriptorOwnerKey !== getActivePrivacyScope().ownerKey) return null;
    return descriptorMap.get(providerId) ?? null;
}

/** Null means this owner has no snapshot yet. An empty list is a successful read. */
export function getHaloProviderDescriptors(): HaloProviderDescriptorDto[] | null {
    if (descriptorOwnerKey !== getActivePrivacyScope().ownerKey) return null;
    return Array.from(descriptorMap.values());
}

export function getHaloProviderDescriptorVersion(): number {
    return descriptorVersion;
}

export function subscribeHaloProviderDescriptors(listener: () => void): () => void {
    descriptorListeners.add(listener);
    return () => {
        descriptorListeners.delete(listener);
    };
}

export function haloLoginProvidersEndpoint(apiBase: string): string | null {
    if (typeof window === 'undefined' || !apiBase.trim()) return null;
    try {
        const url = new URL(apiBase, window.location.href);
        if (url.origin !== window.location.origin || !/^https?:$/.test(url.protocol)
            || url.username || url.password || url.search || url.hash) return null;
        url.pathname = `${url.pathname.replace(/\/+$/, '')}/providers`;
        return url.href;
    } catch {
        return null;
    }
}

// ---- Field & label classification (zero providerId hardcoding) ----

const FIELD_LABEL_MAP: Record<string, string> = {
    phone: '手机号',
    cellphone: '手机号',
    countrycode: '区号',
    password: '密码',
    captcha: '短信验证码',
    code: '验证码',
    username: '用户名',
    apikey: 'API Key',
    token: '令牌',
    cookie: 'Cookie',
    email: '邮箱',
};

const FIELD_PLACEHOLDER_MAP: Record<string, string> = {
    phone: '手机号',
    cellphone: '手机号',
    countrycode: '86',
    password: '密码',
    captcha: '短信验证码',
    code: '验证码',
    username: '用户名',
    apikey: 'API Key',
    token: '令牌',
    cookie: 'Cookie',
    email: '邮箱',
};

const SMS_CONFIRM_FIELDS = new Set(['captcha', 'code']);
const PHONE_FIELDS = new Set(['phone', 'cellphone']);

export function formatHaloAuthFieldLabel(field: string): string {
    return FIELD_LABEL_MAP[field.toLowerCase()] ?? field;
}

export function formatHaloAuthFieldPlaceholder(field: string): string {
    return FIELD_PLACEHOLDER_MAP[field.toLowerCase()] ?? `请输入${formatHaloAuthFieldLabel(field)}`;
}

export function isHaloSensitiveField(field: string): boolean {
    const k = field.toLowerCase();
    return k.includes('password')
        || k.includes('secret')
        || k.includes('token')
        || k.includes('cookie')
        || k.includes('apikey');
}

export function isHaloSmsConfirmField(field: string): boolean {
    return SMS_CONFIRM_FIELDS.has(field.toLowerCase());
}

export function isHaloPhoneField(field: string): boolean {
    return PHONE_FIELDS.has(field.toLowerCase());
}

export function isHaloCountryCodeField(field: string): boolean {
    return field.toLowerCase() === 'countrycode';
}

export function normalizeHaloAuthFieldValue(field: string, raw: string): string {
    const trimmed = raw.trim();
    if (isHaloCountryCodeField(field)) {
        const cleaned = trimmed.replace(/^\+/, '').replace(/\s+/g, '');
        return cleaned || '86';
    }
    return trimmed;
}

export function getFlowStartFields(flow: HaloAuthFlowDto): string[] {
    const fields = flow.fields ?? [];
    if (flow.kind === 'COOKIE') return [];
    if (flow.kind === 'SMS') {
        return fields.filter(f => !isHaloSmsConfirmField(f));
    }
    return [...fields];
}

export function getFlowConfirmFields(flow: HaloAuthFlowDto): string[] {
    const fields = flow.fields ?? [];
    if (flow.kind === 'COOKIE') return [...fields];
    if (flow.kind === 'SMS') {
        return fields.filter(f => isHaloSmsConfirmField(f));
    }
    return [];
}

export function flowRequiresServer(desc: HaloProviderDescriptorDto, flow: HaloAuthFlowDto): boolean {
    return desc.serverModel === 'ADMIN_MANAGED_SERVER' || Boolean(flow.requiresUpstreamServer);
}

/**
 * Produces an ultra-short single-row segmented-tab label (2–4 chars where unambiguous)
 * purely from `flow.kind` and `flow.label`, with zero providerId hardcoding.
 */
export function formatCompactFlowLabel(
    flow: HaloAuthFlowDto,
    allFlows?: readonly HaloAuthFlowDto[],
): string {
    const raw = (flow.label || flow.id).trim();
    const stripped = raw.replace(/[（(][^）)]*[）)]\s*$/, '').trim() || raw;
    const kindCount = allFlows
        ? allFlows.filter(f => f.kind === flow.kind).length
        : 0;

    if (flow.kind === 'SMS' && kindCount <= 1) return '验证码';
    if (flow.kind === 'PASSWORD' && kindCount <= 1) return '密码';
    if (flow.kind === 'COOKIE' && kindCount <= 1) return 'Cookie';
    if (flow.kind === 'QR') {
        if (kindCount === 1) return '扫码';
        const shortQr = stripped
            .replace(/\s*App\s*/gi, ' ')
            .replace(/扫码登录$|扫码$|登录$/g, '')
            .replace(/^手机\s*(?=.*网页)/, '')
            .replace(/\s+/g, ' ')
            .trim();
        return shortQr || '扫码';
    }
    if (flow.kind === 'SERVER_FORM') {
        if (/api\s*key/i.test(stripped)) return 'API Key';
        if (/密码/.test(stripped)) return '密码';
        return stripped.replace(/登录$/g, '').trim() || stripped;
    }
    return stripped.replace(/登录$/g, '').trim() || stripped;
}

/** Concise human-readable QR headline without protocol parentheticals. */
export function formatQrHeadline(
    flow: HaloAuthFlowDto,
    allFlows: readonly HaloAuthFlowDto[],
): string {
    const qrCount = allFlows.filter(f => f.kind === 'QR').length;
    if (qrCount <= 1) return '扫码登录';
    const compact = formatCompactFlowLabel(flow, allFlows);
    return compact.endsWith('扫码') ? compact : `${compact}扫码`;
}

export function defaultFlowFieldValues(flow: HaloAuthFlowDto): Record<string, string> {
    const out: Record<string, string> = {};
    for (const f of flow.fields ?? []) {
        if (isHaloCountryCodeField(f)) {
            out[f] = '86';
        }
    }
    return out;
}

// ---- UC Binding API wrappers ----

function ucProviderBase(providerId: string): string {
    const cfg = getHaloRuntimeConfig();
    return `${cfg.ucBase}/providers/${encodeURIComponent(providerId)}`;
}

export async function listHaloManagedServers(providerId: string): Promise<HaloUcNasServerDto[]> {
    const data = await haloFetchJson<{ items?: HaloUcNasServerDto[] }>(
        `${ucProviderBase(providerId)}/servers/list`,
        { cache: 'no-store' },
    );
    return Array.isArray(data.items) ? data.items : [];
}

export async function issueHaloRiskAck(providerId: string): Promise<string> {
    const data = await haloFetchJson<HaloRiskAckDto>(
        `${ucProviderBase(providerId)}/binding/risk-ack`,
        { method: 'POST' },
    );
    if (!data.riskToken) {
        throw new HaloApiError(500, 'INVALID_RESPONSE', '服务端未返回风控确认令牌');
    }
    return data.riskToken;
}

const bindingOwnerHeaders = (ownerKey?: string): HeadersInit | undefined => (
    ownerKey && ownerKey !== 'guest' ? { 'X-Music-Expected-Owner': ownerKey } : undefined
);

export function haloQrDeadline(value?: string, limit = Date.now() + 300_000): number {
    const announced = value ? Date.parse(value) : NaN;
    return Number.isFinite(announced) ? Math.min(announced, limit) : limit;
}

export async function cancelHaloBinding(providerId: string, opId: string, ownerKey?: string): Promise<void> {
    if (!opId) return;
    await haloFetchJson(`${ucProviderBase(providerId)}/binding/cancel`, {
        method: 'POST', headers: bindingOwnerHeaders(ownerKey),
        body: JSON.stringify({ opId }),
    }).catch(() => undefined);
}

export async function startHaloBinding(
    providerId: string,
    params: { flowId: string; serverId?: string; input?: Record<string, string> },
    ownerKey?: string,
): Promise<HaloBindingStartDto> {
    // The reservation never needs an imported session, including direct Folia form submissions.
    const input = Object.fromEntries(Object.entries(params.input ?? {}).filter(([key]) => key.toLowerCase() !== 'cookie'));
    const payload = JSON.stringify({
        flowId: params.flowId,
        ...(params.serverId ? { serverId: params.serverId } : {}),
        input,
    });
    return await haloFetchJson<HaloBindingStartDto>(`${ucProviderBase(providerId)}/binding/start`, {
        method: 'POST', headers: bindingOwnerHeaders(ownerKey),
        body: payload,
    });
}

export async function pollHaloBinding(providerId: string, opId: string, ownerKey?: string, signal?: AbortSignal): Promise<HaloBindingPollDto> {
    return await haloFetchJson<HaloBindingPollDto>(
        `${ucProviderBase(providerId)}/binding/poll?opId=${encodeURIComponent(opId)}`,
        { cache: 'no-store', headers: bindingOwnerHeaders(ownerKey), signal },
    );
}

export async function confirmHaloBinding(
    providerId: string,
    params: { opId: string; riskToken?: string; input?: Record<string, string>; previousBindingId?: string | null },
    ownerKey?: string,
): Promise<HaloBindingConfirmDto> {
    const confirmed = await haloFetchJson<HaloBindingConfirmDto>(`${ucProviderBase(providerId)}/binding/confirm`, {
        method: 'POST', headers: bindingOwnerHeaders(ownerKey), mode: 'same-origin', redirect: 'manual', cache: 'no-store',
        body: JSON.stringify({
            opId: params.opId,
            ...(params.riskToken ? { riskToken: params.riskToken } : {}),
            input: params.input && Object.keys(params.input).length > 0 ? params.input : {},
        }),
    });
    // Never hand the previous binding to the profile refresh on an incomplete Cookie response.
    if (params.input?.cookie && (confirmed?.status !== 'ACTIVE' || confirmed.provider !== providerId
        || typeof confirmed.bindingId !== 'string' || !confirmed.bindingId.trim()
        || confirmed.bindingId === params.previousBindingId)) {
        throw new HaloApiError(502, 'INVALID_RESPONSE', '未能确认 Cookie 绑定状态');
    }
    return confirmed;
}

const DEFAULT_QR_HELPER_PATH = '/plugins/plugin-ncm/assets/static/mini-player/qr.js';
let qrModPromise: Promise<{ toDataURL: (text: string, opts?: Record<string, unknown>) => Promise<string> }> | null = null;

export async function renderHaloQrDataUrl(text: string): Promise<string> {
    if (!qrModPromise) {
        const helperUrl = DEFAULT_QR_HELPER_PATH;
        qrModPromise = (import(/* @vite-ignore */ helperUrl) as Promise<{
            toDataURL: (value: string, opts?: Record<string, unknown>) => Promise<string>;
        }>).catch(err => {
            qrModPromise = null;
            throw err;
        });
    }
    const mod = await qrModPromise;
    return await mod.toDataURL(text, { width: 240, margin: 2 });
}
