// @vitest-environment jsdom
import { afterEach, expect, it, vi } from 'vitest';

const port = vi.hoisted(() => ({
    read: vi.fn(), navigate: vi.fn(), close: vi.fn(), scope: vi.fn(() => ({ generation: 1 })),
}));
vi.mock('../../../src/services/foliaPlaylist/foliaPlaylistStorage', () => ({ readPlaylistRow: port.read }));
vi.mock('../../../src/halo/haloPrivacyScope', () => ({ getActivePrivacyScope: port.scope }));
vi.mock('../../../src/stores/usePlayingSongLocatorStore', () => ({
    usePlayingSongLocatorStore: { getState: () => ({ navigator: { navigateToCollection: port.navigate } }) },
}));
vi.mock('../../../src/stores/useSettingsModalStore', () => ({
    useSettingsModalStore: { getState: () => ({ settingsModalState: { isOpen: true }, closeSettings: port.close }) },
}));
import { openQuotaPlaylist } from '../../../src/halo/haloLibraryNavigation';

afterEach(() => { vi.clearAllMocks(); });

it('navigates through the app to the local playlist ID, including the dynamic favorites row', async () => {
    port.read.mockResolvedValue({ id: 'fav-A', isFavorite: true, name: '喜欢', entryCount: 503 });
    expect(await openQuotaPlaylist('fav-A', () => true)).toBe(true);
    expect(port.read).toHaveBeenCalledWith('fav-A');
    expect(port.close).toHaveBeenCalledOnce();
    expect(port.navigate).toHaveBeenCalledWith(expect.objectContaining({
        type: 'playlist', source: 'local', id: 'playlist-fav-A', playlistId: 'fav-A', isVirtual: true, trackCount: 503,
    }), 'home');
});

it('keeps settings open if the row is gone or the account or quota changed', async () => {
    port.read.mockResolvedValueOnce(undefined).mockResolvedValue({ id: 'lost' });
    expect(await openQuotaPlaylist('lost', () => true)).toBe(false);
    expect(await openQuotaPlaylist('lost', () => false)).toBe(false);
    port.scope.mockReturnValueOnce({ generation: 0 });
    expect(await openQuotaPlaylist('lost', () => true)).toBe(false);
    expect(port.close).not.toHaveBeenCalled();
    expect(port.navigate).not.toHaveBeenCalled();
});
