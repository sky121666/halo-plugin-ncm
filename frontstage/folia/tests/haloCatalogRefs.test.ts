// AGPL-3.0 · A target the song already names opens as it is; only a target without a ref is asked about.
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { UnifiedSong } from '../../../src/types';
import type { OnlineMusicProvider } from '../../../src/types/onlineMusic';
import { resolveSongCatalogRef, resolveSongCatalogRefSet } from '../../../src/services/onlineMusic/catalogRefs';
import {
    registerOnlineMusicProvider,
    unregisterOnlineMusicProvider,
} from '../../../src/services/onlineMusic/providerRegistry';

const registered: string[] = [];

function register(
    providerId: string,
    resolveSongCatalogRefs: (song: UnifiedSong) => Promise<UnifiedSong>,
    canUseEmbeddedSongCatalogRef = () => true,
) {
    const provider = {
        id: providerId,
        catalog: { resolveSongCatalogRefs, canUseEmbeddedSongCatalogRef },
    } as unknown as OnlineMusicProvider;
    registerOnlineMusicProvider(provider);
    registered.push(providerId);
}

afterEach(() => {
    registered.splice(0).reverse().forEach(id => unregisterOnlineMusicProvider(id as never));
});

const songWithRefs = (providerId: string): UnifiedSong => ({
    id: 'track',
    name: 'Track',
    durationMs: 1,
    sourceRef: { kind: 'online', providerId },
    album: { id: 'album-1', name: 'Album', catalogRef: { providerId, kind: 'album', id: 'album-1' } },
    artists: [{ id: 'artist-1', name: 'Artist', catalogRef: { providerId, kind: 'artist', id: 'artist-1' } }],
} as unknown as UnifiedSong);

describe('Catalog refs the song already carries', () => {
    it('opens an album by the ref it already has, without asking the provider', async () => {
        const resolve = vi.fn();
        register('qq', resolve);
        const song = songWithRefs('qq');

        await expect(resolveSongCatalogRef(song, 'album', song.album)).resolves.toEqual({
            providerId: 'qq', kind: 'album', id: 'album-1',
        });
        expect(resolve).not.toHaveBeenCalled();
    });

    it('asks the provider for an album that has no ref yet', async () => {
        const resolve = vi.fn(async (song: UnifiedSong) => ({
            ...song,
            album: { ...song.album, catalogRef: { providerId: 'qq', kind: 'album' as const, id: 'album-2' } },
        }));
        register('qq', resolve);
        const song = { ...songWithRefs('qq'), album: { id: 'album-2', name: 'Album' } } as UnifiedSong;

        await expect(resolveSongCatalogRef(song, 'album', song.album)).resolves.toEqual({
            providerId: 'qq', kind: 'album', id: 'album-2',
        });
        expect(resolve).toHaveBeenCalledTimes(1);
    });

    it('asks the provider to verify an embedded album ref when the adapter requires it', async () => {
        const resolve = vi.fn(async (song: UnifiedSong) => ({
            ...song,
            album: { ...song.album, catalogRef: { providerId: 'kugou', kind: 'album' as const, id: 'verified' } },
        }));
        register('kugou', resolve, () => false);
        const song = songWithRefs('kugou');

        await expect(resolveSongCatalogRef(song, 'album', song.album)).resolves.toMatchObject({ id: 'verified' });
        expect(resolve).toHaveBeenCalledTimes(1);
    });

    it('takes album and artists by their refs, and asks only for the one that has none', async () => {
        const resolve = vi.fn(async (song: UnifiedSong) => ({
            ...song,
            artists: song.artists.map(artist => ({
                ...artist,
                catalogRef: { providerId: 'qq', kind: 'artist' as const, id: artist.id },
            })),
        }));
        register('qq', resolve);
        const song = songWithRefs('qq');

        await expect(resolveSongCatalogRefSet(song, { album: true, artists: true })).resolves.toMatchObject({
            album: { providerId: 'qq', kind: 'album', id: 'album-1' },
            artists: [{ providerId: 'qq', kind: 'artist', id: 'artist-1' }],
        });
        expect(resolve).not.toHaveBeenCalled();

        const oneMissing = {
            ...song,
            artists: [...song.artists, { id: 'artist-2', name: 'Second' }],
        } as UnifiedSong;
        await resolveSongCatalogRefSet(oneMissing, { album: true, artists: true });
        expect(resolve).toHaveBeenCalledTimes(1);
    });
});
