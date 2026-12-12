// @vitest-environment jsdom
// AGPL-3.0
import { afterEach, expect, it, vi } from 'vitest';
import { LibraryJournal, LibrarySyncError } from '../../../src/halo/haloLibraryJournal';

const owner = 'alice::1';
const baseKey = `halo_music_lib_revs_v1::${encodeURIComponent(owner)}`;
const openJournal = () => new LibraryJournal(owner);
const storage = window.localStorage;
const x = 'playlist:x';
const y = 'playlist:y';

afterEach(() => {
    vi.restoreAllMocks();
    localStorage.clear();
});

it('recovers both edits after two already-open pages close before upload', () => {
    const a = openJournal();
    const b = openJournal();
    a.mark([x]);
    b.mark([y]);
    a.save();
    const reopened = openJournal();
    expect(new Set(reopened.pending.keys())).toEqual(new Set([x, y]));
    const batch = new Map(reopened.pending);
    reopened.acknowledge(batch, x);
    expect([...openJournal().pending.keys()]).toEqual([y]);
    reopened.acknowledge(batch, y);
    b.save();
    expect(openJournal().pending.size).toBe(0);
});

it('a late acknowledgement only removes the observed edits, even during removal', () => {
    const a = openJournal();
    const b = openJournal();
    a.mark([x]);
    const old = new Map(a.pending);
    const remove = storage.removeItem.bind(storage);
    vi.spyOn(storage, 'removeItem').mockImplementationOnce(key => {
        b.mark([x]);
        remove(key);
    });
    a.acknowledge(old, x);
    expect(openJournal().pending.has(x)).toBe(true);
    a.refreshPending();
    a.acknowledge(old, x);
    expect(a.pending.has(x)).toBe(true);
    a.acknowledge(new Map(a.pending), x);
    b.refreshPending();
    expect(b.pending.size).toBe(0);
});

it('refresh invalidates only changed batches and can acknowledge multiple writers together', () => {
    const a = openJournal();
    const b = openJournal();
    a.mark([x, y]);
    const old = new Map(a.pending);
    b.mark([x, 'notes:2']);
    a.refreshPending();
    a.acknowledge(old, x, y, 'notes:2');
    expect(new Set(a.pending.keys())).toEqual(new Set([x, 'notes:2']));
    const current = new Map(a.pending);
    a.mark(['notes:2']);
    a.acknowledge(current, x, 'notes:2');
    expect([...openJournal().pending.keys()]).toEqual(['notes:2']);
});

it('retains private work on logout and restores only the matching account on login', () => {
    const a = openJournal();
    a.revisions.generation = 7;
    a.mark([x]);
    expect(new LibraryJournal('guest').pending.size).toBe(0);
    const b = new LibraryJournal('alice');
    b.mark([x, y]);
    b.acknowledge(new Map(b.pending), x);
    expect(b.revisions.generation).toBe(0);
    const restored = openJournal();
    expect([...restored.pending.keys()]).toEqual([x]);
    expect(restored.revisions.generation).toBe(7);
    expect(restored.hasBackup).toBe(false);
});

it('upgrades shared legacy work once and defaults missing generations to zero', () => {
    localStorage.setItem(baseKey, JSON.stringify({ hydrated: true, manifestRevision: 3 }));
    expect(openJournal().revisions.hydrated).toBe(false);
    localStorage.setItem(baseKey, JSON.stringify({
        hydrated: true, manifestRevision: 4, paused: true, pending: [[x, 1]], tagKeys: ['tag'],
    }));
    const a = openJournal();
    const b = openJournal();
    expect(a.revisions).toMatchObject({ generation: 0, hydrated: true, manifestRevision: 4 });
    expect(a.hasBackup).toBe(true);
    expect(a.paused).toBe(true);
    expect(a.tagKeys).toEqual(['tag']);
    b.mark([y]);
    a.acknowledge(new Map(a.pending), x);
    b.save();
    expect([...openJournal().pending.keys()]).toEqual([y]);
});

it('retries failed writes and never removes work when persisting the base fails', () => {
    const a = openJournal();
    const fail = () => { throw new Error('quota'); };
    const write = vi.spyOn(storage, 'setItem').mockImplementationOnce(fail);
    expect(() => a.mark([x])).toThrow(LibrarySyncError);
    expect(a.pending.has(x)).toBe(true);
    a.save();
    write.mockImplementationOnce(fail);
    expect(() => a.acknowledge(new Map(a.pending), x)).toThrow(LibrarySyncError);
    expect(openJournal().pending.has(x)).toBe(true);
});

it('does not let a late edit in an old tab replace a newer base, and identifies its generation', () => {
    const old = openJournal();
    const current = openJournal();
    current.revisions.generation = 2;
    current.revisions.manifestRevision = 12;
    current.save();
    old.mark([x]);
    const reopened = openJournal();
    expect(reopened.revisions).toMatchObject({ generation: 2, manifestRevision: 12 });
    expect(reopened.hasOlderEdits(2)).toBe(true);
    old.refreshForSync();
    expect(old.revisions.manifestRevision).toBe(12);
    old.acknowledge(new Map(old.pending), x);
    current.refreshPending();
    expect(current.hasOlderEdits(2)).toBe(false);
});
