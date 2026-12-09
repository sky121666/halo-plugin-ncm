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
import { parseHaloMusicPathname } from '../../../src/halo/haloDirectAndSession';
import { diffRevokedProviders } from '../../../src/halo/haloAuthRevocation';
import { createHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import {
    defaultFlowFieldValues,
    formatCompactFlowLabel,
    formatQrHeadline,
    getFlowConfirmFields,
    getFlowStartFields,
    normalizeHaloAuthFieldValue,
    startHaloBindingWithRetry,
} from '../../../src/halo/haloAuthFlows';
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
            serverModel: 'ADMIN_MANAGED_SERVER',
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

    it('supports submitLoginForm handoff, 409 stale reservation retry, and NAS risk-ack flow', async () => {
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

        await provider.auth!.submitLoginForm!({
            flowId: 'apikey',
            serverId: 'srv-1',
            apiKey: 'secret-key',
        });

        expect(seen.some(s => s.url.endsWith('/binding/cancel') && s.body?.opId === 'op-stale-1')).toBe(true);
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
        // Direct startHaloBindingWithRetry check
        const retried = await startHaloBindingWithRetry('subsonic', { flowId: 'apikey', serverId: 'srv-1' });
        expect(retried.opId).toBe('op-nas-2');
    });
});
