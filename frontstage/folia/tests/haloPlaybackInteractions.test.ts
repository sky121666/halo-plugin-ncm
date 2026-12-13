// @vitest-environment jsdom

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
    createAudioOwnershipCoordinator,
    type ChannelLike,
    type StorageLike,
} from '../../../src/halo/haloAudioOwnership';
import { clampHaloTrialPosition, reachedHaloTrialEnd } from '../../../src/halo/haloTrialPlayback';

class MemoryBus {
    private readonly peers = new Set<(ev: { data: unknown }) => void>();
    constructor(private readonly async = false) {}

    createChannel(): ChannelLike {
        const listeners = new Set<(ev: { data: unknown }) => void>();
        const dispatch = (ev: { data: unknown }) => { listeners.forEach(fn => fn(ev)); };
        this.peers.add(dispatch);
        return {
            postMessage: (data) => {
                this.peers.forEach(peer => {
                    if (peer === dispatch) return;
                    if (this.async) queueMicrotask(() => peer({ data }));
                    else peer({ data });
                });
            },
            addEventListener: (_t, fn) => { listeners.add(fn); },
            removeEventListener: (_t, fn) => { listeners.delete(fn); },
            close: () => { this.peers.delete(dispatch); listeners.clear(); },
        };
    }
}

class MemoryStorage implements StorageLike {
    private readonly map = new Map<string, string>();
    getItem(k: string) { return this.map.get(k) ?? null; }
    setItem(k: string, v: string) { this.map.set(k, v); }
    removeItem(k: string) { this.map.delete(k); }
}

afterEach(() => { vi.restoreAllMocks(); });

describe('试听边界补充', () => {
    it('零长度片段在起播瞬间即结束', () => {
        expect(clampHaloTrialPosition(5, 0)).toBe(0);
        expect(reachedHaloTrialEnd({ currentTime: 0, duration: 200, paused: false, ended: false }, 0)).toBe(0);
    });

    it('当前时间超过片段终点仍钳制在终点', () => {
        expect(reachedHaloTrialEnd({ currentTime: 999, duration: 200, paused: false, ended: false }, 60)).toBe(60);
    });

    it('未知终点不结束且短文件交给原生结束', () => {
        expect(reachedHaloTrialEnd({ currentTime: 60, duration: 60, paused: false, ended: false })).toBeUndefined();
        expect(reachedHaloTrialEnd({ currentTime: 30, duration: 200, paused: false, ended: false }, undefined)).toBeUndefined();
    });
});

describe('跨标签独占补充', () => {
    it.each([
        ['a-tab', 'b-tab'],
        ['z-tab', 'c-tab'],
    ])('同一毫秒内两个独立标签(%s / %s)同时起播只保留一个持有者', async (idA, idB) => {
        vi.spyOn(Date, 'now').mockReturnValue(1_000_000);
        // 第二个标签用独立模块实例，模拟真实浏览器各自独立的 globalSeq。
        vi.resetModules();
        const { createAudioOwnershipCoordinator: createInOtherTab } = await import('../../../src/halo/haloAudioOwnership');

        const bus = new MemoryBus(true);
        const storage = new MemoryStorage();
        const aYields: string[] = [];
        const bYields: string[] = [];
        const a = createAudioOwnershipCoordinator({
            source: 'folia', tabId: idA, channel: bus.createChannel(), storage,
            onYield: w => aYields.push(w.tabId),
        });
        const b = createInOtherTab({
            source: 'mini-player', tabId: idB, channel: bus.createChannel(), storage,
            onYield: w => bYields.push(w.tabId),
        });

        a.claim();
        b.claim();
        await Promise.resolve(); // 让模拟的异步消息投递完成

        const owners = [a.isOwner(), b.isOwner()].filter(Boolean).length;
        expect(owners, `aYielded=${aYields} bYielded=${bYields}`).toBe(1);

        a.dispose();
        b.dispose();
    });
});

it.each(['pause', 'ended', 'emptied'])('releases audio on %s only once both decks stop', async event => {
    const { bindAudioOwnershipLifecycle } = await import('../../../src/halo/haloAudioOwnership');
    const handle = createAudioOwnershipCoordinator({
        source: 'folia', storage: null, channel: null, onYield: vi.fn(),
    });
    const unbind = bindAudioOwnershipLifecycle(handle);
    const a = document.createElement('audio');
    const b = document.createElement('audio');
    document.body.append(a, b);
    const paused = (el: HTMLAudioElement, value: boolean) => {
        vi.spyOn(el, 'paused', 'get').mockReturnValue(value);
        el.dispatchEvent(new Event(value ? event : 'play'));
    };
    try {
        paused(a, false);
        paused(b, false);
        paused(a, true);
        expect(handle.isOwner()).toBe(true);
        paused(b, true);
        expect(handle.isOwner()).toBe(false);
        paused(a, false);
        window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }));
        expect(handle.isOwner()).toBe(false);
        window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }));
        expect(handle.isOwner()).toBe(true);
        window.dispatchEvent(new PageTransitionEvent('pagehide'));
        expect(handle.isOwner()).toBe(false);
        paused(a, false);
        expect(handle.isOwner()).toBe(false);
    } finally {
        unbind();
        handle.dispose();
        a.remove();
        b.remove();
    }
});
