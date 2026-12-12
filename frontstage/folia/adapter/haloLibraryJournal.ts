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
        hydrated: false,
        manifestRevision: 0,
        playlistRevisions: {} as Record<string, number>,
        scratchpadRevision: 0,
        notesRevisions: {} as Record<string, number>,
    };
}

type Revisions = ReturnType<typeof emptyRevisions>;
type StoredJournal = Revisions & {
    paused?: boolean;
    pending?: [LibraryWork, number][];
    tagKeys?: string[];
};

export class LibraryJournal {
    private readonly key: string;
    private sequence = 0;
    readonly pending = new Map<LibraryWork, number>();
    revisions = emptyRevisions();
    paused = false;
    tagKeys: string[] = [];

    constructor(readonly owner: string) {
        this.key = `halo_music_lib_revs_v1::${encodeOwnerKey(owner)}`;
        const raw = window.localStorage.getItem(this.key);
        if (!raw) return;
        const saved: StoredJournal = JSON.parse(raw);
        // v1 accepted manifest revisions from individual PUTs. Re-read the manifest on upgrade.
        this.revisions = {
            hydrated: saved.hydrated && Array.isArray(saved.pending),
            manifestRevision: saved.manifestRevision ?? 0,
            playlistRevisions: saved.playlistRevisions ?? {},
            scratchpadRevision: saved.scratchpadRevision ?? 0,
            notesRevisions: saved.notesRevisions ?? {},
        };
        this.paused = saved.paused === true;
        this.tagKeys = saved.tagKeys ?? [];
        for (const [key, token] of saved.pending ?? []) {
            this.pending.set(key, token);
            this.sequence = Math.max(this.sequence, token);
        }
    }

    // Persist the new base and the acknowledgement together. Never remove the work before I/O.
    save(): void {
        try {
            window.localStorage.setItem(this.key, JSON.stringify({
                ...this.revisions, paused: this.paused, pending: [...this.pending], tagKeys: this.tagKeys,
            } satisfies StoredJournal));
        } catch {
            throw new LibrarySyncError('无法保存待同步记录，请释放浏览器存储空间后重试。');
        }
    }

    mark(work: LibraryWork[]): void {
        for (const key of work) this.pending.set(key, ++this.sequence);
        this.save();
    }

    acknowledge(batch: ReadonlyMap<LibraryWork, number>, ...keys: LibraryWork[]): void {
        for (const key of keys) {
            if (batch.get(key) === this.pending.get(key)) this.pending.delete(key);
        }
        this.save();
    }

    get hasBackup(): boolean {
        const r = this.revisions;
        return r.manifestRevision > 0 || r.scratchpadRevision > 0
            || Object.keys(r.playlistRevisions).length > 0 || Object.values(r.notesRevisions).some(n => n > 0);
    }
}
