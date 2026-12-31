// AGPL-3.0 · Low-noise multi-method provider login pane integrated into Folia's native LoginWindow
// Uses backend authFlows for QR, 2-step SMS, passwords, Cookie imports and managed servers.

import React, { useCallback, useEffect, useId, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { useTranslation } from 'react-i18next';
import { motion } from 'framer-motion';
import { ChevronDown, Eye, EyeOff, Key, KeyRound, Loader2, QrCode, RefreshCw, Server, ShieldCheck, Smartphone, type LucideIcon } from 'lucide-react';
import type { LibraryLoginCompletion } from '../library/core/account/account.contract';
import { PROVIDER_LOGIN_SCANNED_LIMIT_MS } from '../library/core/account/providerLoginSession.service';
import type { LoginCaseKind } from '../types/loginFailure';
import type { OnlineProviderId } from '../types/onlineMusic';
import type { LoginScene } from '../components/login/window/loginView';
import { Toggle } from '../components/modal/settings/kit';
import { kitTransition, useKitReducedMotion } from '../components/modal/settings/kit/motion';
import { getHaloRuntimeConfig, HaloApiError } from './haloApi';
import { getHaloSourcePolicy } from './haloSourcePolicy';
import { cookieLoginCopy, cookieLoginError } from './haloCookieLogin';
import { HaloWebLoginDiagnostics } from './HaloWebLoginDiagnostics';
import {
    createHaloWebLoginAttempt,
    isHaloLoginExpired,
    supportsHaloWebLoginSelfCheck,
    trackHaloLoginProfile,
    type HaloWebLoginAttempt,
} from './haloWebLoginSelfCheck';
import {
    cancelHaloBinding,
    confirmHaloBinding,
    defaultFlowFieldValues,
    flowRequiresServer,
    formatCompactFlowLabel,
    formatHaloAuthFieldLabel,
    formatHaloAuthFieldPlaceholder,
    formatQrHeadline,
    getFlowConfirmFields,
    getFlowStartFields,
    getHaloProviderDescriptor,
    getHaloProviderDescriptorVersion,
    haloQrDeadline,
    isHaloCountryCodeField,
    isHaloPhoneField,
    isHaloSensitiveField,
    isHaloSmsConfirmField,
    issueHaloRiskAck,
    listHaloManagedServers,
    normalizeHaloAuthFieldValue,
    pollHaloBinding,
    renderHaloQrDataUrl,
    startHaloBinding,
    subscribeHaloProviderDescriptors,
    type HaloAuthFlowDto,
    type HaloUcNasServerDto,
} from './haloAuthFlows';

export interface HaloLoginPaneResult {
    active: boolean;
    /** Hide the 200x200 left placeholder slab on form / notice views so content centers cleanly. */
    hideTile: boolean;
    tileScene: LoginScene;
    rings: boolean;
    codeImage: string;
    failedKind: LoginCaseKind | null;
    onRefreshCode?: () => void;
    scanned: boolean;
    confirmed: boolean;
    message: React.ReactNode;
}

const POLL_INTERVAL_MS = 1800;
const SMS_COOLDOWN_SEC = 60;
const NO_FLOWS: readonly HaloAuthFlowDto[] = [];

type QrPhase = 'idle' | 'loading' | 'waiting' | 'scanned' | 'confirming' | 'expired' | 'expired-after-scan' | 'error';

const GLASS_FIELD_CLASS = [
    'flex h-11 w-full items-center rounded-xl border border-[var(--st-line)]',
    'bg-[color-mix(in_srgb,var(--st-fill)_74%,transparent)]',
    'transition-[border-color,background-color,box-shadow] duration-150',
    'focus-within:border-[color-mix(in_srgb,var(--login-pc)_72%,transparent)]',
    'focus-within:bg-[var(--st-fill)]',
    'focus-within:shadow-[0_0_0_3px_color-mix(in_srgb,var(--login-pc)_16%,transparent)]',
].join(' ');

const RAW_INPUT_CLASS = [
    'h-full min-w-0 flex-1 bg-transparent text-[16px] sm:text-[13.5px] text-[color:var(--st-t1)]',
    'outline-none placeholder:text-[color:var(--st-t3)]',
    'disabled:cursor-not-allowed disabled:opacity-50',
].join(' ');

function localizeHaloLoginGuardMessage(message: string): string {
    if (message.includes('Private LAN address rejected')) {
        return '该服务器为内网地址，请在后台开启「允许内网」并配置对应 CIDR 白名单';
    }
    if (message.includes("outside server's approved CIDR allowlist")) {
        return '目标内网地址不在已配置的内网 CIDR 白名单内，请检查后台服务器设置';
    }
    if (message.includes('Blocked reserved/loopback/metadata IP')) {
        return '目标为回环、保留或元数据地址，安全策略禁止访问';
    }
    return message;
}

export function formatHaloLoginErrorMessage(err: unknown, fallback: string): string {
    if (err instanceof HaloApiError) {
        const msg = err.message?.trim();
        return msg ? localizeHaloLoginGuardMessage(msg) : `${fallback} (${err.status})`;
    }
    if (err instanceof Error && err.message.trim()) {
        return localizeHaloLoginGuardMessage(err.message);
    }
    return fallback;
}

function classifyFailureKind(err: unknown): LoginCaseKind {
    if (err instanceof HaloApiError) {
        if (err.status === 401 || err.status === 403) return 'C';
        if (err.status === 408 || err.status === 410) return 'A';
        if (err.status >= 500 || err.status === 0) return 'D';
    }
    return 'B';
}

export function resolveFlowTabIcon(flow: Pick<HaloAuthFlowDto, 'id' | 'kind'>): LucideIcon {
    switch (flow.kind) {
        case 'QR':
            return QrCode;
        case 'SMS':
            return Smartphone;
        case 'PASSWORD':
            return KeyRound;
        case 'COOKIE':
            return Key;
        case 'SERVER_FORM':
            return /key|token/i.test(flow.id) ? Key : KeyRound;
        default:
            return Server;
    }
}

export function shouldShowFlowTabIcons(flows: readonly HaloAuthFlowDto[]): boolean {
    if (flows.length > 3) return false;
    const distinctKinds = new Set(flows.map(f => f.kind));
    return distinctKinds.size > 1 || flows.some(f => f.kind === 'SERVER_FORM');
}

const FlowTabs: React.FC<{
    flows: readonly HaloAuthFlowDto[];
    value: string;
    fill?: boolean;
    disabled?: boolean;
    onChange: (flowId: string) => void;
}> = ({ flows, value, fill = false, disabled = false, onChange }) => {
    const tabMarkId = useId();
    const reduced = useKitReducedMotion();
    const compact = flows.length >= 4;
    const showIcons = shouldShowFlowTabIcons(flows);

    return (
        <div
            role="tablist"
            aria-label="登录方式"
            className={[
                fill ? 'flex w-full' : 'inline-flex max-w-full',
                'flex-nowrap items-center overflow-x-auto rounded-xl border border-[var(--st-line)]',
                'bg-[color-mix(in_srgb,var(--st-fill)_68%,transparent)] p-[3px]',
                '[scrollbar-width:none] [&::-webkit-scrollbar]:hidden',
                disabled ? 'pointer-events-none opacity-50' : '',
            ].join(' ')}
        >
            {flows.map(flow => {
                const selected = flow.id === value;
                const text = formatCompactFlowLabel(flow, flows);
                const FlowIcon = showIcons ? resolveFlowTabIcon(flow) : null;
                return (
                    <button
                        key={flow.id}
                        type="button"
                        role="tab"
                        aria-selected={selected}
                        disabled={disabled}
                        onClick={() => { if (!selected) onChange(flow.id); }}
                        className={[
                            'relative inline-flex h-10 sm:h-7 shrink-0 items-center justify-center whitespace-nowrap rounded-[9px] transition-colors duration-150',
                            'focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-[var(--login-pc)]',
                            fill ? 'min-w-max flex-1 px-1 sm:min-w-0 sm:px-2' : (compact ? 'px-2 sm:px-2.5' : 'px-3'),
                            compact ? 'text-[12px]' : 'text-[12.5px]',
                            selected
                                ? 'font-medium text-[color:var(--st-t1)]'
                                : 'font-normal text-[color:var(--st-t3)] hover:text-[color:var(--st-t2)]',
                        ].join(' ')}
                    >
                        {selected && (
                            <motion.span
                                layoutId={tabMarkId}
                                layoutDependency={value}
                                transition={kitTransition('move', reduced)}
                                className="absolute inset-0 rounded-[9px] bg-[var(--st-raise)]"
                                style={{
                                    boxShadow: '0 1px 3px rgba(0, 0, 0, 0.22), inset 0 0.5px 0 rgba(255, 255, 255, 0.08)',
                                }}
                            />
                        )}
                        <span className="relative inline-flex min-w-0 items-center justify-center gap-1.5 tracking-[-0.005em]">
                            {FlowIcon && <FlowIcon size={13} strokeWidth={1.9} className="shrink-0 opacity-85" aria-hidden="true" />}
                            <span className="truncate">{text}</span>
                        </span>
                    </button>
                );
            })}
        </div>
    );
};

const BrandActionButton: React.FC<{
    ready: boolean;
    busy?: boolean;
    label: string;
    fullWidth?: boolean;
    onClick: () => void;
    buttonRef?: React.Ref<HTMLButtonElement>;
    icon?: React.ReactNode;
}> = ({ ready, busy = false, label, fullWidth = true, onClick, buttonRef, icon }) => {
    const reduced = useKitReducedMotion();
    const active = ready && !busy;

    return (
        <button
            ref={buttonRef}
            type="button"
            disabled={!active}
            onClick={onClick}
            style={active ? {
                background: 'var(--login-pc)',
                color: 'var(--login-on-pc)',
                boxShadow: '0 10px 24px -10px color-mix(in srgb, var(--login-pc) 70%, transparent)',
            } : undefined}
            className={[
                'inline-flex items-center justify-center gap-1.5 rounded-xl font-medium tracking-[0.01em]',
                'transition-[transform,filter,background-color,color,box-shadow,border-color] duration-150',
                fullWidth ? 'h-11 w-full text-[13.5px]' : 'h-9 px-4 text-[13px]',
                active
                    ? 'cursor-pointer hover:brightness-110 active:scale-[0.985]'
                    : 'cursor-not-allowed border border-[var(--st-line)] bg-[color-mix(in_srgb,var(--st-fill)_68%,transparent)] text-[color:var(--st-t3)]',
            ].join(' ')}
        >
            {busy ? <Loader2 size={14} className={reduced ? undefined : 'animate-spin'} /> : icon}
            <span>{label}</span>
        </button>
    );
};

export function useHaloLoginPane(params: {
    enabled: boolean;
    isOpen: boolean;
    done: boolean;
    providerId: OnlineProviderId | null;
    providerLabel: string;
    tileAnchorRef?: (el: HTMLElement | null) => void;
    onComplete: (providerId: OnlineProviderId, values: Record<string, string>) => Promise<LibraryLoginCompletion>;
}): HaloLoginPaneResult | null {
    const { enabled, isOpen, done, providerId, providerLabel, tileAnchorRef, onComplete } = params;
    const reduced = useKitReducedMotion();
    const riskLabelId = useId();
    const cookieHintId = useId();

    const descVersion = useSyncExternalStore(
        subscribeHaloProviderDescriptors,
        getHaloProviderDescriptorVersion,
        getHaloProviderDescriptorVersion,
    );
    const desc = useMemo(
        () => (enabled && providerId ? getHaloProviderDescriptor(providerId) : null),
        [enabled, providerId, descVersion],
    );

    const cfg = getHaloRuntimeConfig();
    const ownerKey = desc?.effective?.ownerKey ?? cfg.ownerKey;
    const active = Boolean(enabled && isOpen && providerId);
    const canBind = Boolean(desc?.effective?.canBind);
    const isAuthenticated = cfg.authenticated || Boolean(desc?.effective?.ownerKey && desc.effective.ownerKey !== 'guest');

    const policy = providerId ? getHaloSourcePolicy(providerId) : undefined;
    const qrLogin = policy?.qrLogin;
    const { i18n } = useTranslation();
    const cookieCopy = cookieLoginCopy(i18n?.language);
    const cookieInput = useRef<HTMLInputElement>(null);
    const [hasCookie, setHasCookie] = useState(false);
    const [channelReadRetry, setChannelReadRetry] = useState(0);
    const channelRead = useMemo(() => active && qrLogin && canBind && isAuthenticated
        ? { policy: qrLogin, apiBase: cfg.apiBase, ownerKey } : null,
    [active, providerId, qrLogin, canBind, isAuthenticated, cfg.apiBase, ownerKey, channelReadRetry]);
    const [channelAvailability, setChannelAvailability] = useState<{
        read: NonNullable<typeof channelRead>; flows?: HaloAuthFlowDto[]; error?: string;
    } | null>(null);
    const currentChannels = channelAvailability?.read === channelRead ? channelAvailability : null;
    const announcedFlows = currentChannels?.flows;
    const flows = qrLogin ? announcedFlows ?? NO_FLOWS : desc?.authFlows ?? NO_FLOWS;
    const offersCookie = Boolean(policy?.cookieLogin && flows.some(flow => flow.kind === 'COOKIE'));

    useEffect(() => {
        if (!channelRead) return;
        const controller = new AbortController();
        void Promise.resolve().then(async () => {
            if (controller.signal.aborted) return;
            try {
                const flows = await channelRead.policy.readFlows(channelRead.apiBase, channelRead.ownerKey, controller.signal);
                if (!controller.signal.aborted) setChannelAvailability({ read: channelRead, flows });
            } catch (error) {
                if (controller.signal.aborted) return;
                setChannelAvailability({ read: channelRead, error: channelRead.policy.describeReadError(error) });
            }
        });
        return () => controller.abort();
    }, [channelRead]);

    const needsRebind = desc?.effective?.bindingStatus === 'REBIND_REQUIRED';
    const previousFlowId = needsRebind ? desc?.effective?.authFlowId : null;
    const initialFlow = flows.find(flow => flow.id === previousFlowId) ?? flows[0] ?? null;
    // LoginScreen stays mounted. Ignore the previous choice on the very first render of
    // a new opening or account, before the auto-QR effect can start a reservation.
    const flowScope = useMemo(() => ({ active, providerId, ownerKey }), [active, providerId, ownerKey]);
    const [selection, setSelection] = useState<{ scope: typeof flowScope; id: string } | null>(null);
    const selectedFlowId = selection?.scope === flowScope ? selection.id : null;
    const currentFlow = flows.find(flow => flow.id === selectedFlowId) ?? initialFlow;

    const needsServer = Boolean(desc && currentFlow && flowRequiresServer(desc, currentFlow));
    const isQr = currentFlow?.kind === 'QR';
    const isSms = currentFlow?.kind === 'SMS';
    const isCookie = currentFlow?.kind === 'COOKIE';
    const needsConsent = isCookie || Boolean(currentFlow?.requiresUpstreamServer);

    const [servers, setServers] = useState<HaloUcNasServerDto[]>([]);
    const [serversLoading, setServersLoading] = useState(false);
    const [serverId, setServerId] = useState('');

    const [values, setValues] = useState<Record<string, string>>({});
    const [revealed, setRevealed] = useState<Record<string, boolean>>({});
    const [riskAck, setRiskAck] = useState(false);

    const [qrPhase, setQrPhase] = useState<QrPhase>('idle');
    const [qrImage, setQrImage] = useState('');
    const [qrNickname, setQrNickname] = useState<string | null>(null);
    const [qrHint, setQrHint] = useState<string | null>(null);
    const [qrFailedKind, setQrFailedKind] = useState<LoginCaseKind | null>(null);
    const [qrNonce, setQrNonce] = useState(0);
    const [qrAttempt, setQrAttempt] = useState<HaloWebLoginAttempt | null>(null);

    const [smsOpId, setSmsOpId] = useState<string | null>(null);
    const [smsNotice, setSmsNotice] = useState<string | null>(null);
    const [smsCooldownUntil, setSmsCooldownUntil] = useState(0);
    const [smsSecondsLeft, setSmsSecondsLeft] = useState(0);
    const [sendingSms, setSendingSms] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [formError, setFormError] = useState<string | null>(null);

    const activeOpRef = useRef<{ providerId: string; opId: string; ownerKey?: string } | null>(null);
    const pollTimerRef = useRef<number | null>(null);
    const qrExpiryTimerRef = useRef<number | null>(null);
    const pollControllerRef = useRef<AbortController | null>(null);
    const stopProfileTrackingRef = useRef<(() => void) | null>(null);
    const turnRef = useRef(0);
    const pendingQrStartRef = useRef<Promise<void> | null>(null);
    const pendingCancelRef = useRef<Promise<void> | null>(null);

    const stopPolling = useCallback(() => {
        if (pollTimerRef.current !== null) {
            window.clearInterval(pollTimerRef.current);
            pollTimerRef.current = null;
        }
        if (qrExpiryTimerRef.current !== null) {
            window.clearTimeout(qrExpiryTimerRef.current);
            qrExpiryTimerRef.current = null;
        }
        pollControllerRef.current?.abort();
        pollControllerRef.current = null;
    }, []);

    const releaseActiveOp = useCallback(() => {
        stopPolling();
        stopProfileTrackingRef.current?.();
        stopProfileTrackingRef.current = null;
        const op = activeOpRef.current;
        activeOpRef.current = null;
        if (op) {
            const canceled = cancelHaloBinding(op.providerId, op.opId, op.ownerKey);
            pendingCancelRef.current = canceled;
            void canceled.then(() => {
                if (pendingCancelRef.current === canceled) pendingCancelRef.current = null;
            });
        }
    }, [stopPolling]);

    const clearTransientState = useCallback((nextFlow: HaloAuthFlowDto | null) => {
        releaseActiveOp();
        setValues(nextFlow ? defaultFlowFieldValues(nextFlow) : {});
        if (cookieInput.current) cookieInput.current.value = '';
        setHasCookie(false);
        setRevealed({});
        setQrPhase('idle');
        setQrImage('');
        setQrNickname(null);
        setQrHint(null);
        setQrFailedKind(null);
        setQrAttempt(null);
        setSmsOpId(null);
        setSmsNotice(null);
        setSmsCooldownUntil(0);
        setSmsSecondsLeft(0);
        setSendingSms(false);
        setSubmitting(false);
        setFormError(null);
    }, [releaseActiveOp]);

    useEffect(() => {
        if (done) return;
        turnRef.current += 1;
        if (!active || !providerId) {
            clearTransientState(null);
            setRiskAck(false);
            setServers([]);
            setServerId('');
            return;
        }
        const firstFlow = qrLogin ? null : initialFlow;
        setSelection(firstFlow ? { scope: flowScope, id: firstFlow.id } : null);
        setRiskAck(false);
        clearTransientState(firstFlow);
        if (desc?.serverModel === 'ADMIN_MANAGED_SERVER' && canBind) {
            const myTurn = turnRef.current;
            setServersLoading(true);
            void listHaloManagedServers(providerId)
                .then(list => {
                    if (turnRef.current !== myTurn) return;
                    setServers(list);
                    setServerId(list[0]?.serverId ?? '');
                })
                .catch(() => {
                    if (turnRef.current !== myTurn) return;
                    setServers([]);
                    setServerId('');
                })
                .finally(() => {
                    if (turnRef.current === myTurn) setServersLoading(false);
                });
        } else {
            setServers([]);
            setServerId('');
            setServersLoading(false);
        }
    }, [active, done, providerId, flowScope, desc?.id, desc?.serverModel, qrLogin, canBind, clearTransientState]);

    useEffect(() => () => {
        turnRef.current += 1;
        releaseActiveOp();
    }, [releaseActiveOp]);

    useEffect(() => {
        if (smsCooldownUntil <= Date.now()) {
            setSmsSecondsLeft(0);
            return undefined;
        }
        const update = () => {
            setSmsSecondsLeft(Math.max(0, Math.ceil((smsCooldownUntil - Date.now()) / 1000)));
        };
        update();
        const timer = window.setInterval(update, 1000);
        return () => window.clearInterval(timer);
    }, [smsCooldownUntil]);

    const finalizeConfirmed = useCallback(async (
        pid: OnlineProviderId, bindingId: string, myTurn: number, attempt?: HaloWebLoginAttempt,
    ) => {
        activeOpRef.current = null;
        stopPolling();
        setValues({});
        setRevealed({});
        setSmsOpId(null);
        const profileStarted = Date.now();
        const stopTracking = attempt && bindingId && supportsHaloWebLoginSelfCheck(pid)
            ? trackHaloLoginProfile(pid, ownerKey, bindingId, attempt) : null;
        stopProfileTrackingRef.current = stopTracking;
        const completion = await onComplete(pid, { __haloConfirmedBindingId: bindingId }).catch(error => {
            if (attempt && !attempt.has('profile')) attempt.recordError('profile', error, profileStarted);
            return null;
        }).finally(() => {
            stopTracking?.();
            if (stopProfileTrackingRef.current === stopTracking) stopProfileTrackingRef.current = null;
        });
        if (turnRef.current !== myTurn) return;
        if (completion && attempt && !attempt.has('profile')) {
            attempt.record('profile', completion.outcome === 'refresh-failed' ? 'profile_refresh_failed' : 'ok', profileStarted);
        }
        if (!completion || completion.outcome === 'refresh-failed') {
            setFormError('已绑定成功，读取账号资料失败，请刷新页面。');
            setQrPhase('error');
            setQrHint('已绑定成功，读取账号资料失败。');
            setQrFailedKind('D');
        }
    }, [onComplete, ownerKey, stopPolling]);

    const handleSelectFlow = useCallback((flowId: string) => {
        if (flowId === currentFlow?.id || submitting || sendingSms) return;
        turnRef.current += 1;
        const nextFlow = flows.find(f => f.id === flowId) ?? null;
        if (isCookie || nextFlow?.kind === 'COOKIE') setRiskAck(false);
        setSelection({ scope: flowScope, id: flowId });
        clearTransientState(nextFlow);
    }, [currentFlow?.id, isCookie, flows, flowScope, submitting, sendingSms, clearTransientState]);

    const startQrFlow = useCallback(async (pid: OnlineProviderId, flow: HaloAuthFlowDto, srvId?: string) => {
        const myTurn = ++turnRef.current;
        releaseActiveOp();
        const attempt = createHaloWebLoginAttempt(pid);
        if (announcedFlows) attempt.recordChannels(announcedFlows, flow.id);
        setQrAttempt(attempt);
        setQrPhase('loading');
        setQrImage('');
        setQrNickname(null);
        setQrHint(null);
        setQrFailedKind(null);
        setFormError(null);

        let scanned = false;
        const expire = () => {
            if (turnRef.current !== myTurn) return;
            if (scanned) attempt.expireAfterScan();
            turnRef.current += 1;
            releaseActiveOp();
            setQrImage('');
            setQrPhase(scanned ? 'expired-after-scan' : 'expired');
            setQrFailedKind('A');
            setQrHint(null);
        };
        // Effects can be replayed and an abandoned POST can take time to return its opId.
        // Only the current turn may start, after the previous reservation has been released.
        await Promise.all([pendingQrStartRef.current, pendingCancelRef.current]);
        if (turnRef.current !== myTurn) return;
        const createStarted = Date.now();
        try {
            let riskToken: string | undefined;
            if (flow.requiresUpstreamServer) {
                riskToken = await issueHaloRiskAck(pid);
                if (turnRef.current !== myTurn) return;
            }
            const request = startHaloBinding(pid, {
                flowId: flow.id,
                serverId: srvId || undefined,
            }, ownerKey).then(async response => {
                if (turnRef.current !== myTurn) {
                    if (response?.opId) await cancelHaloBinding(pid, response.opId, ownerKey);
                    return null;
                }
                if (!response?.opId) {
                    throw new HaloApiError(500, 'INVALID_RESPONSE', '未返回登录会话');
                }
                activeOpRef.current = { providerId: pid, opId: response.opId, ownerKey };
                return response;
            });
            const settled = request.then(() => undefined, () => undefined);
            pendingQrStartRef.current = settled;
            const started = await request.finally(() => {
                if (pendingQrStartRef.current === settled) pendingQrStartRef.current = null;
            });
            if (!started || turnRef.current !== myTurn) return;
            let slotDeadline = haloQrDeadline(started.slotDeadline);
            let scanDeadline: number | null = null;
            const deadline = () => Math.min(slotDeadline, scanDeadline ?? Infinity);
            const armExpiry = () => {
                if (qrExpiryTimerRef.current !== null) window.clearTimeout(qrExpiryTimerRef.current);
                const remaining = deadline() - Date.now();
                if (remaining <= 0) expire();
                else qrExpiryTimerRef.current = window.setTimeout(expire, remaining);
            };
            armExpiry();
            if (turnRef.current !== myTurn) return;

            let dataUrl = '';
            if (started.qrImageDataUrl && started.qrImageDataUrl.startsWith('data:image/')) {
                dataUrl = started.qrImageDataUrl;
            } else if (started.qrUrl) {
                dataUrl = await renderHaloQrDataUrl(started.qrUrl);
            }
            if (turnRef.current !== myTurn) return;
            if (!dataUrl) {
                throw new HaloApiError(500, 'INVALID_RESPONSE', '未获取到二维码');
            }
            if (Date.now() >= deadline()) {
                expire();
                return;
            }
            attempt.record('create', 'ok', createStarted);
            setQrImage(dataUrl);
            setQrPhase('waiting');

            let pollingInFlight = false;
            let consecutiveErrors = 0;
            const opId = started.opId;
            const pollController = new AbortController();
            pollControllerRef.current = pollController;
            pollTimerRef.current = window.setInterval(() => {
                if (turnRef.current !== myTurn) return;
                if (Date.now() >= deadline()) {
                    expire();
                    return;
                }
                if (pollingInFlight) return;
                pollingInFlight = true;
                const pollStarted = Date.now();
                void pollHaloBinding(pid, opId, ownerKey, pollController.signal)
                    .then(async res => {
                        if (turnRef.current !== myTurn) return;
                        if (Date.now() >= deadline()) {
                            expire();
                            return;
                        }
                        attempt.recordPoll(res, pollStarted);
                        if (res.state === 'SCANNED' || res.state === 'CONFIRMED') scanned = true;
                        const nextSlotDeadline = haloQrDeadline(res.slotDeadline, slotDeadline);
                        const nextScanDeadline = res.state === 'SCANNED' ? scanDeadline ?? Date.now() + PROVIDER_LOGIN_SCANNED_LIMIT_MS
                            : res.state === 'WAITING' ? null : scanDeadline;
                        if (nextSlotDeadline !== slotDeadline || nextScanDeadline !== scanDeadline) {
                            slotDeadline = nextSlotDeadline;
                            scanDeadline = nextScanDeadline;
                            armExpiry();
                            if (turnRef.current !== myTurn) return;
                        }
                        consecutiveErrors = 0;
                        if (res.nickname) setQrNickname(res.nickname);
                        if (res.state === 'WAITING') {
                            setQrPhase('waiting');
                            setQrHint(null);
                            return;
                        }
                        if (res.state === 'SCANNED') {
                            setQrPhase('scanned');
                            setQrHint(null);
                            return;
                        }
                        if (res.state === 'CONFIRMED') {
                            stopPolling();
                            setQrPhase('confirming');
                            setQrHint(null);
                            const confirmStarted = Date.now();
                            try {
                                const confirmed = await confirmHaloBinding(pid, { opId, riskToken }, ownerKey);
                                if (turnRef.current !== myTurn) return;
                                attempt.record('confirm', 'ok', confirmStarted);
                                await finalizeConfirmed(pid, confirmed.bindingId ?? '', myTurn, attempt);
                            } catch (err) {
                                if (turnRef.current !== myTurn) return;
                                attempt.recordError('confirm', err, confirmStarted);
                                if (err instanceof HaloApiError && err.status === 410) {
                                    expire();
                                    return;
                                }
                                releaseActiveOp();
                                setQrPhase('error');
                                setQrFailedKind(classifyFailureKind(err));
                                setQrHint(err instanceof HaloApiError && err.status === 429 && offersCookie
                                    ? cookieCopy.qrLimited : formatHaloLoginErrorMessage(err, '确认失败'));
                            }
                            return;
                        }
                        if (res.state === 'EXPIRED') {
                            expire();
                            return;
                        }
                        if (res.state === 'TRANSIENT_ERROR') {
                            setQrHint(res.message || res.failureHint || '网络波动，正在重试…');
                            return;
                        }
                        releaseActiveOp();
                        setQrPhase('error');
                        setQrFailedKind('C');
                        setQrHint(res.failureHint || res.message || '登录未完成');
                    })
                    .catch(err => {
                        if (turnRef.current !== myTurn) return;
                        attempt.recordError('poll', err, pollStarted);
                        if (err instanceof HaloApiError && err.status === 410) {
                            activeOpRef.current = null;
                            expire();
                            return;
                        }
                        if (err instanceof HaloApiError && err.status === 429 && offersCookie) {
                            releaseActiveOp();
                            setQrImage('');
                            setQrPhase('error');
                            setQrFailedKind(classifyFailureKind(err));
                            setQrHint(cookieCopy.qrLimited);
                            return;
                        }
                        if (err instanceof HaloApiError && (err.status === 401 || err.status === 403)) {
                            releaseActiveOp();
                            setQrPhase('error');
                            setQrFailedKind('C');
                            setQrHint(formatHaloLoginErrorMessage(err, '登录状态已失效，请刷新页面'));
                            return;
                        }
                        consecutiveErrors += 1;
                        if (consecutiveErrors >= 3) {
                            setQrHint('网络波动，正在重试…');
                        }
                    })
                    .finally(() => {
                        pollingInFlight = false;
                    });
            }, POLL_INTERVAL_MS);
        } catch (err) {
            if (turnRef.current !== myTurn) return;
            attempt.recordError('create', err, createStarted);
            if (isHaloLoginExpired(err)) {
                expire();
                return;
            }
            releaseActiveOp();
            setQrPhase('error');
            setQrFailedKind(classifyFailureKind(err));
            setQrHint(err instanceof HaloApiError && err.status === 429 && offersCookie
                ? cookieCopy.qrLimited : formatHaloLoginErrorMessage(err, '获取二维码失败'));
        }
    }, [announcedFlows, finalizeConfirmed, ownerKey, releaseActiveOp, stopPolling, offersCookie, cookieCopy]);

    useEffect(() => {
        if (!active || done || !providerId || !canBind || !currentFlow || currentFlow.kind !== 'QR') return;
        if (currentFlow.requiresUpstreamServer || desc?.serverModel === 'ADMIN_MANAGED_SERVER') return;
        void startQrFlow(providerId, currentFlow);
    }, [active, done, providerId, canBind, currentFlow?.id, currentFlow?.kind, currentFlow?.requiresUpstreamServer, desc?.serverModel, qrNonce, startQrFlow]);

    const setFieldValue = useCallback((field: string, nextVal: string) => {
        setValues(prev => ({ ...prev, [field]: nextVal }));
        setFormError(null);
        if (isSms && !isHaloSmsConfirmField(field) && smsOpId) {
            releaseActiveOp();
            setSmsOpId(null);
            setSmsNotice(null);
            setSmsCooldownUntil(0);
            setSmsSecondsLeft(0);
        }
    }, [isSms, smsOpId, releaseActiveOp]);

    const handleSendSms = useCallback(async () => {
        if (!providerId || !currentFlow || sendingSms || submitting || smsSecondsLeft > 0) return;
        if (needsServer && !serverId) {
            setFormError('请选择服务器');
            return;
        }
        const startFields = getFlowStartFields(currentFlow);
        const input: Record<string, string> = {};
        for (const f of startFields) {
            const val = normalizeHaloAuthFieldValue(f, values[f] ?? '');
            if (!val) {
                setFormError(`请填写${formatHaloAuthFieldLabel(f)}`);
                return;
            }
            input[f] = val;
        }
        const myTurn = ++turnRef.current;
        releaseActiveOp();
        setSendingSms(true);
        setFormError(null);
        setSmsNotice(null);
        try {
            const started = await startHaloBinding(providerId, {
                flowId: currentFlow.id,
                serverId: needsServer ? serverId : undefined,
                input,
            }, ownerKey);
            if (turnRef.current !== myTurn) {
                if (started.opId) void cancelHaloBinding(providerId, started.opId, ownerKey);
                return;
            }
            if (!started.opId) {
                throw new HaloApiError(500, 'INVALID_RESPONSE', '未返回验证码会话');
            }
            activeOpRef.current = { providerId, opId: started.opId, ownerKey };
            setSmsOpId(started.opId);
            setSmsNotice('验证码已发送');
            setSmsCooldownUntil(Date.now() + SMS_COOLDOWN_SEC * 1000);
        } catch (err) {
            if (turnRef.current !== myTurn) return;
            setSmsOpId(null);
            setValues(prev => {
                const next = { ...prev };
                for (const k of Object.keys(next)) {
                    if (isHaloSensitiveField(k) || isHaloSmsConfirmField(k)) delete next[k];
                }
                return next;
            });
            setRevealed({});
            setFormError(formatHaloLoginErrorMessage(err, '发送失败'));
        } finally {
            if (turnRef.current === myTurn) setSendingSms(false);
        }
    }, [providerId, currentFlow, sendingSms, submitting, smsSecondsLeft, needsServer, serverId, values, ownerKey, releaseActiveOp]);

    const handleFormSubmit = useCallback(async (ev?: React.FormEvent) => {
        ev?.preventDefault();
        if (!providerId || !currentFlow || submitting || sendingSms) return;
        if (needsServer && !serverId) {
            setFormError('请选择服务器');
            return;
        }
        if (needsConsent && !riskAck) {
            setFormError(isCookie ? cookieCopy.consent : '请先同意站点加密保存登录信息');
            return;
        }
        const input: Record<string, string> = {};
        if (isCookie) {
            const cookie = policy?.cookieLogin?.normalize(cookieInput.current?.value ?? '');
            if (cookieInput.current) cookieInput.current.value = '';
            setHasCookie(false);
            if (!cookie) {
                setFormError(cookieCopy.invalid);
                return;
            }
            input.cookie = cookie;
        }
        for (const f of isCookie ? [] : currentFlow.fields ?? []) {
            const val = normalizeHaloAuthFieldValue(f, values[f] ?? '');
            if (!val) {
                setFormError(`请填写${formatHaloAuthFieldLabel(f)}`);
                return;
            }
            input[f] = val;
        }
        if (isSms && !smsOpId) {
            setFormError('请先获取验证码');
            return;
        }

        const myTurn = ++turnRef.current;
        setSubmitting(true);
        setFormError(null);
        let createdOpId: string | null = isSms ? smsOpId : null;
        try {
            let riskToken: string | undefined;
            if (needsConsent) {
                riskToken = await issueHaloRiskAck(providerId);
                if (turnRef.current !== myTurn) return;
            }
            if (!isSms) {
                releaseActiveOp();
                // A switch away from QR can leave its start or cancellation in flight.
                await Promise.all([pendingQrStartRef.current, pendingCancelRef.current]);
                if (turnRef.current !== myTurn) return;
                const started = await startHaloBinding(providerId, {
                    flowId: currentFlow.id,
                    serverId: needsServer ? serverId : undefined,
                    input: isCookie ? undefined : input,
                }, ownerKey);
                if (turnRef.current !== myTurn) {
                    if (started.opId) void cancelHaloBinding(providerId, started.opId, ownerKey);
                    return;
                }
                if (!started.opId) {
                    throw new HaloApiError(500, 'INVALID_RESPONSE', '未返回登录会话');
                }
                createdOpId = started.opId;
                activeOpRef.current = { providerId, opId: started.opId, ownerKey };
                if (isCookie && (started.flowId !== currentFlow.id || !started.immediateConfirmReady)) {
                    throw new HaloApiError(502, 'INVALID_RESPONSE', cookieCopy.unavailable);
                }
            }
            const confirmed = await confirmHaloBinding(providerId, {
                opId: createdOpId!,
                riskToken,
                input,
                previousBindingId: desc?.effective?.bindingId,
            }, ownerKey);
            if (turnRef.current !== myTurn) return;
            await finalizeConfirmed(providerId, confirmed.bindingId ?? '', myTurn);
        } catch (err) {
            if (turnRef.current !== myTurn) return;
            if (createdOpId) releaseActiveOp();
            setValues(prev => {
                const next = { ...prev };
                for (const k of Object.keys(next)) {
                    if (isHaloSensitiveField(k) || isHaloSmsConfirmField(k)) delete next[k];
                }
                return next;
            });
            setRevealed({});
            if (isSms) {
                setSmsOpId(null);
                setSmsNotice(null);
                const errMsg = formatHaloLoginErrorMessage(err, '验证失败');
                setFormError(
                    smsCooldownUntil > Date.now()
                        ? `${errMsg}（倒计时结束后可重新获取验证码）`
                        : `${errMsg}，请重新获取验证码`,
                );
            } else if (isCookie) {
                setFormError(cookieLoginError(err, cookieCopy));
            } else {
                setFormError(formatHaloLoginErrorMessage(err, '登录失败'));
            }
        } finally {
            if (turnRef.current === myTurn) setSubmitting(false);
        }
    }, [providerId, ownerKey, currentFlow, desc?.effective?.bindingId, submitting, sendingSms, needsServer, serverId, needsConsent, riskAck, values,
        isCookie, cookieCopy, policy, isSms, smsOpId, smsCooldownUntil, releaseActiveOp, finalizeConfirmed]);

    if (!active || !providerId) return null;

    if (done) {
        return {
            active: true,
            hideTile: !isQr,
            tileScene: 'reading',
            rings: false,
            codeImage: qrImage,
            failedKind: null,
            scanned: Boolean(isQr),
            confirmed: true,
            message: !isQr
                ? <div className="flex min-h-[220px] flex-1 items-center justify-center"><span ref={tileAnchorRef} className="h-1 w-1" /></div>
                : null,
        };
    }

    const loginRedirectUrl = `/login?redirect=${encodeURIComponent(window.location.pathname + window.location.search + window.location.hash)}`;

    const renderServerSelect = (disabled: boolean) => (
        <div className={`${GLASS_FIELD_CLASS} relative px-3`}>
            <Server size={14} className="mr-2 shrink-0 text-[color:var(--st-t3)]" aria-hidden="true" />
            <select
                aria-label="服务器"
                value={serverId}
                disabled={disabled || serversLoading}
                onChange={e => { setServerId(e.target.value); setFormError(null); }}
                className="h-full min-w-0 flex-1 appearance-none bg-transparent pr-6 text-[16px] sm:text-[13.5px] text-[color:var(--st-t1)] outline-none disabled:cursor-not-allowed disabled:opacity-50"
            >
                {serversLoading && <option value="">加载服务器…</option>}
                {servers.map(s => (
                    <option key={s.serverId} value={s.serverId} className="bg-[var(--st-win)] text-[color:var(--st-t1)]">
                        {s.hostHint && s.hostHint !== s.displayName ? `${s.displayName} · ${s.hostHint}` : s.displayName}
                    </option>
                ))}
            </select>
            <ChevronDown size={14} className="pointer-events-none absolute right-3 text-[color:var(--st-t3)]" aria-hidden="true" />
        </div>
    );

    // 1. Descriptor still loading
    if (!desc) {
        return {
            active: true,
            hideTile: false,
            tileScene: 'preparing',
            rings: false,
            codeImage: '',
            failedKind: null,
            scanned: false,
            confirmed: false,
            message: (
                <div className="flex min-h-[200px] min-w-0 flex-1 flex-col justify-center">
                    <h3 className="text-[19px] font-semibold tracking-[-0.02em] text-[color:var(--st-t1)]">加载中…</h3>
                </div>
            ),
        };
    }

    // 2. Unauthenticated guest on Halo
    if (!isAuthenticated) {
        return {
            active: true,
            hideTile: true,
            tileScene: 'form',
            rings: false,
            codeImage: '',
            failedKind: null,
            scanned: false,
            confirmed: false,
            message: (
                <div className="mx-auto flex min-h-[220px] w-full max-w-[312px] flex-col items-center justify-center text-center">
                    <h3 className="text-[19px] font-semibold tracking-[-0.02em] text-[color:var(--st-t1)]">先登录站点账号</h3>
                    <p className="mt-1.5 text-[13px] leading-5 text-[color:var(--st-t3)]">
                        登录后即可连接 {providerLabel}
                    </p>
                    <div className="mt-5 w-full">
                        <BrandActionButton
                            ready
                            label="前往登录"
                            onClick={() => { window.location.assign(loginRedirectUrl); }}
                        />
                    </div>
                </div>
            ),
        };
    }

    // 3. Wait for this opening's channel announcement before showing or starting a method.
    if (channelRead && !announcedFlows) {
        const error = currentChannels?.error;
        return {
            active: true, hideTile: false, tileScene: error ? 'failed' : 'preparing', rings: false, codeImage: '',
            failedKind: error ? 'D' : null, scanned: false, confirmed: false,
            message: (
                <div className="flex min-h-[200px] flex-1 flex-col items-start justify-center gap-4">
                    <h3 aria-live="polite" className="text-[19px] font-semibold tracking-[-0.02em] text-[color:var(--st-t1)]">
                        {error ?? '正在读取登录方式…'}
                    </h3>
                    {error && <BrandActionButton ready fullWidth={false} label="重试" onClick={() => setChannelReadRetry(n => n + 1)} />}
                </div>
            ),
        };
    }

    // 4. Authenticated without bind permission
    if (!canBind || flows.length === 0 || !currentFlow) {
        return {
            active: true,
            hideTile: true,
            tileScene: 'form',
            rings: false,
            codeImage: '',
            failedKind: null,
            scanned: false,
            confirmed: false,
            message: (
                <div className="mx-auto flex min-h-[220px] w-full max-w-[312px] flex-col items-center justify-center text-center">
                    <h3 className="text-[19px] font-semibold tracking-[-0.02em] text-[color:var(--st-t1)]">
                        {flows.length === 0 ? '暂不支持连接' : '未开放绑定'}
                    </h3>
                    <p className="mt-1.5 text-[13px] leading-5 text-[color:var(--st-t3)]">
                        {flows.length === 0 ? '当前音源未提供登录方式' : '当前角色暂无此音源绑定权限'}
                    </p>
                    {cfg.isAdmin && flows.length > 0 && (
                        <div className="mt-5">
                            <BrandActionButton
                                ready
                                fullWidth={false}
                                label="前往配置"
                                onClick={() => { window.open(cfg.consoleUrl, '_blank', 'noopener,noreferrer'); }}
                            />
                        </div>
                    )}
                </div>
            ),
        };
    }

    // 5. QR flow
    if (isQr) {
        const expired = qrPhase === 'expired' || qrPhase === 'expired-after-scan';
        const tileScene: LoginScene = qrPhase === 'loading' || qrPhase === 'idle'
            ? (needsServer ? 'form' : 'preparing')
            : qrPhase === 'waiting'
                ? 'code'
                : qrPhase === 'scanned'
                    ? 'scanned'
                    : qrPhase === 'confirming'
                        ? 'reading'
                        : 'failed';

        const refreshQr = () => {
            if (needsServer) {
                if (!serverId) {
                    setFormError('请选择服务器');
                    return;
                }
                if (currentFlow.requiresUpstreamServer && !riskAck) {
                    setFormError('请先同意站点加密保存登录信息');
                    return;
                }
                void startQrFlow(providerId, currentFlow, serverId);
            } else {
                setQrNonce(n => n + 1);
            }
        };

        const headline = qrPhase === 'loading'
            ? '正在生成…'
            : qrPhase === 'scanned'
                ? '请在手机确认'
                : qrPhase === 'confirming'
                    ? '正在登录…'
                    : expired
                        ? qrPhase === 'expired-after-scan' ? '扫码确认已超时' : '二维码已过期'
                        : qrPhase === 'error'
                            ? '获取失败'
                            : formatQrHeadline(currentFlow, flows);

        const subtitle = qrPhase === 'waiting'
            ? '打开对应 App 扫一扫'
            : qrPhase === 'scanned' && qrNickname
                ? qrNickname
                : expired
                    ? '点击刷新重新获取'
                    : null;

        return {
            active: true,
            hideTile: false,
            tileScene,
            rings: qrPhase === 'waiting',
            codeImage: qrImage,
            failedKind: qrFailedKind,
            onRefreshCode: expired ? refreshQr : undefined,
            scanned: qrPhase === 'scanned',
            confirmed: qrPhase === 'confirming',
            message: (
                <div className="flex min-h-[200px] min-w-0 flex-1 flex-col justify-between py-0.5">
                    <div>
                        {flows.length > 1 && (
                            <div className="mb-4">
                                <FlowTabs
                                    flows={flows}
                                    value={currentFlow.id}
                                    disabled={qrPhase === 'confirming'}
                                    onChange={handleSelectFlow}
                                />
                            </div>
                        )}
                        <div key={`${currentFlow.id}:${qrPhase}`} className="login-in min-w-0">
                            <h3 className="text-[19px] font-semibold leading-7 tracking-[-0.02em] text-[color:var(--st-t1)]">
                                {headline}
                            </h3>
                            {subtitle && (
                                <p className="mt-1 text-[13px] leading-5 text-[color:var(--st-t3)]">
                                    {subtitle}
                                </p>
                            )}
                            {qrHint && (
                                <p
                                    className={[
                                        'mt-3 rounded-xl px-3 py-2 text-xs leading-[18px] [overflow-wrap:anywhere]',
                                        qrPhase === 'error'
                                            ? 'border border-[color:var(--st-err)]/30 bg-[color-mix(in_srgb,var(--st-err)_10%,transparent)] text-[color:var(--st-err)]'
                                            : 'bg-[var(--st-fill)] text-[color:var(--st-t2)]',
                                    ].join(' ')}
                                >
                                    {qrHint}
                                </p>
                            )}
                            {(qrPhase === 'error' || qrPhase === 'expired-after-scan') && supportsHaloWebLoginSelfCheck(providerId) && (
                                <HaloWebLoginDiagnostics
                                    key={`${providerId}:${ownerKey}:${turnRef.current}`}
                                    providerId={providerId}
                                    apiBase={cfg.apiBase}
                                    ownerKey={ownerKey}
                                    attempt={qrAttempt}
                                />
                            )}
                            {needsServer && (
                                <div className="mt-3 space-y-2.5">
                                    {renderServerSelect(qrPhase === 'loading')}
                                    {currentFlow.requiresUpstreamServer && (
                                        <div className="flex items-center justify-between gap-3 px-0.5 pt-0.5">
                                            <span id={riskLabelId} className="inline-flex items-center gap-1.5 text-xs text-[color:var(--st-t2)]">
                                                <ShieldCheck size={13} className="text-[color:var(--st-t3)]" />
                                                仅连接本人账号，同意站点加密保存登录信息
                                            </span>
                                            <Toggle checked={riskAck} onChange={setRiskAck} labelledBy={riskLabelId} />
                                        </div>
                                    )}
                                </div>
                            )}
                            {formError && (
                                <p className="mt-2.5 rounded-xl border border-[color:var(--st-err)]/30 bg-[color-mix(in_srgb,var(--st-err)_10%,transparent)] px-3 py-1.5 text-xs text-[color:var(--st-err)]">
                                    {formError}
                                </p>
                            )}
                        </div>
                    </div>

                    <div className="mt-4 flex min-h-9 items-center gap-2">
                        {(expired || qrPhase === 'error' || (needsServer && qrPhase === 'idle')) && (
                            <BrandActionButton
                                ready
                                fullWidth={false}
                                icon={<RefreshCw size={13} />}
                                label={qrPhase === 'idle' ? '获取二维码' : '刷新二维码'}
                                onClick={refreshQr}
                            />
                        )}
                        {qrPhase === 'waiting' && (
                            <button
                                type="button"
                                onClick={refreshQr}
                                className="inline-flex h-8 items-center gap-1.5 rounded-lg px-2.5 text-xs text-[color:var(--st-t3)] transition-colors hover:bg-[var(--st-fill)] hover:text-[color:var(--st-t1)]"
                            >
                                <RefreshCw size={12} />
                                刷新
                            </button>
                        )}
                    </div>
                </div>
            ),
        };
    }

    // 6. Leave the pasted Cookie in the masked input, outside the shared form state.
    const allFields = isCookie ? [] : currentFlow.fields ?? [];
    const countryField = allFields.find(isHaloCountryCodeField);
    const phoneField = allFields.find(isHaloPhoneField);
    const pairPhoneRow = Boolean(countryField && phoneField);
    const smsConfirmFields = getFlowConfirmFields(currentFlow);
    const otherFields = allFields.filter(f => {
        if (pairPhoneRow && (f === countryField || f === phoneField)) return false;
        if (isSms && smsConfirmFields.includes(f)) return false;
        return true;
    });

    const canSubmitForm = !submitting
        && !sendingSms
        && (!needsServer || Boolean(serverId))
        && (!needsConsent || riskAck)
        && (!isCookie || hasCookie)
        && (!isSms || Boolean(smsOpId))
        && allFields.every(f => Boolean(normalizeHaloAuthFieldValue(f, values[f] ?? '')));

    const canSendSms = !sendingSms
        && !submitting
        && smsSecondsLeft === 0
        && (!needsServer || Boolean(serverId))
        && getFlowStartFields(currentFlow).every(f => Boolean(normalizeHaloAuthFieldValue(f, values[f] ?? '')));

    const noServers = needsServer && !serversLoading && servers.length === 0;

    return {
        active: true,
        hideTile: true,
        tileScene: submitting ? 'reading' : 'form',
        rings: false,
        codeImage: '',
        failedKind: null,
        scanned: false,
        confirmed: submitting,
        message: (
            <div className="flex min-h-[224px] min-w-0 w-full flex-1 items-center justify-center sm:-mt-5">
                <form
                    onSubmit={ev => { void handleFormSubmit(ev); }}
                    className="flex min-w-0 w-full max-w-[344px] flex-col gap-3"
                >
                    <button type="submit" hidden aria-hidden="true" disabled={!canSubmitForm} />

                    {flows.length > 1 && (
                        <FlowTabs
                            fill
                            flows={flows}
                            value={currentFlow.id}
                            disabled={submitting || sendingSms}
                            onChange={handleSelectFlow}
                        />
                    )}

                    {noServers ? (
                        <div className="py-5 text-center">
                            <p className="text-[15px] font-medium text-[color:var(--st-t1)]">暂无可用服务器</p>
                            <p className="mt-1 text-xs text-[color:var(--st-t3)]">需先由管理员注册托管地址</p>
                            {cfg.isAdmin && (
                                <div className="mt-4">
                                    <BrandActionButton
                                        ready
                                        fullWidth={false}
                                        label="添加服务器"
                                        onClick={() => {
                                            const sep = cfg.consoleUrl.includes('?') ? '&' : '?';
                                            window.open(
                                                `${cfg.consoleUrl}${sep}tab=providers&registerServer=${encodeURIComponent(providerId)}`,
                                                '_blank',
                                                'noopener,noreferrer',
                                            );
                                        }}
                                    />
                                </div>
                            )}
                        </div>
                    ) : (
                        <div key={currentFlow.id} className="login-in flex flex-col gap-2.5 pt-0.5">
                            {needsRebind && isCookie && (
                                <p role="status" className="rounded-xl border border-[color:var(--st-err)]/30 bg-[color-mix(in_srgb,var(--st-err)_10%,transparent)] px-3 py-2 text-xs leading-[18px] text-[color:var(--st-err)]">
                                    {cookieCopy.reimportNotice}
                                </p>
                            )}
                            {needsServer && renderServerSelect(submitting || sendingSms)}

                            {isCookie && (
                                <>
                                    <p id={cookieHintId} className="px-1 text-xs leading-[18px] text-[color:var(--st-t2)]">{cookieCopy.hint}</p>
                                    <div className={GLASS_FIELD_CLASS}>
                                        <input
                                            ref={cookieInput}
                                            type="password"
                                            aria-label="Cookie"
                                            aria-describedby={cookieHintId}
                                            autoComplete="off"
                                            spellCheck={false}
                                            disabled={submitting}
                                            placeholder={policy?.cookieLogin ? policy.cookieLogin.requiredField + '=…' : 'Cookie'}
                                            className={`${RAW_INPUT_CLASS} px-3`}
                                            onChange={e => {
                                                setHasCookie(Boolean(e.target.value.trim()));
                                                setFormError(null);
                                            }}
                                            onPaste={e => {
                                                // Password inputs would silently join multiple lines before onChange.
                                                if (/[\r\n]/.test(e.clipboardData.getData('text/plain'))) {
                                                    e.preventDefault();
                                                    e.currentTarget.value = '';
                                                    setHasCookie(false);
                                                    setFormError(cookieCopy.invalid);
                                                }
                                            }}
                                        />
                                    </div>
                                </>
                            )}

                            {pairPhoneRow && countryField && phoneField && (
                                <div className={GLASS_FIELD_CLASS}>
                                    <div className="flex h-full w-[66px] shrink-0 items-center justify-center pl-2.5 pr-1.5">
                                        <span className="select-none text-[13px] text-[color:var(--st-t3)]">+</span>
                                        <input
                                            type="text"
                                            inputMode="numeric"
                                            aria-label={formatHaloAuthFieldLabel(countryField)}
                                            value={values[countryField] ?? '86'}
                                            onChange={e => setFieldValue(countryField, e.target.value)}
                                            disabled={submitting || sendingSms}
                                            spellCheck={false}
                                            autoComplete="tel-country-code"
                                            className="w-9 sm:w-8 bg-transparent text-center text-[16px] sm:text-[13.5px] tabular-nums text-[color:var(--st-t1)] outline-none disabled:cursor-not-allowed"
                                        />
                                    </div>
                                    <span aria-hidden="true" className="h-4 w-px shrink-0 bg-[var(--st-line2)]" />
                                    <input
                                        type="tel"
                                        inputMode="tel"
                                        aria-label={formatHaloAuthFieldLabel(phoneField)}
                                        value={values[phoneField] ?? ''}
                                        onChange={e => setFieldValue(phoneField, e.target.value)}
                                        placeholder={formatHaloAuthFieldPlaceholder(phoneField)}
                                        disabled={submitting || sendingSms}
                                        spellCheck={false}
                                        autoComplete="tel-national"
                                        className={`${RAW_INPUT_CLASS} px-3`}
                                    />
                                </div>
                            )}

                            {otherFields.map(field => {
                                const sensitive = isHaloSensitiveField(field);
                                const isShown = Boolean(revealed[field]);
                                const isPhone = isHaloPhoneField(field);
                                return (
                                    <div key={field} className={GLASS_FIELD_CLASS}>
                                        <input
                                            type={sensitive ? (isShown ? 'text' : 'password') : (isPhone ? 'tel' : 'text')}
                                            inputMode={isPhone ? 'tel' : undefined}
                                            aria-label={formatHaloAuthFieldLabel(field)}
                                            value={values[field] ?? ''}
                                            onChange={e => setFieldValue(field, e.target.value)}
                                            placeholder={formatHaloAuthFieldPlaceholder(field)}
                                            disabled={submitting || sendingSms}
                                            spellCheck={false}
                                            autoComplete={isPhone ? 'tel' : 'off'}
                                            className={`${RAW_INPUT_CLASS} ${sensitive ? 'pl-3 pr-1' : 'px-3'}`}
                                        />
                                        {sensitive && (
                                            <button
                                                type="button"
                                                tabIndex={-1}
                                                aria-label={isShown ? '隐藏' : '显示'}
                                                onClick={() => setRevealed(prev => ({ ...prev, [field]: !prev[field] }))}
                                                className="mr-1.5 grid h-8 w-8 shrink-0 place-items-center rounded-lg text-[color:var(--st-t3)] transition-colors hover:text-[color:var(--st-t1)]"
                                            >
                                                {isShown ? <EyeOff size={15} /> : <Eye size={15} />}
                                            </button>
                                        )}
                                    </div>
                                );
                            })}

                            {isSms && smsConfirmFields.map((field, idx) => (
                                <div key={field} className={GLASS_FIELD_CLASS}>
                                    <input
                                        type="text"
                                        inputMode="numeric"
                                        aria-label={formatHaloAuthFieldLabel(field)}
                                        value={values[field] ?? ''}
                                        onChange={e => setFieldValue(field, e.target.value)}
                                        placeholder={formatHaloAuthFieldPlaceholder(field)}
                                        disabled={submitting}
                                        spellCheck={false}
                                        autoComplete="one-time-code"
                                        className={`${RAW_INPUT_CLASS} px-3 tabular-nums tracking-[0.04em]`}
                                    />
                                    {idx === 0 && (
                                        <>
                                            <span aria-hidden="true" className="h-4 w-px shrink-0 bg-[var(--st-line2)]" />
                                            <button
                                                type="button"
                                                disabled={!canSendSms}
                                                onClick={() => { void handleSendSms(); }}
                                                style={canSendSms ? { color: 'var(--login-pc)' } : undefined}
                                                className={[
                                                    'inline-flex h-full shrink-0 items-center justify-center gap-1 px-3.5 text-[12.5px] font-medium tabular-nums',
                                                    'transition-opacity duration-150',
                                                    canSendSms
                                                        ? 'cursor-pointer hover:opacity-80 active:opacity-65'
                                                        : 'cursor-not-allowed text-[color:var(--st-t3)] opacity-60',
                                                ].join(' ')}
                                            >
                                                {sendingSms && <Loader2 size={12} className={reduced ? undefined : 'animate-spin'} />}
                                                {smsSecondsLeft > 0 ? `${smsSecondsLeft}s` : smsOpId ? '重发' : '获取验证码'}
                                            </button>
                                        </>
                                    )}
                                </div>
                            ))}

                            {needsConsent && (
                                <div className="flex items-center justify-between gap-3 px-0.5 pt-1">
                                    <span id={riskLabelId} className="inline-flex items-center gap-1.5 text-xs text-[color:var(--st-t2)]">
                                        <ShieldCheck size={13} className="shrink-0 text-[color:var(--st-t3)]" />
                                        {isCookie ? cookieCopy.consent : '仅连接本人账号，同意站点加密保存登录信息'}
                                    </span>
                                    <Toggle
                                        checked={riskAck}
                                        onChange={setRiskAck}
                                        disabled={submitting || sendingSms}
                                        labelledBy={riskLabelId}
                                    />
                                </div>
                            )}

                            {formError && (
                                <p role="alert" className="rounded-xl border border-[color:var(--st-err)]/30 bg-[color-mix(in_srgb,var(--st-err)_10%,transparent)] px-3 py-2 text-xs leading-[18px] text-[color:var(--st-err)] [overflow-wrap:anywhere]">
                                    {formError}
                                </p>
                            )}

                            {smsNotice && !formError && (
                                <p className="flex items-center gap-1.5 px-1 text-xs text-[color:var(--st-t2)]">
                                    <span className="h-1.5 w-1.5 rounded-full" style={{ background: 'var(--login-pc)' }} />
                                    {smsNotice}
                                </p>
                            )}

                            <div className="pt-1.5">
                                <BrandActionButton
                                    buttonRef={tileAnchorRef}
                                    ready={canSubmitForm}
                                    busy={submitting}
                                    label={isCookie ? (submitting ? cookieCopy.busy : cookieCopy.submit) : submitting ? '登录中…' : '登录'}
                                    onClick={() => { void handleFormSubmit(); }}
                                />
                            </div>
                        </div>
                    )}
                </form>
            </div>
        ),
    };
}
