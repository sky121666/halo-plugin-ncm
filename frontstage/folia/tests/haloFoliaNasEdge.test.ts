// @vitest-environment jsdom
// AGPL-3.0 · QA 1.0.5-dev.2 — NAS list edge cases: empty / last pages,
// error retry and stale responses after the binding changes.
import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { setHaloProviderDescriptors } from '../../../src/halo/haloAuthFlows';
import { createHaloNasBrowser } from '../../../src/halo/haloNasLibrary';
import { setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';

const operations = ['BOUND_SERVER_PROFILE', 'BOUND_ALBUMS', 'BOUND_ARTISTS', 'BOUND_RANDOM_TRACKS'];
const serverId = 'nas-a';
const bindingId = 'binding-a';

function descriptor(): HaloProviderDescriptorDto {
    return {
        id: 'subsonic', displayName: 'NAS', badge: { glyph: 'S', color: '#2563eb' },
        order: 20, enabled: true, playbackSurface: 'audio', accessModel: 'ACCOUNT_ONLY_WITH_SHOWCASE',
        serverModel: 'ADMIN_MANAGED_SERVER', capabilities: ['CATALOG'], operations,
        authFlows: [], lyricFormats: ['lrc'], supportsGuestPreflight: false,
        effective: {
            bound: true, bindingId, serverId, ownerKey: 'owner-a',
            canPublicRead: true, canBind: true, canReadLibrary: true, canWrite: false,
        },
    };
}

function bind() {
    setHaloProviderDescriptors([descriptor()]);
    setActivePrivacyScope('owner-a', { subsonic: { serverId, bindingId, authzEpoch: 0 } });
}

const ref = (kind: 'ALBUM' | 'ARTIST' | 'TRACK', itemId: string) => ({ provider: 'subsonic', serverId, kind, itemId });
const urlOf = (input: RequestInfo | URL) => new URL(String(input), 'https://halo.example.test');

beforeEach(() => {
    const config = document.createElement('script');
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ authenticated: true, ownerKey: 'owner-a' });
    document.body.append(config);
});

afterEach(() => {
    setActivePrivacyScope('guest', {});
    setHaloProviderDescriptors([]);
    document.body.replaceChildren();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
});

describe('NAS list empty / last pages', () => {
    it.each(['albums', 'artists'] as const)('%s terminates on an empty last page', async view => {
        bind();
        const kind = view === 'albums' ? 'ALBUM' : 'ARTIST';
        vi.stubGlobal('fetch', vi.fn(async () => Response.json({
            items: [], total: 2, hasMore: false, nextOffset: 2,
        })));
        const browser = createHaloNasBrowser()!;
        const signal = new AbortController().signal;
        const page = view === 'albums'
            ? await browser.albums(2, 50, signal)
            : await browser.artists(2, 50, signal);
        expect(page).toMatchObject({ items: [], total: 2, hasMore: false, nextOffset: 2 });
    });

    it('infers hasMore from total when the backend omits it, and stops at the end', async () => {
        bind();
        const fetcher = vi.fn(async (input: RequestInfo | URL) => {
            const offset = Number(urlOf(input).searchParams.get('offset'));
            if (offset === 0) return Response.json({
                items: [{ ref: ref('ALBUM', 'album-1'), title: 'Album 1' }], total: 2,
            });
            return Response.json({ items: [], total: 2, nextOffset: offset });
        });
        vi.stubGlobal('fetch', fetcher);
        const browser = createHaloNasBrowser()!;
        const signal = new AbortController().signal;
        const first = await browser.albums(0, 50, signal);
        expect(first).toMatchObject({ hasMore: true, nextOffset: 1 });
        const last = await browser.albums(2, 50, signal);
        expect(last).toMatchObject({ hasMore: false, nextOffset: 2 });
    });

    it('random tracks with an empty payload produce an empty list', async () => {
        bind();
        vi.stubGlobal('fetch', vi.fn(async () => Response.json({ items: [] })));
        const browser = createHaloNasBrowser()!;
        await expect(browser.random(50, new AbortController().signal)).resolves.toEqual([]);
    });
});

describe('NAS error retry and stale responses', () => {
    it('retries a failed album read without a poisoned cache', async () => {
        bind();
        const fetcher = vi.fn()
            .mockRejectedValueOnce(new Error('upstream 503'))
            .mockResolvedValueOnce(Response.json({ items: [{ ref: ref('ALBUM', 'ok'), title: 'OK' }], total: 1, hasMore: false, nextOffset: 1 }));
        vi.stubGlobal('fetch', fetcher);
        const browser = createHaloNasBrowser()!;
        const signal = new AbortController().signal;
        await expect(browser.albums(0, 50, signal)).rejects.toMatchObject({ code: 'network' });
        await expect(browser.albums(0, 50, signal)).resolves.toMatchObject({ items: [{ name: 'OK' }] });
        expect(fetcher).toHaveBeenCalledTimes(2);
    });

    it('drops a response that arrives after the binding changed', async () => {
        bind();
        let resolveFetch!: (response: Response) => void;
        vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(done => { resolveFetch = done; })));
        const browser = createHaloNasBrowser()!;
        const signal = new AbortController().signal;
        const pending = browser.albums(0, 50, signal);
        await vi.waitFor(() => expect(resolveFetch).toBeTypeOf('function'));
        setActivePrivacyScope('owner-a', { subsonic: { serverId: 'nas-b', bindingId: 'binding-b', authzEpoch: 1 } });
        resolveFetch(Response.json({ items: [{ ref: ref('ALBUM', 'stale'), title: 'Stale' }], total: 1 }));
        await expect(pending).rejects.toMatchObject({ name: 'AbortError' });
        expect(browser.isCurrent()).toBe(false);
    });
});
