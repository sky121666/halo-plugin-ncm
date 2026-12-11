// @vitest-environment jsdom
import { createInstance } from 'i18next';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { I18nextProvider } from 'react-i18next';
import { expect, it, vi } from 'vitest';
import IntegrationPage from '../../../src/components/modal/settings/pages/IntegrationPage';
import type { HaloProviderDescriptorDto } from '../../../src/halo/haloApi';
import { registerHaloOnlineProvider } from '../../../src/halo/haloSourceAdapter';
import zhCN from '../../../src/i18n/locales/zh-CN';
import { omni } from '../../../src/services/onlineMusic/omni';
import { getPlaybackReportSettingProviderId, isPlaybackReportReady } from '../../../src/services/onlineMusic/playbackReportGate';
import { useAudioSettingsStore } from '../../../src/stores/useAudioSettingsStore';
import { useOnlineProviderAccountStore } from '../../../src/stores/useOnlineProviderAccountStore';
import type { SongResult } from '../../../src/types';

vi.mock('../../../src/halo/HaloConfigPanel', () => ({ HaloConfigPanel: () => null }));
vi.mock('../../../src/components/modal/settings/pages/settingsPageContext', () => ({
    useSettingsPage: () => ({
        isElectron: false,
        viewProps: { integration: { discord: {}, lyricApi: {}, stage: {} } },
    }),
}));

const netease: HaloProviderDescriptorDto = {
    id: 'netease',
    displayName: 'NetEase',
    badge: { glyph: 'N', color: '#B91C1C' },
    order: 10,
    enabled: true,
    playbackSurface: 'audio',
    accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
    serverModel: 'FIXED_UPSTREAM',
    capabilities: ['AUTH', 'PLAYBACK', 'LIBRARY_WRITE'],
    operations: ['AUTH', 'PLAYBACK', 'TRACK_LIKE'],
    authFlows: [],
    lyricFormats: [],
    supportsGuestPreflight: false,
    effective: {
        canPublicRead: true, canBind: true, canReadLibrary: true, canWrite: true, bound: true,
        ownerKey: 'fixture-owner', bindingId: 'fixture-binding',
    },
};

const song: SongResult = {
    id: '42', name: 'Fixture song', artists: [], album: { id: '5', name: 'Fixture album' },
    durationMs: 200_000, sourceRef: { kind: 'online', providerId: 'netease', mediaId: '42' },
};

it('shows the authorization limitation and suppresses reports even with a write-enabled binding and an old preference', async () => {
    const fetch = vi.fn(() => Promise.reject(new Error('Unexpected fixture request')));
    vi.stubGlobal('fetch', fetch);
    const config = document.createElement('script');
    config.id = 'halo-music-config';
    config.type = 'application/json';
    document.head.appendChild(config);
    const accountState = useOnlineProviderAccountStore.getState();
    const { playbackReportEnabled } = useAudioSettingsStore.getState();
    const unregister = registerHaloOnlineProvider(netease);
    try {
        useOnlineProviderAccountStore.getState().updateAccount('netease', { status: 'authenticated' });
        useAudioSettingsStore.setState({ playbackReportEnabled: { netease: true } });

        expect(omni.getProviderSummaries().find(provider => provider.providerId === 'netease')?.availability.configured)
            .toBe(true);
        expect(getPlaybackReportSettingProviderId()).toBeNull();
        expect(isPlaybackReportReady(song)).toBe(false);
        expect(omni.canReportPlayback(song)).toBe(false);
        await expect(omni.reportPlayback(song, { playedSeconds: 45, totalSeconds: 200 }))
            .rejects.toMatchObject({ code: 'unsupported', providerId: 'netease' });

        const i18n = createInstance();
        await i18n.init({ lng: 'zh-CN', resources: { 'zh-CN': { translation: zhCN } } });
        const page = document.createElement('div');
        page.innerHTML = renderToStaticMarkup(createElement(I18nextProvider, { i18n }, createElement(IntegrationPage)));
        const row = page.querySelector('[data-settings-row="scrobbleSettings"]');
        expect(row?.querySelector('[role="status"]')?.textContent).toBe('站点暂未接入授权回传');
        expect(row?.querySelector('button')).toBeNull();
        expect(fetch).not.toHaveBeenCalled();
    } finally {
        unregister();
        useOnlineProviderAccountStore.setState(accountState);
        useAudioSettingsStore.setState({ playbackReportEnabled });
        config.remove();
        vi.unstubAllGlobals();
    }
});
