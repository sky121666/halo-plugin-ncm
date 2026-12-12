// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { HaloLibraryPanel } from '../../../src/halo/HaloLibraryPanel';

const driver = vi.hoisted(() => ({
    useHaloLibrarySync: vi.fn(), clearHaloCloudLibrary: vi.fn(), resolveHaloLibraryConflict: vi.fn(),
    resumeHaloLibraryBackup: vi.fn(), setHaloLibrarySyncEnabled: vi.fn(), triggerHaloLibrarySyncNow: vi.fn(),
}));
vi.mock('../../../src/halo/haloLibrarySync', () => driver);
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

let root: Root;
let host: HTMLElement;
beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    // jsdom lacks native modal focus management. Simulate the first-focusable rule.
    const prototype = HTMLDialogElement.prototype;
    if (!prototype.showModal) prototype.showModal = function () {
        this.open = true;
        this.querySelector('button')?.focus();
    };
    if (!prototype.close) prototype.close = function () { this.open = false; };
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
});
afterEach(() => {
    act(() => root.unmount());
    host.remove();
    vi.unstubAllGlobals();
    vi.clearAllMocks();
});

function render(status: string, fields = {}) {
    driver.useHaloLibrarySync.mockReturnValue({
        authenticated: true, allowed: true, syncEnabled: true, status, message: '成功说明',
        maxBytes: 2048, usedBytes: 1024, playlistCount: 1, maxPlaylists: 10, manifestRevision: 17, ...fields,
    });
    act(() => root.render(createElement(HaloLibraryPanel)));
}
function click(label: string) {
    const control = Array.from(host.querySelectorAll<HTMLElement>('button, summary')).find(el => el.textContent === label);
    expect(control, label).toBeDefined();
    act(() => control!.click());
}

it('keeps details collapsed and uses the native sync controls', () => {
    render('synced');
    expect(host.querySelector('[role=status]')?.textContent).toBe('已同步');
    expect(host.textContent).not.toContain('成功说明');
    expect(host.querySelector('details')?.open).toBe(false);
    expect(host.querySelector('details')?.textContent).toContain('KiB');
    click('立即同步');
    expect(driver.triggerHaloLibrarySyncNow).toHaveBeenCalledOnce();
    act(() => host.querySelector<HTMLButtonElement>('[role=switch]')!.click());
    expect(driver.setHaloLibrarySyncEnabled).toHaveBeenCalledWith(false);
});

it('defaults to cancel, consumes Escape and clears only the reviewed revision', () => {
    render('synced');
    click('更多');
    click('清空站点备份');
    const dialog = host.querySelector('dialog')!;
    expect(document.activeElement?.textContent).toBe('取消');
    expect(document.getElementById(dialog.getAttribute('aria-describedby')!)?.textContent).toContain('其他设备');
    const escape = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true });
    act(() => { document.activeElement!.dispatchEvent(escape); });
    expect(escape.defaultPrevented).toBe(true);
    expect(host.querySelector('dialog')).toBeNull();
    click('清空站点备份');
    render('synced', { manifestRevision: 18 });
    expect(host.querySelector('dialog')).toBeNull();
    expect(driver.clearHaloCloudLibrary).not.toHaveBeenCalled();
    click('清空站点备份');
    click('确认清空并暂停');
    expect(driver.clearHaloCloudLibrary).toHaveBeenCalledExactlyOnceWith(18);
});

it('reviews both sides and deletion risk before resolving', () => {
    render('conflict', { review: { playlists: [
        { name: '通勤', localOnly: ['甲'], remoteOnly: ['乙'], localCount: 3, remoteCount: 4, more: true },
        { name: '跑步', localOnly: [], remoteOnly: ['丙'], localCount: 0, remoteCount: 1, deleted: 'local' },
    ], notesChanged: true, noteCount: 2, scratchpadChanged: true, scratchpadCount: 8 } });
    click('查看差异');
    const body = host.querySelector('dialog')!.textContent;
    for (const detail of ['2 张歌单', '2 首歌的笔记', '速记簿 8 条', '跑步', '本机已删除', '通勤', '仅本机有：甲', '仅站点有：乙', '部分差异', '已删除']) expect(body).toContain(detail);
    click('取消');
    expect(driver.resolveHaloLibraryConflict).not.toHaveBeenCalled();
    click('查看差异');
    click('合并并同步');
    expect(driver.resolveHaloLibraryConflict).toHaveBeenCalledOnce();
});

it('can recheck without merging when details are unavailable', () => {
    render('conflict');
    expect(host.textContent).not.toContain('合并并同步');
    click('重新检查');
    expect(driver.triggerHaloLibrarySyncNow).toHaveBeenCalledOnce();
    expect(driver.resolveHaloLibraryConflict).not.toHaveBeenCalled();
});

it('explains how to reduce the affected playlist', () => {
    render('error', { quota: { name: '通勤', count: 501, limit: 500 } });
    expect(host.querySelector('[role=status]')?.textContent).toBe('超出上限');
    expect(host.textContent).toContain('《通勤》超出 1 首');
    expect(host.textContent).toContain('减至 500 首');
    click('调整后重试');
    expect(driver.triggerHaloLibrarySyncNow).toHaveBeenCalledOnce();
});

it('offers reupload for an empty backup and a distinct merge action after remote recovery', () => {
    render('cleared', { syncEnabled: false });
    expect(host.querySelectorAll('button')).toHaveLength(1);
    click('从本机重新备份');
    expect(host.querySelector('dialog')?.textContent).toContain('重新开启自动备份');
    click('取消');
    expect(driver.resumeHaloLibraryBackup).not.toHaveBeenCalled();
    click('从本机重新备份');
    click('确认重新备份');
    expect(driver.resumeHaloLibraryBackup).toHaveBeenCalledOnce();
    render('cleared', { remoteRestored: true });
    expect(host.textContent).toContain('其他设备已恢复');
    click('合并并恢复备份');
    expect(host.querySelector('dialog')?.textContent).toContain('可能恢复');
    click('确认合并并恢复');
    expect(driver.resumeHaloLibraryBackup).toHaveBeenCalledTimes(2);
});

it('keeps non-playlist quota guidance without inventing a track count', () => {
    render('error', { message: '本机速记簿共 501 条，超过上限 500 条。' });
    expect(host.querySelector('[role=status]')?.textContent).toBe('超出上限');
    expect(host.textContent).toContain('速记簿共 501 条');
    expect(host.textContent).toContain('精简');
    expect(host.textContent).not.toContain('首');
});

it('distinguishes startup, offline and unavailable states', () => {
    render('loading', { allowed: false });
    expect(host.querySelector('[role=status]')?.textContent).toBe('检查中…');
    render('offline', { allowed: false });
    expect(host.querySelector('[role=status]')?.textContent).toBe('离线');
    render('disabled', { allowed: false });
    expect(host.querySelector('[role=status]')?.textContent).toBe('未开通');
    expect(host.querySelector('button')).toBeNull();
    render('local', { authenticated: false });
    expect(host.querySelector('[role=status]')?.textContent).toBe('仅本机');
    expect(host.querySelector('button')).toBeNull();
});

it('still offers confirmed cleanup when the site revoked write access to an existing backup', () => {
    render('disabled', { allowed: false, canRemoveBackup: true });
    expect(host.querySelector('[role=switch]')).toBeNull();
    click('更多');
    click('清空站点备份');
    expect(driver.clearHaloCloudLibrary).not.toHaveBeenCalled();
    click('确认清空并暂停');
    expect(driver.clearHaloCloudLibrary).toHaveBeenCalledWith(17);
});

it('keeps a reviewed continuation accessible after interrupted cleanup with writes disabled', () => {
    render('error', { clearing: true, allowed: false, syncEnabled: false });
    expect(host.textContent).not.toContain('重试');
    click('继续清空');
    expect(document.activeElement?.textContent).toBe('取消');
    expect(driver.clearHaloCloudLibrary).not.toHaveBeenCalled();
    click('确认清空并暂停');
    expect(driver.clearHaloCloudLibrary).toHaveBeenCalledExactlyOnceWith(17);
});

it('only shows the last successful sync in the folded details', () => {
    render('synced', { lastSyncedAt: 1700000000000 });
    expect(host.querySelector('details:not([open]) time')?.getAttribute('datetime')).toBe('2023-11-14T22:13:20.000Z');
    expect(host.querySelector('[role=status]')?.textContent).toEqual('已同步');
});
