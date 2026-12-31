import 'fake-indexeddb/auto';
import Dexie from 'dexie';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    assertExportScopeStable,
    buildOwnerScopeTag,
    buildProviderPurgePrefix,
    buildProviderScopeTag,
    buildScopeTag,
    buildScopeTagFromDescriptors,
    classifyCacheKeyTier,
    enableHaloPrivacyScope,
    getActivePrivacyScope,
    getScopedDatabaseName,
    getScopedLocalStorageKey,
    resetHaloPrivacyScopeForTests,
    resolveOwnerKeyFromDescriptors,
    setActivePrivacyScope,
    toScopedCacheKey,
    unwrapScopedCacheKey,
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
import {
    handleHaloConfigSyncOwnerChange,
    initHaloConfigSyncDriver,
    pullMyCloudConfig,
    sanitizeLocalFoliaConfig,
} from '../../../src/halo/haloConfigSync';
import { whenHaloFrontstageReady } from '../../../src/halo/entry';
import {
    parseHaloMusicPathname,
    sharedTrackToSongResult,
} from '../../../src/halo/haloDirectAndSession';
import {
    diffRevokedProviders,
    purgeIndexedDbCacheByPrefixes,
    purgeOwnerEphemeralIndexedDbCache,
} from '../../../src/halo/haloAuthRevocation';
import { createHaloOnlineProvider, parseHaloBackendLyrics, registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import { omni } from '../../../src/services/onlineMusic/omni';
import { getOnlineMusicProvider, registerOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { declareSource, getSourceDeclaration } from '../../../src/services/onlineMusic/sourceDeclarations';
import { getSourceStates, setSourceStates } from '../../../src/services/onlineMusic/sourceStates';
import { resolveSearchSource, useSearchNavigationStore } from '../../../src/stores/useSearchNavigationStore';
import {
    buildHaloTopHomeTabs,
    countHaloTopHomeTabs,
    registerHaloProviderBadgeColor,
    resolveHaloCompactHeaderBreakpoint,
} from '../../../src/halo/haloHomeTabs';
import {
    canonicalCloudPlaylistId,
    clearHaloCloudLibrary,
    getHaloLibrarySyncSnapshot,
    handleHaloLibrarySyncOwnerChange,
    initHaloLibrarySyncDriver,
    mergeRemotePlaylistEntriesWithLocal,
    mergeRemoteScratchpadWithLocal,
    noteShardForKey,
    resetHaloLibrarySyncForTests,
    resolveHaloLibraryConflict,
    sanitizeCoverUrlForCloud,
    serializeNotesShardForCloud,
    serializePlaylistEntriesForCloud,
    serializeScratchpadEntriesForCloud,
    serializeSongToLibraryTrack,
    triggerHaloLibrarySyncNow,
} from '../../../src/halo/haloLibrarySync';
import { resolveSmartLandingTarget } from '../../../src/halo/haloFeaturedStore';
import {
    importGuestStashIntoCurrentOwner,
    inspectGuestStash,
} from '../../../src/halo/HaloGuestImportPrompt';
import { appDatabase } from '../../../src/services/appDatabase';
import { syncRemainingCollectionPages } from '../../../src/library/core/collection/resource/onlineCollectionSync.service';
import {
    clearBrowserCacheByCategory,
    getBrowserCacheUsageByCategory,
    getCacheKeysByPrefix,
    putCacheEntry,
    readCacheEntry,
    removeCacheEntriesByPrefix,
} from '../../../src/services/repositories/cacheRepository';
import {
    foliaPlaylistsDatabase,
    syncFoliaPlaylistsDatabaseScope,
} from '../../../src/services/foliaPlaylist/foliaPlaylistDatabase';
import {
    appendEntryRows,
    createPlaylistRows,
    readEntryRows,
    readPlaylistRows,
    resetFoliaPlaylistStorage,
    writeFoliaPlaylists,
} from '../../../src/services/foliaPlaylist/foliaPlaylistStorage';
import {
    songNotesDatabase,
    syncSongNotesDatabaseScope,
} from '../../../src/components/song-notes/songNotesDatabase';
import { addSongComment, addSongTag } from '../../../src/components/song-notes/songNotesService';
import { useScratchpadStore } from '../../../src/stores/useScratchpadStore';
import { OnlineProviderError } from '../../../src/types/onlineMusic';
import type { SongResult } from '../../../src/types';
import {
    defaultFlowFieldValues,
    formatCompactFlowLabel,
    formatQrHeadline,
    getFlowConfirmFields,
    getFlowStartFields,
    normalizeHaloAuthFieldValue,
    setHaloProviderDescriptors,
    startHaloBinding,
} from '../../../src/halo/haloAuthFlows';
import {
    fetchHaloProvidersWithOwner,
    HaloApiError,
    type HaloProviderDescriptorDto,
} from '../../../src/halo/haloApi';
import {
    formatHaloLoginErrorMessage,
    resolveFlowTabIcon,
    shouldShowFlowTabIcons,
} from '../../../src/halo/HaloProviderLogin';
import {
    effectiveKeyCode,
    isCommandPaletteShortcut,
} from '../../../src/utils/keyboardTargets';
import { isMacPlatform } from '../../../src/utils/platform';
import { Key, KeyRound, QrCode, Smartphone } from 'lucide-react';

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
    get length() { return this.map.size; }
    key(index: number) { return Array.from(this.map.keys())[index] ?? null; }
    getItem(k: string) { return this.map.get(k) ?? null; }
    setItem(k: string, v: string) { this.map.set(k, v); }
    removeItem(k: string) { this.map.delete(k); }
}

function publicSourceDescriptor(id: string): HaloProviderDescriptorDto {
    return {
        id,
        displayName: id,
        badge: { glyph: id[0]!, color: '#16A34A' },
        order: 10,
        enabled: true,
        playbackSurface: 'audio',
        accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
        serverModel: 'FIXED_UPSTREAM',
        capabilities: ['SEARCH', 'EXPLORE', 'CATALOG', 'AUTH', 'LIBRARY_READ', 'LIBRARY_WRITE'],
        operations: [
            'SEARCH_TRACKS', 'SEARCH_ALBUMS', 'SEARCH_PLAYLISTS', 'EXPLORE_HOME',
            'TRACK_DETAIL', 'PLAYLIST_DETAIL', 'PLAYLIST_TRACKS', 'ALBUM_DETAIL', 'ALBUM_TRACKS',
            'ARTIST_DETAIL', 'ARTIST_TRACKS', 'AUTH', 'PROFILE', 'USER_PLAYLISTS', 'SAVED_ALBUMS', 'LIKED_TRACK_IDS',
            'TRACK_LIKE', 'PLAYLIST_CREATE', 'PLAYLIST_ADD_TRACKS', 'PLAYLIST_REMOVE_TRACKS', 'PLAYLIST_SUBSCRIBE',
        ],
        authFlows: [],
        lyricFormats: [],
        supportsGuestPreflight: true,
        effective: { ownerKey: 'guest', canPublicRead: true, canBind: false, bound: false, canWrite: false },
    };
}

function registerTestHaloSources(descriptors: readonly HaloProviderDescriptorDto[]): () => void {
    const cleanup = descriptors.map(desc => {
        const previousProvider = getOnlineMusicProvider(desc.id);
        const previousDeclaration = getSourceDeclaration(desc.id);
        const unregister = registerHaloOnlineProvider(desc);
        return () => {
            unregister();
            if (previousDeclaration) declareSource(desc.id, previousDeclaration);
            if (previousProvider) registerOnlineMusicProvider(previousProvider);
        };
    });
    return () => cleanup.forEach(unregister => unregister());
}

async function resetOwnerDatabases(ownerKey: string): Promise<void> {
    setActivePrivacyScope(ownerKey, {});
    syncFoliaPlaylistsDatabaseScope();
    syncSongNotesDatabaseScope();
    await resetFoliaPlaylistStorage();
    await songNotesDatabase().delete();
    await songNotesDatabase().open();
}

describe('Halo Folia thin adapter (privacy isolation, audio lock, ResourceRef, dynamic providers)', () => {
    beforeEach(() => {
        resetHaloPrivacyScopeForTests();
        enableHaloNavidromeGuard(false);
    });

    afterEach(() => {
        resetHaloPrivacyScopeForTests();
        resetHaloLibrarySyncForTests();
        enableHaloNavidromeGuard(false);
        vi.unstubAllGlobals();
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

        // 1. Alice binds NetEase & Subsonic and saves queue + lyrics + Tier-1 user artifacts
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'bind-a1', authzEpoch: 1, serverId: null },
            subsonic: { bindingId: 'bind-s1', authzEpoch: 1, serverId: 'srv-1' },
        });
        const aliceNcmLyricKey = toScopedCacheKey('lyric_online:netease:trk-ncm');
        const aliceSubLyricKey = toScopedCacheKey('lyric_online:subsonic:trk-secret');
        const aliceSubAudioKey = toScopedCacheKey('audio_online:subsonic:trk-secret');
        const aliceLyricOffsetKey = toScopedCacheKey('lyric_online:netease:trk-ncm_state');
        const aliceLastSongKey = toScopedCacheKey('last_song');
        const aliceDualThemeKey = toScopedCacheKey('dual_theme_online:netease:trk-ncm');
        const aliceLyricSegKey = toScopedCacheKey('lyricSeg_online:netease:trk-ncm');
        const alicePlCoverKey = toScopedCacheKey('local_collection_cover_playlist:pl-1');
        const deviceLocalCoverKey = toScopedCacheKey('cover_local_flac-1');

        expect(aliceSubLyricKey).toContain(buildProviderScopeTag('subsonic'));
        expect(aliceLastSongKey).toContain(buildOwnerScopeTag());
        expect(aliceLyricOffsetKey).toContain(buildOwnerScopeTag());
        expect(deviceLocalCoverKey).toBe('cover_local_flac-1');
        expect(unwrapScopedCacheKey(aliceSubLyricKey)).toBe('lyric_online:subsonic:trk-secret');
        expect(unwrapScopedCacheKey(aliceSubAudioKey)).toBe('audio_online:subsonic:trk-secret');

        // Unscoped bare legacy lyric keys must never leak in Halo mode
        expect(unwrapScopedCacheKey('lyric_online:netease:12345')).toBeNull();

        // Capture Alice's batch lyric export epoch
        const aliceGen = getActivePrivacyScope().generation;
        const aliceTag = buildScopeTag();
        expect(() => assertExportScopeStable(aliceGen, aliceTag)).not.toThrow();

        // 2. Switch Halo user to Bob -> ALL of Alice's Tier-1 & Tier-2 data is invisible, mid-export aborts!
        const sw = setActivePrivacyScope('bob', {
            netease: { bindingId: 'bind-b1', authzEpoch: 1, serverId: null },
        });
        expect(sw.changed).toBe(true);
        expect(unwrapScopedCacheKey(aliceSubLyricKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceSubAudioKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceLastSongKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceLyricOffsetKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceDualThemeKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceLyricSegKey)).toBeNull();
        expect(unwrapScopedCacheKey(alicePlCoverKey)).toBeNull();
        // Tier-3 device key stays visible across Halo accounts
        expect(unwrapScopedCacheKey(deviceLocalCoverKey)).toBe('cover_local_flac-1');
        expect(() => assertExportScopeStable(aliceGen, aliceTag)).toThrow(/HALO_SCOPE_CHANGED/);

        // 3. Back to Alice after ONLY netease authzEpoch bumps 1 -> 2:
        //    - netease Tier-2 cache is rejected;
        //    - subsonic Tier-2 cache AND ALL Tier-1 owner artifacts SURVIVE!
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'bind-a1', authzEpoch: 2, serverId: null },
            subsonic: { bindingId: 'bind-s1', authzEpoch: 1, serverId: 'srv-1' },
        });
        expect(unwrapScopedCacheKey(aliceNcmLyricKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceSubLyricKey)).toBe('lyric_online:subsonic:trk-secret');
        expect(unwrapScopedCacheKey(aliceLastSongKey)).toBe('last_song');
        expect(unwrapScopedCacheKey(aliceLyricOffsetKey)).toBe('lyric_online:netease:trk-ncm_state');
        expect(unwrapScopedCacheKey(aliceDualThemeKey)).toBe('dual_theme_online:netease:trk-ncm');
        expect(unwrapScopedCacheKey(aliceLyricSegKey)).toBe('lyricSeg_online:netease:trk-ncm');
        expect(unwrapScopedCacheKey(alicePlCoverKey)).toBe('local_collection_cover_playlist:pl-1');

        // 4. When subsonic itself rotates binding/epoch, subsonic Tier-2 cache is rejected too!
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'bind-a1', authzEpoch: 2, serverId: null },
            subsonic: { bindingId: 'bind-s2', authzEpoch: 2, serverId: 'srv-1' },
        });
        expect(unwrapScopedCacheKey(aliceSubLyricKey)).toBeNull();
        expect(unwrapScopedCacheKey(aliceLastSongKey)).toBe('last_song');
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
            serverModel: 'ADMIN_MANAGED_SERVER',
            capabilities: ['CATALOG', 'SEARCH', 'PLAYBACK', 'LYRICS', 'AUTH', 'LIBRARY_READ'],
            operations: ['TRACK_DETAIL', 'SEARCH_TRACKS', 'PLAYBACK', 'LYRICS', 'AUTH', 'PROFILE', 'USER_PLAYLISTS'],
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

    it('supports in-page QR login lifecycle (start, local qrUrl render, poll, auto-confirm, cancel)', async () => {
        const calls: Array<{ url: string; method: string; body?: string }> = [];
        const pollStates = ['WAITING', 'SCANNED', 'TRANSIENT_ERROR', 'CONFIRMED'];
        let pollIdx = 0;
        let bindingChangedCount = 0;

        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = String(input);
            const method = init?.method ?? 'GET';
            calls.push({ url, method, body: typeof init?.body === 'string' ? init.body : undefined });
            if (url.endsWith('/binding/start')) {
                return new Response(JSON.stringify({
                    opId: 'op-qr-1',
                    flowId: 'qr',
                    qrUrl: 'https://music.163.com/login?codekey=abc',
                    qrImageDataUrl: '',
                }), { status: 200, headers: { 'Content-Type': 'application/json' } });
            }
            if (url.includes('/binding/poll?opId=op-qr-1')) {
                const state = pollStates[pollIdx++] ?? 'WAITING';
                return new Response(JSON.stringify({ opId: 'op-qr-1', state }), {
                    status: 200,
                    headers: { 'Content-Type': 'application/json' },
                });
            }
            if (url.endsWith('/binding/confirm')) {
                return new Response(JSON.stringify({ bindingId: 'bind-99' }), {
                    status: 200,
                    headers: { 'Content-Type': 'application/json' },
                });
            }
            if (url.endsWith('/binding/cancel')) {
                return new Response(JSON.stringify({ canceled: true }), {
                    status: 200,
                    headers: { 'Content-Type': 'application/json' },
                });
            }
            return new Response('{}', { status: 404 });
        }));

        const provider = createHaloOnlineProvider({
            id: 'netease',
            displayName: '网易云音乐',
            badge: { glyph: '网', color: '#E60026' },
            order: 10,
            enabled: true,
            playbackSurface: 'audio',
            accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
            serverModel: 'FIXED_UPSTREAM',
            capabilities: ['AUTH', 'PLAYBACK'],
            operations: ['AUTH', 'PLAYBACK'],
            authFlows: [{ id: 'qr', kind: 'QR', label: '网易云 App 扫码', multiReplicaStateless: true, requiresUpstreamServer: false, fields: [] }],
            lyricFormats: ['lrc'],
            supportsGuestPreflight: true,
            effective: { canPublicRead: true, canBind: true, bound: false, canWrite: false },
        }, {
            onBindingChanged: () => { bindingChangedCount += 1; },
            renderQrDataUrl: async (txt) => `data:image/png;base64,MOCK(${txt})`,
        });

        expect(provider.auth?.getLoginMethods?.()).toEqual([]);
        const key = await provider.auth!.startLogin!();
        expect(key).toBe('op-qr-1');
        expect(await provider.auth!.createQr!(key)).toBe('data:image/png;base64,MOCK(https://music.163.com/login?codekey=abc)');
        expect(await provider.auth!.checkLogin!(key)).toEqual({ state: 'waiting' });
        expect(await provider.auth!.checkLogin!(key)).toEqual({ state: 'scanned' });
        expect(await provider.auth!.checkLogin!(key)).toMatchObject({ state: 'error', transient: true });
        expect(await provider.auth!.checkLogin!(key)).toEqual({ state: 'confirmed' });
        expect(bindingChangedCount).toBe(1);
        expect(calls.some(c => c.url.endsWith('/binding/confirm') && c.method === 'POST')).toBe(true);
        await provider.auth!.cancelLogin!(key);
        expect(calls.some(c => c.url.endsWith('/binding/cancel') && c.method === 'POST')).toBe(true);
    });

    it('falls back to Halo /uc/music browser confirmation for non-QR NAS providers and guests', async () => {
        let boundNow = false;
        let bindingChangedCount = 0;

        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
            items: [{ id: 'subsonic', effective: { bound: boundNow, bindingId: boundNow ? 'b-sub-1' : null } }],
        }), { status: 200, headers: { 'Content-Type': 'application/json' } })));

        const provider = createHaloOnlineProvider({
            id: 'subsonic',
            displayName: 'OpenSubsonic',
            badge: { glyph: 'S', color: '#0EA5E9' },
            order: 20,
            enabled: true,
            playbackSurface: 'audio',
            accessModel: 'ACCOUNT_ONLY_WITH_SHOWCASE',
            serverModel: 'ADMIN_MANAGED_SERVER',
            capabilities: ['AUTH', 'PLAYBACK'],
            operations: ['AUTH', 'PLAYBACK'],
            authFlows: [{ id: 'password', kind: 'PASSWORD', label: '用户名密码', multiReplicaStateless: true, requiresUpstreamServer: true, fields: ['username', 'password'] }],
            lyricFormats: ['lrc'],
            supportsGuestPreflight: false,
            effective: { canPublicRead: false, canBind: true, bound: false, canWrite: false },
        }, {
            onBindingChanged: () => { bindingChangedCount += 1; },
        });

        expect(provider.auth?.createQr).toBeUndefined();
        expect(typeof provider.auth?.openLoginPage).toBe('function');
        const key = await provider.auth!.startLogin!();
        expect(await provider.auth!.checkLogin!(key)).toEqual({ state: 'waiting' });
        boundNow = true;
        expect(await provider.auth!.checkLogin!(key)).toEqual({ state: 'confirmed' });
        expect(bindingChangedCount).toBe(1);
    });

    it('supports follow-site theme and strips personalOnly fields when publishing site defaults', () => {
        const siteOnly = sanitizeLocalFoliaConfig({
            theme: 'site',
            language: 'zh-CN',
            useCoverColorBg: true,
            staticMode: false,
            visualizerMode: 'classic',
            volume: 0.42,
            loopMode: 'one',
            unknownKey: 'drop-me',
        }, true);
        expect(siteOnly).toEqual({
            theme: 'site',
            language: 'zh-CN',
            useCoverColorBg: true,
            staticMode: false,
            visualizerMode: 'classic',
        });
    });

    it('parses Halo direct share routes (/music/r/{ref}, /music/{provider}/{kind}/{id}, /music/{section})', () => {
        expect(parseHaloMusicPathname('/music')).toEqual({ kind: 'home' });
        expect(parseHaloMusicPathname('/music/')).toEqual({ kind: 'home' });
        expect(parseHaloMusicPathname('/music/settings')).toEqual({ kind: 'section', section: 'settings' });
        expect(parseHaloMusicPathname('/music/search')).toEqual({ kind: 'section', section: 'search' });
        expect(parseHaloMusicPathname('/music/explore')).toEqual({ kind: 'section', section: 'explore' });
        expect(parseHaloMusicPathname('/music/library')).toEqual({ kind: 'section', section: 'library' });

        const pl = parseHaloMusicPathname('/music/netease/playlist/123456');
        expect(pl.kind).toBe('resource');
        if (pl.kind === 'resource') {
            expect(pl.ref).toEqual({ provider: 'netease', serverId: null, kind: 'PLAYLIST', itemId: '123456' });
            const roundTrip = parseHaloMusicPathname(`/music/r/${pl.encodedRef}`);
            expect(roundTrip).toEqual(pl);
        }

        const nasRef = encodeResourceRef({ provider: 'subsonic', serverId: 'srv-1', kind: 'TRACK', itemId: 'tr-9' });
        const nasParsed = parseHaloMusicPathname(`/music/r/${nasRef}`);
        expect(nasParsed).toEqual({
            kind: 'resource',
            encodedRef: nasRef,
            ref: { provider: 'subsonic', serverId: 'srv-1', kind: 'TRACK', itemId: 'tr-9' },
        });
        expect(parseHaloMusicPathname('/music/r/invalid!!!')).toEqual({ kind: 'home' });
    });

    it('detects owner changes, unbinds, rebinds, and epoch bumps for cross-tab revocation', () => {
        const base = {
            ownerKey: 'alice',
            generation: 1,
            providers: {
                netease: { bindingId: 'b1', authzEpoch: 1, serverId: null },
                qq: { bindingId: 'q1', authzEpoch: 2, serverId: null },
                kugou: { bindingId: null, authzEpoch: 0, serverId: null },
            },
        };
        const afterUnbindAndRebind = {
            ownerKey: 'alice',
            generation: 2,
            providers: {
                netease: { bindingId: null, authzEpoch: 1, serverId: null },
                qq: { bindingId: 'q1', authzEpoch: 3, serverId: null },
                kugou: { bindingId: 'k1', authzEpoch: 1, serverId: null },
            },
        };
        const d1 = diffRevokedProviders(base, afterUnbindAndRebind);
        expect(d1.ownerChanged).toBe(false);
        expect(Array.from(d1.revoked).sort()).toEqual(['netease', 'qq']);

        const d2 = diffRevokedProviders(base, { ownerKey: 'guest', generation: 3, providers: {} });
        expect(d2.ownerChanged).toBe(true);
        expect(Array.from(d2.revoked).sort()).toEqual(['netease', 'qq']);
    });

    it('classifies SMS / PASSWORD / QR flows and normalizes countryCode dynamically without providerId hardcoding', () => {
        const smsFlow = {
            id: 'sms',
            kind: 'SMS',
            label: '手机短信验证码',
            multiReplicaStateless: true,
            requiresUpstreamServer: false,
            fields: ['phone', 'countryCode', 'captcha'],
        };
        expect(getFlowStartFields(smsFlow)).toEqual(['phone', 'countryCode']);
        expect(getFlowConfirmFields(smsFlow)).toEqual(['captcha']);
        expect(defaultFlowFieldValues(smsFlow)).toEqual({ countryCode: '86' });
        expect(normalizeHaloAuthFieldValue('countryCode', '+86 ')).toBe('86');
        expect(normalizeHaloAuthFieldValue('countryCode', '')).toBe('86');

        const kugouSms = { ...smsFlow, fields: ['phone', 'code'] };
        expect(getFlowStartFields(kugouSms)).toEqual(['phone']);
        expect(getFlowConfirmFields(kugouSms)).toEqual(['code']);

        const ncmFlows = [
            { id: 'qr', kind: 'QR', label: '网易云 App 扫码', multiReplicaStateless: true, requiresUpstreamServer: false, fields: [] },
            smsFlow,
            { id: 'password', kind: 'PASSWORD', label: '手机号密码', multiReplicaStateless: true, requiresUpstreamServer: false, fields: ['phone', 'countryCode', 'password'] },
        ];
        expect(ncmFlows.map(f => formatCompactFlowLabel(f, ncmFlows))).toEqual(['扫码', '验证码', '密码']);
        expect(formatQrHeadline(ncmFlows[0]!, ncmFlows)).toBe('扫码登录');

        const qqFlows = [
            { id: 'wechat', kind: 'QR', label: '微信扫码（纯 HTTP 无状态）', multiReplicaStateless: true, requiresUpstreamServer: false, fields: [] },
            { id: 'ptlogin', kind: 'QR', label: '手机 QQ 网页扫码（纯 HTTP 无状态）', multiReplicaStateless: true, requiresUpstreamServer: false, fields: [] },
            { id: 'qq', kind: 'QR', label: '手机 QQ 扫码（MQTT 5.0，支持二次验证）', multiReplicaStateless: false, requiresUpstreamServer: false, fields: [] },
            { id: 'qqmusic', kind: 'QR', label: 'QQ 音乐 App 扫码（MQTT 5.0）', multiReplicaStateless: false, requiresUpstreamServer: false, fields: [] },
        ];
        expect(qqFlows.map(f => formatCompactFlowLabel(f, qqFlows))).toEqual(['微信', 'QQ 网页', '手机 QQ', 'QQ 音乐']);
        expect(formatQrHeadline(qqFlows[0]!, qqFlows)).toBe('微信扫码');

        const subFlows = [
            { id: 'password', kind: 'SERVER_FORM', label: '账号与密码（MD5 Token）', multiReplicaStateless: true, requiresUpstreamServer: true, fields: ['username', 'password'] },
            { id: 'apikey', kind: 'SERVER_FORM', label: 'OpenSubsonic API Key', multiReplicaStateless: true, requiresUpstreamServer: true, fields: ['apiKey'] },
        ];
        expect(subFlows.map(f => formatCompactFlowLabel(f, subFlows))).toEqual(['密码', 'API Key']);
    });

    it('supports submitLoginForm handoff and returns NAS conflicts without canceling a different round', async () => {
        const seen: Array<{ url: string; method: string; body?: Record<string, unknown> }> = [];
        let startCalls = 0;

        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = String(input);
            const method = init?.method ?? 'GET';
            const body = typeof init?.body === 'string' ? JSON.parse(init.body) as Record<string, unknown> : undefined;
            seen.push({ url, method, body });
            if (url.endsWith('/binding/risk-ack')) {
                return new Response(JSON.stringify({ riskToken: 'rt-one-time' }), { status: 200 });
            }
            if (url.endsWith('/binding/start')) {
                startCalls += 1;
                if (startCalls === 1) {
                    return new Response(JSON.stringify({ message: 'conflict' }), { status: 409 });
                }
                return new Response(JSON.stringify({ opId: 'op-nas-2', immediateConfirmReady: true }), { status: 200 });
            }
            if (url.endsWith('/binding/status')) {
                return new Response(JSON.stringify({ activeReservation: { opId: 'op-stale-1' } }), { status: 200 });
            }
            if (url.endsWith('/binding/cancel')) {
                return new Response(JSON.stringify({ canceled: true }), { status: 200 });
            }
            if (url.endsWith('/binding/confirm')) {
                return new Response(JSON.stringify({ bindingId: 'bind-nas-2' }), { status: 200 });
            }
            return new Response('{}', { status: 404 });
        }));

        const events: string[] = [];
        const provider = createHaloOnlineProvider({
            id: 'subsonic',
            displayName: 'OpenSubsonic',
            badge: { glyph: 'S', color: '#2563EB' },
            order: 20,
            enabled: true,
            playbackSurface: 'audio',
            accessModel: 'ACCOUNT_ONLY_WITH_SHOWCASE',
            serverModel: 'ADMIN_MANAGED_SERVER',
            capabilities: ['AUTH', 'PLAYBACK'],
            operations: ['AUTH', 'PLAYBACK'],
            authFlows: [
                { id: 'password', kind: 'SERVER_FORM', label: '账号与密码', multiReplicaStateless: true, requiresUpstreamServer: true, fields: ['username', 'password'] },
                { id: 'apikey', kind: 'SERVER_FORM', label: 'API Key', multiReplicaStateless: true, requiresUpstreamServer: true, fields: ['apiKey'] },
            ],
            lyricFormats: ['lrc'],
            supportsGuestPreflight: false,
            effective: { canPublicRead: false, canBind: true, bound: false, canWrite: false },
        }, {
            onBindingChanged: (action, pid) => { events.push(`${action}:${pid}`); },
        });

        await expect(startHaloBinding('subsonic', { flowId: 'apikey', serverId: 'srv-1' }))
            .rejects.toMatchObject({ status: 409 });
        expect(seen).toHaveLength(1);

        await provider.auth!.submitLoginForm!({
            flowId: 'apikey',
            serverId: 'srv-1',
            apiKey: 'secret-key',
        });

        expect(seen.some(s => /\/binding\/(status|cancel)$/.test(s.url))).toBe(false);
        const confirmCall = seen.find(s => s.url.endsWith('/binding/confirm'));
        expect(confirmCall?.body).toEqual({
            opId: 'op-nas-2',
            riskToken: 'rt-one-time',
            input: { apiKey: 'secret-key' },
        });
        expect(events).toEqual(['bound:subsonic']);

        // Fast-path completion handoff after in-page SMS / QR / PASSWORD confirm
        await provider.auth!.submitLoginForm!({ __haloConfirmedBindingId: 'bind-sms-9' });
        expect(events).toEqual(['bound:subsonic', 'bound:subsonic']);
    });

    it('partitions DB names & localStorage keys by owner and keeps logged-in user ownerKey when 0 providers are enabled', () => {
        enableHaloPrivacyScope(true);
        setActivePrivacyScope('guest', {});
        expect(getScopedDatabaseName('FoliaPlaylistsDB')).toBe('FoliaPlaylistsDB');
        expect(getScopedDatabaseName('FoliaSongNotesDB')).toBe('FoliaSongNotesDB');
        expect(getScopedLocalStorageKey('folia_scratchpad_entries')).toBe('folia_scratchpad_entries');
        expect(getScopedLocalStorageKey('halo_music_config_pending_v1')).toBe('halo_music_config_pending_v1');

        setActivePrivacyScope('alice@example.com', {});
        expect(getScopedDatabaseName('FoliaPlaylistsDB')).toBe('FoliaPlaylistsDB::alice%40example.com');
        expect(getScopedDatabaseName('FoliaSongNotesDB')).toBe('FoliaSongNotesDB::alice%40example.com');
        expect(getScopedLocalStorageKey('folia_scratchpad_entries')).toBe('folia_scratchpad_entries::alice%40example.com');
        expect(getScopedLocalStorageKey('folia_recent_plays')).toBe('folia_recent_plays::alice%40example.com');
        expect(getScopedLocalStorageKey('folia_search_history_v1')).toBe('folia_search_history_v1::alice%40example.com');
        expect(getScopedLocalStorageKey('folia_explore_memory')).toBe('folia_explore_memory::alice%40example.com');
        expect(getScopedLocalStorageKey('halo_music_config_pending_v1')).toBe('halo_music_config_pending_v1::alice%40example.com');
        // Unrelated setting keys stay device-level
        expect(getScopedLocalStorageKey('use_cover_color_bg')).toBe('use_cover_color_bg');

        // 0 enabled audio providers must still keep SSR ownerKey instead of collapsing to 'guest'
        expect(resolveOwnerKeyFromDescriptors([], 'alice')).toBe('alice');
        expect(resolveOwnerKeyFromDescriptors([
            { id: 'netease', enabled: false, playbackSurface: 'audio', effective: { ownerKey: 'guest' } },
        ], 'alice')).toBe('alice');
        // Explicit server-reported 'guest' on enabled audio providers overrides stale SSR ownerKey on logout
        expect(resolveOwnerKeyFromDescriptors([
            { id: 'netease', enabled: true, playbackSurface: 'audio', effective: { ownerKey: 'guest' } },
        ], 'alice')).toBe('guest');

        // Classify all three tiers cleanly
        expect(classifyCacheKeyTier('last_dual_theme')).toEqual({ tier: 'owner' });
        expect(classifyCacheKeyTier('lyric_online:qq:mid1_state')).toEqual({ tier: 'owner' });
        expect(classifyCacheKeyTier('cover_v2_online:kugou:abc')).toEqual({ tier: 'provider', providerId: 'kugou' });
        expect(classifyCacheKeyTier('online_provider_subsonic_user_home_snapshot')).toEqual({ tier: 'provider', providerId: 'subsonic' });
        expect(classifyCacheKeyTier('local_collection_cover_album:alb1')).toEqual({ tier: 'device' });
        expect(classifyCacheKeyTier('local_collection_cover_folder:dir1')).toEqual({ tier: 'device' });
        expect(classifyCacheKeyTier('local_snapshot_v1')).toEqual({ tier: 'device' });
        expect(classifyCacheKeyTier('automix_profile_local:1')).toEqual({ tier: 'device' });
    });

    it('surgically purges only the revoked provider in IndexedDB and scopes cacheRepository metrics & clearing', async () => {
        await Promise.all([
            appDatabase.api_cache.clear(),
            appDatabase.user_cache.clear(),
            appDatabase.media_cache.clear(),
            appDatabase.metadata_cache.clear(),
        ]);

        enableHaloPrivacyScope(true);
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'b-ncm', authzEpoch: 1, serverId: null },
            subsonic: { bindingId: 'b-sub', authzEpoch: 1, serverId: 'srv-1' },
        });
        await putCacheEntry('last_song', { id: 'keep-me' });
        await putCacheEntry('lyric_online:netease:s1_state', { offset: 150 });
        await putCacheEntry('lyric_online:netease:s1', { lines: ['ncm lyric'] });
        await putCacheEntry('lyric_online:subsonic:s2', { lines: ['sub lyric'] });
        await putCacheEntry('online_provider_netease_user_home_snapshot', { user: 'a' });
        await putCacheEntry('online_provider_subsonic_user_home_snapshot', { user: 'a' });
        await putCacheEntry('cover_online:netease:s1', { backend: 'opfs', mimeType: 'image/jpeg', size: 4096, updatedAt: 1 });
        await putCacheEntry('cover_local_disk1', { backend: 'opfs', mimeType: 'image/png', size: 2048, updatedAt: 1 });

        // Bob also has his own cached lyrics
        setActivePrivacyScope('bob', {
            netease: { bindingId: 'b-bob', authzEpoch: 1, serverId: null },
        });
        await putCacheEntry('lyric_online:netease:bob-track', { lines: ['bob secret'] });

        // Check Bob's prefix listing & usage NEVER include Alice's lyrics
        const bobLyricKeys = await getCacheKeysByPrefix(['lyric_']);
        expect(bobLyricKeys).toEqual(['lyric_online:netease:bob-track']);
        const bobUsage = await getBrowserCacheUsageByCategory();
        expect(bobUsage.lyrics).toBeGreaterThan(0);

        // Switch back to Alice & surgically purge ONLY netease
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'b-ncm', authzEpoch: 1, serverId: null },
            subsonic: { bindingId: 'b-sub', authzEpoch: 1, serverId: 'srv-1' },
        });
        const removed = await purgeIndexedDbCacheByPrefixes([
            buildProviderPurgePrefix('alice', 'netease'),
            buildProviderPurgePrefix('alice', '_shared'),
        ]);
        expect(removed).toBe(3); // lyric, user_home_snapshot, cover descriptor for netease
        expect(await readCacheEntry('lyric_online:netease:s1')).toBeNull();
        expect(await readCacheEntry('online_provider_netease_user_home_snapshot')).toBeNull();
        // Subsonic Tier-2, Alice Tier-1, and Tier-3 device cache ALL survived!
        expect(await readCacheEntry('lyric_online:subsonic:s2')).toEqual({ lines: ['sub lyric'] });
        expect(await readCacheEntry('online_provider_subsonic_user_home_snapshot')).toEqual({ user: 'a' });
        expect(await readCacheEntry('last_song')).toEqual({ id: 'keep-me' });
        expect(await readCacheEntry('lyric_online:netease:s1_state')).toEqual({ offset: 150 });
        expect(await readCacheEntry('cover_local_disk1')).toMatchObject({ size: 2048 });

        // Alice clears lyrics category -> Bob's lyrics remain untouched!
        await clearBrowserCacheByCategory('lyrics');
        expect(await readCacheEntry('lyric_online:subsonic:s2')).toBeNull();
        setActivePrivacyScope('bob', {
            netease: { bindingId: 'b-bob', authzEpoch: 1, serverId: null },
        });
        expect(await readCacheEntry('lyric_online:netease:bob-track')).toEqual({ lines: ['bob secret'] });

        // Bob removes by prefix -> only removes Bob's matching key
        await removeCacheEntriesByPrefix(['lyric_online:netease:']);
        expect(await readCacheEntry('lyric_online:netease:bob-track')).toBeNull();

        // Owner ephemeral purge wipes Alice's remaining Tier-2 (subsonic snapshot) while keeping Tier-1 last_song
        await purgeOwnerEphemeralIndexedDbCache('alice');
        setActivePrivacyScope('alice', {
            netease: { bindingId: 'b-ncm', authzEpoch: 1, serverId: null },
            subsonic: { bindingId: 'b-sub', authzEpoch: 1, serverId: 'srv-1' },
        });
        expect(await readCacheEntry('online_provider_subsonic_user_home_snapshot')).toBeNull();
        expect(await readCacheEntry('last_song')).toEqual({ id: 'keep-me' });
    });

    it('computes deterministic FNV-1a 32-bit note shards (0..3) matching Java byte-for-byte', () => {
        const refFnvShard = (key: string): number => {
            const bytes = Buffer.from(key, 'utf8');
            let h = 0x811c9dc5;
            for (const b of bytes) {
                h ^= b;
                h = Math.imul(h, 0x01000193);
            }
            return h & 3;
        };
        const samples = [
            'online:netease:186016',
            'online:subsonic:dir/周杰伦-晴天.flac',
            'online:qq:0039MnYb0qxYhV',
            'online:kugou:ABC123456',
            'online:fnmusic:🎵-track-99',
            '',
        ];
        const seen = new Set<number>();
        for (const key of samples) {
            const shard = noteShardForKey(key);
            expect([0, 1, 2, 3]).toContain(shard);
            expect(shard).toBe(refFnvShard(key));
            expect(noteShardForKey(key)).toBe(shard);
            seen.add(shard);
        }
        // Sanity check known ASCII FNV-1a vectors
        expect(noteShardForKey('')).toBe(0x811c9dc5 & 3); // 1
        expect(seen.size).toBeGreaterThanOrEqual(2);
    });

    it('serializes haloLibrarySync tracks cleanly: excludes local:*, preserves local on merge, strips ticket cover URLs, canonicalizes favorites', () => {
        // Cover URL sanitizer
        expect(sanitizeCoverUrlForCloud('/music/v1/media/abc123?ticket=expiring-tok')).toBeNull();
        expect(sanitizeCoverUrlForCloud('https://blog.test/music/v1/media/abc123?w=300&ticket=t1')).toBeNull();
        expect(sanitizeCoverUrlForCloud('blob:https://blog.test/uuid')).toBeNull();
        expect(sanitizeCoverUrlForCloud('data:image/png;base64,AAA')).toBeNull();
        expect(sanitizeCoverUrlForCloud('https://p2.music.126.net/cover.jpg')).toBe('https://p2.music.126.net/cover.jpg');

        // Canonical favorites ID
        expect(canonicalCloudPlaylistId({ id: 'folia_playlist_123_abc', isFavorite: true })).toBe('favorites');
        expect(canonicalCloudPlaylistId({ id: 'folia_playlist_456_def', isFavorite: false })).toBe('folia_playlist_456_def');
        expect(canonicalCloudPlaylistId({ id: 'folia_playlist_789_ghi' })).toBe('folia_playlist_789_ghi');

        const localSong = {
            id: 'loc-1',
            name: 'Local FLAC',
            artists: [{ id: 0, name: 'Indie' }],
            album: { id: 0, name: 'Disk Album' },
            durationMs: 240000,
            isLocal: true,
            localRef: { songId: 'loc-1' },
            sourceRef: { kind: 'local', mediaId: 'loc-1' },
        } as SongResult;
        const nasSong: SongResult = {
            id: 'nas-42',
            name: 'NAS Track',
            artists: [{ id: 'ar-1', name: 'Artist' }],
            album: { id: 'al-1', name: 'NAS Album', coverUrl: '/music/v1/media/cov42?ticket=temp-123' },
            durationMs: 185000,
            sourceRef: {
                kind: 'online',
                providerId: 'subsonic',
                mediaId: 'nas-42',
                providerData: {
                    serverId: 'srv-1',
                    coverRef: 'cover-ref-token',
                    customOpaque: 'v1',
                },
            },
        };
        const pubSong: SongResult = {
            id: 'pub-9',
            name: 'Public Track',
            artists: [{ id: 'ar-2', name: 'Singer' }],
            album: { id: 'al-2', name: 'Pop', coverUrl: 'https://cdn.example.com/9.jpg' },
            durationMs: 210000,
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'pub-9' },
        };

        expect(serializeSongToLibraryTrack('local:loc-1', localSong)).toBeNull();
        const nasTrack = serializeSongToLibraryTrack('online:subsonic:nas-42', nasSong);
        expect(nasTrack).not.toBeNull();
        expect(nasTrack?.coverUrl).toBeNull();
        expect(nasTrack?.coverRef).toBe('cover-ref-token');
        expect(nasTrack?.opaqueIds).toEqual({ customOpaque: 'v1' });
        expect(decodeResourceRef(nasTrack!.encodedRef)).toEqual({
            provider: 'subsonic',
            serverId: 'srv-1',
            kind: 'TRACK',
            itemId: 'nas-42',
        });

        const existingRows = [
            { playlistId: 'pl-1', key: 'local:loc-1', pos: 1000, addedAt: 1, localSongId: 'loc-1', song: localSong },
            { playlistId: 'pl-1', key: 'online:subsonic:nas-42', pos: 2000, addedAt: 2, song: nasSong },
            { playlistId: 'pl-1', key: 'online:netease:pub-9', pos: 3000, addedAt: 3, song: pubSong },
        ];
        const uploaded = serializePlaylistEntriesForCloud(existingRows);
        expect(uploaded.map(e => e.key)).toEqual(['online:subsonic:nas-42', 'online:netease:pub-9']);
        expect(uploaded[0]?.track.coverUrl).toBeNull();
        expect(uploaded[1]?.track.coverUrl).toBe('https://cdn.example.com/9.jpg');

        // Remote Device B removed `pub-9` and only has `nas-42` -> Device A preserves `local:loc-1`!
        const merged = mergeRemotePlaylistEntriesWithLocal(existingRows, [uploaded[0]!]);
        expect(merged.map(e => e.key)).toEqual(['local:loc-1', 'online:subsonic:nas-42']);

        // Scratchpad merge preserves local:*
        const scratchExisting = [
            { key: 'local:loc-1', song: localSong, addedAt: 10 },
            { key: 'online:netease:pub-9', song: pubSong, addedAt: 20 },
        ];
        const scratchCloud = serializeScratchpadEntriesForCloud(scratchExisting);
        expect(scratchCloud.map(e => e.key)).toEqual(['online:netease:pub-9']);
        const scratchMerged = mergeRemoteScratchpadWithLocal(scratchExisting, []);
        expect(scratchMerged.map(e => e.key)).toEqual(['local:loc-1']);

        // Notes shard serialization excludes local:*
        const shard = noteShardForKey('online:netease:pub-9');
        const serializedNotes = serializeNotesShardForCloud(
            shard,
            [
                { key: 'local:loc-1', song: localSong, tags: ['flac'], tagAddedAt: { flac: 1 }, commentCount: 0, timedCount: 0, updatedAt: 1 },
                { key: 'online:netease:pub-9', song: pubSong, tags: ['chill'], tagAddedAt: { chill: 2 }, commentCount: 1, timedCount: 1, updatedAt: 2 },
            ],
            [{ id: 'c1', songKey: 'online:netease:pub-9', text: 'Great chorus', at: 42.5, createdAt: 2 }],
        );
        expect(serializedNotes).toHaveLength(1);
        expect(serializedNotes[0]?.key).toBe('online:netease:pub-9');
        expect(serializedNotes[0]?.comments[0]?.at).toBe(42.5);
    });

    it('performs initial upload when cloud manifestRevision is 0 and recovers cleanly from HTTP 409 conflict', async () => {
        resetHaloLibrarySyncForTests();
        const mem = new MemoryStorage();
        vi.stubGlobal('localStorage', mem);
        vi.stubGlobal('window', {
            localStorage: mem,
            addEventListener: () => {},
            setTimeout,
            clearTimeout,
        });

        enableHaloPrivacyScope(true);
        await resetOwnerDatabases('sync-user');
        useScratchpadStore.setState({ entries: [] });

        const localSong = {
            id: 'disk-7',
            name: 'Disk Only',
            artists: [{ id: 0, name: 'Local' }],
            album: { id: 0, name: 'Disk' },
            durationMs: 120000,
            isLocal: true,
            localRef: { songId: 'disk-7' },
            sourceRef: { kind: 'local', mediaId: 'disk-7' },
        } as SongResult;
        const onlineSong: SongResult = {
            id: 'trk-100',
            name: 'Cloud Song',
            artists: [{ id: 'a1', name: 'Singer' }],
            album: { id: 'al1', name: 'Alb', coverUrl: '/music/v1/media/x?ticket=secret' },
            durationMs: 190000,
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'trk-100' },
        };
        const remoteWinnerSong: SongResult = {
            id: 'trk-200',
            name: 'Remote Winner',
            artists: [{ id: 'a2', name: 'Other' }],
            album: { id: 'al2', name: 'Alb2', coverUrl: 'https://cdn.example.com/200.jpg' },
            durationMs: 205000,
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'trk-200' },
        };

        await appDatabase.local_music.put({
            id: 'disk-7',
            title: 'Disk Only',
            fileName: 'disk-7.flac',
            titleOrigin: 'import',
            importedMetadata: { title: 'Disk Only', artistNames: ['Local'], albumName: 'Disk' },
            duration: 120000,
        } as any);
        await writeFoliaPlaylists(async write => {
            const fav = (await readPlaylistRows()).find(r => r.isFavorite)!;
            await appendEntryRows(write, fav, [
                { key: 'local:disk-7', song: localSong, addedAt: 10 },
                { key: 'online:netease:trk-100', song: onlineSong, addedAt: 20 },
            ]);
        });

        const calls: Array<{ method: string; url: string; body?: any }> = [];
        let manifestRev = 0;
        let favRev = 0;
        let forceFavConflict = false;

        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = String(input);
            const method = (init?.method ?? 'GET').toUpperCase();
            const body = typeof init?.body === 'string' ? JSON.parse(init.body) : undefined;
            calls.push({ method, url, body });

            if (url.endsWith('/library/status/me')) {
                return new Response(JSON.stringify({
                    enabled: true,
                    allowed: true,
                    audience: 'AUTHENTICATED',
                    maxPlaylists: 50,
                    maxTracksPerPlaylist: 1000,
                    maxBytes: 1024 * 1024,
                    usedBytes: 512,
                    playlistCount: favRev > 0 ? 1 : 0,
                    manifestRevision: manifestRev,
                    scratchpadRevision: 0,
                    notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
                }), { status: 200 });
            }
            if (url.endsWith('/library/playlists/favorites/doc') && method === 'PUT') {
                if (forceFavConflict) {
                    forceFavConflict = false;
                    favRev = 5;
                    manifestRev += 1;
                    return new Response(JSON.stringify({ error: 'conflict' }), { status: 409 });
                }
                favRev += 1;
                manifestRev += 1;
                return new Response(JSON.stringify({
                    id: 'favorites',
                    revision: favRev,
                    name: body.name,
                    isFavorite: true,
                    rank: body.rank,
                    updatedAt: body.updatedAt,
                    origin: null,
                    entries: body.entries,
                }), { status: 200 });
            }
            if (url.endsWith('/library/playlists/favorites/doc') && method === 'GET') {
                const winnerTrack = serializeSongToLibraryTrack('online:netease:trk-200', remoteWinnerSong)!;
                return new Response(JSON.stringify({
                    id: 'favorites',
                    revision: 5,
                    name: 'Liked Songs',
                    isFavorite: true,
                    rank: -1,
                    updatedAt: 999,
                    origin: null,
                    entries: [{ key: 'online:netease:trk-200', pos: 1000, addedAt: 999, track: winnerTrack }],
                }), { status: 200 });
            }
            if (url.endsWith('/library/manifest/doc') && method === 'GET') {
                return new Response(JSON.stringify({
                    revision: manifestRev, playlists: [{ id: 'favorites', isFavorite: true, revision: favRev }], tags: [],
                }));
            }
            if (url.endsWith('/library/manifest/doc') && method === 'PUT') {
                manifestRev += 1;
                return new Response(JSON.stringify({
                    revision: manifestRev,
                    updatedAt: new Date().toISOString(),
                    playlists: body.playlists,
                    tags: body.tags,
                    scratchpadRevision: 0,
                    notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
                    usedBytes: 1024,
                }), { status: 200 });
            }
            if (url.endsWith('/library/scratchpad/doc') && method === 'PUT') {
                return new Response(JSON.stringify({ revision: 1, updatedAt: Date.now(), entries: [] }), { status: 200 });
            }
            if (/\/library\/notes\/[0-3]\/doc$/.test(url) && method === 'PUT') {
                return new Response(JSON.stringify({ shard: 0, revision: 1, updatedAt: Date.now(), songs: [] }), { status: 200 });
            }
            return new Response('{}', { status: 404 });
        }));

        // 1. Initial upload when cloud manifestRevision === 0
        await initHaloLibrarySyncDriver();
        const favPut = calls.find(c => c.method === 'PUT' && c.url.endsWith('/library/playlists/favorites/doc'));
        expect(favPut).toBeDefined();
        expect(favPut?.body.expectedRevision).toBe(0);
        expect(favPut?.body.isFavorite).toBe(true);
        // Only online song uploaded; local:disk-7 excluded and ticket cover stripped!
        expect(favPut?.body.entries.map((e: any) => e.key)).toEqual(['online:netease:trk-100']);
        expect(favPut?.body.entries[0].track.coverUrl).toBeNull();

        // 2. A real PUT conflict keeps local edits until the user merges both copies.
        await writeFoliaPlaylists(async write => {
            const fav = (await readPlaylistRows()).find(r => r.isFavorite)!;
            await appendEntryRows(write, fav, [
                {
                    key: 'online:netease:trk-101',
                    song: { ...onlineSong, id: 'trk-101', sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'trk-101' } },
                    addedAt: 30,
                },
            ]);
        });
        forceFavConflict = true;
        await triggerHaloLibrarySyncNow();
        expect(getHaloLibrarySyncSnapshot().status).toBe('conflict');
        expect(getHaloLibrarySyncSnapshot().message).toContain('分别保留');
        await resolveHaloLibraryConflict();
        expect(getHaloLibrarySyncSnapshot().status).toBe('synced');

        const favAfter = (await readPlaylistRows()).find(r => r.isFavorite)!;
        const rowsAfter = await readEntryRows(favAfter.id);
        expect(rowsAfter.map(r => r.key).sort()).toEqual([
            'local:disk-7', 'online:netease:trk-100', 'online:netease:trk-101', 'online:netease:trk-200',
        ]);
        const merged = calls.filter(c => c.method === 'PUT' && c.url.endsWith('/playlists/favorites/doc')).at(-1)!.body;
        expect(merged.expectedRevision).toBe(5);
        expect(merged.entries.map((e: { key: string }) => e.key)).toEqual([
            'online:netease:trk-100', 'online:netease:trk-101', 'online:netease:trk-200',
        ]);
        await appDatabase.local_music.delete('disk-7');
        await foliaPlaylistsDatabase.delete();
        await songNotesDatabase().delete();
        resetHaloLibrarySyncForTests();
    });

    it('keeps mini-player & entry.ts scope tags consistent when disabled or non-audio providers exist', () => {
        const descriptors = [
            { id: 'kugou', enabled: false, playbackSurface: 'audio', effective: { ownerKey: 'alice', bindingId: 'k1', authzEpoch: 9, serverId: null } },
            { id: 'bilibili', enabled: true, playbackSurface: 'embed', effective: { ownerKey: 'alice', bindingId: 'bv1', authzEpoch: 1, serverId: null } },
            { id: 'subsonic', enabled: true, playbackSurface: 'audio', effective: { ownerKey: 'alice', bindingId: 's1', authzEpoch: 2, serverId: 'srv-1' } },
            { id: 'netease', enabled: true, playbackSurface: 'audio', effective: { ownerKey: 'alice', bindingId: 'n1', authzEpoch: 1, serverId: null } },
        ];
        const withDisabledRemoved = descriptors.filter(d => d.enabled && d.playbackSurface === 'audio');
        const tagWithAll = buildScopeTagFromDescriptors(descriptors);
        const tagActiveOnly = buildScopeTagFromDescriptors(withDisabledRemoved);
        expect(tagWithAll).toBe(tagActiveOnly);

        // Mirrors frontstage/mini-player/foliaPlayer.ts `computeScopeTag` algorithm
        const miniTag = (() => {
            const active = descriptors
                .filter(p => p.enabled !== false && (!p.playbackSurface || p.playbackSurface === 'audio'))
                .slice()
                .sort((a, b) => (a.id < b.id ? -1 : (a.id > b.id ? 1 : 0)));
            const owner = active.find(p => p.effective?.ownerKey && p.effective.ownerKey !== 'guest')?.effective?.ownerKey ?? 'guest';
            const parts = active.map(p => `${p.id}=${p.effective?.bindingId ?? '-'}:${p.effective?.authzEpoch ?? 0}:${p.effective?.serverId ?? '-'}`);
            return `${encodeURIComponent(owner)}__${encodeURIComponent(parts.join('|') || 'none')}`;
        })();
        expect(miniTag).toBe(tagWithAll);
    });

    it('preserves per-track providerId and distinguishes denied Web reads from a binding that needs renewal', async () => {
        const desc: HaloProviderDescriptorDto = {
            id: 'netease',
            displayName: 'NetEase',
            badge: { glyph: 'N', color: '#E60026' },
            order: 10,
            enabled: true,
            playbackSurface: 'audio',
            accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
            serverModel: 'FIXED_UPSTREAM',
            capabilities: ['CATALOG', 'PLAYBACK', 'EXPLORE'],
            operations: ['PLAYLIST_DETAIL', 'PLAYLIST_TRACKS', 'PLAYBACK', 'EXPLORE_HOME'],
            authFlows: [],
            lyricFormats: ['lrc'],
            supportsGuestPreflight: true,
            effective: { canPublicRead: true, canBind: true, bound: true, canWrite: false },
        };
        const provider = createHaloOnlineProvider(desc);

        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = String(input);
            if (url.includes('/catalog/')) {
                return new Response(JSON.stringify({
                    total: 6,
                    hasMore: true,
                    nextOffset: 3,
                    tracks: [
                        { ref: { provider: 'subsonic', serverId: 'srv-1', kind: 'TRACK', itemId: 'nas-9' }, title: 'Cross Track' },
                        { ref: { provider: 'netease', serverId: null, kind: 'TRACK', itemId: 'ncm-1' }, title: 'Native Track' },
                    ],
                }), { status: 200 });
            }
            if (url.includes('expired')) {
                return new Response(JSON.stringify({ message: 'Expired' }), { status: 410 });
            }
            return new Response(JSON.stringify({ message: 'Rebind required' }), { status: 401 });
        }));

        const page = await provider.catalog!.getPlaylistTracks!('pl-1', 50, 0);
        expect(page.items[0]?.sourceRef).toMatchObject({ kind: 'online', providerId: 'subsonic', mediaId: 'nas-9' });
        expect(page.items[1]?.sourceRef).toMatchObject({ kind: 'online', providerId: 'netease', mediaId: 'ncm-1' });
        expect(page.nextOffset).toBe(3);

        const testTrack: SongResult = {
            id: 'auth-song',
            name: 'x',
            artists: [],
            album: { id: 'a', name: '' },
            durationMs: 0,
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'auth-song' },
        };
        await expect(provider.playback!.getAudioSource(testTrack, 'high')).rejects.toMatchObject({
            name: 'OnlineProviderError',
            code: 'auth-required',
        });
        try {
            await provider.playback!.getAudioSource(testTrack, 'high');
        } catch (err) {
            expect(err).toBeInstanceOf(OnlineProviderError);
        }
        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ message: 'Gone' }), { status: 410 })));
        await expect(provider.playback!.getAudioSource(testTrack, 'high')).rejects.toMatchObject({
            name: 'OnlineProviderError',
            code: 'unavailable',
            httpStatus: 410,
        });
        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
            error: 'forbidden', message: 'Public read denied by provider policy',
        }), { status: 403 })));
        await expect(provider.playback!.getAudioSource(testTrack, 'high')).rejects.toMatchObject({ code: 'unavailable', httpStatus: 403 });
        await expect(provider.catalog!.getPlaylistDetail!('pl-1')).rejects.toMatchObject({ code: 'unavailable', httpStatus: 403 });
        await expect(provider.catalog!.getPlaylistTracks!('pl-1', 50, 0)).rejects.toMatchObject({ code: 'unavailable', httpStatus: 403 });
        await expect(provider.explore!.getFeed()).rejects.toMatchObject({ code: 'unavailable', httpStatus: 403 });
        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
            error: 'rebind_required', message: 'Account requires rebind',
        }), { status: 403 })));
        await expect(provider.playback!.getAudioSource(testTrack, 'high')).rejects.toMatchObject({ code: 'auth-required' });

        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
            status: 'TRIAL', url: 'https://fsandroid.kugou.com/preview.mp3', actualQuality: 'standard',
            trial: { originStartMs: 12000, originEndMs: 72000, durationMs: 60000 },
        }), { status: 200 })));
        await expect(provider.playback!.getAudioSource(testTrack, 'standard')).resolves.toMatchObject({
            preview: true, clipStartMs: 12000, clipDurationMs: 60000,
        });
    });

    it('keeps search result permissions and reports upstream search errors', async () => {
        const provider = createHaloOnlineProvider({
            id: 'netease',
            displayName: 'NetEase',
            badge: { glyph: 'N', color: '#E60026' },
            order: 10,
            enabled: true,
            playbackSurface: 'audio',
            accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
            serverModel: 'FIXED_UPSTREAM',
            capabilities: ['SEARCH'],
            operations: ['SEARCH_TRACKS'],
            authFlows: [],
            lyricFormats: [],
            supportsGuestPreflight: true,
            effective: { canPublicRead: true, canBind: false, bound: false, canWrite: false },
        });
        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
            tracks: { total: 1, items: [{
                ref: { provider: 'netease', kind: 'TRACK', itemId: '186016' },
                title: '晴天',
                availabilityHint: 'VIP_OR_PAID',
            }] },
        }), { status: 200 })));
        const result = await provider.search!.searchSongs('晴天', 5, 0);
        expect(result.items[0]).toMatchObject({ name: '晴天', fee: 1 });
        vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({
            error: 'protocol_error', message: '网易云搜索返回异常 (50000005)',
        }), { status: 502 })));
        await expect(provider.search!.searchSongs('晴天', 5, 0)).rejects.toMatchObject({
            name: 'OnlineProviderError', code: 'network', message: '网易云搜索返回异常 (50000005)',
        });
    });

    it('uses the server search cursor for each search kind and falls back on older responses', async () => {
        const provider = createHaloOnlineProvider(publicSourceDescriptor('qq'));
        const fetchSearch = vi.fn(async (input: RequestInfo | URL) => {
            const params = new URL(String(input), 'https://halo.test').searchParams;
            const kind = params.get('scope')!;
            const fields: Record<string, string> = { TRACK: 'tracks', ALBUM: 'albums', PLAYLIST: 'playlists' };
            const field = fields[kind]!;
            const offset = Number(params.get('offset'));
            return new Response(JSON.stringify({ [field]: {
                items: [{ ref: { provider: 'qq', kind, itemId: String(offset) }, title: '晴天' }],
                offset, limit: 20, total: 45, hasMore: true,
                ...(offset === 0 ? { nextOffset: 20 } : {}),
            } }));
        });
        vi.stubGlobal('fetch', fetchSearch);

        for (const search of [provider.search!.searchSongs, provider.search!.searchAlbums!, provider.search!.searchPlaylists!]) {
            const first = await search('晴天', 20, 0);
            expect(first).toMatchObject({ total: 45, hasMore: true, nextOffset: 20 });
            expect(await search('晴天', 20, first.nextOffset)).toMatchObject({ nextOffset: 21 });
        }
        expect(fetchSearch.mock.calls.map(([url]) => new URL(String(url), 'https://halo.test').searchParams.get('offset')))
            .toEqual(['0', '20', '0', '20', '0', '20']);
    });

    it('keeps in-flight QQ pagination when recording the active search in history', async () => {
        vi.stubGlobal('document', { getElementById: (id: string) => id === 'halo-music-config' ? { textContent: '{}' } : null });
        const unregister = registerTestHaloSources([publicSourceDescriptor('qq')]);
        const originalSearch = useSearchNavigationStore.getState();
        const fetchSearch = vi.fn(async (input: RequestInfo | URL) => {
            const offset = Number(new URL(String(input), 'https://halo.test').searchParams.get('offset'));
            const items = offset === 20 ? [] : [{ ref: { provider: 'qq', kind: 'TRACK', itemId: String(offset) }, title: '晴天' }];
            return new Response(JSON.stringify({ tracks: { items, total: 45, hasMore: offset < 40, nextOffset: offset + 20 } }));
        });
        vi.stubGlobal('fetch', fetchSearch);
        try {
            const deps = { localSongs: [], t: (key: string) => key };
            await expect(originalSearch.submitSearch({ query: '晴天', sourceTab: 'qq', kind: 'song', deps })).resolves.toBe(true);
            const pending = originalSearch.loadMoreSearchResults({ deps });
            originalSearch.restoreSearch({ query: '晴天', sourceTab: 'qq', kind: 'song' }, true);
            await pending;
            expect(useSearchNavigationStore.getState()).toMatchObject({ offset: 40, hasMore: true });
            await originalSearch.loadMoreSearchResults({ deps });
            const result = useSearchNavigationStore.getState();
            expect(result.searchResults?.map(track => track.id)).toEqual(['0', '40']);
            expect(result.hasMore).toBe(false);
            expect(fetchSearch.mock.calls.map(([url]) => new URL(String(url), 'https://halo.test').searchParams.get('offset')))
                .toEqual(['0', '20', '40']);
        } finally {
            useSearchNavigationStore.setState(originalSearch, true);
            unregister();
        }
    });

    it('lists every effective public search source while respecting disabled, denied and private sources', async () => {
        vi.stubGlobal('localStorage', new MemoryStorage());
        vi.stubGlobal('document', { getElementById: (id: string) => id === 'halo-music-config' ? { textContent: '{}' } : null });
        const { resolveSearchSources } = await import('../../../src/components/app/search/searchSources');
        const netease = publicSourceDescriptor('netease');
        const qq = publicSourceDescriptor('qq');
        const kugou = publicSourceDescriptor('kugou');
        const descriptors = [netease, qq, kugou,
            { ...publicSourceDescriptor('private'), accessModel: 'ACCOUNT_ONLY' },
            { ...publicSourceDescriptor('subsonic'), accessModel: 'ACCOUNT_ONLY_WITH_SHOWCASE' },
            { ...publicSourceDescriptor('disabled'), enabled: false },
            { ...publicSourceDescriptor('blocked'), effective: { ...qq.effective, canPublicRead: false } },
        ];
        const unregister = registerTestHaloSources(descriptors);
        const previousStates = getSourceStates();
        const sources = (activeProviderId: string) => resolveSearchSources({
            providers: omni.getProviderSummaries().filter(provider => descriptors.some(desc => desc.id === provider.providerId)),
            activeProviderId,
            hasLocalSongs: false,
            navidromeReady: false,
            canSearch: id => omni.getProviderSearchKinds(id).length > 0,
        });
        try {
            expect(new Set(sources('netease'))).toEqual(new Set(['netease', 'qq', 'kugou']));
            expect(sources('qq')[0]).toBe('qq');
            expect(sources('subsonic')).not.toContain('subsonic');
            expect(resolveSearchSource('explore', 'subsonic')).toBe('netease');
            setSourceStates({ ...previousStates, qq: 'disabled', kugou: 'matching' });
            expect(sources('qq')).toEqual(['netease']);
            expect(resolveSearchSource('qq', 'qq')).toBe('netease');
        } finally {
            setSourceStates(previousStates);
            unregister();
        }
    });

    it('does not open guest search outside the site audience or offer arbitrary Showcase reads', () => {
        const qq = publicSourceDescriptor('qq');
        vi.stubGlobal('document', { getElementById: (id: string) => id === 'halo-music-config' ? {
            textContent: JSON.stringify({ publicSearchAudience: 'AUTHENTICATED', authenticated: true }),
        } : null });

        const guest = createHaloOnlineProvider(qq);
        expect(guest.search).toBeUndefined();
        expect(guest.explore?.getFeed).toBeTypeOf('function');
        expect(guest.auth).toBeDefined();
        expect(guest.mutations).toBeUndefined();

        const showcase = createHaloOnlineProvider({ ...qq, id: 'subsonic', accessModel: 'ACCOUNT_ONLY_WITH_SHOWCASE' });
        expect(showcase.search).toBeUndefined();
        expect(showcase.explore).toBeUndefined();

        const personal = createHaloOnlineProvider({ ...qq, id: 'fnmusic', accessModel: 'ACCOUNT_ONLY', effective: {
            ownerKey: 'alice', canPublicRead: false, canBind: true, bound: true, canWrite: true, serverId: 'nas-1',
        } });
        expect(personal.search?.searchSongs).toBeTypeOf('function');
        expect(personal.library?.getUserPlaylists).toBeTypeOf('function');
        expect(personal.mutations?.likeSong).toBeTypeOf('function');
        expect(personal.explore).toBeUndefined();
    });

    it('advances past a page whose upstream rows are all hidden', async () => {
        const fetchPage = vi.fn(async (offset: number) => offset === 2
            ? { items: [], hasMore: true, nextOffset: 4 }
            : { items: ['last'], hasMore: false, nextOffset: 5 });
        await expect(syncRemainingCollectionPages({
            initialItems: ['first'],
            startOffset: 2,
            upstreamTotal: 5,
            fetchPage,
            getKey: item => item,
            isCancelled: () => false,
            onPage: () => {},
            wait: async () => {},
        })).resolves.toMatchObject({ items: ['first', 'last'], offset: 5, whole: true });
        expect(fetchPage.mock.calls).toEqual([[2], [4]]);
    });

    it('resolves smart first-visit homepage landing without blocking on login wall or overriding manual choices', () => {
        // First visit with featured playlists -> 'featured'
        expect(resolveSmartLandingTarget({
            hadStoredTab: false, userPickedInSession: false, currentTab: 'playlist',
            hasFeatured: true, hasBoundProvider: false, activeSupportsExplore: true,
        })).toBe('featured');
        // First visit without featured, unbound, EXPLORE supported -> 'explore'
        expect(resolveSmartLandingTarget({
            hadStoredTab: false, userPickedInSession: false, currentTab: 'playlist',
            hasFeatured: false, hasBoundProvider: false, activeSupportsExplore: true,
        })).toBe('explore');
        // Returning unbound visitor stuck on 'playlist' login wall -> 'explore'
        expect(resolveSmartLandingTarget({
            hadStoredTab: true, userPickedInSession: false, currentTab: 'playlist',
            hasFeatured: false, hasBoundProvider: false, activeSupportsExplore: true,
        })).toBe('explore');
        // Returning unbound visitor on 'local' stays on 'local'
        expect(resolveSmartLandingTarget({
            hadStoredTab: true, userPickedInSession: false, currentTab: 'local',
            hasFeatured: true, hasBoundProvider: false, activeSupportsExplore: true,
        })).toBe('keep');
        // Returning bound visitor on 'playlist' stays on 'playlist'
        expect(resolveSmartLandingTarget({
            hadStoredTab: true, userPickedInSession: false, currentTab: 'playlist',
            hasFeatured: true, hasBoundProvider: true, activeSupportsExplore: true,
        })).toBe('keep');
        // Manual pick in current session is never overridden
        expect(resolveSmartLandingTarget({
            hadStoredTab: false, userPickedInSession: true, currentTab: 'playlist',
            hasFeatured: true, hasBoundProvider: false, activeSupportsExplore: true,
        })).toBe('keep');
    });

    it('imports guest stash into logged-in owner account with deduplication and wipes owner::guest', async () => {
        const mem = new MemoryStorage();
        vi.stubGlobal('localStorage', mem);
        vi.stubGlobal('window', { localStorage: mem });
        enableHaloPrivacyScope(true);

        // Seed guest stash
        await resetOwnerDatabases('guest');

        const demoSong: SongResult = {
            id: 'g-1',
            name: 'Guest Gem',
            artists: [{ id: 'a', name: 'Indie' }],
            album: { id: 'al', name: 'EP' },
            durationMs: 180000,
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'g-1' },
        };
        await writeFoliaPlaylists(async write => {
            const fav = (await readPlaylistRows()).find(r => r.isFavorite)!;
            await appendEntryRows(write, fav, [{ key: 'online:netease:g-1', song: demoSong, addedAt: 1 }]);
            await createPlaylistRows(write, {
                id: 'guest-pl-1',
                name: 'Late Night',
                createdAt: 1,
                updatedAt: 2,
                entries: [{ key: 'online:netease:g-1', song: demoSong, addedAt: 2 }],
            });
        });
        await addSongTag(demoSong, 'night', 5);
        await addSongComment(demoSong, { text: 'great intro', at: 12 }, 6);
        mem.setItem('folia_scratchpad_entries', JSON.stringify({
            version: 1,
            entries: [{ key: 'online:netease:g-1', song: demoSong, addedAt: 7 }],
        }));

        // Switch to logged-in user `carol`
        await resetOwnerDatabases('carol');
        useScratchpadStore.setState({ entries: [] });

        const found = await inspectGuestStash();
        expect(found).toEqual({
            playlistCount: 1,
            favoriteEntriesCount: 1,
            songNotesCount: 1,
            scratchpadCount: 1,
            totalItems: 4,
        });

        expect(await importGuestStashIntoCurrentOwner()).toBe(true);

        // Guest stash is completely wiped!
        expect(await inspectGuestStash()).toBeNull();
        expect(mem.getItem('folia_scratchpad_entries')).toBeNull();

        // Carol received favorite, custom playlist, note + tag, and scratchpad entry
        const carolPlaylists = await readPlaylistRows();
        expect(carolPlaylists.some(p => p.name === 'Late Night')).toBe(true);
        const carolFav = carolPlaylists.find(p => p.isFavorite)!;
        expect((await readEntryRows(carolFav.id)).map(e => e.key)).toEqual(['online:netease:g-1']);
        expect(await songNotesDatabase().songs.count()).toBe(1);
        expect(await songNotesDatabase().comments.count()).toBe(1);
        expect(useScratchpadStore.getState().entries.map(e => e.key)).toEqual(['online:netease:g-1']);

        await foliaPlaylistsDatabase.delete();
        await songNotesDatabase().delete();
    });

    it('preserves unsynced local edits on 409 quota_exceeded and keeps dirty queue for retry', async () => {
        resetHaloLibrarySyncForTests();
        useScratchpadStore.setState({ entries: [] });
        const mem = new MemoryStorage();
        vi.stubGlobal('localStorage', mem);
        vi.stubGlobal('window', { localStorage: mem, addEventListener: () => {}, setTimeout, clearTimeout });

        enableHaloPrivacyScope(true);
        await resetOwnerDatabases('quota-user');

        const onlineSong: SongResult = {
            id: 'trk-q1',
            name: 'Over Quota Song',
            artists: [{ id: 'a1', name: 'Singer' }],
            album: { id: 'al1', name: 'Alb', coverUrl: 'https://cdn.example.com/q1.jpg' },
            durationMs: 180000,
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'trk-q1' },
        };
        await writeFoliaPlaylists(async write => {
            const fav = (await readPlaylistRows()).find(r => r.isFavorite)!;
            await appendEntryRows(write, fav, [{ key: 'online:netease:trk-q1', song: onlineSong, addedAt: 10 }]);
        });

        let returnQuotaExceeded = true;
        let favGetCalls = 0;
        let favPutCalls = 0;
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = String(input);
            const method = (init?.method ?? 'GET').toUpperCase();
            if (url.endsWith('/library/status/me')) {
                return new Response(JSON.stringify({
                    enabled: true, allowed: true, audience: 'AUTHENTICATED',
                    maxPlaylists: 50, maxTracksPerPlaylist: 500, maxBytes: 1024,
                    usedBytes: 0, playlistCount: 0, manifestRevision: 1,
                    scratchpadRevision: 0, notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
                }), { status: 200 });
            }
            if (url.endsWith('/library/manifest/doc') && method === 'GET') {
                return new Response(JSON.stringify({
                    revision: 1, updatedAt: 1, playlists: [], tags: [],
                    scratchpadRevision: 0, notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 }, usedBytes: 64,
                }), { status: 200 });
            }
            if (url.endsWith('/library/playlists/favorites/doc') && method === 'PUT') {
                favPutCalls += 1;
                if (returnQuotaExceeded) {
                    return new Response(JSON.stringify({ error: 'quota_exceeded', message: '资料库超限' }), { status: 409 });
                }
                return new Response(JSON.stringify({
                    id: 'favorites', revision: 1, name: '我喜欢的音乐', isFavorite: true,
                    rank: -1, updatedAt: 10, origin: null, entries: [],
                }), { status: 200 });
            }
            if (url.endsWith('/library/playlists/favorites/doc') && method === 'GET') {
                favGetCalls += 1;
                return new Response('{}', { status: 200 });
            }
            if (url.endsWith('/library/manifest/doc') && method === 'PUT') {
                return new Response(JSON.stringify({
                    revision: 2, updatedAt: new Date().toISOString(), playlists: [], tags: [],
                    scratchpadRevision: 0, notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 }, usedBytes: 64,
                }), { status: 200 });
            }
            return new Response('{}', { status: 404 });
        }));

        await initHaloLibrarySyncDriver();
        // Edit after init to enqueue debounced flushDirtyQueue -> hits 409 quota_exceeded
        const onlineSong2: SongResult = {
            id: 'trk-q2',
            name: 'Second Song',
            artists: [{ id: 'a2', name: 'Singer 2' }],
            album: { id: 'al2', name: 'Alb 2', coverUrl: 'https://cdn.example.com/q2.jpg' },
            durationMs: 190000,
            sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'trk-q2' },
        };
        await writeFoliaPlaylists(async write => {
            const fav = (await readPlaylistRows()).find(r => r.isFavorite)!;
            await appendEntryRows(write, fav, [{ key: 'online:netease:trk-q2', song: onlineSong2, addedAt: 20 }]);
        });
        await new Promise(r => setTimeout(r, 1400));

        expect(favPutCalls).toBe(1);
        expect(favGetCalls).toBe(0);
        const fav = (await readPlaylistRows()).find(r => r.isFavorite)!;
        expect((await readEntryRows(fav.id)).map(e => e.key)).toEqual(['online:netease:trk-q1', 'online:netease:trk-q2']);
        expect(getHaloLibrarySyncSnapshot().status).toBe('error');
        expect(getHaloLibrarySyncSnapshot().message).toContain('本机修改已保留');

        // Re-running initHaloLibrarySyncDriver flushes preserved dirty queue without re-scanning rows
        returnQuotaExceeded = false;
        await initHaloLibrarySyncDriver();
        expect(favPutCalls).toBe(2);
        expect(getHaloLibrarySyncSnapshot().status).toBe('synced');

        await foliaPlaylistsDatabase.delete();
        await songNotesDatabase().delete();
        useScratchpadStore.setState({ entries: [] });
        resetHaloLibrarySyncForTests();
    });

    it('sends X-Music-Expected-Owner, cancels stale owner sync on switch, and allows self-wipe when disabled', async () => {
        resetHaloLibrarySyncForTests();
        const mem = new MemoryStorage();
        vi.stubGlobal('localStorage', mem);
        vi.stubGlobal('window', { localStorage: mem, addEventListener: () => {}, setTimeout, clearTimeout });

        enableHaloPrivacyScope(true);
        await resetOwnerDatabases('alice');

        let releaseAliceManifest!: () => void;
        const aliceManifestGate = new Promise<void>(resolve => { releaseAliceManifest = resolve; });
        const expectedOwnerHeaders: string[] = [];
        const deletedUrls: string[] = [];

        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = String(input);
            const method = (init?.method ?? 'GET').toUpperCase();
            const headers = new Headers(init?.headers);
            const expectedHdr = headers.get('X-Music-Expected-Owner');
            if (expectedHdr) expectedOwnerHeaders.push(expectedHdr);

            if (url.endsWith('/library/status/me')) {
                const owner = expectedHdr;
                return new Response(JSON.stringify({
                    enabled: owner !== 'bob',
                    allowed: owner !== 'bob',
                    audience: 'AUTHENTICATED',
                    maxPlaylists: 50, maxTracksPerPlaylist: 500, maxBytes: 1024 * 1024,
                    usedBytes: 100, playlistCount: 1,
                    manifestRevision: owner === 'alice' ? 2 : 0,
                    scratchpadRevision: 0,
                    notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
                }), { status: 200 });
            }
            if (url.endsWith('/library/manifest/doc') && method === 'GET') {
                await aliceManifestGate;
                return new Response(JSON.stringify({
                    revision: 2,
                    updatedAt: 100,
                    playlists: [{ id: 'alice-pl', name: 'Alice Secret', isFavorite: false, rank: 1, trackCount: 0, revision: 1, createdAt: 1, updatedAt: 100, coverUrl: null, origin: null }],
                    tags: [],
                    scratchpadRevision: 0,
                    notesRevisions: { '0': 0, '1': 0, '2': 0, '3': 0 },
                    usedBytes: 100,
                }), { status: 200 });
            }
            if (url.endsWith('/library/playlists/alice-pl/doc') && method === 'GET') {
                return new Response(JSON.stringify({
                    id: 'alice-pl', revision: 1, name: 'Alice Secret', isFavorite: false,
                    rank: 1, updatedAt: 100, origin: null, entries: [],
                }), { status: 200 });
            }
            if (url.endsWith('/library/manifest/doc') && method === 'DELETE') {
                deletedUrls.push(url);
                return new Response(JSON.stringify({ deleted: true }), { status: 200 });
            }
            return new Response('{}', { status: 404 });
        }));

        const aliceBoot = initHaloLibrarySyncDriver();
        await new Promise(r => setTimeout(r, 20));
        expect(expectedOwnerHeaders).toContain('alice');

        // Switch to Bob while Alice's manifest pull is still in flight
        setActivePrivacyScope('bob', {});
        syncFoliaPlaylistsDatabaseScope();
        syncSongNotesDatabaseScope();
        await resetFoliaPlaylistStorage();
        await handleHaloLibrarySyncOwnerChange('bob');
        releaseAliceManifest();
        await aliceBoot;

        // Bob must never receive Alice's playlist
        const bobPlaylists = await readPlaylistRows();
        expect(bobPlaylists.some(p => p.id === 'alice-pl')).toBe(false);

        // Even though Bob has allowed=false, Bob can still self-wipe old cloud backup
        expect(getHaloLibrarySyncSnapshot().allowed).toBe(false);
        await clearHaloCloudLibrary();
        expect(deletedUrls.some(u => u.endsWith('/library/manifest/doc'))).toBe(true);
        expect(getHaloLibrarySyncSnapshot().status).toBe('cleared');

        await foliaPlaylistsDatabase.delete();
        await songNotesDatabase().delete();
        resetHaloLibrarySyncForTests();
    });

    it('guards haloConfigSync async pulls against owner switches and rejects LAN cover hosts', async () => {
        const mem = new MemoryStorage();
        vi.stubGlobal('localStorage', mem);
        vi.stubGlobal('window', { localStorage: mem, addEventListener: () => {}, setTimeout, clearTimeout });
        vi.stubGlobal('document', {
            getElementById: (id: string) => id === 'halo-music-config'
                ? { textContent: JSON.stringify({ authenticated: true, ownerKey: 'alice' }) }
                : null,
        });

        expect(sanitizeCoverUrlForCloud('https://nas/cover.jpg')).toBeNull();
        expect(sanitizeCoverUrlForCloud('https://player.lan/cover.jpg')).toBeNull();
        expect(sanitizeCoverUrlForCloud('https://cdn.example.com/ok.jpg')).toBe('https://cdn.example.com/ok.jpg');

        enableHaloPrivacyScope(true);
        setActivePrivacyScope('alice', {});
        const bobDraftKey = getScopedLocalStorageKey('halo_music_config_pending_v1', 'bob');
        mem.setItem(bobDraftKey, JSON.stringify({ language: 'zh-TW' }));

        const appliedConfigs: Record<string, unknown>[] = [];
        let initPersonalPulls = 0;

        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = String(input);
            if (url.includes('/config-defaults')) {
                return new Response(JSON.stringify({ revision: 1, hasPrevious: false, config: { language: 'zh-CN' } }), { status: 200 });
            }
            if (url.includes('/my-configs/folia')) {
                initPersonalPulls += 1;
                return new Response(JSON.stringify({ revision: 1, config: { language: 'zh-CN' } }), { status: 200 });
            }
            if (url.endsWith('/providers')) {
                return new Response(JSON.stringify({ items: [], ownerKey: 'guest' }), { status: 200 });
            }
            return new Response('{}', { status: 404 });
        }));

        await initHaloConfigSyncDriver({
            readCurrent: () => ({ language: 'zh-CN' }),
            apply: cfg => { appliedConfigs.push(cfg); },
            subscribe: () => () => {},
        });
        expect(initPersonalPulls).toBe(1);

        let markAlicePullStarted!: () => void;
        const alicePullStarted = new Promise<void>(resolve => { markAlicePullStarted = resolve; });
        let releaseSecondPull!: () => void;
        const secondPullGate = new Promise<void>(resolve => { releaseSecondPull = resolve; });
        let aliceSecondPulls = 0;
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
            const url = String(input);
            const hdr = new Headers(init?.headers).get('X-Music-Expected-Owner');
            if (url.includes('/config-defaults')) {
                return new Response(JSON.stringify({ revision: 1, hasPrevious: false, config: { language: 'zh-CN' } }), { status: 200 });
            }
            if (url.includes('/my-configs/folia') && hdr === 'alice') {
                aliceSecondPulls += 1;
                markAlicePullStarted();
                await secondPullGate;
                return new Response(JSON.stringify({ revision: 3, config: { language: 'en' } }), { status: 200 });
            }
            if (url.includes('/my-configs/folia')) {
                return new Response(JSON.stringify({ revision: 1, config: { language: 'zh-CN' } }), { status: 200 });
            }
            if (url.endsWith('/providers')) {
                return new Response(JSON.stringify({ items: [], ownerKey: 'guest' }), { status: 200 });
            }
            return new Response('{}', { status: 404 });
        }));

        const stalePull = pullMyCloudConfig();
        await alicePullStarted;
        setActivePrivacyScope('bob', {});
        await handleHaloConfigSyncOwnerChange('bob');
        releaseSecondPull();
        await stalePull;

        // Alice's async pull genuinely reached the server, Bob's pending draft remained untouched,
        // and Alice's late `en` config was dropped after switching to Bob.
        expect(aliceSecondPulls).toBe(1);
        expect(mem.getItem(bobDraftKey)).toBe(JSON.stringify({ language: 'zh-TW' }));
        expect(appliedConfigs.some(c => c.language === 'en')).toBe(false);

        const providersRes = await fetchHaloProvidersWithOwner();
        expect(providersRes).toEqual({ items: [], ownerKey: 'guest' });
    });

    it('propagates Dexie.delete failure in HaloGuestImportPrompt instead of falsely reporting wiped', async () => {
        const mem = new MemoryStorage();
        vi.stubGlobal('localStorage', mem);
        vi.stubGlobal('window', { localStorage: mem });
        enableHaloPrivacyScope(true);

        await resetOwnerDatabases('guest');

        mem.setItem('folia_scratchpad_entries', JSON.stringify({
            version: 1,
            entries: [{
                key: 'online:netease:g-2',
                addedAt: 7,
                song: {
                    id: 'g-2', name: 'Guest Item', artists: [{ id: 'a', name: 'Indie' }],
                    album: { id: 'al', name: 'EP' }, durationMs: 120000,
                    sourceRef: { kind: 'online', providerId: 'netease', mediaId: 'g-2' },
                },
            }],
        }));

        await resetOwnerDatabases('dave');
        useScratchpadStore.setState({ entries: [] });

        const spy = vi.spyOn(Dexie, 'delete').mockRejectedValueOnce(new Error('IndexedDB blocked'));
        try {
            await expect(importGuestStashIntoCurrentOwner()).rejects.toThrow('IndexedDB blocked');
            expect(mem.getItem('folia_scratchpad_entries')).not.toBeNull();
        } finally {
            spy.mockRestore();
        }
        expect(await importGuestStashIntoCurrentOwner()).toBe(true);
        expect(mem.getItem('folia_scratchpad_entries')).toBeNull();

        await foliaPlaylistsDatabase.delete();
        await songNotesDatabase().delete();
    });

    it('handles Chromium autofill synthetic KeyboardEvents without key or code safely', () => {
        expect(effectiveKeyCode({} as KeyboardEvent)).toBe('');
        expect(effectiveKeyCode({ code: '', key: undefined } as unknown as KeyboardEvent)).toBe('');
        expect(isCommandPaletteShortcut({
            code: '',
            key: undefined,
            ctrlKey: true,
            metaKey: true,
            altKey: false,
            shiftKey: false,
        } as unknown as KeyboardEvent)).toBe(false);

        expect(effectiveKeyCode({ code: 'KeyG', key: 'g' } as KeyboardEvent)).toBe('KeyG');
        expect(effectiveKeyCode({ code: '', key: 'g' } as KeyboardEvent)).toBe('KeyG');
        expect(effectiveKeyCode({ code: '', key: '[' } as KeyboardEvent)).toBe('BracketLeft');
        expect(isCommandPaletteShortcut({
            code: '',
            key: 'k',
            ctrlKey: !isMacPlatform,
            metaKey: isMacPlatform,
            altKey: false,
            shiftKey: false,
        } as KeyboardEvent)).toBe(true);
    });

    it('maps auth flow kinds to clean FlowTabs icons while hiding duplicate 4-channel tabs', () => {
        const neteaseFlows = [
            { id: 'qr', kind: 'QR', label: '网易云 App 扫码', multiReplicaStateless: true, requiresUpstreamServer: false, fields: [] },
            { id: 'sms', kind: 'SMS', label: '手机短信验证码', multiReplicaStateless: true, requiresUpstreamServer: false, fields: ['phone', 'countryCode', 'captcha'] },
            { id: 'password', kind: 'PASSWORD', label: '手机号密码', multiReplicaStateless: true, requiresUpstreamServer: false, fields: ['phone', 'countryCode', 'password'] },
        ];
        expect(shouldShowFlowTabIcons(neteaseFlows)).toBe(true);
        expect(resolveFlowTabIcon(neteaseFlows[0]!)).toBe(QrCode);
        expect(resolveFlowTabIcon(neteaseFlows[1]!)).toBe(Smartphone);
        expect(resolveFlowTabIcon(neteaseFlows[2]!)).toBe(KeyRound);

        const serverFlows = [
            { id: 'password', kind: 'SERVER_FORM', label: '密码登录', multiReplicaStateless: true, requiresUpstreamServer: true, fields: ['username', 'password'] },
            { id: 'apikey', kind: 'SERVER_FORM', label: 'API Key', multiReplicaStateless: true, requiresUpstreamServer: true, fields: ['apiKey'] },
        ];
        expect(shouldShowFlowTabIcons(serverFlows)).toBe(true);
        expect(resolveFlowTabIcon(serverFlows[0]!)).toBe(KeyRound);
        expect(resolveFlowTabIcon(serverFlows[1]!)).toBe(Key);

        const fourQrFlows = [
            { id: 'qq', kind: 'QR', label: 'QQ App', multiReplicaStateless: false, requiresUpstreamServer: false, fields: [] },
            { id: 'qqmusic', kind: 'QR', label: 'QQ音乐', multiReplicaStateless: false, requiresUpstreamServer: false, fields: [] },
            { id: 'wechat', kind: 'QR', label: '微信', multiReplicaStateless: true, requiresUpstreamServer: false, fields: [] },
            { id: 'ptlogin', kind: 'QR', label: '网页互联', multiReplicaStateless: true, requiresUpstreamServer: false, fields: [] },
        ];
        expect(shouldShowFlowTabIcons(fourQrFlows)).toBe(false);
    });

    it('localizes SafeNetworkGuard 403 error messages to Chinese actionable guidance in login pane', () => {
        expect(
            formatHaloLoginErrorMessage(
                new HaloApiError(403, 'forbidden', 'Private LAN address rejected (allowLan is disabled)'),
                '登录失败',
            ),
        ).toContain('允许内网');
        expect(
            formatHaloLoginErrorMessage(
                new HaloApiError(403, 'forbidden', "Private LAN address outside server's approved CIDR allowlist"),
                '登录失败',
            ),
        ).toContain('白名单内');
        expect(
            formatHaloLoginErrorMessage(
                new HaloApiError(403, 'forbidden', 'Blocked reserved/loopback/metadata IP address'),
                '登录失败',
            ),
        ).toContain('安全策略禁止访问');
        expect(
            formatHaloLoginErrorMessage(new HaloApiError(401, 'auth_expired', '密码错误'), '登录失败'),
        ).toBe('密码错误');
    });

    it('paginates user albums, respects ownedByCaller, and disables unsupported recommendations', async () => {
        const provider = createHaloOnlineProvider({
            id: 'fnmusic',
            displayName: '飞牛音乐 (fnOS)',
            badge: { glyph: '飞', color: '#0EA5E9' },
            order: 30,
            playbackSurface: 'audio',
            accessModel: 'ACCOUNT_ONLY',
            serverModel: 'ADMIN_MANAGED_SERVER',
            capabilities: ['CATALOG', 'SEARCH', 'PLAYBACK', 'LYRICS', 'AUTH', 'LIBRARY_READ', 'LIBRARY_WRITE', 'MEDIA_PROXY'],
            operations: ['SAVED_ALBUMS', 'PLAYLIST_DETAIL', 'USER_PLAYLIST_PAGE'],
            authFlows: [],
            lyricFormats: ['folia', 'lrc', 'plain'],
            supportsGuestPreflight: false,
            enabled: true,
            effective: {
                canPublicRead: false,
                canBind: true,
                bound: true,
                canWrite: true,
                ownerKey: 'alice',
                bindingId: 'bind-fn-1',
                authzEpoch: 1,
                serverId: 'srv-fn-1',
            },
        });

        expect(provider.capabilities.recommendations).toBe(false);
        expect(provider.normalizeCollection!({
            ref: { provider: 'fnmusic', serverId: 'srv-fn-1', kind: 'PLAYLIST', itemId: 'pl-1' },
            title: 'Owned Playlist',
            ownedByCaller: true,
        }).isOwned).toBe(true);

        const requestedUrls: string[] = [];
        vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
            const url = String(input);
            requestedUrls.push(url);
            if (url.includes('offset=0&limit=2')) {
                return new Response(JSON.stringify({
                    items: [
                        { ref: { provider: 'fnmusic', serverId: 'srv-fn-1', kind: 'ALBUM', itemId: 'al-1' }, title: 'A1' },
                        { ref: { provider: 'fnmusic', serverId: 'srv-fn-1', kind: 'ALBUM', itemId: 'al-2' }, title: 'A2' },
                    ],
                    total: 3,
                    hasMore: true,
                    nextOffset: 2,
                }), { status: 200, headers: { 'Content-Type': 'application/json' } });
            }
            if (url.includes('offset=2&limit=2')) {
                return new Response(JSON.stringify({
                    items: [
                        { ref: { provider: 'fnmusic', serverId: 'srv-fn-1', kind: 'ALBUM', itemId: 'al-3' }, title: 'A3' },
                    ],
                    total: 3,
                    hasMore: false,
                    nextOffset: 3,
                }), { status: 200, headers: { 'Content-Type': 'application/json' } });
            }
            if (url.includes('offset=10&limit=2')) {
                return new Response(JSON.stringify({ items: [], hasMore: true, nextOffset: 12 }), {
                    status: 200, headers: { 'Content-Type': 'application/json' },
                });
            }
            if (url.includes('offset=12&limit=2')) {
                return new Response(JSON.stringify({
                    items: [{ ref: { provider: 'fnmusic', serverId: 'srv-fn-1', kind: 'ALBUM', itemId: 'al-3' }, title: 'A3' }],
                    hasMore: false,
                    nextOffset: 12,
                }), { status: 200, headers: { 'Content-Type': 'application/json' } });
            }
            return new Response(JSON.stringify({ items: [], hasMore: false, total: 0 }), { status: 200, headers: { 'Content-Type': 'application/json' } });
        }));

        const page1 = await provider.library!.getUserAlbums!('alice', 2, 0);
        expect(page1.items).toHaveLength(2);
        expect(page1.hasMore).toBe(true);
        expect(page1.nextOffset).toBe(2);

        const page2 = await provider.library!.getUserAlbums!('alice', 2, 2);
        expect(page2.items).toHaveLength(1);
        expect(page2.hasMore).toBe(false);
        expect(page2.total).toBe(3);

        const filteredPage = await provider.library!.getUserAlbums!('alice', 2, 10);
        expect(filteredPage.items).toEqual([]);
        expect(filteredPage.hasMore).toBe(true);
        expect(filteredPage.nextOffset).toBe(12);
        expect(filteredPage.total).toBeUndefined();
        const stalePage = await provider.library!.getUserAlbums!('alice', 2, 12);
        expect(stalePage.hasMore).toBe(false);
        expect(stalePage.nextOffset).toBe(12);

        await provider.library!.getUserAlbums!('alice', 500, 0);
        expect(requestedUrls).toContain('/apis/uc.api.music.5ee.net/v1alpha1/providers/fnmusic/me/albums?offset=0&limit=200&serverId=srv-fn-1&expectedBindingId=bind-fn-1');
    });

    it('parses NetEase/QQ/Kugou backend lyrics via LyricParserFactory instead of leaving lyrics null', async () => {
        const neteaseLrc = await parseHaloBackendLyrics('netease', {
            pureMusic: false,
            tracks: [
                {
                    language: 'orig',
                    role: 'main',
                    format: 'lrc',
                    content: '{"t":0,"c":[{"tx":"作词: 方文山"}]}\n[00:10.00]故事的小黄花\n[00:15.50]从出生那年就飘着',
                },
                {
                    language: 'zh-CN',
                    role: 'translation',
                    format: 'lrc',
                    content: '[00:10.00]Little yellow flower of the story\n[00:15.50]Floating since the year of birth',
                },
            ],
        });
        expect(neteaseLrc.lyrics).not.toBeNull();
        const yellowFlowerLine = neteaseLrc.lyrics!.lines.find(l => l.fullText === '故事的小黄花');
        expect(yellowFlowerLine).toBeDefined();
        expect(yellowFlowerLine?.translation).toBe('Little yellow flower of the story');
        expect(neteaseLrc.lyrics!.lines.some(l => l.fullText === '从出生那年就飘着')).toBe(true);

        const neteaseYrc = await parseHaloBackendLyrics('netease', {
            pureMusic: false,
            tracks: [
                {
                    language: 'orig',
                    role: 'main',
                    format: 'yrc',
                    content: '[1000,1500](1000,500,0)晴(1500,1000,0)天',
                },
            ],
        });
        expect(neteaseYrc.lyrics).not.toBeNull();
        expect(neteaseYrc.lyrics!.isWordByWord).toBe(true);
        expect(neteaseYrc.lyrics!.lines[0]!.words.map(w => w.text).join('')).toBe('晴天');

        const qqQrc = await parseHaloBackendLyrics('qq', {
            pureMusic: false,
            tracks: [
                {
                    language: 'orig',
                    role: 'main',
                    format: 'qrc',
                    content: '[1000,1200]木(1000,600)兰(1600,600)',
                },
            ],
        });
        expect(qqQrc.lyrics).not.toBeNull();
        expect(qqQrc.lyrics!.lines.length).toBeGreaterThan(0);

        const kugouKrc = await parseHaloBackendLyrics('kugou', {
            pureMusic: false,
            tracks: [
                {
                    language: 'orig',
                    role: 'main',
                    format: 'krc',
                    content: '[1000,1200]<0,600,0>七里<600,600,0>香',
                },
            ],
        });
        expect(kugouKrc.lyrics).not.toBeNull();
        expect(kugouKrc.lyrics!.lines[0]!.fullText).toBe('七里香');

        const pure = await parseHaloBackendLyrics('netease', {
            pureMusic: true,
            tracks: [{ language: 'orig', role: 'main', format: 'lrc', content: '[00:00.00]纯音乐' }],
        });
        expect(pure.isPureMusic).toBe(true);
        expect(pure.lyrics).toBeNull();
    });

    it('builds top-level home tabs promoting logged-in online providers in order', () => {
        registerHaloProviderBadgeColor('fnmusic', '#0EA5E9');
        registerHaloProviderBadgeColor('qq', '#16A34A');
        const selectedGroups: string[] = [];
        const selectedProviders: string[] = [];

        const groups = [
            { key: 'folia' as const, label: '我的歌单', active: false, tabs: [{ key: 'folia' as const, label: '我的歌单' }], target: 'folia' as const },
            { key: 'online' as const, label: '网易云音乐', active: true, tabs: [{ key: 'playlist' as const, label: '歌单' }], target: 'playlist' as const },
            { key: 'local' as const, label: '本地', active: false, tabs: [{ key: 'local' as const, label: '本地' }], target: 'local' as const },
        ];
        const featuredTab = { id: 'halo-featured', label: '精选', active: false, select: () => undefined };
        const fnSummary = {
            providerId: 'fnmusic', displayName: '飞牛音乐 (fnOS)', shortName: '飞牛音乐 (fnOS)',
            availability: { configured: true }, status: 'authenticated' as const,
            user: { id: '1', nickname: 'u1' }, collections: [],
        };
        const qqSummary = {
            providerId: 'qq', displayName: 'QQ 音乐', shortName: 'QQ 音乐',
            availability: { configured: true }, status: 'authenticated' as const,
            user: { id: '2', nickname: 'u2' }, collections: [],
        };
        const ncmSummary = {
            providerId: 'netease', displayName: '网易云音乐', shortName: '网易云音乐',
            availability: { configured: true }, status: 'anonymous' as const,
            user: null, collections: [],
        };

        // 0 logged-in providers keeps single online fallback tab
        const guestTabs = buildHaloTopHomeTabs({
            featuredTab,
            isFeaturedActive: false,
            groups,
            providers: [ncmSummary],
            activeProviderId: 'netease',
            isOnlineTab: true,
            noOnlineSources: false,
            onSelectGroup: g => selectedGroups.push(g.key),
            onSelectProvider: pid => selectedProviders.push(pid),
        });
        expect(guestTabs.map(t => t.label)).toEqual(['精选', '我的歌单', '网易云音乐', '本地']);
        expect(guestTabs.find(t => t.label === '网易云音乐')?.active).toBe(true);

        // Multiple logged-in providers promote directly to top bar with colored dot indicators
        const multiTabs = buildHaloTopHomeTabs({
            featuredTab,
            isFeaturedActive: false,
            groups,
            providers: [fnSummary, qqSummary, ncmSummary],
            activeProviderId: 'qq',
            isOnlineTab: true,
            noOnlineSources: false,
            onSelectGroup: g => selectedGroups.push(g.key),
            onSelectProvider: pid => selectedProviders.push(pid),
        });
        expect(multiTabs.map(t => t.label)).toEqual(['精选', '我的歌单', '飞牛音乐 (fnOS)', 'QQ 音乐', '本地']);
        const fnTab = multiTabs.find(t => t.providerId === 'fnmusic')!;
        const qqTab = multiTabs.find(t => t.providerId === 'qq')!;
        expect(fnTab.dotColor).toBe('#0EA5E9');
        expect(qqTab.dotColor).toBe('#16A34A');
        expect(qqTab.active).toBe(true);
        fnTab.select();
        expect(selectedProviders).toEqual(['fnmusic']);
        multiTabs.find(t => t.groupKey === 'local')!.select();
        expect(selectedGroups).toEqual(['local']);

        // Active unlogged provider still appears in top tabs while browsing it
        const browsingUnloggedTabs = buildHaloTopHomeTabs({
            featuredTab,
            isFeaturedActive: false,
            groups,
            providers: [fnSummary, qqSummary, ncmSummary],
            activeProviderId: 'netease',
            isOnlineTab: true,
            noOnlineSources: false,
            onSelectGroup: g => selectedGroups.push(g.key),
            onSelectProvider: pid => selectedProviders.push(pid),
        });
        expect(browsingUnloggedTabs.map(t => t.label)).toEqual(['精选', '我的歌单', '飞牛音乐 (fnOS)', 'QQ 音乐', '网易云音乐', '本地']);
        const ncmTab = browsingUnloggedTabs.find(t => t.providerId === 'netease')!;
        expect(ncmTab.active).toBe(true);
        expect(ncmTab.dotColor).toBeUndefined();
    });

    it('whenHaloFrontstageReady resolves false immediately when #halo-music-config is absent', async () => {
        await expect(whenHaloFrontstageReady()).resolves.toBe(false);
    });

    it('routes public unbound provider tabs to Explore without treating them as signed in', () => {
        const netease = publicSourceDescriptor('netease');
        const qq = publicSourceDescriptor('qq');
        const kugou = publicSourceDescriptor('kugou');
        const blocked = { ...publicSourceDescriptor('blocked'), effective: { ...qq.effective, canPublicRead: false } };
        const disabled = { ...publicSourceDescriptor('disabled'), enabled: false };
        const showcase = { ...publicSourceDescriptor('subsonic'), accessModel: 'ACCOUNT_ONLY_WITH_SHOWCASE' };
        const descriptors = [netease, qq, kugou, blocked, disabled, showcase];
        setHaloProviderDescriptors(descriptors);
        try {
            const selectProvider = vi.fn();
            const tabs = buildHaloTopHomeTabs({
                featuredTab: null,
                isFeaturedActive: false,
                groups: [{ key: 'online', label: 'netease', active: true, tabs: [], target: 'playlist' }],
                providers: descriptors.map(desc => ({
                    providerId: desc.id, displayName: desc.displayName, shortName: desc.displayName,
                    availability: { configured: desc.enabled }, status: 'anonymous', requiresAccount: true,
                    user: null, collections: [],
                })),
                activeProviderId: 'netease',
                isOnlineTab: true,
                noOnlineSources: false,
                onSelectGroup: () => undefined,
                onSelectProvider: selectProvider,
            });
            expect(tabs.map(tab => tab.providerId)).toEqual(['netease', 'qq', 'kugou']);
            tabs.find(tab => tab.providerId === 'qq')!.select();
            tabs.find(tab => tab.providerId === 'kugou')!.select();
            expect(selectProvider.mock.calls).toEqual([['qq', 'explore'], ['kugou', 'explore']]);
        } finally {
            setHaloProviderDescriptors([]);
        }
    });

    it('sharedTrackToSongResult maps explicit fields, decodes ResourceRef-only tracks, and rejects invalid refs', () => {
        const explicitRef = encodeResourceRef({ provider: 'netease', serverId: null, kind: 'TRACK', itemId: '186016' });
        const explicit = sharedTrackToSongResult({
            ref: explicitRef,
            provider: 'netease',
            itemId: '186016',
            title: '晴天',
            artist: '周杰伦 / 叶惠美',
            coverUrl: 'https://example.com/cover.jpg',
            durationMs: 269000,
        });
        expect(explicit).toEqual({
            id: '186016',
            name: '晴天',
            artists: [
                { id: '186016-a0', name: '周杰伦' },
                { id: '186016-a1', name: '叶惠美' },
            ],
            album: {
                id: 'unknown',
                name: '',
                coverUrl: 'https://example.com/cover.jpg',
            },
            durationMs: 269000,
            sourceRef: {
                kind: 'online',
                providerId: 'netease',
                mediaId: '186016',
                providerData: {
                    encodedRef: explicitRef,
                    serverId: null,
                },
            },
        });

        const nasRef = encodeResourceRef({
            provider: 'subsonic',
            serverId: 'nas-home',
            kind: 'TRACK',
            itemId: 'tr-42',
        });
        const decodedOnly = sharedTrackToSongResult({
            ref: nasRef,
            title: 'Night Drive',
        });
        expect(decodedOnly).toEqual({
            id: 'tr-42',
            name: 'Night Drive',
            artists: [{ id: 'unknown', name: '未知歌手' }],
            album: {
                id: 'unknown',
                name: '',
                coverUrl: '',
            },
            durationMs: 0,
            sourceRef: {
                kind: 'online',
                providerId: 'subsonic',
                mediaId: 'tr-42',
                providerData: {
                    encodedRef: nasRef,
                    serverId: 'nas-home',
                },
            },
        });

        expect(sharedTrackToSongResult({ ref: 'invalid!!!', title: 'Bad' })).toBeNull();
        expect(sharedTrackToSongResult({ ref: '', title: 'Missing Provider & Id' })).toBeNull();
    });

    it('createAudioOwnershipCoordinator responds to probe with claim only while owned and broadcasts release', () => {
        const bus = new MemoryBus();
        const storage = new MemoryStorage();
        const peerMessages: unknown[] = [];

        const yielded: string[] = [];
        const owner = createAudioOwnershipCoordinator({
            source: 'folia',
            tabId: 'folia:tab-1',
            onYield: w => yielded.push(w.tabId),
            channel: bus.createChannel(),
            storage,
        });
        const peerChannel = bus.createChannel();
        const onPeerMessage = (ev: { data: unknown }) => {
            peerMessages.push(ev.data);
        };
        peerChannel.addEventListener('message', onPeerMessage);

        // While NOT owned, probing must produce no claim reply
        peerChannel.postMessage({ kind: 'probe', tabId: 'mini-player:tab-2' });
        expect(peerMessages).toEqual([]);

        // Claim ownership broadcasts initial claim
        owner.claim();
        expect(peerMessages).toHaveLength(1);
        expect(peerMessages[0]).toMatchObject({
            kind: 'claim',
            tabId: 'folia:tab-1',
            source: 'folia',
        });
        peerMessages.length = 0;

        // While owned, probing from another tab emits a claim reply
        peerChannel.postMessage({ kind: 'probe', tabId: 'mini-player:tab-2' });
        expect(peerMessages).toHaveLength(1);
        expect(peerMessages[0]).toMatchObject({
            kind: 'claim',
            tabId: 'folia:tab-1',
            source: 'folia',
        });

        // Releasing ownership broadcasts release and stops subsequent probe replies
        peerMessages.length = 0;
        owner.release();
        expect(owner.isOwner()).toBe(false);
        expect(peerMessages).toHaveLength(1);
        expect(peerMessages[0]).toMatchObject({
            kind: 'release',
            tabId: 'folia:tab-1',
            source: 'folia',
        });

        peerMessages.length = 0;
        peerChannel.postMessage({ kind: 'probe', tabId: 'mini-player:tab-2' });
        expect(peerMessages).toEqual([]);
        expect(yielded).toEqual([]);

        peerChannel.removeEventListener('message', onPeerMessage);
        peerChannel.close();
        owner.dispose();
    });

    it('buildHaloTopHomeTabs hides 我的歌单 and 本地 when disabled by backend settings with fallback', () => {
        const groups = [
            { key: 'folia' as const, label: '我的歌单', active: true, tabs: [{ key: 'folia' as const, label: '我的歌单' }], target: 'folia' as const },
            { key: 'online' as const, label: '在线音乐', active: false, tabs: [{ key: 'playlist' as const, label: '歌单' }], target: 'playlist' as const },
            { key: 'local' as const, label: '本地', active: false, tabs: [{ key: 'local' as const, label: '本地' }], target: 'local' as const },
        ];
        const providers = [
            {
                providerId: 'netease',
                displayName: '网易云音乐',
                shortName: '网易云',
                availability: { configured: true },
                status: 'authenticated' as const,
                user: { id: '1', nickname: 'u1' },
                collections: [],
            },
        ];

        const hiddenTabs = buildHaloTopHomeTabs({
            featuredTab: { id: 'halo-featured', label: '精选', active: false, select: () => {} },
            isFeaturedActive: false,
            groups,
            providers,
            activeProviderId: 'netease',
            isOnlineTab: false,
            noOnlineSources: false,
            showMyPlaylistsTab: false,
            showLocalTab: false,
            onSelectGroup: () => {},
            onSelectProvider: () => {},
        });
        expect(hiddenTabs.map(t => t.label)).toEqual(['精选', '网易云']);

        // Safety fallback if everything is disabled
        const fallbackTabs = buildHaloTopHomeTabs({
            featuredTab: null,
            isFeaturedActive: false,
            groups: [groups[0]],
            providers: [],
            activeProviderId: '',
            isOnlineTab: false,
            noOnlineSources: true,
            showMyPlaylistsTab: false,
            showLocalTab: false,
            onSelectGroup: () => {},
            onSelectProvider: () => {},
        });
        expect(fallbackTabs.map(t => t.label)).toEqual(['我的歌单']);
    });

    it('resolveSmartLandingTarget honors explicit backend defaultHomeTab and redirects hidden stored tabs', () => {
        expect(resolveSmartLandingTarget({
            hadStoredTab: false,
            userPickedInSession: false,
            currentTab: 'folia',
            hasFeatured: true,
            hasBoundProvider: true,
            activeSupportsExplore: true,
            defaultHomeTab: 'online',
        })).toBe('online');

        expect(resolveSmartLandingTarget({
            hadStoredTab: false,
            userPickedInSession: false,
            currentTab: 'folia',
            hasFeatured: true,
            hasBoundProvider: false,
            activeSupportsExplore: true,
            defaultHomeTab: 'local',
            showLocalTab: true,
        })).toBe('local');

        // Hidden stored tab forces redirect even when hadStoredTab=true
        expect(resolveSmartLandingTarget({
            hadStoredTab: true,
            userPickedInSession: false,
            currentTab: 'folia',
            hasFeatured: true,
            hasBoundProvider: false,
            activeSupportsExplore: false,
            defaultHomeTab: 'auto',
            showMyPlaylistsTab: false,
        })).toBe('featured');

        // Explicit user selection in current session is never overridden
        expect(resolveSmartLandingTarget({
            hadStoredTab: true,
            userPickedInSession: true,
            currentTab: 'local',
            hasFeatured: true,
            hasBoundProvider: false,
            activeSupportsExplore: true,
            defaultHomeTab: 'featured',
        })).toBe('keep');
    });

    it('resolveHaloCompactHeaderBreakpoint and countHaloTopHomeTabs scale thresholds for multi-tab Halo headers', () => {
        expect(resolveHaloCompactHeaderBreakpoint(0)).toBe(0);
        expect(resolveHaloCompactHeaderBreakpoint(4)).toBe(0);
        expect(resolveHaloCompactHeaderBreakpoint(5)).toBe(1040);
        expect(resolveHaloCompactHeaderBreakpoint(6)).toBe(1140);
        expect(resolveHaloCompactHeaderBreakpoint(7)).toBe(1240);
        expect(resolveHaloCompactHeaderBreakpoint(8)).toBe(1240);

        const groups = [
            { key: 'folia' as const, label: '我的歌单', active: false, tabs: [{ key: 'folia' as const, label: '我的歌单' }], target: 'folia' as const },
            { key: 'online' as const, label: '在线音乐', active: true, tabs: [{ key: 'playlist' as const, label: '歌单' }], target: 'playlist' as const },
            { key: 'local' as const, label: '本地', active: false, tabs: [{ key: 'local' as const, label: '本地' }], target: 'local' as const },
        ];
        const signedIn4 = ['netease', 'kugou', 'qq', 'fnmusic'].map(id => ({
            providerId: id,
            displayName: id,
            shortName: id,
            availability: { configured: true },
            status: 'authenticated' as const,
            user: { id: `${id}-u`, nickname: id },
            collections: [],
        }));

        // 7 tabs: 精选 + 我的歌单 + 4 signed-in providers + 本地 -> 1240px compact threshold
        const sevenInput = {
            featuredTab: { id: 'halo-featured', label: '精选', active: false, select: () => {} },
            isFeaturedActive: false,
            groups,
            providers: signedIn4,
            activeProviderId: 'netease',
            isOnlineTab: true,
            noOnlineSources: false,
            showMyPlaylistsTab: true,
            showLocalTab: true,
        };
        expect(countHaloTopHomeTabs(sevenInput)).toBe(7);
        expect(countHaloTopHomeTabs(sevenInput)).toBe(
            buildHaloTopHomeTabs({ ...sevenInput, onSelectGroup: () => {}, onSelectProvider: () => {} }).length,
        );
        expect(resolveHaloCompactHeaderBreakpoint(countHaloTopHomeTabs(sevenInput))).toBe(1240);

        // Guest (no signed-in providers, 1 online fallback + featured + 我的歌单 + 本地 = 4 tabs) -> default Folia <960px
        const guestInput = {
            ...sevenInput,
            providers: [],
            activeProviderId: '',
        };
        expect(countHaloTopHomeTabs(guestInput)).toBe(4);
        expect(resolveHaloCompactHeaderBreakpoint(countHaloTopHomeTabs(guestInput))).toBe(0);

        // Hiding 我的歌单 + 本地 reduces 7 tabs to 5 tabs -> 1040px threshold
        const fiveInput = {
            ...sevenInput,
            showMyPlaylistsTab: false,
            showLocalTab: false,
        };
        expect(countHaloTopHomeTabs(fiveInput)).toBe(5);
        expect(resolveHaloCompactHeaderBreakpoint(countHaloTopHomeTabs(fiveInput))).toBe(1040);
    });
});
