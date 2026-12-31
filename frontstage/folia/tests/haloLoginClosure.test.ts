// @vitest-environment jsdom

import 'fake-indexeddb/auto';
import { act, createElement, StrictMode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, onTestFinished, vi } from 'vitest';
import { LoginDetails } from '../../../src/components/login/window/LoginMessage';
import { LoginScreen } from '../../../src/components/login/window/LoginScreen';
import { rowStatus } from '../../../src/components/login/platformRows';
import { rowLeadsTo } from '../../../src/components/login/window/loginView';
import { fetchHaloProviders, type HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { setHaloProviderDescriptors, type HaloAuthFlowDto } from '../../../src/halo/haloAuthFlows';
import { createHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import { getHaloSourcePolicy } from '../../../src/halo/haloSourcePolicy';
import { omniAccountAuthPort, readProviderAccount, submitProviderLoginForm, windowAccountClock } from '../../../src/library/core/account/providerAccountDeps.service';
import { createProviderAccountController } from '../../../src/library/core/account/providerAccountController.service';
import { omni } from '../../../src/services/onlineMusic/omni';
import { clearProviderAccountSnapshot, loadProviderAccountSnapshot } from '../../../src/services/onlineMusic/providerAccountCache';
import { registerOnlineMusicProvider, unregisterOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { useOnlineProviderAccountStore } from '../../../src/stores/useOnlineProviderAccountStore';

vi.mock('react-i18next', async importOriginal => ({
    ...await importOriginal<typeof import('react-i18next')>(),
    useTranslation: () => ({ t: (key: string) => key }),
}));

const ownerKey = 'fixture-private-owner';
const opId = 'fixture-private-operation';
const qrImageDataUrl = 'data:image/png;base64,fixture-private-image';
const channel = (id: string, label: string): HaloAuthFlowDto => ({
    id, label, kind: 'QR', fields: [], multiReplicaStateless: true, requiresUpstreamServer: false,
});
const qq = channel('qq', '手机 QQ');
const wechat = channel('wechat', '微信');
const ptlogin = channel('ptlogin', 'QQ 网页');
const netease = channel('qr', '网易云扫码');
const cookieFlow = { ...netease, id: 'cookie', kind: 'COOKIE', label: '导入 Cookie', fields: ['cookie'] };
const neteaseFlows = [
    netease,
    { ...netease, id: 'sms', kind: 'SMS', label: '手机短信验证码', fields: ['phone', 'countryCode', 'captcha'] },
    { ...netease, id: 'password', kind: 'PASSWORD', label: '手机号密码', fields: ['phone', 'countryCode', 'password'] },
    cookieFlow,
];
const cookieStart = { opId, flowId: cookieFlow.id, immediateConfirmReady: true };
const sessionCookie = 'MUSIC_U=fixture-private-session==; __csrf=fixture-token';
const pastedCookie = `Cookie: extra=omit; ${sessionCookie}; tracking=omit`;

const descriptor = (id: string, authFlows = id === 'qq' ? [qq, wechat] : [netease]): HaloProviderDescriptorDto => ({
    id, authFlows, displayName: id, order: 10, enabled: true, badge: { glyph: 'Q', color: '#16A34A' },
    playbackSurface: 'audio', accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'FIXED_UPSTREAM',
    capabilities: ['AUTH'], operations: ['AUTH'], lyricFormats: [], supportsGuestPreflight: false,
    effective: { ownerKey, canBind: true, bound: false, canPublicRead: true, canWrite: false },
});
const announcement = (id: string, flows?: HaloAuthFlowDto[]) => Response.json({
    ownerKey, items: [descriptor(id, flows)],
});
const providersPath = '/music/v1/providers';
const silent = () => {};
const advance = (ms: number) => act(async () => vi.advanceTimersByTimeAsync(ms));
function delayedResponse() {
    let respond!: (response: Response) => void;
    const promise = new Promise<Response>(resolve => { respond = resolve; });
    return { promise, respond };
}

describe('Halo and delegated Folia QR login', () => {
    let container: HTMLDivElement;
    let root: Root;
    let config: HTMLScriptElement;
    let writeText: ReturnType<typeof vi.fn<(text: string) => Promise<void>>>;
    let controller: ReturnType<typeof createProviderAccountController> | undefined;
    const log = vi.fn();
    const initialAccountState = useOnlineProviderAccountStore.getState();

    beforeEach(() => {
        vi.useFakeTimers();
        vi.setSystemTime(new Date('2099-01-03T12:00:00Z'));
        vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
        vi.stubGlobal('isSecureContext', true);
        vi.stubGlobal('matchMedia', (media: string) => ({ media, matches: false, addEventListener: silent, removeEventListener: silent }));
        vi.stubGlobal('CSS', { escape: (id: string) => id });
        writeText = vi.fn(async () => {});
        Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
        config = document.createElement('script');
        config.id = 'halo-music-config';
        config.type = 'application/json';
        config.textContent = JSON.stringify({ authenticated: true, ownerKey });
        container = document.createElement('div');
        document.body.append(config, container);
        root = createRoot(container);
        setHaloProviderDescriptors([descriptor('qq'), descriptor('netease')]);
        log.mockClear();
    });

    afterEach(async () => {
        await act(async () => root.unmount());
        controller?.dispose();
        controller = undefined;
        unregisterOnlineMusicProvider('qq');
        unregisterOnlineMusicProvider('netease');
        useOnlineProviderAccountStore.setState(initialAccountState);
        setHaloProviderDescriptors([]);
        config.remove();
        container.remove();
        Reflect.deleteProperty(navigator, 'clipboard');
        vi.useRealTimers();
        vi.unstubAllGlobals();
    });

    function show(providerId: string, open = true) {
        function draw(isOpen: boolean) {
            const rows = omni.getProviderSummaries();
            const row = rows.find(item => item.providerId === providerId);
            root.render(createElement(StrictMode, null, createElement(LoginScreen, {
                isOpen, onClose: () => draw(false), rows, activeProviderId: providerId,
                chosen: { providerId, lead: (row && rowLeadsTo(rowStatus(row))) ?? 'sign-in' }, login: null,
                onChoose: silent, onStart: silent, onSelectMethod: silent, onReopenBrowser: silent,
                onRestartService: silent, onSwitch: silent, onSignOut: silent, onSync: silent,
                onSubmitForm: (id, values) => {
                    if (!controller) throw new Error('Unexpected login handoff');
                    return controller.submitFormLogin(id, values);
                },
                buildReport: async () => '',
            })));
        }
        return act(async () => draw(open));
    }

    async function click(label: string) {
        const button = [...document.body.querySelectorAll('button')].find(el => el.textContent?.trim() === label);
        expect(button, label).toBeDefined();
        await act(async () => button!.click());
    }

    async function closeWindow() {
        const close = document.querySelector<HTMLButtonElement>('[role="dialog"] button[aria-label="ui.close"]');
        expect(close).not.toBeNull();
        await act(async () => close!.click());
    }

    async function fillCookie(value: string) {
        const input = document.querySelector<HTMLInputElement>('input[aria-label="Cookie"]')!;
        expect(input.type).toBe('password');
        expect(input.autocomplete).toBe('off');
        await act(async () => {
            Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value);
            input.dispatchEvent(new Event('input', { bubbles: true }));
        });
        return input;
    }

    it.each(['completed', 'refresh-failed'] as const)('reads the new account after QR → Cookie login (%s) and restores it on reload', async outcome => {
        vi.useRealTimers();
        if (!HTMLElement.prototype.scrollIntoView) {
            HTMLElement.prototype.scrollIntoView = silent;
            onTestFinished(() => { Reflect.deleteProperty(HTMLElement.prototype, 'scrollIntoView'); });
        }
        onTestFinished(() => clearProviderAccountSnapshot('netease'));
        const source = descriptor('netease', [netease, cookieFlow]);
        source.operations = ['AUTH', 'PROFILE', 'USER_PLAYLISTS'];
        const active = {
            ...source,
            effective: { ...source.effective, bound: true, bindingId: 'new-binding', canReadLibrary: true, bindingStatus: 'ACTIVE', authFlowId: 'cookie' },
        };
        const reads: string[] = [];
        let nickname = 'Fresh profile';
        let failFirstProfile = outcome === 'refresh-failed';
        let confirmed = false;
        const playlist = { title: 'Private list', ref: { provider: 'netease', kind: 'PLAYLIST', itemId: '42', serverId: null } };
        const posts: Array<{ path: string; data: object; owner: string | null }> = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) return Response.json({ ownerKey, items: [confirmed ? active : source] });
            if (url.includes('/me/')) {
                const endpoint = new URL(url, location.href);
                const view = endpoint.pathname.split('/').pop()!;
                reads.push(view);
                expect(endpoint.searchParams.get('expectedBindingId')).toBe(active.effective.bindingId);
                expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe(ownerKey);
                if (view === 'profile') {
                    if (failFirstProfile) {
                        failFirstProfile = false;
                        return Response.json({ error: 'unavailable' }, { status: 503 });
                    }
                    return Response.json({ accountId: '17', nickname });
                }
                if (view === 'playlists') return Response.json({ items: [playlist] });
                throw new Error('Unexpected personal request');
            }
            const data = JSON.parse(String(init?.body ?? '{}'));
            if (data.flowId === 'qr') return Response.json({ error: 'rate_limited' }, { status: 429 });
            const path = url.split('/').pop()!;
            posts.push({ path, data, owner: new Headers(init?.headers).get('X-Music-Expected-Owner') });
            if (path === 'risk-ack') return Response.json({ riskToken: 'ack' });
            if (path === 'start') return Response.json(cookieStart);
            if (path !== 'confirm') throw new Error('Unexpected binding request');
            confirmed = true;
            return Response.json({ provider: 'netease', bindingId: 'new-binding', accountId: '17', status: 'ACTIVE' });
        }));
        // The registry is rebuilt from the site after a bind and at page startup.
        async function reloadProviders() {
            const items = await fetchHaloProviders();
            setHaloProviderDescriptors(items);
            registerOnlineMusicProvider(createHaloOnlineProvider(items[0]!));
        }
        setHaloProviderDescriptors([source]);
        const app = native('netease', createHaloOnlineProvider(source, { onBindingChanged: reloadProviders }));
        await show('netease');
        expect(document.body.textContent).toContain('切换到 Cookie');
        await click('Cookie');
        const input = await fillCookie(pastedCookie);
        expect(document.querySelector('form button[aria-label="显示"]')).toBeNull();
        await click('验证并导入');
        expect(posts).toEqual([]);
        await act(async () => document.querySelector<HTMLButtonElement>('form [role="switch"]')!.click());
        await click('验证并导入');
        await act(async () => {
            await vi.waitFor(() => expect(app.getSnapshot().lastLoginCompletion).toMatchObject({ providerId: 'netease', outcome }));
        });
        expect(posts).toEqual([
            { path: 'risk-ack', data: {}, owner: null },
            { path: 'start', data: { flowId: 'cookie', input: {} }, owner: ownerKey },
            { path: 'confirm', data: { opId, riskToken: 'ack', input: { cookie: sessionCookie } }, owner: ownerKey },
        ]);
        expect(input.value).toBe('');
        if (outcome === 'completed') {
            expect(reads).toEqual(['profile', 'playlists']);
            expect(document.body.textContent).not.toContain('读取账号资料失败');
            expect(useOnlineProviderAccountStore.getState().accounts.netease).toMatchObject({
                status: 'authenticated', user: { id: '17', nickname }, collections: [{ name: playlist.title }],
            });
        } else {
            expect(reads).toEqual(['profile']);
            expect(document.body.textContent).toContain('读取账号资料失败');
            expect(useOnlineProviderAccountStore.getState().accounts.netease?.user).toBeNull();
        }
        const privateValues = /fixture-private-session|fixture-token/;
        expect(document.body.textContent).not.toMatch(privateValues);
        expect(JSON.stringify([sessionStorage, localStorage, log.mock.calls, app.getSnapshot()])).not.toMatch(privateValues);

        await act(async () => root.unmount());
        app.dispose();
        controller = undefined;
        unregisterOnlineMusicProvider('netease');
        useOnlineProviderAccountStore.setState(initialAccountState);
        setHaloProviderDescriptors(null);
        root = createRoot(container);
        nickname = 'Reloaded profile';
        active.effective.bindingId = 'latest-binding';
        reads.length = 0;
        await reloadProviders();
        await expect(omni.readAccount('netease', 'start')).resolves.toBe('read');
        await show('netease');
        expect(document.body.textContent).toContain(nickname);
        expect(document.querySelector('input[aria-label="Cookie"]')).toBeNull();
        expect(reads).toEqual(['profile', 'playlists']);
        expect(posts).toHaveLength(3);
        const snapshot = await loadProviderAccountSnapshot('netease');
        expect(snapshot).toMatchObject({ user: { id: '17', nickname }, collections: [{ name: playlist.title }] });
        expect(JSON.stringify(snapshot)).not.toMatch(privateValues);
    });

    it('stops rate-limited polling and releases the QR reservation before switching to Cookie', async () => {
        setHaloProviderDescriptors([descriptor('netease', [netease, cookieFlow])]);
        const events: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            if (url.endsWith(providersPath)) return announcement('netease', [netease, cookieFlow]);
            events.push(url.split('?')[0]!.split('/').pop()!);
            if (url.endsWith('/binding/start')) return Response.json({ opId, qrImageDataUrl });
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            return Response.json({ error: 'rate_limited' }, { status: 429 });
        }));
        await show('netease');
        await advance(10_000);
        expect(events).toEqual(['start', 'poll', 'cancel']);
        expect(document.body.textContent).toContain('切换到 Cookie');
        await click('Cookie');
        await fillCookie(pastedCookie);
        await click('扫码');
        await click('Cookie');
        expect(document.querySelector<HTMLInputElement>('input[aria-label="Cookie"]')?.value).toBe('');
    });

    it('releases the native QR reservation immediately on a limited poll', async () => {
        const auth = createHaloOnlineProvider(descriptor('netease', [netease, cookieFlow])).auth!;
        const canceled: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith('/binding/start')) return Response.json({ opId, qrImageDataUrl });
            if (url.endsWith('/binding/cancel')) {
                canceled.push(JSON.parse(String(init?.body)).opId);
                return Response.json({ canceled: true });
            }
            return Response.json({ error: 'rate_limited' }, { status: 429 });
        }));
        const key = await auth.startLogin!();
        await expect(auth.checkLogin!(key)).rejects.toMatchObject({ httpStatus: 429 });
        expect(canceled).toEqual([opId]);
    });

    it('rejects ambiguous, oversized, empty, or multi-line Cookie values before import', () => {
        const normalize = getHaloSourcePolicy('netease')!.cookieLogin!.normalize;
        expect(normalize(pastedCookie)).toBe(sessionCookie);
        expect(normalize('cookie: MUSIC_U=value==')).toBe('MUSIC_U=value==');
        for (const raw of [
            'MUSIC_A=guest', 'MUSIC_U=', 'MUSIC_U=x; __csrf=', 'MUSIC_U=x; MUSIC_U=x',
            'MUSIC_U=x; __csrf=x; __csrf=y', 'MUSIC_U=ab cd', 'MUSIC_U=x\r\nOther: header',
            'MUSIC_U=' + 'x'.repeat(4097), 'MUSIC_U=x; extra=' + 'x'.repeat(8192),
        ]) expect(normalize(raw)).toBeUndefined();
    });

    it('cancels a mismatched login session before submitting any Cookie', async () => {
        setHaloProviderDescriptors([descriptor('netease', [cookieFlow])]);
        const events: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            const path = url.split('/').pop()!;
            events.push(path);
            expect(String(init?.body)).not.toContain('fixture-private-session');
            if (path === 'risk-ack') return Response.json({ riskToken: 'ack' });
            if (path === 'start') return Response.json({ ...cookieStart, flowId: 'qr' });
            return Response.json({ canceled: true });
        }));
        await show('netease');
        await fillCookie(pastedCookie);
        await act(async () => document.querySelector<HTMLButtonElement>('form [role="switch"]')!.click());
        await click('验证并导入');
        expect(events).toEqual(['risk-ack', 'start', 'cancel']);
    });

    it('requires explicit consent on the direct form path and filters Cookie before dispatch', async () => {
        const submit = createHaloOnlineProvider(descriptor('netease', [cookieFlow])).auth!.submitLoginForm!;
        const events: object[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            events.push(JSON.parse(String(init?.body ?? '{}')));
            return url.endsWith('/binding/start') ? Response.json(cookieStart)
                : Response.json({ provider: 'netease', bindingId: 'valid', status: 'ACTIVE' });
        }));
        await expect(submit({ flowId: 'cookie', cookie: pastedCookie })).rejects.toThrow('consent');
        expect(events).toEqual([]);
        await submit({ flowId: 'cookie', cookie: pastedCookie, riskToken: 'ack' });
        expect(events).toEqual([
            { flowId: 'cookie', input: {} },
            { opId, input: { cookie: sessionCookie }, riskToken: 'ack' },
        ]);
    });

    it.each([
        { provider: 'netease', status: 'ACTIVE' },
        { provider: 'netease', bindingId: '  ', status: 'ACTIVE' },
        { provider: 'netease', bindingId: 'other', status: 'REBIND_REQUIRED' },
        { provider: 'netease', bindingId: 'pending', status: 'PENDING_RECOVERY' },
        { provider: 'netease', bindingId: 'old', status: 'ACTIVE' },
        { provider: 'qq', bindingId: 'new', status: 'ACTIVE' },
    ])('rejects a 200 response without a new active Cookie binding for this source (%j)', async confirmation => {
        const source = descriptor('netease', [cookieFlow]);
        Object.assign(source.effective, { bindingId: 'old', bound: true, bindingStatus: 'REBIND_REQUIRED' });
        const onBindingChanged = vi.fn();
        const submit = createHaloOnlineProvider(source, { onBindingChanged }).auth!.submitLoginForm!;
        const events: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            const path = url.split('/').pop()!;
            events.push(path);
            if (path === 'start') return Response.json(cookieStart);
            if (path === 'cancel') return Response.json({ canceled: true });
            return Response.json(confirmation);
        }));
        await expect(submit({ flowId: 'cookie', cookie: pastedCookie, riskToken: 'ack' })).rejects.toThrow();
        expect(onBindingChanged).not.toHaveBeenCalled();
        expect(events).toEqual(['start', 'confirm', 'cancel']);
    });

    it.each([
        [403, 'rebind_required', '重新导入'],
        [429, 'rate_limited', '过于频繁'],
        [503, 'upstream_unavailable', '稍后重试'],
    ] as const)('keeps a failed Cookie confirmation private and retryable (%s)', async (status, error, message) => {
        setHaloProviderDescriptors([descriptor('netease', [cookieFlow])]);
        const events: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            const path = url.split('/').pop()!;
            events.push(path);
            if (path === 'risk-ack') return Response.json({ riskToken: 'ack' });
            if (path === 'start') return Response.json(cookieStart);
            if (path === 'cancel') return Response.json({ canceled: true });
            return Response.json({ error, message: pastedCookie }, { status });
        }));
        await show('netease');
        await act(async () => document.querySelector<HTMLButtonElement>('form [role="switch"]')!.click());
        await fillCookie('MUSIC_A=guest');
        await click('验证并导入');
        expect(events).toEqual([]);
        const input = await fillCookie(pastedCookie);
        await click('验证并导入');
        expect(events).toEqual(['risk-ack', 'start', 'confirm', 'cancel']);
        expect(input.value).toBe('');
        expect(document.body.textContent).toContain(message);
        expect(document.body.textContent).not.toContain('fixture-private-session');
        if (status !== 403) expect(document.body.textContent).not.toContain('已失效');
    });

    it.each(['cookie', 'password', 'sms'])('opens the expired %s flow without starting a QR request', async flowId => {
        const expired = descriptor('netease', neteaseFlows);
        expired.effective.bound = true;
        expired.effective.bindingStatus = 'REBIND_REQUIRED';
        expired.effective.authFlowId = flowId;
        setHaloProviderDescriptors([expired]);
        const fetch = vi.fn();
        vi.stubGlobal('fetch', fetch);
        await show('netease');
        const selectedTab = () => document.querySelector('[role="tab"][aria-selected="true"]')?.textContent;
        expect(selectedTab()).toBe({ cookie: 'Cookie', password: '密码', sms: '验证码' }[flowId]);
        if (flowId === 'cookie') {
            const input = await fillCookie(pastedCookie);
            expect(document.getElementById(input.getAttribute('aria-describedby')!)?.textContent).toContain('可信站点');
            expect(document.querySelector('form [role="status"]')?.textContent).toContain('当前登录状态已失效');
            await click('密码');
            expect(selectedTab()).toBe('密码');
            expect(document.body.textContent).not.toContain('重新导入新的 Cookie');
            await click('Cookie');
            expect(document.querySelector<HTMLInputElement>('input[aria-label="Cookie"]')?.value).toBe('');
        }
        expect(fetch).not.toHaveBeenCalled();
    });

    it.each(['reopen', 'owner', 'provider'])('does not start a previous QR choice on %s', async change => {
        const expired = descriptor('netease', neteaseFlows);
        Object.assign(expired.effective, { bound: true, bindingStatus: 'REBIND_REQUIRED', authFlowId: 'sms' });
        setHaloProviderDescriptors([expired, descriptor('kugou', [channel('qr', '扫码')])]);
        const events: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            const action = url.split('/').pop()!;
            events.push(action);
            return Response.json(action === 'cancel' ? { canceled: true } : { opId, qrImageDataUrl });
        }));
        if (change === 'provider') {
            await show('kugou');
        } else {
            await show('netease');
            await click('扫码');
        }
        expect(events).toEqual(['start']);
        if (change === 'owner') {
            await act(async () => setHaloProviderDescriptors([{
                ...expired, effective: { ...expired.effective, ownerKey: 'next-owner' },
            }]));
        } else {
            if (change === 'reopen') await closeWindow();
            await show('netease');
        }
        expect(document.querySelector('[role="tab"][aria-selected="true"]')?.textContent).toBe('验证码');
        await advance(5_000);
        expect(events).toEqual(['start', 'cancel']);
    });

    it('clears the Cookie field and consent when changing owners on the same form', async () => {
        const expired = descriptor('netease', neteaseFlows);
        Object.assign(expired.effective, { bound: true, bindingStatus: 'REBIND_REQUIRED', authFlowId: 'cookie' });
        setHaloProviderDescriptors([expired]);
        const fetch = vi.fn();
        vi.stubGlobal('fetch', fetch);
        await show('netease');
        await fillCookie(pastedCookie);
        await act(async () => document.querySelector<HTMLButtonElement>('form [role="switch"]')!.click());
        await act(async () => setHaloProviderDescriptors([{
            ...expired, effective: { ...expired.effective, ownerKey: 'next-owner' },
        }]));
        expect(document.querySelector<HTMLInputElement>('input[aria-label="Cookie"]')?.value).toBe('');
        expect(document.querySelector('form [role="switch"]')?.getAttribute('aria-checked')).toBe('false');
        expect(fetch).not.toHaveBeenCalled();
    });

    function native(id: string, source = createHaloOnlineProvider(descriptor(id))) {
        registerOnlineMusicProvider(source);
        controller = createProviderAccountController({
            auth: omniAccountAuthPort,
            accounts: {
                listProviders: () => omni.getProviderSummaries(), getProviderLabel: () => id,
                getStoredActiveProviderId: () => id, setActiveProviderId: silent,
                invalidateActiveRequests: silent, subscribe: () => silent,
            },
            providerAccounts: {
                refresh: readProviderAccount, submitLoginForm: submitProviderLoginForm,
                logout: async () => {}, confirmLogout: async () => false,
            },
            switchCleanup: { leaveProvider: silent, holdsSongsOf: () => false, dropSongsOf: silent },
            clock: windowAccountClock, diagnostics: { appVersion: null, userAgent: 'fixture-private-agent' }, log,
        });
        return controller;
    }

    it('re-reads the QQ order on every Halo open and shows only the current options', async () => {
        const events: string[] = [];
        let flows = [wechat, ptlogin];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) {
                expect(init).toMatchObject({ method: 'GET', mode: 'same-origin', cache: 'no-store', redirect: 'manual' });
                events.push('read');
                return announcement('qq', flows);
            }
            if (url.endsWith('/binding/cancel')) {
                events.push('cancel');
                return Response.json({ canceled: true });
            }
            events.push(JSON.parse(String(init?.body)).flowId);
            return Response.json({ opId, qrImageDataUrl });
        }));

        await show('qq');
        expect(events).toEqual(['read', 'wechat']);
        expect(document.querySelector('[role="tab"][aria-selected="true"]')?.textContent).toContain('微信');
        await closeWindow();
        flows = [ptlogin];
        await show('qq');
        expect(events).toEqual(['read', 'wechat', 'cancel', 'read', 'ptlogin']);
        expect(document.querySelector('[role="tablist"]')).toBeNull();
    });

    it('ignores a closed window’s late QQ announcement while a reopened window uses its own response', async () => {
        const old = delayedResponse();
        const starts: string[] = [];
        let first = true;
        let oldSignal: AbortSignal | null | undefined;
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) {
                if (!first) return announcement('qq', [ptlogin]);
                first = false;
                oldSignal = init?.signal;
                return old.promise;
            }
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            starts.push(JSON.parse(String(init?.body)).flowId);
            return Response.json({ opId, qrImageDataUrl });
        }));
        await show('qq');
        expect(starts).toEqual([]);
        await closeWindow();
        expect(oldSignal?.aborted).toBe(true);
        await show('qq');
        await act(async () => old.respond(announcement('qq', [qq])));
        expect(starts).toEqual(['ptlogin']);
    });

    it.each(['unavailable', 'changed owner', 'empty announcement'])('keeps QQ read-only when the declaration is %s and can retry', async invalid => {
        let available = false;
        const starts: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) {
                if (available) return announcement('qq', [wechat]);
                if (invalid === 'changed owner') return Response.json({ ownerKey: 'fixture-private-other', items: [descriptor('qq')] });
                if (invalid === 'empty announcement') return announcement('qq', []);
                return Response.json({ message: 'fixture-private-upstream' }, { status: 503 });
            }
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            starts.push(JSON.parse(String(init?.body)).flowId);
            return Response.json({ opId, qrImageDataUrl });
        }));

        await show('qq');
        expect(starts).toEqual([]);
        available = true;
        await click('重试');
        expect(starts).toEqual(['wechat']);
    });

    it('cancels a late operation before a reopened Halo window requests its new QR', async () => {
        const pending = delayedResponse();
        const events: string[] = [];
        let flows = [wechat];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) return announcement('qq', flows);
            const body = JSON.parse(String(init?.body));
            if (url.endsWith('/binding/cancel')) {
                events.push(`cancel:${body.opId}`);
                return Response.json({ canceled: true });
            }
            events.push(body.flowId);
            return events.length === 1 ? pending.promise : Response.json({ opId: 'fixture-new-op', qrImageDataUrl });
        }));
        await show('qq');
        await closeWindow();
        flows = [ptlogin];
        await show('qq');
        expect(events).toEqual(['wechat']);
        await act(async () => pending.respond(Response.json({ opId, qrImageDataUrl })));
        expect(events).toEqual(['wechat', `cancel:${opId}`, 'ptlogin']);
    });

    it.each([
        ['qq', 'provider', '402'], ['netease', 'provider', '800'],
        ['qq', 'local', null], ['netease', 'local', null],
    ])('distinguishes plain and scanned expiration for %s (%s)', async (id, expiry, expiredCode) => {
        let scanned = false;
        let polls = 0;
        let reads = 0;
        const flow = id === 'qq' ? wechat : netease;
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            if (url.endsWith(providersPath)) {
                reads++;
                return announcement(id, id === 'qq' ? [wechat, ptlogin] : [netease]);
            }
            if (url.endsWith('/binding/start')) {
                polls = 0;
                return Response.json({ opId, qrImageDataUrl, slotDeadline: new Date(Date.now() + 3900).toISOString() });
            }
            if (url.includes('/binding/poll?')) {
                polls++;
                if (scanned && polls === 1) {
                    await new Promise(resolve => setTimeout(resolve, 37));
                    return Response.json({ state: 'SCANNED', upstreamCode: id === 'qq' ? '404' : '802',
                        nickname: 'fixture-private-nickname', qrKey: 'fixture-private-key' });
                }
                if (expiry === 'provider') return Response.json({
                    state: 'EXPIRED', upstreamErrorKey: 'qr_expired', upstreamCode: expiredCode, message: 'fixture-private-upstream',
                });
                return Response.json({ state: 'WAITING' });
            }
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            throw new Error('Unexpected request');
        }));

        await show(id);
        await advance(3900);
        expect(document.body.textContent).toContain('二维码已过期');
        expect(document.body.textContent).not.toContain('复制诊断');
        const readsBeforeScanned = reads;
        scanned = true;
        await click('刷新二维码');
        await advance(1837);
        expect(document.body.textContent).toContain('请在手机确认');
        await advance(2063);
        expect(document.body.textContent).toContain('扫码确认已超时');
        expect(document.body.textContent).toContain('Halo 可达 · 尚未绑定');
        expect(reads).toBeGreaterThan(readsBeforeScanned);
        await click('复制诊断');
        const report = writeText.mock.calls[0]?.[0];
        expect(report).toMatch(/QR poll: scanned .*37 ms/);
        expect(report).toContain('expired_after_scan');
        if (expiredCode) expect(report).toContain(`upstream ${expiredCode}`);
        if (id === 'qq') {
            expect(report).toContain('QQ login channels: wechat, ptlogin');
            expect(report).toContain(`QQ login method shown: ${flow.id} (picker)`);
        }
        expect(report).not.toMatch(/fixture-private|https?:|data:image/);
        await click('刷新二维码');
        expect(document.body.textContent).not.toContain('复制诊断');
    });

    it('uses the native Folia method resolution and ignores the earlier response after close', async () => {
        const app = native('qq');
        const old = delayedResponse();
        const reads: string[] = [];
        const starts: string[] = [];
        let oldSignal: AbortSignal | null | undefined;
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) {
                reads.push('read');
                if (reads.length !== 1) return announcement('qq', [ptlogin]);
                oldSignal = init?.signal;
                return old.promise;
            }
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            starts.push(JSON.parse(String(init?.body)).flowId);
            return Response.json({ opId, qrImageDataUrl });
        }));

        const closed = app.startLogin('qq');
        app.closeLogin();
        expect(oldSignal?.aborted).toBe(true);
        await app.startLogin('qq');
        await advance(0);
        expect(starts).toEqual(['ptlogin']);
        old.respond(announcement('qq', [wechat, qq]));
        expect((await closed).status).toBe('superseded');
        expect(starts).toEqual(['ptlogin']);
        expect(reads).toHaveLength(2);
    });

    it('can close Folia during the read for a QR retry without starting another operation', async () => {
        const app = native('qq');
        const delayed = delayedResponse();
        let reads = 0;
        let starts = 0;
        let retrySignal: AbortSignal | null | undefined;
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) {
                if (++reads === 1) return announcement('qq', [wechat]);
                retrySignal = init?.signal;
                return delayed.promise;
            }
            if (url.endsWith('/binding/start')) {
                starts++;
                return Response.json({ opId, qrImageDataUrl, slotDeadline: new Date(Date.now() + 1000).toISOString() });
            }
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            throw new Error('Unexpected request');
        }));

        await app.startLogin('qq');
        await advance(1000);
        expect(app.getSnapshot().login).toMatchObject({ phase: 'expired', selfCheck: null });
        expect(reads).toBe(1);
        await app.retryLogin();
        await advance(0);
        app.closeLogin();
        expect(retrySignal?.aborted).toBe(true);
        delayed.respond(announcement('qq', [ptlogin]));
        await advance(0);
        expect(starts).toBe(1);
    });

    it('retries a failed Folia declaration without using the previous QQ method', async () => {
        const app = native('qq');
        let available = false;
        const starts: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) {
                return available ? announcement('qq', [ptlogin]) : Response.json({ message: 'fixture-private-hint' }, { status: 503 });
            }
            if (url.endsWith('/binding/start')) {
                starts.push(JSON.parse(String(init?.body)).flowId);
                return Response.json({ opId, qrImageDataUrl });
            }
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            throw new Error('Unexpected request');
        }));

        await app.startLogin('qq');
        await advance(0);
        expect(app.getSnapshot().login).toMatchObject({ phase: 'error' });
        expect(starts).toEqual([]);
        expect(JSON.stringify(log.mock.calls)).not.toContain('fixture-private');
        available = true;
        await app.retryLogin();
        await advance(0);
        expect(starts).toEqual(['ptlogin']);
        expect(app.getSnapshot().login).toMatchObject({ phase: 'waiting' });
    });

    it('treats a native QR that has already expired on arrival as a plain expiration', async () => {
        const app = native('netease');
        const canceled = vi.fn();
        const check = vi.fn(() => announcement('netease'));
        const fetch = vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) return check();
            if (url.endsWith('/binding/start')) {
                return Response.json({ opId, qrImageDataUrl, slotDeadline: new Date().toISOString() });
            }
            if (url.endsWith('/binding/cancel')) {
                canceled(JSON.parse(String(init?.body)).opId);
                return Response.json({ canceled: true });
            }
            throw new Error('Unexpected request');
        });
        vi.stubGlobal('fetch', fetch);
        await app.startLogin('netease');
        await advance(0);
        expect(app.getSnapshot().login).toMatchObject({ phase: 'expired', failure: { case: { id: 'code-expired' } }, selfCheck: null });
        expect(canceled).toHaveBeenCalledExactlyOnceWith(opId);
        expect(check).not.toHaveBeenCalled();
    });

    it('copies the real scanned round through native Folia diagnostics and keeps logs private', async () => {
        const app = native('qq');
        let polls = 0;
        let starts = 0;
        let reads = 0;
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            if (url.endsWith(providersPath)) {
                reads++;
                return announcement('qq', [wechat]);
            }
            if (url.endsWith('/binding/start')) {
                starts++;
                polls = 0;
                return Response.json({ opId, qrImageDataUrl, slotDeadline: new Date(Date.now() + 10_000).toISOString() });
            }
            if (url.includes('/binding/poll?')) {
                return ++polls === 1
                    ? Response.json({ state: 'SCANNED', upstreamCode: '404', nickname: 'fixture-private-nickname' })
                    : Response.json({ state: 'EXPIRED', upstreamErrorKey: 'qr_expired', upstreamCode: '402', message: 'fixture-private-upstream' });
            }
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            throw new Error('Unexpected request');
        }));
        await app.startLogin('qq');
        await advance(4000);
        const login = app.getSnapshot().login;
        expect(login?.phase).toBe('expired');
        expect(login?.selfCheck?.status).toBe('done');
        expect(reads).toBe(2);
        await act(async () => root.render(createElement(LoginDetails, {
            providerId: 'qq', providerLabel: 'QQ', failure: login!.failure!, selfCheck: null, reportElsewhere: 'Halo',
            buildReport: async () => {
                const result = await app.buildLoginDiagnosticReport();
                return result.status === 'ok' ? result.report : '';
            },
        })));
        await click('home.qrDiagnosticsCopy');
        const report = writeText.mock.calls[0]?.[0];
        expect(report).toContain('expired_after_scan');
        expect(report).toContain('upstream 402');
        expect(report).toContain('QQ login channels: wechat');
        expect(report).toContain('QQ login method shown: wechat (no picker)');
        expect(report).not.toMatch(/fixture-private|https?:|data:image/);
        expect(JSON.stringify(log.mock.calls)).not.toContain('fixture-private');
        await app.retryLogin();
        await advance(0);
        expect(starts).toBe(2);
    });

    it.each(['qq', 'netease'])('expires the native %s pane at a deadline shortened by its scanned response', async id => {
        const app = native(id);
        const cancels = vi.fn();
        let polls = 0;
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) return announcement(id, id === 'qq' ? [wechat] : [netease]);
            if (url.endsWith('/binding/start')) {
                return Response.json({ opId, qrImageDataUrl, slotDeadline: new Date(Date.now() + 10_000).toISOString() });
            }
            if (url.includes('/binding/poll?')) {
                polls++;
                return Response.json({
                    state: 'SCANNED', slotDeadline: new Date(Date.now() + 350).toISOString(), upstreamCode: id === 'qq' ? '404' : '802',
                });
            }
            if (url.endsWith('/binding/cancel')) {
                cancels(JSON.parse(String(init?.body)).opId);
                return Response.json({ canceled: true });
            }
            throw new Error('Unexpected request');
        }));

        await app.startLogin(id);
        await advance(2349);
        expect(app.getSnapshot().login).toMatchObject({ phase: 'scanned', selfCheck: null });
        await advance(1);
        expect(app.getSnapshot().login).toMatchObject({ phase: 'expired', failure: { case: { id: 'expired-after-scan' } }, selfCheck: { status: 'done' } });
        expect(polls).toBe(1);
        expect(cancels).toHaveBeenCalledExactlyOnceWith(opId);
        const diagnostics = await omni.getLoginDiagnostics(id);
        expect(diagnostics).toContainEqual({ text: 'QR expiry: expired_after_scan (2350 ms)' });
    });

    it('copies the QQ exchange code and the selected channel after the user changes tabs', async () => {
        const starts: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith(providersPath)) return announcement('qq', [wechat, ptlogin]);
            if (url.endsWith('/binding/start')) {
                starts.push(JSON.parse(String(init?.body)).flowId);
                return Response.json({ opId: `${opId}-${starts.length}`, qrImageDataUrl });
            }
            if (url.endsWith('/binding/confirm')) {
                await new Promise(resolve => setTimeout(resolve, 29));
                return Response.json({
                    error: 'protocol_error', upstreamCode: 20279, message: 'fixture-private-upstream',
                }, { status: 502 });
            }
            if (url.includes('/binding/poll?')) return Response.json({ state: 'CONFIRMED', upstreamCode: '0' });
            if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
            throw new Error('Unexpected request');
        }));
        await show('qq');
        const tabs = [...document.querySelectorAll<HTMLButtonElement>('[role="tab"]')];
        expect(tabs).toHaveLength(2);
        await act(async () => tabs[1]!.click());
        expect(starts).toEqual(['wechat', 'ptlogin']);
        await advance(1829);
        await click('复制诊断');
        const report = writeText.mock.calls[0]?.[0];
        expect(report).toContain('QQ login method shown: ptlogin (picker)');
        expect(report).toContain('Binding confirm: protocol_error [upstream 20279] (29 ms)');
        expect(report).not.toContain('fixture-private');
    });

    it.each(['8821', '8822', '123456789012345', '8821\nfixture-private-label'])(
        'copies only a constrained NetEase business code (%s)', async upstreamCode => {
            const app = native('netease');
            vi.stubGlobal('fetch', vi.fn(async (url: string) => {
                if (url.endsWith(providersPath)) return announcement('netease');
                if (url.endsWith('/binding/start')) return Response.json({ opId, qrImageDataUrl });
                if (url.includes('/binding/poll?')) return Response.json({
                    state: 'REJECTED', upstreamErrorKey: 'upstream_rejected', upstreamCode,
                    message: 'fixture-private-upstream', failureHint: 'fixture-private-hint',
                });
                if (url.endsWith('/binding/cancel')) return Response.json({ canceled: true });
                throw new Error('Unexpected request');
            }));

            await app.startLogin('netease');
            await advance(2000);
            const report = await app.buildLoginDiagnosticReport();
            expect(report.status).toBe('ok');
            const text = report.status === 'ok' ? report.report : '';
            expect(text).toContain('upstream_rejected');
            if (upstreamCode === '8821' || upstreamCode === '8822') expect(text).toContain(`upstream ${upstreamCode}`);
            else expect(text).not.toContain(upstreamCode.split('\n')[0]);
            expect(text).not.toContain('fixture-private');
            expect(JSON.stringify(log.mock.calls)).not.toContain('fixture-private');
        },
    );
});
