// AGPL-3.0 · Halo's published featured playlists and home navigation.

import { useCallback, useEffect, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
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

export function useHaloFeaturedHome(onOpenCollection?: LibraryHomeOpenCollection) {
    const enabled = hasHaloRuntimeConfig();
    const state = useHaloFeaturedState();
    const { t } = useTranslation();

    const featuredLabel = t('home.featuredTab', { defaultValue: '精选' });
    const fallbackTitle = t('home.featuredFallbackTitle', { defaultValue: '精选歌单' });
    const emptyMessage = t('home.featuredEmpty', { defaultValue: '暂无站长精选歌单' });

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
        name: item.title || fallbackTitle,
        coverUrl: item.coverUrl || undefined,
        description: item.description || undefined,
        trackCount: typeof item.trackCount === 'number' ? item.trackCount : undefined,
        type: 'playlist',
    }] : []), [fallbackTitle, state.items]);
    const isActive = enabled && state.active && items.length > 0;

    const extraTab = useMemo<LibraryHomeExtraTab | null>(() => {
        if (!enabled || items.length === 0) return null;
        return {
            id: HALO_FEATURED_TAB_ID,
            label: featuredLabel,
            active: isActive,
            select: () => {
                noteHaloUserSelectedTab();
                setHaloFeaturedTabActive(true);
            },
        };
    }, [enabled, featuredLabel, isActive, items.length]);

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
        label: featuredLabel,
        emptyMessage,
        deactivate,
        openItem,
    };
}
