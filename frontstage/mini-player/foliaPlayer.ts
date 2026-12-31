// MIT · Embedded Folia dialog host, seamless Swup bridge, and dual NcmThemePlayer/MusicPlayer adapter

export interface MiniTrack {
    /** Canonical unpadded Base64URL ResourceRef (TRACK). */
    ref: string;
    provider?: string;
    itemId?: string;
    serverId?: string | null;
    title: string;
    artist?: string;
    coverUrl?: string;
    durationMs?: number;
    pagePath?: string;
    /** True when queued from a private personal playlist or bound account scope. */
    personal?: boolean;
}

export type MiniPlayerPhase = 'idle' | 'loading' | 'playing' | 'paused' | 'error';
export type LoopMode = 'off' | 'all' | 'one';
export type PlayResult = 'playing' | 'cancelled' | 'gesture-required' | 'error';

export interface MiniPlayerState {
    queue: readonly MiniTrack[];
    index: number;
    current: MiniTrack | null;
    phase: MiniPlayerPhase;
    positionSec: number;
    durationSec: number;
    volume: number;
    loopMode: LoopMode;
    trial: boolean;
    trialOriginStartMs: number | null;
    message: string;
    expanded: boolean;
    playingElsewhere: boolean;
    needsUserGesture: boolean;
    /** Never contains an upstream response or message. Cleared for every command. */
    failureReason?: PlaybackFailureReason;
}

// Command completion, independent of the later media 'playing' event.
export type PlaybackResult = 'success' | 'cancelled' | 'error';
/** A deliberately small, presentation-safe reason for callers outside Folia. */
export type PlaybackFailureReason = 'auth-required' | 'unavailable' | 'rate-limited' | 'network' | 'unknown';

export interface MusicPlayerApi {
    playTrack(ref: string, meta?: Partial<Omit<MiniTrack, 'ref'>>): Promise<PlaybackResult>;
    playQueue(items: MiniTrack[], startIndex?: number): Promise<PlaybackResult>;
    playPlaylist(playlistRef: string, startIndex?: number): Promise<PlaybackResult>;
    toggle(): Promise<void>;
    pause(): void;
    next(): Promise<void>;
    prev(): Promise<void>;
    seek(seconds: number): void;
    setVolume(volume: number): void;
    setLoopMode(mode: LoopMode): void;
    setExpanded(expanded: boolean): void;
    clear(): void;
    getState(): MiniPlayerState;
    subscribe(listener: (state: MiniPlayerState) => void): () => void;
}

export interface NcmThemeTrack {
    id: string;
    title: string;
    artist: string;
    cover: string;
}

export interface NcmThemeSnapshot {
    showFloating: boolean;
    track: NcmThemeTrack;
    index: number;
    size: number;
    position: number;
    duration: number;
    phase: MiniPlayerPhase;
    trial: boolean;
    note: string;
    canToggle: boolean;
    canStep: boolean;
    canSeek: boolean;
    playingElsewhere: boolean;
    needsUserGesture: boolean;
    bindingRequired: boolean;
    queueRevision: number;
    volume: number | null;
    canSetVolume: boolean;
    loopMode: LoopMode | null;
    canSetLoopMode: boolean;
    liked: boolean | null;
    canLike: boolean;
    canPlayAt: boolean;
}

export interface NcmThemePlayerApi {
    readonly version: 1;
    getSnapshot(): NcmThemeSnapshot;
    subscribe(listener: (snapshot: NcmThemeSnapshot) => void): () => void;
    play(): Promise<PlayResult>;
    toggle(): Promise<void>;
    step(direction: -1 | 1): Promise<void>;
    seek(seconds: number): void;
    prepare(): Promise<void>;
    getQueue(): readonly NcmThemeTrack[];
    playAt(index: number): boolean;
    setVolume(value: number): boolean;
    setLoopMode(mode: LoopMode): boolean;
    setLiked(liked: boolean): Promise<void>;
}

export type QueueTrack = Readonly<Required<Pick<NcmThemeTrack, 'id' | 'title' | 'artist' | 'cover'>>>;

export interface PlaybackView {
    track: {
        id: string;
        title: string;
        artist: string;
        cover?: string;
        provider?: string;
        pagePath?: string;
        trialOriginStartMs?: number | null;
    };
    size: number;
    index: number;
    position: number;
    duration: number;
    phase: MiniPlayerPhase;
    trial: boolean;
    note: string;
    previewSettings?: { volume: number; loopMode: LoopMode };
    bindingRequired?: boolean;
    needsUserGesture?: boolean;
}

export interface FoliaControls {
    getQueue(): readonly QueueTrack[];
    getSettings(): {
        volume: number;
        loopMode: LoopMode;
        liked: boolean | null;
        canLike: boolean;
        canPlayAt: boolean;
    };
    setVolume(value: number): boolean;
    setLoopMode(mode: LoopMode): boolean;
    setLiked(value: boolean): Promise<void>;
    playAt(index: number): boolean;
}

export interface FoliaPlayback {
    controls?: FoliaControls;
    view(): PlaybackView;
    resume(): Promise<void>;
    toggle(): void;
    pause(): void;
    step(direction: -1 | 1): void;
    seek(seconds: number): void;
    clear(): void;
    playTrack(ref: string, meta?: Partial<Omit<MiniTrack, 'ref'>>, signal?: AbortSignal): Promise<void>;
    playQueue(items: MiniTrack[], startIndex?: number, signal?: AbortSignal): Promise<void>;
    playPlaylist(playlistRef: string, startIndex?: number, signal?: AbortSignal): Promise<void>;
    playEntryPlaylist(fromEntry?: boolean, signal?: AbortSignal): Promise<void | 'binding-required' | 'empty'>;
    restoreSharedSession(autoplay: boolean, signal?: AbortSignal): Promise<boolean>;
    openLyrics(): void;
    navigateToRoute(pathname: string): void;
    subscribe(change: () => void): () => void;
}

export type FoliaFrame = HTMLIFrameElement & {
    ncmPlayback?: FoliaPlayback;
    ncmReturnToBlog?: () => void;
    ncmDocumentOwner?: string;
    /** Same-origin, in-memory, one-shot provider reply for this frame's boot. */
    ncmProviderHandoff?: ProviderHandoffPayload | Promise<ProviderHandoffPayload | null>;
};

export interface SharedPlaybackSession {
    version: 1;
    source: 'mini-player' | 'folia';
    scopeTag: string;
    playlistRef: string | null;
    playlistPersonal: boolean;
    playlistTotal: number;
    playlistNextOffset: number;
    queue: MiniTrack[];
    index: number;
    positionSec: number;
    volume: number;
    loopMode: LoopMode;
    playing: boolean;
    savedAt: number;
}

interface MusicVisit {
    to: { url: string; document?: Document };
    animation: { wait: boolean };
    containers: string[];
    meta: Record<string, unknown>;
}

interface MusicNavigation {
    navigate(url: string): void;
    hooks: {
        before(name: 'visit:transition', handler: (visit: MusicVisit) => void): void;
        before(name: 'content:replace', handler: (visit: MusicVisit) => void, options: { priority: number }): void;
        on(name: 'visit:start' | 'page:view', handler: (visit: MusicVisit) => void): void;
        once(name: 'disable', handler: () => void): void;
    };
}

interface ProviderDto {
    id: string;
    enabled: boolean;
    playbackSurface?: string;
    effective?: {
        ownerKey?: string;
        bindingId?: string | null;
        authzEpoch?: number;
        serverId?: string | null;
    };
}

/** One-shot reply handed to the Folia iframe this player owns. Keep in sync with haloProviderHandoff.ts. */
interface ProviderHandoffPayload {
    v: 1;
    isCurrent: () => boolean;
    ownerKey: string;
    items: ProviderDto[];
    at: number;
    exp: number;
}

interface SavedPreview {
    raw: Partial<SharedPlaybackSession>;
    queue: MiniTrack[];
    themeQueue: readonly QueueTrack[];
    index: number;
    position: number;
    duration: number;
    hasPersonal: boolean;
    scopeTag: string;
    playing: boolean;
    volume: number;
    loopMode: LoopMode;
}

export const musicLyricsPath = '/music?view=lyrics';

const MUSIC_PATH = '/music';
const SHARED_SESSION_KEY = 'halo_music_shared_playback_v1';
const LAST_OWNER_KEY = 'halo_music_last_owner_v1';
const LOCK_CHANNEL = 'halo-music-audio-owner-v1';
const LOCK_STORAGE = 'halo_music_audio_owner_v1';
const AUTH_CHANNEL = 'halo-music-auth-change-v1';
const AUTH_STORAGE = 'halo_music_auth_change_v1';
const API_BASE = '/music/v1';

const MUSIC_ROUTE_RE = /^\/music(?:\/(?:library|search|explore|settings|r\/[^/]+|[a-z0-9_-]{1,64}\/(?:track|album|artist|playlist)\/[^/]+))?$/i;
const HEAD_ASSETS = [
    'link[rel~="stylesheet"]', 'link[rel~="preload"]', 'link[rel~="modulepreload"]',
    'link[rel~="preconnect"]', 'link[rel~="dns-prefetch"]', 'style',
    'script:not([type])', 'script[type="module" i]',
    'script[type="text/javascript" i]', 'script[type="application/javascript" i]',
].join(', ');

export function isMusicRoute(url: string): boolean {
    try {
        const path = new URL(url, location.origin).pathname.replace(/\/+$/, '') || '/';
        return MUSIC_ROUTE_RE.test(path);
    } catch {
        return false;
    }
}

export function safeHref(url?: string | null): string {
    if (!url || typeof url !== 'string') return '';
    if (url.startsWith('/music/') || url.startsWith('/plugins/') || /^https?:\/\//i.test(url)) return url;
    return '';
}

function pagePath(): string {
    return location.pathname + location.search + location.hash;
}

function acceptsSwup(value: unknown): value is MusicNavigation {
    const candidate = value as MusicNavigation | undefined;
    return typeof candidate?.navigate === 'function'
        && typeof candidate.hooks?.on === 'function'
        && typeof candidate.hooks.before === 'function'
        && typeof candidate.hooks.once === 'function'
        && typeof HTMLDialogElement !== 'undefined'
        && typeof HTMLDialogElement.prototype.showModal === 'function';
}

function filterActiveAudioProviders(items: ProviderDto[]): ProviderDto[] {
    return items
        .filter(p => p.enabled !== false && (!p.playbackSurface || p.playbackSurface === 'audio'))
        .slice()
        .sort((a, b) => (a.id < b.id ? -1 : (a.id > b.id ? 1 : 0)));
}

function resolveScopeOwner(items: ProviderDto[], explicitOwnerKey?: string): { owner: string; hasExplicitOwner: boolean } {
    const trimmedTop = explicitOwnerKey?.trim();
    if (trimmedTop) {
        return { owner: trimmedTop, hasExplicitOwner: true };
    }
    const active = filterActiveAudioProviders(items);
    let hasExplicitOwner = false;
    let owner = 'guest';
    for (const p of active) {
        const candidate = p.effective?.ownerKey?.trim();
        if (candidate) {
            hasExplicitOwner = true;
            if (candidate !== 'guest' && owner === 'guest') {
                owner = candidate;
            }
        }
    }
    return { owner, hasExplicitOwner };
}

function computeScopeTag(items: ProviderDto[], explicitOwnerKey?: string): string {
    const sorted = filterActiveAudioProviders(items);
    const { owner } = resolveScopeOwner(sorted, explicitOwnerKey);
    const parts: string[] = [];
    for (const p of sorted) {
        const eff = p.effective;
        parts.push(`${p.id}=${eff?.bindingId ?? '-'}:${eff?.authzEpoch ?? 0}:${eff?.serverId ?? '-'}`);
    }
    return `${encodeURIComponent(owner)}__${encodeURIComponent(parts.join('|') || 'none')}`;
}

function clamp(v: number, min: number, max: number): number {
    return Math.max(min, Math.min(max, v));
}

// The iframe may be built separately, so use an intentionally tiny structural contract.
// Do not inspect error text: it can be localized, provider supplied, or contain a URL.
function playbackFailureReason(error: unknown): PlaybackFailureReason {
    if (!error || typeof error !== 'object') return 'unknown';
    const value = error as { cardFailure?: unknown; status?: unknown; code?: unknown };
    if (value.cardFailure === 'auth-required' || value.cardFailure === 'unavailable'
        || value.cardFailure === 'rate-limited' || value.cardFailure === 'network') {
        return value.cardFailure;
    }
    if (value.status === 401 || value.code === 'auth_required' || value.code === 'AUTH_REQUIRED') return 'auth-required';
    if (value.status === 429 || value.code === 'RATE_LIMITED') return 'rate-limited';
    if (value.status === 404 || value.status === 410 || value.code === 'NO_AUDIO' || value.code === 'TAKEN_DOWN') {
        return 'unavailable';
    }
    return 'unknown';
}

function readSavedPreviewFromStorage(): SavedPreview | null {
    try {
        const rawStr = window.sessionStorage.getItem(SHARED_SESSION_KEY);
        if (!rawStr) return null;
        const parsed = JSON.parse(rawStr) as Partial<SharedPlaybackSession>;
        if (!Array.isArray(parsed.queue) || parsed.queue.length === 0) return null;
        if (typeof parsed.savedAt === 'number' && Date.now() - parsed.savedAt > 3_600_000) return null;
        const queue = parsed.queue;
        // The frame restores the whole queue. Dropping individual rows would shift its index.
        if (!queue.every(t => t && typeof t.ref === 'string' && typeof t.title === 'string')) return null;
        const idx = clamp(Math.trunc(parsed.index ?? 0) || 0, 0, queue.length - 1);
        const cur = queue[idx];
        // Legacy cloud snapshots can lack both personal flags. The first two ResourceRef
        // bytes (version 1, CLOUD_TRACK 8) encode to AQ followed by g, h, i or j in Base64URL.
        const hasPersonal = Boolean(parsed.playlistPersonal)
            || queue.some(t => t.personal || 'haloBindingId' in t || /^AQ[g-j]/.test(t.ref));
        const dur = cur?.durationMs && Number.isFinite(cur.durationMs) ? cur.durationMs / 1000 : 0;
        const pos = typeof parsed.positionSec === 'number' && Number.isFinite(parsed.positionSec)
            ? Math.max(0, parsed.positionSec) : 0;
        const volume = typeof parsed.volume === 'number' && Number.isFinite(parsed.volume)
            ? clamp(parsed.volume, 0, 1) : 0.85;
        const loopMode: LoopMode = (parsed.loopMode === 'off' || parsed.loopMode === 'all' || parsed.loopMode === 'one')
            ? parsed.loopMode : 'all';
        const themeQueue = Object.freeze(queue.map(t => Object.freeze({
            id: t.ref,
            title: t.title,
            artist: t.artist || '',
            cover: safeHref(t.coverUrl),
        })));
        return {
            raw: parsed,
            queue,
            themeQueue,
            index: idx,
            position: pos,
            duration: dur,
            hasPersonal,
            scopeTag: typeof parsed.scopeTag === 'string' ? parsed.scopeTag : '',
            playing: Boolean(parsed.playing),
            volume,
            loopMode,
        };
    } catch {
        return null;
    }
}

export class FoliaPlayer {
    readonly documentOwner: string;
    private lockChannel?: BroadcastChannel;
    private authChannel?: BroadcastChannel;
    private pageHidden = false;
    private providerRefreshFailed = false;
    private engine?: FoliaPlayback;
    private opening?: Promise<FoliaPlayback>;
    private preparing?: { controller: AbortController; promise: Promise<void> };
    private unsubscribe?: () => void;
    private shell?: { dialog: HTMLDialogElement; status: HTMLDivElement };
    private swup?: MusicNavigation;
    private returnTo: string;
    private pendingOp?: AbortController;
    private failure?: string;
    private failureReason?: PlaybackFailureReason;
    private notice?: 'binding-required' | 'empty';
    private gestureNeeded = false;
    private bootstrapCancelled = false;
    private otherOwner?: string;
    private latestClaim?: { tabId: string; claimedAt: number; seq: number };
    private get elsewhere(): boolean { return this.otherOwner !== undefined; }
    private expanded = false;
    private currentScopeTag = 'guest__none';
    private providersLoaded = false;
    private providerHandoff: ProviderHandoffPayload | null = null;
    private providerRefresh?: Promise<void>;
    private providerRequestVersion = 0;
    private savedPreview: SavedPreview | null;
    private attempt?: { promise: Promise<PlayResult>; finish(result: PlayResult): void };
    private readonly onExpandCallbacks = new Set<(open: boolean) => void>();
    private readonly listeners = new AbortController();

    constructor(
        private readonly publish: () => void,
        private readonly brandTitle = '网抑云',
        private readonly resumeEnabled = true,
    ) {
        const randId = typeof crypto !== 'undefined' && crypto.randomUUID
            ? crypto.randomUUID()
            : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 9)}`;
        this.documentOwner = `halo-doc:${randId}`;
        this.returnTo = isMusicRoute(location.href) ? '/' : pagePath();
        this.savedPreview = resumeEnabled ? readSavedPreviewFromStorage() : null;
        this.connectChannels();
        this.installCrossTabListeners();
    }

    private connectChannels(): void {
        if (typeof BroadcastChannel === 'undefined') return;
        this.lockChannel = new BroadcastChannel(LOCK_CHANNEL);
        this.authChannel = new BroadcastChannel(AUTH_CHANNEL);
        this.lockChannel.addEventListener('message', ev => this.handleLockMessage(ev.data));
        this.authChannel.addEventListener('message', ev => this.handleAuthMessage(ev.data));
        try {
            this.lockChannel.postMessage({ kind: 'probe', tabId: this.documentOwner });
        } catch {
            // Storage events still provide ownership updates.
        }
    }

    private installCrossTabListeners(): void {
        const { signal } = this.listeners;
        window.addEventListener('storage', ev => {
            if (ev.key === LOCK_STORAGE) {
                if (ev.newValue) {
                    try { this.handleLockMessage(JSON.parse(ev.newValue)); } catch { /* ignore */ }
                } else if (this.elsewhere) {
                    // A different tab may already have claimed the lock over BroadcastChannel.
                    if (ev.oldValue) {
                        try {
                            const prior = JSON.parse(ev.oldValue);
                            if (prior.tabId !== this.otherOwner) return;
                            if (this.latestClaim && (prior.claimedAt !== this.latestClaim.claimedAt
                                || prior.seq !== this.latestClaim.seq)) return;
                        } catch { return; }
                    }
                    this.otherOwner = undefined;
                    this.publish();
                }
            } else if (ev.key === AUTH_STORAGE && ev.newValue) {
                try { this.handleAuthMessage(JSON.parse(ev.newValue)); } catch { /* ignore */ }
            }
        }, { signal });

        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'visible') {
                void this.refreshProvidersAndScope(true);
            } else {
                // A reply fetched before the page was hidden must not seed a frame created later.
                this.providerHandoff = null;
                this.providerRequestVersion += 1;
            }
        }, { signal });

        window.addEventListener('online', () => {
            if (this.providerRefreshFailed && !this.providerRefresh && document.visibilityState === 'visible') {
                void this.refreshProvidersAndScope(true);
            }
        }, { signal });

        window.addEventListener('pagehide', () => {
            this.pageHidden = true;
            this.bootstrapCancelled = true;
            this.providerHandoff = null;
            this.providerRequestVersion += 1;
            this.cancelPending();
            try { this.lockChannel?.close(); } catch { /* ignore */ }
            try { this.authChannel?.close(); } catch { /* ignore */ }
        }, { signal });
        window.addEventListener('pageshow', event => {
            if (!event.persisted || !this.pageHidden) return;
            this.pageHidden = false;
            // The previous owner may have released its lock while this document was frozen.
            this.otherOwner = undefined;
            this.latestClaim = undefined;
            this.connectChannels();
            this.publish();
        }, { signal });
    }

    dispose(): void {
        this.listeners.abort();
        this.bootstrapCancelled = true;
        this.providerHandoff = null;
        this.providerRequestVersion += 1;
        this.cancelPending();
        this.unsubscribe?.();
        this.unsubscribe = undefined;
        try { this.lockChannel?.close(); } catch { /* ignore */ }
        try { this.authChannel?.close(); } catch { /* ignore */ }
        this.lockChannel = undefined;
        this.authChannel = undefined;
        this.shell?.dialog.remove();
        this.shell = undefined;
        this.engine = undefined;
        this.opening = undefined;
    }

    private handleLockMessage(raw: unknown): void {
        if (!raw || typeof raw !== 'object') return;
        const msg = raw as { kind?: string; tabId?: string; claimedAt?: number; seq?: number; releasedAt?: number };
        if (typeof msg.tabId !== 'string' || !msg.tabId) return;
        if (msg.kind === 'claim') {
            // The iframe broadcasts our own claim too. Match the audio coordinator's
            // ordering even when storage and BroadcastChannel arrive in reverse order.
            const { tabId, claimedAt, seq } = msg;
            if (typeof claimedAt === 'number' && typeof seq === 'number') {
                const last = this.latestClaim;
                if (last && (claimedAt < last.claimedAt || (claimedAt === last.claimedAt
                    && (seq < last.seq || (seq === last.seq && tabId <= last.tabId))))) return;
                this.latestClaim = { tabId, claimedAt, seq };
            } else {
                this.latestClaim = undefined;
            }
            const wasElsewhere = this.elsewhere;
            this.otherOwner = tabId === this.documentOwner ? undefined : tabId;
            if (wasElsewhere === this.elsewhere) return;
            if (this.elsewhere) {
                this.gestureNeeded = false;
                this.cancelPending();
            }
            this.publish();
        } else if (msg.kind === 'release' && msg.tabId === this.otherOwner) {
            if (this.latestClaim && typeof msg.releasedAt === 'number' && msg.releasedAt < this.latestClaim.claimedAt) return;
            this.otherOwner = undefined;
            this.publish();
        }
    }

    private handleAuthMessage(raw: unknown): void {
        if (!raw || typeof raw !== 'object') return;
        const msg = raw as { kind?: string; action?: string; tabId?: string };
        if (msg.kind !== 'auth-change') return;
        if (msg.tabId === this.documentOwner) return;
        if (msg.action === 'unbound' || msg.action === 'logout' || msg.action === 'rebind') {
            this.resetLocalPreview('账号状态已变更，已清理旧音源');
        }
        void this.refreshProvidersAndScope(true);
    }

    private resetLocalPreview(reason?: string): void {
        this.savedPreview = null;
        this.notice = undefined;
        this.failure = reason;
        this.failureReason = reason ? 'unknown' : undefined;
        this.gestureNeeded = false;
        this.providerHandoff = null;
        this.providerRequestVersion += 1;
        this.cancelPending();
        try {
            window.sessionStorage.removeItem(SHARED_SESSION_KEY);
        } catch {
            // ignore
        }
        this.publish();
    }

    async refreshProvidersAndScope(checkRevocation: boolean): Promise<void> {
        const task = this.loadProvidersAndScope(checkRevocation);
        this.providerRefresh = task;
        try {
            await task;
        } finally {
            if (this.providerRefresh === task) this.providerRefresh = undefined;
        }
    }

    private async loadProvidersAndScope(checkRevocation: boolean): Promise<void> {
        const request = ++this.providerRequestVersion;
        this.providerRefreshFailed = false;
        this.providerHandoff = null;
        try {
            const resp = await fetch(`${API_BASE}/providers`, {
                credentials: 'same-origin',
                cache: 'no-store',
                headers: { Accept: 'application/json' },
            });
            if (!resp.ok) {
                if (request === this.providerRequestVersion) {
                    this.providerRefreshFailed = resp.status === 408 || resp.status >= 500;
                }
                return;
            }
            const data = (await resp.json()) as { items?: ProviderDto[]; ownerKey?: string };
            // A late reply must not revive a scope that an auth/visibility change already replaced.
            if (request !== this.providerRequestVersion) return;
            if (!Array.isArray(data.items)) return;
            const items = data.items;
            const topOwner = typeof data.ownerKey === 'string' && data.ownerKey.trim()
                ? data.ownerKey.trim() : undefined;
            const prevScope = this.currentScopeTag;
            const prevLoaded = this.providersLoaded;
            this.currentScopeTag = computeScopeTag(items, topOwner);
            this.providersLoaded = true;

            try {
                const { owner, hasExplicitOwner } = resolveScopeOwner(items, topOwner);
                if (hasExplicitOwner) {
                    const prevOwner = window.localStorage.getItem(LAST_OWNER_KEY);
                    if (prevOwner !== null && prevOwner !== owner) {
                        const payload = {
                            kind: 'auth-change',
                            action: owner === 'guest' ? 'logout' : 'rebind',
                            tabId: this.documentOwner,
                            ts: Date.now(),
                        };
                        try { this.authChannel?.postMessage(payload); } catch { /* ignore */ }
                        try { window.localStorage.setItem(AUTH_STORAGE, JSON.stringify(payload)); } catch { /* ignore */ }
                    }
                    window.localStorage.setItem(LAST_OWNER_KEY, owner);
                }
            } catch {
                // ignore storage errors
            }

            // Store before revocation checks; resetLocalPreview() clears it when this reply itself
            // proves the owner changed, so a stale frame handoff can never survive an account switch.
            const at = Date.now();
            if (document.visibilityState === 'visible' && topOwner && items.every(item =>
                typeof item?.id === 'string' && item.id.trim()
                && (item.effective?.ownerKey === undefined || item.effective.ownerKey === topOwner))) {
                this.providerHandoff = {
                    v: 1, ownerKey: topOwner, items, at, exp: at + 5_000,
                    isCurrent: () => request === this.providerRequestVersion && Date.now() < at + 5_000,
                };
            }

            if (this.savedPreview?.hasPersonal && this.savedPreview.scopeTag !== this.currentScopeTag) {
                this.resetLocalPreview();
            } else if (checkRevocation && prevLoaded && prevScope !== this.currentScopeTag) {
                this.resetLocalPreview();
            } else {
                this.publish();
            }
        } catch {
            if (request === this.providerRequestVersion) this.providerRefreshFailed = true;
        }
    }

    /** Takes the freshest reply exactly once for a newly created iframe, or waits for one in flight. */
    private takeProviderHandoffForFrame(signal: AbortSignal): ProviderHandoffPayload | Promise<ProviderHandoffPayload | null> | null {
        const fresh = (): ProviderHandoffPayload | null => {
            const payload = this.providerHandoff;
            this.providerHandoff = null;
            if (!payload || payload.exp <= Date.now() || document.visibilityState !== 'visible') return null;
            return payload;
        };
        const pending = this.providerRefresh;
        if (pending) {
            return pending.then(() => signal.aborted ? null : fresh());
        }
        return fresh();
    }

    private readonly update = () => {
        const live = this.engine?.view();
        if (live) {
            if (live.track.id || live.phase === 'playing' || live.phase === 'error') {
                this.savedPreview = null;
            }
            if (live.phase === 'playing' || live.phase === 'error') {
                this.gestureNeeded = false;
            }
            if (live.phase === 'playing') {
                this.notice = undefined;
                this.failure = undefined;
            }
            if (this.attempt) {
                if (live.phase === 'playing') this.attempt.finish('playing');
                else if (live.phase === 'error') this.attempt.finish('error');
            }
        } else if (this.failure && this.attempt) {
            this.attempt.finish('error');
        }
        this.publish();
    };

    attachSwup(value: unknown): void {
        if (this.swup || !acceptsSwup(value)) return;
        this.swup = value;
        value.hooks.on('visit:start', visit => {
            if (isMusicRoute(visit.to.url)) visit.animation.wait = true;
        });
        value.hooks.before('visit:transition', visit => {
            const incoming = visit.to.document;
            if (!isMusicRoute(visit.to.url) || !incoming?.querySelector('#halo-music-config')) return;
            // The blog DOM stays mounted beneath the Folia modal <dialog> without reloading audio.
            visit.containers = [];
            visit.meta.ncmMusic = true;
        });
        value.hooks.before('content:replace', visit => {
            const head = visit.to.document?.head;
            if (visit.meta.ncmMusic !== true || !head) return;
            for (const node of Array.from(head.children)) {
                if (node.matches(HEAD_ASSETS)) node.remove();
            }
            for (const node of Array.from(document.head.children)) {
                if (node.matches(HEAD_ASSETS)) head.append(node.cloneNode(true));
            }
        }, { priority: -1 });
        value.hooks.on('page:view', visit => {
            if (visit.meta.ncmMusic) {
                this.show(visit.to.url);
            } else {
                if (!isMusicRoute(location.href)) this.returnTo = pagePath();
                this.shell?.dialog.close();
            }
        });
        value.hooks.once('disable', () => {
            this.swup = undefined;
            this.shell?.dialog.close();
        });
    }

    openLyrics(event: MouseEvent, href: string): void {
        if (!this.swup || event.button !== 0 || event.metaKey || event.ctrlKey || event.altKey || event.shiftKey) return;
        event.preventDefault();
        this.swup.navigate(href);
    }

    onExpandedChange(listener: (open: boolean) => void): () => void {
        this.onExpandCallbacks.add(listener);
        return () => this.onExpandCallbacks.delete(listener);
    }

    setExpanded(nextExpanded: boolean): void {
        const val = Boolean(nextExpanded);
        if (this.expanded === val) return;
        this.expanded = val;
        this.onExpandCallbacks.forEach(fn => {
            try { fn(val); } catch { /* isolate */ }
        });
        this.publish();
    }

    isExpanded(): boolean {
        return this.expanded;
    }

    get controls(): FoliaControls | undefined { return this.engine?.controls; }
    get playingElsewhere(): boolean { return this.elsewhere; }
    get needsUserGesture(): boolean { return this.gestureNeeded || Boolean(this.engine?.view().needsUserGesture); }
    get bindingRequired(): boolean { return this.notice === 'binding-required' || Boolean(this.engine?.view().bindingRequired); }
    get latestFailureReason(): PlaybackFailureReason | undefined { return this.failureReason; }

    private visibleSavedPreview(): SavedPreview | null {
        const p = this.savedPreview;
        if (!p) return null;
        if (p.hasPersonal && (!this.providersLoaded || p.scopeTag !== this.currentScopeTag)) return null;
        return p;
    }

    get savedQueue(): readonly QueueTrack[] | undefined {
        return this.visibleSavedPreview()?.themeQueue;
    }

    get savedMiniQueue(): readonly MiniTrack[] {
        return this.visibleSavedPreview()?.queue ?? [];
    }

    get hasTrack(): boolean {
        return Boolean(this.engine?.view().track.id || this.visibleSavedPreview()?.queue[this.visibleSavedPreview()!.index]);
    }

    view(): PlaybackView {
        const live = this.engine?.view();
        const preview = this.visibleSavedPreview();
        const savedTrack = preview?.queue[preview.index];
        // The frame publishes an empty idle view before its paused restore has landed.
        const showSaved = savedTrack && (!live || (live.phase === 'idle' && !live.track.id));
        const visible: PlaybackView = showSaved ? {
            track: {
                id: savedTrack.ref,
                title: savedTrack.title,
                artist: savedTrack.artist ?? '',
                cover: safeHref(savedTrack.coverUrl),
                provider: savedTrack.provider,
                pagePath: savedTrack.pagePath,
            },
            size: preview.queue.length,
            index: preview.index,
            position: preview.position,
            duration: preview.duration,
            previewSettings: { volume: preview.volume, loopMode: preview.loopMode },
            phase: 'paused',
            trial: false,
            note: '',
        } : live ?? {
            track: { id: '', title: this.brandTitle, artist: '' },
            size: 0,
            index: 0,
            position: 0,
            duration: 0,
            phase: 'idle',
            trial: false,
            note: '',
        };

        if (this.elsewhere) {
            return { ...visible, phase: visible.track.id ? 'paused' : 'idle', note: '正在其他页面播放' };
        }
        if (this.pendingOp) {
            return { ...visible, phase: 'loading', note: this.engine ? '正在加载歌单…' : '正在打开播放器…' };
        }
        if (this.failure) {
            return { ...visible, phase: 'error', note: this.failure };
        }
        if (this.notice) {
            return {
                ...visible,
                bindingRequired: this.notice === 'binding-required',
                note: this.notice === 'binding-required' ? '请先在音乐页绑定账号' : '暂无可播放的站点歌单',
            };
        }
        if (this.gestureNeeded && visible.phase !== 'playing') {
            return { ...visible, needsUserGesture: true, note: visible.note || '点击播放' };
        }
        return visible;
    }

    prepare(): Promise<void> {
        if (this.elsewhere || this.pendingOp) return Promise.resolve();
        if (this.preparing && !this.preparing.controller.signal.aborted) return this.preparing.promise;
        if (this.engine?.controls && this.engine.controls.getQueue().length > 0) return Promise.resolve();
        const controller = new AbortController();
        const { signal } = controller;
        const promise = this.ready().then(async engine => {
            if (!signal.aborted && !engine.view().track.id) {
                const restored = this.resumeEnabled && await engine.restoreSharedSession(false, signal);
                if (!signal.aborted && !restored && !engine.view().track.id) {
                    const notice = await engine.playEntryPlaylist(false, signal);
                    if (!signal.aborted && (notice === 'binding-required' || notice === 'empty')) {
                        this.notice = notice;
                    }
                }
            }
            if (!signal.aborted) this.update();
        }).catch((err: unknown) => {
            if (signal.aborted) return;
            this.failure = err instanceof Error ? err.message : '播放器加载失败，点击重试';
            this.publish();
            throw err;
        }).finally(() => {
            if (this.preparing?.controller === controller) this.preparing = undefined;
        });
        this.preparing = { controller, promise };
        return promise;
    }

    async bootstrap(autoPlay: boolean): Promise<void> {
        await Promise.all([
            this.refreshProvidersAndScope(false),
            new Promise<void>(resolve => window.setTimeout(resolve, 120)),
        ]);
        if (this.elsewhere || this.bootstrapCancelled) return;
        const preview = this.visibleSavedPreview();
        if (this.resumeEnabled && preview?.playing) {
            await this.runWithEngine(async (engine, signal) => {
                await engine.restoreSharedSession(true, signal);
            });
            return;
        }
        if (autoPlay && !preview) {
            await this.runWithEngine(async (engine, signal) => {
                const notice = await engine.playEntryPlaylist(true, signal);
                if (!signal.aborted && (notice === 'binding-required' || notice === 'empty')) {
                    this.notice = notice;
                }
            });
        }
    }

    play(): Promise<PlayResult> {
        this.bootstrapCancelled = true;
        if (this.elsewhere) return Promise.resolve('cancelled');
        const currentPhase = this.view().phase;
        if (currentPhase === 'playing') return Promise.resolve('playing');
        if (this.attempt) return this.attempt.promise;

        let resolve!: (result: PlayResult) => void;
        const promise = new Promise<PlayResult>(done => { resolve = done; });
        const finish = (result: PlayResult) => {
            if (this.attempt?.promise !== promise) return;
            window.clearTimeout(timeout);
            this.attempt = undefined;
            resolve(result);
        };
        const timeout = window.setTimeout(() => {
            this.pendingOp?.abort();
            this.pendingOp = undefined;
            finish('error');
            this.publish();
        }, 45_000);
        this.attempt = { promise, finish };

        void this.runWithEngine(async (engine, signal) => {
            if (engine.view().track.id) {
                await engine.resume();
                return;
            }
            const restored = this.resumeEnabled && await engine.restoreSharedSession(true, signal);
            if (!restored && !signal.aborted) {
                const notice = await engine.playEntryPlaylist(true, signal);
                if (!signal.aborted && (notice === 'binding-required' || notice === 'empty')) {
                    this.notice = notice;
                    finish('error');
                }
            }
        });

        return promise;
    }

    toggle(): void {
        if (this.elsewhere) return;
        this.bootstrapCancelled = true;
        if (this.pendingOp) {
            this.cancelPending();
            this.publish();
            return;
        }
        if (this.engine?.view().track.id && !this.failure && !this.notice) {
            this.engine.toggle();
            return;
        }
        void this.play();
    }

    pause(): void {
        this.bootstrapCancelled = true;
        this.cancelPending();
        this.engine?.pause();
        this.publish();
    }

    step(direction: -1 | 1): void {
        this.bootstrapCancelled = true;
        if (this.elsewhere) return;
        this.cancelPending();
        if (this.engine) {
            this.engine.step(direction);
            this.publish();
            return;
        }
        void this.runWithEngine(async (engine, signal) => {
            if (this.resumeEnabled) await engine.restoreSharedSession(false, signal);
            if (!signal.aborted) engine.step(direction);
        });
    }

    seek(seconds: number): void {
        if (this.elsewhere || !Number.isFinite(seconds)) return;
        this.engine?.seek(Math.max(0, seconds));
    }

    clear(): void {
        this.bootstrapCancelled = true;
        this.savedPreview = null;
        this.notice = undefined;
        this.failure = undefined;
        this.gestureNeeded = false;
        this.providerHandoff = null;
        this.providerRequestVersion += 1;
        this.cancelPending();
        try {
            window.sessionStorage.removeItem(SHARED_SESSION_KEY);
        } catch {
            // ignore
        }
        this.engine?.clear();
        this.publish();
    }

    playTrack(ref: string, meta?: Partial<Omit<MiniTrack, 'ref'>>): Promise<PlaybackResult> {
        this.bootstrapCancelled = true;
        this.attempt?.finish('cancelled');
        return this.runWithEngine((engine, signal) => engine.playTrack(ref, meta, signal));
    }

    playQueue(items: MiniTrack[], startIndex = 0): Promise<PlaybackResult> {
        this.bootstrapCancelled = true;
        this.attempt?.finish('cancelled');
        return this.runWithEngine((engine, signal) => engine.playQueue(items, startIndex, signal));
    }

    playPlaylist(playlistRef: string, startIndex = 0): Promise<PlaybackResult> {
        this.bootstrapCancelled = true;
        this.attempt?.finish('cancelled');
        return this.runWithEngine((engine, signal) => engine.playPlaylist(playlistRef, startIndex, signal));
    }

    playAt(index: number): boolean {
        this.bootstrapCancelled = true;
        if (!this.engine?.controls?.playAt(index)) return false;
        this.cancelPending();
        this.publish();
        return true;
    }

    private cancelPending(): void {
        this.preparing?.controller.abort();
        this.pendingOp?.abort();
        this.pendingOp = undefined;
        this.attempt?.finish('cancelled');
    }

    private async runWithEngine(task: (engine: FoliaPlayback, signal: AbortSignal) => Promise<void> | void): Promise<PlaybackResult> {
        if (this.elsewhere) return 'cancelled';
        this.preparing?.controller.abort();
        this.pendingOp?.abort();
        const req = this.pendingOp = new AbortController();
        this.failure = undefined;
        this.failureReason = undefined;
        this.notice = undefined;
        this.gestureNeeded = false;
        this.publish();
        try {
            const engine = await this.ready();
            if (req.signal.aborted) return 'cancelled';
            await task(engine, req.signal);
            return req.signal.aborted ? 'cancelled' : 'success';
        } catch (err) {
            if (req.signal.aborted || this.pendingOp !== req) return 'cancelled';
            if (err && typeof err === 'object' && 'name' in err && err.name === 'AbortError') {
                this.attempt?.finish('cancelled');
                return 'cancelled';
            }
            this.failure = '暂时无法播放，请重试';
            this.failureReason = playbackFailureReason(err);
            this.attempt?.finish('error');
            return 'error';
        } finally {
            if (this.pendingOp === req) {
                this.pendingOp = undefined;
                this.update();
            }
        }
    }

    private createShell(): { dialog: HTMLDialogElement; status: HTMLDivElement } {
        const dialog = document.createElement('dialog');
        dialog.dataset.ncmFoliaView = '';
        dialog.setAttribute('aria-label', this.brandTitle);
        const status = document.createElement('div');
        status.dataset.ncmFoliaStatus = '';
        status.hidden = true;
        status.setAttribute('role', 'status');
        dialog.append(status);
        dialog.addEventListener('cancel', event => {
            if (!this.swup) return;
            event.preventDefault();
            this.swup.navigate(this.returnTo || '/');
        });
        document.body.append(dialog);
        return { dialog, status };
    }

    private show(url: string): void {
        const shell = this.shell ??= this.createShell();
        const parsedUrl = new URL(url, location.origin);
        const lyrics = parsedUrl.searchParams.get('view') === 'lyrics';
        const target = parsedUrl.pathname + parsedUrl.search + parsedUrl.hash;
        const normalizedPath = parsedUrl.pathname.replace(/\/+$/, '') || MUSIC_PATH;

        const syncView = (engine: FoliaPlayback) => {
            if (!shell.dialog.open) return;
            if (lyrics) {
                engine.openLyrics();
            } else if (normalizedPath !== MUSIC_PATH) {
                engine.navigateToRoute(parsedUrl.pathname);
            }
        };

        if (!shell.dialog.open) shell.dialog.showModal();
        shell.status.hidden = Boolean(this.engine);
        if (this.engine) {
            syncView(this.engine);
            return;
        }
        shell.status.textContent = '正在加载音乐页…';
        void this.ready().then(engine => {
            shell.status.hidden = true;
            syncView(engine);
        }).catch(() => {
            if (!shell.dialog.open) return;
            const fallback = document.createElement('a');
            fallback.textContent = lyrics ? '打开歌词界面' : '打开独立音乐页';
            fallback.href = target;
            fallback.setAttribute('data-no-swup', '');
            shell.status.replaceChildren('音乐页加载失败', fallback);
        });
    }

    private ready(): Promise<FoliaPlayback> {
        if (this.engine) return Promise.resolve(this.engine);
        if (this.opening) return this.opening;
        const shell = this.shell ??= this.createShell();
        const frame: FoliaFrame = document.createElement('iframe');
        frame.dataset.ncmFoliaFrame = '';
        frame.title = this.brandTitle;
        frame.ncmDocumentOwner = this.documentOwner;
        frame.ncmReturnToBlog = () => {
            if (this.swup) this.swup.navigate(this.returnTo || '/');
            else location.assign(this.returnTo || '/');
        };
        // Same-origin in-memory handoff only: no storage, no BroadcastChannel and no other tab.
        const lifetime = new AbortController();
        const { signal } = lifetime;
        const handoff = this.takeProviderHandoffForFrame(signal);
        if (handoff) frame.ncmProviderHandoff = handoff;
        frame.src = MUSIC_PATH;

        this.opening = new Promise<FoliaPlayback>((resolve, reject) => {
            const fail = (message: string) => {
                lifetime.abort();
                window.clearTimeout(timeout);
                frame.remove();
                this.opening = undefined;
                reject(new Error(message));
            };
            const timeout = window.setTimeout(() => fail('播放器加载超时，请重试'), 25_000);
            const onError = () => fail('播放器加载失败，点击重试');
            // An HTTP error document still fires iframe "load". The server renders this
            // marker before the asynchronous bridge boots, even on a very slow connection.
            const onLoad = () => {
                const doc = frame.contentDocument;
                if (doc?.URL !== 'about:blank' && !doc?.getElementById('halo-music-config')) onError();
            };
            frame.addEventListener('error', onError, { signal });
            frame.addEventListener('load', onLoad, { signal });

            frame.addEventListener('ncm:playback-blocked', () => {
                this.gestureNeeded = !this.elsewhere;
                this.attempt?.finish(this.gestureNeeded ? 'gesture-required' : 'cancelled');
                this.publish();
            }, { signal });
            frame.addEventListener('ncm:playback-elsewhere', () => {
                this.gestureNeeded = false;
                this.attempt?.finish('cancelled');
                this.publish();
            }, { signal });
            frame.addEventListener('ncm:playback-identity', () => {
                this.resetLocalPreview();
            }, { signal });
            frame.addEventListener('ncm:playback-ready', () => {
                const engine = frame.ncmPlayback;
                if (!engine) return;
                frame.removeEventListener('error', onError);
                frame.removeEventListener('load', onLoad);
                window.clearTimeout(timeout);
                this.opening = undefined;
                this.engine = engine;
                this.unsubscribe?.();
                this.unsubscribe = engine.subscribe(this.update);
                this.failure = undefined;
                this.update();
                resolve(engine);
            }, { signal });
            shell.dialog.append(frame);
        });
        return this.opening;
    }
}

const emptyQueue: readonly QueueTrack[] = Object.freeze([]);

export function createThemePlayer(
    playback: FoliaPlayer,
    views: Set<() => void>,
    showFloating = true,
): NcmThemePlayerApi {
    let source: readonly unknown[] | undefined;
    let queue: readonly NcmThemeTrack[] = emptyQueue;
    let queueRevision = 0;

    function getQueue(): readonly NcmThemeTrack[] {
        const live = playback.controls?.getQueue();
        const next = live && live.length > 0 ? live : (playback.hasTrack ? playback.savedQueue : undefined);
        if (next !== source) {
            source = next;
            const tracks = next ?? emptyQueue;
            if (queue.length !== tracks.length || tracks.some((t, i) => {
                const p = queue[i];
                return !p || p.id !== t.id || p.title !== t.title || p.artist !== t.artist || p.cover !== t.cover;
            })) {
                queue = tracks;
                queueRevision++;
            }
        }
        return queue;
    }

    function getSnapshot(): NcmThemeSnapshot {
        const { track, phase, position, duration, size, index, trial, note, bindingRequired, needsUserGesture, previewSettings } = playback.view();
        getQueue();
        const elsewhere = playback.playingElsewhere;
        const settings = elsewhere || previewSettings ? undefined : playback.controls?.getSettings();
        const displaySettings = elsewhere ? undefined : previewSettings ?? settings;
        const ready = !elsewhere && phase !== 'loading' && playback.hasTrack;
        return {
            showFloating,
            track: {
                id: track.id,
                title: track.title,
                artist: track.artist,
                cover: safeHref(track.cover),
            },
            index,
            size,
            position,
            duration,
            phase,
            trial,
            note,
            canToggle: !elsewhere,
            canStep: ready && size > 1,
            canSeek: ready && !previewSettings && duration > 0,
            playingElsewhere: elsewhere,
            needsUserGesture: !elsewhere && (Boolean(needsUserGesture) || playback.needsUserGesture),
            bindingRequired: !elsewhere && (Boolean(bindingRequired) || playback.bindingRequired),
            queueRevision,
            volume: displaySettings?.volume ?? null,
            canSetVolume: Boolean(settings),
            loopMode: displaySettings?.loopMode ?? null,
            canSetLoopMode: Boolean(settings),
            liked: settings?.liked ?? null,
            canLike: settings?.canLike ?? false,
            canPlayAt: phase !== 'loading' && (settings?.canPlayAt ?? false),
        };
    }

    return Object.freeze({
        version: 1 as const,
        getSnapshot,
        getQueue,
        prepare: () => playback.prepare(),
        playAt(targetIndex: number) {
            return Number.isInteger(targetIndex) && getSnapshot().canPlayAt && playback.playAt(targetIndex);
        },
        setVolume(value: number) {
            return !playback.playingElsewhere && Number.isFinite(value) && value >= 0 && value <= 1
                && (playback.controls?.setVolume(value) ?? false);
        },
        setLoopMode(mode: LoopMode) {
            return !playback.playingElsewhere && (mode === 'off' || mode === 'all' || mode === 'one')
                && (playback.controls?.setLoopMode(mode) ?? false);
        },
        async setLiked(value: boolean) {
            if (typeof value !== 'boolean') throw new TypeError('红心状态必须是布尔值');
            if (playback.playingElsewhere) throw new Error('正在其他页面播放');
            if (!playback.controls) throw new Error('播放器尚未就绪');
            await playback.controls.setLiked(value);
        },
        subscribe(listener: (snapshot: NcmThemeSnapshot) => void) {
            const notify = () => {
                try { listener(getSnapshot()); } catch { /* isolate */ }
            };
            views.add(notify);
            notify();
            return () => { views.delete(notify); };
        },
        play: () => playback.play(),
        toggle: async () => { playback.toggle(); },
        step: async (direction: -1 | 1) => {
            if ((direction === -1 || direction === 1) && getSnapshot().canStep) playback.step(direction);
        },
        seek: (seconds: number) => {
            const { canSeek, duration } = getSnapshot();
            if (canSeek && Number.isFinite(seconds)) playback.seek(Math.min(duration, Math.max(0, seconds)));
        },
    });
}

export function createMusicPlayer(
    playback: FoliaPlayer,
    stateListeners: Set<(state: MiniPlayerState) => void>,
): MusicPlayerApi {
    const getState = (): MiniPlayerState => {
        const view = playback.view();
        const settings = view.previewSettings ?? playback.controls?.getSettings();
        const rawQueue = playback.controls?.getQueue();
        const miniQueue: MiniTrack[] = rawQueue && rawQueue.length > 0
            ? rawQueue.map(t => ({
                ref: t.id,
                title: t.title,
                artist: t.artist,
                coverUrl: t.cover || undefined,
            }))
            : playback.savedMiniQueue.slice();
        const idx = miniQueue.length > 0 ? clamp(view.index, 0, miniQueue.length - 1) : -1;
        const current = idx >= 0 ? miniQueue[idx] ?? null : (view.track.id ? {
            ref: view.track.id,
            title: view.track.title,
            artist: view.track.artist,
            coverUrl: view.track.cover,
            provider: view.track.provider,
            pagePath: view.track.pagePath,
        } : null);
        return {
            queue: miniQueue,
            index: idx,
            current,
            phase: view.phase,
            positionSec: view.position,
            durationSec: view.duration,
            volume: settings?.volume ?? 0.85,
            loopMode: settings?.loopMode ?? 'all',
            trial: view.trial,
            trialOriginStartMs: view.track.trialOriginStartMs ?? null,
            message: view.note,
            expanded: playback.isExpanded(),
            playingElsewhere: playback.playingElsewhere,
            needsUserGesture: Boolean(view.needsUserGesture) || playback.needsUserGesture,
            failureReason: view.phase === 'error' ? playback.latestFailureReason : undefined,
        };
    };

    return Object.freeze<MusicPlayerApi>({
        playTrack: (ref: string, meta?: Partial<Omit<MiniTrack, 'ref'>>) => playback.playTrack(ref, meta),
        playQueue: (items: MiniTrack[], startIndex = 0) => playback.playQueue(items, startIndex),
        playPlaylist: (playlistRef: string, startIndex = 0) => playback.playPlaylist(playlistRef, startIndex),
        toggle: async () => { playback.toggle(); },
        pause: () => playback.pause(),
        next: async () => { playback.step(1); },
        prev: async () => { playback.step(-1); },
        seek: (seconds: number) => playback.seek(seconds),
        setVolume: (v: number) => {
            if (!playback.playingElsewhere && Number.isFinite(v)) playback.controls?.setVolume(clamp(v, 0, 1));
        },
        setLoopMode: (mode: LoopMode) => {
            if (!playback.playingElsewhere && (mode === 'off' || mode === 'all' || mode === 'one')) playback.controls?.setLoopMode(mode);
        },
        setExpanded: (expanded: boolean) => playback.setExpanded(expanded),
        clear: () => playback.clear(),
        getState,
        subscribe(listener: (state: MiniPlayerState) => void) {
            stateListeners.add(listener);
            return () => stateListeners.delete(listener);
        },
    });
}
