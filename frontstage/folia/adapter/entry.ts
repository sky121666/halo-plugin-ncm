// AGPL-3.0 · Thin Halo bootstrap entry mounted from src/bootstrap.tsx (Seam 2)

import i18n from '../i18n/config';
import { syncSongNotesDatabaseScope } from '../components/song-notes/songNotesDatabase';
import { emitSongNotesChange } from '../components/song-notes/songNotesService';
import { syncFoliaPlaylistsDatabaseScope } from '../services/foliaPlaylist/foliaPlaylistDatabase';
import { resetFoliaPlaylistStorage } from '../services/foliaPlaylist/foliaPlaylistStorage';
import { omni } from '../services/onlineMusic/omni';
import {
    listOnlineMusicProviders,
    unregisterOnlineMusicProvider,
} from '../services/onlineMusic/providerRegistry';
import { getSyncConfig, saveSyncConfig, setSyncStatus } from '../services/sync/syncConfig';
import { resetExploreMemory } from '../stores/exploreFeedMemory';
import { getStoredString } from '../stores/storagePrimitives';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { useExploreFeedStore } from '../stores/useExploreFeedStore';
import { useFoliaPlaylistsStore } from '../stores/useFoliaPlaylistsStore';
import { useOnlineProviderAccountStore } from '../stores/useOnlineProviderAccountStore';
import {
    SCRATCHPAD_STORAGE_KEY,
    parseStoredScratchpad,
    useScratchpadStore,
} from '../stores/useScratchpadStore';
import { useSearchNavigationStore } from '../stores/useSearchNavigationStore';
import { useStageSettingsStore } from '../stores/useStageSettingsStore';
import { useThemeSettingsStore } from '../stores/useThemeSettingsStore';
import { useVisualizerSettingsStore } from '../stores/useVisualizerSettingsStore';
import { sanitizeSearchHistory } from '../utils/searchHistory';
import {
    fetchHaloProvidersWithOwner,
    getHaloRuntimeConfig,
    hasHaloRuntimeConfig,
    type HaloProviderDescriptorDto,
} from './haloApi';
import { bindAudioOwnershipLifecycle, createAudioOwnershipCoordinator, type AudioOwnershipHandle } from './haloAudioOwnership';
import { setHaloProviderDescriptors } from './haloAuthFlows';
import {
    broadcastHaloAuthChange,
    clearRevokedPlaybackState,
    diffRevokedProviders,
    installHaloCrossTabAuthWatch,
} from './haloAuthRevocation';
import { handleHaloConfigSyncOwnerChange, initHaloConfigSyncDriver } from './haloConfigSync';
import { installHaloCoverRenewal } from './haloCoverRenewal';
import { enforceHaloDiagnosticsPolicy } from './haloDiagnostics';
import { invalidateHaloEntryPlaylist, parseHaloMusicPathname } from './haloDirectAndSession';
import {
    canHaloProviderPublicExplore,
    hasHaloUserSelectedTab,
    loadHaloFeaturedPlaylists,
    noteHaloUserSelectedTab,
    resolveSmartLandingTarget,
    setHaloFeaturedTabActive,
} from './haloFeaturedStore';
import {
    claimHaloProviderHandoff,
    type HaloProviderHandoffClaim,
} from './haloProviderHandoff';
import { handleHaloLibrarySyncOwnerChange, initHaloLibrarySyncDriver } from './haloLibrarySync';
import { refreshHaloAiStatus, resetHaloAiAvailability } from './haloMusicAi';
import { enableHaloNavidromeGuard } from './haloNavidromeBridge';
import {
    buildProviderScopeTag,
    buildScopeTag,
    buildScopeTagFromDescriptors,
    enableHaloPrivacyScope,
    filterEnabledAudioProviders,
    getActivePrivacyScope,
    resolveOwnerKeyFromDescriptors,
    setActivePrivacyScope,
    type ProviderBindingEpoch,
} from './haloPrivacyScope';
import {
    getHaloThemeChoice,
    installHaloSiteThemeSync,
    isApplyingSiteTheme,
    setHaloThemeChoice,
    subscribeFollowSiteTheme,
    type HaloThemeChoice,
} from './haloSiteTheme';
import { registerHaloOnlineProvider } from './haloSourceAdapter';

declare global {
    interface Window {
        __HALO_MUSIC_AUDIO_LOCK__?: AudioOwnershipHandle;
        __HALO_MUSIC_CONFIG_SNAPSHOT__?: {
            defaults: Record<string, unknown>;
            personal: { revision: number; config: Record<string, unknown> } | null;
        };
    }
}

const LAST_OWNER_KEY = 'halo_music_last_owner_v1';
const SEARCH_HISTORY_KEY = 'folia_search_history_v1';
const LAST_HOME_VIEW_TAB_KEY = 'last_home_view_tab';
const haloProviderRegistrations = new Map<string, () => void>();

let audioLockInstalled = false;
let visibilityWatchInstalled = false;
let initialScopeHydrated = false;
let runtimeOwnerInvalidated = false;
let providerRequestVersion = 0;
let bootReadyPromise: Promise<boolean> | null = null;
let bootReadyResolve: ((ready: boolean) => void) | null = null;

function notifyOwningFoliaFrameIdentityChanged(): void {
    if (typeof window === 'undefined') return;
    try {
        const frame = window.frameElement;
        if (frame?.matches('iframe[data-ncm-folia-frame]')) {
            frame.dispatchEvent(new Event('ncm:playback-identity'));
        }
    } catch {
        // ignore cross-origin frame access
    }
}

export function whenHaloFrontstageReady(): Promise<boolean> {
    if (!hasHaloRuntimeConfig()) return Promise.resolve(false);
    if (initialScopeHydrated) return Promise.resolve(true);
    if (!bootReadyPromise) {
        bootReadyPromise = new Promise<boolean>(resolve => {
            bootReadyResolve = resolve;
        });
    }
    return bootReadyPromise;
}

function pauseAllHtmlAudioElements(): void {
    if (typeof document === 'undefined') return;
    document.querySelectorAll('audio').forEach(el => {
        try {
            if (!el.paused) el.pause();
        } catch {
            // ignore
        }
    });
}

function recordLastKnownOwner(ownerKey: string): void {
    if (typeof window === 'undefined') return;
    try {
        window.localStorage.setItem(LAST_OWNER_KEY, ownerKey);
    } catch {
        // ignore storage errors
    }
}

function clearHaloSearchForRevocation(revokedProviders?: ReadonlySet<string>): void {
    const search = useSearchNavigationStore.getState();
    if (!revokedProviders || revokedProviders.has(search.searchSourceTab)) {
        search.keepSearchSourceWithin([], '');
    }
    useSearchNavigationStore.setState(revokedProviders ? { searchCache: {} } : {
        searchCache: {}, searchHistory: [], searchQuery: '', submittedQuery: '',
    });
}

/** Overrides upstream `Folia` and supplies localized Halo home labels without patching locale files. */
function applyHaloI18nOverrides(): void {
    const overrides: Record<string, {
        foliaTab: string;
        featuredTab: string;
        featuredFallbackTitle: string;
        featuredEmpty: string;
    }> = {
        'zh-CN': {
            foliaTab: '我的歌单',
            featuredTab: '精选',
            featuredFallbackTitle: '精选歌单',
            featuredEmpty: '暂无站长精选歌单',
        },
        'zh-TW': {
            foliaTab: '我的歌單',
            featuredTab: '精選',
            featuredFallbackTitle: '精選歌單',
            featuredEmpty: '暫無站長精選歌單',
        },
        en: {
            foliaTab: 'My Playlists',
            featuredTab: 'Featured',
            featuredFallbackTitle: 'Featured Playlist',
            featuredEmpty: 'No featured playlists yet',
        },
        in: {
            foliaTab: 'Playlist Saya',
            featuredTab: 'Pilihan',
            featuredFallbackTitle: 'Playlist Pilihan',
            featuredEmpty: 'Belum ada playlist pilihan',
        },
        vi: {
            foliaTab: 'Danh sách phát của tôi',
            featuredTab: 'Nổi bật',
            featuredFallbackTitle: 'Danh sách phát nổi bật',
            featuredEmpty: 'Chưa có danh sách phát nổi bật',
        },
    };
    for (const [locale, home] of Object.entries(overrides)) {
        try {
            i18n.addResourceBundle(locale, 'translation', { home }, true, true);
        } catch {
            // ignore i18n resource merge error in restricted test setups
        }
    }
}

/**
 * Re-points Tier-1 owner-partitioned IndexedDB databases and localStorage-backed Zustand stores
 * to the currently active Halo `ownerKey`.
 */
export async function repointHaloOwnerStores(): Promise<void> {
    try {
        const playlistDbSwitched = syncFoliaPlaylistsDatabaseScope();
        if (playlistDbSwitched) {
            await resetFoliaPlaylistStorage({ keepData: true });
        }
        void useFoliaPlaylistsStore.getState().refresh();
    } catch {
        // ignore IndexedDB errors in restricted contexts
    }

    try {
        syncSongNotesDatabaseScope();
        emitSongNotesChange('all');
    } catch {
        // ignore
    }

    try {
        useScratchpadStore.setState({
            entries: parseStoredScratchpad(getStoredString(SCRATCHPAD_STORAGE_KEY, '')),
        });
    } catch {
        // ignore
    }

    try {
        const raw = getStoredString(SEARCH_HISTORY_KEY, '');
        const nextHistory = raw ? sanitizeSearchHistory(JSON.parse(raw)) : [];
        useSearchNavigationStore.setState({ searchHistory: nextHistory, searchCache: {} });
    } catch {
        useSearchNavigationStore.setState({ searchHistory: [], searchCache: {} });
    }

    try {
        resetExploreMemory();
        useExploreFeedStore.getState().clear();
    } catch {
        // ignore
    }
}

/**
 * Suppresses desktop-only local lyric WebSocket stages (localhost:9863 / localhost:8765)
 * and legacy external Cloudflare Worker sync (folia_sync_config_v1) before React mounts,
 * because Halo manages preference sync via /apis/api.music.5ee.net/v1alpha1/my-configs/folia.
 */
function disableDesktopStageAndLegacySync(): void {
    if (typeof window === 'undefined') return;
    try {
        window.localStorage.setItem('enable_now_playing_stage', 'false');
        window.localStorage.setItem('enable_playercap_stage', 'false');
        const stageState = useStageSettingsStore.getState();
        if (stageState.enableNowPlayingStage || stageState.enablePlayerCapStage) {
            useStageSettingsStore.setState({
                enableNowPlayingStage: false,
                enablePlayerCapStage: false,
            });
        }
    } catch {
        // ignore storage errors in restricted contexts
    }
    try {
        const syncCfg = getSyncConfig();
        if (syncCfg.enabled) {
            saveSyncConfig({ ...syncCfg, enabled: false });
            setSyncStatus({ state: 'idle', lastError: null });
        }
    } catch {
        // ignore storage errors in restricted contexts
    }
}

function normalizeLanguage(lang: string | undefined): 'zh-CN' | 'zh-TW' | 'en' {
    const raw = (lang || '').toLowerCase();
    if (raw.startsWith('zh-tw') || raw.startsWith('zh-hk') || raw.startsWith('zh-hant')) return 'zh-TW';
    if (raw.startsWith('en')) return 'en';
    return 'zh-CN';
}

function createFoliaStoreDriver() {
    return {
        readCurrent(): Record<string, unknown> {
            const theme = useThemeSettingsStore.getState();
            const audio = useAudioSettingsStore.getState();
            const vis = useVisualizerSettingsStore.getState();
            return {
                theme: getHaloThemeChoice(),
                language: normalizeLanguage(i18n.language),
                useCoverColorBg: theme.useCoverColorBg,
                staticMode: theme.staticMode,
                disableHomeDynamicBackground: theme.disableHomeDynamicBackground,
                visualizerMode: String(vis.visualizerMode),
                volume: Math.round(audio.volume * 1000) / 1000,
                loopMode: audio.loopMode,
            };
        },
        apply(config: Record<string, unknown>): void {
            if (typeof config.theme === 'string'
                && (config.theme === 'site' || config.theme === 'system' || config.theme === 'light' || config.theme === 'dark')) {
                setHaloThemeChoice(config.theme as HaloThemeChoice);
            }
            if (typeof config.language === 'string' && config.language !== normalizeLanguage(i18n.language)) {
                void i18n.changeLanguage(config.language);
            }
            const theme = useThemeSettingsStore.getState();
            if (typeof config.useCoverColorBg === 'boolean' && config.useCoverColorBg !== theme.useCoverColorBg) {
                try { window.localStorage.setItem('use_cover_color_bg', String(config.useCoverColorBg)); } catch { /* ignore */ }
                useThemeSettingsStore.setState({ useCoverColorBg: config.useCoverColorBg });
            }
            if (typeof config.staticMode === 'boolean' && config.staticMode !== theme.staticMode) {
                try { window.localStorage.setItem('static_mode', String(config.staticMode)); } catch { /* ignore */ }
                useThemeSettingsStore.setState({ staticMode: config.staticMode });
            }
            if (typeof config.disableHomeDynamicBackground === 'boolean'
                && config.disableHomeDynamicBackground !== theme.disableHomeDynamicBackground) {
                try { window.localStorage.setItem('disable_home_dynamic_background', String(config.disableHomeDynamicBackground)); } catch { /* ignore */ }
                useThemeSettingsStore.setState({ disableHomeDynamicBackground: config.disableHomeDynamicBackground });
            }
            if (typeof config.visualizerMode === 'string' && config.visualizerMode) {
                const vis = useVisualizerSettingsStore.getState();
                if (String(vis.visualizerMode) !== config.visualizerMode) {
                    vis.handleSetVisualizerMode(config.visualizerMode, { notify: false });
                }
            }
            const audio = useAudioSettingsStore.getState();
            if (typeof config.volume === 'number' && Number.isFinite(config.volume)
                && Math.abs(config.volume - audio.volume) > 0.001) {
                audio.handleSetVolume(config.volume);
            }
            if (typeof config.loopMode === 'string') {
                const mapped = config.loopMode === 'single' ? 'one'
                    : (config.loopMode === 'loop' ? 'all'
                        : (config.loopMode === 'list' ? 'off' : config.loopMode));
                if ((mapped === 'off' || mapped === 'all' || mapped === 'one') && mapped !== audio.loopMode) {
                    audio.handleSetLoopMode(mapped);
                }
            }
        },
        subscribe(onChange: () => void): () => void {
            const u1 = useThemeSettingsStore.subscribe((next, prev) => {
                if (isApplyingSiteTheme()) return;
                if (next.isDaylight !== prev.isDaylight
                    || next.followSystemTheme !== prev.followSystemTheme
                    || next.useCoverColorBg !== prev.useCoverColorBg
                    || next.staticMode !== prev.staticMode
                    || next.disableHomeDynamicBackground !== prev.disableHomeDynamicBackground) {
                    onChange();
                }
            });
            const u2 = subscribeFollowSiteTheme(onChange);
            const u3 = useAudioSettingsStore.subscribe((next, prev) => {
                if (next.volume !== prev.volume || next.loopMode !== prev.loopMode) {
                    onChange();
                }
            });
            const u4 = useVisualizerSettingsStore.subscribe((next, prev) => {
                if (next.visualizerMode !== prev.visualizerMode) {
                    onChange();
                }
            });
            const onLang = () => onChange();
            i18n.on('languageChanged', onLang);
            return () => {
                u1();
                u2();
                u3();
                u4();
                i18n.off('languageChanged', onLang);
            };
        },
    };
}

function beginProviderRequest(): () => boolean {
    const request = ++providerRequestVersion;
    const scope = getActivePrivacyScope().generation;
    return () => request === providerRequestVersion && scope === getActivePrivacyScope().generation;
}

function invalidateHaloPendingLoads(): void {
    providerRequestVersion += 1;
    invalidateHaloEntryPlaylist();
}

// Returning to the tab asks for the provider list again, but not while an account change is already
// asking for exactly that answer: the visibility event that follows the change must not double it.
let providerAuthRefresh: Promise<void> | null = null;

function refreshHaloProvidersFromAuth(): void {
    const task = refreshHaloProviders();
    providerAuthRefresh = task;
    void task.finally(() => {
        if (providerAuthRefresh === task) providerAuthRefresh = null;
    });
}

async function refreshHaloProviders(): Promise<void> {
    const isCurrent = beginProviderRequest();
    try {
        const res = await fetchHaloProvidersWithOwner();
        if (isCurrent()) syncProvidersAndScope(res.items, res.ownerKey);
    } catch (err) {
        if (isCurrent()) console.warn('[HaloMusic] Failed to refresh /music/v1/providers:', err);
    }
}

function syncProvidersAndScope(
    descriptors: HaloProviderDescriptorDto[],
    responseOwnerKey?: string,
): HaloProviderDescriptorDto[] {
    const fallbackOwner = responseOwnerKey
        ? responseOwnerKey
        : (runtimeOwnerInvalidated ? 'guest' : (getHaloRuntimeConfig().ownerKey || 'guest'));
    const sorted = filterEnabledAudioProviders(descriptors)
        .slice()
        .sort((a, b) => (a.order ?? 100) - (b.order ?? 100));

    const ownerKey = responseOwnerKey
        ? responseOwnerKey
        : resolveOwnerKeyFromDescriptors(sorted, fallbackOwner);
    const epochs: Record<string, ProviderBindingEpoch> = {};
    const wantedIds = new Set<string>();

    for (const d of sorted) {
        epochs[d.id] = {
            bindingId: d.effective?.bindingId ?? null,
            authzEpoch: typeof d.effective?.authzEpoch === 'number' ? d.effective.authzEpoch : 0,
            serverId: d.effective?.serverId ?? null,
        };
        wantedIds.add(d.id);
    }

    const { changed, prev, next } = setActivePrivacyScope(ownerKey, epochs);
    setHaloProviderDescriptors(sorted);
    recordLastKnownOwner(next.ownerKey);

    if (changed && initialScopeHydrated) {
        const { ownerChanged, revoked } = diffRevokedProviders(prev, next);
        if (ownerChanged || revoked.size > 0) {
            clearHaloSearchForRevocation(ownerChanged ? undefined : revoked);
            clearRevokedPlaybackState({
                fullReset: ownerChanged,
                revokedProviders: revoked,
                prevScope: prev,
                notice: ownerChanged
                    ? '登录身份已切换，已立即停止并清理旧账号音源与缓存。'
                    : '音乐账号已退出或换绑，已立即停止并清理旧音源。',
            });
            notifyOwningFoliaFrameIdentityChanged();
            if (ownerChanged) {
                if (next.ownerKey === 'guest') {
                    runtimeOwnerInvalidated = true;
                }
                resetHaloAiAvailability();
                void refreshHaloAiStatus();
                void (async () => {
                    await repointHaloOwnerStores();
                    await Promise.all([
                        handleHaloConfigSyncOwnerChange(next.ownerKey),
                        handleHaloLibrarySyncOwnerChange(next.ownerKey),
                    ]);
                })();
            }
        } else {
            pauseAllHtmlAudioElements();
        }
    }
    initialScopeHydrated = true;

    for (const [id, unregister] of haloProviderRegistrations) {
        if (wantedIds.has(id)) continue;
        unregister();
        haloProviderRegistrations.delete(id);
    }
    for (const existing of listOnlineMusicProviders()) {
        if (!wantedIds.has(existing.id)) unregisterOnlineMusicProvider(existing.id);
    }
    for (const d of sorted) {
        const oldRegistration = haloProviderRegistrations.get(d.id);
        const providerScope = buildProviderScopeTag(d.id, next);
        const registration = registerHaloOnlineProvider(d, {
            authenticated: ownerKey !== 'guest',
            isCurrentScope: () => Boolean(getActivePrivacyScope().providers[d.id]) && buildProviderScopeTag(d.id) === providerScope,
            onBindingChanged: async (action, pid) => {
                if (action) {
                    invalidateHaloEntryPlaylist();
                    broadcastHaloAuthChange(action, pid ?? d.id);
                }
                await refreshHaloProviders();
            },
        });
        oldRegistration?.();
        haloProviderRegistrations.set(d.id, registration);
    }
    return sorted;
}

function applyInitialSmartLanding(
    hadStoredTab: boolean,
    sortedProviders: readonly HaloProviderDescriptorDto[],
    featuredCount: number,
): void {
    if (typeof window === 'undefined') return;
    const route = parseHaloMusicPathname(window.location.pathname);
    const activeProviderId = omni.getActiveProviderSummary()?.providerId;
    const exploreProviderId = activeProviderId && canHaloProviderPublicExplore(activeProviderId)
        ? activeProviderId
        : omni.getProviderSummaries().find(p => canHaloProviderPublicExplore(p.providerId))?.providerId;
    const selectExploreProvider = () => {
        if (exploreProviderId && exploreProviderId !== activeProviderId) {
            useOnlineProviderAccountStore.getState().setActiveProviderId(exploreProviderId);
        }
    };
    if (route.kind === 'section') {
        if (route.section === 'explore') {
            selectExploreProvider();
            setHaloFeaturedTabActive(false);
            noteHaloUserSelectedTab();
            useSearchNavigationStore.getState().setHomeViewTab('explore');
        } else if (route.section === 'library') {
            setHaloFeaturedTabActive(false);
            noteHaloUserSelectedTab();
            useSearchNavigationStore.getState().setHomeViewTab('folia');
        }
        return;
    }
    if (route.kind !== 'home') return;

    const hasBoundProvider = sortedProviders.some(p => Boolean(p.effective?.bound));

    const runtimeCfg = getHaloRuntimeConfig();
    const target = resolveSmartLandingTarget({
        hadStoredTab,
        userPickedInSession: hasHaloUserSelectedTab(),
        currentTab: useSearchNavigationStore.getState().homeViewTab,
        hasFeatured: featuredCount > 0,
        hasBoundProvider,
        activeSupportsExplore: Boolean(exploreProviderId),
        defaultHomeTab: runtimeCfg.defaultHomeTab,
        showMyPlaylistsTab: runtimeCfg.showMyPlaylistsTab,
        showLocalTab: runtimeCfg.showLocalTab,
    });
    if (target === 'featured') {
        setHaloFeaturedTabActive(true);
    } else if (target === 'explore') {
        selectExploreProvider();
        setHaloFeaturedTabActive(false);
        useSearchNavigationStore.setState({ homeViewTab: 'explore', homeOnlineTab: 'explore' });
    } else if (target === 'online') {
        setHaloFeaturedTabActive(false);
        useSearchNavigationStore.setState({ homeViewTab: 'playlist', homeOnlineTab: 'playlist' });
    } else if (target === 'folia' || target === 'local') {
        setHaloFeaturedTabActive(false);
        useSearchNavigationStore.getState().setHomeViewTab(target);
    }
}

function installAudioOwnershipLock(): void {
    if (audioLockInstalled || typeof window === 'undefined') return;
    audioLockInstalled = true;
    let frameOwner: string | undefined;
    try {
        const frame = window.frameElement;
        if (frame?.matches('iframe[data-ncm-folia-frame]')) {
            const candidate = (frame as { ncmDocumentOwner?: string }).ncmDocumentOwner;
            if (typeof candidate === 'string' && candidate.trim()) {
                frameOwner = candidate.trim();
            }
        }
    } catch {
        frameOwner = undefined;
    }
    const handle = createAudioOwnershipCoordinator({
        source: 'folia',
        tabId: frameOwner,
        onYield: () => pauseAllHtmlAudioElements(),
    });
    window.__HALO_MUSIC_AUDIO_LOCK__ = handle;
    bindAudioOwnershipLifecycle(handle);
}

/**
 * The frame owner fetched the same endpoint moments ago. Accept that reply only while the runtime
 * owner, privacy generation and descriptor bindings still match; otherwise boot falls back to its
 * own request, exactly as a standalone `/music` page does.
 */
function sharedHandoffIsCurrent(claim: HaloProviderHandoffClaim, runtimeOwnerKey: string): boolean {
    if (runtimeOwnerInvalidated) return false;
    const items = claim.items as HaloProviderDescriptorDto[];
    if (claim.ownerKey !== runtimeOwnerKey || !claim.isCurrent()) return false;
    if (initialScopeHydrated) {
        const expected = buildScopeTagFromDescriptors(items, runtimeOwnerKey);
        if (expected !== buildScopeTag(getActivePrivacyScope())) return false;
    }
    return true;
}

/**
 * Boots the Halo multi-provider adapter when running inside Halo (`/music`).
 * Returns `false` in standalone upstream tests so upstream behavior stays intact.
 */
export async function bootHaloFrontstage(): Promise<boolean> {
    if (!hasHaloRuntimeConfig()) {
        bootReadyResolve?.(false);
        bootReadyResolve = null;
        return false;
    }
    if (!bootReadyPromise) {
        bootReadyPromise = new Promise<boolean>(resolve => {
            bootReadyResolve = resolve;
        });
    }
    const runtimeCfg = getHaloRuntimeConfig();
    let hadStoredTab = false;
    try {
        hadStoredTab = typeof window !== 'undefined' && window.localStorage.getItem(LAST_HOME_VIEW_TAB_KEY) !== null;
    } catch {
        hadStoredTab = false;
    }

    applyHaloI18nOverrides();
    disableDesktopStageAndLegacySync();
    enforceHaloDiagnosticsPolicy();
    installHaloSiteThemeSync();
    enableHaloPrivacyScope(true);
    enableHaloNavidromeGuard(true);
    installAudioOwnershipLock();
    if (typeof window !== 'undefined') window.addEventListener('pagehide', invalidateHaloPendingLoads);

    // Seed ownerKey immediately from SSR runtime config so logged-in users with 0 enabled audio providers
    // are never misclassified as 'guest' and Tier-1 DBs open under the right owner partition on first query.
    const initialOwner = (runtimeCfg.ownerKey || 'guest').trim() || 'guest';
    setActivePrivacyScope(initialOwner, {});
    recordLastKnownOwner(initialOwner);
    const isCurrentProviderRequest = beginProviderRequest();
    // Started before owner stores are repointed so an already-resolved reply or an in-flight
    // parent refresh is claimed in parallel; the slot is one-shot even when ownership is rejected.
    const sharedHandoff = claimHaloProviderHandoff();
    await repointHaloOwnerStores();

    let activeProviders: HaloProviderDescriptorDto[] = [];
    type BootReply = Awaited<ReturnType<typeof fetchHaloProvidersWithOwner>> & { isCurrent?: () => boolean };
    const providerReply = sharedHandoff.then(async (claim): Promise<BootReply | undefined> => {
        if (!isCurrentProviderRequest()) return undefined;
        if (claim && sharedHandoffIsCurrent(claim, initialOwner)) {
            return { ...claim, items: claim.items as HaloProviderDescriptorDto[] };
        }
        return fetchHaloProvidersWithOwner();
    });
    const [initialResult, featuredResult] = await Promise.allSettled([
        providerReply,
        loadHaloFeaturedPlaylists(),
    ]);
    // The parent may have refreshed or cleared its account while featured playlists loaded.
    let providersResult = initialResult;
    if (initialResult.status === 'fulfilled' && initialResult.value?.isCurrent?.() === false
        && isCurrentProviderRequest()) {
        [providersResult] = await Promise.allSettled([fetchHaloProvidersWithOwner()]);
    }

    if (isCurrentProviderRequest() && providersResult.status === 'fulfilled' && providersResult.value) {
        const { items: rawItems, ownerKey: respOwnerKey } = providersResult.value;
        activeProviders = syncProvidersAndScope(rawItems, respOwnerKey);
        const resolvedOwner = respOwnerKey
            ? respOwnerKey
            : resolveOwnerKeyFromDescriptors(activeProviders, initialOwner);
        if (resolvedOwner !== initialOwner) {
            await repointHaloOwnerStores();
        }
    } else {
        if (isCurrentProviderRequest() && providersResult.status === 'rejected') {
            console.warn('[HaloMusic] Failed to load /music/v1/providers on boot:', providersResult.reason);
        }
        initialScopeHydrated = true;
    }

    const featuredCount = featuredResult.status === 'fulfilled' ? featuredResult.value.length : 0;
    applyInitialSmartLanding(hadStoredTab, activeProviders, featuredCount);
    bootReadyResolve?.(true);
    bootReadyResolve = null;

    installHaloCoverRenewal();

    installHaloCrossTabAuthWatch((ev) => {
        invalidateHaloEntryPlaylist();
        if (ev.action === 'logout') {
            runtimeOwnerInvalidated = true;
            clearHaloSearchForRevocation();
            const prev = getActivePrivacyScope();
            const switchedFromUser = prev.ownerKey !== 'guest';
            if (switchedFromUser) {
                setActivePrivacyScope('guest', {});
                recordLastKnownOwner('guest');
            }
            clearRevokedPlaybackState({
                fullReset: true,
                prevScope: prev,
                notice: '检测到其他标签页已退出登录，已立即停止并清理旧账号音源与缓存。',
            });
            notifyOwningFoliaFrameIdentityChanged();
            if (switchedFromUser) {
                resetHaloAiAvailability();
                void refreshHaloAiStatus();
                void (async () => {
                    await repointHaloOwnerStores();
                    await Promise.all([
                        handleHaloConfigSyncOwnerChange('guest'),
                        handleHaloLibrarySyncOwnerChange('guest'),
                    ]);
                })();
            }
        } else if (ev.action === 'unbound' || ev.action === 'rebind') {
            const revokedProviders = ev.providerId ? new Set([ev.providerId]) : undefined;
            clearHaloSearchForRevocation(revokedProviders);
            clearRevokedPlaybackState({
                fullReset: !ev.providerId,
                revokedProviders,
                prevScope: getActivePrivacyScope(),
                notice: '检测到其他标签页退出或换绑了音乐账号，已停止并清理旧音源。',
            });
            notifyOwningFoliaFrameIdentityChanged();
        }
        // The change itself asks for the list; a visibility event right behind it must not ask again.
        refreshHaloProvidersFromAuth();
    });

    void initHaloConfigSyncDriver(createFoliaStoreDriver()).then(res => {
        if (typeof window === 'undefined') return;
        window.__HALO_MUSIC_CONFIG_SNAPSHOT__ = res;
    });

    void initHaloLibrarySyncDriver();
    void refreshHaloAiStatus();

    if (!visibilityWatchInstalled && typeof document !== 'undefined') {
        visibilityWatchInstalled = true;
        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'visible' && !providerAuthRefresh) {
                void refreshHaloProviders();
            }
        });
    }
    return true;
}
