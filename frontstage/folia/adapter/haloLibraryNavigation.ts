// AGPL-3.0 · Use the same local playlist descriptor and history entry as the Folia home card.
import { createLocalGridViewCollection } from '../components/app/home/gridViewCollectionAdapters';
import { usePlayingSongLocatorStore } from '../stores/usePlayingSongLocatorStore';
import { useSettingsModalStore } from '../stores/useSettingsModalStore';
import { readPlaylistRow } from '../services/foliaPlaylist/foliaPlaylistStorage';
import { getActivePrivacyScope } from './haloPrivacyScope';

export async function openQuotaPlaylist(id: string, stillCurrent: () => boolean) {
    const { generation } = getActivePrivacyScope();
    const row = await readPlaylistRow(id);
    const navigator = usePlayingSongLocatorStore.getState().navigator;
    const settings = useSettingsModalStore.getState();
    if (!navigator || !row || generation !== getActivePrivacyScope().generation || !stillCurrent()
        || !settings.settingsModalState.isOpen) return false;
    const collection = createLocalGridViewCollection({
        id: `playlist-${row.id}`, playlistId: row.id, type: 'playlist', name: row.name,
        songs: [], trackCount: row.entryCount, isVirtual: row.isFavorite,
    });
    settings.closeSettings();
    navigator.navigateToCollection(collection, 'home');
    return true;
}
