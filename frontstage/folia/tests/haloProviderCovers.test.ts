import 'fake-indexeddb/auto';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { fetchCoverBlob, getCachedCoverUrl, loadCachedOrFetchCover } from '../../../src/services/coverCache';
import { removeFromCache, saveToCache } from '../../../src/services/db';
import { describeCoverUrl, getCoverIdentity, getOriginalCoverUrl, getSizedCoverUrl } from '../../../src/utils/coverUrl';

const registered: Array<() => void> = [];

function register(id: string) {
    const descriptor: HaloProviderDescriptorDto = {
        id,
        enabled: true,
        displayName: id,
        badge: { glyph: id[0], color: '#16A34A' },
        order: 10,
        playbackSurface: 'audio',
        accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
        serverModel: 'FIXED_UPSTREAM',
        capabilities: [],
        authFlows: [],
        lyricFormats: [],
        supportsGuestPreflight: false,
        effective: { bound: false, canBind: false, canWrite: false, canPublicRead: true },
    };
    const dispose = registerHaloOnlineProvider(descriptor);
    registered.push(dispose);
    return dispose;
}

function cover(provider: string, family: string, initial: number, ticket = 'fixture.one', key = 'A'.repeat(43)) {
    const ref = encodeResourceRef({ provider, serverId: null, kind: 'COVER', itemId: 'opaque:fixture' });
    return '/music/v1/media/' + ref + '?ticket=' + ticket + '#halo-cover=' + family + '&key=' + key + '&initial=' + initial;
}

afterEach(() => {
    registered.splice(0).reverse().forEach(dispose => dispose());
    vi.unstubAllGlobals();
});

describe('Halo covers@1', () => {
    it('keeps sizing and same-image identity when the ticket URL carries the expiry hint', () => {
        register('qq');
        const first = cover('qq', 'qq-photo', 300) + '&exp=1700000600';
        const renewed = cover('qq', 'qq-photo', 300, 'fixture.two') + '&exp=1700001200';
        expect(getSizedCoverUrl(first, 1200)).toContain('size=1200');
        expect(getCoverIdentity(first)).toBe(getCoverIdentity(renewed));
    });

    it('sends the QQ photo bucket and original to the ticketed media route', async () => {
        register('qq');
        const base = cover('qq', 'qq-photo', 500) + '&exp=' + (Math.floor(Date.now() / 1000) + 600);
        const small = getSizedCoverUrl(base, 256);
        const large = getSizedCoverUrl(base, 1024);
        const original = getOriginalCoverUrl(small);
        expect(describeCoverUrl(base)).toEqual({ provider: 'qq', requestedSize: 500 });
        expect(describeCoverUrl(small)?.requestedSize).toBe(300);
        expect(describeCoverUrl(large)?.requestedSize).toBe(1200);
        expect(describeCoverUrl(original)?.requestedSize).toBeNull();
        expect(getCoverIdentity(small)).toBe(getCoverIdentity(original));

        const fetcher = vi.fn(async (_input: RequestInfo | URL) => new Response(new Blob(['image fixture'])));
        vi.stubGlobal('fetch', fetcher);
        for (const variant of [small, large, original]) await fetchCoverBlob(variant);
        const requests = fetcher.mock.calls.map(args => String(args[0]).split('#')[0]);
        const path = base.split('#')[0];
        expect(requests).toEqual([path + '&size=300', path + '&size=1200', path + '&size=original']);
    });

    it('uses the playlist limit and leaves the original selection on the offered variant', () => {
        register('qq');
        const base = cover('qq', 'qq-playlist', 300);
        const small = getSizedCoverUrl(base, 128);
        const large = getSizedCoverUrl(base, 1024);
        expect(describeCoverUrl(small)?.requestedSize).toBe(150);
        expect(describeCoverUrl(large)?.requestedSize).toBe(600);
        expect(getOriginalCoverUrl(large)).toBe(large);
    });

    it('keeps the fixed KuGou absence of an original for both direct and ticketed covers', () => {
        register('kugou');
        const direct = 'https://c1.kgimg.com/stdmusic/480/20251010/sample.jpg';
        const largeDirect = 'https://c1.kgimg.com/stdmusic/1024/20251010/sample.jpg';
        expect(getSizedCoverUrl(direct, 1024)).toBe(largeDirect);
        expect(getOriginalCoverUrl(largeDirect)).toBe(largeDirect);
        const base = cover('kugou', 'kugou', 480);
        const small = getSizedCoverUrl(base, 256);
        const large = getSizedCoverUrl(base, 2000);
        expect(describeCoverUrl(small)).toEqual({ provider: 'kugou', requestedSize: 256 });
        expect(describeCoverUrl(large)?.requestedSize).toBe(1200);
        expect(getOriginalCoverUrl(large)).toBe(large);
    });

    it('keeps NetEase public CDN semantics and sizes and restores private covers on Halo', () => {
        register('netease');
        const direct = 'https://p1.music.126.net/hash/example.jpg?param=300y300';
        expect(getSizedCoverUrl(direct, 512)).toBe('https://p1.music.126.net/hash/example.jpg?param=512y512');
        expect(getCoverIdentity(direct)).toBe(getCoverIdentity(direct.replace('p1.', 'p2.')));
        expect(getOriginalCoverUrl(direct)).toBe('https://p1.music.126.net/hash/example.jpg');
        const small = getSizedCoverUrl(cover('netease', 'netease', 300), 256);
        const large = getSizedCoverUrl(small, 1024);
        expect(describeCoverUrl(small)).toEqual({ provider: 'netease', requestedSize: 256 });
        expect(large).toContain('&size=1024#');
        expect(getOriginalCoverUrl(large)).toContain('&size=original#');
    });

    it('keeps identity through a ticket renewal and changes it when the binding changes', () => {
        const removeA = register('qq');
        const a = cover('qq', 'qq-photo', 500);
        const renewal = cover('qq', 'qq-photo', 500, 'fixture.two');
        const bindingB = cover('qq', 'qq-photo', 500, 'fixture.three', 'B'.repeat(43));
        expect(getCoverIdentity(getSizedCoverUrl(a, 256))).toBe(getCoverIdentity(renewal));
        expect(getCoverIdentity(renewal)).not.toBe(getCoverIdentity(bindingB));
        const removeB = register('qq');
        removeA();
        expect(getSizedCoverUrl(bindingB, 256)).toContain('&size=300#');
        removeB();
        expect(getSizedCoverUrl(bindingB, 256)).toBe(bindingB);
    });

    it('keeps the ticketed URL when a local cache already holds a cover', async () => {
        const key = 'cover_local_ticket_fixture';
        const ticketed = cover('qq', 'qq-photo', 500);
        const fetcher = vi.fn();
        vi.stubGlobal('fetch', fetcher);
        await saveToCache(key, new Blob(['past cover bytes'], { type: 'image/png' }));
        try {
            const cached = await getCachedCoverUrl(key);
            expect(cached).toMatch(/^blob:/);
            if (cached) URL.revokeObjectURL(cached);
            expect(await loadCachedOrFetchCover(key, ticketed)).toBe(ticketed);
            expect(fetcher).not.toHaveBeenCalled();
        } finally {
            await removeFromCache(key);
        }
    });

    it('leaves other origins, media kinds, and unsupported cover families untouched', () => {
        register('qq');
        const base = cover('qq', 'qq-photo', 500);
        const audio = encodeResourceRef({ provider: 'qq', serverId: null, kind: 'MEDIA', itemId: 'cloud:track' });
        const wrongRef = base.replace(/\/media\/[^?]+/, '/media/' + audio);
        const wrongFamily = base.replace('qq-photo', 'kugou');
        const offOrigin = 'https://unrelated.example' + base;
        const fixed = cover('qq', 'fixed', 500);
        for (const url of [wrongRef, wrongFamily, offOrigin, fixed]) {
            expect(getSizedCoverUrl(url, 256)).toBe(url);
            expect(getOriginalCoverUrl(url)).toBe(url);
        }
    });
});
