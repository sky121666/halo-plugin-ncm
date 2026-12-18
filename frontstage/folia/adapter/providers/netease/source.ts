import { neteaseCovers } from '../../../services/onlineMusic/web/netease/coverCapability';
import type { HaloCoverVariant, HaloSourcePolicy } from '../../haloSourcePolicy';
import { neteaseLyrics } from './lyrics';

const songOrigin = 'https://music.163.com';
const numericId = /^[1-9][0-9]{0,18}$/;

// NetEase protocol and presentation declarations for the Halo Web adapter.
export default {
    id: 'netease',
    about: {
        order: 10,
        name: '网易云',
        credit: {
            name: 'NeteaseCloudMusicApi (MFC-Creations)',
            usage: '网易云音乐协议与加解密参考',
            license: 'MIT',
            href: 'https://github.com/MFC-Creations/NeteaseCloudMusicApi',
        },
    },
    badgeColor: '#E11D48',
    covers: {
        source: neteaseCovers,
        variants: new Map<string, HaloCoverVariant>([
            ['fixed', {}],
            ['netease', { size: requested => requested, hasOriginal: (size, initial) => size !== null || initial !== null }],
        ]),
    },
    explore: { seedId: numericId },
    loginSelfCheck: true,
    feeFromTrack: opaqueIds => {
        const fee = opaqueIds?.fee;
        const value = typeof fee === 'string' && /^\d+$/.test(fee) ? Number(fee) : NaN;
        return Number.isSafeInteger(value) ? value : undefined;
    },
    songPage: {
        origin: songOrigin,
        fallback(id, song) {
            if (typeof song.id === 'number' && !song.sourceRef && !Number.isSafeInteger(song.id)) return null;
            const catalogId = id.trim().replace(/^0+/, '');
            if (!numericId.test(catalogId) || (catalogId.length === 19 && catalogId > '9223372036854775807')) return null;
            return `${songOrigin}/#/song?id=${catalogId}`;
        },
    },
    unavailableIsRestricted: true,
    lyrics: neteaseLyrics,
} satisfies HaloSourcePolicy;
