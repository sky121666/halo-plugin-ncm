// @vitest-environment jsdom
import { act, createElement as h, Fragment, lazy, StrictMode, Suspense, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, expect, it, vi } from 'vitest';
import { Home, LoginHost } from '../../../src/components/app/lazySurfaces';
import { retryableLazy, SurfaceBoundary } from '../../../src/components/app/retryableLazy';
import AppDialogs from '../../../src/components/app/dialogs/AppDialogs';

const loads = vi.hoisted(() => ({ home: vi.fn(), login: vi.fn(), settings: vi.fn() }));
vi.mock('../../../src/components/app/Home', () => loads.home());
vi.mock('../../../src/components/login/LoginHost', () => loads.login());
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

vi.mock('../../../src/components/modal/SettingsModal', () => loads.settings());
vi.mock('../../../src/components/modal/UnavailableReplacementDialog', () => ({ default: () => null }));
vi.mock('../../../src/components/shared/ConfirmDialog', () => ({ default: () => null }));
vi.mock('../../../src/components/perfCheck/PerfCheckOffer', () => ({ default: () => null }));
vi.mock('../../../src/components/app/dialogs/StatusToast', () => ({ StatusToast: () => null }));
vi.mock('../../../src/i18n/config', () => ({ default: { t: (key: string) => key } }));
vi.mock('../../../src/stores/useStatusMessageStore', () => ({ setStatusMessage: vi.fn() }));

afterEach(() => { vi.unstubAllGlobals(); });

it('isolates interrupted surface imports and retries only failed chunks on demand', async () => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const offline = new TypeError('Failed to fetch dynamically imported module');
    loads.home.mockRejectedValueOnce(offline).mockResolvedValue({ default: () => 'home' });
    loads.login.mockResolvedValue({ default: () => 'login' });
    const container = document.createElement('div');
    const root = createRoot(container);
    const queue = vi.fn(() => ['track']);
    function Player({ visible }: { visible: boolean }) {
        const [tracks] = useState(queue);
        return h(Fragment, null, h('audio', { 'data-track': tracks[0] }),
            visible && h(Home, { model: {} as never }),
            visible && h(LoginHost, { account: {} as never }));
    }
    const render = (visible: boolean) => act(async () => { root.render(h(Player, { visible })); });
    try {
        await render(false);
        expect(loads.home).not.toHaveBeenCalled();
        expect(loads.login).not.toHaveBeenCalled();
        const deck = container.querySelector('audio');
        expect(deck).toBeTruthy();
        await render(true);
        await render(true);
        expect(container.querySelector('audio')).toBe(deck);
        expect(container.textContent).toBe('login');
        expect(loads.home).toHaveBeenCalledTimes(1);
        await act(async () => { document.querySelector('button')!.click(); });
        expect(container.textContent).toBe('homelogin');
        expect(container.querySelector('audio')).toBe(deck);
        expect(queue).toHaveBeenCalledTimes(1);
        expect(loads.home).toHaveBeenCalledTimes(2);
        expect(loads.login).toHaveBeenCalledTimes(1);
        expect(document.querySelector('button')).toBeNull();
    } finally {
        await act(async () => root.unmount());
    }
});

it('groups failures, drops closed panels and allows reopening after an interruption', async () => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const prepare = vi.fn();
    const offline = Object.assign(new TypeError('offline'), { retrySurface: prepare });
    const panel = vi.fn().mockRejectedValueOnce(offline).mockResolvedValue({ default: () => 'panel' });
    const screen = vi.fn().mockRejectedValueOnce(offline).mockRejectedValueOnce(offline)
        .mockResolvedValue({ default: () => 'screen' });
    const Panel = retryableLazy(panel);
    const Screen = retryableLazy(screen);
    const container = document.createElement('div');
    const root = createRoot(container);
    const render = (open: boolean) => act(async () => {
        root.render(h(StrictMode, null, h(Suspense, { fallback: null }, open && h(Panel), h(Screen))));
    });
    try {
        await render(true);
        expect(document.querySelectorAll('button')).toHaveLength(1);
        expect(prepare).toHaveBeenCalledTimes(2);
        await render(false);
        await act(async () => { document.querySelector('button')!.click(); });
        expect(screen).toHaveBeenCalledTimes(2);
        expect(panel).toHaveBeenCalledTimes(1);
        await render(true);
        expect(container.textContent).toBe('panel');
        expect(screen).toHaveBeenCalledTimes(2);
        await act(async () => { document.querySelector('button')!.click(); });
        expect(container.textContent).toBe('panelscreen');
        expect(document.querySelector('button')).toBeNull();
    } finally {
        await act(async () => root.unmount());
    }
});

it('releases settings on failure and imports again only when reopened', async () => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    loads.settings.mockRejectedValueOnce(new TypeError('offline')).mockResolvedValue({ default: () => 'settings' });
    const container = document.createElement('div');
    const root = createRoot(container);
    const onClose = vi.fn();
    const render = (open: boolean) => act(async () => {
        root.render(h(AppDialogs, { model: { settingsDialog: open ? { onClose } : null } as never }));
    });
    try {
        await render(false);
        expect(loads.settings).not.toHaveBeenCalled();
        await render(true);
        expect(onClose).toHaveBeenCalledTimes(1);
        await render(false);
        expect(loads.settings).toHaveBeenCalledTimes(1);
        await render(true);
        expect(container.textContent).toBe('settings');
        expect(loads.settings).toHaveBeenCalledTimes(2);
    } finally {
        await act(async () => root.unmount());
    }
});

it.each(['shared', 'nested'])('keeps the audio deck when a %s import needs a page refresh', async kind => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const container = document.createElement('div');
    const root = createRoot(container, { onCaughtError: vi.fn() });
    const load = vi.fn().mockRejectedValue(kind === 'shared'
        ? Object.assign(new TypeError('offline'), { sharedSurfaceFailure: true })
        : new TypeError('Failed to fetch dynamically imported module'));
    const Nested = kind === 'shared' ? retryableLazy(load) : lazy(load);
    const render = (open: boolean) => act(async () => {
        root.render(h(Fragment, null, h('audio'), open && h(SurfaceBoundary, null, h(Suspense, null, h(Nested)))));
    });
    try {
        await render(false);
        const deck = container.querySelector('audio');
        await render(true);
        await render(true);
        expect(container.querySelector('audio')).toBe(deck);
        expect(load).toHaveBeenCalledTimes(1);
        expect(document.querySelector('[role=alert]')?.textContent).toBe('playlist.surfaceUnavailable');
    } finally {
        await act(async () => root.unmount());
    }
});
