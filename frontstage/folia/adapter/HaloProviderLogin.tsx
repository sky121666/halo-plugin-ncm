// AGPL-3.0 · Unified in-page multi-method provider login pane for Folia's native LoginWindow
// Supports QR, 2-step SMS, PASSWORD, and ADMIN_MANAGED_SERVER forms dynamically from backend authFlows.

import React, { useCallback, useEffect, useId, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { ExternalLink, Eye, EyeOff, KeyRound, Loader2, QrCode, RefreshCw, Smartphone } from 'lucide-react';
import type { LibraryLoginCompletion } from '../library/core/account/account.contract';
import type { LoginCaseKind } from '../types/loginFailure';
import type { OnlineProviderId } from '../types/onlineMusic';
import type { LoginScene } from '../components/login/window/loginView';
import { Button, FIELD_CLASS, Segmented, Select, Toggle } from '../components/modal/settings/kit';
import { useKitReducedMotion } from '../components/modal/settings/kit/motion';
import { getHaloRuntimeConfig, HaloApiError } from './haloApi';
import {
    cancelHaloBinding,
    confirmHaloBinding,
    defaultFlowFieldValues,
    flowRequiresServer,
    formatCompactFlowLabel,
    formatHaloAuthFieldLabel,
    formatHaloAuthFieldPlaceholder,
    getFlowConfirmFields,
    getFlowStartFields,
    getHaloProviderDescriptor,
    getHaloProviderDescriptorVersion,
    hasVerboseFlowHint,
    isHaloCountryCodeField,
    isHaloPhoneField,
    isHaloSensitiveField,
    isHaloSmsConfirmField,
    issueHaloRiskAck,
    listHaloManagedServers,
    normalizeHaloAuthFieldValue,
    pollHaloBinding,
    renderHaloQrDataUrl,
    startHaloBindingWithRetry,
    subscribeHaloProviderDescriptors,
    type HaloAuthFlowDto,
    type HaloUcNasServerDto,
} from './haloAuthFlows';

export interface HaloLoginPaneResult {
    active: boolean;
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

type QrPhase = 'idle' | 'loading' | 'waiting' | 'scanned' | 'confirming' | 'expired' | 'error';

function flowIcon(kind: string): React.ReactNode {
    if (kind === 'QR') return <QrCode size={13} className="shrink-0 opacity-80" />;
    if (kind === 'SMS') return <Smartphone size={13} className="shrink-0 opacity-80" />;
    return <KeyRound size={13} className="shrink-0 opacity-80" />;
}

function formatErrorMessage(err: unknown, fallback: string): string {
    if (err instanceof HaloApiError) {
        return err.message || `${fallback} (${err.status})`;
    }
    if (err instanceof Error && err.message) {
        return err.message;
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

export function useHaloLoginPane(params: {
    enabled: boolean;
    isOpen: boolean;
    done: boolean;
    providerId: OnlineProviderId | null;
    providerLabel: string;
    onComplete: (providerId: OnlineProviderId, values: Record<string, string>) => Promise<LibraryLoginCompletion>;
}): HaloLoginPaneResult | null {
    const { enabled, isOpen, done, providerId, providerLabel, onComplete } = params;
    const reduced = useKitReducedMotion();
    const riskLabelId = useId();

    // Re-render whenever entry.ts refreshes /music/v1/providers descriptors.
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
    const active = Boolean(enabled && isOpen && providerId);
    const flows = desc?.authFlows ?? [];
    const canBind = Boolean(desc?.effective?.canBind);
    const isAuthenticated = cfg.authenticated || Boolean(desc?.effective?.ownerKey && desc.effective.ownerKey !== 'guest');

    const [selectedFlowId, setSelectedFlowId] = useState('');
    const currentFlow: HaloAuthFlowDto | null = useMemo(() => {
        if (flows.length === 0) return null;
        return flows.find(f => f.id === selectedFlowId) ?? flows[0]!;
    }, [flows, selectedFlowId]);

    const needsServer = Boolean(desc && currentFlow && flowRequiresServer(desc, currentFlow));
    const isQr = currentFlow?.kind === 'QR';
    const isSms = currentFlow?.kind === 'SMS';

    // Managed NAS servers
    const [servers, setServers] = useState<HaloUcNasServerDto[]>([]);
    const [serversLoading, setServersLoading] = useState(false);
    const [serverId, setServerId] = useState('');

    // Form fields & security flags
    const [values, setValues] = useState<Record<string, string>>({});
    const [revealed, setRevealed] = useState<Record<string, boolean>>({});
    const [riskAck, setRiskAck] = useState(false);

    // QR state
    const [qrPhase, setQrPhase] = useState<QrPhase>('idle');
    const [qrImage, setQrImage] = useState('');
    const [qrNickname, setQrNickname] = useState<string | null>(null);
    const [qrHint, setQrHint] = useState<string | null>(null);
    const [qrFailedKind, setQrFailedKind] = useState<LoginCaseKind | null>(null);
    const [qrNonce, setQrNonce] = useState(0);

    // SMS / Password / Server form state
    const [smsOpId, setSmsOpId] = useState<string | null>(null);
    const [smsNotice, setSmsNotice] = useState<string | null>(null);
    const [smsCooldownUntil, setSmsCooldownUntil] = useState(0);
    const [smsSecondsLeft, setSmsSecondsLeft] = useState(0);
    const [sendingSms, setSendingSms] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [formError, setFormError] = useState<string | null>(null);

    // Active reservation tracking for strict cleanup on switch/close/unmount
    const activeOpRef = useRef<{ providerId: string; opId: string } | null>(null);
    const pollTimerRef = useRef<number | null>(null);
    const turnRef = useRef(0);

    const stopPolling = useCallback(() => {
        if (pollTimerRef.current !== null) {
            window.clearInterval(pollTimerRef.current);
            pollTimerRef.current = null;
        }
    }, []);

    const releaseActiveOp = useCallback(() => {
        stopPolling();
        const op = activeOpRef.current;
        activeOpRef.current = null;
        if (op) {
            void cancelHaloBinding(op.providerId, op.opId);
        }
    }, [stopPolling]);

    const clearTransientState = useCallback((nextFlow: HaloAuthFlowDto | null) => {
        releaseActiveOp();
        setValues(nextFlow ? defaultFlowFieldValues(nextFlow) : {});
        setRevealed({});
        setQrPhase('idle');
        setQrImage('');
        setQrNickname(null);
        setQrHint(null);
        setQrFailedKind(null);
        setSmsOpId(null);
        setSmsNotice(null);
        setSmsCooldownUntil(0);
        setSmsSecondsLeft(0);
        setSendingSms(false);
        setSubmitting(false);
        setFormError(null);
    }, [releaseActiveOp]);

    // Reset when dialog closes or provider changes (never disturb the post-login flood animation)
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
        const firstFlow = desc?.authFlows?.[0] ?? null;
        setSelectedFlowId(firstFlow?.id ?? '');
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
    }, [active, done, providerId, desc?.id, desc?.serverModel, canBind, clearTransientState]);

    // Cleanup on unmount
    useEffect(() => () => {
        turnRef.current += 1;
        releaseActiveOp();
    }, [releaseActiveOp]);

    // SMS resend countdown tick
    useEffect(() => {
        if (smsCooldownUntil <= Date.now()) {
            setSmsSecondsLeft(0);
            return undefined;
        }
        const update = () => {
            const left = Math.max(0, Math.ceil((smsCooldownUntil - Date.now()) / 1000));
            setSmsSecondsLeft(left);
        };
        update();
        const timer = window.setInterval(update, 1000);
        return () => window.clearInterval(timer);
    }, [smsCooldownUntil]);

    const finalizeConfirmed = useCallback(async (pid: OnlineProviderId, bindingId: string, myTurn: number) => {
        activeOpRef.current = null;
        stopPolling();
        setValues({});
        setRevealed({});
        setSmsOpId(null);
        const completion = await onComplete(pid, { __haloConfirmedBindingId: bindingId });
        if (turnRef.current !== myTurn) return;
        if (completion.outcome === 'refresh-failed') {
            setFormError('已绑定成功，但读取账号资料失败，请稍后刷新页面。');
            setQrPhase('error');
            setQrHint('已绑定成功，但读取账号资料失败，请稍后刷新。');
            setQrFailedKind('D');
        }
    }, [onComplete, stopPolling]);

    // Switch flow tab
    const handleSelectFlow = useCallback((flowId: string) => {
        if (flowId === currentFlow?.id || submitting || sendingSms) return;
        turnRef.current += 1;
        const nextFlow = flows.find(f => f.id === flowId) ?? null;
        setSelectedFlowId(flowId);
        clearTransientState(nextFlow);
    }, [currentFlow?.id, flows, submitting, sendingSms, clearTransientState]);

    // Auto-start QR when selecting a fixed-upstream QR flow (or refreshing)
    const startQrFlow = useCallback(async (pid: OnlineProviderId, flow: HaloAuthFlowDto, srvId?: string) => {
        const myTurn = ++turnRef.current;
        releaseActiveOp();
        setQrPhase('loading');
        setQrNickname(null);
        setQrHint(null);
        setQrFailedKind(null);
        setFormError(null);
        try {
            let riskToken: string | undefined;
            if (flow.requiresUpstreamServer) {
                riskToken = await issueHaloRiskAck(pid);
                if (turnRef.current !== myTurn) return;
            }
            const started = await startHaloBindingWithRetry(pid, {
                flowId: flow.id,
                serverId: srvId || undefined,
            });
            if (turnRef.current !== myTurn) {
                if (started.opId) void cancelHaloBinding(pid, started.opId);
                return;
            }
            if (!started.opId) {
                throw new HaloApiError(500, 'INVALID_RESPONSE', '服务端未返回登录会话 ID');
            }
            activeOpRef.current = { providerId: pid, opId: started.opId };

            let dataUrl = '';
            if (started.qrImageDataUrl && started.qrImageDataUrl.startsWith('data:image/')) {
                dataUrl = started.qrImageDataUrl;
            } else if (started.qrUrl) {
                dataUrl = await renderHaloQrDataUrl(started.qrUrl);
            }
            if (turnRef.current !== myTurn) return;
            if (!dataUrl) {
                throw new HaloApiError(500, 'INVALID_RESPONSE', '未获取到有效二维码');
            }
            setQrImage(dataUrl);
            setQrPhase('waiting');

            let pollingInFlight = false;
            const opId = started.opId;
            pollTimerRef.current = window.setInterval(() => {
                if (pollingInFlight || turnRef.current !== myTurn) return;
                pollingInFlight = true;
                void pollHaloBinding(pid, opId)
                    .then(async res => {
                        if (turnRef.current !== myTurn) return;
                        if (res.nickname) setQrNickname(res.nickname);
                        if (res.state === 'WAITING') {
                            setQrPhase('waiting');
                            setQrHint(null);
                            return;
                        }
                        if (res.state === 'SCANNED') {
                            setQrPhase('scanned');
                            setQrHint(res.nickname ? `${res.nickname} · 请在手机上确认` : '请在手机上确认登录');
                            return;
                        }
                        if (res.state === 'CONFIRMED') {
                            stopPolling();
                            setQrPhase('confirming');
                            setQrHint(null);
                            try {
                                const confirmed = await confirmHaloBinding(pid, { opId, riskToken });
                                if (turnRef.current !== myTurn) return;
                                await finalizeConfirmed(pid, confirmed.bindingId ?? '', myTurn);
                            } catch (err) {
                                if (turnRef.current !== myTurn) return;
                                activeOpRef.current = null;
                                void cancelHaloBinding(pid, opId);
                                setQrPhase('error');
                                setQrFailedKind(classifyFailureKind(err));
                                setQrHint(formatErrorMessage(err, '确认登录失败'));
                            }
                            return;
                        }
                        if (res.state === 'EXPIRED') {
                            stopPolling();
                            activeOpRef.current = null;
                            setQrPhase('expired');
                            setQrFailedKind('A');
                            setQrHint(res.failureHint || res.message || '二维码已过期，请刷新');
                            return;
                        }
                        if (res.state === 'TRANSIENT_ERROR') {
                            setQrHint(res.message || res.failureHint || '网络波动，正在重试…');
                            return;
                        }
                        stopPolling();
                        activeOpRef.current = null;
                        setQrPhase('error');
                        setQrFailedKind('C');
                        setQrHint(res.failureHint || res.message || '登录未完成，请重试');
                    })
                    .catch(err => {
                        if (turnRef.current !== myTurn) return;
                        if (err instanceof HaloApiError && err.status === 410) {
                            stopPolling();
                            activeOpRef.current = null;
                            setQrPhase('expired');
                            setQrFailedKind('A');
                            setQrHint('二维码已过期，请刷新');
                        }
                    })
                    .finally(() => {
                        pollingInFlight = false;
                    });
            }, POLL_INTERVAL_MS);
        } catch (err) {
            if (turnRef.current !== myTurn) return;
            setQrPhase('error');
            setQrFailedKind(classifyFailureKind(err));
            setQrHint(formatErrorMessage(err, '获取二维码失败'));
        }
    }, [finalizeConfirmed, releaseActiveOp, stopPolling]);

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
            setFormError('请先选择服务器');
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
            const started = await startHaloBindingWithRetry(providerId, {
                flowId: currentFlow.id,
                serverId: needsServer ? serverId : undefined,
                input,
            });
            if (turnRef.current !== myTurn) {
                if (started.opId) void cancelHaloBinding(providerId, started.opId);
                return;
            }
            if (!started.opId) {
                throw new HaloApiError(500, 'INVALID_RESPONSE', '服务端未返回验证码会话 ID');
            }
            activeOpRef.current = { providerId, opId: started.opId };
            setSmsOpId(started.opId);
            setSmsNotice(started.message || '验证码已发送');
            setSmsCooldownUntil(Date.now() + SMS_COOLDOWN_SEC * 1000);
        } catch (err) {
            if (turnRef.current !== myTurn) return;
            setSmsOpId(null);
            setFormError(formatErrorMessage(err, '发送验证码失败'));
        } finally {
            if (turnRef.current === myTurn) setSendingSms(false);
        }
    }, [providerId, currentFlow, sendingSms, submitting, smsSecondsLeft, needsServer, serverId, values, releaseActiveOp]);

    const handleFormSubmit = useCallback(async (ev?: React.FormEvent) => {
        ev?.preventDefault();
        if (!providerId || !currentFlow || submitting || sendingSms) return;
        if (needsServer && !serverId) {
            setFormError('请先选择服务器');
            return;
        }
        if (currentFlow.requiresUpstreamServer && !riskAck) {
            setFormError('请先同意加密托管凭据');
            return;
        }

        const allFields = currentFlow.fields ?? [];
        const input: Record<string, string> = {};
        for (const f of allFields) {
            const val = normalizeHaloAuthFieldValue(f, values[f] ?? '');
            if (!val) {
                setFormError(`请填写${formatHaloAuthFieldLabel(f)}`);
                return;
            }
            input[f] = val;
        }

        if (isSms && !smsOpId) {
            setFormError('请先点击发送验证码');
            return;
        }

        const myTurn = ++turnRef.current;
        setSubmitting(true);
        setFormError(null);
        let createdOpId: string | null = isSms ? smsOpId : null;
        try {
            let riskToken: string | undefined;
            if (currentFlow.requiresUpstreamServer) {
                riskToken = await issueHaloRiskAck(providerId);
                if (turnRef.current !== myTurn) return;
            }
            if (!isSms) {
                releaseActiveOp();
                const started = await startHaloBindingWithRetry(providerId, {
                    flowId: currentFlow.id,
                    serverId: needsServer ? serverId : undefined,
                    input,
                });
                if (turnRef.current !== myTurn) {
                    if (started.opId) void cancelHaloBinding(providerId, started.opId);
                    return;
                }
                if (!started.opId) {
                    throw new HaloApiError(500, 'INVALID_RESPONSE', '服务端未返回登录会话 ID');
                }
                createdOpId = started.opId;
                activeOpRef.current = { providerId, opId: started.opId };
            }
            const confirmed = await confirmHaloBinding(providerId, {
                opId: createdOpId!,
                riskToken,
                input,
            });
            if (turnRef.current !== myTurn) return;
            await finalizeConfirmed(providerId, confirmed.bindingId ?? '', myTurn);
        } catch (err) {
            if (turnRef.current !== myTurn) return;
            if (createdOpId) {
                activeOpRef.current = null;
                void cancelHaloBinding(providerId, createdOpId);
            }
            if (isSms) {
                setSmsOpId(null);
                setSmsNotice(null);
                const rawMsg = formatErrorMessage(err, '验证码登录失败');
                setFormError(`${rawMsg}（请重新获取验证码后再试）`);
            } else {
                setFormError(formatErrorMessage(err, '登录失败'));
            }
        } finally {
            if (turnRef.current === myTurn) setSubmitting(false);
        }
    }, [providerId, currentFlow, submitting, sendingSms, needsServer, serverId, riskAck, values, isSms, smsOpId, releaseActiveOp, finalizeConfirmed]);

    if (!active || !providerId) return null;

    if (done) {
        return {
            active: true,
            tileScene: 'reading',
            rings: false,
            codeImage: qrImage,
            failedKind: null,
            scanned: Boolean(isQr),
            confirmed: true,
            message: null,
        };
    }

    const ucUrl = `/uc/music?provider=${encodeURIComponent(providerId)}`;
    const loginRedirectUrl = `/login?redirect=${encodeURIComponent(window.location.pathname + window.location.search + window.location.hash)}`;

    const flowSwitcher = flows.length > 1 && canBind ? (
        <div className="mb-3.5 max-w-full">
            <Segmented
                value={currentFlow?.id ?? ''}
                disabled={submitting || sendingSms || qrPhase === 'confirming'}
                options={flows.map(f => ({
                    value: f.id,
                    label: formatCompactFlowLabel(f),
                    icon: flowIcon(f.kind),
                }))}
                onChange={handleSelectFlow}
            />
        </div>
    ) : null;

    const ucFooterLink = (
        <a
            href={ucUrl}
            target="_blank"
            rel="noopener noreferrer"
            className="st-t-fast ml-auto inline-flex h-8 items-center gap-1 rounded-lg px-2 text-xs text-[color:var(--st-t3)] transition-colors hover:bg-[var(--st-fill)] hover:text-[color:var(--st-t1)]"
        >
            个人中心
            <ExternalLink size={12} />
        </a>
    );

    // 1. Descriptor still loading
    if (!desc) {
        return {
            active: true,
            tileScene: 'preparing',
            rings: false,
            codeImage: '',
            failedKind: null,
            scanned: false,
            confirmed: false,
            message: (
                <div className="flex min-h-[200px] min-w-0 flex-1 flex-col justify-center">
                    <h3 className="text-lg font-semibold text-[color:var(--st-t1)]">正在加载音源信息…</h3>
                </div>
            ),
        };
    }

    // 2. Guest (unauthenticated on Halo)
    if (!isAuthenticated) {
        return {
            active: true,
            tileScene: 'form',
            rings: false,
            codeImage: '',
            failedKind: null,
            scanned: false,
            confirmed: false,
            message: (
                <div className="flex min-h-[200px] min-w-0 flex-1 flex-col">
                    <div className="min-w-0 flex-1">
                        <h3 className="text-xl font-semibold leading-7">请先登录站点账号</h3>
                        <p className="mt-1.5 text-[13px] leading-5 text-[color:var(--st-t2)]">
                            登录 Halo 后即可在此使用扫码、手机验证码或账号密码绑定 {providerLabel}。
                        </p>
                    </div>
                    <div className="mt-4 flex flex-wrap items-center gap-2">
                        <Button variant="primary" onClick={() => { window.location.assign(loginRedirectUrl); }}>
                            前往登录
                        </Button>
                    </div>
                </div>
            ),
        };
    }

    // 3. Authenticated but no bind permission
    if (!canBind || flows.length === 0 || !currentFlow) {
        return {
            active: true,
            tileScene: 'form',
            rings: false,
            codeImage: '',
            failedKind: null,
            scanned: false,
            confirmed: false,
            message: (
                <div className="flex min-h-[200px] min-w-0 flex-1 flex-col">
                    <div className="min-w-0 flex-1">
                        <h3 className="text-xl font-semibold leading-7">
                            {flows.length === 0 ? '暂不支持绑定' : '暂无绑定权限'}
                        </h3>
                        <p className="mt-1.5 text-[13px] leading-5 text-[color:var(--st-t2)]">
                            {flows.length === 0
                                ? `${providerLabel} 未声明可用的登录方式。`
                                : '管理员当前未对你的角色开放该音源的个人账号绑定。'}
                        </p>
                    </div>
                    <div className="mt-4 flex flex-wrap items-center gap-2">
                        {cfg.isAdmin && (
                            <Button onClick={() => { window.open(cfg.consoleUrl, '_blank', 'noopener,noreferrer'); }}>
                                后台配置
                            </Button>
                        )}
                        {ucFooterLink}
                    </div>
                </div>
            ),
        };
    }

    // 4. QR flow (reuses Folia's native 200x200 LoginTile + concentric rings)
    if (isQr) {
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
                    setFormError('请先选择服务器');
                    return;
                }
                if (currentFlow.requiresUpstreamServer && !riskAck) {
                    setFormError('请先同意加密托管凭据');
                    return;
                }
                void startQrFlow(providerId, currentFlow, serverId);
            } else {
                setQrNonce(n => n + 1);
            }
        };

        const headline = qrPhase === 'loading'
            ? '正在获取二维码…'
            : qrPhase === 'scanned'
                ? '已扫码，请在手机确认'
                : qrPhase === 'confirming'
                    ? '正在完成登录…'
                    : qrPhase === 'expired'
                        ? '二维码已过期'
                        : qrPhase === 'error'
                            ? '二维码获取失败'
                            : qrPhase === 'idle'
                                ? formatCompactFlowLabel(currentFlow)
                                : `使用${formatCompactFlowLabel(currentFlow)}`;

        return {
            active: true,
            tileScene,
            rings: qrPhase === 'waiting',
            codeImage: qrImage,
            failedKind: qrFailedKind,
            onRefreshCode: qrPhase === 'expired' ? refreshQr : undefined,
            scanned: qrPhase === 'scanned',
            confirmed: qrPhase === 'confirming',
            message: (
                <div className="flex min-h-[200px] min-w-0 flex-1 flex-col">
                    {flowSwitcher}
                    <div className="login-in min-w-0 flex-1">
                        <h3 className="text-xl font-semibold leading-7 [overflow-wrap:anywhere]">{headline}</h3>
                        {hasVerboseFlowHint(currentFlow) && qrPhase !== 'error' && qrPhase !== 'expired' && (
                            <p className="mt-1 text-xs leading-5 text-[color:var(--st-t3)]">{currentFlow.label}</p>
                        )}
                        {qrNickname && qrPhase === 'scanned' && (
                            <p className="mt-1.5 text-[13px] leading-5 text-[color:var(--st-t1)]">{qrNickname}</p>
                        )}
                        {qrHint && (qrPhase === 'error' || qrPhase === 'expired' || qrPhase === 'waiting') && (
                            <div
                                className={`mt-3 rounded-lg px-2.5 py-2 text-xs leading-[18px] [overflow-wrap:anywhere] ${
                                    qrPhase === 'error'
                                        ? 'border border-[color:var(--st-err)]/40 bg-[color-mix(in_srgb,var(--st-err)_12%,transparent)] text-[color:var(--st-err)]'
                                        : 'bg-[var(--st-fill)] text-[color:var(--st-t2)]'
                                }`}
                            >
                                {qrHint}
                            </div>
                        )}
                        {flows.length > 1 && qrPhase === 'error' && (
                            <p className="mt-2 text-xs text-[color:var(--st-t3)]">
                                也可点击上方切换其他登录方式。
                            </p>
                        )}
                        {needsServer && (
                            <div className="mt-3 space-y-2.5">
                                <Select
                                    value={serverId}
                                    name="服务器"
                                    disabled={serversLoading || qrPhase === 'loading'}
                                    options={servers.map(s => ({
                                        value: s.serverId,
                                        label: s.hostHint && s.hostHint !== s.displayName ? `${s.displayName} (${s.hostHint})` : s.displayName,
                                    }))}
                                    onChange={setServerId}
                                />
                                {currentFlow.requiresUpstreamServer && (
                                    <div className="flex items-center gap-2.5">
                                        <Toggle checked={riskAck} onChange={setRiskAck} labelledBy={riskLabelId} />
                                        <span id={riskLabelId} className="text-xs text-[color:var(--st-t2)]">
                                            同意加密保存凭据且仅本人可用
                                        </span>
                                    </div>
                                )}
                            </div>
                        )}
                        {formError && (
                            <div className="mt-2.5 rounded-lg border border-[color:var(--st-err)]/40 bg-[color-mix(in_srgb,var(--st-err)_12%,transparent)] px-2.5 py-1.5 text-xs text-[color:var(--st-err)]">
                                {formError}
                            </div>
                        )}
                    </div>
                    <div className="mt-4 flex min-h-8 flex-wrap items-center gap-2">
                        {(qrPhase === 'expired' || qrPhase === 'error' || (needsServer && qrPhase === 'idle')) && (
                            <Button variant="primary" onClick={refreshQr}>
                                <RefreshCw size={13} />
                                {qrPhase === 'idle' ? '获取二维码' : '刷新二维码'}
                            </Button>
                        )}
                        {qrPhase === 'waiting' && (
                            <Button variant="quiet" onClick={refreshQr}>
                                <RefreshCw size={13} />
                                刷新
                            </Button>
                        )}
                        {ucFooterLink}
                    </div>
                </div>
            ),
        };
    }

    // 5. SMS / PASSWORD / SERVER_FORM flows
    const allFields = currentFlow.fields ?? [];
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
        && (!currentFlow.requiresUpstreamServer || riskAck)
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
        tileScene: submitting ? 'reading' : 'form',
        rings: false,
        codeImage: '',
        failedKind: null,
        scanned: false,
        confirmed: submitting,
        message: (
            <form
                onSubmit={ev => { void handleFormSubmit(ev); }}
                className="flex min-h-[200px] min-w-0 flex-1 flex-col"
            >
                <button type="submit" hidden aria-hidden="true" disabled={!canSubmitForm} />
                {flowSwitcher}
                {noServers ? (
                    <div className="min-w-0 flex-1">
                        <h3 className="text-lg font-semibold leading-7">暂无可用服务器</h3>
                        <p className="mt-1.5 text-[13px] leading-5 text-[color:var(--st-t2)]">
                            需先由管理员在后台注册托管服务器后才能连接。
                        </p>
                        <div className="mt-4 flex items-center gap-2">
                            {cfg.isAdmin && (
                                <Button variant="primary" onClick={() => { window.open(cfg.consoleUrl, '_blank', 'noopener,noreferrer'); }}>
                                    前往添加
                                </Button>
                            )}
                            {ucFooterLink}
                        </div>
                    </div>
                ) : (
                    <>
                        <div className="w-full max-w-[360px] flex-1 space-y-2.5">
                            {flows.length === 1 && (
                                <h3 className="text-lg font-semibold leading-6">{formatCompactFlowLabel(currentFlow)}</h3>
                            )}
                            {hasVerboseFlowHint(currentFlow) && (
                                <p className="text-xs leading-4 text-[color:var(--st-t3)]">{currentFlow.label}</p>
                            )}

                            {needsServer && (
                                <div className="block text-xs text-[color:var(--st-t2)]">
                                    <span className="mb-1 block">服务器</span>
                                    <Select
                                        value={serverId}
                                        name="服务器"
                                        disabled={serversLoading || submitting || sendingSms}
                                        options={servers.map(s => ({
                                            value: s.serverId,
                                            label: s.hostHint && s.hostHint !== s.displayName
                                                ? `${s.displayName} (${s.hostHint})`
                                                : s.displayName,
                                        }))}
                                        onChange={setServerId}
                                    />
                                </div>
                            )}

                            {pairPhoneRow && countryField && phoneField && (
                                <div className="block text-xs text-[color:var(--st-t2)]">
                                    <span className="mb-1 block">{formatHaloAuthFieldLabel(phoneField)}</span>
                                    <div className="flex items-center gap-2">
                                        <div className={`${FIELD_CLASS} flex w-[76px] shrink-0 items-center px-2`}>
                                            <span className="mr-0.5 select-none text-[color:var(--st-t3)]">+</span>
                                            <input
                                                type="text"
                                                inputMode="numeric"
                                                aria-label={formatHaloAuthFieldLabel(countryField)}
                                                value={values[countryField] ?? '86'}
                                                onChange={e => setFieldValue(countryField, e.target.value)}
                                                disabled={submitting || sendingSms}
                                                spellCheck={false}
                                                autoComplete="tel-country-code"
                                                className="w-full min-w-0 bg-transparent text-[13px] text-[color:var(--st-t1)] outline-none disabled:cursor-not-allowed"
                                            />
                                        </div>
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
                                            className={`${FIELD_CLASS} min-w-0 flex-1 px-2.5 disabled:cursor-not-allowed disabled:opacity-40`}
                                        />
                                    </div>
                                </div>
                            )}

                            {otherFields.map(field => {
                                const sensitive = isHaloSensitiveField(field);
                                const isShown = Boolean(revealed[field]);
                                const isPhone = isHaloPhoneField(field);
                                return (
                                    <label key={field} className="block text-xs text-[color:var(--st-t2)]">
                                        <span className="mb-1 block">{formatHaloAuthFieldLabel(field)}</span>
                                        {sensitive ? (
                                            <div className={`${FIELD_CLASS} flex w-full items-center pr-1`}>
                                                <input
                                                    type={isShown ? 'text' : 'password'}
                                                    value={values[field] ?? ''}
                                                    onChange={e => setFieldValue(field, e.target.value)}
                                                    placeholder={formatHaloAuthFieldPlaceholder(field)}
                                                    disabled={submitting || sendingSms}
                                                    spellCheck={false}
                                                    autoComplete="off"
                                                    className="h-full min-w-0 flex-1 bg-transparent px-2.5 text-[13px] text-[color:var(--st-t1)] outline-none placeholder:text-[color:var(--st-t3)] disabled:cursor-not-allowed"
                                                />
                                                <button
                                                    type="button"
                                                    tabIndex={-1}
                                                    aria-label={isShown ? '隐藏' : '显示'}
                                                    onClick={() => setRevealed(prev => ({ ...prev, [field]: !prev[field] }))}
                                                    className="grid h-6 w-6 shrink-0 place-items-center rounded text-[color:var(--st-t3)] hover:text-[color:var(--st-t1)]"
                                                >
                                                    {isShown ? <EyeOff size={13} /> : <Eye size={13} />}
                                                </button>
                                            </div>
                                        ) : (
                                            <input
                                                type={isPhone ? 'tel' : 'text'}
                                                inputMode={isPhone ? 'tel' : undefined}
                                                value={values[field] ?? ''}
                                                onChange={e => setFieldValue(field, e.target.value)}
                                                placeholder={formatHaloAuthFieldPlaceholder(field)}
                                                disabled={submitting || sendingSms}
                                                spellCheck={false}
                                                autoComplete={isPhone ? 'tel' : 'off'}
                                                className={`${FIELD_CLASS} w-full px-2.5 disabled:cursor-not-allowed disabled:opacity-40`}
                                            />
                                        )}
                                    </label>
                                );
                            })}

                            {isSms && smsConfirmFields.map((field, idx) => (
                                <label key={field} className="block text-xs text-[color:var(--st-t2)]">
                                    <span className="mb-1 block">{formatHaloAuthFieldLabel(field)}</span>
                                    <div className="flex items-center gap-2">
                                        <input
                                            type="text"
                                            inputMode="numeric"
                                            value={values[field] ?? ''}
                                            onChange={e => setFieldValue(field, e.target.value)}
                                            placeholder={formatHaloAuthFieldPlaceholder(field)}
                                            disabled={submitting}
                                            spellCheck={false}
                                            autoComplete="one-time-code"
                                            className={`${FIELD_CLASS} min-w-0 flex-1 px-2.5 tabular-nums disabled:cursor-not-allowed disabled:opacity-40`}
                                        />
                                        {idx === 0 && (
                                            <Button
                                                disabled={!canSendSms}
                                                onClick={() => { void handleSendSms(); }}
                                            >
                                                {sendingSms && <Loader2 size={13} className={reduced ? undefined : 'animate-spin'} />}
                                                {smsSecondsLeft > 0 ? `${smsSecondsLeft}s` : smsOpId ? '重发' : '发送验证码'}
                                            </Button>
                                        )}
                                    </div>
                                </label>
                            ))}

                            {currentFlow.requiresUpstreamServer ? (
                                <div className="flex items-center gap-2.5 pt-1">
                                    <Toggle
                                        checked={riskAck}
                                        onChange={setRiskAck}
                                        disabled={submitting || sendingSms}
                                        labelledBy={riskLabelId}
                                    />
                                    <span id={riskLabelId} className="text-xs leading-4 text-[color:var(--st-t2)]">
                                        同意加密保存凭据且仅本人可用
                                    </span>
                                </div>
                            ) : (
                                <p className="pt-0.5 text-[11px] leading-4 text-[color:var(--st-t3)]">
                                    凭据由站点加密保存，仅本人可用。
                                </p>
                            )}

                            {smsNotice && !formError && (
                                <p className="text-xs leading-4 text-[color:var(--st-t2)]">{smsNotice}</p>
                            )}

                            {formError && (
                                <div className="rounded-lg border border-[color:var(--st-err)]/40 bg-[color-mix(in_srgb,var(--st-err)_12%,transparent)] px-2.5 py-2 text-xs leading-[18px] text-[color:var(--st-err)] [overflow-wrap:anywhere]">
                                    {formError}
                                </div>
                            )}
                        </div>

                        <div className="mt-4 flex min-h-8 flex-wrap items-center gap-2">
                            <Button
                                variant="primary"
                                disabled={!canSubmitForm}
                                onClick={() => { void handleFormSubmit(); }}
                            >
                                {submitting && <Loader2 size={14} className={reduced ? undefined : 'animate-spin'} />}
                                {submitting ? '登录中…' : '登录'}
                            </Button>
                            {ucFooterLink}
                        </div>
                    </>
                )}
            </form>
        ),
    };
}
