// AGPL-3.0 · Halo's published featured playlists and home navigation.

import { useCallback, useEffect, useMemo } from 'react';
import type { LibraryHomeCard, LibraryHomeOpenCollection } from '../library/core/home/homeModel.contract';
import type { LibraryHomeExtraTab } from '../library/core/suite/suite.contract';
import { hasHaloRuntimeConfig } from './haloApi';
import { buildOnlineCollectionDescriptor, rememberHaloPlayedPlaylist } from './haloDirectAndSession';
import {
    HALO_FEATURED_TAB_ID,
    loadHaloFeaturedPlaylists,
    noteHaloUserSelectedTab,
    setHaloFeaturedTabActive,
    useHaloFeaturedState,
} from './haloFeaturedStore';
import { decodeResourceRef } from './resourceRef';

const FEATURED_LABEL = '精选';

export function useHaloFeaturedHome(onOpenCollection?: LibraryHomeOpenCollection) {
    const enabled = hasHaloRuntimeConfig();
    const state = useHaloFeaturedState();

    useEffect(() => {
        if (!enabled || state.loaded) return;
        void loadHaloFeaturedPlaylists();
    }, [enabled, state.loaded]);

    const deactivate = useCallback((markUserChoice = true) => {
        if (markUserChoice) noteHaloUserSelectedTab();
        setHaloFeaturedTabActive(false);
    }, []);

    const items = useMemo(() => state.items.flatMap<LibraryHomeCard>(item => item.encodedRef ? [{
        id: item.encodedRef,
        name: item.title || '精选歌单',
        coverUrl: item.coverUrl || undefined,
        description: item.description || undefined,
        trackCount: typeof item.trackCount === 'number' ? item.trackCount : undefined,
        type: 'playlist',
    }] : []), [state.items]);
    const isActive = enabled && state.active && items.length > 0;

    const extraTab = useMemo<LibraryHomeExtraTab | null>(() => {
        if (!enabled || items.length === 0) return null;
        return {
            id: HALO_FEATURED_TAB_ID,
            label: FEATURED_LABEL,
            active: isActive,
            select: () => {
                noteHaloUserSelectedTab();
                setHaloFeaturedTabActive(true);
            },
        };
    }, [enabled, isActive, items.length]);

    const openItem = useCallback((id: LibraryHomeCard['id']) => {
        if (!onOpenCollection) return;
        const picked = state.items.find(item => item.encodedRef === id);
        if (!picked?.encodedRef) return;
        try {
            const ref = decodeResourceRef(picked.encodedRef);
            rememberHaloPlayedPlaylist(picked.encodedRef, false);
            onOpenCollection(buildOnlineCollectionDescriptor(ref, picked));
        } catch {
            // Ignore malformed refs.
        }
    }, [onOpenCollection, state.items]);

    return {
        items,
        isActive,
        extraTab,
        label: FEATURED_LABEL,
        emptyMessage: '暂无站长精选歌单',
        deactivate,
        openItem,
    };
}
