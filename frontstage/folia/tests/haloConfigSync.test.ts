import { afterEach, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({
    haloFetchJson: vi.fn().mockResolvedValue({ cleared: true }),
    getHaloRuntimeConfig: vi.fn(() => ({ publicApiBase: 'https://halo.example/api' })),
    HaloApiError: class HaloApiError extends Error { status = 0; },
}));
vi.mock('../../../src/halo/haloApi', () => api);
vi.mock('../../../src/halo/haloPrivacyScope', () => ({
    getActivePrivacyScope: () => ({ ownerKey: 'owner-a' }),
    getScopedLocalStorageKey: (key: string) => key,
    normalizeOwnerKey: (owner?: string) => owner || 'guest',
}));

import { clearMyFoliaConfig } from '../../../src/halo/haloConfigSync';

// A stale DELETE must carry the exact revision the user reviewed, never an implicit latest revision.
it('sends the reviewed personal revision with a config-delete request', async () => {
    await clearMyFoliaConfig(12, 'owner-a');
    expect(api.haloFetchJson).toHaveBeenCalledWith('https://halo.example/api/my-configs/folia', {
        method: 'DELETE',
        headers: {
            'X-Music-Expected-Owner': 'owner-a',
            'X-Music-Expected-Revision': '12',
        },
    });
});

import {
    getHaloConfigSyncSnapshot, initHaloConfigSyncDriver, pullMyCloudConfig, pushMyCloudConfigOverwrite,
    resetMyCloudConfig, rollbackPreviousSiteDefaults, setHaloConfigSyncEnabled,
} from '../../../src/halo/haloConfigSync';

afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
});

// The sync module attaches its online handler once per document, including across driver restarts.
const connection = new EventTarget();
const listen = connection.addEventListener.bind(connection);

async function volumeDriver(firstResult: 'saved' | 'failed' | 'lost' = 'saved') {
    vi.useFakeTimers();
    const data = new Map<string, string>();
    vi.stubGlobal('window', {
        localStorage: { getItem: (k: string) => data.get(k) ?? null,
            setItem: (k: string, v: string) => data.set(k, v), removeItem: (k: string) => data.delete(k) },
        addEventListener: listen, clearTimeout, setTimeout,
    });
    api.getHaloRuntimeConfig.mockReturnValue({ publicApiBase: '/api', authenticated: true } as ReturnType<typeof api.getHaloRuntimeConfig>);
    let volume = 0.5;
    let cloud = volume;
    let revision = 7;
    const network = { onLine: true };
    vi.stubGlobal('navigator', network);
    let notify = () => {};
    const hooks = {
        readCurrent: () => ({ volume }),
        apply: (cfg: Record<string, unknown>) => { volume = Number(cfg.volume); },
        subscribe: (fn: () => void) => { notify = fn; return () => {}; },
    };
    const writes: [number, number][] = [];
    let release!: () => void;
    const first = new Promise<void>(resolve => { release = resolve; });
    api.haloFetchJson.mockImplementation(async (url: string, options: RequestInit) => {
        if (url.includes('config-defaults')) return { revision: 0, config: {} };
        if (!network.onLine) throw new Error('offline');
        if (options.method === 'PUT') {
            const body = JSON.parse(String(options.body));
            writes.push([body.expectedRevision, body.config.volume]);
            if (writes.length === 1) {
                await first;
                if (firstResult === 'failed') throw new Error('offline');
            }
            if (body.expectedRevision !== revision) throw Object.assign(new api.HaloApiError(), { status: 409 });
            revision++;
            cloud = body.config.volume;
            if (firstResult === 'lost' && writes.length === 1) throw new Error('lost response');
        }
        return { revision, config: { volume: cloud } };
    });
    const reload = () => initHaloConfigSyncDriver(hooks);
    await reload();
    return {
        writes, release, reload, network,
        remoteRevision: (value: number) => { revision = value; },
        reconnect: () => {
            network.onLine = true;
            connection.dispatchEvent(new Event('online'));
            return vi.advanceTimersByTimeAsync(1);
        },
        change: (value: number) => { volume = value; notify(); },
        draft: () => JSON.parse([...data.values()][0] ?? 'null'),
        volume: () => volume,
    };
}

it('discards a reverted draft before debounce, including across a reload', async () => {
    const driver = await volumeDriver();
    driver.change(0.9);
    await vi.advanceTimersByTimeAsync(799);
    driver.change(0.5);
    expect(driver.draft()).toBeNull();
    expect(getHaloConfigSyncSnapshot().status).toBe('saved');
    await driver.reload();
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.volume()).toBe(0.5);
    expect(driver.writes).toEqual([]);
});

it('clears a reverted offline change before reconnecting', async () => {
    const driver = await volumeDriver();
    driver.network.onLine = false;
    driver.change(0.9);
    await vi.advanceTimersByTimeAsync(800);
    expect(getHaloConfigSyncSnapshot().status).toBe('offline');
    driver.change(0.5);
    expect(driver.draft()).toBeNull();
    driver.network.onLine = true;
    await driver.reload();
    expect(driver.writes).toEqual([]);
    expect(driver.volume()).toBe(0.5);
});

it.each([0, 8])('checks a draft after offline restart before writing over cloud revision %s', async revision => {
    const driver = await volumeDriver();
    driver.network.onLine = false;
    driver.change(0.9);
    driver.remoteRevision(revision);
    await driver.reload();
    driver.release();
    await driver.reconnect();
    expect(driver.writes).toEqual([]);
    expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'conflict', personalRevision: revision });
    expect(driver.draft()).toMatchObject({ volume: 0.9, baseRevision: 7 });
    await driver.reconnect();
    expect(driver.writes).toEqual([]);
    await pushMyCloudConfigOverwrite();
    expect(driver.writes).toEqual([[revision, 0.9]]);
});

it('retains the base through offline edits and retries once when the same version is confirmed', async () => {
    const driver = await volumeDriver();
    driver.network.onLine = false;
    driver.change(0.9);
    await driver.reload();
    driver.change(0.8);
    await vi.advanceTimersByTimeAsync(801);
    expect(driver.draft()).toMatchObject({ volume: 0.8, baseRevision: 7 });
    driver.release();
    await Promise.all([driver.reconnect(), driver.reconnect()]);
    expect(driver.writes).toEqual([[7, 0.8]]);
    expect(driver.draft()).toBeNull();
    expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'saved', personalRevision: 8 });
});

it('never treats a second failed read as confirmation of a cleared cloud', async () => {
    const driver = await volumeDriver();
    driver.network.onLine = false;
    driver.change(0.9);
    await driver.reload();
    api.haloFetchJson.mockRejectedValueOnce(new Error('network not ready'));
    await driver.reconnect();
    expect(driver.writes).toEqual([]);
    expect(driver.draft()).toMatchObject({ baseRevision: 7 });
    driver.remoteRevision(0);
    await driver.reconnect();
    expect(driver.writes).toEqual([]);
    expect(getHaloConfigSyncSnapshot().status).toBe('conflict');
});

it('does not treat a malformed cloud response as an empty account', async () => {
    const driver = await volumeDriver();
    driver.network.onLine = false;
    driver.change(0.9);
    await driver.reload();
    api.haloFetchJson.mockResolvedValueOnce({ config: {} });
    await driver.reconnect();
    expect(getHaloConfigSyncSnapshot().status).toBe('error');
    expect(driver.draft()).toMatchObject({ volume: 0.9, baseRevision: 7 });
    expect(driver.writes).toEqual([]);
});

it.each(['edit', 'disable'])('protects a local %s during the reconnect check', async action => {
    const driver = await volumeDriver();
    driver.network.onLine = false;
    driver.change(0.9);
    await driver.reload();
    let finish!: () => void;
    api.haloFetchJson.mockReturnValueOnce(new Promise(resolve => {
        finish = () => resolve({ revision: 7, config: { volume: 0.5 } });
    }));
    await driver.reconnect();
    expect(getHaloConfigSyncSnapshot().status).toBe('loading');
    if (action === 'disable') setHaloConfigSyncEnabled(false);
    driver.change(0.7);
    finish();
    await vi.advanceTimersByTimeAsync(900);
    expect(driver.writes).toEqual([]);
    expect(driver.draft()).toMatchObject({ volume: 0.7, baseRevision: null });
    expect(getHaloConfigSyncSnapshot().status).toBe(action === 'disable' ? 'local' : 'conflict');
});

it.each(['before', 'after'])('keeps the final volume when reverting %s a failed PUT settles', async timing => {
    const driver = await volumeDriver('failed');
    driver.change(0.9);
    await vi.advanceTimersByTimeAsync(800);
    if (timing === 'before') driver.change(0.5);
    driver.release();
    await vi.advanceTimersByTimeAsync(1);
    if (timing === 'after') driver.change(0.5);
    expect(driver.draft()).toMatchObject({ volume: 0.5, baseRevision: 7 });
    await driver.reload();
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.volume()).toBe(0.5);
    expect(driver.writes).toEqual([[7, 0.9], [7, 0.5]]);
});

it('retains the final intent for review if a PUT committed but its reply was lost', async () => {
    const driver = await volumeDriver('lost');
    driver.change(0.9);
    await vi.advanceTimersByTimeAsync(800);
    driver.change(0.5);
    driver.release();
    await vi.advanceTimersByTimeAsync(1);
    await driver.reload();
    await vi.advanceTimersByTimeAsync(1000);
    expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'conflict', personalRevision: 8 });
    expect(driver.draft()).toMatchObject({ volume: 0.5, baseRevision: 7 });
    expect(driver.volume()).toBe(0.5);
    expect(driver.writes).toEqual([[7, 0.9]]);
});

it.each([0.5, 0.7])('keeps a newer volume %s through a slow PUT and uses its acknowledged revision', async value => {
    const driver = await volumeDriver();
    driver.change(0.9);
    await vi.advanceTimersByTimeAsync(800);
    driver.change(value);
    expect(driver.draft()).toMatchObject({ volume: value, baseRevision: 7 });
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.writes).toEqual([[7, 0.9]]);
    driver.release();
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.writes).toEqual([[7, 0.9], [8, value]]);
    expect(driver.draft()).toBeNull();
    expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'saved', personalRevision: 9 });
});

it('persists the new intent against the acknowledged base before a reload', async () => {
    const driver = await volumeDriver();
    driver.change(0.9);
    await vi.advanceTimersByTimeAsync(800);
    driver.change(0.5);
    driver.release();
    await vi.advanceTimersByTimeAsync(1);
    expect(driver.draft()).toMatchObject({ volume: 0.5, baseRevision: 8 });
    await driver.reload();
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.volume()).toBe(0.5);
    expect(driver.writes).toEqual([[7, 0.9], [8, 0.5]]);
});

it('ignores a previous driver’s late response after reloading during a PUT', async () => {
    const driver = await volumeDriver();
    driver.change(0.9);
    await vi.advanceTimersByTimeAsync(800);
    driver.change(0.5);
    await driver.reload();
    await vi.advanceTimersByTimeAsync(1);
    driver.release();
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.writes).toEqual([[7, 0.9], [7, 0.5]]);
    expect(driver.volume()).toBe(0.5);
    expect(driver.draft()).toBeNull();
    expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'saved', personalRevision: 8 });
});

it('keeps drafts across conflicts and reloads and never upgrades an overwrite or rollback silently', async () => {
    const data = new Map<string, string>();
    vi.stubGlobal('window', {
        localStorage: { getItem: (key: string) => data.get(key) ?? null,
            setItem: (k: string, v: string) => data.set(k, v), removeItem: (key: string) => data.delete(key) },
        addEventListener: listen, clearTimeout, setTimeout,
    });
    api.getHaloRuntimeConfig.mockReturnValue({ publicApiBase: '/api', authenticated: true, isAdmin: true } as ReturnType<typeof api.getHaloRuntimeConfig>);
    let revision = 7;
    let language = 'en';
    const writes: number[] = [];
    const hooks = {
        readCurrent: () => ({ language }),
        apply: (cfg: Record<string, unknown>) => { language = String(cfg.language); },
        subscribe: () => () => {},
    };
    api.haloFetchJson.mockImplementation(async (url: string, options: RequestInit) => {
        if (url.endsWith('/rollback')) {
            expect(new Headers(options.headers).get('X-Music-Expected-Revision')).toBe('5');
            return { revision: 6, config: {} };
        }
        if (url.includes('config-defaults')) return { revision: 5, hasPrevious: true, config: {} };
        if (options.method === 'DELETE' || options.method === 'PUT') {
            const expected = options.method === 'PUT' ? JSON.parse(String(options.body)).expectedRevision
                : Number(new Headers(options.headers).get('X-Music-Expected-Revision'));
            writes.push(expected);
            if (expected !== revision) throw Object.assign(new api.HaloApiError(), { status: 409 });
            return { revision: ++revision, config: { language } };
        }
        return { revision, config: { language: 'en' } };
    });
    try {
        await initHaloConfigSyncDriver(hooks);
        language = 'zh-CN';
        revision++;
        await resetMyCloudConfig(7);
        expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'conflict', personalRevision: 8 });
        await initHaloConfigSyncDriver(hooks);
        expect(language).toBe('zh-CN');
        expect(getHaloConfigSyncSnapshot().status).toBe('conflict');
        revision++;
        await pushMyCloudConfigOverwrite();
        expect(writes).toEqual([7, 8]);
        expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'conflict', personalRevision: 9 });
        revision++;
        await pullMyCloudConfig(9);
        expect(language).toBe('zh-CN');
        expect(getHaloConfigSyncSnapshot().status).toBe('conflict');
        await pullMyCloudConfig(10);
        expect(language).toBe('en');
        expect(data.size).toBe(0);
        await rollbackPreviousSiteDefaults();
        expect(getHaloConfigSyncSnapshot().siteRevision).toBe(6);
    } finally { vi.unstubAllGlobals(); }
});

it.each(['off', 'pending', 'reloaded'])('requires a choice before replacing a local edit (%s)', async when => {
    const driver = await volumeDriver();
    if (when === 'pending') driver.change(0.9);
    setHaloConfigSyncEnabled(false);
    if (when !== 'pending') driver.change(0.9);
    await vi.advanceTimersByTimeAsync(1000);
    if (when === 'reloaded') {
        await driver.reload();
        expect(driver.volume()).toBe(0.9);
    }
    setHaloConfigSyncEnabled(true);
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.volume()).toBe(0.9);
    expect(getHaloConfigSyncSnapshot()).toMatchObject({ status: 'conflict', personalRevision: 7 });
    await driver.reload();
    expect(driver.volume()).toBe(0.9);
    expect(getHaloConfigSyncSnapshot().status).toBe('conflict');
    expect(driver.writes).toEqual([]);
    await pullMyCloudConfig(7);
    expect(driver.volume()).toBe(0.5);
    expect(getHaloConfigSyncSnapshot().status).toBe('saved');
});

it('only pushes a paused edit after the owner chooses to keep it', async () => {
    const driver = await volumeDriver();
    setHaloConfigSyncEnabled(false);
    driver.change(0.8);
    setHaloConfigSyncEnabled(true);
    await vi.advanceTimersByTimeAsync(1);
    driver.release();
    await pushMyCloudConfigOverwrite();
    expect(driver.writes).toEqual([[7, 0.8]]);
    expect(getHaloConfigSyncSnapshot().status).toBe('saved');
});

it('keeps a clean sync toggle silent and skips a reverted change', async () => {
    const driver = await volumeDriver();
    setHaloConfigSyncEnabled(false);
    driver.change(0.9);
    driver.change(0.5);
    setHaloConfigSyncEnabled(true);
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.volume()).toBe(0.5);
    expect(getHaloConfigSyncSnapshot().status).toBe('saved');
    expect(driver.writes).toEqual([]);
});

it('protects edits made during a pull and ignores a pull after sync is disabled again', async () => {
    const driver = await volumeDriver();
    setHaloConfigSyncEnabled(false);
    setHaloConfigSyncEnabled(true);
    driver.change(0.7);
    await vi.advanceTimersByTimeAsync(900);
    expect(driver.volume()).toBe(0.7);
    expect(getHaloConfigSyncSnapshot().status).toBe('conflict');
    setHaloConfigSyncEnabled(false);
    setHaloConfigSyncEnabled(true);
    setHaloConfigSyncEnabled(false);
    driver.change(0.85);
    await vi.advanceTimersByTimeAsync(900);
    expect(driver.volume()).toBe(0.85);
    expect(getHaloConfigSyncSnapshot().status).toBe('local');
    expect(driver.writes).toEqual([]);
});

it('does not lose a local-only draft on an offline restart or upload it on reconnect', async () => {
    const driver = await volumeDriver();
    setHaloConfigSyncEnabled(false);
    driver.change(0.85);
    driver.network.onLine = false;
    setHaloConfigSyncEnabled(true);
    await vi.advanceTimersByTimeAsync(1);
    await driver.reload();
    expect(getHaloConfigSyncSnapshot().status).toBe('conflict');
    driver.change(0.65);
    driver.network.onLine = true;
    await driver.reload();
    await vi.advanceTimersByTimeAsync(1000);
    expect(driver.volume()).toBe(0.65);
    expect(driver.writes).toEqual([]);
    expect(getHaloConfigSyncSnapshot().status).toBe('conflict');
});
