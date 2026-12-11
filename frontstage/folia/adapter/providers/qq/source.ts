import { toSourceSong } from '../../../mods/folium/registries/sourceDtos';
import { qqCovers } from '../../../services/onlineMusic/web/qq/coverCapability';
import type { HaloCoverVariant, HaloSourcePolicy } from '../../haloSourcePolicy';
import { qqQrLogin } from './login';

// QQ's direct and federated access differ, and only numeric user playlists can be managed.
const isPlaylistId = (id: string | number) => /^[1-9]\d{0,18}$/.test(String(id));
const songOrigin = 'https://y.qq.com';
const isSongMid = (id: unknown): id is string => typeof id === 'string' && id === id.trim()
    && /^[A-Za-z0-9]{6,32}$/.test(id) && /[A-Za-z]/.test(id);

export default {
    id: 'qq',
    about: { order: 40, name: 'QQ' },
    badgeColor: '#16A34A',
    covers: {
        source: qqCovers,
        variants: new Map<string, HaloCoverVariant>([
            ['fixed', {}],
            ['qq-photo', { size: requested => [300, 800, 1200].find(size => size >= requested) ?? 1200, hasOriginal: () => true }],
            ['qq-playlist', { size: requested => [150, 300, 600].find(size => size >= requested) ?? 600 }],
        ]),
    },
    explore: { seedId: /^[A-Za-z0-9]{1,64}$/, personalSeedsOnly: true },
    federatedSearchAccess: 'account',
    loginSelfCheck: true,
    qrLogin: qqQrLogin,
    songPage: {
        origin: songOrigin,
        fallback(id, song) {
            const { data, lyricIds } = toSourceSong(song);
            const mid = [data?.songMid, data?.songmid, lyricIds?.qq, id].find(isSongMid);
            return mid ? `${songOrigin}/n/ryqq/songDetail/${mid}` : null;
        },
    },
    playlistKind(playlist) {
        const id = String(playlist.id);
        if (id.startsWith('toplist-')) return 'TOPLIST';
        if (id.startsWith('radio-') || id.startsWith('station-')) return 'RADIO';
        return undefined;
    },
    preferPublicPlaylistById: isPlaylistId,
    canEditPlaylistKind: (kind, id) => kind === 'OWNED_ORDINARY' && isPlaylistId(id),
    canSubscribeToPlaylistId: isPlaylistId,
} satisfies HaloSourcePolicy;
