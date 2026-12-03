import type { SongResult } from '../types';
import { getPlaybackSourceRef } from '../utils/appPlaybackGuards';
import { toSong } from './haloApi';
import { isPersonalPlaybackSong } from './haloPlaybackPrivacy';
import { isPlaybackId, playbackTime, readPersonalPlaybackHint, type PlaybackTrack } from './playbackSession';

const queueKey = 'ncm-player:personal-queue:v1';
const cursorKey = 'ncm-player:personal-cursor:v1';
const hintKey = 'ncm-player:personal-pending';
const maxTracks = 300;

type Access = 'catalog' | 'personal' | 'private' | 'cloud';
type PersonalTrack = PlaybackTrack & { access: Access };
type Cursor = { owner: string; revision: string; index: number; time: number };
let written: { owner: string; source: SongResult[]; song: SongResult; revision: string; index: number } | undefined;

export function playlistPosition(id: unknown, offset: unknown): Pick<PlaybackTrack, 'playlistId' | 'playlistOffset'> {
    return isPlaybackId(id) && typeof offset === 'number' && Number.isSafeInteger(offset) && offset >= 0
        ? { playlistId: id, playlistOffset: offset } : {};
}

export function songFromPlaybackTrack(track: PlaybackTrack, access: Access = 'catalog') {
    const song = toSong({ id: track.id, name: track.title, artistNames: track.artist,
        coverUrl: track.cover, durationMs: track.durationMs });
    const origin = playlistPosition(track.playlistId, track.playlistOffset);
    if (song.sourceRef.kind === 'online' && (access !== 'catalog' || origin.playlistId)) {
        if (access === 'cloud') song.sourceRef.variant = 'cloud';
        song.sourceRef.providerData = {
            ...(access === 'cloud' || access === 'private' ? { haloPrivate: true } : {}),
            ...(access === 'personal' ? { haloPersonalQueue: true } : {}),
            ...(origin.playlistId ? { haloPlaylistId: origin.playlistId, haloPlaylistOffset: origin.playlistOffset } : {}),
        };
    }
    return song;
}

// Keep only a public catalogue image path. Signed parameters, redirects, audio and blob URLs stay out.
function catalogueCover(value: unknown) {
    if (typeof value !== 'string') return undefined;
    return /^(https:\/\/p\d+\.music\.126\.net\/[\w=-]+\/\d+\.(?:jpg|jpeg|png|webp))(?:[?#].*)?$/i.exec(value)?.[1];
}

function trackAccess(song: SongResult): Access {
    const ref = getPlaybackSourceRef(song);
    if (ref.kind === 'online' && (ref.variant === 'cloud' || song.sourceType === 'cloud' || song.t === 1 || song.t === 2)) return 'cloud';
    if (ref.kind === 'online' && ref.providerData?.haloPrivate === true) return 'private';
    return isPersonalPlaybackSong(song) ? 'personal' : 'catalog';
}

function privateTrack(song: SongResult): PersonalTrack | null {
    const ref = getPlaybackSourceRef(song);
    if (ref.kind !== 'online' || ref.providerId !== 'netease' || !isPlaybackId(ref.mediaId)) return null;
    const data = ref.providerData;
    const origin = playlistPosition(data?.haloPlaylistId, data?.haloPlaylistOffset);
    return {
        id: ref.mediaId, access: trackAccess(song), title: song.name.slice(0, 500),
        artist: song.artists.map(artist => artist.name).join(' / ').slice(0, 500),
        cover: catalogueCover(song.album?.coverUrl), durationMs: playbackTime(song.durationMs),
        ...origin,
    };
}

function snapshotQueue(song: SongResult, source: SongResult[]) {
    const selected = privateTrack(song);
    if (!selected) return null;
    let active = source.indexOf(song);
    if (active < 0) active = source.findIndex(item => {
        const ref = getPlaybackSourceRef(item);
        return ref.kind === 'online' && ref.providerId === 'netease' && ref.mediaId === selected.id
            && trackAccess(item) === selected.access && (selected.playlistOffset === undefined
                || ref.providerData?.haloPlaylistOffset === selected.playlistOffset);
    });
    const start = Math.max(0, Math.min(active - Math.floor(maxTracks / 2), source.length - maxTracks));
    const tracks: PersonalTrack[] = active < 0 ? [selected] : [];
    let index = 0;
    for (let i = start; i < source.length && i < start + maxTracks && tracks.length < maxTracks; i++) {
        const track = i === active ? selected : privateTrack(source[i]);
        if (!track) continue;
        if (i === active) index = tracks.length;
        tracks.push(track);
    }
    return { tracks, index };
}

export function clearPersonalPlayback() {
    written = undefined;
    try {
        sessionStorage.removeItem(hintKey);
        sessionStorage.removeItem(cursorKey);
        sessionStorage.removeItem(queueKey);
    } catch { /* Playback is still available in memory. */ }
}

function readCursor(): Cursor | null {
    try {
        const cursor = JSON.parse(sessionStorage.getItem(cursorKey) ?? 'null');
        return typeof cursor?.owner === 'string' && /^[a-f0-9]{64}$/.test(cursor.owner)
            && typeof cursor.revision === 'string' && Number.isSafeInteger(cursor.index)
            && cursor.index >= 0 && cursor.index < maxTracks && Number.isFinite(cursor.time) && cursor.time >= 0 ? cursor : null;
    } catch { return null; }
}

export function hasPersonalPlaybackRecord() {
    if (readPersonalPlaybackHint() && readCursor()) return true;
    clearPersonalPlayback();
    return false;
}

// This check never reads the queue. A first, authoritative guest response also clears a previous login.
export function reconcilePersonalPlayback(owner: string | null) {
    if (!owner || readCursor()?.owner !== owner || !readPersonalPlaybackHint()) clearPersonalPlayback();
}

export function rememberPersonalPlayback(owner: string, song: SongResult, source: SongResult[], time: number, playing: boolean) {
    try {
        if (written?.owner !== owner || written.source !== source || written.song !== song) {
            const queue = snapshotQueue(song, source);
            if (!queue) { clearPersonalPlayback(); return 0; }
            const revision = Math.random().toString(36).slice(2);
            sessionStorage.setItem(queueKey, JSON.stringify({ revision, tracks: queue.tracks }));
            written = { owner, source, song, revision, index: queue.index };
        }
        const at = Date.now();
        const cursor: Cursor = { owner, revision: written.revision, index: written.index, time: playbackTime(time) };
        sessionStorage.setItem(cursorKey, JSON.stringify(cursor));
        sessionStorage.setItem(hintKey, JSON.stringify({ playing, at }));
        return at;
    } catch {
        // A quota failure between writes must not pair yesterday's cursor with today's queue.
        clearPersonalPlayback();
        return 0;
    }
}

function decodeTrack(raw: PersonalTrack | null) {
    if (!raw || !isPlaybackId(raw.id) || typeof raw.title !== 'string' || typeof raw.artist !== 'string'
        || !['catalog', 'personal', 'private', 'cloud'].includes(raw.access)) return null;
    const origin = playlistPosition(raw.playlistId, raw.playlistOffset);
    return songFromPlaybackTrack({ id: raw.id, title: raw.title.slice(0, 500), artist: raw.artist.slice(0, 500),
        cover: catalogueCover(raw.cover), durationMs: playbackTime(raw.durationMs),
        ...origin }, raw.access);
}

/** Call only with the owner of the freshly verified binding. Never open another owner's queue. */
export function readPersonalPlayback(owner: string) {
    const cursor = readCursor();
    try {
        if (cursor?.owner === owner && readPersonalPlaybackHint()) {
            const stored = JSON.parse(sessionStorage.getItem(queueKey) ?? 'null');
            if (stored?.revision === cursor.revision && Array.isArray(stored.tracks)
                && stored.tracks.length <= maxTracks && cursor.index < stored.tracks.length) {
                const queue = (stored.tracks as PersonalTrack[]).map(decodeTrack);
                if (queue.every(song => song !== null)) return { song: queue[cursor.index], queue, time: cursor.time };
            }
        }
    } catch { /* A partial or unreadable record has no resumable selection. */ }
    clearPersonalPlayback();
    return null;
}
