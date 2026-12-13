// AGPL-3.0 · Cross-tab exclusive audio playback lock shared between /music (Folia) and window.MusicPlayer

const CHANNEL_NAME = 'halo-music-audio-owner-v1';
const STORAGE_KEY = 'halo_music_audio_owner_v1';

export interface AudioOwnerClaim {
    tabId: string;
    source: 'folia' | 'mini-player';
    claimedAt: number;
    seq: number;
}

export interface AudioOwnershipHandle {
    readonly tabId: string;
    isOwner(): boolean;
    claim(): AudioOwnerClaim;
    release(): void;
    dispose(): void;
}

export interface StorageLike {
    getItem(key: string): string | null;
    setItem(key: string, value: string): void;
    removeItem(key: string): void;
}

export interface ChannelLike {
    postMessage(data: unknown): void;
    addEventListener(type: 'message', fn: (ev: { data: unknown }) => void): void;
    removeEventListener(type: 'message', fn: (ev: { data: unknown }) => void): void;
    close(): void;
}

let globalSeq = 0;

function randomTabId(prefix: string): string {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
        return `${prefix}:${crypto.randomUUID()}`;
    }
    return `${prefix}:${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

export function createAudioOwnershipCoordinator(options: {
    source: 'folia' | 'mini-player';
    tabId?: string;
    onYield: (winner: AudioOwnerClaim) => void;
    channel?: ChannelLike | null;
    storage?: StorageLike | null;
}): AudioOwnershipHandle {
    const tabId = options.tabId ?? randomTabId(options.source);
    let owned = false;
    let lastClaimAt = 0;
    let lastClaimSeq = 0;

    const storage: StorageLike | null = options.storage !== undefined
        ? options.storage
        : (typeof localStorage !== 'undefined' ? localStorage : null);

    const channel: ChannelLike | null = options.channel !== undefined
        ? options.channel
        : (typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel(CHANNEL_NAME) as unknown as ChannelLike : null);

    const handleIncoming = (raw: unknown): void => {
        if (!raw || typeof raw !== 'object') return;
        const msg = raw as Partial<AudioOwnerClaim> & { kind?: string };
        if (msg.kind === 'probe') {
            if (owned && typeof msg.tabId === 'string' && msg.tabId !== tabId) {
                try {
                    channel?.postMessage({
                        kind: 'claim',
                        tabId,
                        source: options.source,
                        claimedAt: lastClaimAt,
                        seq: lastClaimSeq,
                    });
                } catch {
                    // ignore closed channel
                }
            }
            return;
        }
        if (msg.kind !== 'claim' || typeof msg.tabId !== 'string' || msg.tabId === tabId) return;
        const incomingAt = typeof msg.claimedAt === 'number' ? msg.claimedAt : 0;
        const incomingSeq = typeof msg.seq === 'number' ? msg.seq : 0;
        // BroadcastChannel delivers asynchronously: two tabs that claim in the same millisecond
        // would otherwise each see the other's equal claim and BOTH yield, leaving no owner.
        // Compare against this coordinator's own last claim, then break an exact tie by tabId
        // so exactly one side keeps ownership.
        const winsTie = incomingSeq > lastClaimSeq || (incomingSeq === lastClaimSeq && msg.tabId > tabId);
        if (owned && (incomingAt > lastClaimAt || (incomingAt === lastClaimAt && winsTie))) {
            owned = false;
            options.onYield({
                tabId: msg.tabId,
                source: msg.source === 'mini-player' ? 'mini-player' : 'folia',
                claimedAt: incomingAt,
                seq: incomingSeq,
            });
        }
    };

    const onChannelMessage = (ev: { data: unknown }) => handleIncoming(ev.data);
    channel?.addEventListener('message', onChannelMessage);

    const onStorage = (ev: StorageEvent) => {
        if (ev.key !== STORAGE_KEY || !ev.newValue) return;
        try {
            handleIncoming(JSON.parse(ev.newValue));
        } catch {
            // ignore malformed storage value
        }
    };
    if (typeof window !== 'undefined' && typeof window.addEventListener === 'function' && options.storage === undefined) {
        window.addEventListener('storage', onStorage);
    }

    return {
        tabId,
        isOwner: () => owned,
        claim: () => {
            globalSeq += 1;
            const now = Date.now();
            lastClaimAt = now;
            lastClaimSeq = globalSeq;
            owned = true;
            const payload = { kind: 'claim', tabId, source: options.source, claimedAt: now, seq: globalSeq };
            try {
                channel?.postMessage(payload);
            } catch {
                // channel already closed
            }
            try {
                storage?.setItem(STORAGE_KEY, JSON.stringify(payload));
            } catch {
                // storage quota / private mode
            }
            return { tabId, source: options.source, claimedAt: now, seq: globalSeq };
        },
        release: () => {
            const wasOwned = owned;
            owned = false;
            if (wasOwned) {
                try {
                    channel?.postMessage({
                        kind: 'release',
                        tabId,
                        source: options.source,
                        releasedAt: Date.now(),
                    });
                } catch {
                    // ignore closed channel
                }
            }
            try {
                const raw = storage?.getItem(STORAGE_KEY);
                if (raw) {
                    const parsed = JSON.parse(raw) as Partial<AudioOwnerClaim>;
                    if (parsed.tabId === tabId) storage?.removeItem(STORAGE_KEY);
                }
            } catch {
                // ignore
            }
        },
        dispose: () => {
            owned = false;
            channel?.removeEventListener('message', onChannelMessage);
            if (options.channel === undefined) {
                try { channel?.close(); } catch { /* ignore */ }
            }
            if (typeof window !== 'undefined' && typeof window.removeEventListener === 'function' && options.storage === undefined) {
                window.removeEventListener('storage', onStorage);
            }
        },
    };
}

// A second deck can still be audible when the first one pauses during a transition.
export function bindAudioOwnershipLifecycle(handle: AudioOwnershipHandle): () => void {
    const events = new AbortController();
    const capture = { capture: true, signal: events.signal };
    const audible = () => Array.from(document.querySelectorAll('audio')).some(el => !el.paused && !el.ended);
    const releaseIfIdle = (event: Event) => {
        if (event.target instanceof HTMLAudioElement && handle.isOwner() && !audible()) handle.release();
    };
    document.addEventListener('play', event => {
        if (event.target instanceof HTMLAudioElement && !event.target.paused) handle.claim();
    }, capture);
    for (const name of ['pause', 'ended', 'emptied']) {
        document.addEventListener(name, releaseIfIdle, capture);
    }
    window.addEventListener('pagehide', event => {
        handle.release();
        if (!event.persisted) {
            events.abort();
            handle.dispose();
        }
    }, { signal: events.signal });
    window.addEventListener('pageshow', event => {
        if (event.persisted && !handle.isOwner() && audible()) handle.claim();
    }, { signal: events.signal });
    return () => events.abort();
}
