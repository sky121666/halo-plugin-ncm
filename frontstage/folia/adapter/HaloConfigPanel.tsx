// AGPL-3.0 · Halo preference cloud sync & admin site-default publish panel (Settings → Integration)

import React from 'react';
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

const SYNC_GROUP: SettingsGroupDef = { id: 'haloConfigSync', titleKey: 'Halo 配置同步' };
const SITE_GROUP: SettingsGroupDef = { id: 'haloSiteDefaults', titleKey: '站点默认配置（管理员）' };

export const HaloConfigPanel: React.FC = () => {
    const state = useHaloConfigSync();
    const busy = state.status === 'loading' || state.status === 'saving';
    const siteBusy = state.siteStatus === 'loading' || state.siteStatus === 'saving';

    const tone = state.status === 'saved'
        ? 'ok'
        : state.status === 'conflict' || state.status === 'offline' || state.status === 'pending'
            ? 'warn'
            : state.status === 'error'
                ? 'error'
                : undefined;

    return (
        <>
            <Group def={SYNC_GROUP}>
                <Row
                    label="自动同步个人偏好"
                    hint="登录 Halo 后自动同步明暗模式、语言、音量、循环模式、歌词背景与可视化样式（仅保存在你的 Halo 站点）。"
                    disabled={!state.authenticated}
                >
                    <Toggle
                        checked={state.authenticated && state.syncEnabled}
                        onChange={setHaloConfigSyncEnabled}
                    />
                </Row>
                <Row label="同步状态" hint={state.message}>
                    <Status tone={tone}>
                        {!state.authenticated
                            ? '未登录'
                            : !state.syncEnabled
                                ? '仅本机'
                                : state.status === 'saved'
                                    ? `已同步 v${state.personalRevision}`
                                    : state.status === 'saving'
                                        ? '同步中…'
                                        : state.status === 'pending'
                                            ? '待同步'
                                            : state.status === 'conflict'
                                                ? '版本冲突'
                                                : state.status === 'offline'
                                                    ? '离线暂存'
                                                    : state.status === 'cleared'
                                                        ? '已清除'
                                                        : '异常'}
                    </Status>
                </Row>
                {state.authenticated && state.syncEnabled && (
                    <Row
                        label="同步操作"
                        hint={state.status === 'conflict'
                            ? '可选择拉取云端最新配置，或用当前浏览器设置覆盖云端。'
                            : '清除云端配置后会立即恢复继承站点默认设置。'}
                    >
                        <span className="flex flex-wrap items-center gap-2">
                            <Button disabled={busy} onClick={() => void pullMyCloudConfig()}>
                                拉取云端
                            </Button>
                            {(state.status === 'conflict' || state.status === 'error' || state.status === 'pending') && (
                                <Button variant="primary" disabled={busy} onClick={() => void pushMyCloudConfigOverwrite()}>
                                    覆盖云端
                                </Button>
                            )}
                            {state.hasPersonalCloud && (
                                <Button variant="quiet" disabled={busy} onClick={() => void resetMyCloudConfig()}>
                                    清除个人云端配置
                                </Button>
                            )}
                        </span>
                    </Row>
                )}
            </Group>

            {state.isAdmin && (
                <Group def={SITE_GROUP}>
                    <Row
                        label="发布当前外观为全站默认"
                        hint={state.siteMessage}
                    >
                        <span className="flex flex-wrap items-center gap-2">
                            <Button
                                variant={state.siteDirty ? 'primary' : 'quiet'}
                                disabled={siteBusy}
                                onClick={() => void publishCurrentAsSiteDefaults()}
                            >
                                {state.siteDirty ? '发布修改为全站默认' : '发布为全站默认'}
                            </Button>
                            {state.siteHasPrevious && (
                                <Button
                                    variant="quiet"
                                    disabled={siteBusy}
                                    onClick={() => void rollbackPreviousSiteDefaults()}
                                >
                                    恢复上一版
                                </Button>
                            )}
                        </span>
                    </Row>
                </Group>
            )}
        </>
    );
};

export default HaloConfigPanel;
