// @vitest-environment jsdom
import { act, createElement } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import ScratchpadEdge from '@/components/app/scratchpad/ScratchpadEdge';
import Tooltip from '@/components/modal/settings/kit/Tooltip';
import { useHoverTooltipStore } from '@/stores/useHoverTooltipStore';

vi.mock('@/components/modal/settings/kit/kitTheme', () => ({ useSettingsKitTheme: () => ({ isDaylight: false }) }));
vi.mock('@/components/modal/settings/kit/motion', () => ({
    KIT_MOTION: { tooltipDelay: 0.4 }, kitTransition: () => ({}), useKitReducedMotion: () => true,
}));

let root: Root;
let host: HTMLDivElement;
beforeEach(() => {
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    vi.useFakeTimers();
    host = document.createElement('div');
    root = createRoot(host);
});
afterEach(() => {
    act(() => root.unmount());
    vi.useRealTimers();
    vi.unstubAllGlobals();
});

function pressHandle() {
    const onToggle = vi.fn();
    const onPositionCommit = vi.fn();
    act(() => root.render(createElement(ScratchpadEdge, {
        handleStyle: 'strip', position: 0.5, count: 0, pulsing: false, title: 'Notes',
        label: 'Notes', hint: '', handleRef: null, onToggle, onPositionCommit,
    })));
    const button = host.querySelector('button')!;
    button.setPointerCapture = vi.fn();
    const pointer = (type: string) => act(() => {
        button.dispatchEvent(new MouseEvent(type, { bubbles: true, clientY: 200 }));
    });
    pointer('pointerdown');
    return { button, pointer, onToggle, onPositionCommit };
}

it.each(['pointercancel', 'pointerup'])('handles the next click after %s during a drag', type => {
    const { button, pointer, onToggle, onPositionCommit } = pressHandle();
    act(() => { vi.advanceTimersByTime(300); });
    pointer(type);
    expect(onPositionCommit).toHaveBeenCalledOnce();
    act(() => button.click());
    expect(onToggle).toHaveBeenCalledTimes(type === 'pointercancel' ? 1 : 0);
});

it('removes the pending long press on unmount', () => {
    pressHandle();
    expect(vi.getTimerCount()).toBe(1);
    act(() => root.render(null));
    expect(vi.getTimerCount()).toBe(0);
});

function hover() {
    act(() => root.render(createElement(Tooltip, { text: 'Help', children: 'Target' })));
    act(() => { host.firstElementChild!.dispatchEvent(new MouseEvent('mouseover', { bubbles: true })); });
    expect(vi.getTimerCount()).toBeGreaterThan(0);
}

it.each(['keydown', 'scroll'])('cancels a waiting tooltip on %s', type => {
    hover();
    act(() => { window.dispatchEvent(type === 'keydown' ? new KeyboardEvent(type, { key: 'g' }) : new Event(type)); });
    act(() => { vi.advanceTimersByTime(500); });
    expect(document.querySelector('[role="tooltip"]')).toBeNull();
    expect(useHoverTooltipStore.getState().shown).toBe(0);
});

it('marks a visible tooltip until G dismisses it', () => {
    hover();
    act(() => { vi.advanceTimersByTime(500); });
    expect(useHoverTooltipStore.getState().shown).toBe(1);
    act(() => { window.dispatchEvent(new KeyboardEvent('keydown', { key: 'g' })); });
    expect(useHoverTooltipStore.getState().shown).toBe(0);
});

it('cancels a waiting tooltip on synchronous keydown in the same act before effect commit', () => {
    act(() => root.render(createElement(Tooltip, { text: 'Help', children: 'Target' })));
    act(() => {
        host.firstElementChild!.dispatchEvent(new MouseEvent('mouseover', { bubbles: true }));
        window.dispatchEvent(new KeyboardEvent('keydown', { key: 'g' }));
    });
    expect(vi.getTimerCount()).toBe(0);
    act(() => { vi.advanceTimersByTime(500); });
    expect(document.querySelector('[role="tooltip"]')).toBeNull();
    expect(useHoverTooltipStore.getState().shown).toBe(0);
});

it('clears the pending timer when a waiting tooltip unmounts', () => {
    hover();
    act(() => root.render(null));
    expect(vi.getTimerCount()).toBe(0);
    act(() => { vi.advanceTimersByTime(500); });
    expect(useHoverTooltipStore.getState().shown).toBe(0);
});

it('restores the visible tooltip count when a shown tooltip unmounts', () => {
    hover();
    act(() => { vi.advanceTimersByTime(500); });
    expect(useHoverTooltipStore.getState().shown).toBe(1);
    act(() => root.render(null));
    expect(useHoverTooltipStore.getState().shown).toBe(0);
});
