// AGPL-3.0 · Typed whitelist client config sync with optimistic concurrency, live store driver,
// conflict preservation, offline retry, and admin site-default publish / rollback.

import { useSyncExternalStore } from 'react';
import policy from './foliaConfigPolicy.json';
import { getHaloRuntimeConfig, HaloApiError, haloFetchJson } from './haloApi';
import { getActivePrivacyScope, getScopedLocalStorageKey, normalizeOwnerKey } from './haloPrivacyScope';

export interface HaloConfigResponse {
    client: string;
    schemaVersion: number;
    revision?: number;
    hasPrevious?: boolean;
    config: Record<string, unknown>;
    ignoredUnknownKeys?: string[];
}

export type SyncStatusKind =
    | 'local'
    | 'loading'
    | 'saved'
    | 'pending'
    | 'saving'
    | 'offline'
    | 'conflict'
    | 'error'
    | 'cleared';

export type SiteDefaultsStatusKind =
    | 'idle'
    | 'loading'
    | 'ready'
    | 'saving'
    | 'saved'
    | 'restored'
    | 'conflict'
    | 'error';

export interface HaloConfigSyncSnapshot {
    authenticated: boolean;
    isAdmin: boolean;
    syncEnabled: boolean;
    status: SyncStatusKind;
    message: string;
    personalRevision: number;
    hasPersonalCloud: boolean;
    siteStatus: SiteDefaultsStatusKind;
    siteMessage: string;
    siteRevision: number;
    siteHasPrevious: boolean;
    siteDefaults: Record<string, unknown>;
    siteDirty: boolean;
}

const SYNC_ENABLED_KEY = 'halo_music_config_sync_enabled';
const PENDING_DRAFT_KEY = 'halo_music_config_pending_v1';

type FieldSpec = {
    type: string;
    values?: string[];
    min?: number;
    max?: number;
    maxLength?: number;
    personalOnly?: boolean;
};

export function sanitizeLocalFoliaConfig(
    input: Record<string, unknown>,
    siteDefaultsOnly = false,
): Record<string, unknown> {
    const out: Record<string, unknown> = {};
    const fields = policy.fields as Record<string, FieldSpec>;
    for (const [key, spec] of Object.entries(fields)) {
        if (siteDefaultsOnly && spec.personalOnly) continue;
        if (!(key in input)) continue;
        const val = input[key];
        if (spec.type === 'enum' && typeof val === 'string' && Array.isArray(spec.values) && spec.values.includes(val)) {
            out[key] = val;
        } else if (spec.type === 'number' && typeof val === 'number' && Number.isFinite(val)) {
            const min = typeof spec.min === 'number' ? spec.min : -Infinity;
            const max = typeof spec.max === 'number' ? spec.max : Infinity;
            if (val >= min && val <= max) out[key] = val;
        } else if (spec.type === 'boolean' && typeof val === 'boolean') {
            out[key] = val;
        } else if (spec.type === 'string' && typeof val === 'string') {
            const maxLen = typeof spec.maxLength === 'number' ? spec.maxLength : 2048;
            if (val.length <= maxLen) out[key] = val;
        }
    }
    return out;
}

export async function loadFoliaSiteDefaultsWithMeta(): Promise<{
    revision: number;
    hasPrevious: boolean;
    config: Record<string, unknown>;
}> {
    const cfg = getHaloRuntimeConfig();
    try {
        const res = await haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/config-defaults?client=folia`, {
            cache: 'no-store',
        });
        return {
            revision: typeof res.revision === 'number' ? res.revision : 0,
            hasPrevious: res.hasPrevious === true,
            config: res && res.config && typeof res.config === 'object'
                ? sanitizeLocalFoliaConfig(res.config, true) : {},
        };
    } catch {
        return { revision: 0, hasPrevious: false, config: {} };
    }
}

export async function loadFoliaSiteDefaults(): Promise<Record<string, unknown>> {
    const res = await loadFoliaSiteDefaultsWithMeta();
    return res.config;
}

export async function saveFoliaSiteDefaults(
    config: Record<string, unknown>,
    expectedRevision: number,
): Promise<HaloConfigResponse> {
    const cfg = getHaloRuntimeConfig();
    const cleaned = sanitizeLocalFoliaConfig(config, true);
    return haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/config-defaults/folia`, {
        method: 'PUT',
        body: JSON.stringify({
            schemaVersion: policy.schemaVersion,
            expectedRevision,
            config: cleaned,
        }),
    });
}

export async function rollbackFoliaSiteDefaults(): Promise<HaloConfigResponse> {
    const cfg = getHaloRuntimeConfig();
    return haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/config-defaults/folia/rollback`, {
        method: 'POST',
    });
}

function configOwnerHeaders(expectedOwner?: string): HeadersInit {
    const owner = normalizeOwnerKey(expectedOwner ?? getActivePrivacyScope().ownerKey);
    return owner !== 'guest' ? { 'X-Music-Expected-Owner': owner } : {};
}

export async function loadMyFoliaConfig(
    expectedOwner?: string,
): Promise<{ revision: number; config: Record<string, unknown> } | null> {
    const cfg = getHaloRuntimeConfig();
    try {
        const res = await haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/my-configs/folia`, {
            cache: 'no-store',
            headers: configOwnerHeaders(expectedOwner),
        });
        return {
            revision: typeof res.revision === 'number' ? res.revision : 0,
            config: res.config && typeof res.config === 'object' ? sanitizeLocalFoliaConfig(res.config, false) : {},
        };
    } catch {
        return null;
    }
}

export async function saveMyFoliaConfig(
    config: Record<string, unknown>,
    expectedRevision: number,
    expectedOwner?: string,
): Promise<HaloConfigResponse> {
    const cfg = getHaloRuntimeConfig();
    const cleaned = sanitizeLocalFoliaConfig(config, false);
    return haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/my-configs/folia`, {
        method: 'PUT',
        headers: configOwnerHeaders(expectedOwner),
        body: JSON.stringify({
            schemaVersion: policy.schemaVersion,
            expectedRevision,
            config: cleaned,
        }),
    });
}

export async function clearMyFoliaConfig(expectedOwner?: string): Promise<void> {
    const cfg = getHaloRuntimeConfig();
    await haloFetchJson<{ cleared: boolean }>(`${cfg.publicApiBase}/my-configs/folia`, {
        method: 'DELETE',
        headers: configOwnerHeaders(expectedOwner),
    });
}

// ---------- Live reactive store driver ----------

export interface FoliaConfigDriverHooks {
    readCurrent(): Record<string, unknown>;
    apply(config: Record<string, unknown>): void;
    subscribe(onChange: () => void): () => void;
}

function shallowConfigEqual(a: Record<string, unknown>, b: Record<string, unknown>): boolean {
    const ka = Object.keys(a);
    const kb = Object.keys(b);
    if (ka.length !== kb.length) return false;
    return ka.every(k => Object.is(a[k], b[k]));
}

function readSyncEnabled(): boolean {
    if (typeof window === 'undefined') return true;
    try {
        return window.localStorage.getItem(SYNC_ENABLED_KEY) !== 'false';
    } catch {
        return true;
    }
}

let driver: FoliaConfigDriverHooks | null = null;
let driverUnsub: (() => void) | null = null;
let onlineListenerInstalled = false;
let applyingRemote = false;
let debounceTimer: number | null = null;
let lastSyncedConfig: Record<string, unknown> = {};
let configOwnerGen = 0;
const snapListeners = new Set<() => void>();

function isConfigSessionStill(ownerKey: string, gen: number): boolean {
    return gen === configOwnerGen
        && normalizeOwnerKey(getActivePrivacyScope().ownerKey) === normalizeOwnerKey(ownerKey);
}

let snapshot: HaloConfigSyncSnapshot = {
    authenticated: false,
    isAdmin: false,
    syncEnabled: readSyncEnabled(),
    status: 'local',
    message: '设置保存在当前浏览器。',
    personalRevision: 0,
    hasPersonalCloud: false,
    siteStatus: 'idle',
    siteMessage: '用于游客和未保存个人配置的用户。',
    siteRevision: 0,
    siteHasPrevious: false,
    siteDefaults: {},
    siteDirty: false,
};

function updateSnapshot(patch: Partial<HaloConfigSyncSnapshot>): void {
    const next = { ...snapshot, ...patch };
    if (driver) {
        const curSite = sanitizeLocalFoliaConfig(driver.readCurrent(), true);
        next.siteDirty = !shallowConfigEqual(curSite, next.siteDefaults);
    }
    snapshot = next;
    snapListeners.forEach(fn => {
        try { fn(); } catch { /* isolate */ }
    });
}

function pendingDraftKey(ownerKey?: string): string {
    return getScopedLocalStorageKey(PENDING_DRAFT_KEY, ownerKey);
}

function readPendingDraft(ownerKey?: string): Record<string, unknown> | null {
    if (typeof window === 'undefined') return null;
    try {
        const raw = window.localStorage.getItem(pendingDraftKey(ownerKey));
        if (!raw) return null;
        const parsed = JSON.parse(raw) as unknown;
        return parsed && typeof parsed === 'object' ? sanitizeLocalFoliaConfig(parsed as Record<string, unknown>, false) : null;
    } catch {
        return null;
    }
}

function writePendingDraft(cfg: Record<string, unknown> | null, ownerKey?: string): void {
    if (typeof window === 'undefined') return;
    try {
        const key = pendingDraftKey(ownerKey);
        if (cfg) window.localStorage.setItem(key, JSON.stringify(cfg));
        else window.localStorage.removeItem(key);
    } catch {
        // ignore
    }
}

function cancelPendingDebounce(): void {
    if (debounceTimer !== null && typeof window !== 'undefined') {
        window.clearTimeout(debounceTimer);
        debounceTimer = null;
    }
}

function applyWithoutLoop(config: Record<string, unknown>): void {
    if (!driver || Object.keys(config).length === 0) return;
    applyingRemote = true;
    try {
        driver.apply(config);
    } finally {
        applyingRemote = false;
    }
}

export function getHaloConfigSyncSnapshot(): HaloConfigSyncSnapshot {
    return snapshot;
}

export function subscribeHaloConfigSync(fn: () => void): () => void {
    snapListeners.add(fn);
    return () => { snapListeners.delete(fn); };
}

export function useHaloConfigSync(): HaloConfigSyncSnapshot {
    return useSyncExternalStore(subscribeHaloConfigSync, getHaloConfigSyncSnapshot, getHaloConfigSyncSnapshot);
}

async function flushPersonalPush(forceOverwrite = false): Promise<void> {
    if (!driver || !snapshot.authenticated || !snapshot.syncEnabled) return;
    const ownerAtStart = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtStart = configOwnerGen;
    if (typeof navigator !== 'undefined' && navigator.onLine === false) {
        const cur = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
        writePendingDraft(cur, ownerAtStart);
        updateSnapshot({ status: 'offline', message: '离线状态，本机修改将在联网后自动同步。' });
        return;
    }
    const current = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
    if (!forceOverwrite && shallowConfigEqual(current, lastSyncedConfig) && !readPendingDraft(ownerAtStart)) {
        updateSnapshot({ status: 'saved', message: '已与云端同步。' });
        return;
    }
    updateSnapshot({ status: 'saving', message: '正在同步…' });
    try {
        let rev = snapshot.personalRevision;
        if (forceOverwrite) {
            const latest = await loadMyFoliaConfig(ownerAtStart);
            if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
            if (latest) rev = latest.revision;
        }
        const saved = await saveMyFoliaConfig(current, rev, ownerAtStart);
        if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
        const nextRev = typeof saved.revision === 'number' ? saved.revision : rev + 1;
        lastSyncedConfig = saved.config ? sanitizeLocalFoliaConfig(saved.config, false) : current;
        writePendingDraft(null, ownerAtStart);
        updateSnapshot({
            status: 'saved',
            message: '已与云端同步。',
            personalRevision: nextRev,
            hasPersonalCloud: nextRev > 0,
        });
    } catch (err) {
        if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
        writePendingDraft(current, ownerAtStart);
        if (err instanceof HaloApiError && err.status === 409) {
            updateSnapshot({
                status: 'conflict',
                message: '云端已有更新版本，本机修改已保留。请选择使用云端或覆盖云端。',
            });
        } else if (err instanceof HaloApiError && err.status === 401) {
            updateSnapshot({
                authenticated: false,
                status: 'local',
                message: '登录状态已失效，设置仅保存在当前浏览器。',
            });
        } else {
            updateSnapshot({
                status: 'error',
                message: '同步暂不可用，本机修改已保留。',
            });
        }
    }
}

function schedulePersonalPush(): void {
    if (!driver || !snapshot.authenticated || !snapshot.syncEnabled) {
        updateSnapshot({});
        return;
    }
    cancelPendingDebounce();
    const ownerAtSchedule = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtSchedule = configOwnerGen;
    const cur = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
    if (shallowConfigEqual(cur, lastSyncedConfig)) {
        updateSnapshot({});
        return;
    }
    writePendingDraft(cur, ownerAtSchedule);
    updateSnapshot({ status: 'pending', message: '已保存在本机，等待同步…' });
    if (typeof window !== 'undefined') {
        debounceTimer = window.setTimeout(() => {
            debounceTimer = null;
            if (!isConfigSessionStill(ownerAtSchedule, genAtSchedule)) return;
            void flushPersonalPush(false);
        }, 800);
    }
}

export async function initHaloConfigSyncDriver(hooks: FoliaConfigDriverHooks): Promise<{
    defaults: Record<string, unknown>;
    personal: { revision: number; config: Record<string, unknown> } | null;
}> {
    driverUnsub?.();
    driver = hooks;
    const genAtStart = ++configOwnerGen;

    const rt = getHaloRuntimeConfig();
    const ownerAtStart = normalizeOwnerKey(getActivePrivacyScope().ownerKey || rt.ownerKey);
    const syncEnabled = readSyncEnabled();
    updateSnapshot({
        authenticated: rt.authenticated,
        isAdmin: rt.isAdmin,
        syncEnabled,
        status: rt.authenticated && syncEnabled ? 'loading' : 'local',
        message: rt.authenticated && syncEnabled ? '正在读取配置…' : '设置保存在当前浏览器。',
        siteStatus: 'loading',
    });

    const siteRes = await loadFoliaSiteDefaultsWithMeta();
    if (!isConfigSessionStill(ownerAtStart, genAtStart)) {
        return { defaults: siteRes.config, personal: null };
    }
    const personalRes = rt.authenticated ? await loadMyFoliaConfig(ownerAtStart) : null;
    if (!isConfigSessionStill(ownerAtStart, genAtStart)) {
        return { defaults: siteRes.config, personal: null };
    }
    const isAuthed = rt.authenticated || personalRes !== null;

    if (Object.keys(siteRes.config).length > 0 && (!isAuthed || !syncEnabled || !personalRes || personalRes.revision === 0)) {
        applyWithoutLoop(siteRes.config);
    }

    const pending = readPendingDraft(ownerAtStart);
    if (isAuthed && syncEnabled && personalRes) {
        const merged = { ...siteRes.config, ...personalRes.config };
        if (pending) {
            applyWithoutLoop({ ...merged, ...pending });
            lastSyncedConfig = sanitizeLocalFoliaConfig(merged, false);
        } else {
            applyWithoutLoop(merged);
            lastSyncedConfig = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
        }
    }

    updateSnapshot({
        authenticated: isAuthed,
        isAdmin: rt.isAdmin,
        syncEnabled,
        personalRevision: personalRes?.revision ?? 0,
        hasPersonalCloud: (personalRes?.revision ?? 0) > 0,
        status: isAuthed && syncEnabled ? (pending ? 'pending' : 'saved') : 'local',
        message: !isAuthed
            ? '未登录 Halo，设置保存在当前浏览器。'
            : !syncEnabled
                ? '云同步已关闭，本机修改不会上传。'
                : pending
                    ? '检测到未上传的本机修改，正在重试…'
                    : (personalRes?.revision ?? 0) > 0
                        ? '已与云端同步。'
                        : '已继承站点默认设置，修改后将自动同步。',
        siteStatus: 'ready',
        siteMessage: siteRes.revision > 0
            ? `当前已发布第 ${siteRes.revision} 版站点默认（供游客与未保存个人配置的用户继承）。`
            : '尚未发布站点默认，游客将使用 Folia 内置默认。',
        siteRevision: siteRes.revision,
        siteHasPrevious: siteRes.hasPrevious,
        siteDefaults: siteRes.config,
    });

    driverUnsub = driver.subscribe(() => {
        if (applyingRemote) return;
        schedulePersonalPush();
    });

    if (typeof window !== 'undefined' && !onlineListenerInstalled) {
        onlineListenerInstalled = true;
        window.addEventListener('online', () => {
            const curOwner = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
            if (curOwner !== 'guest' && readPendingDraft(curOwner) && snapshot.authenticated && snapshot.syncEnabled) {
                void flushPersonalPush(false);
            }
        });
    }

    if (isAuthed && syncEnabled && pending) {
        void flushPersonalPush(false);
    }

    return { defaults: siteRes.config, personal: personalRes };
}

/**
 * Cancels any pending push timer from `prevOwner`, re-applies `siteDefaults` on logout to `guest`,
 * or hydrates the new logged-in owner's personal cloud config & owner-scoped pending draft.
 */
export async function handleHaloConfigSyncOwnerChange(nextOwnerKey: string): Promise<void> {
    cancelPendingDebounce();
    lastSyncedConfig = {};
    const genAtStart = ++configOwnerGen;
    const normalized = normalizeOwnerKey(nextOwnerKey);
    if (normalized === 'guest') {
        const defaults = Object.keys(snapshot.siteDefaults).length > 0
            ? snapshot.siteDefaults
            : (await loadFoliaSiteDefaultsWithMeta()).config;
        if (!isConfigSessionStill('guest', genAtStart)) return;
        if (Object.keys(defaults).length > 0) {
            applyWithoutLoop(defaults);
        }
        updateSnapshot({
            authenticated: false,
            isAdmin: false,
            personalRevision: 0,
            hasPersonalCloud: false,
            status: 'local',
            message: '未登录 Halo，设置保存在当前浏览器。',
            siteDefaults: defaults,
        });
        return;
    }

    if (!driver) {
        updateSnapshot({
            authenticated: true,
            personalRevision: 0,
            hasPersonalCloud: false,
            status: 'local',
        });
        return;
    }

    const syncEnabled = readSyncEnabled();
    updateSnapshot({
        authenticated: true,
        syncEnabled,
        personalRevision: 0,
        hasPersonalCloud: false,
        status: syncEnabled ? 'loading' : 'local',
        message: syncEnabled ? '正在切换账号配置…' : '云同步已关闭，本机修改不会上传。',
    });

    const [siteRes, personalRes] = await Promise.all([
        loadFoliaSiteDefaultsWithMeta(),
        loadMyFoliaConfig(normalized),
    ]);
    if (!isConfigSessionStill(normalized, genAtStart)) return;

    const isAuthed = personalRes !== null;
    const pending = readPendingDraft(normalized);
    if (Object.keys(siteRes.config).length > 0 && (!isAuthed || !syncEnabled || !personalRes || personalRes.revision === 0)) {
        applyWithoutLoop(siteRes.config);
    }
    if (isAuthed && syncEnabled && personalRes) {
        const merged = { ...siteRes.config, ...personalRes.config };
        if (pending) {
            applyWithoutLoop({ ...merged, ...pending });
            lastSyncedConfig = sanitizeLocalFoliaConfig(merged, false);
        } else {
            applyWithoutLoop(merged);
            lastSyncedConfig = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
        }
    }
    updateSnapshot({
        authenticated: isAuthed,
        syncEnabled,
        personalRevision: personalRes?.revision ?? 0,
        hasPersonalCloud: (personalRes?.revision ?? 0) > 0,
        status: isAuthed && syncEnabled ? (pending ? 'pending' : 'saved') : 'local',
        message: !isAuthed
            ? '未登录 Halo，设置保存在当前浏览器。'
            : !syncEnabled
                ? '云同步已关闭，本机修改不会上传。'
                : pending
                    ? '检测到未上传的本机修改，正在重试…'
                    : (personalRes?.revision ?? 0) > 0
                        ? '已与云端同步。'
                        : '已继承站点默认设置，修改后将自动同步。',
        siteRevision: siteRes.revision,
        siteHasPrevious: siteRes.hasPrevious,
        siteDefaults: siteRes.config,
    });
    if (isAuthed && syncEnabled && pending) {
        void flushPersonalPush(false);
    }
}

export function setHaloConfigSyncEnabled(enabled: boolean): void {
    try { window.localStorage.setItem(SYNC_ENABLED_KEY, String(enabled)); } catch { /* ignore */ }
    const ownerAtToggle = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    if (!enabled) {
        cancelPendingDebounce();
        writePendingDraft(null, ownerAtToggle);
        updateSnapshot({
            syncEnabled: false,
            status: 'local',
            message: '云同步已关闭，设置仅保存在当前浏览器。',
        });
        return;
    }
    updateSnapshot({ syncEnabled: true });
    void pullMyCloudConfig();
}

export async function pullMyCloudConfig(): Promise<void> {
    if (!driver || !snapshot.authenticated) return;
    const ownerAtStart = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtStart = configOwnerGen;
    updateSnapshot({ status: 'loading', message: '正在拉取云端配置…' });
    const [siteRes, personalRes] = await Promise.all([
        loadFoliaSiteDefaultsWithMeta(),
        loadMyFoliaConfig(ownerAtStart),
    ]);
    if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
    if (!personalRes) {
        updateSnapshot({ status: 'error', message: '读取云端配置失败。' });
        return;
    }
    writePendingDraft(null, ownerAtStart);
    const merged = { ...siteRes.config, ...personalRes.config };
    applyWithoutLoop(merged);
    lastSyncedConfig = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
    updateSnapshot({
        status: 'saved',
        message: '已应用云端最新配置。',
        personalRevision: personalRes.revision,
        hasPersonalCloud: personalRes.revision > 0,
        siteRevision: siteRes.revision,
        siteHasPrevious: siteRes.hasPrevious,
        siteDefaults: siteRes.config,
    });
}

export async function pushMyCloudConfigOverwrite(): Promise<void> {
    await flushPersonalPush(true);
}

export async function resetMyCloudConfig(): Promise<void> {
    if (!driver || !snapshot.authenticated) return;
    const ownerAtStart = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtStart = configOwnerGen;
    updateSnapshot({ status: 'saving', message: '正在清除个人云端配置…' });
    try {
        await clearMyFoliaConfig(ownerAtStart);
        if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
        writePendingDraft(null, ownerAtStart);
        const siteRes = await loadFoliaSiteDefaultsWithMeta();
        if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
        if (Object.keys(siteRes.config).length > 0) {
            applyWithoutLoop(siteRes.config);
        }
        lastSyncedConfig = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
        updateSnapshot({
            status: 'cleared',
            message: '已清除个人云端配置，当前已恢复继承站点默认。',
            personalRevision: 0,
            hasPersonalCloud: false,
            siteRevision: siteRes.revision,
            siteHasPrevious: siteRes.hasPrevious,
            siteDefaults: siteRes.config,
        });
    } catch {
        if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
        updateSnapshot({ status: 'error', message: '清除云端配置失败，请稍后重试。' });
    }
}

export async function publishCurrentAsSiteDefaults(): Promise<void> {
    if (!driver || !snapshot.isAdmin) return;
    const sitePayload = sanitizeLocalFoliaConfig(driver.readCurrent(), true);
    updateSnapshot({ siteStatus: 'saving', siteMessage: '正在发布站点默认…' });
    try {
        const res = await saveFoliaSiteDefaults(sitePayload, snapshot.siteRevision);
        const nextRev = typeof res.revision === 'number' ? res.revision : snapshot.siteRevision + 1;
        const savedCfg = res.config ? sanitizeLocalFoliaConfig(res.config, true) : sitePayload;
        updateSnapshot({
            siteStatus: 'saved',
            siteMessage: `已发布第 ${nextRev} 版站点默认，游客与新访客刷新后生效。`,
            siteRevision: nextRev,
            siteHasPrevious: res.hasPrevious === true,
            siteDefaults: savedCfg,
        });
    } catch (err) {
        if (err instanceof HaloApiError && err.status === 409) {
            const latest = await loadFoliaSiteDefaultsWithMeta();
            updateSnapshot({
                siteStatus: 'conflict',
                siteMessage: `站点默认已被其他管理员更新至第 ${latest.revision} 版，请确认后重试发布。`,
                siteRevision: latest.revision,
                siteHasPrevious: latest.hasPrevious,
                siteDefaults: latest.config,
            });
        } else {
            updateSnapshot({ siteStatus: 'error', siteMessage: '发布站点默认失败，请确认管理员权限。' });
        }
    }
}

export async function rollbackPreviousSiteDefaults(): Promise<void> {
    if (!driver || !snapshot.isAdmin) return;
    updateSnapshot({ siteStatus: 'saving', siteMessage: '正在恢复上一版站点默认…' });
    try {
        const res = await rollbackFoliaSiteDefaults();
        const nextRev = typeof res.revision === 'number' ? res.revision : snapshot.siteRevision + 1;
        const restored = res.config ? sanitizeLocalFoliaConfig(res.config, true) : {};
        applyWithoutLoop(restored);
        updateSnapshot({
            siteStatus: 'restored',
            siteMessage: `已恢复上一版站点默认（当前第 ${nextRev} 版）。`,
            siteRevision: nextRev,
            siteHasPrevious: res.hasPrevious === true,
            siteDefaults: restored,
        });
    } catch {
        updateSnapshot({ siteStatus: 'error', siteMessage: '恢复上一版失败（可能尚无历史版本）。' });
    }
}
