import 'fake-indexeddb/auto';
import { afterEach, expect, it, vi } from 'vitest';
import type { LyricData, SongResult } from '../../../src/types';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import { decodeResourceRef, type ResourceKindName } from '../../../src/halo/resourceRef';
import { omni } from '../../../src/services/onlineMusic/omni';
import { getOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { loadOnlineSongLyrics } from '../../../src/services/onlinePlayback';
import { useLyricSettingsStore } from '../../../src/stores/useLyricSettingsStore';
import { autoMatchBestLyric } from '../../../src/utils/lyrics/autoMatchBestLyric';
import { findSourceChorusStart } from '../../../src/utils/lyrics/chorusEffects';
import { fetchLyricsForMatchSource } from '../../../src/utils/lyrics/lyricMatchSources';
import { getLyricSourceOwnAccess } from '../../../src/utils/lyrics/lyricSources';
import { isInterludeLine } from '../../../src/utils/lyrics/parserCore';

const neteaseId = '1042';
const kugouId = 'ABCDEF0123456789ABCDEF0123456789';
const ranges = [{ startTime: 12.345, endTime: 15.9 }];
const lrc = '[00:13.00]First line\n[00:16.00]Second line';
const lineTrack = (content = lrc) => ({ role: 'main', format: 'lrc', content });
const borrowedTrack = { role: 'main', format: 'qrc', content: '[13000,1000]Borrowed(13000,1000)\n[16000,1000]Verse(16000,1000)' };
const disposers: Array<() => void> = [];

afterEach(() => {
    disposers.splice(0).reverse().forEach(dispose => dispose());
    vi.unstubAllGlobals();
});

const register = (id: string, operations: string[], effective: Partial<HaloProviderDescriptorDto['effective']> = {}) => {
    disposers.push(registerHaloOnlineProvider({
        id, displayName: id, order: 10, enabled: true, playbackSurface: 'audio',
        badge: { glyph: id[0]!, color: '#16A34A' },
        accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'FIXED_UPSTREAM',
        capabilities: ['SEARCH', 'LYRICS'], operations: ['SEARCH_TRACKS', 'LYRICS', ...operations],
        authFlows: [], lyricFormats: ['lrc'], supportsGuestPreflight: false,
        effective: { canBind: false, canPublicRead: true, canWrite: false, bound: false, ownerKey: 'guest', ...effective },
    }));
    return getOnlineMusicProvider(id)!;
};

const ref = (provider: string, kind: ResourceKindName, itemId: string) => ({ provider, kind, itemId, serverId: null });
const track = (provider: string, id: string, title = 'Tide') => ({
    ref: ref(provider, 'TRACK', id), title,
    artists: [{ ref: ref(provider, 'ARTIST', '100'), name: 'North Shore' }],
    album: { ref: ref(provider, 'ALBUM', '200'), title: 'Tides' }, durationMs: 180000,
});
const stubFetch = (resolve: (request: URL, init?: RequestInit) => Response) => {
    const fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => resolve(new URL(String(input), 'https://halo.example'), init));
    vi.stubGlobal('fetch', fetch);
    return fetch;
};
const requestRef = (url: URL) => decodeResourceRef(url.pathname.split('/')[4]!);
const sungLines = (lyrics?: LyricData | null) => lyrics?.lines.filter(line => !isInterludeLine(line));

it.each([['netease', neteaseId], ['kugou', kugouId]])('uses %s native chorus in own, automatic and manual lyrics', async (id, mediaId) => {
    const provider = register(id, ['LYRIC_CHORUS']);
    register('qq', []);
    const song = provider.normalizeSong(track(id, mediaId));
    stubFetch(url => {
        if (url.pathname === '/music/v1/search/qq') {
            return Response.json({ tracks: { items: [track('qq', 'mid123')], hasMore: false } });
        }
        if (url.pathname.endsWith('/chorus')) {
            expect(requestRef(url)).toEqual(ref(id, 'TRACK', mediaId));
            return Response.json({ items: [null, { startTime: -5, endTime: 10 },
                { startTime: 50, endTime: 50 }, { startTime: 12345, endTime: 15900 }] });
        }
        expect(url.pathname).toContain('/lyrics/');
        return Response.json({ tracks: requestRef(url).provider === 'qq' ? [borrowedTrack] : [lineTrack()] });
    });

    const own = await omni.getLyrics(song, { extensionHooks: false });
    expect(await omni.getChorusRanges(song)).toEqual(ranges);
    expect(own.chorusRanges).toEqual(ranges);
    expect(own.lyrics?.sourceChorusRanges).toEqual(ranges);
    expect(sungLines(own.lyrics)?.map(line => line.chorusOrigin)).toEqual(['source', undefined]);
    expect(findSourceChorusStart(own.lyrics)).toBe(12.345);

    const borrowed = await autoMatchBestLyric(song.name, 'North Shore', song.durationMs, {
        album: 'Tides', preferredSource: 'qq', providerCandidate: { providerId: id, song, lyricsResult: own },
    });
    expect(borrowed).toMatchObject({ source: 'qq', lyrics: { sourceChorusRanges: ranges } });
    if (!borrowed || borrowed.isPureMusic) throw new Error('Expected the borrowed QQ lyric');
    expect(sungLines(borrowed.lyrics)?.map(line => [line.fullText, line.chorusOrigin])).toEqual([['Borrowed', 'source'], ['Verse', undefined]]);

    const manual = await fetchLyricsForMatchSource(id, song);
    expect(manual?.lyrics?.sourceChorusRanges).toEqual(ranges);
});

it.each(['UNKNOWN', 'VIP_OR_PAID', 'TRIAL_ONLY', 'FREE_FULL'])(
    'skips a taken-down automatic match but keeps a %s alternative and the manual catalog',
    async availabilityHint => {
        const original = register('netease', []);
        const qq = register('qq', ['PLAYBACK']);
        const song = original.normalizeSong(track('netease', neteaseId));
        const candidates = [
            { ...track('qq', 'removed'), availabilityHint: 'TAKEN_DOWN' },
            { ...track('qq', 'alternate'), availabilityHint },
        ];
        const reads: string[] = [];
        stubFetch(url => {
            if (url.pathname === '/music/v1/search/qq') {
                return Response.json({ tracks: { items: candidates, hasMore: false } });
            }
            const item = requestRef(url);
            if (item.provider === 'netease') return Response.json({ tracks: [lineTrack()] });
            reads.push(item.itemId);
            return Response.json({ tracks: [borrowedTrack] });
        });
        const lyricsResult = await omni.getLyrics(song, { extensionHooks: false });
        const match = await autoMatchBestLyric(song.name, 'North Shore', song.durationMs, {
            album: 'Tides', preferredSource: 'qq', providerCandidate: { providerId: 'netease', song, lyricsResult },
        });
        expect(reads).toEqual(['alternate']);
        expect(match).toMatchObject({ source: 'qq', id: 'alternate' });
        const manual = await qq.search!.searchSongs('Tide', 10, 0);
        expect(manual.items.map(row => row.id)).toEqual(['removed', 'alternate']);
        await fetchLyricsForMatchSource('qq', manual.items[0]!);
        expect(reads).toEqual(['alternate', 'removed']);
    },
);

it('retains the original chorus when playback auto-matches an already prefetched lyric', async () => {
    const provider = register('kugou', ['LYRIC_CHORUS']);
    register('qq', []);
    const song = provider.normalizeSong(track('kugou', kugouId));
    stubFetch(url => {
        if (url.pathname === '/music/v1/search/qq') {
            return Response.json({ tracks: { items: [track('qq', 'mid123')], hasMore: false } });
        }
        if (url.pathname.endsWith('/chorus')) return Response.json({ items: [{ startTime: 12345, endTime: 15900 }] });
        return Response.json({ tracks: requestRef(url).provider === 'qq' ? [borrowedTrack] : [lineTrack()] });
    });
    const own = await omni.getLyrics(song, { extensionHooks: false });
    const previousSettings = useLyricSettingsStore.getState();
    useLyricSettingsStore.setState({ autoUseBestLyric: true, preferredAlternativeLyricSource: 'qq' });
    disposers.push(() => useLyricSettingsStore.setState(previousSettings));
    const onLyrics = vi.fn<(lyrics: LyricData | null) => void>();

    await loadOnlineSongLyrics(song, {
        songKey: 'prefetched-fixture', songId: song.id, audioUrl: null, audioUrlFetchedAt: 0, audioUrlQuality: null,
        lyrics: own.lyrics, lyricRaw: null, lyricPreferenceSource: null, coverUrl: null,
    }, null, { isCurrent: () => true, onLyrics, onDone: () => {} });

    const borrowed = onLyrics.mock.lastCall?.[0];
    expect(sungLines(borrowed)?.[0]).toMatchObject({ fullText: 'Borrowed', chorusOrigin: 'source' });
    expect(borrowed?.sourceChorusRanges).toEqual(ranges);
});

it('lends NetEase ranges to a different source when the original has no lyric lines', async () => {
    const provider = register('netease', ['LYRIC_CHORUS']);
    register('qq', []);
    const song = provider.normalizeSong(track('netease', neteaseId));
    stubFetch(url => {
        if (url.pathname === '/music/v1/search/qq') {
            return Response.json({ tracks: { items: [track('qq', 'mid123')], hasMore: false } });
        }
        if (url.pathname.endsWith('/chorus')) return Response.json({ items: [{ startTime: 12345, endTime: 15900 }] });
        return Response.json({ tracks: requestRef(url).provider === 'qq' ? [borrowedTrack] : [] });
    });
    const own = await omni.getLyrics(song, { extensionHooks: false });
    expect(own).toMatchObject({ lyrics: null, isPureMusic: false, chorusRanges: ranges });
    const borrowed = await autoMatchBestLyric(song.name, 'North Shore', song.durationMs, {
        album: 'Tides', preferredSource: 'qq', providerCandidate: { providerId: 'netease', song, lyricsResult: own },
    });
    expect(borrowed).toMatchObject({ source: 'qq', lyrics: { sourceChorusRanges: ranges } });
});

it.each([200, 503])('falls back to repeated text when the optional chorus responds %s without ranges', async status => {
    const provider = register('netease', ['LYRIC_CHORUS']);
    const song = provider.normalizeSong(track('netease', neteaseId));
    stubFetch(url => url.pathname.endsWith('/chorus')
        ? Response.json(status === 200 ? { items: [] } : { error: 'upstream_unavailable' }, { status })
        : Response.json({ tracks: [lineTrack('[00:13.00]Repeated refrain\n[00:20.00]Sing it again\n[00:36.00]A verse alone\n[00:56.00]Repeated refrain\n[01:03.00]Sing it again')] }));
    const lyrics = await omni.getLyrics(song, { extensionHooks: false });
    expect(lyrics.chorusRanges).toEqual([]);
    expect(sungLines(lyrics.lyrics)?.map(line => line.chorusOrigin)).toEqual(['text', 'text', undefined, 'text', 'text']);
    expect(await omni.getChorusRanges(song)).toEqual([]);
});

it('detects repeated lines after a KuGou KRC response without native ranges', async () => {
    const provider = register('kugou', ['LYRIC_CHORUS']);
    stubFetch(url => url.pathname.endsWith('/chorus') ? Response.json({ items: [] }) : Response.json({ tracks: [{
        role: 'main', format: 'krc', content: '[13000,1000]<0,1000,0>Repeated refrain\n[16000,1000]<0,1000,0>Verse\n[19000,1000]<0,1000,0>Repeated refrain',
    }] }));
    const song = provider.normalizeSong(track('kugou', kugouId));
    const result = await omni.getLyrics(song, { extensionHooks: false });
    expect(sungLines(result.lyrics)?.map(line => line.chorusOrigin)).toEqual(['text', undefined, 'text']);
});

it('keeps instrumental, empty and failed lyric responses without a chorus request', async () => {
    const provider = register('kugou', ['LYRIC_CHORUS']);
    const fetch = stubFetch(url => {
        expect(url.pathname).toContain('/lyrics/');
        switch (requestRef(url).itemId) {
            case 'instrumental': return Response.json({ instrumental: true, tracks: [lineTrack()] });
            case 'empty': return Response.json({ instrumental: false, tracks: [] });
            default: return Response.json({ error: 'rate_limited' }, { status: 429 });
        }
    });
    const lyrics = (id: string) => omni.getLyrics(provider.normalizeSong(track('kugou', id)), { extensionHooks: false });
    expect(await lyrics('instrumental')).toMatchObject({ lyrics: null, isPureMusic: true });
    expect(await lyrics('empty')).toMatchObject({ lyrics: null, isPureMusic: false });
    await expect(lyrics('offline')).rejects.toMatchObject({ httpStatus: 429 });
    expect(fetch).toHaveBeenCalledTimes(3);
});

it('keeps the original lyric clock and the trial start in milliseconds', async () => {
    const provider = register('netease', ['PLAYBACK', 'LYRIC_CHORUS']);
    const song = provider.normalizeSong(track('netease', neteaseId));
    const previewUrl = 'https://cdn.example/preview.mp3';
    stubFetch(url => {
        if (url.pathname.includes('/play/')) return Response.json({
            status: 'TRIAL', url: previewUrl, trial: { originStartMs: 12345, originEndMs: 42345, durationMs: 30000 },
        });
        if (url.pathname.endsWith('/chorus')) return Response.json({ items: [{ startTime: 12345, endTime: 15900 }] });
        return Response.json({ tracks: [lineTrack()] });
    });
    expect(await omni.getAudioSource(song, 'standard')).toMatchObject({ preview: true, clipStartMs: 12345 });
    expect(omni.previewClipStartMsOfAudioSource(previewUrl)).toBe(12345);
    const lyrics = await omni.getLyrics(song, { extensionHooks: false });
    expect(sungLines(lyrics.lyrics)?.[0]?.startTime).toBe(13);
    expect(lyrics.lyrics?.sourceChorusRanges).toEqual(ranges);
});

it('prefers the YRC companions even when both sets use LRC, and uses the line companions on fallback', async () => {
    const provider = register('netease', []);
    const trackOf = (id: string) => provider.normalizeSong(track('netease', id));
    const lineTranslation = '[00:13.00]Line translation';
    const wordTranslation = '[00:13.00]Word translation';
    const lineRomanization = '[00:13.00]Line romanization';
    const wordRomanization = '[00:13.00]Word romanization';
    stubFetch(url => Response.json({ tracks: [
        { role: 'main', format: 'yrc', content: requestRef(url).itemId === '42' ? '[13000,1000](13000,1000,0)Words' : '[ti:Malformed]' },
        lineTrack(),
        { role: 'translation', format: 'lrc', content: wordTranslation, appliesTo: 'wordByWord' },
        { role: 'translation', format: 'lrc', content: lineTranslation },
        { role: 'romanization', format: 'lrc', content: lineRomanization },
        { role: 'romanization', format: 'lrc', content: wordRomanization, appliesTo: 'wordByWord' },
    ] }));

    const word = await omni.getLyrics(trackOf('42'), { extensionHooks: false });
    expect(word).toMatchObject({ mainText: lrc, translationText: wordTranslation, romanizationText: wordRomanization });
    expect(sungLines(word.lyrics)?.[0]).toMatchObject({ fullText: 'Words', translation: 'Word translation', romanization: 'Word romanization' });

    const line = await omni.getLyrics(trackOf('43'), { extensionHooks: false });
    expect(line).toMatchObject({ mainText: lrc, translationText: lineTranslation, romanizationText: lineRomanization });
    expect(sungLines(line.lyrics)?.[0]).toMatchObject({ fullText: 'First line', translation: 'Line translation', romanization: 'Line romanization' });
});

it('aligns a legacy YRC translation and borrows line romanization when the word track omits it', async () => {
    const provider = register('netease', []);
    const translation = '[13000,1000](13000,400,0)Word (13400,600,0)translation';
    stubFetch(() => Response.json({ tracks: [
        { role: 'main', format: 'yrc', content: '[13000,1000](13000,1000,0)Words' }, lineTrack(),
        { role: 'translation', format: 'lrc', content: '[00:13.00]Line translation' },
        { role: 'translation', format: 'yrc', content: translation },
        { role: 'romanization', format: 'lrc', content: '[00:13.00]Line romanization' },
    ] }));
    const result = await omni.getLyrics(provider.normalizeSong(track('netease', neteaseId)), { extensionHooks: false });
    expect(result.translationText).toBe(translation);
    expect(sungLines(result.lyrics)?.[0]).toMatchObject({ translation: 'Word translation', romanization: 'Line romanization' });
});

it('normalizes padded saved NetEase ids and rejects unsafe ones without a request', async () => {
    const provider = register('netease', ['LYRIC_CHORUS']);
    const knownById = getLyricSourceOwnAccess('netease')?.knownById;
    expect(knownById?.(' 001042 ')).toBe(neteaseId);
    expect(knownById?.(1042)).toBe(neteaseId);
    expect(knownById?.('9007199254740991')).toBe('9007199254740991');
    for (const id of ['000', '1e3', '-1042', '1.0', '9007199254740993', 9007199254740992, Infinity]) {
        expect(knownById?.(id)).toBeNull();
    }
    const fetch = stubFetch(url => {
        expect(requestRef(url)).toEqual(ref('netease', 'TRACK', neteaseId));
        return url.pathname.endsWith('/chorus') ? Response.json({ items: [] }) : Response.json({ tracks: [lineTrack()] });
    });
    const mapped = provider.normalizeSong(track('netease', neteaseId));
    const oldSong: SongResult = { ...mapped, sourceRef: undefined, id: ' 001042 ', sourceType: 'netease' };
    const match = await autoMatchBestLyric(mapped.name, 'North Shore', mapped.durationMs, {
        metadataCandidate: { source: 'netease', songId: oldSong.id }, exactMatchOnly: true,
    });
    expect(match).toMatchObject({ source: 'netease', id: neteaseId });
    await expect(omni.getLyrics(oldSong, { extensionHooks: false })).resolves.toMatchObject({ mainText: lrc });
    await expect(omni.getLyrics({ ...oldSong, id: '9007199254740993' })).rejects.toMatchObject({ code: 'unavailable' });
    expect(fetch).toHaveBeenCalledTimes(4);
});

it.each([['qq', 'originalName'], ['kugou', 'aliases']])('reuses the %s existing alias before asking the detail API', async (id, field) => {
    const provider = register(id, ['LYRIC_SEARCH_ALIAS']);
    const raw = track(id, 'abc', 'Tide (version)');
    const song = provider.normalizeSong({ ...raw, ...(field === 'aliases'
        ? { metadata: { aliases: [' ', raw.title, 'Tide'] } }
        : { opaqueIds: { originalName: ' Tide ' } }) });
    const fetch = stubFetch(url => {
        expect(url.pathname.endsWith('/lyric-alias')).toBe(true);
        return Response.json({ item: { title: 'Old title', artist: 'Old artist' } });
    });
    expect(await omni.getLyricSearchAlias(song)).toEqual({ song, title: 'Tide', artist: 'North Shore', album: 'Tides' });
    expect(fetch).toHaveBeenCalledTimes(0);
    expect(await omni.getLyricSearchAlias(provider.normalizeSong(raw))).toMatchObject({ title: 'Old title', artist: 'Old artist' });
    expect(fetch).toHaveBeenCalledTimes(1);
});

it('keeps the bound cloud lyric read separate from public catalog enrichment', async () => {
    const provider = register('kugou', ['LYRIC_CHORUS', 'CLOUD_LYRICS'], {
        canBind: true, canReadLibrary: true, bound: true, bindingId: 'binding-7', ownerKey: 'owner-7',
    });
    const song = provider.normalizeSong({ ...track('kugou', kugouId), ref: ref('kugou', 'CLOUD_TRACK', 'cloud-7') });
    const fetch = stubFetch((url, init) => {
        expect(url.pathname).toContain('/lyrics/');
        expect(requestRef(url)).toEqual(ref('kugou', 'CLOUD_TRACK', 'cloud-7'));
        expect(url.searchParams.get('expectedBindingId')).toBe('binding-7');
        expect(new Headers(init?.headers).get('X-Music-Expected-Owner')).toBe('owner-7');
        expect(init?.cache).toBe('no-store');
        return Response.json({ tracks: [lineTrack()] });
    });
    await expect(omni.getLyrics(song, { extensionHooks: false })).resolves.toMatchObject({ mainText: lrc });
    expect(await omni.getChorusRanges(song)).toEqual([]);
    expect(fetch).toHaveBeenCalledTimes(1);
});
