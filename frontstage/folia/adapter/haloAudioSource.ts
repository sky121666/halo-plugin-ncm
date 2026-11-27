import { findPlaybackDecks } from '../components/hifi/useWebEngineYield';
import { usePlaybackStore } from '../stores/usePlaybackStore';

// null means the server supplied this address with guest permissions.
const authorizations = new Map<string, AbortSignal | null>();
const sourceLimit = 200;

function liveSources() {
    const urls = new Set<string | null>([usePlaybackStore.getState().audioSrc]);
    for (const deck of findPlaybackDecks(null)) {
        urls.add(deck.currentSrc);
        urls.add(deck.getAttribute('src'));
    }
    return urls;
}

export function noteHaloAudioSource(url: string, credential: AbortSignal | null) {
    const previous = authorizations.get(url);
    // Prefetch can get the same address with different permissions. Preserve the
    // authority of a source already in a deck, including any guest source still playing.
    if (previous !== undefined && previous !== credential && !previous?.aborted && liveSources().has(url)) return;
    authorizations.delete(url);
    authorizations.set(url, credential);
    if (authorizations.size <= sourceLimit) return;
    const live = liveSources();
    for (const source of authorizations.keys()) {
        if (live.has(source)) continue;
        authorizations.delete(source);
        if (authorizations.size <= sourceLimit) break;
    }
}

export function inheritHaloAudioSource(remoteUrl: string, blobUrl: string) {
    const credential = authorizations.get(remoteUrl);
    if (credential !== undefined) noteHaloAudioSource(blobUrl, credential);
}

export function isRevokedHaloAudioSource(url: string | null | undefined) {
    return Boolean(url && authorizations.get(url)?.aborted);
}

export function playableHaloAudioSource(url: string | undefined) {
    return isRevokedHaloAudioSource(url) ? undefined : url;
}
