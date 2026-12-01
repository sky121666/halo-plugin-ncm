import type { SongResult } from '../types';
import { getPlaybackSourceRef } from '../utils/appPlaybackGuards';

// Personal recommendations can contain public songs. Their queue belongs to the listener,
// while playing the same song from a public catalogue keeps the usual public behaviour.
export function isPersonalPlaybackSong(song: SongResult) {
    const ref = getPlaybackSourceRef(song);
    return ref.kind === 'online' && (ref.providerData?.haloPrivate === true
        || ref.providerData?.haloPersonalQueue === true || ref.variant === 'cloud'
        || song.sourceType === 'cloud' || song.t === 1 || song.t === 2);
}

export function withoutPersonalLyrics<T extends SongResult>(song: T): T {
    if (!('onlineLyricsState' in song)) return song;
    const { onlineLyricsState: _state, ...catalogue } = song;
    return catalogue as T;
}
