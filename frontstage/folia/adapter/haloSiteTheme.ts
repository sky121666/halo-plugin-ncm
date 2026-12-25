// AGPL-3.0 · Follow Halo blog light/dark theme preference across tabs & embedded frames

import { useSyncExternalStore } from 'react';
import { useThemeSettingsStore } from '../stores/useThemeSettingsStore';

export type HaloThemeChoice = 'site' | 'system' | 'light' | 'dark';
export type ResolvedSiteScheme = 'light' | 'dark';

export const SITE_SCHEME_STORAGE_KEY = 'halo_music_site_scheme_v1';
export const SITE_SCHEME_CHANNEL = 'halo-music-site-scheme-v1';
export const FOLLOW_SITE_THEME_KEY = 'halo_music_follow_site_theme';

const listeners = new Set<() => void>();
let followSiteEnabled = readStoredFollowSite();
let installed = false;
let applyingFromSite = false;

function readStoredFollowSite(): boolean {
    if (typeof window === 'undefined') return false;
    try {
        const raw = window.localStorage.getItem(FOLLOW_SITE_THEME_KEY);
        if (raw === 'true') return true;
        if (raw === 'false') return false;
        // Default to following the blog site when a site scheme has been recorded
        // and the user has not explicitly picked a manual daylight setting yet.
        const hasManual = window.localStorage.getItem('default_theme_daylight') !== null
            || window.localStorage.getItem('follow_system_theme') !== null;
        return !hasManual && window.localStorage.getItem(SITE_SCHEME_STORAGE_KEY) !== null;
    } catch {
        return false;
    }
}

function notify(): void {
    listeners.forEach(fn => {
        try { fn(); } catch { /* isolate */ }
    });
}

function readParentDocumentScheme(): ResolvedSiteScheme | null {
    if (typeof window === 'undefined' || window.parent === window) return null;
    try {
        const doc = window.parent.document;
        const root = doc.documentElement;
        const body = doc.body;
        for (const el of [root, body]) {
            if (!el) continue;
            const explicit = (el.getAttribute('data-ncm-site-color-scheme') || '').trim().toLowerCase();
            if (explicit === 'light' || explicit === 'dark') return explicit;
        }
        for (const el of [root, body]) {
            if (!el) continue;
            const attr = (el.getAttribute('data-color-scheme') || el.getAttribute('data-theme') || '').trim().toLowerCase();
            if (attr === 'light' || attr === 'dark') return attr;
            if (el.classList.contains('dark') || el.classList.contains('color-scheme-dark')) return 'dark';
            if (el.classList.contains('light') || el.classList.contains('color-scheme-light')) return 'light';
        }
    } catch {
        // cross-origin parent
    }
    return null;
}

export function readRecordedSiteScheme(): ResolvedSiteScheme | null {
    const fromParent = readParentDocumentScheme();
    if (fromParent) return fromParent;
    if (typeof window === 'undefined') return null;
    try {
        const raw = window.localStorage.getItem(SITE_SCHEME_STORAGE_KEY);
        if (!raw) return null;
        const parsed = JSON.parse(raw) as { scheme?: string };
        if (parsed.scheme === 'light' || parsed.scheme === 'dark') {
            return parsed.scheme;
        }
    } catch {
        // ignore corrupted value
    }
    return null;
}

export function resolveSiteDaylight(): boolean {
    const site = readRecordedSiteScheme();
    if (site) return site === 'light';
    if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
        return !window.matchMedia('(prefers-color-scheme: dark)').matches;
    }
    return false;
}

function applyResolvedSiteTheme(): void {
    if (!followSiteEnabled) return;
    const isDaylight = resolveSiteDaylight();
    applyingFromSite = true;
    try {
        const store = useThemeSettingsStore.getState();
        if (store.followSystemTheme) {
            try { window.localStorage.setItem('follow_system_theme', 'false'); } catch { /* ignore */ }
        }
        try { window.localStorage.setItem('default_theme_daylight', String(isDaylight)); } catch { /* ignore */ }
        if (store.isDaylight !== isDaylight || store.followSystemTheme) {
            useThemeSettingsStore.setState({ isDaylight, followSystemTheme: false });
        }
        if (typeof document !== 'undefined') {
            document.documentElement.style.colorScheme = isDaylight ? 'light' : 'dark';
        }
    } finally {
        applyingFromSite = false;
    }
}

export function isFollowingSiteTheme(): boolean {
    return followSiteEnabled;
}

export function isApplyingSiteTheme(): boolean {
    return applyingFromSite;
}

export function getHaloThemeChoice(): HaloThemeChoice {
    if (followSiteEnabled) return 'site';
    const st = useThemeSettingsStore.getState();
    if (st.followSystemTheme) return 'system';
    return st.isDaylight ? 'light' : 'dark';
}

export function setHaloThemeChoice(choice: HaloThemeChoice): void {
    if (choice === 'site') {
        followSiteEnabled = true;
        try { window.localStorage.setItem(FOLLOW_SITE_THEME_KEY, 'true'); } catch { /* ignore */ }
        applyResolvedSiteTheme();
        notify();
        return;
    }
    followSiteEnabled = false;
    try { window.localStorage.setItem(FOLLOW_SITE_THEME_KEY, 'false'); } catch { /* ignore */ }
    const store = useThemeSettingsStore.getState();
    if (choice === 'system') {
        store.setFollowSystemTheme(true);
    } else {
        store.setDaylightPreference(choice === 'light');
    }
    notify();
}

export function subscribeFollowSiteTheme(listener: () => void): () => void {
    listeners.add(listener);
    return () => { listeners.delete(listener); };
}

export function useHaloFollowSiteTheme(): boolean {
    return useSyncExternalStore(subscribeFollowSiteTheme, isFollowingSiteTheme, () => false);
}

export function installHaloSiteThemeSync(): void {
    if (installed || typeof window === 'undefined') return;
    installed = true;
    followSiteEnabled = readStoredFollowSite();
    if (followSiteEnabled) {
        applyResolvedSiteTheme();
    }

    // If user changes theme elsewhere (e.g. command palette), turn off follow-site
    useThemeSettingsStore.subscribe((next, prev) => {
        if (applyingFromSite || !followSiteEnabled) return;
        if (next.followSystemTheme || next.isDaylight !== prev.isDaylight) {
            followSiteEnabled = false;
            try { window.localStorage.setItem(FOLLOW_SITE_THEME_KEY, 'false'); } catch { /* ignore */ }
            notify();
        }
    });

    let ch: BroadcastChannel | null = null;
    const connectChannel = () => {
        if (typeof BroadcastChannel === 'undefined') return;
        try {
            ch?.close();
        } catch {
            // ignore
        }
        try {
            ch = new BroadcastChannel(SITE_SCHEME_CHANNEL);
            ch.addEventListener('message', () => {
                if (followSiteEnabled) applyResolvedSiteTheme();
            });
        } catch {
            ch = null;
        }
    };
    connectChannel();
    window.addEventListener('pagehide', () => {
        try { ch?.close(); } catch { /* ignore */ }
        ch = null;
    });
    window.addEventListener('pageshow', event => {
        if (!event.persisted) return;
        connectChannel();
        if (followSiteEnabled) applyResolvedSiteTheme();
    });

    window.addEventListener('storage', ev => {
        if (ev.key === SITE_SCHEME_STORAGE_KEY && followSiteEnabled) {
            applyResolvedSiteTheme();
        }
    });

    try {
        window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', () => {
            if (followSiteEnabled && !readRecordedSiteScheme()) {
                applyResolvedSiteTheme();
            }
        });
    } catch {
        // ignore
    }

    document.addEventListener('visibilitychange', () => {
        if (!document.hidden && followSiteEnabled) {
            applyResolvedSiteTheme();
        }
    });
}
