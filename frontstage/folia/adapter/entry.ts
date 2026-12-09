// AGPL-3.0 · Thin Halo bootstrap entry mounted from src/bootstrap.tsx (Seam 2)

import i18n from '../i18n/config';
import {
    listOnlineMusicProviders,
    registerOnlineMusicProvider,
    unregisterOnlineMusicProvider,
} from '../services/onlineMusic/providerRegistry';
import { getSyncConfig, saveSyncConfig, setSyncStatus } from '../services/sync/syncConfig';
import { useAudioSettingsStore } from '../stores/useAudioSettingsStore';
import { useStageSettingsStore } from '../stores/useStageSettingsStore';
import { useThemeSettingsStore } from '../stores/useThemeSettingsStore';
import { useVisualizerSettingsStore } from '../stores/useVisualizerSettingsStore';
import { fetchHaloProviders, hasHaloRuntimeConfig, type HaloProviderDescriptorDto } from './haloApi';
import { createAudioOwnershipCoordinator, type AudioOwnershipHandle } from './haloAudioOwnership';
import {
    broadcastHaloAuthChange,
    clearRevokedPlaybackState,
    diffRevokedProviders,
    installHaloCrossTabAuthWatch,
} from './haloAuthRevocation';
import { initHaloConfigSyncDriver } from './haloConfigSync';
import { enforceHaloDiagnosticsPolicy } from './haloDiagnostics';
import { refreshHaloAiStatus, resetHaloAiAvailability } from './haloMusicAi';
import { enableHaloNavidromeGuard } from './haloNavidromeBridge';
import {
    enableHaloPrivacyScope,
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
import { setHaloProviderDescriptors } from './haloAuthFlows';
import { createHaloOnlineProvider } from './haloSourceAdapter';

declare global {
    interface Window {
        __HALO_MUSIC_AUDIO_LOCK__?: AudioOwnershipHandle;
        __HALO_MUSIC_CONFIG_SNAPSHOT__?: {
            defaults: Record<string, unknown>;
            personal: { revision: number; config: Record<string, unknown> } | null;
        };
    }
}

let audioLockInstalled = false;
let visibilityWatchInstalled = false;
let initialScopeHydrated = false;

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

async function refreshHaloProviders(): Promise<void> {
    try {
        const descriptors = await fetchHaloProviders();
        syncProvidersAndScope(descriptors);
    } catch (err) {
        console.warn('[HaloMusic] Failed to refresh /music/v1/providers:', err);
    }
}

function syncProvidersAndScope(descriptors: HaloProviderDescriptorDto[]): void {
    let ownerKey = 'guest';
    const epochs: Record<string, ProviderBindingEpoch> = {};
    const wantedIds = new Set<string>();

    const sorted = descriptors
        .filter(d => d.enabled && d.playbackSurface === 'audio')
        .sort((a, b) => (a.order ?? 100) - (b.order ?? 100));

    setHaloProviderDescriptors(sorted);

    for (const d of sorted) {
        if (d.effective?.ownerKey && d.effective.ownerKey !== 'guest') {
            ownerKey = d.effective.ownerKey;
        }
        epochs[d.id] = {
            bindingId: d.effective?.bindingId ?? null,
            authzEpoch: typeof d.effective?.authzEpoch === 'number' ? d.effective.authzEpoch : 0,
            serverId: d.effective?.serverId ?? null,
        };
        wantedIds.add(d.id);
    }

    const { changed, prev, next } = setActivePrivacyScope(ownerKey, epochs);
    if (changed && initialScopeHydrated) {
        const { ownerChanged, revoked } = diffRevokedProviders(prev, next);
        if (ownerChanged || revoked.size > 0) {
            clearRevokedPlaybackState({
                fullReset: ownerChanged,
                revokedProviders: revoked,
                prevScope: prev,
                notice: ownerChanged
                    ? '登录身份已切换，已立即停止并清理旧账号音源与缓存。'
                    : '音乐账号已退出或换绑，已立即停止并清理旧音源。',
            });
            if (ownerChanged) {
                resetHaloAiAvailability();
                void refreshHaloAiStatus();
            }
        } else {
            pauseAllHtmlAudioElements();
        }
    }
    initialScopeHydrated = true;

    for (const existing of listOnlineMusicProviders()) {
        if (!wantedIds.has(existing.id)) {
            unregisterOnlineMusicProvider(existing.id);
        }
    }
    for (const d of sorted) {
        registerOnlineMusicProvider(createHaloOnlineProvider(d, {
            onBindingChanged: async (action, pid) => {
                if (action) {
                    broadcastHaloAuthChange(action, pid ?? d.id);
                }
                await refreshHaloProviders();
            },
        }));
    }
}

function installAudioOwnershipLock(): void {
    if (audioLockInstalled || typeof window === 'undefined') return;
    audioLockInstalled = true;
    const handle = createAudioOwnershipCoordinator({
        source: 'folia',
        onYield: () => pauseAllHtmlAudioElements(),
    });
    window.__HALO_MUSIC_AUDIO_LOCK__ = handle;
    document.addEventListener('play', (ev) => {
        if (ev.target instanceof HTMLAudioElement) {
            handle.claim();
        }
    }, true);
    window.addEventListener('beforeunload', () => handle.dispose());
}

/**
 * Boots the Halo multi-provider adapter when running inside Halo (`/music`).
 * Returns `false` in standalone upstream tests so upstream behavior stays intact.
 */
export async function bootHaloFrontstage(): Promise<boolean> {
    if (!hasHaloRuntimeConfig()) return false;
    disableDesktopStageAndLegacySync();
    enforceHaloDiagnosticsPolicy();
    installHaloSiteThemeSync();
    enableHaloPrivacyScope(true);
    enableHaloNavidromeGuard(true);
    installAudioOwnershipLock();

    try {
        const descriptors = await fetchHaloProviders();
        syncProvidersAndScope(descriptors);
    } catch (err) {
        console.warn('[HaloMusic] Failed to load /music/v1/providers on boot:', err);
    }

    installHaloCrossTabAuthWatch((ev) => {
        if (ev.action === 'unbound' || ev.action === 'logout' || ev.action === 'rebind') {
            clearRevokedPlaybackState({
                fullReset: ev.action === 'logout' || !ev.providerId,
                revokedProviders: ev.providerId ? new Set([ev.providerId]) : undefined,
                notice: '检测到其他标签页退出或换绑了音乐账号，已停止并清理旧音源。',
            });
        }
        void refreshHaloProviders();
    });

    void initHaloConfigSyncDriver(createFoliaStoreDriver()).then(res => {
        if (typeof window === 'undefined') return;
        window.__HALO_MUSIC_CONFIG_SNAPSHOT__ = res;
    });

    void refreshHaloAiStatus();

    if (!visibilityWatchInstalled && typeof document !== 'undefined') {
        visibilityWatchInstalled = true;
        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'visible') {
                void fetchHaloProviders().then(syncProvidersAndScope).catch(() => undefined);
            }
        });
    }
    return true;
}
