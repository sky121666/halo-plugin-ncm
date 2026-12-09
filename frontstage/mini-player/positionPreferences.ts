// MIT · Local persistent corner/coordinate preferences for <ncm-mini-player>

import { applyEdits, readEdits, type Layout, type Point, type PositionEdits, type Positions } from './placement.js';

const POS_PREF_KEY = 'halo_music_mini_positions_v1';
const LEGACY_POS_KEY = 'halo_music_mini_pos_v1';

export function parsePositionSpec(raw?: string | null): Point | undefined {
    if (!raw) return undefined;
    const val = raw.trim().toLowerCase();
    if (!val || val === 'bottom-right') return undefined;
    if (val === 'bottom-left') return {x: 0, y: 1};
    if (val === 'top-right') return {x: 1, y: 0};
    if (val === 'top-left') return {x: 0, y: 0};
    const parts = val.split(',');
    if (parts.length !== 2) return undefined;
    const x = Number(parts[0]);
    const y = Number(parts[1]);
    if (Number.isFinite(x) && Number.isFinite(y) && x >= 0 && x <= 1 && y >= 0 && y <= 1) {
        return {x, y};
    }
    return undefined;
}

function readStoredEdits(): PositionEdits {
    if (typeof window === 'undefined') return {};
    try {
        const raw = window.localStorage.getItem(POS_PREF_KEY);
        if (raw) return readEdits(JSON.parse(raw));
        const legacy = window.localStorage.getItem(LEGACY_POS_KEY);
        if (legacy) {
            const p = parsePositionSpec(legacy);
            if (p) return {wide: p};
        }
    } catch {
        // ignore storage restrictions
    }
    return {};
}

function writeStoredEdits(edits: PositionEdits): void {
    if (typeof window === 'undefined') return;
    try {
        window.localStorage.setItem(POS_PREF_KEY, JSON.stringify(edits));
    } catch {
        // ignore storage quota errors
    }
}

export class PositionPreferences {
    private edits: PositionEdits = readStoredEdits();

    constructor(private readonly defaults: Positions, private readonly changed: () => void) {}

    position(layout: Layout): Point | undefined {
        return applyEdits(this.defaults, this.edits)[layout];
    }

    set(layout: Layout, point: Point | null): void {
        this.edits = {...this.edits, [layout]: point};
        writeStoredEdits(this.edits);
        this.changed();
    }

    async refresh(_force = false, _signal?: AbortSignal): Promise<void> {
        const latest = readStoredEdits();
        if (JSON.stringify(latest) !== JSON.stringify(this.edits)) {
            this.edits = latest;
            this.changed();
        }
    }
}
