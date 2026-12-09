// AGPL-3.0 · Builds top-level Grid3D home tabs promoting signed-in online providers to direct switch pills

import type { LibraryHomeGroupKey, LibraryHomeGroupView } from '../library/core/home/homeModel.contract';
import type { LibraryHomeExtraTab } from '../library/core/suite/suite.contract';
import type { ProviderAccountSummary } from '../types/onlineMusic';
import { HALO_FEATURED_TAB_ID } from './haloFeaturedStore';

export interface HaloTopHomeTab {
    id: string;
    label: string;
    active: boolean;
    disabledReason?: string;
    dotColor?: string;
    groupKey?: LibraryHomeGroupKey;
    providerId?: string;
    select: () => void;
}

const DEFAULT_BADGE_COLORS: Record<string, string> = {
    netease: '#E11D48',
    qq: '#16A34A',
    kugou: '#0284C7',
    fnmusic: '#0EA5E9',
    subsonic: '#2563EB',
};

const providerBadgeColors = new Map<string, string>();

export function registerHaloProviderBadgeColor(providerId: string, color?: string | null): void {
    const id = String(providerId || '').trim();
    const trimmed = String(color || '').trim();
    if (id && trimmed) {
        providerBadgeColors.set(id, trimmed);
    }
}

export function getHaloProviderBadgeColor(providerId: string): string {
    return providerBadgeColors.get(providerId) ?? DEFAULT_BADGE_COLORS[providerId] ?? '#2563EB';
}

export interface BuildHaloTopHomeTabsInput {
    featuredTab: LibraryHomeExtraTab | null;
    isFeaturedActive: boolean;
    groups: readonly LibraryHomeGroupView[];
    extraTabs?: readonly LibraryHomeExtraTab[];
    providers: readonly ProviderAccountSummary[];
    activeProviderId: string;
    isOnlineTab: boolean;
    noOnlineSources: boolean;
    showMyPlaylistsTab?: boolean;
    showLocalTab?: boolean;
    onSelectGroup: (group: LibraryHomeGroupView) => void;
    onSelectProvider: (providerId: string) => void;
}

function isProviderSignedIn(provider: ProviderAccountSummary): boolean {
    return provider.status === 'authenticated' || Boolean(provider.user);
}

function providerTabLabel(provider: ProviderAccountSummary): string {
    return provider.shortName || provider.displayName || provider.providerId;
}

/**
 * Top bar order:
 * `精选` -> `我的歌单` -> logged-in online providers (dot + brand color) -> active unlogged fallback (if browsing) -> `本地` -> `Navidrome` -> mod tabs.
 * When zero online providers are signed in, falls back cleanly to the single `online` group tab.
 */
export function buildHaloTopHomeTabs(input: BuildHaloTopHomeTabsInput): HaloTopHomeTab[] {
    const {
        featuredTab,
        isFeaturedActive,
        groups,
        extraTabs,
        providers,
        activeProviderId,
        isOnlineTab,
        noOnlineSources,
        showMyPlaylistsTab = true,
        showLocalTab = true,
        onSelectGroup,
        onSelectProvider,
    } = input;

    const result: HaloTopHomeTab[] = [];

    if (featuredTab) {
        result.push({
            id: featuredTab.id,
            label: featuredTab.label,
            active: featuredTab.active,
            select: featuredTab.select,
        });
    }

    const foliaGroup = showMyPlaylistsTab ? groups.find(g => g.key === 'folia') : undefined;
    if (foliaGroup) {
        result.push({
            id: foliaGroup.target ?? 'folia',
            label: foliaGroup.label,
            active: !isFeaturedActive && foliaGroup.active,
            disabledReason: foliaGroup.disabledReason,
            groupKey: 'folia',
            select: () => { if (foliaGroup.target) onSelectGroup(foliaGroup); },
        });
    }

    const onlineGroup = groups.find(g => g.key === 'online');
    if (onlineGroup) {
        const loggedIn = !noOnlineSources ? providers.filter(isProviderSignedIn) : [];
        if (loggedIn.length > 0) {
            for (const p of loggedIn) {
                const pid = p.providerId;
                result.push({
                    id: `halo-provider:${pid}`,
                    label: providerTabLabel(p),
                    active: !isFeaturedActive && isOnlineTab && activeProviderId === pid,
                    dotColor: getHaloProviderBadgeColor(pid),
                    groupKey: 'online',
                    providerId: pid,
                    select: () => onSelectProvider(pid),
                });
            }
            if (!loggedIn.some(p => p.providerId === activeProviderId)) {
                const activeSummary = providers.find(p => p.providerId === activeProviderId);
                if (activeSummary) {
                    result.push({
                        id: `halo-provider:${activeSummary.providerId}`,
                        label: providerTabLabel(activeSummary),
                        active: !isFeaturedActive && isOnlineTab,
                        groupKey: 'online',
                        providerId: activeSummary.providerId,
                        select: () => onSelectProvider(activeSummary.providerId),
                    });
                }
            }
        } else {
            result.push({
                id: onlineGroup.target ?? 'playlist',
                label: onlineGroup.label,
                active: !isFeaturedActive && onlineGroup.active,
                disabledReason: onlineGroup.disabledReason,
                groupKey: 'online',
                select: () => { if (onlineGroup.target) onSelectGroup(onlineGroup); },
            });
        }
    }

    const secondaryKeys = showLocalTab ? (['local', 'navidrome'] as const) : (['navidrome'] as const);
    for (const key of secondaryKeys) {
        const grp = groups.find(g => g.key === key);
        if (!grp) continue;
        result.push({
            id: grp.target ?? key,
            label: grp.label,
            active: !isFeaturedActive && grp.active,
            disabledReason: grp.disabledReason,
            groupKey: key,
            select: () => { if (grp.target) onSelectGroup(grp); },
        });
    }

    for (const tab of extraTabs ?? []) {
        if (tab.id === HALO_FEATURED_TAB_ID) continue;
        result.push({
            id: tab.id,
            label: tab.label,
            active: !isFeaturedActive && tab.active,
            select: tab.select,
        });
    }

    // Safety fallback: if administrator hid every tab and no featured/online tab remained, restore 我的歌单.
    if (result.length === 0) {
        const fallbackFolia = groups.find(g => g.key === 'folia');
        if (fallbackFolia) {
            result.push({
                id: fallbackFolia.target ?? 'folia',
                label: fallbackFolia.label,
                active: fallbackFolia.active,
                disabledReason: fallbackFolia.disabledReason,
                groupKey: 'folia',
                select: () => { if (fallbackFolia.target) onSelectGroup(fallbackFolia); },
            });
        }
    }

    return result;
}

export function countHaloTopHomeTabs(
    input: Omit<BuildHaloTopHomeTabsInput, 'onSelectGroup' | 'onSelectProvider'>,
): number {
    return buildHaloTopHomeTabs({
        ...input,
        onSelectGroup: () => {},
        onSelectProvider: () => {},
    }).length;
}

/**
 * Returns the viewport width (px) below which Halo's multi-tab Grid3D header should switch
 * into compact menu mode so top-left brand/action icons never collide with the centered pill.
 * Returns 0 when 4 or fewer tabs fit cleanly under Folia's default <960px breakpoint.
 */
export function resolveHaloCompactHeaderBreakpoint(tabCount: number): number {
    if (tabCount >= 7) return 1240;
    if (tabCount === 6) return 1140;
    if (tabCount === 5) return 1040;
    return 0;
}
