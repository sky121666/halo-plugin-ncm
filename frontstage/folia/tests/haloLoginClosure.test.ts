// @vitest-environment jsdom

import { act, createElement, StrictMode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { LoginDetails } from '../../../src/components/login/window/LoginMessage';
import { LoginScreen } from '../../../src/components/login/window/LoginScreen';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { setHaloProviderDescriptors, type HaloAuthFlowDto } from '../../../src/halo/haloAuthFlows';
import { createHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import type { LibraryLoginCompletion } from '../../../src/library/core/account/account.contract';
import { omniAccountAuthPort, windowAccountClock } from '../../../src/library/core/account/providerAccountDeps.service';
import { createProviderAccountController } from '../../../src/library/core/account/providerAccountController.service';
import { omni } from '../../../src/services/onlineMusic/omni';
import { registerOnlineMusicProvider, unregisterOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';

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

const descriptor = (id: string, authFlows = id === 'qq' ? [qq, wechat] : [netease]): HaloProviderDescriptorDto => ({
    id, authFlows, displayName: id, order: 10, enabled: true, badge: { glyph: 'Q', color: '#16A34A' },
    playbackSurface: 'audio', accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'FIXED_UPSTREAM',
    capabilities: ['AUTH'], lyricFormats: [], supportsGuestPreflight: false,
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
        setHaloProviderDescriptors([]);
        config.remove();
        container.remove();
        Reflect.deleteProperty(navigator, 'clipboard');
        vi.useRealTimers();
        vi.unstubAllGlobals();
    });

    function show(providerId: string, open = true) {
        function draw(isOpen: boolean) {
            root.render(createElement(StrictMode, null, createElement(LoginScreen, {
                isOpen, onClose: () => draw(false), rows: [], activeProviderId: null,
                chosen: { providerId, lead: 'sign-in' }, login: null,
                onChoose: silent, onStart: silent, onSelectMethod: silent, onReopenBrowser: silent,
                onRestartService: silent, onSwitch: silent, onSignOut: silent, onSync: silent,
                onSubmitForm: async (): Promise<LibraryLoginCompletion> => ({ sessionId: 1, providerId, outcome: 'refresh-failed' }),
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

    function native(id: string) {
        const source = createHaloOnlineProvider(descriptor(id));
        registerOnlineMusicProvider(source);
        controller = createProviderAccountController({
            auth: omniAccountAuthPort,
            accounts: {
                listProviders: () => omni.getProviderSummaries(), getProviderLabel: () => id,
                getStoredActiveProviderId: () => id, setActiveProviderId: silent,
                invalidateActiveRequests: silent, subscribe: () => silent,
            },
            providerAccounts: {
                refresh: async () => false, submitLoginForm: async () => {},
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
