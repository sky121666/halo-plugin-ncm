// AGPL-3.0 · Login-pane display for a single Halo Web self-check.

import React, { useEffect, useState } from 'react';
import { CopyButton } from '../components/modal/settings/kit/CopyButton';
import {
    createHaloWebLoginSelfCheck,
    formatHaloWebLoginSelfCheck,
    type HaloWebLoginAttempt,
    type HaloWebLoginSelfCheckResult,
} from './haloWebLoginSelfCheck';

const BINDING_LABELS: Record<HaloWebLoginSelfCheckResult['bindingStatus'], string> = {
    present: '已有本站绑定',
    absent: '尚未绑定',
    unavailable: '本站绑定暂不可用',
    'sign-in-required': '请登录本站',
    'session-changed': '本站登录已更换',
    unknown: '无法确认绑定状态',
};

export function HaloWebLoginDiagnostics({ providerId, apiBase, ownerKey, attempt }: {
    providerId: string;
    apiBase: string;
    ownerKey: string;
    attempt: HaloWebLoginAttempt | null;
}) {
    const [result, setResult] = useState<HaloWebLoginSelfCheckResult | null | undefined>();

    useEffect(() => {
        let current = true;
        const check = createHaloWebLoginSelfCheck(providerId, apiBase, ownerKey, () => current, attempt?.snapshot);
        void Promise.resolve().then(() => check.runLoginSelfCheck()).then(value => {
            if (current) setResult(value);
        });
        return () => {
            current = false;
            check.reset();
        };
    }, [providerId, apiBase, ownerKey, attempt]);

    if (result === null) return null;
    const probe = result?.backend?.probe;
    const status = !result ? '正在检查 Halo 连接…'
        : probe?.ok ? `Halo 可达 · ${BINDING_LABELS[result.bindingStatus]}`
            : probe?.error?.code === 'ETIMEDOUT' ? 'Halo 连接超时' : '无法连接 Halo';

    return (
        <div className="mt-3 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-[color:var(--st-t2)]">
            <span role="status">{status}</span>
            {result && <CopyButton text={formatHaloWebLoginSelfCheck(result)}>复制诊断</CopyButton>}
        </div>
    );
}
