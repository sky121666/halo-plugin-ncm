// @vitest-environment jsdom

import 'fake-indexeddb/auto';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { noteSongPlayed, recentPlaysOf } from '../../../src/components/app/home/explore/recentPlays';
import { bootHaloFrontstage, whenHaloFrontstageReady } from '../../../src/halo/entry';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { getHaloProviderDescriptor } from '../../../src/halo/haloAuthFlows';
import { AUTH_CHANGE_STORAGE } from '../../../src/halo/haloAuthRevocation';
import { getActivePrivacyScope, setActivePrivacyScope } from '../../../src/halo/haloPrivacyScope';
import { getOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';

const config = document.createElement('script');
const providerResponses: Promise<Response>[] = [];

function descriptor(id: string, ownerKey: string, displayName: string): HaloProviderDescriptorDto {
    return {
        id,
        displayName,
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
        effective: { canPublicRead: true, canBind: false, bound: false, canWrite: false, ownerKey },
    };
}

function queueProviders(id: string, ownerKey = 'guest', displayName = `Fixture ${id}`) {
    let resolve!: (response: Response) => void;
    providerResponses.push(new Promise<Response>(done => { resolve = done; }));
    return async () => {
        resolve(Response.json({ ownerKey, items: [descriptor(id, ownerKey, displayName)] }));
        await new Promise<void>(done => setImmediate(done));
    };
}

function refreshWhenVisible(): void {
    document.dispatchEvent(new Event('visibilitychange'));
}

beforeAll(async () => {
    config.id = 'halo-music-config';
    config.type = 'application/json';
    config.textContent = JSON.stringify({ ownerKey: 'fixture-owner' });
    document.head.append(config);
    vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible');
    vi.stubGlobal('BroadcastChannel', undefined);
    vi.stubGlobal('fetch', async (input: RequestInfo | URL) => {
        if (input === '/music/v1/providers') {
            const response = providerResponses.shift();
            if (!response) throw new Error('No fixture queued for providers');
            return response;
        }
        if (input === '/music/v1/featured') return Response.json({ items: [] });
        return Response.json({}, { status: 404 });
    });
    const resolveBoot = queueProviders('fixture-boot', 'fixture-owner');
    const boot = bootHaloFrontstage();
    await resolveBoot();
    await boot;
});

afterAll(() => {
    config.remove();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
});

describe('Halo Web provider refresh lifecycle', () => {
    it('hydrates provider descriptors and the registry before startup is ready', async () => {
        await expect(whenHaloFrontstageReady()).resolves.toBe(true);
        expect(getActivePrivacyScope().ownerKey).toBe('fixture-owner');
        expect(getHaloProviderDescriptor('fixture-boot')?.id).toBe('fixture-boot');
        expect(getOnlineMusicProvider('fixture-boot')?.id).toBe('fixture-boot');
    });

    it('keeps the newer visible refresh when the older response arrives last', async () => {
        const generation = getActivePrivacyScope().generation;
        const resolveOld = queueProviders('fixture-boot', 'fixture-owner', 'Older provider name');
        refreshWhenVisible();
        const resolveNew = queueProviders('fixture-boot', 'fixture-owner', 'Current provider name');
        refreshWhenVisible();

        await resolveNew();
        expect(getHaloProviderDescriptor('fixture-boot')?.displayName).toBe('Current provider name');
        await resolveOld();
        expect(getHaloProviderDescriptor('fixture-boot')?.displayName).toBe('Current provider name');
        expect(getActivePrivacyScope().generation).toBe(generation);
    });

    it('does not reapply a pre-logout response after the guest refresh', async () => {
        const accountId = 'logout-history-fixture';
        const track = { id: 'guest-play', name: 'Guest play', durationMs: 180_000, artists: [], album: { id: '', name: '' } };
        localStorage.setItem('folia_recent_plays', JSON.stringify({ [`netease:${accountId}`]: [track] }));
        noteSongPlayed({
            ...track,
            id: 'owner-play',
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'owner-play' },
        }, accountId);
        const historyIds = () => recentPlaysOf('netease', accountId).map(song => song.id);
        expect(historyIds()).toEqual(['owner-play']);

        const resolveOld = queueProviders('fixture-before-logout', 'fixture-owner');
        refreshWhenVisible();
        const resolveGuest = queueProviders('fixture-guest');
        window.dispatchEvent(new StorageEvent('storage', {
            key: AUTH_CHANGE_STORAGE,
            newValue: JSON.stringify({ kind: 'auth-change', action: 'logout', tabId: 'fixture-other-tab' }),
        }));

        expect(historyIds()).toEqual(['guest-play']);
        await resolveGuest();
        await resolveOld();
        expect(getActivePrivacyScope().ownerKey).toBe('guest');
        expect(getOnlineMusicProvider('fixture-guest')?.id).toBe('fixture-guest');
    });

    it('drops a response after the privacy scope changes and returns to the same values', async () => {
        const previous = getActivePrivacyScope();
        const resolveOld = queueProviders('fixture-old-scope', previous.ownerKey);
        refreshWhenVisible();
        setActivePrivacyScope('fixture-other-owner', {});
        setActivePrivacyScope(previous.ownerKey, previous.providers);

        await resolveOld();
        expect(getActivePrivacyScope().providers).toEqual(previous.providers);
        expect(getHaloProviderDescriptor('fixture-old-scope')).toBeNull();
    });

    it('drops an in-flight response on pagehide and accepts the next visible refresh', async () => {
        const resolveHidden = queueProviders('fixture-hidden', getActivePrivacyScope().ownerKey);
        refreshWhenVisible();
        window.dispatchEvent(new Event('pagehide'));

        await resolveHidden();
        expect(getHaloProviderDescriptor('fixture-hidden')).toBeNull();

        const resolveVisible = queueProviders('fixture-visible', getActivePrivacyScope().ownerKey);
        refreshWhenVisible();
        await resolveVisible();
        expect(getOnlineMusicProvider('fixture-visible')?.id).toBe('fixture-visible');
    });
});
