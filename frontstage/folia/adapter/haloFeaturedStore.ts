// AGPL-3.0 · Shared reactive store for published Halo featured playlists & smart first-visit landing

import { useSyncExternalStore } from 'react';
import {
    fetchHaloFeatured,
    hasHaloRuntimeConfig,
    type HaloFeaturedPlaylistDto,
} from './haloApi';
import { getHaloProviderDescriptor } from './haloAuthFlows';

export const HALO_FEATURED_TAB_ID = 'halo-featured';

export interface HaloFeaturedState {
    items: HaloFeaturedPlaylistDto[];
    loaded: boolean;
    active: boolean;
    userPickedTab: boolean;
}

let state: HaloFeaturedState = {
    items: [],
    loaded: false,
    active: false,
    userPickedTab: false,
};
let inFlight: Promise<HaloFeaturedPlaylistDto[]> | null = null;
const listeners = new Set<() => void>();

function emit(next: HaloFeaturedState): void {
    state = next;
    listeners.forEach(fn => {
        try { fn(); } catch { /* isolate */ }
    });
}

export function getHaloFeaturedState(): HaloFeaturedState {
    return state;
}

export function subscribeHaloFeatured(listener: () => void): () => void {
    listeners.add(listener);
    return () => { listeners.delete(listener); };
}

export function useHaloFeaturedState(): HaloFeaturedState {
    return useSyncExternalStore(subscribeHaloFeatured, getHaloFeaturedState, getHaloFeaturedState);
}

export function noteHaloUserSelectedTab(): void {
    if (!state.userPickedTab) {
        emit({ ...state, userPickedTab: true });
    }
}

export function hasHaloUserSelectedTab(): boolean {
    return state.userPickedTab;
}

export function setHaloFeaturedTabActive(active: boolean): void {
    const nextActive = active && state.items.length > 0;
    if (state.active !== nextActive) {
        emit({ ...state, active: nextActive });
    }
}

export function isHaloFeaturedTabActive(): boolean {
    return state.active && state.items.length > 0;
}

/** Fetches and caches published site featured playlists (deduped across boot & Grid3D mount). */
export async function loadHaloFeaturedPlaylists(force = false): Promise<HaloFeaturedPlaylistDto[]> {
    if (!hasHaloRuntimeConfig()) return [];
    if (!force && state.loaded) return state.items;
    if (!force && inFlight) return inFlight;

    const req = fetchHaloFeatured()
        .then(list => {
            const published = list
                .filter(item => Boolean(item.encodedRef) && item.published !== false)
                .slice()
                .sort((a, b) => (a.order ?? 100) - (b.order ?? 100));
            emit({
                ...state,
                items: published,
                loaded: true,
                active: state.active && published.length > 0,
            });
            return published;
        })
        .catch(() => {
            emit({ ...state, loaded: true });
            return state.items;
        })
        .finally(() => {
            if (inFlight === req) inFlight = null;
        });

    inFlight = req;
    return req;
}

/** True when an unbound guest can browse the provider's explore feed without hitting a login wall. */
export function canHaloProviderPublicExplore(providerId: string): boolean {
    if (!providerId) return false;
    const desc = getHaloProviderDescriptor(providerId);
    if (!desc || !desc.enabled) return false;
    return Boolean(desc.effective?.canPublicRead && (desc.capabilities ?? []).includes('EXPLORE'));
}

/**
 * Pure decision rule for smart first-visit homepage landing on `/music`:
 * - Never overrides a manual tab choice made in the current session.
 * - Triggers when `last_home_view_tab` was unset OR an unbound visitor would otherwise land on the login wall.
 * - Prefers the site's published `精选` 3D card tab when available; otherwise falls back to `'explore'`
 *   when no provider is bound and the active online provider supports `EXPLORE`.
 */
export function resolveSmartLandingTarget(input: {
    hadStoredTab: boolean;
    userPickedInSession: boolean;
    currentTab: string;
    hasFeatured: boolean;
    hasBoundProvider: boolean;
    activeSupportsExplore: boolean;
}): 'featured' | 'explore' | 'keep' {
    if (input.userPickedInSession) return 'keep';
    const wouldHitLoginWall = !input.hasBoundProvider
        && (input.currentTab === 'playlist' || input.currentTab === 'albums' || input.currentTab === 'radio');
    if (!input.hadStoredTab || wouldHitLoginWall) {
        if (input.hasFeatured) return 'featured';
        if (!input.hasBoundProvider && input.activeSupportsExplore) return 'explore';
    }
    return 'keep';
}

export function resetHaloFeaturedStoreForTests(): void {
    inFlight = null;
    state = { items: [], loaded: false, active: false, userPickedTab: false };
    listeners.clear();
}
