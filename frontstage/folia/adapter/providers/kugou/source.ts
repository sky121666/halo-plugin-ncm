import { kugouCovers } from '../../../services/onlineMusic/web/kugou/coverCapability';
import type { HaloCoverVariant, HaloSourcePolicy } from '../../haloSourcePolicy';

// KuGou uses playlist entry IDs for exact removal from a bound playlist.
export default {
    id: 'kugou',
    about: {
        order: 50,
        name: '酷狗',
        credit: {
            name: 'KuGouMusicApi',
            usage: '酷狗音乐签名与登录协议参考',
            license: 'MIT',
            href: 'https://github.com/MakcRe/KuGouMusicApi',
        },
    },
    badgeColor: '#0284C7',
    covers: {
        source: kugouCovers,
        variants: new Map<string, HaloCoverVariant>([
            ['fixed', {}],
            ['kugou', { size: requested => requested }],
        ]),
    },
    federatedSearchAccess: 'account',
    needsAlbumCatalogLookup: data => data.albumCatalogVerified !== 'true'
        && Boolean(data.albumAudioId || data.mixSongId),
    playlistKind(playlist) {
        const id = String(playlist.id);
        if (id.startsWith('rank:')) return 'TOPLIST';
        if (id.startsWith('kugou-card-') || id.startsWith('kugou-personal-card-')) return 'RECOMMENDATION';
        if (playlist.isOwned === true && !playlist.providerData?.playlistKind) {
            if (id === '2' || String(playlist.providerData?.listId) === '2') return 'LIKED';
            if (['我喜欢', '我喜欢的音乐'].includes(playlist.name.trim())) return 'OWNED_SYSTEM';
        }
        return undefined;
    },
    playlistRows: {
        unscopedId: data => typeof data.playlistRowId === 'string' && data.playlistRowId ? data.playlistRowId : null,
        omitLiked: true,
    },
} satisfies HaloSourcePolicy;
