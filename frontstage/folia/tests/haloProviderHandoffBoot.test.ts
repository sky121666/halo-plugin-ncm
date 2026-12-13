// @vitest-environment jsdom
import 'fake-indexeddb/auto';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { HALO_PROVIDER_HANDOFF_KEY } from '../../../src/halo/haloProviderHandoff';

function descriptor(id: string, ownerKey = 'listener'): HaloProviderDescriptorDto {
    return {
        id,
        displayName: id,
        badge: { glyph: id[0], color: '#16A34A' },
        order: 10,
        enabled: true,
        playbackSurface: 'audio',
        accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
        serverModel: 'FIXED_UPSTREAM',
        capabilities: ['PLAYBACK'],
        operations: ['TRACK_PLAYBACK'],
        authFlows: [],
        lyricFormats: [],
        supportsGuestPreflight: false,
        effective: {
            canPublicRead: true,
            canBind: false,
            bound: false,
            canWrite: false,
            ownerKey,
            bindingId: null,
            authzEpoch: 0,
            serverId: null,
        },
    };
}

afterEach(() => {
    document.getElementById('halo-music-config')?.remove();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
});

describe('Halo provider handoff at startup', () => {
    it.each([
        { mode: 'fresh', reads: 0, expected: 'shared' },
        { mode: 'empty', reads: 0, expected: null },
        { mode: 'switched', reads: 1, expected: 'refetched' },
        { mode: 'invalidated', reads: 1, expected: 'refetched' },
    ])('uses the right account and fetch count for a $mode reply', async ({ mode, reads, expected }) => {
        vi.resetModules();
        const config = document.createElement('script');
        config.id = 'halo-music-config';
        config.type = 'application/json';
        config.textContent = JSON.stringify({ ownerKey: 'listener' });
        document.head.append(config);
        const frame = document.createElement('iframe');
        frame.dataset.ncmFoliaFrame = '';
        const ownerKey = mode === 'switched' ? 'former-listener' : 'listener';
        let valid = true;
        vi.spyOn(window, 'frameElement', 'get').mockReturnValue(frame);
        vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible');
        vi.stubGlobal('BroadcastChannel', undefined);
        const fetchProviders = vi.fn(() => Response.json({
            ownerKey: 'listener', items: [descriptor('refetched')],
        }));
        vi.stubGlobal('fetch', async (input: RequestInfo | URL) => {
            if (input === '/music/v1/providers') return fetchProviders();
            if (input === '/music/v1/featured') {
                if (mode === 'invalidated') valid = false;
                return Response.json({ items: [] });
            }
            return Response.json({}, { status: 404 });
        });

        const { bootHaloFrontstage, whenHaloFrontstageReady } = await import('../../../src/halo/entry');
        const { getActivePrivacyScope } = await import('../../../src/halo/haloPrivacyScope');
        const { getHaloProviderDescriptors } = await import('../../../src/halo/haloAuthFlows');
        const at = Date.now();
        Object.assign(frame, { [HALO_PROVIDER_HANDOFF_KEY]: {
            v: 1, ownerKey, at, exp: at + 5_000, isCurrent: () => valid,
            items: mode === 'empty' ? [] : [descriptor('shared', ownerKey)],
        } });
        await bootHaloFrontstage();
        await expect(whenHaloFrontstageReady()).resolves.toBe(true);
        expect(fetchProviders).toHaveBeenCalledTimes(reads);
        expect(getActivePrivacyScope().ownerKey).toBe('listener');
        expect(getActivePrivacyScope().providers).toEqual(expected ? {
            [expected]: { bindingId: null, authzEpoch: 0, serverId: null },
        } : {});
        expect(getHaloProviderDescriptors()?.map(item => item.id)).toEqual(expected ? [expected] : []);
        expect(HALO_PROVIDER_HANDOFF_KEY in frame).toBe(false);
    });
});
