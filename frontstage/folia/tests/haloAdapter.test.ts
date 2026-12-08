import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    assertExportScopeStable,
    buildScopeTag,
    enableHaloPrivacyScope,
    getActivePrivacyScope,
    resetHaloPrivacyScopeForTests,
    restoreQueueIfScopeMatches,
    setActivePrivacyScope,
    toScopedCacheKey,
    unwrapScopedCacheKey,
    wrapQueueForCurrentScope,
} from '../../../src/halo/haloPrivacyScope';
import {
    createAudioOwnershipCoordinator,
    type ChannelLike,
    type StorageLike,
} from '../../../src/halo/haloAudioOwnership';
import {
    blockDirectNavidromePasswordWrite,
    enableHaloNavidromeGuard,
    shouldBlockNavidromeAutoScrobble,
} from '../../../src/halo/haloNavidromeBridge';
import { decodeResourceRef, encodeResourceRef } from '../../../src/halo/resourceRef';
import { sanitizeLocalFoliaConfig } from '../../../src/halo/haloConfigSync';
import { createHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';

class MemoryBus {
    private readonly peers = new Set<(ev: { data: unknown }) => void>();

    createChannel(): ChannelLike {
        const listeners = new Set<(ev: { data: unknown }) => void>();
        const dispatch = (ev: { data: unknown }) => {
            listeners.forEach(fn => fn(ev));
        };
        this.peers.add(dispatch);
        return {
            postMessage: (data: unknown) => {
                this.peers.forEach(peer => {
                    if (peer !== dispatch) peer({ data });
                });
            },
            addEventListener: (_t, fn) => listeners.add(fn),
            removeEventListener: (_t, fn) => listeners.delete(fn),
            close: () => {
                this.peers.delete(dispatch);
                listeners.clear();
            },
        };
    }
}

class MemoryStorage implements StorageLike {
    private readonly map = new Map<string, string>();
    getItem(k: string) { return this.map.get(k) ?? null; }
    setItem(k: string, v: string) { this.map.set(k, v); }
    removeItem(k: string) { this.map.delete(k); }
}

describe('Halo Folia thin adapter (privacy isolation, audio lock, ResourceRef, dynamic providers)', () => {
    beforeEach(() => {
        resetHaloPrivacyScopeForTests();
        enableHaloNavidromeGuard(false);
    });

    afterEach(() => {
        resetHaloPrivacyScopeForTests();
        enableHaloNavidromeGuard(false);
        vi.restoreAllMocks();
    });

    it('round-trips canonical binary unpadded Base64URL ResourceRef including / % + : and NAS serverId', () => {
        const ref = {
            provider: 'subsonic',
            serverId: '550e8400-e29b-41d4-a716-446655440000',
            kind: 'TRACK' as const,
            itemId: 'dir/sub%20folder+disc:01/周杰伦.flac',
        };
        const encoded = encodeResourceRef(ref);
        expect(encoded).toMatch(/^[A-Za-z0-9_-]+$/);
        expect(encoded.includes('=')).toBe(false);
        expect(decodeResourceRef(encoded)).toEqual(ref);

        // Fixed upstream serverId=null
        const ncm = { provider: 'netease', serverId: null, kind: 'PLAYLIST' as const, itemId: '24381616' };
        expect(decodeResourceRef(encodeResourceRef(ncm))).toEqual(ncm);

        // Reject padded input
        expect(() => decodeResourceRef(`${encoded}=`)).toThrow();
    });

    it('isolates personal queue and lyric cache across Halo user switch, binding rotation, and mid-export switch', () => {
        enableHaloPrivacyScope(true);

        // 1. Alice binds NetEase & Subsonic and saves queue + lyrics
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'bind-a1', authzEpoch: 1, serverId: null },
            subsonic: { bindingId: 'bind-s1', authzEpoch: 1, serverId: 'srv-1' },
        });
        const aliceLyricKey = toScopedCacheKey('lyric_online:subsonic:trk-secret');
        const aliceAudioKey = toScopedCacheKey('audio_online:subsonic:trk-secret');
        const aliceQueue = wrapQueueForCurrentScope(['trk-secret', 'trk-2'], 0, 42.5);

        expect(aliceLyricKey).not.toBe('lyric_online:subsonic:trk-secret');
        expect(unwrapScopedCacheKey(aliceLyricKey)).toBe('lyric_online:subsonic:trk-secret');
        expect(unwrapScopedCacheKey(aliceAudioKey)).toBe('audio_online:subsonic:trk-secret');
        expect(restoreQueueIfScopeMatches(aliceQueue)?.items).toEqual(['trk-secret', 'trk-2']);

        // Unscoped bare legacy lyric keys must never leak in Halo mode
        expect(unwrapScopedCacheKey('lyric_online:netease:12345')).toBeNull();

        // Capture Alice's batch lyric export epoch
        const aliceGen = getActivePrivacyScope().generation;
        const aliceTag = buildScopeTag();
        expect(() => assertExportScopeStable(aliceGen, aliceTag)).not.toThrow();

        // 2. Switch Halo user to Bob -> Alice's queue & lyric cache are invisible, mid-export aborts!
        const sw = setActivePrivacyScope('bob', {
            netease: { bindingId: 'bind-b1', authzEpoch: 1, serverId: null },
        });
        expect(sw.changed).toBe(true);
        expect(unwrapScopedCacheKey(aliceLyricKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceAudioKey)).toBeNull();
        expect(restoreQueueIfScopeMatches(aliceQueue)).toBeNull();
        expect(() => assertExportScopeStable(aliceGen, aliceTag)).toThrow(/HALO_SCOPE_CHANGED/);

        // 3. Even switching back to Alice after admin revocation (authzEpoch bumped 1 -> 2) rejects old data!
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'bind-a1', authzEpoch: 2, serverId: null },
            subsonic: { bindingId: 'bind-s1', authzEpoch: 1, serverId: 'srv-1' },
        });
        expect(unwrapScopedCacheKey(aliceLyricKey)).toBeNull();
        expect(restoreQueueIfScopeMatches(aliceQueue)).toBeNull();
    });

    it('enforces single-tab exclusive audio ownership between Folia and theme mini-player', () => {
        const bus = new MemoryBus();
        const storage = new MemoryStorage();
        const foliaYielded: string[] = [];
        const miniYielded: string[] = [];

        const tabFolia = createAudioOwnershipCoordinator({
            source: 'folia',
            tabId: 'folia-tab-1',
            channel: bus.createChannel(),
            storage,
            onYield: winner => foliaYielded.push(winner.tabId),
        });
        const tabMini = createAudioOwnershipCoordinator({
            source: 'mini-player',
            tabId: 'theme-tab-2',
            channel: bus.createChannel(),
            storage,
            onYield: winner => miniYielded.push(winner.tabId),
        });

        tabFolia.claim();
        expect(tabFolia.isOwner()).toBe(true);
        expect(tabMini.isOwner()).toBe(false);

        // Second tab starts playing -> first tab yields immediately
        tabMini.claim();
        expect(tabMini.isOwner()).toBe(true);
        expect(tabFolia.isOwner()).toBe(false);
        expect(foliaYielded).toEqual(['theme-tab-2']);

        // First tab reclaims -> second tab yields
        tabFolia.claim();
        expect(tabFolia.isOwner()).toBe(true);
        expect(tabMini.isOwner()).toBe(false);
        expect(miniYielded).toEqual(['folia-tab-1']);

        tabFolia.dispose();
        tabMini.dispose();
    });

    it('blocks direct Navidrome password localStorage write and auto-scrobble in Halo mode', () => {
        const mem = new Map<string, string>([
            ['navidrome_config', JSON.stringify({ serverUrl: 'https://nas.test', username: 'u', passwordHash: 'plain-secret' })],
            ['navidrome_enabled', 'true'],
        ]);
        vi.stubGlobal('localStorage', {
            getItem: (k: string) => mem.get(k) ?? null,
            setItem: (k: string, v: string) => mem.set(k, v),
            removeItem: (k: string) => mem.delete(k),
        });

        enableHaloNavidromeGuard(true);
        expect(mem.has('navidrome_config')).toBe(false);
        expect(mem.get('navidrome_enabled')).toBe('false');
        expect(blockDirectNavidromePasswordWrite()).toBe(true);
        expect(shouldBlockNavidromeAutoScrobble()).toBe(true);
    });

    it('dynamically adapts any audio provider descriptor including fnmusic & keeps unknown trial originStartMs undefined', async () => {
        const fnDesc: HaloProviderDescriptorDto = {
            id: 'fnmusic',
            displayName: '飞牛音乐',
            badge: { glyph: '飞', color: '#4F46E5' },
            order: 30,
            enabled: true,
            playbackSurface: 'audio',
            accessModel: 'ACCOUNT_ONLY',
            serverModel: 'ADMIN_MANAGED_SERVERS',
            capabilities: ['CATALOG', 'SEARCH', 'PLAYBACK', 'LYRICS', 'AUTH', 'LIBRARY_READ'],
            authFlows: [],
            lyricFormats: ['lrc'],
            supportsGuestPreflight: false,
            effective: {
                canPublicRead: false,
                canBind: true,
                bound: true,
                canWrite: false,
                ownerKey: 'alice',
                bindingId: 'bind-fn-1',
                authzEpoch: 3,
                serverId: 'srv-fn-uuid',
            },
        };

        const provider = createHaloOnlineProvider(fnDesc);
        expect(provider.id).toBe('fnmusic');
        expect(provider.capabilities.explore).toBe(false);
        expect(provider.capabilities.mutations).toBe(false);
        expect(provider.capabilities.playbackReports).toBe(false);
        expect(provider.explore).toBeUndefined();
        expect(provider.mutations).toBeUndefined();

        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
            status: 'TRIAL',
            url: '/music/v1/media/abc?ticket=t1',
            actualQuality: 'standard',
            trial: { originStartMs: null, originEndMs: null, durationMs: 45000 },
        }), { status: 200, headers: { 'Content-Type': 'application/json' } })));

        const src = await provider.playback!.getAudioSource({
            id: 'song-1',
            name: 'Demo',
            artists: [{ id: 'a', name: 'Singer' }],
            album: { id: 'al', name: 'Alb' },
            durationMs: 200000,
            sourceRef: { kind: 'online', providerId: 'fnmusic', mediaId: 'song-1', providerData: { serverId: 'srv-fn-uuid' } },
        }, 'high');

        expect(src?.url).toBe('/music/v1/media/abc?ticket=t1');
        expect(src?.preview).toBe(true);
        // Critical invariant: unknown originStartMs (null) MUST stay undefined, NEVER fabricated as 0
        expect(src?.clipStartMs).toBeUndefined();
    });

    it('sanitizes Folia config against typed whitelist and ignores unknown keys gracefully', () => {
        const cleaned = sanitizeLocalFoliaConfig({
            theme: 'dark',
            language: 'zh-CN',
            volume: 0.75,
            loopMode: 'shuffle',
            futureUnknownKey: { nested: true },
            evilCss: 'url(javascript:alert(1))',
        });
        expect(cleaned).toEqual({
            theme: 'dark',
            language: 'zh-CN',
            volume: 0.75,
            loopMode: 'shuffle',
        });

        expect(sanitizeLocalFoliaConfig({ theme: 'neon', volume: 99 })).toEqual({});
    });
});
