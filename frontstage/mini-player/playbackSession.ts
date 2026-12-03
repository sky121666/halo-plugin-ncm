export interface PlaybackTrack {
    id: string;
    title: string;
    artist: string;
    cover?: string;
    durationMs?: number;
    playlistId?: string;
    playlistOffset?: number;
}

export interface PlaybackPosition {
    queue: PlaybackTrack[];
    index: number;
    time: number;
    duration: number;
    playing: boolean;
}

export interface PlaybackView {
    track: PlaybackTrack;
    size: number;
    index: number;
    position: number;
    duration: number;
    phase: 'idle' | 'paused' | 'loading' | 'playing' | 'error';
    trial: boolean;
    note: string;
}

export type LoopMode = 'off' | 'all' | 'one';
export type QueueTrack = Readonly<Required<Pick<PlaybackTrack, 'id' | 'title' | 'artist' | 'cover'>>>;

export interface FoliaControls {
    getQueue(): readonly QueueTrack[];
    getSettings(): { volume: number; loopMode: LoopMode; liked: boolean | null; canLike: boolean; canPlayAt: boolean };
    setVolume(value: number): boolean;
    setLoopMode(mode: LoopMode): boolean;
    setLiked(value: boolean): Promise<void>;
    playAt(index: number): boolean;
}

export interface FoliaPlayback {
    controls?: FoliaControls;
    view(): PlaybackView;
    resume?(): Promise<void>;
    toggle(): void;
    step(direction: -1 | 1): void;
    seek(position: number): void;
    play(position: PlaybackPosition): void;
    playPlaylist(id: string, signal: AbortSignal, fromEntry?: boolean): Promise<void | 'binding-required' | 'empty'>;
    restorePersonal?(autoplay: boolean, signal?: AbortSignal): Promise<boolean>;
    openLyrics(selection: PlaybackPosition | null): void;
    subscribe(change: () => void): () => void;
}

export type FoliaFrame = HTMLIFrameElement & {
    ncmPlayback?: FoliaPlayback;
    ncmReturnToBlog?: () => void;
    ncmDocumentOwner?: string;
};

export function owningFoliaFrame(): FoliaFrame | undefined {
    const frame = typeof window !== 'undefined' ? window.frameElement : null;
    if (frame?.matches('iframe[data-ncm-folia-frame]')) return frame as FoliaFrame;
}

type PlaybackStamp = { tab: string; at: number };
export type PlaybackSession = PlaybackPosition & PlaybackStamp;

const sessionKey = 'ncm-player:v1';
const tabKey = 'ncm-player:tab';
const retention = 7 * 24 * 3600_000;
const resumeWindow = 60_000;
const maxTracks = 300;

export const musicLyricsPath = '/music?view=lyrics';

export const isPlaybackId = (id: unknown): id is string => typeof id === 'string' && /^[1-9]\d{0,19}$/.test(id);
export const playbackTime = (time: unknown) => typeof time === 'number' && Number.isFinite(time) ? Math.max(0, time) : 0;

export function resumeTimeForMedia(time: number, duration: number, trial: boolean) {
    const position = playbackTime(time);
    if (!Number.isFinite(duration) || duration <= 0) return position;
    if (trial) return position < duration ? position : 0;
    return Math.min(position, Math.max(0, duration - 0.25));
}

function read(storage: 'localStorage' | 'sessionStorage', key: string) {
    try { return window[storage].getItem(key); } catch { return null; }
}

function write(storage: 'localStorage' | 'sessionStorage', key: string, value: string) {
    try { window[storage].setItem(key, value); } catch { /* Playback also works without storage. */ }
}

const tab = read('sessionStorage', tabKey) || Math.random().toString(36).slice(2);
write('sessionStorage', tabKey, tab);

// A duplicated tab can inherit sessionStorage. Each live document needs its own playback owner.
export const documentOwner = (typeof window !== 'undefined' && owningFoliaFrame()?.ncmDocumentOwner)
    || Math.random().toString(36).slice(2);

function safeTrack(value: unknown): PlaybackTrack | null {
    if (!value || typeof value !== 'object' || !('id' in value) || !isPlaybackId(value.id)) return null;
    const track = value as PlaybackTrack & { src?: unknown };
    if (track.src !== undefined) {
        try {
            if (typeof track.src !== 'string') return null;
            const source = new URL(track.src, location.origin);
            if (source.origin !== location.origin || source.pathname !== '/music/play/' + track.id) return null;
        } catch { return null; }
    }
    const cover = typeof track.cover === 'string' && /^https?:\/\//.test(track.cover) ? track.cover : undefined;
    return {
        id: track.id,
        title: typeof track.title === 'string' ? track.title.slice(0, 500) : '未知歌曲',
        artist: typeof track.artist === 'string' ? track.artist.slice(0, 500) : '',
        cover,
        durationMs: playbackTime(track.durationMs),
        ...(isPlaybackId(track.playlistId) && Number.isSafeInteger(track.playlistOffset)
            && track.playlistOffset! >= 0 ? {playlistId: track.playlistId, playlistOffset: track.playlistOffset} : {}),
    };
}

function normalize(position: PlaybackPosition): PlaybackPosition | null {
    if (!Array.isArray(position.queue) || !Number.isInteger(position.index)) return null;
    const selected = safeTrack(position.queue[position.index]);
    if (!selected) return null;
    const queue: PlaybackTrack[] = [];
    let index = -1;
    const start = Math.max(0, Math.min(position.index - Math.floor(maxTracks / 2), position.queue.length - maxTracks));
    for (const [offset, item] of position.queue.slice(start, start + maxTracks).entries()) {
        const track = safeTrack(item);
        if (!track) continue;
        if (start + offset === position.index) index = queue.length;
        queue.push(track);
    }
    if (index === -1) return null;
    return {
        queue,
        index,
        time: playbackTime(position.time),
        duration: playbackTime(position.duration),
        playing: position.playing === true,
    };
}

export function readPlaybackSession(thisTabOnly = false): PlaybackSession | (PlaybackStamp & { closed: true }) | null {
    try {
        const saved = JSON.parse(read('sessionStorage', sessionKey) ?? read('localStorage', sessionKey) ?? 'null');
        if (saved?.v !== 1) return null;
        if (!Number.isFinite(saved.at) || Date.now() - saved.at > retention || typeof saved.tab !== 'string') return null;
        if (thisTabOnly && saved.tab !== tab) return null;
        if (saved.closed === true) return { closed: true, tab: saved.tab, at: saved.at };
        const position = normalize(saved);
        return position ? { ...position, tab: saved.tab, at: saved.at } : null;
    } catch { return null; }
}

export const isNewerPlaybackSession = (session: PlaybackStamp, lastWrite: number) =>
    session.tab === tab && session.at > lastWrite;

export const canResumePlayback = (session: PlaybackSession) =>
    session.tab === tab && session.playing && Date.now() - session.at < resumeWindow;

export function readResumablePlaybackSession(): PlaybackSession | null {
    const saved = readPlaybackSession();
    return saved && !('closed' in saved) && canResumePlayback(saved) ? saved : null;
}

export function readPersonalPlaybackHint(): {playing: boolean; at: number} | null {
    try {
        const hint = JSON.parse(read('sessionStorage', 'ncm-player:personal-pending') ?? 'null');
        const age = Date.now() - hint?.at;
        return typeof hint?.playing === 'boolean' && Number.isFinite(hint.at) && age >= 0 && age < retention
            ? {playing: hint.playing, at: hint.at} : null;
    } catch { return null; }
}

export function shouldResumePlayback() {
    const hint = readPersonalPlaybackHint();
    return hint ? hint.playing && Date.now() - hint.at < resumeWindow : !!readResumablePlaybackSession();
}

// Relinquishing a tab must not overwrite the new owner's shared record.
export function pauseTabResume() {
    const saved = readPlaybackSession(true);
    if (saved && !('closed' in saved) && saved.playing) {
        write('sessionStorage', sessionKey, JSON.stringify({...saved, v: 1, playing: false, at: Date.now()}));
    }
    const hint = readPersonalPlaybackHint();
    if (hint?.playing) write('sessionStorage', 'ncm-player:personal-pending', JSON.stringify({...hint, playing: false}));
}

/** A fresh visit gets one attempt; existing sessions follow the independent resume setting. */
export function claimEntryAutoplay(): boolean {
    const key = 'ncm-player:entry-attempted';
    try {
        if (sessionStorage.getItem(key)) return false;
        sessionStorage.setItem(key, '1');
        const navigation = performance.getEntriesByType('navigation')[0] as PerformanceNavigationTiming | undefined;
        if (navigation?.type === 'reload' || navigation?.type === 'back_forward') return false;
        return !readPersonalPlaybackHint() && !readPlaybackSession(true);
    } catch {
        return false;
    }
}

export function notifyPlaybackBlocked() {
    owningFoliaFrame()?.dispatchEvent(new Event('ncm:playback-blocked'));
}

export function rememberPlayback(position: PlaybackPosition) {
    const state = normalize(position);
    if (!state) return 0;
    const at = Date.now();
    // `src` stays a relative playback endpoint for compatibility with existing Folia sessions.
    const queue = state.queue.map(track => ({...track, src: '/music/play/' + track.id}));
    const snapshot = JSON.stringify({...state, queue, v: 1, tab, at, owner: documentOwner});
    write('sessionStorage', sessionKey, snapshot);
    write('localStorage', sessionKey, snapshot);
    return at;
}

export function forgetPlayback() {
    const closed = JSON.stringify({v: 1, closed: true, tab, at: Date.now()});
    write('sessionStorage', sessionKey, closed);
    write('localStorage', sessionKey, closed);
}

const activeKey = 'ncm-player:active';
const startingKey = 'ncm-player:starting';
const channelName = 'ncm-player';
const legacyActivityWindow = 8_000;

function legacyOwnerExpiry(raw: string | null, remoteUpdate = false) {
    try {
        const saved = JSON.parse(raw ?? 'null');
        return saved?.v === 1 && !saved.owner && saved.playing === true && (remoteUpdate || saved.tab !== tab)
            && Number.isFinite(saved.at) && saved.at <= Date.now() ? saved.at + legacyActivityWindow : 0;
    } catch { return 0; }
}

let legacyUntil = legacyOwnerExpiry(read('localStorage', sessionKey));

function claimOwner(key: string) {
    try {
        const value = JSON.parse(read('localStorage', key) ?? 'null');
        return value?.until > Date.now() && typeof value.owner === 'string' ? value.owner as string : '';
    } catch { return ''; }
}

function lease(key: string, owner: string, milliseconds: number) {
    write('localStorage', key, JSON.stringify({owner, until: Date.now() + milliseconds}));
}

function releaseLease(key: string, owner: string) {
    try {
        if (claimOwner(key) === owner) window.localStorage.removeItem(key);
    } catch { /* Storage is optional when a live channel is available. */ }
}

function openChannel() {
    try { return new BroadcastChannel(channelName); } catch { return undefined; }
}

export function playingElsewhere() {
    const owner = claimOwner(activeKey);
    return owner ? owner !== documentOwner : Math.max(peerUntil, legacyUntil) > Date.now();
}

let peerUntil = 0;
let peerOwner = '';

export function observePlaybackOwner(change: (elsewhere: boolean) => void) {
    let previous = playingElsewhere();
    let expiry: number | undefined;
    const channel = openChannel();
    const check = () => {
        window.clearTimeout(expiry);
        const elsewhere = playingElsewhere();
        if (elsewhere !== previous) { previous = elsewhere; change(elsewhere); }
        if (elsewhere) expiry = window.setTimeout(check, 15_100);
    };
    const onStorage = (event: StorageEvent) => {
        if (event.key === sessionKey) legacyUntil = legacyOwnerExpiry(event.newValue, true);
        if (event.key === activeKey || event.key === sessionKey) check();
    };
    if (channel) {
        channel.onmessage = ({data}) => {
            if (typeof data?.owner !== 'string' || data.owner === documentOwner) return;
            if (data.t === 'quiet' && peerOwner === data.owner) { peerUntil = 0; peerOwner = ''; }
            if ((data.t === 'busy' && data.to === documentOwner) || data.t === 'play' || data.t === 'audible') {
                peerOwner = data.owner;
                peerUntil = Date.now() + 15_000;
            }
            check();
        };
        channel.postMessage({t: 'probe', owner: documentOwner});
    }
    window.addEventListener('storage', onStorage);
    check();
    return () => { window.clearTimeout(expiry); channel?.close(); window.removeEventListener('storage', onStorage); };
}

let sourceReserved = false;
export function holdPlaybackSource() {
    if (playingElsewhere()) return false;
    lease(activeKey, documentOwner, 15_000);
    sourceReserved = true;
    return true;
}
export function releasePlaybackSource() {
    sourceReserved = false;
    releaseLease(activeKey, documentOwner);
    const channel = openChannel();
    channel?.postMessage({t: 'quiet', owner: documentOwner});
    channel?.close();
}

// Avoid loading Folia and querying a library on a passive page while another document is starting or playing.
export async function whenPlaybackIsFree(start: (signal: AbortSignal) => Promise<unknown>) {
    const attempt = async (locked: boolean) => {
        if (playingElsewhere() || claimOwner(activeKey) || claimOwner(startingKey)) return;
        const owner = documentOwner;
        const controller = new AbortController();
        const channel = openChannel();
        const onStorage = (event: StorageEvent) => {
            if (event.key === activeKey && playingElsewhere()) controller.abort();
        };
        if (channel) channel.onmessage = ({data}) => {
            if (data?.owner !== owner && (data?.t === 'play' || (data?.t === 'busy' && data.to === owner))) controller.abort();
        };
        window.addEventListener('storage', onStorage);
        lease(startingKey, owner, 55_000);
        try {
            channel?.postMessage({t: 'probe', owner});
            // On LAN HTTP, Web Locks may be unavailable. Recheck the shared claim after live peers can reply.
            await new Promise(resolve => window.setTimeout(resolve, 120));
            if (controller.signal.aborted || claimOwner(activeKey) || ((!locked || !channel) && claimOwner(startingKey) !== owner)
                || document.visibilityState !== 'visible') return;
            await start(controller.signal);
        } finally {
            channel?.close();
            window.removeEventListener('storage', onStorage);
            releaseLease(startingKey, owner);
        }
    };
    if (!navigator.locks) return attempt(false);
    await navigator.locks.request(startingKey, {ifAvailable: true}, lock => lock ? attempt(true) : undefined);
}

export function playbackOwnership(onOtherPlay: () => void) {
    const owner = documentOwner;
    const channel = openChannel();
    let active = false;
    let renewedAt = 0;
    const touch = () => {
        if (!active || Date.now() - renewedAt < 4_000) return;
        renewedAt = Date.now();
        lease(activeKey, owner, 15_000);
        if (!claimOwner(activeKey)) channel?.postMessage({t: 'audible', owner});
    };
    const release = () => {
        if (!active) return;
        active = false;
        if (!sourceReserved) {
            releaseLease(activeKey, owner);
            channel?.postMessage({t: 'quiet', owner});
        }
    };
    const yieldPlayback = () => { release(); pauseTabResume(); onOtherPlay(); };
    if (channel) channel.onmessage = ({data}) => {
        if (data?.t === 'play' && !sourceReserved && (data.owner ? data.owner !== owner : data.tab !== tab)) yieldPlayback();
        if (active && data?.t === 'probe' && data.owner !== owner) channel.postMessage({t: 'busy', owner, to: data.owner});
    };
    const onStorage = (event: StorageEvent) => {
        if (!channel && event.key === activeKey && playingElsewhere() && !sourceReserved) yieldPlayback();
    };
    window.addEventListener('storage', onStorage);
    return {
        claim() {
            if (playingElsewhere()) { yieldPlayback(); return; }
            active = true; renewedAt = 0; touch(); channel?.postMessage({t: 'play', tab, owner});
        },
        touch, release,
        close() { release(); channel?.close(); window.removeEventListener('storage', onStorage); },
    };
}
