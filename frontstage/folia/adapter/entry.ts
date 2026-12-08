// AGPL-3.0 · Thin Halo bootstrap entry mounted from src/bootstrap.tsx (Seam 2)

import {
    listOnlineMusicProviders,
    registerOnlineMusicProvider,
    unregisterOnlineMusicProvider,
} from '../services/onlineMusic/providerRegistry';
import { fetchHaloProviders, hasHaloRuntimeConfig, type HaloProviderDescriptorDto } from './haloApi';
import { createAudioOwnershipCoordinator, type AudioOwnershipHandle } from './haloAudioOwnership';
import { loadFoliaSiteDefaults, loadMyFoliaConfig } from './haloConfigSync';
import { enableHaloNavidromeGuard } from './haloNavidromeBridge';
import {
    enableHaloPrivacyScope,
    setActivePrivacyScope,
    type ProviderBindingEpoch,
} from './haloPrivacyScope';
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

function syncProvidersAndScope(descriptors: HaloProviderDescriptorDto[]): void {
    let ownerKey = 'guest';
    const epochs: Record<string, ProviderBindingEpoch> = {};
    const wantedIds = new Set<string>();

    const sorted = descriptors
        .filter(d => d.enabled && d.playbackSurface === 'audio')
        .sort((a, b) => (a.order ?? 100) - (b.order ?? 100));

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

    const { changed } = setActivePrivacyScope(ownerKey, epochs);
    if (changed) {
        pauseAllHtmlAudioElements();
    }

    for (const existing of listOnlineMusicProviders()) {
        if (!wantedIds.has(existing.id)) {
            unregisterOnlineMusicProvider(existing.id);
        }
    }
    for (const d of sorted) {
        registerOnlineMusicProvider(createHaloOnlineProvider(d));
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
    enableHaloPrivacyScope(true);
    enableHaloNavidromeGuard(true);
    installAudioOwnershipLock();

    try {
        const descriptors = await fetchHaloProviders();
        syncProvidersAndScope(descriptors);
    } catch (err) {
        console.warn('[HaloMusic] Failed to load /music/v1/providers on boot:', err);
    }

    void Promise.allSettled([loadFoliaSiteDefaults(), loadMyFoliaConfig()]).then(([def, me]) => {
        if (typeof window === 'undefined') return;
        window.__HALO_MUSIC_CONFIG_SNAPSHOT__ = {
            defaults: def.status === 'fulfilled' ? def.value : {},
            personal: me.status === 'fulfilled' ? me.value : null,
        };
    });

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
