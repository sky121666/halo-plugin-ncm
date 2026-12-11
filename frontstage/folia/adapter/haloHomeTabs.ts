// AGPL-3.0 · Builds Halo's top-level home tabs for public Explore feeds and bound providers

import type { LibraryAccountController } from '../library/core/account/account.contract';
import type { LibraryHomeGroupKey, LibraryHomeGroupView } from '../library/core/home/homeModel.contract';
import type { LibraryHomeExtraTab } from '../library/core/suite/suite.contract';
import type { ProviderAccountSummary } from '../types/onlineMusic';
import { getHaloProviderDescriptor } from './haloAuthFlows';
import { canHaloProviderPublicExplore, HALO_FEATURED_TAB_ID } from './haloFeaturedStore';
import { getHaloSourcePolicy } from './haloSourcePolicy';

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

const providerBadgeColors = new Map<string, string>();

export function registerHaloProviderBadgeColor(providerId: string, color?: string | null): void {
    const id = String(providerId || '').trim();
    const trimmed = String(color || '').trim();
    if (id && trimmed) {
        providerBadgeColors.set(id, trimmed);
    }
}

export function getHaloProviderBadgeColor(providerId: string): string {
    return providerBadgeColors.get(providerId) ?? getHaloSourcePolicy(providerId)?.badgeColor ?? '#2563EB';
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
    onSelectProvider: (providerId: string, target?: 'explore') => void;
}

function isProviderSignedIn(provider: ProviderAccountSummary): boolean {
    const effective = getHaloProviderDescriptor(provider.providerId)?.effective;
    if (effective && (!effective.canBind || !effective.bound)) return false;
    return provider.status === 'authenticated' || Boolean(provider.user);
}

function providerTabLabel(provider: ProviderAccountSummary): string {
    return provider.shortName || provider.displayName || provider.providerId;
}

/** Use the account controller's switch operation for the public entry, keeping the login window available for binding. */
export async function selectHaloHomeProvider(
    account: Pick<LibraryAccountController, 'requestSwitch' | 'getSnapshot'>,
    providerId: string,
    target: 'explore' | undefined,
    onSelected: () => void,
): Promise<void> {
    if (target === 'explore' && !canHaloProviderPublicExplore(providerId)) return;
    const result = await account.requestSwitch(providerId);
    if (result.status !== 'switched' || account.getSnapshot().activeProviderId !== providerId) return;
    if (target === 'explore' && !canHaloProviderPublicExplore(providerId)) return;
    onSelected();
}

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
        const available = noOnlineSources ? [] : providers.filter(p => p.availability.configured);
        const visibleProviders = available.flatMap(provider => {
            const signedIn = isProviderSignedIn(provider);
            return signedIn || canHaloProviderPublicExplore(provider.providerId) ? [{ provider, signedIn }] : [];
        });
        if (visibleProviders.length > 0) {
            for (const { provider, signedIn } of visibleProviders) {
                const pid = provider.providerId;
                result.push({
                    id: `halo-provider:${pid}`,
                    label: providerTabLabel(provider),
                    active: !isFeaturedActive && isOnlineTab && activeProviderId === pid,
                    dotColor: signedIn ? getHaloProviderBadgeColor(pid) : undefined,
                    groupKey: 'online',
                    providerId: pid,
                    select: signedIn ? () => onSelectProvider(pid) : () => onSelectProvider(pid, 'explore'),
                });
            }
            if (isOnlineTab && visibleProviders.some(p => p.signedIn)
                && !visibleProviders.some(({ provider }) => provider.providerId === activeProviderId)) {
                const activeSummary = available.find(p => p.providerId === activeProviderId);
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
