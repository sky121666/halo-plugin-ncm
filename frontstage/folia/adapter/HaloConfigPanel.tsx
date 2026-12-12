// AGPL-3.0 · Halo preference sync, personal library storage & admin site-default publish panel (Settings → Integration)

import React, { useLayoutEffect, useState } from 'react';
import { Button, Group, Row, Status, Toggle, type SettingsGroupDef } from '../components/modal/settings/kit';
import {
    publishCurrentAsSiteDefaults,
    pullMyCloudConfig,
    pushMyCloudConfigOverwrite,
    resetMyCloudConfig,
    rollbackPreviousSiteDefaults,
    setHaloConfigSyncEnabled,
    useHaloConfigSync,
} from './haloConfigSync';
import { HaloReviewDialog } from './HaloReviewDialog';
import { HaloLibraryPanel } from './HaloLibraryPanel';

const SYNC_GROUP: SettingsGroupDef = { id: 'haloConfigSync', titleKey: 'Halo 配置同步' };
const SITE_GROUP: SettingsGroupDef = { id: 'haloSiteDefaults', titleKey: '站点默认配置（管理员）' };

type Config = ReturnType<typeof useHaloConfigSync>;
type Action = 'pull' | 'overwrite' | 'clear' | 'publish' | 'rollback';

const statusText: Record<Config['status'], string> = {
    local: '仅本机', loading: '读取中…', saved: '已同步', pending: '待同步', saving: '同步中…',
    offline: '离线暂存', conflict: '版本冲突', error: '同步失败', cleared: '已清除',
};

function Confirmation({ action, state, dismiss }: { action: Action; state: Config; dismiss: () => void }) {
    const copy: Record<Action, { title: string; body: React.ReactNode; confirm: string }> = {
        pull: {
            title: '使用云端配置？',
            body: <>将以{state.personalRevision ? `云端第 ${state.personalRevision} 版` : '站点默认'}替换当前浏览器设置。未上传的本机修改会被放弃。</>,
            confirm: '使用云端配置',
        },
        overwrite: {
            title: '覆盖云端配置？',
            body: <>将用当前浏览器设置{state.personalRevision ? `覆盖云端第 ${state.personalRevision} 版` : '创建云端配置'}。其他设备下次同步时会收到新版本。</>,
            confirm: '覆盖云端',
        },
        clear: {
            title: '清除个人云端配置？',
            body: <>将删除云端第 {state.personalRevision} 版个人偏好，并恢复继承站点默认。若版本已变化，本机草稿会保留以供你确认。</>,
            confirm: '确认清除',
        },
        publish: {
            title: '发布为全站默认？',
            body: <>将把当前外观发布为全站默认。游客与尚未保存个人偏好的用户刷新后会看到此设置。</>,
            confirm: '确认发布',
        },
        rollback: {
            title: '恢复上一版站点默认？',
            body: <>将从第 {state.siteRevision} 版恢复至上一版。游客和未保存个人偏好的用户会看到更改。</>,
            confirm: '确认恢复',
        },
    };
    const item = copy[action];
    function confirm() {
        dismiss();
        if (action === 'pull') void pullMyCloudConfig(state.personalRevision);
        else if (action === 'overwrite') void pushMyCloudConfigOverwrite();
        else if (action === 'clear') void resetMyCloudConfig(state.personalRevision);
        else if (action === 'publish') void publishCurrentAsSiteDefaults();
        else void rollbackPreviousSiteDefaults();
    }
    return <HaloReviewDialog title={item.title} confirmLabel={item.confirm}
        danger={action === 'clear' || action === 'overwrite' || action === 'rollback'} dismiss={dismiss} confirm={confirm}>
        <p>{item.body}</p>
    </HaloReviewDialog>;
}

export const HaloConfigPanel: React.FC = () => {
    const state = useHaloConfigSync();
    const [review, setReview] = useState<{ action: Action; state: Config }>();
    const busy = state.status === 'loading' || state.status === 'saving';
    const siteBusy = state.siteStatus === 'loading' || state.siteStatus === 'saving';

    // Any refreshed revision or account snapshot invalidates a pending decision.
    useLayoutEffect(() => {
        if (review && review.state !== state) setReview(undefined);
    }, [review, state]);

    const personalTone = state.status === 'saved' ? 'ok'
        : ['conflict', 'offline', 'pending'].includes(state.status) ? 'warn'
            : state.status === 'error' ? 'error' : undefined;
    const personalHint = !state.authenticated || ['conflict', 'offline', 'error'].includes(state.status)
        ? state.message : undefined;

    return (
        <>
            <Group def={SYNC_GROUP}>
                <Row
                    label="自动同步个人偏好"
                    disabled={!state.authenticated || busy}
                >
                    <Toggle
                        checked={state.authenticated && state.syncEnabled}
                        onChange={setHaloConfigSyncEnabled}
                    />
                </Row>
                <Row label={<Status tone={personalTone}>{!state.authenticated ? '未登录' : !state.syncEnabled ? '仅本机' : statusText[state.status]}</Status>} hint={personalHint}>
                    {state.authenticated && state.syncEnabled && state.status === 'conflict' && (
                        <>
                            <Button onClick={() => setReview({ action: 'pull', state })}>使用云端</Button>
                            <Button onClick={() => setReview({ action: 'overwrite', state })}>保留本机</Button>
                        </>
                    )}
                </Row>
                {state.authenticated && state.syncEnabled && (
                    <details className="px-4 py-2 text-xs leading-5 text-[color:var(--st-t2)]">
                        <summary className="cursor-pointer">更多</summary>
                        <p className="my-2">{state.personalRevision ? `云端版本 ${state.personalRevision}` : '尚未保存个人偏好'}</p>
                        <div className="flex flex-wrap items-center gap-2">
                            {state.status !== 'conflict' && <Button disabled={busy} onClick={() => setReview({ action: 'pull', state })}>拉取云端</Button>}
                            {(state.status === 'error' || state.status === 'pending') && (
                                <Button variant="primary" disabled={busy} onClick={() => setReview({ action: 'overwrite', state })}>覆盖云端</Button>
                            )}
                            {state.hasPersonalCloud && (
                                <Button variant="quiet" disabled={busy} onClick={() => setReview({ action: 'clear', state })}>清除个人云端配置</Button>
                            )}
                        </div>
                    </details>
                )}
            </Group>

            <HaloLibraryPanel />

            {state.isAdmin && (
                <Group def={SITE_GROUP}>
                    <Row label={<Status tone={state.siteStatus === 'saved' || state.siteStatus === 'restored' ? 'ok' : state.siteStatus === 'conflict' ? 'warn' : state.siteStatus === 'error' ? 'error' : undefined}>{state.siteStatus === 'saving' ? '发布中…' : state.siteStatus === 'saved' ? '已发布' : state.siteStatus === 'restored' ? '已恢复' : state.siteStatus === 'conflict' ? '版本冲突' : state.siteStatus === 'error' ? '发布失败' : '站点默认'}</Status>} hint={['conflict', 'error'].includes(state.siteStatus) ? state.siteMessage : undefined}>
                        <span className="flex flex-wrap items-center gap-2">
                            <Button
                                variant={state.siteDirty ? 'primary' : 'quiet'}
                                disabled={siteBusy}
                                onClick={() => setReview({ action: 'publish', state })}
                            >
                                {state.siteDirty ? '发布修改为全站默认' : '发布为全站默认'}
                            </Button>
                            {state.siteHasPrevious && (
                                <Button
                                    variant="quiet"
                                    disabled={siteBusy}
                                    onClick={() => setReview({ action: 'rollback', state })}
                                >
                                    恢复上一版
                                </Button>
                            )}
                        </span>
                    </Row>
                    <details className="px-4 py-2 text-xs leading-5 text-[color:var(--st-t2)]">
                        <summary className="cursor-pointer">详情</summary>
                        <p className="my-2">{state.siteRevision ? `当前版本 ${state.siteRevision}` : '尚未发布站点默认'}</p>
                    </details>
                </Group>
            )}
            {review && review.state === state && <Confirmation {...review} dismiss={() => setReview(undefined)} />}
        </>
    );
};

export default HaloConfigPanel;
