// AGPL-3.0 · Halo preference sync, personal library storage & admin site-default publish panel (Settings → Integration)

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
import {
    clearHaloCloudLibrary,
    resolveHaloLibraryConflict,
    resumeHaloLibraryBackup,
    setHaloLibrarySyncEnabled,
    triggerHaloLibrarySyncNow,
    useHaloLibrarySync,
} from './haloLibrarySync';

const SYNC_GROUP: SettingsGroupDef = { id: 'haloConfigSync', titleKey: 'Halo 配置同步' };
const LIBRARY_GROUP: SettingsGroupDef = { id: 'haloLibrarySync', titleKey: '个人资料库存储' };
const SITE_GROUP: SettingsGroupDef = { id: 'haloSiteDefaults', titleKey: '站点默认配置（管理员）' };

function formatKiB(bytes: number): string {
    if (!Number.isFinite(bytes) || bytes <= 0) return '0';
    return String(Math.max(1, Math.round(bytes / 1024)));
}

export const HaloConfigPanel: React.FC = () => {
    const state = useHaloConfigSync();
    const lib = useHaloLibrarySync();
    const busy = state.status === 'loading' || state.status === 'saving';
    const libBusy = lib.status === 'loading' || lib.status === 'syncing';
    const siteBusy = state.siteStatus === 'loading' || state.siteStatus === 'saving';

    const tone = state.status === 'saved'
        ? 'ok'
        : state.status === 'conflict' || state.status === 'offline' || state.status === 'pending'
            ? 'warn'
            : state.status === 'error'
                ? 'error'
                : undefined;

    const libTone = lib.status === 'synced'
        ? 'ok'
        : lib.status === 'pending' || lib.status === 'offline' || lib.status === 'conflict'
            ? 'warn'
            : lib.status === 'error'
                ? 'error'
                : undefined;

    const libQuotaText = lib.authenticated && lib.allowed && lib.maxBytes > 0
        ? `${lib.playlistCount}/${lib.maxPlaylists} 歌单 · ${formatKiB(lib.usedBytes)}/${formatKiB(lib.maxBytes)} KiB`
        : '';

    const libHint = libQuotaText
        ? (lib.message ? `${libQuotaText} · ${lib.message}` : libQuotaText)
        : lib.message;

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

            <Group def={LIBRARY_GROUP}>
                <Row
                    label="自动保存歌单与笔记到站点"
                    hint="仅同步在线曲目（本机磁盘文件留在当前设备），换设备登录 Halo 自动恢复。"
                    disabled={!lib.authenticated || !lib.allowed || libBusy || lib.status === 'cleared'}
                >
                    <Toggle
                        checked={lib.authenticated && lib.allowed && lib.syncEnabled && lib.status !== 'cleared'}
                        onChange={setHaloLibrarySyncEnabled}
                    />
                </Row>
                <Row label="备份状态" hint={libHint}>
                    <Status tone={libTone}>
                        {!lib.authenticated
                            ? '仅本机'
                            : !lib.allowed
                                ? '未开通'
                                : lib.status === 'cleared' ? '已暂停'
                                : lib.status === 'conflict' ? '待合并'
                                : !lib.syncEnabled
                                    ? '仅本机'
                                    : lib.status === 'synced'
                                        ? '已同步'
                                        : lib.status === 'syncing' || lib.status === 'loading'
                                            ? '同步中…'
                                            : lib.status === 'pending'
                                                ? '待同步'
                                                : lib.status === 'offline'
                                                    ? '离线'
                                                    : '异常'}
                    </Status>
                </Row>
                {lib.authenticated && (
                    <Row
                        label="存储操作"
                        hint="清空后暂停上传，保留本机歌单、笔记和速记簿。恢复备份时会上传本机资料。"
                    >
                        <span className="flex flex-wrap items-center gap-2">
                            {lib.allowed && lib.status === 'cleared' && (
                                <Button onClick={() => void resumeHaloLibraryBackup()}>恢复备份</Button>
                            )}
                            {lib.allowed && lib.status === 'conflict' && (
                                <Button onClick={() => void resolveHaloLibraryConflict()}>合并并同步</Button>
                            )}
                            {lib.allowed && lib.syncEnabled && lib.status !== 'cleared' && lib.status !== 'conflict' && (
                                <Button disabled={libBusy} onClick={() => void triggerHaloLibrarySyncNow()}>
                                    立即同步
                                </Button>
                            )}
                            <Button variant="quiet" disabled={libBusy || lib.status === 'cleared'} onClick={() => void clearHaloCloudLibrary()}>
                                清空并暂停备份
                            </Button>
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
