// @vitest-environment jsdom

import { act, createElement, StrictMode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useHaloLoginPane } from '../../../src/halo/HaloProviderLogin';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { setHaloProviderDescriptors } from '../../../src/halo/haloAuthFlows';
import { createHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import type { LibraryAccountAuthPort, LibraryLoginCompletion } from '../../../src/library/core/account/account.contract';
import { createProviderLoginSession } from '../../../src/library/core/account/providerLoginSession.service';

vi.mock('react-i18next', async importOriginal => ({
    ...await importOriginal<typeof import('react-i18next')>(),
    useTranslation: () => ({ t: (key: string) => key }),
}));

const ownerKey = 'fixture-owner-generation';
const firstOp = 'first-fixture-operation';
const nextOp = 'next-fixture-operation';
const onComplete = async (): Promise<LibraryLoginCompletion> => ({
    sessionId: 1, providerId: 'qq', outcome: 'refresh-failed',
});
const descriptor: HaloProviderDescriptorDto = {
    id: 'qq', displayName: 'QQ', badge: { glyph: 'Q', color: '#16A34A' }, order: 10, enabled: true,
    playbackSurface: 'audio', accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'FIXED_UPSTREAM',
    capabilities: ['AUTH'], operations: ['AUTH'], authFlows: [
        { id: 'qq', kind: 'QR', label: '手机 QQ', multiReplicaStateless: false, requiresUpstreamServer: false, fields: [] },
    ],
    lyricFormats: [], supportsGuestPreflight: false,
    effective: { ownerKey, canBind: true, bound: false, canPublicRead: true, canWrite: false },
};

function LoginPane({ isOpen, complete = onComplete }: { isOpen: boolean; complete?: typeof onComplete }) {
    const pane = useHaloLoginPane({ enabled: true, isOpen, done: false, providerId: 'qq', providerLabel: 'QQ', onComplete: complete });
    return pane?.message ?? null;
}

describe('Halo QR login pane diagnostics', () => {
    let container: HTMLDivElement;
    let root: Root;
    let config: HTMLScriptElement;

    beforeEach(() => {
        vi.useFakeTimers();
        vi.setSystemTime(new Date('2099-01-03T12:00:00Z'));
        vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
        setHaloProviderDescriptors([descriptor]);
        config = document.createElement('script');
        config.type = 'application/json';
        config.id = 'halo-music-config';
        config.textContent = JSON.stringify({ authenticated: true, ownerKey });
        document.body.appendChild(config);
        container = document.createElement('div');
        document.body.appendChild(container);
        root = createRoot(container);
    });

    afterEach(async () => {
        await act(async () => root.unmount());
        vi.useRealTimers();
        config.remove();
        container.remove();
        setHaloProviderDescriptors([]);
        Reflect.deleteProperty(navigator, 'clipboard');
        vi.unstubAllGlobals();
    });

    const render = (root: Root, isOpen: boolean, strict = false, complete?: typeof onComplete) => act(async () => {
        const pane = createElement(LoginPane, { isOpen, complete });
        root.render(strict ? createElement(StrictMode, null, pane) : pane);
    });

    it('shows and copies the scoped diagnostic after QR creation fails', async () => {
        const writeText = vi.fn(async (_text: string) => {});
        vi.stubGlobal('isSecureContext', true);
        Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
        const requests: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            requests.push(url);
            if (url.endsWith('/binding/start')) {
                return Response.json({ error: 'conflict', message: 'fixture-private-upstream-message' }, { status: 409 });
            }
            if (url.endsWith('/music/v1/providers')) {
                return Response.json({ ownerKey, items: [{ ...descriptor, qrKey: 'fixture-private-qr', cookie: 'fixture-private-cookie' }] });
            }
            throw new Error('Unexpected request');
        }));

        await render(root, true, true);
        expect(container.textContent).toContain('Halo 可达 · 尚未绑定');
        expect(requests.map(url => url.slice(url.lastIndexOf('/')))).toEqual(['/providers', '/start', '/providers']);
        expect(requests.some(url => /\/binding\/(status|cancel)$/.test(url))).toBe(false);

        const copy = [...container.querySelectorAll('button')].find(button => button.textContent === '复制诊断');
        expect(copy).toBeDefined();
        await act(async () => copy!.click());
        const [report] = writeText.mock.calls[0] ?? [];
        expect(report).toContain('Halo API: reachable (HTTP 200)');
        expect(report).toContain('Halo binding: absent');
        expect(report).toMatch(/QR creation: conflict \(\d+ ms\)/);
        expect(report).not.toContain('fixture-private');
        expect(report).not.toContain(ownerKey);
    });

    it('expires between polls, ignores an in-flight reply and can request a new QR', async () => {
        const polls: string[] = [];
        const canceled: string[] = [];
        let started = 0;
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith('/music/v1/providers')) return Response.json({ ownerKey, items: [descriptor] });
            if (url.endsWith('/binding/start')) {
                return Response.json({
                    opId: ++started === 1 ? firstOp : nextOp,
                    qrImageDataUrl: 'data:image/png;base64,fixture',
                    slotDeadline: new Date(Date.now() + 2500).toISOString(),
                });
            }
            if (url.includes('/binding/poll?')) {
                polls.push(url);
                await new Promise(resolve => setTimeout(resolve, 1000));
                return Response.json({ state: 'CONFIRMED' });
            }
            if (url.endsWith('/binding/cancel')) {
                canceled.push(JSON.parse(String(init?.body)).opId);
                return Response.json({ canceled: true });
            }
            throw new Error('Unexpected request');
        }));

        await render(root, true);
        await act(async () => vi.advanceTimersByTimeAsync(2499));
        expect(polls).toHaveLength(1);
        expect(container.textContent).not.toContain('二维码已过期');
        await act(async () => vi.advanceTimersByTimeAsync(1));
        expect(container.textContent).toContain('二维码已过期');
        await act(async () => vi.advanceTimersByTimeAsync(5000));
        expect(polls).toHaveLength(1);
        expect(canceled).toEqual([firstOp]);

        const refresh = [...container.querySelectorAll('button')].find(button => button.textContent === '刷新二维码');
        await act(async () => refresh!.click());
        expect(started).toBe(2);
        expect(container.textContent).not.toContain('二维码已过期');
    });

    it('recovers transient polls and copies only the observed outcome of the post-bind profile read', async () => {
        const writeText = vi.fn(async (_text: string) => {});
        vi.stubGlobal('isSecureContext', true);
        Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
        let polls = 0;
        let starts = 0;
        let providerReads = 0;
        let profileReads = 0;
        const bindingId = 'synthetic-private-binding';
        const complete = async () => {
            const confirmedProvider = createHaloOnlineProvider({
                ...descriptor, capabilities: ['AUTH', 'LIBRARY_READ'], operations: ['AUTH', 'PROFILE'],
                effective: { ...descriptor.effective, bound: true, bindingId },
            });
            await confirmedProvider.auth?.getLoginStatus().catch(() => undefined);
            return onComplete();
        };
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            if (url.endsWith('/binding/start')) {
                starts++;
                return Response.json({ opId: firstOp, qrImageDataUrl: 'data:image/png;base64,fixture-private-qr',
                    slotDeadline: new Date(Date.now() + 15_000).toISOString() });
            }
            if (url.includes('/binding/poll?')) {
                if (++polls === 1) return Response.json({ error: 'upstream_unavailable' }, { status: 503 });
                if (polls === 2) return Response.json({ state: 'SCANNED', nickname: 'fixture-private-profile' });
                return Response.json({ state: 'CONFIRMED', upstreamCode: 'fixture-private-upstream-value' });
            }
            if (url.endsWith('/binding/confirm')) return Response.json({ bindingId });
            if (url.includes('/me/profile')) {
                profileReads++;
                await new Promise(resolve => setTimeout(resolve, 73));
                return Response.json({ error: 'protocol_error', message: 'synthetic-private-profile' }, { status: 502 });
            }
            if (url.endsWith('/music/v1/providers')) {
                providerReads++;
                return Response.json({ ownerKey, items: [descriptor] });
            }
            throw new Error('Unexpected request');
        }));

        await render(root, true, false, complete);
        await act(async () => vi.advanceTimersByTimeAsync(3600));
        expect(container.textContent).toContain('请在手机确认');
        await act(async () => vi.advanceTimersByTimeAsync(1873));
        const copy = [...container.querySelectorAll('button')].find(button => button.textContent === '复制诊断');
        await act(async () => copy!.click());
        const [report] = writeText.mock.calls[0] ?? [];
        expect(report).toMatch(/QR poll: confirmed \(\d+ ms\)/);
        expect(report).toMatch(/QR poll: upstream_unavailable \(\d+ ms\)/);
        expect(report).toMatch(/Binding confirm: ok \(\d+ ms\)/);
        expect(report).toContain('Account profile: protocol_error (73 ms)');
        expect(report).not.toMatch(/fixture-private|fixture-owner|fixture-operation|https?:/);
        expect(report).not.toContain('synthetic-private-');
        expect({ starts, polls, providerReads, profileReads }).toEqual({ starts: 1, polls: 3, providerReads: 2, profileReads: 1 });
    });

    it('uses the announced default and exact expiry through the native source auth callbacks', async () => {
        const calls: string[] = [];
        const bindings: string[] = [];
        const preferred = { ...descriptor.authFlows[0]!, id: 'qqmusic', label: 'QQ 音乐' };
        const fresh = { ...descriptor, authFlows: [preferred, ...descriptor.authFlows] };
        const auth = createHaloOnlineProvider(descriptor).auth!;
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            calls.push(url);
            if (url.endsWith('/music/v1/providers')) return Response.json({ ownerKey, items: [fresh] });
            if (url.endsWith('/binding/start')) {
                bindings.push(JSON.parse(String(init?.body)).flowId);
                return Response.json({ opId: firstOp, qrImageDataUrl: 'data:image/png;base64,fixture',
                    slotDeadline: new Date(Date.now() + 2300).toISOString() });
            }
            if (url.includes('/binding/poll?')) {
                return Response.json({ opId: firstOp, state: 'WAITING', slotDeadline: new Date(Date.now() + 120_000).toISOString() });
            }
            throw new Error('Unexpected request');
        }));

        if (!auth.startLogin || !auth.checkLogin) throw new Error('Missing advertised QQ QR login callbacks');
        expect(await auth.resolveLoginMethods!()).toMatchObject([
            { id: 'qqmusic', preferred: true }, { id: 'qq', preferred: false },
        ]);
        const key = await auth.startLogin!();
        expect(calls.filter(url => url.endsWith('/music/v1/providers'))).toHaveLength(1);
        expect(bindings).toEqual(['qqmusic']);
        expect(auth.getLoginTtlMs?.()).toBe(2300);
        await vi.advanceTimersByTimeAsync(1800);
        expect(await auth.checkLogin!(key)).toEqual({ state: 'waiting' });
        expect(auth.getLoginTtlMs?.()).toBe(500);
        await vi.advanceTimersByTimeAsync(500);
        expect(await auth.checkLogin!(key)).toEqual({ state: 'expired' });
        expect(calls.filter(url => url.includes('/binding/poll?'))).toHaveLength(1);
    });

    it('uses the Halo whitelist when the Folia host copies native auth diagnostics', async () => {
        const source = createHaloOnlineProvider(descriptor).auth!;
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            if (url.endsWith('/binding/start')) return Response.json({
                error: 'protocol_error', message: 'synthetic-private-upstream https://sample.invalid',
            }, { status: 502 });
            if (url.endsWith('/music/v1/providers')) return Response.json({ ownerKey, items: [descriptor] });
            throw new Error('Unexpected request');
        }));
        const auth: LibraryAccountAuthPort = {
            getProviderCapabilities: () => ({ auth: true }),
            resolveLoginMethods: async () => [],
            startLogin: async () => {
                const key = await source.startLogin!();
                return { key, imageUrl: '' };
            },
            checkLogin: async () => ({ state: 'waiting' }), cancelLogin: async () => {},
            confirmsLoginInBrowser: () => false, opensLoginPageItself: () => false, openLoginPage: async () => {},
            getLoginTtlMs: () => null, getLoginTexts: () => null, getLoginLocalService: () => null,
            canRunLoginSelfCheck: source.canRunLoginSelfCheck!, runLoginSelfCheck: source.runLoginSelfCheck!,
            getLoginDiagnostics: source.getLoginDiagnostics!, checksAfterLogin: () => false, checkAfterLogin: async () => null,
            hasSetup: () => false, getSetup: async () => null, dropRequestLimits: () => {},
            runSetupAction: async () => { throw new Error('Unexpected setup action'); },
        };
        const session = createProviderLoginSession({
            auth,
            clock: { now: Date.now, setTimeout: (callback, ms) => window.setTimeout(callback, ms),
                clearTimeout: handle => window.clearTimeout(handle as number) },
            diagnostics: { appVersion: null, userAgent: 'synthetic-private-agent', origin: 'https://sample.invalid' },
            log: () => {},
        });
        try {
            await session.start('qq').settled;
            const report = await session.buildDiagnosticReport();
            expect(report).toContain('QR creation: protocol_error (0 ms)');
            expect(report).toContain('Halo API: reachable (HTTP 200)');
            expect(report).not.toMatch(/https?:|synthetic-private|fixture-owner/);
        } finally {
            session.dispose();
        }
    });

    it('sends only the displayed opId when refreshing and closing the pane', async () => {
        const canceled: Array<{ opId: string; owner: string | null }> = [];
        let started = 0;
        vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
            if (url.endsWith('/music/v1/providers')) return Response.json({ ownerKey, items: [descriptor] });
            if (url.endsWith('/binding/start')) {
                return Response.json({ opId: ++started === 1 ? firstOp : nextOp, qrImageDataUrl: 'data:image/png;base64,fixture' });
            }
            if (url.endsWith('/binding/cancel')) {
                const { opId } = JSON.parse(String(init?.body)) as { opId: string };
                canceled.push({ opId, owner: new Headers(init?.headers).get('X-Music-Expected-Owner') });
                return Response.json({ canceled: true });
            }
            throw new Error('Unexpected request');
        }));

        await render(root, true);
        const refresh = [...container.querySelectorAll('button')].find(button => button.textContent?.trim() === '刷新');
        expect(refresh).toBeDefined();
        await act(async () => refresh!.click());
        await render(root, false);

        expect(canceled).toEqual([{ opId: firstOp, owner: ownerKey }, { opId: nextOp, owner: ownerKey }]);
    });
});
