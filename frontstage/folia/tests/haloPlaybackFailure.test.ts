import 'fake-indexeddb/auto';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { createHaloOnlineProvider, registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import { encodeResourceRef } from '../../../src/halo/resourceRef';
import { createOnlineCollectionResource } from '../../../src/library/core/collection/resource/onlineCollectionResource.service';
import { onlineFailureToast } from '../../../src/components/app/playback/source/onlineFailureToast';
import {
    autoRetryDelaysMs, offersRetry, onlineFailureOf, stopsPlayback,
} from '../../../src/services/onlineMusic/failure/onlineFailureCase';
import { onlineFailureMessage } from '../../../src/services/onlineMusic/failure/onlineFailureTexts';
import { onlineRequestCooldown, resetOnlineRequestCooldowns } from '../../../src/services/onlineMusic/failure/onlineRequestCooldown';
import { omni } from '../../../src/services/onlineMusic/omni';
import { getOnlineMusicProvider, registerOnlineMusicProvider, unregisterOnlineMusicProvider } from '../../../src/services/onlineMusic/providerRegistry';
import { getSongAvailability, getSongTag, isSongUnavailable } from '../../../src/services/onlineMusic/songAvailability';
import { loadOnlineSongAudioSource } from '../../../src/services/onlinePlayback';

const providerId = 'play-fixture';
const descriptor: HaloProviderDescriptorDto = {
    id: providerId, displayName: 'Playback fixture', badge: { glyph: 'P', color: '#222222' }, order: 10,
    enabled: true, playbackSurface: 'audio', accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'FIXED_UPSTREAM',
    capabilities: ['PLAYBACK', 'CATALOG'], operations: ['PLAYBACK', 'PLAYLIST_TRACKS'],
    authFlows: [], lyricFormats: [], supportsGuestPreflight: false,
    effective: { canPublicRead: true, canBind: true, canWrite: false, bound: false },
};
const provider = createHaloOnlineProvider(descriptor);
const ref = { provider: providerId, kind: 'TRACK' as const, itemId: 'song', serverId: null };
const playPath = `/music/v1/play/${encodeResourceRef(ref)}`;
const song = provider.normalizeSong({ ref, title: 'Fixture song', availabilityHint: 'UNKNOWN' });
const collection = { providerId, id: 'list', type: 'playlist' as const, name: 'Fixture playlist' };
const titleKey = (shown: Parameters<typeof onlineFailureMessage>[0]) => onlineFailureMessage(shown, key => key).title;

beforeEach(() => registerOnlineMusicProvider(provider));
afterEach(() => {
    resetOnlineRequestCooldowns();
    unregisterOnlineMusicProvider(providerId);
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
});

function audioResponse(body: unknown, status = 200, headers?: HeadersInit, path = playPath) {
    const fetch = vi.fn(async (url: string) => {
        const request = new URL(url, 'https://halo.example.test');
        expect(request.pathname).toBe(path);
        expect(request.searchParams.get('quality')).toBe('standard');
        return Response.json(body, { status, headers });
    });
    vi.stubGlobal('fetch', fetch);
    return fetch;
}

async function audioFailure() {
    try {
        await omni.getAudioSource(song, 'standard');
    } catch (error) {
        return onlineFailureOf({ operation: 'audio', providerId }, { error });
    }
    throw new Error('Expected the playback resolve request to fail');
}

describe('Halo playback and collection failure mapping through Folia', () => {
    it.each([
        [{ error: 'auth_required' }, 401, 'sign-in-needed', 'failure.signInRequired', true, false],
        [{ error: 'auth_expired' }, 401, 'sign-in-needed', 'failure.signInNeeded', true, false],
        [{ error: 'rebind_required' }, 403, 'sign-in-needed', 'failure.signInNeeded', true, false],
        [{ error: 'forbidden' }, 403, 'access-denied', 'failure.accessDenied', true, false],
        [{ error: 'unsupported_operation' }, 404, 'unsupported', 'failure.unsupported', true, false],
        [{ error: 'upstream_unavailable' }, 503, 'unreachable', 'failure.unreachable', false, true],
        [{ status: 'UNAVAILABLE', message: 'Copyright / VIP?' }, 200, 'no-audio', 'failure.noAudio', false, false],
        [{ status: 'UNAVAILABLE', failure: { reason: 'TAKEN_DOWN' } }, 200, 'taken-down', 'status.songUnavailable', false, false],
        [{ status: 'UNAVAILABLE', failure: { reason: 'SUBSCRIPTION_REQUIRED' } }, 200, 'subscription-required', 'status.songSubscriptionRequired', true, false],
        [{ status: 'UNAVAILABLE', failure: { reason: 'REGION_RESTRICTED' } }, 200, 'region-restricted', 'status.songRegionRestricted', true, false],
    ])('maps %j with HTTP %s to the corresponding actions', async (body, status, expectedCase, title, stops, retry) => {
        audioResponse(body, status);
        const shown = await audioFailure();
        expect(shown.case).toBe(expectedCase);
        expect(titleKey(shown)).toBe(title);
        expect(stopsPlayback(shown)).toBe(stops);
        expect(offersRetry(shown)).toBe(retry);
    });

    it('does not turn a possible subscription cause into a playback restriction', async () => {
        audioResponse({ status: 'UNAVAILABLE', failure: { reason: 'NO_AUDIO', likelyCause: 'SUBSCRIPTION' } });
        const shown = await audioFailure();
        expect(shown).toMatchObject({ case: 'no-audio', facts: { likelyCause: 'subscription' } });
        expect(onlineFailureMessage(shown, key => key).note).toBe('failure.noteMaybeSubscription');
        expect(stopsPlayback(shown)).toBe(false);
        expect(getSongAvailability(song)).toEqual({ state: 'unknown' });
    });

    it.each([
        { id: 'kugou', body: { error: 'protocol_error', upstreamCode: 42701 }, status: 502,
            expected: 'refused', quote: '42701', note: 'failure.noteRetryLater', offersManualRetry: true, stops: false },
        { id: 'kugou', body: { status: 'UNAVAILABLE', failure: { reason: 'NO_AUDIO', upstreamCode: 3, likelyCause: 'SIGN_IN' } },
            status: 200, expected: 'no-audio', quote: '3', note: 'failure.noteMaybeSignIn', offersManualRetry: false, stops: false },
        { id: 'netease', body: { status: 'UNAVAILABLE', failure: { reason: 'NO_AUDIO', upstreamCode: -701 } }, status: 200,
            expected: 'no-audio', quote: '-701', offersManualRetry: false, stops: false },
        { id: 'qq', body: { error: 'protocol_error', upstreamCode: 42702 }, status: 502,
            expected: 'refused', quote: '42702', note: 'failure.noteRetryLater', offersManualRetry: true, stops: false },
        { id: 'qq', body: { error: 'rebind_required', upstreamCode: 104401 }, status: 403,
            expected: 'sign-in-needed', quote: '104401', note: 'failure.noteSignIn', offersManualRetry: false, stops: true },
    ])('honours registered $id playback failure $expected without automatic retry', async ({
        id, body, status, expected, quote, note, offersManualRetry, stops,
    }) => {
        const unregister = registerHaloOnlineProvider({ ...descriptor, id });
        try {
            const trackRef = { ...ref, provider: id };
            const track = getOnlineMusicProvider(id)!.normalizeSong({ ref: trackRef, title: 'Fixture song' });
            const fetch = audioResponse(body, status, undefined, `/music/v1/play/${encodeResourceRef(trackRef)}`);
            const retry = { isCurrent: () => true, sleep: vi.fn(async () => {}) };
            const result = await loadOnlineSongAudioSource(track, 'standard', null, { bypassMediaCache: true, retry });
            expect(result.kind).toBe('unavailable');
            if (result.kind !== 'unavailable') throw new Error('Expected the playback resolve request to fail');
            const shown = result.failure;
            expect(shown.case).toBe(expected);
            const toast = onlineFailureToast(shown, key => key);
            expect(toast.quote).toEqual({ text: quote });
            expect(toast.note).toBe(note);
            expect(offersRetry(shown)).toBe(offersManualRetry);
            expect(stopsPlayback(shown)).toBe(stops);
            expect(fetch).toHaveBeenCalledTimes(1);
            expect(retry.sleep).not.toHaveBeenCalled();
        } finally {
            unregister();
        }
    });

    it.each([
        ['SUBSCRIPTION', 'failure.noteMaybeSubscription'],
        ['PURCHASE', 'failure.noteMaybePurchase'],
        [null, undefined],
    ])('shows a possible %s cause without changing the entitlement refusal', async (likelyCause, note) => {
        audioResponse({ status: 'UNAVAILABLE', failure: { reason: 'ENTITLEMENT_REQUIRED', likelyCause, upstreamCode: -110 } });
        const shown = await audioFailure();
        const toast = onlineFailureToast(shown, key => key);
        expect(shown.case).toBe('entitlement-required');
        expect(toast.text).toBe('status.songEntitlementRequired');
        expect(toast.note).toBe(note);
        expect(toast.quote).toEqual({ text: '-110' });
        expect(stopsPlayback(shown)).toBe(true);
        expect(offersRetry(shown)).toBe(false);
        expect(autoRetryDelaysMs(shown)).toEqual([]);
    });

    it('uses a Retry-After header to pause subsequent playback requests without polling', async () => {
        const fetch = audioResponse({ error: 'rate_limited' }, 429, { 'Retry-After': '7' });
        const retry = { isCurrent: () => true, sleep: vi.fn(async () => {}) };
        const first = await loadOnlineSongAudioSource(song, 'standard', null, { bypassMediaCache: true, retry });
        expect(first).toMatchObject({ kind: 'unavailable', failure: { case: 'retry-later', facts: { retryAfterMs: 7000 } } });
        expect(onlineRequestCooldown(providerId, 'play')?.remainingMs).toBeGreaterThan(0);
        const second = await loadOnlineSongAudioSource(song, 'standard', null, { bypassMediaCache: true, retry });
        expect(second).toMatchObject({ kind: 'unavailable', failure: { case: 'retry-later' } });
        expect(fetch).toHaveBeenCalledTimes(1);
        expect(retry.sleep).not.toHaveBeenCalled();
    });

    it('retries the same playback request after a temporary failure and plays the returned full stream', async () => {
        const url = 'https://media.example.test/recovered.m4a';
        const fetch = audioResponse({ status: 'FULL', url, actualQuality: 'standard' });
        fetch.mockResolvedValueOnce(Response.json({ error: 'upstream_unavailable' }, { status: 503 }));
        const retry = { isCurrent: () => true, sleep: vi.fn(async (_ms: number) => {}), onRetrying: vi.fn() };

        const result = await loadOnlineSongAudioSource(song, 'standard', null, { bypassMediaCache: true, retry });
        expect(result).toMatchObject({ kind: 'ok', audioSrc: url, preview: false });
        expect(fetch).toHaveBeenCalledTimes(2);
        expect(retry.sleep).toHaveBeenCalledExactlyOnceWith(1000);
        expect(retry.onRetrying).toHaveBeenCalledWith(expect.objectContaining({ case: 'unreachable' }), 1);
    });

    it('applies the legacy JSON error envelope and the new resolution delay without inventing an HTTP status', async () => {
        audioResponse({ error: 'rate_limited', retryAfterSeconds: 7 }, 429);
        expect(await audioFailure()).toMatchObject({ case: 'retry-later', facts: { httpStatus: 429, retryAfterMs: 7000 } });
        audioResponse({ status: 'RATE_LIMITED', failure: { reason: 'RATE_LIMITED', retryAfterSeconds: 4 } });
        const resolution = await audioFailure();
        expect(resolution).toMatchObject({ case: 'retry-later', facts: { retryAfterMs: 4000 } });
        expect(resolution.facts.httpStatus).toBeUndefined();
        audioResponse({ status: 'UPSTREAM_ERROR' });
        expect(autoRetryDelaysMs(await audioFailure())).toEqual([1000, 3000]);
    });

    it('only treats explicitly marked catalogue songs as taken down', () => {
        const availability = (availabilityHint: string) => getSongAvailability(
            provider.normalizeSong({ ref, title: 'Fixture song', availabilityHint }),
        );
        expect(availability('VIP_OR_PAID')).toEqual({ state: 'unknown', reason: 'restricted' });
        expect(availability('UNAVAILABLE')).toEqual({ state: 'unknown' });
        expect(availability('TAKEN_DOWN')).toEqual({ state: 'unavailable', reason: 'taken-down' });
    });

    it('uses the literal NetEase fee and the confirmed takedown label in the song row', () => {
        const netease = createHaloOnlineProvider({ ...descriptor, id: 'netease' });
        registerOnlineMusicProvider(netease);
        try {
            const track = { ref: { ...ref, provider: 'netease' }, title: 'Fixture song', opaqueIds: { fee: '4' },
                metadata: { availabilityLabel: ' 版权到期 ' } };
            const removed = netease.normalizeSong({ ...track, availabilityHint: 'TAKEN_DOWN' });
            expect(getSongAvailability(removed)).toEqual({ state: 'unavailable', reason: 'taken-down', label: '版权到期' });
            expect(getSongTag(removed, { unavailable: '已下架', video: '视频' })).toBe('版权到期');
            const restricted = netease.normalizeSong({ ...track, availabilityHint: 'UNAVAILABLE' });
            expect(restricted.fee).toBe(4);
            expect(getSongAvailability(restricted)).toEqual({ state: 'unknown', reason: 'restricted' });
            expect(isSongUnavailable(restricted)).toBe(false);
            expect(getSongTag(restricted, { unavailable: '已下架', video: '视频' })).toBe('');
            const free = netease.normalizeSong({ ...track, availabilityHint: 'FREE_FULL', opaqueIds: { fee: '0' } });
            expect(getSongAvailability(free)).toEqual({ state: 'playable' });
        } finally {
            unregisterOnlineMusicProvider(netease.id);
        }
    });

    it('keeps an incomplete success or an unknown failure reason out of the known refusals', async () => {
        audioResponse({ status: 'FULL' });
        expect(await audioFailure()).toMatchObject({ case: 'unknown' });
        audioResponse({ status: 'UNAVAILABLE', failure: { reason: 'FUTURE_REASON', likelyCause: 'unverified' } });
        const shown = await audioFailure();
        expect(shown.case).toBe('unknown');
        expect(shown.facts.likelyCause).toBeUndefined();
    });

    it.each([
        ['forbidden', 'access-denied'], ['not_public', 'not-public'], ['unsupported_operation', 'unsupported'],
    ])('keeps collection %s distinct through the collection read path', async (error, expected) => {
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            expect(new URL(url, 'https://halo.example.test').pathname).toContain('/music/v1/catalog/');
            return Response.json({ error }, { status: error === 'unsupported_operation' ? 404 : 403 });
        }));
        const result = await omni.getCollectionTracks(collection, { offset: 0, limit: 50 }).catch(cause => (
            onlineFailureOf({ operation: 'collection', providerId }, { error: cause })
        ));
        expect(result).toMatchObject({ case: expected });
    });

    it.each([
        ['bound QQ favorite', 'qq', true, 403, { error: 'not_public' }, 'not-public', 'playlist.loadNotPublic'],
        ['guest QQ shell', 'qq', false, 404, { error: 'not_found' }, 'unknown', 'playlist.loadFailedPlain'],
        ['QQ refusal', 'qq', false, 502, { error: 'protocol_error', upstreamCode: 555 }, 'refused', 'failure.refused'],
        ['KuGou access denial', 'kugou', false, 403, { error: 'forbidden' }, 'access-denied', 'failure.accessDenied'],
        ['KuGou refusal', 'kugou', false, 502, { error: 'protocol_error', upstreamCode: 34201 }, 'refused', 'failure.refused'],
        ['KuGou malformed response', 'kugou', false, 502, { error: 'protocol_error' }, 'unreachable', 'failure.unreachable'],
    ] as const)('shows %s through the collection resource and the Grid view formatter', async (_, sourceId, bound, status, body, expected, title) => {
        const bindingId = 'current-binding';
        const source = createHaloOnlineProvider({
            ...descriptor, id: sourceId,
            effective: { ...descriptor.effective, bound, bindingId: bound ? bindingId : null },
        }, { authenticated: bound });
        const list = { ...collection, providerId: sourceId, source: 'online' as const, id: '123',
            // Stale locally held privacy metadata cannot prove what a fresh forbidden reply means.
            providerData: bound || sourceId === 'kugou' ? { isPrivate: true } : undefined,
        };
        const collectionRef = { provider: sourceId, kind: 'PLAYLIST' as const, itemId: list.id, serverId: null };
        vi.stubGlobal('fetch', vi.fn(async (url: string) => {
            const request = new URL(url, 'https://halo.example.test');
            expect(request.pathname).toBe(`/music/v1/catalog/${encodeResourceRef(collectionRef)}`);
            expect(request.searchParams.get('expectedBindingId')).toBe(bound ? bindingId : null);
            return Response.json(body, { status });
        }));
        registerOnlineMusicProvider(source);
        const resource = createOnlineCollectionResource(list.id, {
            getCollectionTracks: omni.getCollectionTracks,
            getCollectionDetail: async () => null,
            getPersonalFm: async () => [],
            getDailySongs: async () => [],
            readCache: async () => ({ tracks: [], snapshotTime: 0, schemaVersion: 0 }),
            writeCache: async () => {},
        });
        try {
            resource.ensure(list, {});
            await vi.waitFor(() => expect(resource.getSnapshot().status).toBe('error'));
            const error = resource.getSnapshot().error;
            expect(error?.kind).toBe(expected === 'not-public' ? 'not-public' : 'generic');
            const shown = onlineFailureOf({ operation: 'collection', providerId: sourceId }, { error: error?.cause });
            expect(shown.case).toBe(expected);
            expect(titleKey(shown)).toBe(title);
            if ('upstreamCode' in body) {
                expect(onlineFailureMessage(shown, key => key).quote).toEqual({ text: String(body.upstreamCode) });
                expect(offersRetry(shown)).toBe(true);
            }
        } finally {
            resource.dispose();
            unregisterOnlineMusicProvider(sourceId);
        }
    });

    it('reads legacy full and trial replies without adding a start for an unknown trial offset', async () => {
        audioResponse({ status: 'FULL', url: 'https://media.example.test/full.m4a', actualQuality: 'exhigh' });
        expect(await omni.getAudioSource(song, 'standard')).toMatchObject({ preview: false, quality: 'high' });
        audioResponse({ status: 'TRIAL', url: 'https://media.example.test/trial.m4a', actualQuality: 'exhigh',
            trial: { originStartMs: 12000, originEndMs: 42000, durationMs: 30000 } });
        expect(await omni.getAudioSource(song, 'standard')).toMatchObject({ preview: true, clipStartMs: 12000, clipDurationMs: 30000 });
        audioResponse({ status: 'TRIAL', url: 'https://media.example.test/trial-unknown.m4a', actualQuality: 'exhigh',
            trial: { originStartMs: null, originEndMs: null, durationMs: 30000 } });
        const trial = await omni.getAudioSource(song, 'standard');
        expect(trial).toMatchObject({ preview: true, clipDurationMs: 30000 });
        expect(trial?.clipStartMs).toBeUndefined();
    });
});
