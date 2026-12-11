// @vitest-environment jsdom

import 'fake-indexeddb/auto';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { setHaloProviderDescriptors } from '../../../src/halo/haloAuthFlows';
import { handleHaloDirectRoute, type HaloRuntimeBridgeOptions } from '../../../src/halo/haloDirectAndSession';
import { setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import { encodeResourceRef, type HaloResourceRef } from '../../../src/halo/resourceRef';
import { getOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';

let unregister: (() => void) | undefined;
let config: HTMLScriptElement | undefined;

afterEach(() => {
    unregister?.();
    unregister = undefined;
    config?.remove();
    config = undefined;
    setHaloProviderDescriptors([]);
    setActivePrivacyScope('guest', {});
    vi.unstubAllGlobals();
});

function register(ref: HaloResourceRef, bindingId: string | null, serverId = bindingId ? ref.serverId : null) {
    const ownerKey = bindingId ? 'fixture-owner' : 'guest';
    const desc: HaloProviderDescriptorDto = {
        id: ref.provider, displayName: ref.provider, badge: { glyph: 'M', color: '#2563EB' }, order: 10,
        enabled: true, playbackSurface: 'audio', serverModel: ref.serverId ? 'ADMIN_MANAGED_SERVER' : 'FIXED_UPSTREAM',
        accessModel: ref.provider === 'fnmusic' ? 'ACCOUNT_ONLY'
            : ref.provider === 'subsonic' ? 'ACCOUNT_ONLY_WITH_SHOWCASE' : 'PUBLIC_GUEST_AND_ACCOUNT',
        capabilities: ['CATALOG', 'PLAYBACK'], operations: ['TRACK_DETAIL', 'PLAYBACK', 'CLOUD_TRACK_DETAIL'],
        authFlows: [], lyricFormats: [], supportsGuestPreflight: false,
        effective: {
            ownerKey, serverId, bindingId, bound: Boolean(bindingId), canBind: Boolean(bindingId),
            canReadLibrary: Boolean(bindingId), canPublicRead: ref.provider !== 'fnmusic', canWrite: false,
        },
    };
    config = document.createElement('script');
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ authenticated: Boolean(bindingId), ownerKey });
    document.head.append(config);
    setHaloProviderDescriptors([desc]);
    setActivePrivacyScope(ownerKey, { [ref.provider]: { bindingId, serverId, authzEpoch: 0 } });
    unregister = registerHaloOnlineProvider(desc);
}

function track(provider: string, serverId: string | null): HaloResourceRef {
    return { provider, serverId, kind: 'TRACK', itemId: 'album/曲+1%:01' };
}

function playback() {
    return {
        navigateToCollection: vi.fn(),
        navigateToSearch: vi.fn(),
        playSong: vi.fn<HaloRuntimeBridgeOptions['playSong']>(),
    };
}

describe('Halo track direct routes', () => {
    it.each(['fnmusic', 'subsonic'])('hands a bound %s ref from the catalog to the player', async provider => {
        const ref = track(provider, 'nas-a');
        const encoded = encodeResourceRef(ref);
        const catalogPath = `/music/v1/catalog/${encoded}`;
        const playPath = `/music/v1/play/${encoded}`;
        const mediaUrl = '/music/v1/media/fixture';
        register(ref, 'bind-a');
        const fetch = vi.fn(async (input: string, init: RequestInit) => {
            const url = new URL(input, 'https://halo.example.test');
            if (url.searchParams.get('expectedBindingId') !== 'bind-a'
                || new Headers(init.headers).get('X-Music-Expected-Owner') !== 'fixture-owner') {
                return Response.json({ error: 'forbidden' }, { status: 403 });
            }
            if (url.pathname === catalogPath) return Response.json({ ref, title: 'NAS track', durationMs: 125000 });
            if (url.pathname === playPath) return Response.json({ status: 'FULL', url: mediaUrl });
            return Response.json({ error: 'forbidden' }, { status: 403 });
        });
        vi.stubGlobal('fetch', fetch);
        const opts = playback();

        await expect(handleHaloDirectRoute(`/music/r/${encoded}`, opts)).resolves.toBe(true);
        expect(fetch.mock.calls.map(([url]) => url)).toEqual([`${catalogPath}?expectedBindingId=bind-a`]);
        expect(fetch.mock.calls[0]?.[1]).toMatchObject({ cache: 'no-store', credentials: 'same-origin', redirect: 'manual' });
        expect(opts.playSong).toHaveBeenCalledTimes(1);
        const [song, queue, isFm, options] = opts.playSong.mock.calls[0]!;
        expect(song).toMatchObject({
            id: ref.itemId, name: 'NAS track', durationMs: 125000,
            sourceRef: {
                kind: 'online', providerId: provider, mediaId: ref.itemId,
                providerData: { encodedRef: encoded, serverId: 'nas-a', haloBindingId: 'bind-a' },
            },
        });
        expect([queue, isFm, options]).toEqual([[song], false, { shouldNavigateToPlayer: true }]);
        await expect(getOnlineMusicProvider(provider)!.playback!.getAudioSource(song, 'standard'))
            .resolves.toMatchObject({ url: mediaUrl, preview: false });
        expect(fetch.mock.calls.map(([url]) => url)).toEqual([
            `${catalogPath}?expectedBindingId=bind-a`, `${playPath}?quality=standard&expectedBindingId=bind-a`,
        ]);
    });

    it.each(['denied', 'from a different NAS'])('skips playback when bound track detail is %s', async reason => {
        const ref = track('fnmusic', 'nas-a');
        const encoded = encodeResourceRef(ref);
        register(ref, 'bind-a');
        const fetch = vi.fn(async () => reason === 'denied'
            ? Response.json({ error: 'forbidden' }, { status: 403 })
            : Response.json({ ref: { ...ref, serverId: 'nas-b' }, title: 'Other NAS track' }));
        vi.stubGlobal('fetch', fetch);
        const opts = playback();

        await expect(handleHaloDirectRoute(`/music/r/${encoded}`, opts)).resolves.toBe(true);
        expect(fetch).toHaveBeenCalledExactlyOnceWith(`/music/v1/catalog/${encoded}?expectedBindingId=bind-a`, expect.any(Object));
        expect(opts.playSong).not.toHaveBeenCalled();
    });

    it.each([
        { name: 'a guest Showcase track', ref: track('subsonic', 'nas-a'), binding: null },
        { name: 'a Showcase track on another NAS', ref: track('subsonic', 'nas-a'), binding: 'bind-b', server: 'nas-b' },
        { name: 'a fixed-source track with a binding', ref: track('netease', null), binding: 'bind-ncm' },
        { name: 'a legacy share path', ref: track('netease', null), binding: null, legacy: true },
    ])('keeps the card path for $name', async ({ ref, binding, server, legacy }) => {
        const encoded = encodeResourceRef(ref);
        const pathname = legacy ? `/music/netease/track/${encodeURIComponent(ref.itemId)}` : `/music/r/${encoded}`;
        register(ref, binding, server);
        const fetch = vi.fn(async () => Response.json({ title: 'Published track' }));
        vi.stubGlobal('fetch', fetch);
        const opts = playback();

        await expect(handleHaloDirectRoute(pathname, opts)).resolves.toBe(true);
        expect(fetch).toHaveBeenCalledExactlyOnceWith(`/music/v1/cards/${encoded}`, expect.any(Object));
        expect(opts.playSong.mock.calls[0]?.[0]).toMatchObject({
            name: 'Published track', sourceRef: { providerData: { encodedRef: encoded, serverId: ref.serverId } },
        });
    });

    it('keeps the cloud track variant and binding', async () => {
        const ref = { ...track('netease', null), kind: 'CLOUD_TRACK' } as const;
        const encoded = encodeResourceRef(ref);
        register(ref, 'bind-ncm');
        const fetch = vi.fn(async () => Response.json({ ref, title: 'Cloud track' }));
        vi.stubGlobal('fetch', fetch);
        const opts = playback();

        await expect(handleHaloDirectRoute(`/music/r/${encoded}`, opts)).resolves.toBe(true);
        expect(fetch).toHaveBeenCalledExactlyOnceWith(`/music/v1/catalog/${encoded}?expectedBindingId=bind-ncm`, expect.any(Object));
        expect(opts.playSong.mock.calls[0]?.[0]).toMatchObject({
            id: encoded, name: 'Cloud track',
            sourceRef: { variant: 'cloud', providerData: { encodedRef: encoded, haloBindingId: 'bind-ncm' } },
        });
    });
});
