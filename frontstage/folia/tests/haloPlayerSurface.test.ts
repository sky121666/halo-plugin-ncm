// @vitest-environment jsdom

import { act, createElement } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
    isPlayerSurfaceVisible,
    surfaceHostDialog,
    usePlayerSurfaceVisible,
    watchPlayerSurfaceVisibility,
} from '../../../src/components/app/playerSurfaceVisibility';

// test/unit/halo/haloPlayerSurface.test.ts
// 博客小播放器把 /music 装在一个关着的 <dialog> 里点火：界面露出来之前只挂音频 decks、
// 桥接和播放服务，第一次露出来之后不再收回去（音频节点也不重建）。独立 /music 始终可见。

let dialog: HTMLDialogElement;
let frame: HTMLIFrameElement;

const flush = () => new Promise(resolve => setTimeout(resolve, 0));

beforeEach(() => {
    dialog = document.createElement('dialog');
    frame = document.createElement('iframe');
    frame.dataset.ncmFoliaFrame = '';
    dialog.appendChild(frame);
    document.body.appendChild(dialog);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
});

afterEach(() => {
    dialog.remove();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
});

describe('player surface visibility', () => {
    it('treats a top-level page as visible', () => {
        expect(isPlayerSurfaceVisible(null)).toBe(true);
    });

    it('treats a frame outside any dialog as visible', () => {
        document.body.appendChild(frame);
        expect(surfaceHostDialog(frame)).toBeNull();
        expect(isPlayerSurfaceVisible(frame)).toBe(true);
    });

    it('leaves unrelated theme dialogs in control of their own frames', () => {
        delete frame.dataset.ncmFoliaFrame;
        expect(surfaceHostDialog(frame)).toBeNull();
        expect(isPlayerSurfaceVisible(frame)).toBe(true);
    });

    it('hides a frame inside a closed dialog', () => {
        expect(surfaceHostDialog(frame)).toBe(dialog);
        expect(isPlayerSurfaceVisible(frame)).toBe(false);
    });

    it('shows the frame once the host dialog is open', () => {
        dialog.setAttribute('open', '');
        expect(isPlayerSurfaceVisible(frame)).toBe(true);
    });
});

describe('watchPlayerSurfaceVisibility', () => {
    it('reports an already visible surface once and holds it', async () => {
        dialog.setAttribute('open', '');
        const seen: boolean[] = [];
        const stop = watchPlayerSurfaceVisibility(visible => seen.push(visible), frame);
        expect(seen).toEqual([true]);
        dialog.removeAttribute('open');
        await flush();
        expect(seen).toEqual([true]);
        stop();
    });

    it('waits for the host dialog and stays revealed after it closes', async () => {
        const seen: boolean[] = [];
        const stop = watchPlayerSurfaceVisibility(visible => seen.push(visible), frame);
        expect(seen).toEqual([]);

        dialog.setAttribute('open', '');
        await flush();
        expect(seen).toEqual([true]);

        dialog.removeAttribute('open');
        await flush();
        dialog.setAttribute('open', '');
        await flush();
        expect(seen).toEqual([true]);
        stop();
    });

    it('stops watching once unsubscribed', async () => {
        const seen: boolean[] = [];
        const stop = watchPlayerSurfaceVisibility(visible => seen.push(visible), frame);
        stop();
        dialog.setAttribute('open', '');
        await flush();
        expect(seen).toEqual([]);
    });
});

describe('usePlayerSurfaceVisible', () => {
    it('mounts the pages on first reveal without replacing the audio deck', async () => {
        const frameElement = vi.spyOn(window, 'frameElement', 'get').mockReturnValue(frame);
        const container = document.createElement('div');
        document.body.appendChild(container);
        const root = createRoot(container);
        function Surface() {
            const visible = usePlayerSurfaceVisible();
            return createElement(
                'div',
                null,
                createElement('audio', { 'data-playback-deck': 'A' }),
                visible ? createElement('span', { 'data-testid': 'pages' }, 'pages') : null,
            );
        }

        try {
            await act(async () => { root.render(createElement(Surface)); });
            const deck = container.querySelector('audio');
            expect(deck).not.toBeNull();
            expect(container.querySelector('[data-testid="pages"]')).toBeNull();

            dialog.setAttribute('open', '');
            await act(async () => { await flush(); });
            expect(container.querySelector('[data-testid="pages"]')).not.toBeNull();
            // 同一份音频节点：不重建、不重启播放。
            expect(container.querySelector('audio')).toBe(deck);

            dialog.removeAttribute('open');
            await act(async () => { await flush(); });
            expect(container.querySelector('[data-testid="pages"]')).not.toBeNull();
            expect(container.querySelector('audio')).toBe(deck);
        } finally {
            await act(async () => { root.unmount(); });
            frameElement.mockRestore();
            container.remove();
        }
    });

    it('mounts the pages at once for a standalone page', async () => {
        const frameElement = vi.spyOn(window, 'frameElement', 'get').mockReturnValue(null);
        const container = document.createElement('div');
        document.body.appendChild(container);
        const root = createRoot(container);
        function Surface() {
            const visible = usePlayerSurfaceVisible();
            return createElement('span', { 'data-testid': 'pages' }, visible ? 'pages' : null);
        }

        try {
            await act(async () => { root.render(createElement(Surface)); });
            expect(container.querySelector('[data-testid="pages"]')).not.toBeNull();
        } finally {
            await act(async () => { root.unmount(); });
            frameElement.mockRestore();
            container.remove();
        }
    });
});
