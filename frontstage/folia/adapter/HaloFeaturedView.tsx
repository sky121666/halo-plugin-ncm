// AGPL-3.0 · Native 3D cover-card stage tab (`精选`) for published Halo FeaturedPlaylists

import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { OnlineGridViewCollectionDescriptor } from '../library/core/collection/collection.contract';
import type { LibraryDeclaredActions, LibraryHomeExtraTab } from '../library/core/suite/suite.contract';
import DesktopGrid3DSurface from '../library/suites/grid/home/DesktopGrid3DSurface';
import type { Grid3DSliderItem } from '../library/suites/grid/home/Grid3DSlider';
import type { Theme } from '../types';
import { hasHaloRuntimeConfig, type HaloFeaturedPlaylistDto } from './haloApi';
import { buildOnlineCollectionDescriptor, rememberHaloPlayedPlaylist } from './haloDirectAndSession';
import {
    HALO_FEATURED_TAB_ID,
    loadHaloFeaturedPlaylists,
    noteHaloUserSelectedTab,
    setHaloFeaturedTabActive,
    useHaloFeaturedState,
} from './haloFeaturedStore';
import { decodeResourceRef } from './resourceRef';

export { HALO_FEATURED_TAB_ID, canHaloProviderPublicExplore } from './haloFeaturedStore';

export interface HaloFeaturedHomeHandle {
    items: readonly HaloFeaturedPlaylistDto[];
    isActive: boolean;
    extraTab: LibraryHomeExtraTab | null;
    deactivate: (markUserChoice?: boolean) => void;
}

/** Provides the top-level `精选` extraTab & active state for `Grid3D` when published featured playlists exist. */
export function useHaloFeaturedHome(): HaloFeaturedHomeHandle {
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

    const isActive = enabled && state.active && state.items.length > 0;

    const extraTab = useMemo<LibraryHomeExtraTab | null>(() => {
        if (!enabled || state.items.length === 0) return null;
        return {
            id: HALO_FEATURED_TAB_ID,
            label: '精选',
            active: isActive,
            select: () => {
                noteHaloUserSelectedTab();
                setHaloFeaturedTabActive(true);
            },
        };
    }, [enabled, isActive, state.items.length]);

    return {
        items: state.items,
        isActive,
        extraTab,
        deactivate,
    };
}

export interface HaloFeaturedViewProps {
    items: readonly HaloFeaturedPlaylistDto[];
    theme: Theme;
    isDaylight: boolean;
    isInteractive?: boolean;
    hasFloatingPlayer?: boolean;
    onOpenGridView?: (collection: OnlineGridViewCollectionDescriptor) => void;
    declaredHomeActions?: LibraryDeclaredActions;
}

export const HaloFeaturedView: React.FC<HaloFeaturedViewProps> = ({
    items,
    theme,
    isDaylight,
    isInteractive = true,
    hasFloatingPlayer = false,
    onOpenGridView,
    declaredHomeActions,
}) => {
    const { t } = useTranslation();
    const [focusedIndex, setFocusedIndex] = useState(0);

    const sliderItems = useMemo<Grid3DSliderItem[]>(() => (
        items
            .filter(item => Boolean(item.encodedRef))
            .map(item => ({
                id: item.encodedRef!,
                name: item.title || '精选歌单',
                coverUrl: item.coverUrl || undefined,
                description: item.description || undefined,
                trackCount: typeof item.trackCount === 'number' ? item.trackCount : undefined,
                type: 'playlist',
            }))
    ), [items]);

    const handleSelect = useCallback((_: Grid3DSliderItem, index: number) => {
        const picked = items[index];
        if (!picked?.encodedRef || !onOpenGridView) return;
        try {
            const ref = decodeResourceRef(picked.encodedRef);
            rememberHaloPlayedPlaylist(picked.encodedRef, false);
            onOpenGridView(buildOnlineCollectionDescriptor(ref, {
                title: picked.title,
                coverUrl: picked.coverUrl,
                description: picked.description,
                trackCount: picked.trackCount,
                encodedRef: picked.encodedRef,
            }));
        } catch {
            // ignore malformed ref
        }
    }, [items, onOpenGridView]);

    return (
        <div className="w-full h-full flex-1" data-testid="home-halo-featured">
            <DesktopGrid3DSurface
                focusMemoryScope={JSON.stringify(['halo', 'featured'])}
                title="精选"
                mapButtonLabel={t('home.allAlbums')}
                items={sliderItems}
                focusedIndex={focusedIndex}
                onFocusedIndexChange={setFocusedIndex}
                onSelect={handleSelect}
                isLoading={false}
                emptyMessage="暂无站长精选歌单"
                theme={theme}
                isDaylight={isDaylight}
                isInteractive={isInteractive}
                hasFloatingPlayer={hasFloatingPlayer}
                playlistVisibilityScope="default"
                directoryKey="home:halo-featured"
                declaredHomeActions={declaredHomeActions}
            />
        </div>
    );
};

export default HaloFeaturedView;
