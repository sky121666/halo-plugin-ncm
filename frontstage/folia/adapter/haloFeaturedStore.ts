// AGPL-3.0 · Shared reactive store for published Halo featured playlists & smart first-visit landing

import { useSyncExternalStore } from 'react';
import {
    fetchHaloFeatured,
    hasHaloRuntimeConfig,
    type HaloFeaturedPlaylistDto,
    type HaloProviderDescriptorDto,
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

/** Showcase permits published resources with a server and ref. Search and Explore use the public catalog. */
export function canHaloReadPublicCatalog(desc: HaloProviderDescriptorDto): boolean {
    return desc.enabled
        && (!desc.playbackSurface || desc.playbackSurface === 'audio')
        && desc.accessModel === 'PUBLIC_GUEST_AND_ACCOUNT'
        && desc.effective?.canPublicRead === true;
}

export function canHaloProviderPublicExplore(providerId: string): boolean {
    const desc = getHaloProviderDescriptor(providerId);
    return Boolean(desc && canHaloReadPublicCatalog(desc) && (desc.operations
        ? desc.operations.some(operation => operation === 'EXPLORE_HOME' || operation === 'EXPLORE_FEED')
        : desc.capabilities?.includes('EXPLORE')));
}

export type SmartLandingChoice = 'featured' | 'explore' | 'online' | 'folia' | 'local' | 'keep';

/**
 * Pure decision rule for smart first-visit homepage landing on `/music`:
 * - Never overrides a manual tab choice made in the current session.
 * - Triggers when `last_home_view_tab` was unset, the stored tab is hidden by backend settings,
 *   or an unbound visitor would otherwise land on the login wall.
 * - Honors explicit backend `defaultHomeTab` when set (`featured` / `online` / `folia` / `local`).
 * - For `auto`: prefers published `精选` when available, otherwise `online` when bound or `explore` for guests.
 */
export function resolveSmartLandingTarget(input: {
    hadStoredTab: boolean;
    userPickedInSession: boolean;
    currentTab: string;
    hasFeatured: boolean;
    hasBoundProvider: boolean;
    activeSupportsExplore: boolean;
    defaultHomeTab?: 'auto' | 'featured' | 'online' | 'folia' | 'local';
    showMyPlaylistsTab?: boolean;
    showLocalTab?: boolean;
}): SmartLandingChoice {
    if (input.userPickedInSession) return 'keep';
    const showFolia = input.showMyPlaylistsTab !== false;
    const showLocal = input.showLocalTab !== false;
    const currentIsHidden = (!showFolia && input.currentTab === 'folia')
        || (!showLocal && input.currentTab === 'local');
    const wouldHitLoginWall = !input.hasBoundProvider
        && (input.currentTab === 'playlist' || input.currentTab === 'albums' || input.currentTab === 'radio');

    if (!input.hadStoredTab || currentIsHidden || wouldHitLoginWall) {
        const pref = input.defaultHomeTab ?? 'auto';
        if (pref === 'featured' && input.hasFeatured) return 'featured';
        if (pref === 'folia' && showFolia) return 'folia';
        if (pref === 'local' && showLocal) return 'local';
        if (pref === 'online') {
            if (input.hasBoundProvider) return 'online';
            if (input.activeSupportsExplore) return 'explore';
        }
        if (input.hasFeatured) return 'featured';
        if (!input.hasBoundProvider && input.activeSupportsExplore) return 'explore';
        if (pref !== 'auto' && input.hasBoundProvider) return 'online';
    }
    return 'keep';
}

export function resetHaloFeaturedStoreForTests(): void {
    inFlight = null;
    state = { items: [], loaded: false, active: false, userPickedTab: false };
    listeners.clear();
}
