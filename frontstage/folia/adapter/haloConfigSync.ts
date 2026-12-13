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

export async function rollbackFoliaSiteDefaults(expectedRevision: number): Promise<HaloConfigResponse> {
    const cfg = getHaloRuntimeConfig();
    return haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/config-defaults/folia/rollback`, {
        method: 'POST',
        headers: { 'X-Music-Expected-Revision': String(expectedRevision) },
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
        if (typeof res.revision !== 'number' || !Number.isSafeInteger(res.revision) || res.revision < 0) return null;
        return {
            revision: res.revision,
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

export async function clearMyFoliaConfig(expectedRevision: number, expectedOwner?: string): Promise<void> {
    const cfg = getHaloRuntimeConfig();
    await haloFetchJson<{ cleared: boolean }>(`${cfg.publicApiBase}/my-configs/folia`, {
        method: 'DELETE',
        headers: {
            ...configOwnerHeaders(expectedOwner),
            'X-Music-Expected-Revision': String(expectedRevision),
        },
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
let lastSyncedConfig: Record<string, unknown> | undefined;
// A failed initial GET is not evidence that the server has no personal settings (revision 0).
let personalReadRequired = false;
let configOwnerGen = 0;
let pushingGeneration: number | undefined;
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

// A draft that survived a reload must not silently adopt the latest server revision.
function draftRevision(owner?: string): number | null {
    try {
        const draft = JSON.parse(window.localStorage.getItem(pendingDraftKey(owner)) ?? 'null');
        return Number.isSafeInteger(draft?.baseRevision) && draft.baseRevision >= 0 ? draft.baseRevision : null;
    } catch { return null; }
}

function writePendingDraft(cfg: Record<string, unknown> | null, ownerKey?: string,
    baseRevision: number | null = personalReadRequired ? draftRevision(ownerKey) : snapshot.personalRevision): void {
    if (typeof window === 'undefined') return;
    try {
        const key = pendingDraftKey(ownerKey);
        if (cfg) window.localStorage.setItem(key, JSON.stringify({ ...cfg, baseRevision }));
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

const CONFLICT_HINT = '请确认保留本机还是云端设置。';

async function showPersonalConflict(owner: string, generation: number) {
    const latest = await loadMyFoliaConfig(owner);
    if (!isConfigSessionStill(owner, generation)) return;
    updateSnapshot(latest ? {
        status: 'conflict', message: CONFLICT_HINT,
        personalRevision: latest.revision, hasPersonalCloud: latest.revision > 0,
    } : { status: 'error', message: '无法核对云端版本，本机修改已保留。' });
}

async function flushPersonalPush(forceOverwrite = false): Promise<void> {
    if (!driver || !snapshot.authenticated || !snapshot.syncEnabled || pushingGeneration === configOwnerGen) return;
    if (snapshot.status === 'loading' || (!forceOverwrite && snapshot.status === 'conflict')) return;
    const ownerAtStart = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtStart = configOwnerGen;
    if (typeof navigator !== 'undefined' && navigator.onLine === false) {
        const cur = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
        writePendingDraft(cur, ownerAtStart);
        updateSnapshot({ status: 'offline', message: '离线状态，本机修改将在联网后自动同步。' });
        return;
    }
    if (personalReadRequired) {
        // Recheck before the first write after an offline restart. The owner, switch or
        // draft can change while the GET is in flight. Never rebase a draft on that GET.
        const base = draftRevision(ownerAtStart);
        updateSnapshot({ status: 'loading', message: '正在核对云端版本…' });
        const latest = await loadMyFoliaConfig(ownerAtStart);
        if (!isConfigSessionStill(ownerAtStart, genAtStart) || !snapshot.syncEnabled) return;
        if (!latest) {
            updateSnapshot({ status: 'error', message: '无法核对云端版本，本机修改已保留。' });
            return;
        }
        personalReadRequired = false;
        const version = { personalRevision: latest.revision, hasPersonalCloud: latest.revision > 0 };
        if (base !== latest.revision || draftRevision(ownerAtStart) !== base) {
            updateSnapshot({ ...version, status: 'conflict', message: CONFLICT_HINT });
            return;
        }
        updateSnapshot(version);
    }
    const current = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
    if (!forceOverwrite && lastSyncedConfig && shallowConfigEqual(current, lastSyncedConfig) && !readPendingDraft(ownerAtStart)) {
        updateSnapshot({ status: 'saved', message: '已与云端同步。' });
        return;
    }
    pushingGeneration = genAtStart;
    updateSnapshot({ status: 'saving', message: '正在同步…' });
    try {
        const rev = snapshot.personalRevision;
        const saved = await saveMyFoliaConfig(current, rev, ownerAtStart);
        if (!isConfigSessionStill(ownerAtStart, genAtStart) || !snapshot.syncEnabled) return;
        const nextRev = typeof saved.revision === 'number' ? saved.revision : rev + 1;
        lastSyncedConfig = saved.config ? sanitizeLocalFoliaConfig(saved.config, false) : current;
        // Only this PUT was acknowledged. Rebase any later change, including a return to
        // the previous volume, on the revision actually returned by this request.
        const latest = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
        const pending = !shallowConfigEqual(latest, current) && !shallowConfigEqual(latest, lastSyncedConfig);
        writePendingDraft(pending ? latest : null, ownerAtStart, nextRev);
        updateSnapshot({
            status: pending ? 'pending' : 'saved',
            message: pending ? '已保存在本机，等待同步…' : '已与云端同步。',
            personalRevision: nextRev,
            hasPersonalCloud: nextRev > 0,
        });
        if (pending) debouncePersonalPush(ownerAtStart, genAtStart);
    } catch (err) {
        if (!isConfigSessionStill(ownerAtStart, genAtStart) || !snapshot.syncEnabled) return;
        // A lost response may hide a committed PUT. Even a return to the old value is
        // an edit until we have a confirmed base again.
        lastSyncedConfig = undefined;
        writePendingDraft(sanitizeLocalFoliaConfig(driver.readCurrent(), false), ownerAtStart);
        if (err instanceof HaloApiError && err.status === 409) {
            await showPersonalConflict(ownerAtStart, genAtStart);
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
    } finally {
        if (pushingGeneration === genAtStart) pushingGeneration = undefined;
    }
}

function schedulePersonalPush(): void {
    if (!driver || !snapshot.authenticated) {
        updateSnapshot({});
        return;
    }
    cancelPendingDebounce();
    const ownerAtSchedule = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtSchedule = configOwnerGen;
    const cur = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
    if (!snapshot.syncEnabled || snapshot.status === 'loading') {
        // A local-only edit has no approved upload revision, even after a reload.
        const reverted = lastSyncedConfig && shallowConfigEqual(cur, lastSyncedConfig);
        writePendingDraft(reverted ? null : cur, ownerAtSchedule, null);
        updateSnapshot({});
        return;
    }
    if (snapshot.status === 'conflict') {
        writePendingDraft(cur, ownerAtSchedule, null);
        updateSnapshot({});
        return;
    }
    if (pushingGeneration === genAtSchedule) {
        // Persist immediately, but do not start a second PUT against the same revision.
        writePendingDraft(cur, ownerAtSchedule);
        updateSnapshot({});
        return;
    }
    if (lastSyncedConfig && shallowConfigEqual(cur, lastSyncedConfig)) {
        if (snapshot.status === 'pending' || snapshot.status === 'offline') {
            writePendingDraft(null, ownerAtSchedule);
            updateSnapshot({ status: 'saved', message: '已与云端同步。' });
        } else updateSnapshot({});
        return;
    }
    writePendingDraft(cur, ownerAtSchedule);
    updateSnapshot({ status: 'pending', message: '已保存在本机，等待同步…' });
    debouncePersonalPush(ownerAtSchedule, genAtSchedule);
}

function debouncePersonalPush(ownerAtSchedule: string, genAtSchedule: number): void {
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
    cancelPendingDebounce();
    driverUnsub?.();
    driver = hooks;
    lastSyncedConfig = undefined;
    personalReadRequired = false;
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
    if (isAuthed && pending && (!syncEnabled || !personalRes)) applyWithoutLoop(pending);
    personalReadRequired = isAuthed && !personalRes;
    const stale = pending && (personalRes ? draftRevision(ownerAtStart) !== personalRes.revision : draftRevision(ownerAtStart) === null);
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
        status: isAuthed && syncEnabled ? (stale ? 'conflict' : !personalRes ? 'error' : pending ? 'pending' : 'saved') : 'local',
        message: !isAuthed
            ? '未登录 Halo，设置保存在当前浏览器。'
            : !syncEnabled
                ? '云同步已关闭，本机修改不会上传。'
                : !personalRes ? '无法读取云端配置，本机修改已保留。'
                : stale ? CONFLICT_HINT : pending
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

    if (isAuthed && syncEnabled && personalRes && pending && !stale) {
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
    lastSyncedConfig = undefined;
    personalReadRequired = false;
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
    const stale = pending && draftRevision(normalized) !== personalRes?.revision;
    if (Object.keys(siteRes.config).length > 0 && (!isAuthed || !syncEnabled || !personalRes || personalRes.revision === 0)) {
        applyWithoutLoop(siteRes.config);
    }
    if (isAuthed && pending && (!syncEnabled || !personalRes)) applyWithoutLoop(pending);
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
        status: isAuthed && syncEnabled ? (stale ? 'conflict' : !personalRes ? 'error' : pending ? 'pending' : 'saved') : 'local',
        message: !isAuthed
            ? '未登录 Halo，设置保存在当前浏览器。'
            : !syncEnabled
                ? '云同步已关闭，本机修改不会上传。'
                : !personalRes ? '无法读取云端配置，本机修改已保留。'
                : stale ? CONFLICT_HINT : pending
                    ? '检测到未上传的本机修改，正在重试…'
                    : (personalRes?.revision ?? 0) > 0
                        ? '已与云端同步。'
                        : '已继承站点默认设置，修改后将自动同步。',
        siteRevision: siteRes.revision,
        siteHasPrevious: siteRes.hasPrevious,
        siteDefaults: siteRes.config,
    });
    if (isAuthed && syncEnabled && personalRes && pending && !stale) {
        void flushPersonalPush(false);
    }
}

export function setHaloConfigSyncEnabled(enabled: boolean): void {
    if (enabled === snapshot.syncEnabled) return;
    try { window.localStorage.setItem(SYNC_ENABLED_KEY, String(enabled)); } catch { /* ignore */ }
    const ownerAtToggle = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    ++configOwnerGen;
    if (!enabled) {
        cancelPendingDebounce();
        const pending = readPendingDraft(ownerAtToggle);
        if (pending) writePendingDraft(pending, ownerAtToggle, null);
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

export async function pullMyCloudConfig(expectedRevision?: number): Promise<void> {
    if (!driver || !snapshot.authenticated) return;
    const ownerAtStart = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtStart = configOwnerGen;
    const before = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
    const localEdit = expectedRevision === undefined && Boolean(
        readPendingDraft(ownerAtStart) || (lastSyncedConfig && !shallowConfigEqual(lastSyncedConfig, before)),
    );
    cancelPendingDebounce();
    updateSnapshot({ status: 'loading', message: '正在拉取云端配置…' });
    const [siteRes, personalRes] = await Promise.all([
        loadFoliaSiteDefaultsWithMeta(),
        loadMyFoliaConfig(ownerAtStart),
    ]);
    if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
    const current = sanitizeLocalFoliaConfig(driver.readCurrent(), false);
    const changed = !shallowConfigEqual(before, current);
    if (changed || localEdit) writePendingDraft(current, ownerAtStart, null);
    if (!personalRes) {
        if (changed || localEdit) {
            updateSnapshot({ status: 'conflict', message: '无法核对云端版本，本机修改已保留。' });
            return;
        }
        updateSnapshot({ status: 'error', message: '读取云端配置失败。' });
        return;
    }
    personalReadRequired = false;
    if (changed || localEdit || (expectedRevision !== undefined && expectedRevision !== personalRes.revision)) {
        updateSnapshot({ status: 'conflict', message: CONFLICT_HINT,
            personalRevision: personalRes.revision, hasPersonalCloud: personalRes.revision > 0 });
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
    cancelPendingDebounce();
    await flushPersonalPush(true);
}

export async function resetMyCloudConfig(expectedRevision = snapshot.personalRevision): Promise<void> {
    if (!driver || !snapshot.authenticated) return;
    const ownerAtStart = normalizeOwnerKey(getActivePrivacyScope().ownerKey);
    const genAtStart = configOwnerGen;
    cancelPendingDebounce();
    updateSnapshot({ status: 'saving', message: '正在清除个人云端配置…' });
    try {
        await clearMyFoliaConfig(expectedRevision, ownerAtStart);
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
    } catch (err) {
        if (!isConfigSessionStill(ownerAtStart, genAtStart)) return;
        if (err instanceof HaloApiError && err.status === 409) {
            writePendingDraft(sanitizeLocalFoliaConfig(driver.readCurrent(), false), ownerAtStart);
            await showPersonalConflict(ownerAtStart, genAtStart);
        } else {
            updateSnapshot({ status: 'error', message: '清除云端配置失败，本机修改已保留。' });
        }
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
        const res = await rollbackFoliaSiteDefaults(snapshot.siteRevision);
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
    } catch (err) {
        if (err instanceof HaloApiError && err.status === 409) {
            const latest = await loadFoliaSiteDefaultsWithMeta();
            updateSnapshot({
                siteStatus: 'conflict', siteMessage: '站点默认已更新，请重新确认。',
                siteRevision: latest.revision, siteHasPrevious: latest.hasPrevious, siteDefaults: latest.config,
            });
        } else updateSnapshot({ siteStatus: 'error', siteMessage: '恢复失败，请稍后重试。' });
    }
}
