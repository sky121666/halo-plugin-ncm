import { documentOwner, holdPlaybackSource, owningFoliaFrame, playingElsewhere, releasePlaybackSource } from './playbackSession';

const sourceName = 'ncm-player:audio-source';
const accessDeadlineMs = 1500;
const mediaStartDeadlineMs = 45_000;
type Release = () => void;

export class HaloAudioAccessError extends Error {
    constructor(readonly elsewhere: boolean) {
        super(elsewhere ? '正在其他页面播放' : '暂时无法确认播放权限，请再试一次');
    }
}

// Separate an explicitly withdrawn play from the native load-related AbortError Folia can retry.
export class HaloPlayCancelled extends Error {
    override name = 'AbortError';
}

function webLock(locks: LockManager, signal: AbortSignal): Promise<Release> {
    return new Promise((resolve, reject) => {
        void locks.request(sourceName, { ifAvailable: true }, lock => {
            if (signal.aborted) { reject(signal.reason); return; }
            if (!lock) { reject(new HaloAudioAccessError(true)); return; }
            return new Promise<void>(release => resolve(release));
        }).catch(reject);
    });
}

function openRequest(request: IDBOpenDBRequest, signal: AbortSignal): Promise<IDBDatabase> {
    return new Promise((resolve, reject) => {
        let abandoned = false;
        const fail = (reason: unknown) => {
            abandoned = true;
            signal.removeEventListener('abort', abort);
            reject(reason);
        };
        const abort = () => fail(signal.reason);
        request.onblocked = () => fail(new HaloAudioAccessError(true));
        request.onerror = () => fail(request.error);
        request.onsuccess = () => {
            signal.removeEventListener('abort', abort);
            // An IDB open/delete request itself cannot be cancelled. A late open never owns audio.
            if (abandoned) request.result?.close();
            else resolve(request.result);
        };
        if (signal.aborted) abort();
        else signal.addEventListener('abort', abort, { once: true });
    });
}

// The comparison and update share a serial readwrite transaction; a release can only erase its own token.
function swapOwner(db: IDBDatabase, expected: string | undefined, replacement?: string): Promise<string | undefined> {
    return new Promise((resolve, reject) => {
        const tx = db.transaction('ownership', 'readwrite');
        const store = tx.objectStore('ownership');
        const read = store.get('owner');
        read.onsuccess = () => {
            if (read.result !== expected) return;
            if (replacement === undefined) store.delete('owner');
            else store.put(replacement, 'owner');
        };
        tx.oncomplete = () => resolve(read.result);
        tx.onabort = () => reject(tx.error);
    });
}

const pinProbes = new Map<string, Promise<void>>();

function provePinGone(name: string, signal: AbortSignal): Promise<void> {
    let probe = pinProbes.get(name);
    if (!probe) {
        probe = new Promise<void>((resolve, reject) => {
            const remove = indexedDB.deleteDatabase(name);
            const busy = () => reject(new HaloAudioAccessError(true));
            // An earlier tab's blocked delete can precede this one in the IDB connection queue.
            // There is already an owner record. Uncertain liveness must decline this particular play.
            const timer = setTimeout(busy, 250);
            const finished = () => { clearTimeout(timer); pinProbes.delete(name); };
            remove.onblocked = () => { clearTimeout(timer); busy(); };
            remove.onsuccess = () => { finished(); resolve(); };
            remove.onerror = () => { finished(); reject(remove.error); };
        });
        pinProbes.set(name, probe);
    }
    return abortable(probe, signal);
}

async function indexedLock(signal: AbortSignal, lost: Release): Promise<Release> {
    const open = indexedDB.open(sourceName, 1);
    open.onupgradeneeded = () => open.result.createObjectStore('ownership');
    const registry = await openRequest(open, signal);
    const token = documentOwner + '-' + Math.random().toString(36).slice(2);
    const pinName = (id: string) => sourceName + ':holder:' + id;
    let pin: IDBDatabase | undefined;
    let owned = false;
    const release = () => {
        // Start the owner-checked deletion before closing the live connection (including on pagehide).
        if (owned) void swapOwner(registry, token).catch(() => {}).finally(() => registry.close());
        else registry.close();
        if (pin) { pin.onclose = null; pin.close(); }
        // Also cleans a new pin whose pending open completed after cancellation.
        indexedDB.deleteDatabase(pinName(token));
    };
    try {
        signal.throwIfAborted();
        pin = await openRequest(indexedDB.open(pinName(token), 1), signal);
        let pinLost = false;
        pin.onclose = () => { pinLost = true; if (owned) lost(); };
        const previous = await swapOwner(registry, undefined, token);
        if (previous !== undefined) {
            // A live holder's open connection blocks deletion, even if its JS/heartbeat is frozen.
            // A crashed document leaves only a deletable database. Each grant has a different name,
            // so an already-refused probe cannot revoke a later grant, even in the same document.
            if (playingElsewhere()) throw new HaloAudioAccessError(true);
            await provePinGone(pinName(previous), signal);
            signal.throwIfAborted();
            if (await swapOwner(registry, previous, token) !== previous) throw new HaloAudioAccessError(true);
        }
        owned = true;
        signal.throwIfAborted();
        if (pinLost) throw new HaloAudioAccessError(false);
        return release;
    } catch (error) {
        release();
        throw error;
    }
}

const decks = new Map<HTMLMediaElement, Release>();
let held: Release | undefined;
let acquiring: { controller: AbortController; ready: Promise<void> } | undefined;
let departed = false;

function releaseIfIdle() {
    if (decks.size) return;
    if (acquiring) {
        acquiring.controller.abort(new HaloPlayCancelled());
        acquiring = undefined;
    }
    if (held) {
        releasePlaybackSource();
        held();
        held = undefined;
    }
}

function stopDocument() {
    for (const [deck, stop] of decks) {
        deck.pause();
        stop();
    }
}

if (typeof window !== 'undefined') {
    window.addEventListener('pagehide', () => {
        window.dispatchEvent(new Event('ncm:playback-pagehide'));
        departed = true;
        stopDocument();
    });
    window.addEventListener('pageshow', () => { departed = false; });
}

function abortable<T>(operation: Promise<T>, signal: AbortSignal): Promise<T> {
    return new Promise((resolve, reject) => {
        const abort = () => reject(signal.reason);
        if (signal.aborted) abort();
        else signal.addEventListener('abort', abort, { once: true });
        operation.then(resolve, reject).finally(() => signal.removeEventListener('abort', abort));
    });
}

function acquire(): Promise<void> {
    if (acquiring) return acquiring.ready;
    const controller = new AbortController();
    const { signal } = controller;
    const timeout = setTimeout(() => controller.abort(new HaloAudioAccessError(false)), accessDeadlineMs);
    const obtain = async () => {
        let unlock: Release;
        try {
            unlock = navigator.locks
                ? await webLock(navigator.locks, signal)
                : await indexedLock(signal, stopDocument);
        } catch (error) {
            if (signal.aborted) throw signal.reason;
            if (error instanceof HaloAudioAccessError) throw error;
            throw new HaloAudioAccessError(false);
        }
        if (signal.aborted || !holdPlaybackSource()) {
            unlock();
            throw signal.aborted ? signal.reason : new HaloAudioAccessError(true);
        }
        held = unlock;
    };
    const ready = abortable(obtain(), signal).finally(() => {
        clearTimeout(timeout);
        if (acquiring?.controller === controller) acquiring = undefined;
    });
    acquiring = { controller, ready };
    return ready;
}

const primed = new WeakSet<HTMLMediaElement>();
const blocked = new WeakSet<HTMLMediaElement>();

// Called inside the transport gesture, before AudioContext.resume() / source recovery can yield.
// WebKit can authorize this element via load() without starting media or taking audio focus.
export function primeHaloDeck(deck: HTMLMediaElement) {
    if (held || departed || decks.has(deck) || primed.has(deck) || !navigator.userActivation?.isActive
        || (!blocked.has(deck) && navigator.vendor !== 'Apple Computer, Inc.')
        || !deck.paused || deck.autoplay || !deck.getAttribute('src') || playingElsewhere()) return;
    const position = deck.currentTime;
    const rate = deck.playbackRate;
    deck.load();
    if (position > 0) deck.currentTime = position;
    if (deck.playbackRate !== rate) deck.playbackRate = rate;
    primed.add(deck);
}

// A native pause() on an already-paused element emits no event. Observe these two methods only
// on this deck while its play is pending, including calls from outside the React transport.
function watchPendingMethod(deck: HTMLMediaElement, method: 'pause' | 'load', stop: Release): Release {
    const original = deck[method];
    const descriptor = Object.getOwnPropertyDescriptor(deck, method);
    function observed(this: HTMLMediaElement) {
        original.call(this);
        if (this === deck) stop();
    }
    Object.defineProperty(deck, method, { configurable: true, writable: true, value: observed });
    return () => {
        if (deck[method] !== observed) return;
        if (descriptor) Object.defineProperty(deck, method, descriptor);
        else Reflect.deleteProperty(deck, method);
    };
}

export function playHaloDeck(
    deck: HTMLMediaElement, wanted: () => boolean = () => true, prepareOutput?: () => void | Promise<void>,
): Promise<void> {
    if (departed || !wanted()) return Promise.reject(new HaloPlayCancelled());
    const report = (error: unknown): never => {
        if (error instanceof HaloAudioAccessError && error.elsewhere) {
            owningFoliaFrame()?.dispatchEvent(new Event('ncm:playback-elsewhere'));
        }
        throw error;
    };
    if (!held && playingElsewhere()) return Promise.reject(new HaloAudioAccessError(true)).catch(report);
    primeHaloDeck(deck);
    const source = deck.getAttribute('src');
    const stream = deck.srcObject;
    const intent = new AbortController();
    let nativeStarted = false;
    let startTimer: ReturnType<typeof setTimeout> | undefined;
    const sourceChanged = new MutationObserver(records => {
        if (records.some(record => record.oldValue !== source) || deck.getAttribute('src') !== source) {
            interrupt(new HaloPlayCancelled());
        }
    });
    const previous = decks.get(deck);
    const stop = () => {
        intent.abort(new HaloPlayCancelled());
        restorePending();
        deck.removeEventListener('pause', onStopped);
        deck.removeEventListener('ended', onStopped);
        deck.removeEventListener('emptied', onStopped);
        deck.removeEventListener('error', onError);
        if (decks.get(deck) === stop) { decks.delete(deck); releaseIfIdle(); }
    };
    decks.set(deck, stop);
    previous?.();
    const restorePause = watchPendingMethod(deck, 'pause', stop);
    const restoreLoad = watchPendingMethod(deck, 'load', stop);
    sourceChanged.observe(deck, { attributes: true, attributeOldValue: true, attributeFilter: ['src'] });
    function restorePending() {
        clearTimeout(startTimer);
        sourceChanged.disconnect();
        restorePause();
        restoreLoad();
    }
    function interrupt(error: Error) {
        intent.abort(error);
        if (nativeStarted) deck.pause();
        stop();
    }
    function onStopped() {
        // Old queued pause/emptied events can arrive after a new source has already started.
        if (nativeStarted && (deck.paused || deck.ended)) stop();
    }
    function onError() {
        const failure = deck.error;
        if (failure) interrupt(new DOMException(failure.message, failure.code === 4 ? 'NotSupportedError' : 'OperationError'));
    }
    for (const event of ['pause', 'ended', 'emptied']) deck.addEventListener(event, onStopped);
    deck.addEventListener('error', onError);
    const current = () => !intent.signal.aborted && source === deck.getAttribute('src') && stream === deck.srcObject && wanted();
    const playNative = async () => {
        if (!current()) throw new HaloPlayCancelled();
        nativeStarted = true;
        return deck.play();
    };
    const start = () => {
        if (!current()) throw new HaloPlayCancelled();
        startTimer = setTimeout(() => interrupt(new DOMException('音频启动超时', 'TimeoutError')), mediaStartDeadlineMs);
        // Selecting an audio session or resuming Web Audio can take system audio focus in its own
        // right. Start both operations under the grant, in the same gesture turn on a held source.
        const ready = prepareOutput?.();
        const playback = playNative();
        return ready ? Promise.all([ready, playback]).then(() => {}) : playback;
    };
    // This call must stay synchronous on the already-owned path (trusted gestures / Automix).
    let playing: Promise<void>;
    try { playing = held ? start() : acquire().then(start); }
    catch (error) { playing = Promise.reject(error); }
    return abortable(playing, intent.signal).then(() => {
        if (!current()) {
            const error = new HaloPlayCancelled();
            if (decks.get(deck) === stop) interrupt(error);
            throw error;
        }
        restorePending();
        primed.add(deck);
        if (deck.paused || deck.ended) stop();
    }, (error: unknown) => {
        if (decks.get(deck) === stop) {
            if (error instanceof DOMException && error.name === 'NotAllowedError') {
                primed.delete(deck);
                blocked.add(deck);
            }
            if (nativeStarted && !deck.paused && !deck.ended) deck.pause();
            stop();
        }
        return report(error);
    });
}

// Folia's Halo App supplies this port to the reusable transport hook.
export const haloDeckTransport = { prime: primeHaloDeck, play: playHaloDeck };
