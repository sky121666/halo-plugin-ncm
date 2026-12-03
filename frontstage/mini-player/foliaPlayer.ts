import type { FoliaFrame, FoliaPlayback, LoopMode, PlaybackPosition, PlaybackView, QueueTrack } from './playbackSession.js';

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

const musicPath = '/music';
const headAssets = [
    'link[rel~="stylesheet"]', 'link[rel~="preload"]', 'link[rel~="modulepreload"]',
    'link[rel~="preconnect"]', 'link[rel~="dns-prefetch"]', 'style',
    'script:not([type])', 'script[type="module" i]',
    'script[type="text/javascript" i]', 'script[type="application/javascript" i]',
].join(', ');
const isMusicHome = (url: string) => new URL(url, location.origin).pathname.replace(/\/$/, '') === musicPath;
const pagePath = () => location.pathname + location.search + location.hash;

function acceptsSwup(value: unknown): value is MusicNavigation {
    const candidate = value as MusicNavigation | undefined;
    return typeof candidate?.navigate === 'function' && typeof candidate.hooks?.on === 'function'
        && typeof candidate.hooks.before === 'function' && typeof candidate.hooks.once === 'function'
        && typeof HTMLDialogElement !== 'undefined' && typeof HTMLDialogElement.prototype.showModal === 'function';
}

type PlayResult = 'playing' | 'blocked' | 'error' | 'cancelled' | 'timeout';
type PlaybackIntent = 'manual' | 'entry' | 'resume';

export class FoliaPlayer {
    private engine?: FoliaPlayback;
    private opening?: Promise<FoliaPlayback>;
    private preparing?: Promise<void>;
    private resumePreview?: PlaybackPosition;
    private unsubscribe?: () => void;
    private shell?: { dialog: HTMLDialogElement; status: HTMLDivElement };
    private swup?: MusicNavigation;
    private returnTo = pagePath();
    private pendingPlay?: AbortController;
    private failure?: string;
    private notice?: 'binding-required' | 'empty';
    private gestureNeeded = false;
    private userActed = false;
    private elsewhere = false;
    private sawOtherPlayer = false;
    private attempt?: { promise: Promise<PlayResult>; finish(result: PlayResult): void };
    private selection;

    constructor(private readonly playlistId: string,
                private readonly session: Pick<typeof import('./playbackSession.js'),
                    'readPlaybackSession' | 'readResumablePlaybackSession'>
                    & Partial<Pick<typeof import('./playbackSession.js'), 'readPersonalPlaybackHint' | 'documentOwner'
                        | 'pauseTabResume' | 'playingElsewhere' | 'observePlaybackOwner'>>,
                private readonly publish: () => void) {
        this.elsewhere = this.session.playingElsewhere?.() === true;
        this.sawOtherPlayer = this.elsewhere;
        if (this.elsewhere) this.session.pauseTabResume?.();
        this.selection = this.readSelection();
        this.session.observePlaybackOwner?.(elsewhere => {
            this.elsewhere = elsewhere;
            if (elsewhere) {
                this.sawOtherPlayer = true;
                this.gestureNeeded = false;
                this.pendingPlay?.abort();
                this.pendingPlay = undefined;
                this.attempt?.finish('cancelled');
                this.session.pauseTabResume?.();
            }
            this.publish();
        });
    }

    private readonly update = () => {
        const live = this.engine?.view().phase;
        if (live === 'playing' || live === 'error') this.gestureNeeded = false;
        if (live === 'playing') this.notice = undefined;
        if (this.attempt) {
            const {phase} = this.view();
            if (phase === 'playing' || phase === 'error') this.attempt.finish(phase);
        }
        this.publish();
    };

    private readSelection(): PlaybackPosition | null {
        if (this.session.readPersonalPlaybackHint?.()) return null;
        const saved = this.session.readPlaybackSession(true);
        return saved && !('closed' in saved) ? saved : null;
    }

    attachSwup(value: unknown) {
        if (this.swup || !acceptsSwup(value)) return;
        this.swup = value;
        value.hooks.on('visit:start', visit => {
            if (isMusicHome(visit.to.url)) visit.animation.wait = true;
        });
        value.hooks.before('visit:transition', visit => {
            const incoming = visit.to.document;
            if (!isMusicHome(visit.to.url) || !incoming?.querySelector('#root[data-ncm-config]')) return;
            // The blog containers stay mounted beneath the Folia dialog.
            visit.containers = [];
            visit.meta.ncmMusic = true;
        });
        value.hooks.before('content:replace', visit => {
            const head = visit.to.document?.head;
            if (visit.meta.ncmMusic !== true || !head) return;
            // Head Plugin matches outerHTML. Supply copies of the live assets so it
            // keeps their nodes in place while merging the music page metadata.
            for (const node of Array.from(head.children)) {
                if (node.matches(headAssets)) node.remove();
            }
            for (const node of Array.from(document.head.children)) {
                if (node.matches(headAssets)) head.append(node.cloneNode(true));
            }
        }, {priority: -1});
        value.hooks.on('page:view', visit => {
            if (visit.meta.ncmMusic) this.show(visit.to.url);
            else {
                this.returnTo = pagePath();
                this.shell?.dialog.close();
            }
        });
        value.hooks.once('disable', () => {
            this.swup = undefined;
            this.shell?.dialog.close();
        });
    }

    openLyrics(event: MouseEvent, href: string) {
        if (!this.swup || event.button !== 0 || event.metaKey || event.ctrlKey || event.altKey || event.shiftKey) return;
        event.preventDefault();
        this.swup.navigate(href);
    }

    get controls() { return this.engine?.controls; }
    get playingElsewhere() { return this.elsewhere; }
    get needsUserGesture() { return this.gestureNeeded; }
    get bindingRequired() { return this.notice === 'binding-required'; }
    get savedQueue() { return this.selection?.queue; }
    get queueWhileRestoring() { return this.resumePreview?.queue; }

    prepare(): Promise<void> {
        if (this.playingElsewhere) return Promise.resolve();
        if (this.preparing) return this.preparing;
        if (!this.engine && !this.opening) this.resumePreview = this.selection ?? undefined;
        // The embedded music page already restores its queue with autoplay disabled.
        // Wait for that queue; issuing play(selection) here would start the old song.
        const prepare = this.ready().then(async engine => {
            if (!engine.controls) throw new Error('当前播放引擎不支持静默准备，请刷新页面');
            if (!this.pendingPlay && !engine.view().track.id && this.session.readPersonalPlaybackHint?.()) {
                await engine.restorePersonal?.(false);
            }
            if (!this.resumePreview || engine.controls.getQueue().length) return;
            return new Promise<void>((resolve, reject) => {
                const timeout = window.setTimeout(() => {
                    stop();
                    reject(new Error('上次的播放队列尚未就绪，请重试'));
                }, 12_000);
                const onQueue = () => {
                    if (this.resumePreview && !engine.controls?.getQueue().length) return;
                    window.clearTimeout(timeout);
                    stop();
                    resolve();
                };
                const stop = engine.subscribe(onQueue);
                onQueue();
            });
        }).catch((error: unknown) => {
            this.resumePreview = undefined;
            this.publish();
            throw error;
        }).finally(() => { this.preparing = undefined; });
        this.preparing = prepare;
        return prepare;
    }
    get hasTrack() { return Boolean(this.engine?.view().track.id); }

    view(): PlaybackView {
        const live = this.engine?.view();
        const saved = this.selection;
        const preview = this.resumePreview;
        // Folia sets the restored song and queue before loading media metadata and applying its seek.
        // Keep the paused clock visible through that handoff, including a saved position of zero.
        if (preview && live && (live.phase === 'playing' || live.phase === 'error'
            || (live.track.id && live.track.id !== preview.queue[preview.index]?.id)
            || (live.size && live.duration > 0 && (preview.time === 0 || live.position > 0)))) {
            this.resumePreview = undefined;
        }
        const visible = (this.resumePreview ? undefined : live) ?? {
            track: saved?.queue[saved.index] ?? {id: '', title: '网抑云', artist: ''},
            size: saved?.queue.length ?? 0, index: saved?.index ?? 0,
            position: saved?.time ?? 0, duration: saved?.duration ?? 0,
            phase: saved ? 'paused' as const : 'idle' as const, trial: false, note: '',
        };
        if (this.playingElsewhere) return {...visible, phase: visible.track.id ? 'paused' : 'idle', note: '正在其他页面播放'};
        if (this.pendingPlay) return {...visible, phase: 'loading',
            note: this.engine ? '正在加载歌单…' : '正在打开播放器…'};
        if (this.failure) return {...visible, phase: 'error', note: this.failure};
        if (this.notice) return {...visible, note: this.bindingRequired ? '绑定网易云后可播放个人歌单' : '暂无可播放的歌单'};
        return visible;
    }

    automatic(intent: 'entry' | 'resume', signal: AbortSignal) {
        if (signal.aborted || this.userActed || this.sawOtherPlayer) return Promise.resolve<PlayResult>('cancelled');
        return intent === 'resume' ? this.resume(signal) : this.requestPlay(intent, signal);
    }

    resume(signal?: AbortSignal): Promise<PlayResult> {
        if (!this.session.readResumablePlaybackSession() && !this.session.readPersonalPlaybackHint?.()?.playing) {
            return Promise.resolve('cancelled');
        }
        return this.requestPlay('resume', signal);
    }

    play(): Promise<PlayResult> {
        this.userActed = true;
        return this.requestPlay('manual');
    }

    private requestPlay(intent: PlaybackIntent, signal?: AbortSignal): Promise<PlayResult> {
        if (this.playingElsewhere) return Promise.resolve('cancelled');
        this.resumePreview = undefined;
        if (this.attempt) return this.attempt.promise;
        const {phase} = this.view();
        if (phase === 'playing') return Promise.resolve('playing');

        let resolve!: (result: PlayResult) => void;
        const promise = new Promise<PlayResult>(done => { resolve = done; });
        const finish = (result: PlayResult) => {
            if (this.attempt?.promise !== promise) return;
            window.clearTimeout(timeout);
            signal?.removeEventListener('abort', cancel);
            this.attempt = undefined;
            resolve(result);
        };
        const cancel = () => {
            this.pendingPlay?.abort();
            this.pendingPlay = undefined;
            this.session.pauseTabResume?.();
            finish('cancelled');
            this.update();
        };
        const timeout = window.setTimeout(() => {
            this.pendingPlay?.abort();
            this.pendingPlay = undefined;
            finish('timeout');
            this.update();
        }, 45_000);
        this.attempt = {promise, finish};
        signal?.addEventListener('abort', cancel, {once: true});
        if (phase !== 'loading') {
            if (intent === 'manual' && this.engine?.view().track.id && !this.failure && !this.notice) {
                // Older frames, still open during an upgrade, only have the toggle command.
                if (this.engine.resume) void this.engine.resume().catch(() => finish('error'));
                else this.engine.toggle();
            } else {
                this.startSelection(intent);
            }
        }
        return promise;
    }

    toggle() {
        if (this.playingElsewhere) return;
        this.userActed = true;
        this.resumePreview = undefined;
        if (this.pendingPlay) {
            this.attempt?.finish('cancelled');
            this.pendingPlay.abort();
            this.pendingPlay = undefined;
            this.session.pauseTabResume?.();
            this.update();
            return;
        }
        if (this.engine?.view().track.id && !this.failure && !this.notice) {
            if (this.engine.view().phase === 'playing') this.session.pauseTabResume?.();
            this.engine.toggle();
            return;
        }
        this.startSelection('manual');
    }

    private startSelection(intent: PlaybackIntent) {
        this.selection = intent === 'entry' ? null : this.readSelection();
        this.playWhenReady(async (engine, signal) => {
            if (intent !== 'entry' && this.session.readPersonalPlaybackHint?.()
                && await engine.restorePersonal?.(true, signal)) return;
            signal.throwIfAborted();
            const selection = intent === 'resume' ? this.session.readResumablePlaybackSession() : this.selection;
            if (selection) return engine.play(selection);
            if (intent === 'resume') { this.attempt?.finish('cancelled'); return; }
            const notice = intent === 'entry' ? await engine.playPlaylist(this.playlistId, signal, true)
                : await engine.playPlaylist(this.playlistId, signal);
            if (notice && !signal.aborted) {
                this.notice = notice;
                this.attempt?.finish(intent === 'manual' ? 'error' : 'cancelled');
            }
        });
    }

    step(direction: -1 | 1) { this.resumePreview = undefined; this.engine?.step(direction); }
    seek(position: number) { this.resumePreview = undefined; this.engine?.seek(position); }
    playAt(index: number) {
        const accepted = this.controls?.playAt(index) ?? false;
        if (accepted) { this.userActed = true; this.resumePreview = undefined; }
        return accepted;
    }

    private playWhenReady(start: (engine: FoliaPlayback, signal: AbortSignal) => void | Promise<void>) {
        const request = this.pendingPlay = new AbortController();
        this.failure = undefined;
        this.notice = undefined;
        this.gestureNeeded = false;
        this.update();
        void this.ready().then(engine => {
            if (!request.signal.aborted) return start(engine, request.signal);
        }).catch((error: unknown) => {
            if (!request.signal.aborted) {
                this.failure = error instanceof Error ? error.message : '播放器加载失败，点击重试';
            }
        }).finally(() => {
            if (this.pendingPlay !== request) return;
            this.pendingPlay = undefined;
            this.update();
        });
    }

    private createShell() {
        const dialog = document.createElement('dialog');
        dialog.dataset.ncmFoliaView = '';
        dialog.setAttribute('aria-label', '音乐页');
        const status = document.createElement('div');
        status.dataset.ncmFoliaStatus = '';
        status.hidden = true;
        status.setAttribute('role', 'status');
        dialog.append(status);
        dialog.addEventListener('cancel', event => {
            if (!this.swup) return;
            event.preventDefault();
            this.swup.navigate(this.returnTo);
        });
        document.body.append(dialog);
        return {dialog, status};
    }

    private show(url: string) {
        this.resumePreview = undefined;
        const shell = this.shell ??= this.createShell();
        const lyrics = new URL(url, location.origin).searchParams.get('view') === 'lyrics';
        const target = pagePath();
        const showLyrics = (engine: FoliaPlayback) => {
            if (lyrics && shell.dialog.open && pagePath() === target) {
                engine.openLyrics(this.pendingPlay ? null : this.readSelection());
            }
        };
        if (!shell.dialog.open) shell.dialog.showModal();
        shell.status.hidden = !!this.engine;
        if (this.engine) {
            showLyrics(this.engine);
            return;
        }
        shell.status.textContent = '正在加载音乐页…';
        void this.ready().then(engine => {
            shell.status.hidden = true;
            showLyrics(engine);
        }).catch(() => {
            if (pagePath() !== target) return;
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
        frame.title = '网抑云';
        frame.src = musicPath;
        frame.ncmDocumentOwner = this.session.documentOwner;
        frame.ncmReturnToBlog = () => {
            if (this.swup) this.swup.navigate('/');
            else location.assign('/');
        };
        this.opening = new Promise((resolve, reject) => {
            const timeout = window.setTimeout(() => {
                frame.remove();
                this.opening = undefined;
                reject(new Error('播放器加载失败，点击重试'));
            }, 20_000);
            frame.addEventListener('ncm:playback-blocked', () => {
                this.gestureNeeded = !this.playingElsewhere;
                this.attempt?.finish(this.gestureNeeded ? 'blocked' : 'cancelled');
                this.publish();
            });
            frame.addEventListener('ncm:playback-elsewhere', () => {
                this.gestureNeeded = false;
                this.attempt?.finish('cancelled');
                this.publish();
            });
            frame.addEventListener('ncm:playback-identity', () => {
                this.notice = undefined;
                this.failure = undefined;
                this.gestureNeeded = false;
                this.resumePreview = undefined;
                this.selection = null;
                this.pendingPlay?.abort();
                this.pendingPlay = undefined;
                this.attempt?.finish('cancelled');
                this.publish();
            });
            frame.addEventListener('ncm:playback-ready', () => {
                const engine = frame.ncmPlayback;
                if (!engine) return;
                window.clearTimeout(timeout);
                this.opening = undefined;
                this.engine = engine;
                this.unsubscribe?.();
                this.unsubscribe = engine.subscribe(this.update);
                this.failure = undefined;
                this.update();
                resolve(engine);
            });
            shell.dialog.append(frame);
        });
        return this.opening;
    }
}

const emptyQueue: readonly QueueTrack[] = Object.freeze([]);

export function createThemePlayer(playback: FoliaPlayer, views: Set<() => void>, showFloating = true) {
    let source: readonly unknown[] | undefined;
    let queue = emptyQueue;
    let queueRevision = 0;
    function getQueue() {
        const restored = playback.controls?.getQueue();
        const live = restored?.length || !playback.queueWhileRestoring ? restored : undefined;
        const saved = playback.queueWhileRestoring ?? playback.savedQueue;
        const next = live ?? playback.queueWhileRestoring ?? (playback.hasTrack ? undefined : saved);
        if (next !== source) {
            source = next;
            const tracks = live ?? (next && saved ? Object.freeze(saved.map(({id, title, artist, cover}) =>
                Object.freeze({id, title, artist, cover: cover ?? ''}))) : emptyQueue);
            if (queue.length !== tracks.length || tracks.some((track, i) => {
                const previous = queue[i];
                return !previous || previous.id !== track.id || previous.title !== track.title
                    || previous.artist !== track.artist || previous.cover !== track.cover;
            })) {
                queue = tracks;
                queueRevision++;
            }
        }
        return queue;
    }
    function getSnapshot() {
        const {track, phase, position, duration, size, index, trial, note} = playback.view();
        getQueue();
        const elsewhere = playback.playingElsewhere;
        const settings = elsewhere ? undefined : playback.controls?.getSettings();
        const ready = !elsewhere && phase !== 'loading' && playback.hasTrack;
        return {
            track: {id: track.id, title: track.title, artist: track.artist, cover: track.cover ?? ''},
            phase, position, duration, size, index, trial, note,
            showFloating, queueRevision, playingElsewhere: elsewhere,
            needsUserGesture: !elsewhere && playback.needsUserGesture, bindingRequired: !elsewhere && playback.bindingRequired,
            volume: settings?.volume ?? null, loopMode: settings?.loopMode ?? null, liked: settings?.liked ?? null,
            canSetVolume: !!settings, canSetLoopMode: !!settings, canLike: settings?.canLike ?? false,
            canPlayAt: phase !== 'loading' && (settings?.canPlayAt ?? false),
            canToggle: !elsewhere, canStep: ready && size > 1, canSeek: ready && duration > 0,
        };
    }

    return Object.freeze({
        version: 1 as const,
        getSnapshot, getQueue,
        prepare: () => playback.prepare(),
        playAt(index: number) {
            return Number.isInteger(index) && getSnapshot().canPlayAt && playback.playAt(index);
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
        subscribe(listener: (state: ReturnType<typeof getSnapshot>) => void) {
            const notify = () => {
                try { listener(getSnapshot()); }
                catch (error) { console.error('[NcmThemePlayer] 订阅回调失败', error); }
            };
            views.add(notify);
            notify();
            return () => { views.delete(notify); };
        },
        play: () => playback.play(),
        toggle: () => playback.toggle(),
        step(direction: -1 | 1) {
            if ((direction === -1 || direction === 1) && getSnapshot().canStep) playback.step(direction);
        },
        seek(seconds: number) {
            const {canSeek, duration} = getSnapshot();
            if (canSeek && Number.isFinite(seconds)) playback.seek(Math.min(duration, Math.max(0, seconds)));
        },
    });
}

declare global {
    interface Window {
        NcmThemePlayer?: ReturnType<typeof createThemePlayer>;
    }
}
