import 'fake-indexeddb/auto';
import { afterEach, expect, it, vi } from 'vitest';
import { registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { omni } from '../../../src/services/onlineMusic/omni';
import { getOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import type { SongResult } from '../../../src/types';
import type { JsonValue, MediaId } from '../../../src/types/onlineMusic';

const disposers: Array<() => void> = [];

afterEach(() => {
    disposers.splice(0).reverse().forEach(dispose => dispose());
    vi.unstubAllGlobals();
});

function register(id: string) {
    disposers.push(registerHaloOnlineProvider({
        id, displayName: id, order: 10, enabled: true, playbackSurface: 'audio',
        badge: { glyph: id[0]!, color: '#222222' }, accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
        serverModel: 'FIXED_UPSTREAM', capabilities: ['CATALOG'], operations: ['TRACK_DETAIL'],
        authFlows: [], lyricFormats: [], supportsGuestPreflight: false,
        effective: { canBind: false, canPublicRead: true, canWrite: false, bound: false },
    }));
    return getOnlineMusicProvider(id)!;
}

function legacySong(providerId: string, id: MediaId, providerData?: Record<string, JsonValue>): SongResult {
    return {
        id, name: 'Legacy fixture', artists: [], album: { id: 'album', name: 'Fixture album' }, durationMs: 120000,
        sourceRef: { kind: 'online', providerId, mediaId: String(id), providerData },
    };
}

it('opens an old public song with only its catalog ID and prefers a current official link', () => {
    const source = register('netease');
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    expect(omni.getSongPageUrl({ ...legacySong('netease', 2001), sourceRef: undefined }))
        .toBe('https://music.163.com/#/song?id=2001');
    expect(omni.getSongPageUrl(legacySong('netease', ' 002001 '))).toBe('https://music.163.com/#/song?id=2001');
    const song = source.normalizeSong({
        ref: { provider: 'netease', kind: 'TRACK', itemId: '2001', serverId: null }, title: 'Current fixture',
        metadata: { pageUrl: 'https://music.163.com/song?id=2001' },
    });
    expect(omni.getSongPageUrl(song)).toBe('https://music.163.com/song?id=2001');
    expect(omni.getSongPageUrl(legacySong('netease', 2001, { pageUrl: 'https://music.163.com@other.example.test/' })))
        .toBe('https://music.163.com/#/song?id=2001');
    expect(fetch).not.toHaveBeenCalled();
});

it('opens a QQ public song by its MID, including an old song whose catalog ID was numeric', () => {
    const source = register('qq');
    const mid = '001FixtureMid1';
    const expected = 'https://y.qq.com/n/ryqq/songDetail/001FixtureMid1';
    expect(omni.getSongPageUrl(legacySong('qq', mid))).toBe(expected);
    expect(omni.getSongPageUrl(legacySong('qq', 2001, { songMid: mid }))).toBe(expected);
    expect(omni.getSongPageUrl(legacySong('qq', 2001, { '@lyricIds': { qq: mid } }))).toBe(expected);
    expect(omni.getSongPageUrl({ ...legacySong('qq', 2001), qqMid: mid })).toBe(expected);
    const song = source.normalizeSong({
        ref: { provider: 'qq', kind: 'TRACK', itemId: mid, serverId: null }, title: 'Current fixture',
        metadata: { pageUrl: 'https://y.qq.com/n/ryqq/songDetail/001FixtureMid1?from=fixture' },
    });
    expect(omni.getSongPageUrl(song)).toBe('https://y.qq.com/n/ryqq/songDetail/001FixtureMid1?from=fixture');
    expect(omni.getSongPageUrl(legacySong('qq', 2001))).toBeNull();
});

it('keeps private or malformed references off the public song pages', () => {
    const netease = register('netease');
    register('qq');
    register('subsonic');
    const cloud = { provider: 'netease', kind: 'CLOUD_TRACK' as const, itemId: '2001', serverId: null };
    const scoped = { provider: 'qq', kind: 'TRACK' as const, itemId: '001FixtureMid1', serverId: 'private-library' };
    const candidates = [
        netease.normalizeSong({ ref: cloud, title: 'Private upload', metadata: { pageUrl: 'https://music.163.com/song?id=2001' } }),
        legacySong('netease', encodeResourceRef(cloud)),
        { ...legacySong('netease', '2001'), sourceType: 'cloud' as const },
        { ...legacySong('netease', '2001'), sourceRef: undefined, t: 1 as const },
        legacySong('qq', scoped.itemId, { encodedRef: encodeResourceRef(scoped) }),
        legacySong('qq', 2001, { songMid: '001FixtureMid1', haloBindingId: 'private-binding' }),
        legacySong('subsonic', 2001, { serverId: 'private-library' }),
        legacySong('netease', '0'),
        legacySong('netease', '9223372036854775808'),
        { ...legacySong('netease', 2 ** 53), sourceRef: undefined },
        legacySong('netease', '2001&other=1'),
        legacySong('qq', 'aa11/another-song'),
        legacySong('qq', 2001, { songMid: 'aa11/another-song' }),
    ];
    for (const song of candidates) expect(omni.getSongPageUrl(song)).toBeNull();
});
