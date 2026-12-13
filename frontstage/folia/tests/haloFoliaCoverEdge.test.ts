// AGPL-3.0 · cover update edge cases beyond the sizing/identity suites.
import { describe, expect, it } from 'vitest';
import { haloCoverRenewalKey } from '../../../src/halo/haloCoverRenewal';
import { haloCoverTicketExpiry, needsHaloCoverRefresh } from '../../../src/halo/haloCoverRefresh';
import { haloCoverReadUrl, isHaloTicketedCoverUrl } from '../../../src/halo/haloProviderCovers';
import { encodeResourceRef } from '../../../src/halo/resourceRef';

const coverRef = encodeResourceRef({ provider: 'qq', serverId: null, kind: 'COVER', itemId: 'opaque:fixture' });
const ticketed = (ticket = 't1', extra = '') => `/music/v1/media/${coverRef}?ticket=${ticket}${extra}#halo-cover=qq-photo&key=${'A'.repeat(43)}&initial=300`;

describe('Halo cover update edge cases', () => {
    it('does not treat a public CDN artwork as a renewable Halo ticket', () => {
        expect(isHaloTicketedCoverUrl('https://p1.music.126.net/hash/example.jpg?param=300y300')).toBe(false);
        expect(needsHaloCoverRefresh('https://p1.music.126.net/hash/example.jpg')).toBe(false);
    });

    it('ignores an out-of-range or absent expiry hint', () => {
        expect(haloCoverTicketExpiry(null)).toBeNull();
        expect(haloCoverTicketExpiry(ticketed() + '&exp=not-a-number')).toBeNull();
        expect(haloCoverTicketExpiry(ticketed() + '&exp=9999999999999')).toBeNull();
        expect(haloCoverTicketExpiry(ticketed() + '&exp=1700000600')).toBe(1700000600000);
    });

    it('flags an expired ticket as needing a metadata-backed refresh, not a renewal', () => {
        expect(needsHaloCoverRefresh(ticketed() + '&exp=1', 1_700_000_000_000)).toBe(true);
    });

    it('renewal key ignores renewCover but keeps the ticket and requested size', () => {
        const base = ticketed('t1');
        expect(haloCoverRenewalKey(base + '&renewCover=1')).toBe(haloCoverRenewalKey(base));
        expect(haloCoverRenewalKey(ticketed('t1', '&size=600'))).not.toBe(haloCoverRenewalKey(base));
        expect(haloCoverRenewalKey(ticketed('t2'))).not.toBe(haloCoverRenewalKey(base));
    });

    it('only accepts a read-address hint that points back at a Halo COVER ticket', () => {
        expect(haloCoverReadUrl('https://cdn.example/x.jpg')).toBeNull();
        expect(haloCoverReadUrl('https://cdn.example/x.jpg#halo-cover-read=%2Fmusic%2Fv1%2Fmedia%2Fnot-a-cover')).toBeNull();
    });
});
