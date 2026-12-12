// AGPL-3.0 · The documents live in Folia storage. Only revision fences and work IDs belong here.
import { encodeOwnerKey } from './haloPrivacyScope';

export type NoteShard = 0 | 1 | 2 | 3;
export type LibraryWork = `playlist:${string}` | `notes:${NoteShard}` | 'order' | 'tags' | 'scratchpad' | 'all';

export class LibrarySyncError extends Error {}
export class LibraryConflict extends LibrarySyncError {
    constructor() {
        super('本机和站点都有修改，已分别保留。合并会保留双方条目和不同版本的评论，沿用本机顺序，可能恢复已删除的条目。');
    }
}

export function checkCount(label: string, count: number, limit: number): void {
    if (limit > 0 && count > limit) {
        throw new LibrarySyncError(`${label}共 ${count} 条，超过上限 ${limit} 条。请精简后重试，本机修改已保留。`);
    }
}

export function requestJson(body: unknown): string {
    const json = JSON.stringify(body);
    const bytes = new TextEncoder().encode(json).byteLength;
    if (bytes > 204_800) {
        throw new LibrarySyncError(`单次备份需 ${bytes} 字节，超过 200 KiB 上限。请拆分或精简后重试，本机修改已保留。`);
    }
    return json;
}

export function emptyRevisions() {
    return {
        generation: 0,
        hydrated: false,
        manifestRevision: 0,
        playlistRevisions: {} as Record<string, number>,
        scratchpadRevision: 0,
        notesRevisions: {} as Record<string, number>,
    };
}

type Revisions = ReturnType<typeof emptyRevisions>;
type StoredJournal = Revisions & {
    lastSyncedAt?: number;
    paused?: boolean;
    pending?: [LibraryWork, number][];
    tagKeys?: string[];
};

function batchToken(): number {
    const words = globalThis.crypto.getRandomValues(new Uint32Array(2));
    return (words[0]! & 0x1fffff) * 0x100000000 + words[1]!;
}

function storageError(): LibrarySyncError {
    return new LibrarySyncError('无法保存待同步记录，请释放浏览器存储空间后重试。');
}

export class LibraryJournal {
    private readonly key: string;
    private readonly prefix: string;
    // A batch token identifies the exact set of immutable edit keys observed by this instance.
    private readonly observed = new Map<LibraryWork, Set<string>>();
    private readonly unsaved = new Map<LibraryWork, string>();
    private readonly latestLocal = new Map<LibraryWork, string>();
    readonly pending = new Map<LibraryWork, number>();
    revisions = emptyRevisions();
    lastSyncedAt?: number;
    paused = false;
    tagKeys: string[] = [];

    constructor(readonly owner: string) {
        this.key = `halo_music_lib_revs_v1::${encodeOwnerKey(owner)}`;
        this.prefix = `${this.key}::work::`;
        this.refreshForSync();
    }

    // Re-read the last committed base after acquiring the account lock. Edits made by other
    // tabs persist independent work IDs and cannot replace this baseline.
    refreshForSync(): void {
        const raw = window.localStorage.getItem(this.key);
        const saved: StoredJournal = raw ? JSON.parse(raw) : emptyRevisions();
        // v1 accepted manifest revisions from individual PUTs. Re-read the manifest on upgrade.
        this.revisions = {
            generation: saved.generation ?? 0,
            hydrated: saved.hydrated && Array.isArray(saved.pending),
            manifestRevision: saved.manifestRevision ?? 0,
            playlistRevisions: saved.playlistRevisions ?? {},
            scratchpadRevision: saved.scratchpadRevision ?? 0,
            notesRevisions: saved.notesRevisions ?? {},
        };
        this.lastSyncedAt = Number.isSafeInteger(saved.lastSyncedAt) && (saved.lastSyncedAt ?? 0) > 0
            ? saved.lastSyncedAt : undefined;
        this.paused = saved.paused === true;
        this.tagKeys = saved.tagKeys ?? [];
        // Use the same keys in every tab during migration. Keep the original until save succeeds.
        for (const [work, token] of saved.pending ?? []) {
            this.unsaved.set(work, `${this.prefix}legacy:${token}:${work}`);
        }
        this.refreshPending();
    }

    hasOlderEdits(generation: number): boolean {
        for (const ids of this.observed.values()) {
            for (const id of ids) {
                const match = /^g(\d+):/.exec(id.slice(this.prefix.length));
                if (Number(match?.[1] ?? 0) !== generation) return true;
            }
        }
        return false;
    }

    private persistEdits(): void {
        const storage = window.localStorage;
        for (const [work, id] of this.unsaved) {
            storage.setItem(id, work);
            // Compact only our own earlier edit, after its replacement is durable.
            const previous = this.latestLocal.get(work);
            if (previous && previous !== id) {
                storage.removeItem(previous);
                this.observed.get(work)?.delete(previous);
            }
            this.latestLocal.set(work, id);
            this.unsaved.delete(work);
        }
    }

    refreshPending(): void {
        try {
            this.persistEdits();
            const storage = window.localStorage;
            const current = new Map<LibraryWork, Set<string>>();
            for (let i = 0; i < storage.length; i++) {
                const id = storage.key(i);
                if (!id?.startsWith(this.prefix)) continue;
                const work = storage.getItem(id) as LibraryWork | null;
                if (!work) continue;
                if (!current.has(work)) current.set(work, new Set());
                current.get(work)!.add(id);
            }
            for (const work of this.pending.keys()) {
                if (!current.has(work)) {
                    this.pending.delete(work);
                    this.observed.delete(work);
                    this.latestLocal.delete(work);
                }
            }
            for (const [work, ids] of current) {
                const old = this.observed.get(work);
                if (!old || old.size !== ids.size || [...ids].some(id => !old.has(id))) {
                    this.pending.set(work, batchToken());
                    this.observed.set(work, ids);
                }
            }
        } catch {
            throw storageError();
        }
    }

    save(): void {
        try {
            this.persistEdits();
            window.localStorage.setItem(this.key, JSON.stringify({
                ...this.revisions, lastSyncedAt: this.lastSyncedAt, paused: this.paused, pending: [], tagKeys: this.tagKeys,
            } satisfies StoredJournal));
        } catch {
            throw storageError();
        }
    }

    mark(work: LibraryWork[]): void {
        for (const key of new Set(work)) {
            const token = batchToken();
            const id = `${this.prefix}g${this.revisions.generation}:${token}-${batchToken()}`;
            const ids = this.observed.get(key) ?? new Set<string>();
            const failed = this.unsaved.get(key);
            if (failed) ids.delete(failed);
            ids.add(id);
            this.observed.set(key, ids);
            this.unsaved.set(key, id);
            this.pending.set(key, token);
        }
        try {
            this.persistEdits();
            if (window.localStorage.getItem(this.key) === null) this.save();
        } catch {
            throw storageError();
        }
    }

    acknowledge(batch: ReadonlyMap<LibraryWork, number>, ...keys: LibraryWork[]): void {
        // Persist the base first. A crash can replay a write, but cannot lose an edit.
        this.save();
        try {
            for (const key of keys) {
                if (!batch.has(key) || batch.get(key) !== this.pending.get(key)) continue;
                for (const id of this.observed.get(key) ?? []) window.localStorage.removeItem(id);
                this.observed.delete(key);
                this.latestLocal.delete(key);
                this.pending.delete(key);
            }
        } catch {
            throw storageError();
        }
    }

    get hasBackup(): boolean {
        const r = this.revisions;
        return r.manifestRevision > 0 || r.scratchpadRevision > 0
            || Object.keys(r.playlistRevisions).length > 0 || Object.values(r.notesRevisions).some(n => n > 0);
    }
}
