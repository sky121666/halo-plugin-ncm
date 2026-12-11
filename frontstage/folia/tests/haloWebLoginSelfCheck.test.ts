import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createHaloWebLoginSelfCheck } from '../../../src/halo/haloWebLoginSelfCheck';
import { formatLoginSelfCheck } from '../../../src/services/onlineMusic/login/loginDiagnosticReport';

const origin = 'https://music.example.test';
const ownerKey = 'fixture-owner-generation';
const fieldsToExclude = {
    accountId: 'private-account-marker',
    nickname: 'private-profile-marker',
    cookie: 'private-cookie-marker',
    deviceId: 'private-device-marker',
    qrKey: 'private-qr-marker',
    upstreamUrl: 'https://private-upstream.example.test/path',
};

const reply = (providerId: string, bound: boolean, owner = ownerKey) => Response.json({
    ownerKey: owner,
    items: [{ id: providerId, effective: { ownerKey: owner, bound, canReadLibrary: bound }, ...fieldsToExclude }],
});

describe('Halo Web login self-check', () => {
    beforeEach(() => {
        vi.stubGlobal('window', { location: new URL(`${origin}/music`) });
    });

    afterEach(() => {
        vi.useRealTimers();
        vi.unstubAllGlobals();
    });

    it.each(['qq', 'netease'])('reads only the configured Halo descriptor and reports own binding for %s', async providerId => {
        const fetch = vi.fn(async () => reply(providerId, true));
        vi.stubGlobal('fetch', fetch);
        const check = createHaloWebLoginSelfCheck(providerId, '/base/music/v1/', ownerKey);

        expect(check.canRunLoginSelfCheck()).toBe(true);
        const result = await check.runLoginSelfCheck();
        expect(fetch).toHaveBeenCalledExactlyOnceWith(`${origin}/base/music/v1/providers`, expect.objectContaining({
            method: 'GET', mode: 'same-origin', credentials: 'same-origin', redirect: 'manual', cache: 'no-store',
        }));
        expect(result).toMatchObject({ providerId, runtime: 'web', proxy: null, hosts: [], backend: {
            status: 'remote', port: null, probe: { ok: true, httpStatus: 200, error: null },
        } });
        const diagnostics = await check.getLoginDiagnostics();
        expect(diagnostics).toEqual([{ text: 'Halo binding: present' }]);
        const serialized = JSON.stringify({ result, diagnostics });
        for (const secret of [ownerKey, ...Object.values(fieldsToExclude), origin]) expect(serialized).not.toContain(secret);
    });

    it('never reports the binding from a different owner generation', async () => {
        vi.stubGlobal('fetch', vi.fn(async () => reply('qq', true, 'another-owner-generation')));
        const check = createHaloWebLoginSelfCheck('qq', '/music/v1', ownerKey);

        const result = await check.runLoginSelfCheck();
        expect(result?.backend?.probe?.ok).toBe(true);
        expect(await check.getLoginDiagnostics()).toEqual([{ text: 'Halo binding: session-changed' }]);
        expect(JSON.stringify(result)).not.toContain('another-owner-generation');
    });

    it('distinguishes an unbound owner from a signed-out browser', async () => {
        const fetch = vi.fn().mockResolvedValueOnce(reply('qq', false)).mockResolvedValueOnce(reply('qq', false, 'guest'));
        vi.stubGlobal('fetch', fetch);
        const check = createHaloWebLoginSelfCheck('qq', '/music/v1', ownerKey);

        expect((await check.runLoginSelfCheck())?.backend?.probe?.ok).toBe(true);
        expect(await check.getLoginDiagnostics()).toEqual([{ text: 'Halo binding: absent' }]);
        expect((await check.runLoginSelfCheck())?.backend?.probe?.ok).toBe(true);
        expect(await check.getLoginDiagnostics()).toEqual([{ text: 'Halo binding: sign-in-required' }]);
    });

    it.each([401, 403, 429, 502])('keeps HTTP %i distinct from network failure and discards the response body', async status => {
        const body = JSON.stringify(fieldsToExclude);
        vi.stubGlobal('fetch', vi.fn(async () => new Response(body, { status })));
        const check = createHaloWebLoginSelfCheck('qq', '/music/v1', ownerKey);

        const result = await check.runLoginSelfCheck();
        expect(result?.backend?.probe).toMatchObject({ ok: true, httpStatus: status, error: null });
        expect(await check.getLoginDiagnostics()).toEqual([
            { text: `Halo binding: ${status === 401 ? 'sign-in-required' : 'unknown'}` },
        ]);
        expect(JSON.stringify(result)).not.toContain(fieldsToExclude.cookie);
    });

    it('does not interpret a login redirect or a successful HTML response as a binding', async () => {
        const fetch = vi.fn().mockResolvedValueOnce(new Response(null, { status: 302, headers: { Location: '/login' } }))
            .mockResolvedValueOnce(new Response(`<html>${fieldsToExclude.nickname}</html>`, { status: 200 }));
        vi.stubGlobal('fetch', fetch);
        const check = createHaloWebLoginSelfCheck('qq', '/music/v1', ownerKey);

        expect((await check.runLoginSelfCheck())?.backend?.probe?.httpStatus).toBe(302);
        expect(await check.getLoginDiagnostics()).toEqual([{ text: 'Halo binding: unknown' }]);
        expect((await check.runLoginSelfCheck())?.backend?.probe?.httpStatus).toBe(200);
        expect(await check.getLoginDiagnostics()).toEqual([{ text: 'Halo binding: unknown' }]);
    });

    it('records a fixed network error without copying an exception or an upstream address into the report', async () => {
        vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError(JSON.stringify(fieldsToExclude)); }));
        const check = createHaloWebLoginSelfCheck('qq', '/music/v1', ownerKey);

        const result = await check.runLoginSelfCheck();
        expect(result?.backend?.probe).toMatchObject({ ok: false, httpStatus: null, error: { code: 'NETWORK_ERROR' } });
        const report = formatLoginSelfCheck({ status: 'done', result: result!, verdict: {
            kind: 'remote-unreachable', detail: null, proxy: null,
        } }).join('\n');
        expect(report).toContain('NETWORK_ERROR');
        for (const secret of Object.values(fieldsToExclude)) expect(report).not.toContain(secret);
    });

    it('aborts a stalled probe at the Web deadline', async () => {
        vi.useFakeTimers();
        const fetch = vi.fn((_url: string, init: RequestInit) => new Promise<Response>((_resolve, reject) => {
            init.signal!.addEventListener('abort', () => reject(init.signal!.reason));
        }));
        vi.stubGlobal('fetch', fetch);
        const check = createHaloWebLoginSelfCheck('netease', '/music/v1', ownerKey);

        const pending = check.runLoginSelfCheck();
        await vi.advanceTimersByTimeAsync(8000);
        expect((await pending)?.backend?.probe).toMatchObject({ ok: false, httpStatus: null, error: { code: 'ETIMEDOUT' } });
        expect(fetch.mock.calls[0]?.[1].signal?.aborted).toBe(true);
        expect(vi.getTimerCount()).toBe(0);
    });

    it.each(['', 'https://elsewhere.example.test', '//elsewhere.example.test', '/music/v1?probe=elsewhere'])('skips unsupported configured bases %s', async apiBase => {
        const fetch = vi.fn();
        vi.stubGlobal('fetch', fetch);
        const check = createHaloWebLoginSelfCheck('qq', apiBase, ownerKey);

        expect(check.canRunLoginSelfCheck()).toBe(false);
        expect(await check.runLoginSelfCheck()).toBeNull();
        expect(fetch).not.toHaveBeenCalled();
    });

    it('does not publish a result when the login round or owner scope changes', async () => {
        let currentScope = true;
        let resolveResponse!: (response: Response) => void;
        const response = new Promise<Response>(resolve => { resolveResponse = resolve; });
        const fetch = vi.fn().mockReturnValueOnce(response).mockResolvedValueOnce(reply('qq', false));
        vi.stubGlobal('fetch', fetch);
        const check = createHaloWebLoginSelfCheck('qq', '/music/v1', ownerKey, () => currentScope);

        const stale = check.runLoginSelfCheck();
        check.reset();
        expect((await check.runLoginSelfCheck())?.backend?.probe?.ok).toBe(true);
        resolveResponse(reply('qq', true));
        expect(await stale).toBeNull();
        expect(await check.getLoginDiagnostics()).toEqual([{ text: 'Halo binding: absent' }]);

        currentScope = false;
        expect(await check.getLoginDiagnostics()).toEqual([]);
        expect(await check.runLoginSelfCheck()).toBeNull();
        expect(fetch).toHaveBeenCalledTimes(2);
    });
});
