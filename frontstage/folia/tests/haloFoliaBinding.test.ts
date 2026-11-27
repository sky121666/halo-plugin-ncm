import { beforeEach, describe, expect, it, vi } from 'vitest';

const account = { bound: true, userId: 42, boundAt: '2026-01-01T00:00:00Z' };

beforeEach(() => { vi.resetModules(); });

describe('Folia 取址与账号状态', () => {
    it('首次读到已有绑定时保留当前 Halo 会话发出的取址请求', async () => {
        const { foliaSessionSignal, requireFoliaBinding, setFoliaBinding } =
            await import('../../../src/halo/haloFoliaBinding');
        const inFlight = foliaSessionSignal();

        expect(() => requireFoliaBinding()).toThrow();
        expect(setFoliaBinding(account)).toBe(true);
        expect(inFlight.aborted).toBe(false);
        expect(requireFoliaBinding(account.userId)).toBe(inFlight);
    });

    it('已知游客登录、重新绑定和退出时中止旧身份请求', async () => {
        const { foliaSessionSignal, requireFoliaBinding, setFoliaBinding } =
            await import('../../../src/halo/haloFoliaBinding');
        setFoliaBinding();
        const guest = foliaSessionSignal();
        setFoliaBinding(account);
        expect(guest.aborted).toBe(true);

        const previous = requireFoliaBinding(account.userId);
        expect(setFoliaBinding(account)).toBe(false);
        expect(previous.aborted).toBe(false);
        setFoliaBinding({ ...account, userId: 43 });
        expect(previous.aborted).toBe(true);

        const rebound = requireFoliaBinding(43);
        setFoliaBinding();
        expect(rebound.aborted).toBe(true);
        expect(() => requireFoliaBinding()).toThrow();
    });

    it('换绑和解绑只通知一次，监听者立即使用新的凭据', async () => {
        const { foliaSessionSignal, foliaUser, haloSessionChanges, setFoliaBinding } =
            await import('../../../src/halo/haloFoliaBinding');
        setFoliaBinding(account);
        const observed = vi.fn(() => ({ id: foliaUser()?.id, signal: foliaSessionSignal() }));
        haloSessionChanges.addEventListener('identitychange', observed);
        const before = foliaSessionSignal();
        const rebound = { ...account, boundAt: '2026-01-02T00:00:00Z' };
        setFoliaBinding(rebound);
        setFoliaBinding(rebound);
        setFoliaBinding();
        expect(before.aborted).toBe(true);
        expect(observed.mock.results.map(result => result.value.id)).toEqual(['42', undefined]);
        expect(observed.mock.results[0].value.signal.aborted).toBe(true);
        expect(observed.mock.results[1].value.signal).toBe(foliaSessionSignal());
        expect(foliaSessionSignal().aborted).toBe(false);
    });
});
