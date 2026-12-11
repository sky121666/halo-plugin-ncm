// @vitest-environment jsdom
// AGPL-3.0 · Renewing one expired Halo cover ticket, only where a picture is actually drawn.
import { afterEach, describe, expect, it, vi } from 'vitest';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { installHaloCoverRenewal, renewHaloCoverUrl, haloCoverRenewalKey, readableHaloCoverUrl } from '../../../src/halo/haloCoverRenewal';
import { fetchCoverBlob, loadCachedOrFetchCover } from '../../../src/services/coverCache';
import { sanitizeCoverUrlForCloud } from '../../../src/halo/haloLibrarySync';
import { isHaloTicketedCoverUrl } from '../../../src/halo/haloProviderCovers';
import { isSignedCoverUrl } from '../../../src/utils/coverUrl';
import { setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';

const COVER_REF = encodeResourceRef({ provider: 'qq', serverId: null, kind: 'COVER', itemId: 'u:fixture' });
const KEY = 'A'.repeat(43);
// Inside the server's renewal window: `exp` + 10 minutes must still be ahead of the clock.
const LIVE_EXP = Math.round(Date.now() / 1000) + 3600;

const cover = (ticket = 'fixture.one', expiresAt = LIVE_EXP) =>
    `/music/v1/media/${COVER_REF}?ticket=${ticket}#halo-cover=qq-photo&key=${KEY}&initial=300&exp=${expiresAt}`;

const jsonResponse = (body: unknown) => ({
    ok: true,
    status: 200,
    json: async () => body,
}) as unknown as Response;

const settle = async () => {
    for (let i = 0; i < 20; i += 1) await Promise.resolve();
};

afterEach(() => {
    vi.unstubAllGlobals();
    setActivePrivacyScope('guest', {});
    document.body.innerHTML = '';
});

describe('Halo cover renewal', () => {
    it('recognizes only Halo own ticketed COVER media, never an outside host with a ticket', () => {
        expect(isHaloTicketedCoverUrl(cover())).toBe(true);
        expect(isSignedCoverUrl(cover())).toBe(true);
        expect(isHaloTicketedCoverUrl('https://cdn.example/hash/example.jpg?ticket=outside.token')).toBe(false);
        expect(isSignedCoverUrl('https://cdn.example/hash/example.jpg?ticket=outside.token')).toBe(false);
        expect(haloCoverRenewalKey('https://cdn.example/hash/example.jpg?ticket=outside.token')).toBeNull();
    });

    it('asks for the same media ref with renewCover=1, without the fragment, and keeps ticket and size', async () => {
        const fetchMock = vi.fn(async () => jsonResponse({ coverUrl: cover('fixture.two') }));
        vi.stubGlobal('fetch', fetchMock);

        const next = await renewHaloCoverUrl(cover().replace('#', '&size=300#'));

        expect(next).toBe(cover('fixture.two').replace('#', '&size=300#'));
        expect(fetchMock).toHaveBeenCalledTimes(1);
        const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
        expect(url).toContain(`/music/v1/media/${COVER_REF}?ticket=fixture.one`);
        expect(url).toContain('renewCover=1');
        expect(url).toContain('size=300');
        expect(url).not.toContain('#');
        expect(init).toMatchObject({ method: 'GET', cache: 'no-store', credentials: 'same-origin' });
    });

    it('does not ask for a renewal once the ticket is past exp + the 10 minute window', async () => {
        const fetchMock = vi.fn(async () => jsonResponse({ coverUrl: cover('fixture.two') }));
        vi.stubGlobal('fetch', fetchMock);
        const stale = cover('fixture.old', Math.round(Date.now() / 1000) - 11 * 60);

        await expect(renewHaloCoverUrl(stale)).resolves.toBeNull();
        expect(fetchMock).not.toHaveBeenCalled();
    });

    it('loads bytes from the same-origin read URL at the selected display size', async () => {
        const blob = new Blob(['image'], { type: 'image/jpeg' });
        const fetchMock = vi.fn(async () => ({ ok: true, blob: async () => blob }));
        vi.stubGlobal('fetch', fetchMock);
        const proxy = cover('public.read', Math.round(Date.now() / 1000) + 600);
        const display = 'https://y.gtimg.cn/music/photo_new/T002R800x800M000album.jpg'
            + '#halo-cover-read=' + encodeURIComponent(proxy);

        expect(new URL(display).origin).toBe('https://y.gtimg.cn');
        await expect(loadCachedOrFetchCover('public-cover', display)).resolves.toBe(display);
        expect(fetchMock).not.toHaveBeenCalled();
        expect(sanitizeCoverUrlForCloud(display)).toBe(display.split('#')[0]);
        await expect(fetchCoverBlob(display)).resolves.toBe(blob);
        expect(fetchMock).toHaveBeenCalledExactlyOnceWith(
            proxy.replace('#', '&size=800#'), { mode: 'cors' },
        );
        const unsafe = display.split('#')[0] + '#halo-cover-read=' + encodeURIComponent(`https://outside.example${proxy}`);
        await expect(readableHaloCoverUrl(unsafe)).resolves.toBe(unsafe);
    });

    it('renews one address once, however many pictures ask for it at the same time', async () => {
        const fetchMock = vi.fn(async () => jsonResponse({ coverUrl: cover('fixture.four') }));
        vi.stubGlobal('fetch', fetchMock);
        const value = cover('fixture.three');

        const [a, b] = await Promise.all([renewHaloCoverUrl(value), renewHaloCoverUrl(value)]);
        const again = await renewHaloCoverUrl(value);

        expect(a).toBe(cover('fixture.four'));
        expect(b).toBe(cover('fixture.four'));
        expect(again).toBe(cover('fixture.four'));
        expect(fetchMock).toHaveBeenCalledTimes(1);
    });

    it('keeps the answered ticket only while the account that asked is still the one listening', async () => {
        setActivePrivacyScope('alice', {});
        let answer: (value: unknown) => void = () => undefined;
        vi.stubGlobal('fetch', vi.fn(() => new Promise(resolve => {
            answer = () => resolve(jsonResponse({ coverUrl: cover('fixture.two') }));
        })));

        const renewal = renewHaloCoverUrl(cover('alice.ticket'));
        setActivePrivacyScope('bob', {});
        answer(null);
        await expect(renewal).resolves.toBeNull();
    });

    it('discards a delayed cover after the same site user changes their source binding', async () => {
        setActivePrivacyScope('alice', { qq: { bindingId: 'first', authzEpoch: 1, serverId: null } });
        let answer: () => void = () => undefined;
        vi.stubGlobal('fetch', vi.fn(() => new Promise(resolve => {
            answer = () => resolve(jsonResponse({ coverUrl: cover('renewed.binding') }));
        })));

        const renewal = renewHaloCoverUrl(cover('old.binding'));
        setActivePrivacyScope('alice', { qq: { bindingId: 'second', authzEpoch: 2, serverId: null } });
        answer();

        await expect(renewal).resolves.toBeNull();
    });

    it('redraws a failed picture from the renewed address once, after an error', async () => {
        const fetchMock = vi.fn(async () => jsonResponse({ coverUrl: cover('fixture.six') }));
        vi.stubGlobal('fetch', fetchMock);
        const remove = installHaloCoverRenewal();
        try {
            const img = document.createElement('img');
            img.src = cover('fixture.five');
            document.body.append(img);

            img.dispatchEvent(new Event('error'));
            await settle();

            expect(fetchMock).toHaveBeenCalledTimes(1);
            expect(img.src).toContain('ticket=fixture.six');

            // An error on the newly signed URL also leaves this picture at its one attempt.
            img.dispatchEvent(new Event('error'));
            await settle();
            expect(fetchMock).toHaveBeenCalledTimes(1);

            img.setAttribute('src', cover('fixture.five'));
            img.dispatchEvent(new Event('error'));
            await settle();
            expect(fetchMock).toHaveBeenCalledTimes(1);
        } finally {
            remove();
        }
    });

    it('does not replace a different picture in a reused image element', async () => {
        let answer: () => void = () => undefined;
        vi.stubGlobal('fetch', vi.fn(() => new Promise(resolve => {
            answer = () => resolve(jsonResponse({ coverUrl: cover('renewed.previous') }));
        })));
        const remove = installHaloCoverRenewal();
        try {
            const img = document.createElement('img');
            img.src = cover('old.row');
            document.body.append(img);
            img.dispatchEvent(new Event('error'));
            img.src = 'https://cdn.example/new-row.jpg';
            answer();
            await settle();
            expect(img.src).toBe('https://cdn.example/new-row.jpg');
        } finally {
            remove();
        }
    });

    it('leaves an outside picture alone when it fails, ticket or not', async () => {
        const fetchMock = vi.fn(async () => jsonResponse({ coverUrl: cover('fixture.two') }));
        vi.stubGlobal('fetch', fetchMock);
        const remove = installHaloCoverRenewal();
        try {
            const img = document.createElement('img');
            img.src = 'https://cdn.example/hash/example.jpg?ticket=outside.token';
            document.body.append(img);
            img.dispatchEvent(new Event('error'));
            await settle();
            expect(fetchMock).not.toHaveBeenCalled();
        } finally {
            remove();
        }
    });
});
