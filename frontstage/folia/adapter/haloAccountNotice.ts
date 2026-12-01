const channelName = 'ncm:account-change:v1';
const sender = Math.floor(Math.random() * Number.MAX_SAFE_INTEGER).toString(36);
let sequence = 0;

function openChannel() {
    try {
        return new window.BroadcastChannel(channelName);
    } catch {
        return undefined;
    }
}

// An opaque nonce only deduplicates delivery across the two browser transports.
export function notifyHaloAccountChange() {
    const nonce = sender + ':' + (++sequence).toString(36);
    const channel = openChannel();
    try {
        channel?.postMessage(nonce);
    } catch {
        // The storage event can still deliver this notification.
    } finally {
        channel?.close();
    }
    try {
        window.localStorage.setItem(channelName, nonce);
    } catch {
        // Browsers can deny device storage while BroadcastChannel still works.
    }
}

export function subscribeHaloAccountChanges(onChange: () => void) {
    const channel = openChannel();
    const seen = new Set<string>();
    const receive = (nonce: unknown) => {
        if (typeof nonce !== 'string' || !/^[a-z0-9]{1,16}:[a-z0-9]{1,16}$/.test(nonce)
            || nonce.startsWith(sender + ':') || seen.has(nonce)) return;
        seen.add(nonce);
        if (seen.size > 32) seen.delete(seen.values().next().value!);
        onChange();
    };
    const onMessage = (event: MessageEvent) => receive(event.data);
    const onStorage = (event: StorageEvent) => {
        if (event.key === channelName) receive(event.newValue);
    };
    channel?.addEventListener('message', onMessage);
    window.addEventListener('storage', onStorage);
    return () => {
        channel?.removeEventListener('message', onMessage);
        channel?.close();
        window.removeEventListener('storage', onStorage);
    };
}
