import { subscribeHaloAccountChanges } from './haloAccountNotice';

export type AccountCheckReason = 'foreground' | 'notification' | 'poll';
const boundCheckInterval = 15000;

export function watchHaloAccount(check: (reason: AccountCheckReason) => void, canPoll: () => boolean) {
    let lastCheck = Date.now();
    let timer: number | undefined;
    const refresh = (reason: AccountCheckReason) => {
        window.clearTimeout(timer);
        lastCheck = Date.now();
        check(reason);
    };
    const onForeground = () => {
        window.clearTimeout(timer);
        if (document.visibilityState !== 'visible') return;
        timer = window.setTimeout(() => {
            if (document.visibilityState === 'visible') refresh('foreground');
        }, Math.max(0, 1500 - (Date.now() - lastCheck)));
    };
    const onShow = (event: PageTransitionEvent) => {
        if (event.persisted) refresh('foreground');
    };
    const stopNotifications = subscribeHaloAccountChanges(() => refresh('notification'));
    // Halo's own login/logout pages may never run this plugin. Check bound sessions
    // even in background tabs when the browser is still scheduling this document.
    const interval = window.setInterval(() => {
        if (canPoll()) refresh('poll');
    }, boundCheckInterval);
    document.addEventListener('visibilitychange', onForeground);
    window.addEventListener('focus', onForeground);
    window.addEventListener('pageshow', onShow);
    return () => {
        window.clearTimeout(timer);
        window.clearInterval(interval);
        stopNotifications();
        document.removeEventListener('visibilitychange', onForeground);
        window.removeEventListener('focus', onForeground);
        window.removeEventListener('pageshow', onShow);
    };
}
