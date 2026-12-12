// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { HaloConfigPanel } from '../../../src/halo/HaloConfigPanel';

// The panel only coordinates reviewed actions; sync and the library panel remain unit-tested separately.
const sync = vi.hoisted(() => ({
    useHaloConfigSync: vi.fn(), pullMyCloudConfig: vi.fn(), pushMyCloudConfigOverwrite: vi.fn(),
    resetMyCloudConfig: vi.fn(), rollbackPreviousSiteDefaults: vi.fn(), publishCurrentAsSiteDefaults: vi.fn(),
    setHaloConfigSyncEnabled: vi.fn(),
}));
vi.mock('../../../src/halo/haloConfigSync', () => sync);
vi.mock('../../../src/halo/HaloLibraryPanel', () => ({ HaloLibraryPanel: () => null }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

let root: Root;
let host: HTMLElement;
const base = {
    authenticated: true, isAdmin: false, syncEnabled: true, status: 'saved', message: '已与云端同步。',
    personalRevision: 7, hasPersonalCloud: true, siteStatus: 'ready', siteMessage: '', siteRevision: 0,
    siteHasPrevious: false, siteDefaults: {}, siteDirty: false,
};

beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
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
function render(fields = {}) {
    sync.useHaloConfigSync.mockReturnValue({ ...base, ...fields });
    act(() => root.render(createElement(HaloConfigPanel)));
}
function click(label: string) {
    const control = Array.from(host.querySelectorAll<HTMLElement>('button, summary')).find(el => el.textContent === label);
    expect(control, label).toBeDefined();
    act(() => control!.click());
}
function clickDialog(label: string) {
    const control = Array.from(host.querySelector('dialog')!.querySelectorAll<HTMLElement>('button')).find(el => el.textContent === label);
    expect(control, label).toBeDefined();
    act(() => control!.click());
}

it('keeps normal sync concise and moves version details behind disclosure', () => {
    render();
    expect(host.querySelector('[role=status]')?.textContent).toBe('已同步');
    expect(host.textContent).not.toContain('已与云端同步。');
    expect(host.querySelector('details')?.open).toBe(false);
    click('更多');
    expect(host.textContent).toContain('版本 7');
});

it('reviews cloud deletion with the viewed revision and defaults focus to cancel', () => {
    render();
    click('更多');
    click('清除个人云端配置');
    const dialog = host.querySelector('dialog')!;
    expect(document.activeElement?.textContent).toBe('取消');
    expect(dialog.textContent).toContain('云端第 7 版');
    const escape = new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true });
    act(() => document.activeElement!.dispatchEvent(escape));
    expect(escape.defaultPrevented).toBe(true);
    expect(host.querySelector('dialog')).toBeNull();
    click('清除个人云端配置');
    click('确认清除');
    expect(sync.resetMyCloudConfig).toHaveBeenCalledExactlyOnceWith(7);
});

it('invalidates a reviewed action when the account snapshot or revision changes', () => {
    render();
    click('更多');
    click('清除个人云端配置');
    render({ personalRevision: 8 });
    expect(host.querySelector('dialog')).toBeNull();
    expect(sync.resetMyCloudConfig).not.toHaveBeenCalled();
});

it('puts pull, overwrite and administrator publish behind risk confirmation', () => {
    render({ status: 'conflict', isAdmin: true, siteDirty: true });
    click('使用云端');
    expect(host.querySelector('dialog')?.textContent).toContain('未上传的本机修改会被放弃');
    clickDialog('使用云端配置');
    expect(sync.pullMyCloudConfig).toHaveBeenCalledOnce();
    click('保留本机');
    expect(host.querySelector('dialog')?.textContent).toContain('其他设备');
    clickDialog('覆盖云端');
    expect(sync.pushMyCloudConfigOverwrite).toHaveBeenCalledOnce();
    click('发布修改为全站默认');
    expect(host.querySelector('dialog')?.textContent).toContain('游客');
    clickDialog('确认发布');
    expect(sync.publishCurrentAsSiteDefaults).toHaveBeenCalledOnce();
});
