// @vitest-environment jsdom

import { describe, expect, it } from 'vitest';
import {
    HALO_PROVIDER_HANDOFF_KEY,
    claimHaloProviderHandoff,
    parseHaloProviderHandoff,
} from '../../../src/halo/haloProviderHandoff';

interface FakeFrame {
    frame: HTMLIFrameElement;
    slot: Record<string, unknown>;
}

function ownedFrame(folia = true): FakeFrame {
    const frame = document.createElement('iframe');
    if (folia) frame.dataset.ncmFoliaFrame = '';
    const slot = frame as unknown as Record<string, unknown>;
    return { frame, slot };
}

function descriptor(id: string, ownerKey = 'listener') {
    return {
        id,
        displayName: id,
        enabled: true,
        playbackSurface: 'audio',
        effective: { ownerKey, bindingId: null, authzEpoch: 0, serverId: null },
    };
}

function payload(items: unknown[], overrides: Record<string, unknown> = {}) {
    const now = 1_000;
    return {
        v: 1,
        ownerKey: 'listener',
        items,
        at: now,
        exp: now + 5_000,
        ...overrides,
    };
}

const visible = () => true;
const now = () => 1_000;

describe('one-shot provider handoff', () => {
    it('claims a fresh owned reply exactly once and keeps an empty list valid', async () => {
        const { frame, slot } = ownedFrame();
        slot[HALO_PROVIDER_HANDOFF_KEY] = payload([descriptor('netease')]);

        const claim = await claimHaloProviderHandoff({ frame, now, isVisible: visible });
        expect(claim?.items).toHaveLength(1);
        expect(claim?.ownerKey).toBe('listener');
        expect(HALO_PROVIDER_HANDOFF_KEY in slot).toBe(false);

        slot[HALO_PROVIDER_HANDOFF_KEY] = payload([]);
        const empty = await claimHaloProviderHandoff({ frame, now, isVisible: visible });
        expect(empty?.items).toEqual([]);
        expect(await claimHaloProviderHandoff({ frame, now, isVisible: visible })).toBeNull();
    });

    it('drops expired, future-dated, foreign-version and corrupt replies', () => {
        expect(parseHaloProviderHandoff(payload([descriptor('a')]), 6_000)).toBeNull();
        expect(parseHaloProviderHandoff(payload([descriptor('a')], { at: 3_000 }), 1_000)).toBeNull();
        expect(parseHaloProviderHandoff(payload([descriptor('a')], { v: 2 }), 1_000)).toBeNull();
        expect(parseHaloProviderHandoff(payload([{ id: ' ' }]), 1_000)).toBeNull();
        expect(parseHaloProviderHandoff(payload([{ id: 7 }]), 1_000)).toBeNull();
        expect(parseHaloProviderHandoff(payload([descriptor('a')], { items: 'no' }), 1_000)).toBeNull();
        expect(parseHaloProviderHandoff(payload([descriptor('a')], { exp: 'soon' }), 1_000)).toBeNull();
    });

    it('never reads a slot outside the owning mini-player frame', async () => {
        const foreign = ownedFrame(false);
        foreign.slot[HALO_PROVIDER_HANDOFF_KEY] = payload([descriptor('a')]);
        expect(await claimHaloProviderHandoff({ frame: foreign.frame, now, isVisible: visible })).toBeNull();
        expect(HALO_PROVIDER_HANDOFF_KEY in foreign.slot).toBe(true);

        const plain = document.createElement('iframe');
        (plain as unknown as Record<string, unknown>)[HALO_PROVIDER_HANDOFF_KEY] = payload([descriptor('a')]);
        expect(await claimHaloProviderHandoff({ frame: plain, now, isVisible: visible })).toBeNull();
    });

    it('discards the reply while the page is not visible', async () => {
        const { frame, slot } = ownedFrame();
        slot[HALO_PROVIDER_HANDOFF_KEY] = payload([descriptor('a')]);
        expect(await claimHaloProviderHandoff({ frame, now, isVisible: () => false })).toBeNull();
        expect(HALO_PROVIDER_HANDOFF_KEY in slot).toBe(false);
    });

    it('rejects incomplete, inconsistent, expired or invalidated account replies', () => {
        for (const change of [
            { at: undefined }, { at: 0 }, { at: NaN }, { exp: 6_001 }, { exp: Infinity }, { ownerKey: ' ' }, { ownerKey: undefined },
            { items: [descriptor('qq', 'other')] }, { isCurrent: () => false },
        ]) {
            expect(parseHaloProviderHandoff(payload([], change), 1_000)).toBeNull();
        }
        expect(parseHaloProviderHandoff(payload([], { exp: 60_000 }), 6_001)).toBeNull();
    });

    it('waits for an in-flight parent refresh and discards failures or timeouts', async () => {
        const { frame, slot } = ownedFrame();
        let deliver!: (value: unknown) => void;
        slot[HALO_PROVIDER_HANDOFF_KEY] = new Promise(resolve => { deliver = resolve; });
        const pending = claimHaloProviderHandoff({ frame, now, isVisible: visible, waitMs: 100 });
        deliver(payload([descriptor('a')]));
        expect((await pending)?.items).toHaveLength(1);

        const failing = ownedFrame();
        failing.slot[HALO_PROVIDER_HANDOFF_KEY] = Promise.reject(new Error('network'));
        expect(await claimHaloProviderHandoff({
            frame: failing.frame, now, isVisible: visible, waitMs: 10,
        })).toBeNull();

        const late = ownedFrame();
        late.slot[HALO_PROVIDER_HANDOFF_KEY] = new Promise(() => { /* never */ });
        expect(await claimHaloProviderHandoff({
            frame: late.frame, now, isVisible: visible, waitMs: 10,
        })).toBeNull();
        expect(HALO_PROVIDER_HANDOFF_KEY in late.slot).toBe(false);
    });

    it('deletes an unusable slot before validating so a late reply cannot be reused', async () => {
        const { frame, slot } = ownedFrame();
        slot[HALO_PROVIDER_HANDOFF_KEY] = payload([descriptor('a')], { v: 2 });
        expect(await claimHaloProviderHandoff({ frame, now, isVisible: visible })).toBeNull();
        expect(HALO_PROVIDER_HANDOFF_KEY in slot).toBe(false);
    });
});
