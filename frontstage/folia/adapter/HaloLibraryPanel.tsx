// AGPL-3.0 · Personal library backup in Settings → Integration
import React, { useLayoutEffect, useState } from 'react';
import { Button, Group, Row, Status, Toggle, type SettingsGroupDef } from '../components/modal/settings/kit';
import { HaloReviewDialog } from './HaloReviewDialog';
import {
    clearHaloCloudLibrary, getHaloLibrarySyncSnapshot, resolveHaloLibraryConflict, resumeHaloLibraryBackup,
    setHaloLibrarySyncEnabled, triggerHaloLibrarySyncNow, useHaloLibrarySync,
} from './haloLibrarySync';

const GROUP: SettingsGroupDef = { id: 'haloLibrarySync', titleKey: '个人资料库' };
type Library = ReturnType<typeof useHaloLibrarySync>;
type Action = 'clear' | 'merge' | 'resume';

const labels = {
    local: '仅本机', disabled: '未开通', loading: '检查中…', syncing: '同步中…', synced: '已同步',
    pending: '待同步', offline: '离线', conflict: '待合并', cleared: '备份已暂停', error: '同步失败',
};

function summaryOf(review: NonNullable<Library['review']>) {
    const parts = [];
    if (review.playlists.length) parts.push(`${review.playlists.length} 张歌单`);
    if (review.notesChanged) parts.push(review.noteCount ? `${review.noteCount} 首歌的笔记` : '笔记版本变化');
    if (review.scratchpadChanged) parts.push(review.scratchpadCount ? `速记簿 ${review.scratchpadCount} 条` : '速记簿版本变化');
    return parts.join('、');
}

function Differences({ review }: Pick<Library, 'review'>) {
    if (!review) return null;
    return <>
        <p>{summaryOf(review)}</p>
        <p>合并会保留双方条目和不同版本的评论，沿用本机顺序。已删除的内容可能恢复。</p>
        {review.playlists.map((item, index) => (
            <details key={index} open={review.playlists.length === 1} className="rounded-lg bg-[var(--st-fill)] px-3 py-2">
                <summary className="cursor-pointer">《{item.name}》本机 {item.localCount} 首，站点 {item.remoteCount} 首
                    {item.deleted && <strong> · {item.deleted === 'local' ? '本机' : '站点'}已删除</strong>}
                </summary>
                {item.remoteName && <p>站点名称《{item.remoteName}》，保留本机名称。</p>}
                {item.localOnly.length > 0 && <p>仅本机有：{item.localOnly.join('、')}</p>}
                {item.remoteOnly.length > 0 && <p>仅站点有：{item.remoteOnly.join('、')}</p>}
                {!item.localOnly.length && !item.remoteOnly.length && <p>曲目相同，顺序或歌单信息可能不同。</p>}
                {item.more && <p>仅显示部分差异，每端最多 5 首。</p>}
            </details>
        ))}
    </>;
}

function Confirmation({ action, library, dismiss }: { action: Action; library: Library; dismiss: () => void }) {
    const clear = action === 'clear';
    const merge = action === 'merge';
    const restored = library.remoteRestored;
    function confirm() {
        dismiss();
        if (clear) void clearHaloCloudLibrary(library.manifestRevision);
        else if (merge && library.review) void resolveHaloLibraryConflict();
        else if (action === 'resume') void resumeHaloLibraryBackup();
    }
    return (
        <HaloReviewDialog dismiss={dismiss} confirm={confirm} danger={clear}
            title={clear ? library.clearing ? '继续清空站点备份？' : '清空站点备份？'
                : merge ? '合并本机与站点资料？' : restored ? '合并并恢复备份？' : '从本机重新备份？'}
            confirmLabel={clear ? '确认清空并暂停' : merge ? '合并并同步' : restored ? '确认合并并恢复' : '确认重新备份'}>
            {clear && <p>将删除此账号在站点备份的所有歌单、笔记和速记簿。本机资料保留，其他设备收到清空通知后也会暂停上传。</p>}
            {merge && <Differences review={library.review} />}
            {action === 'resume' && <p>{restored
                ? '站点已有新备份。将合并两端资料并开启自动备份，可能恢复已删除的内容。'
                : '将上传本机歌单、笔记和速记簿，重新开启自动备份。'}</p>}
        </HaloReviewDialog>
    );
}

function kib(bytes: number) {
    return bytes > 0 ? Math.max(1, Math.round(bytes / 1024)) : 0;
}

export function HaloLibraryPanel() {
    const lib: Library = useHaloLibrarySync();
    const [review, setReview] = useState<{ action: Action; library: Library }>();
    const [missing, setMissing] = useState<Library>();
    const { status, authenticated, allowed, syncEnabled, message, clearing } = lib;
    const busy = status === 'loading' || status === 'syncing';
    const available = authenticated && allowed && status !== 'disabled';
    const canManage = available || (authenticated && lib.canRemoveBackup);
    const paused = available && status === 'cleared';
    const quota = status === 'error' ? lib.quota : undefined;
    const over = Boolean(quota) || (status === 'error' && /超[出过].*上限/.test(message));
    const text = !authenticated ? labels.local : busy ? labels[status]
        : clearing ? '清空中断' : over ? '超出上限' : status === 'error' || status === 'offline' ? labels[status]
        : !available ? labels.disabled : paused || syncEnabled ? labels[status] : labels.local;
    const hint = missing === lib ? '暂时找不到这张歌单，请重新检查。' : quota
        ? `《${quota.name}》超出 ${quota.count - quota.limit} 首，本机修改已保留。请在歌单中将曲目减至 ${quota.limit} 首以内。`
        : over ? `${message}${message.includes('精简') ? '' : '请精简资料后重试。'}`
        : paused ? lib.remoteRestored ? '其他设备已恢复站点备份。' : '站点备份已清空，本机资料保留。'
        : status === 'conflict' ? lib.review ? summaryOf(lib.review) : message
        : !authenticated || status === 'error' || status === 'offline' ? message : undefined;
    const tone = over || ['pending', 'offline', 'conflict', 'cleared'].includes(status) ? 'warn'
        : status === 'error' ? 'error' : text === labels.synced ? 'ok' : undefined;

    useLayoutEffect(() => {
        if (review && review.library !== lib) setReview(undefined);
    }, [lib, review]);

    async function openPlaylist(id: string) {
        const current = () => getHaloLibrarySyncSnapshot() === lib;
        try {
            const { openQuotaPlaylist } = await import('./haloLibraryNavigation');
            if (!current() || await openQuotaPlaylist(id, current)) return;
        } catch { /* Keep settings open with an actionable hint. */ }
        if (current()) setMissing(lib);
    }

    const ask = (action: Action) => setReview({ action, library: lib });
    return (
        <Group def={GROUP}>
            {available && !paused && !clearing && <Row label="自动备份歌单与笔记">
                <Toggle checked={syncEnabled} disabled={busy} onChange={setHaloLibrarySyncEnabled} />
            </Row>}
            <Row label={<Status tone={tone}>{text}</Status>} hint={hint}>
                {clearing && authenticated ? <Button onClick={() => ask('clear')}>继续清空</Button>
                    : paused ? <Button onClick={() => ask('resume')}>{lib.remoteRestored ? '合并并恢复备份' : '从本机重新备份'}</Button>
                    : status === 'conflict' && available && lib.review ? <Button onClick={() => ask('merge')}>查看差异</Button>
                    : authenticated && !busy && (status === 'offline' || status === 'error' || (available && syncEnabled)) && <>
                        {quota?.playlistId && missing !== lib && <Button onClick={() => void openPlaylist(quota.playlistId!)}>查看歌单</Button>}
                        <Button onClick={() => void triggerHaloLibrarySyncNow()}>
                            {over ? '调整后重试' : status === 'conflict' ? '重新检查' : status === 'error' || status === 'offline' ? '重试' : '立即同步'}
                        </Button>
                    </>}
            </Row>
            {(canManage || (authenticated && lib.lastSyncedAt)) && !paused && !clearing && <details className="px-4 py-2 text-xs leading-5 text-[color:var(--st-t2)]">
                <summary className="cursor-pointer">更多</summary>
                <p className="my-2">仅备份在线曲目、笔记和速记簿，本机文件留在当前设备。</p>
                {lib.lastSyncedAt && <p>上次同步 <time dateTime={new Date(lib.lastSyncedAt).toISOString()}>
                    {new Date(lib.lastSyncedAt).toLocaleString('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })}</time></p>}
                {lib.maxBytes > 0 && <p>歌单 {lib.playlistCount}/{lib.maxPlaylists} · 已用 {kib(lib.usedBytes)}/{kib(lib.maxBytes)} KiB</p>}
                {canManage && <Button variant="quiet" disabled={busy} onClick={() => ask('clear')}>清空站点备份</Button>}
            </details>}
            {review && review.library === lib && <Confirmation {...review} dismiss={() => setReview(undefined)} />}
        </Group>
    );
}
