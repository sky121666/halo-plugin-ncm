// AGPL-3.0 · Resume an interrupted NAS create-and-add from its confirmed playlist.

import type { SongResult } from '../types';
import type { ProviderCollection, ProviderPage } from '../types/onlineMusic';

export class NasPlaylistAddIncomplete extends Error {
    constructor(readonly playlistName: string, readonly canResume: boolean, cause?: unknown) {
        super(canResume
            ? `已创建「${playlistName}」。再次保存会核对曲目并继续加入。`
            : `已创建「${playlistName}」，曲目有变化。请打开该歌单核对已加入的歌曲。`, { cause });
    }
}

interface CreationPort {
    trackId(song: SongResult): string;
    create(name: string): Promise<ProviderCollection>;
    read(playlist: ProviderCollection, limit: number, offset: number): Promise<ProviderPage<SongResult>>;
    append(playlist: ProviderCollection, songs: SongResult[]): Promise<void>;
}

export function createResumableNasPlaylistWriter(port: CreationPort) {
    const batchSize = 50;
    const unfinished = new Map<string, ProviderCollection>();
    const inProgress = new Map<string, Promise<void>>();

    async function readConfirmedCount(playlist: ProviderCollection, wanted: string[]) {
        let count = 0;
        for (;;) {
            const page = await port.read(playlist, batchSize, count);
            if (page.items.some((song, index) => port.trackId(song) !== wanted[count + index])) {
                throw new NasPlaylistAddIncomplete(playlist.name, false);
            }
            count += page.items.length;
            if ((page.total !== undefined && page.total > wanted.length) || (page.hasMore && (count >= wanted.length || page.nextOffset !== count || !page.items.length))) {
                throw new NasPlaylistAddIncomplete(playlist.name, false);
            }
            if (!page.hasMore) {
                if (page.total !== undefined && page.total !== count) throw new NasPlaylistAddIncomplete(playlist.name, false);
                return count;
            }
        }
    }

    async function createOrResume(key: string, name: string, songs: SongResult[], wanted: string[]) {
        const previous = unfinished.get(key);
        const playlist = previous ?? await port.create(name);
        unfinished.set(key, playlist);
        try {
            let count = previous ? await readConfirmedCount(playlist, wanted) : 0;
            while (count < songs.length) {
                const batch = songs.slice(count, count + batchSize);
                await port.append(playlist, batch);
                count += batch.length;
            }
            if (await readConfirmedCount(playlist, wanted) !== wanted.length) {
                throw new NasPlaylistAddIncomplete(playlist.name, true);
            }
            unfinished.delete(key);
        } catch (error) {
            if (error instanceof NasPlaylistAddIncomplete || (error instanceof DOMException && error.name === 'AbortError')) throw error;
            throw new NasPlaylistAddIncomplete(playlist.name, true, error);
        }
    }

    return async (name: string, songs: SongResult[]) => {
        const title = name.trim();
        // Validate every song in the current binding before creating a playlist.
        const wanted = songs.map(port.trackId);
        const key = JSON.stringify([title, wanted]);
        const pending = inProgress.get(key);
        if (pending) return pending;
        const running = createOrResume(key, title, songs, wanted).finally(() => inProgress.delete(key));
        inProgress.set(key, running);
        return running;
    };
}
