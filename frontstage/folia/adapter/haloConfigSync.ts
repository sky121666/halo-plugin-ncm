// AGPL-3.0 · Typed whitelist client config sync with optimistic concurrency (expectedRevision)

import policy from './foliaConfigPolicy.json';
import { getHaloRuntimeConfig, haloFetchJson } from './haloApi';

export interface HaloConfigResponse {
    client: string;
    schemaVersion: number;
    revision?: number;
    config: Record<string, unknown>;
    ignoredKeys?: string[];
}

export function sanitizeLocalFoliaConfig(input: Record<string, unknown>): Record<string, unknown> {
    const out: Record<string, unknown> = {};
    const fields = policy.fields as Record<string, { type: string; values?: string[]; min?: number; max?: number }>;
    for (const [key, spec] of Object.entries(fields)) {
        if (!(key in input)) continue;
        const val = input[key];
        if (spec.type === 'enum' && typeof val === 'string' && Array.isArray(spec.values) && spec.values.includes(val)) {
            out[key] = val;
        } else if (spec.type === 'number' && typeof val === 'number' && Number.isFinite(val)) {
            const min = typeof spec.min === 'number' ? spec.min : -Infinity;
            const max = typeof spec.max === 'number' ? spec.max : Infinity;
            if (val >= min && val <= max) out[key] = val;
        }
    }
    return out;
}

export async function loadFoliaSiteDefaults(): Promise<Record<string, unknown>> {
    const cfg = getHaloRuntimeConfig();
    try {
        const res = await haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/config-defaults?client=folia`);
        return res && res.config && typeof res.config === 'object' ? sanitizeLocalFoliaConfig(res.config) : {};
    } catch {
        return {};
    }
}

export async function loadMyFoliaConfig(): Promise<{ revision: number; config: Record<string, unknown> } | null> {
    const cfg = getHaloRuntimeConfig();
    try {
        const res = await haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/my-configs/folia`);
        return {
            revision: typeof res.revision === 'number' ? res.revision : 0,
            config: res.config && typeof res.config === 'object' ? sanitizeLocalFoliaConfig(res.config) : {},
        };
    } catch {
        return null;
    }
}

export async function saveMyFoliaConfig(
    config: Record<string, unknown>,
    expectedRevision: number,
): Promise<HaloConfigResponse> {
    const cfg = getHaloRuntimeConfig();
    const cleaned = sanitizeLocalFoliaConfig(config);
    return haloFetchJson<HaloConfigResponse>(`${cfg.publicApiBase}/my-configs/folia`, {
        method: 'PUT',
        body: JSON.stringify({
            schemaVersion: policy.schemaVersion,
            expectedRevision,
            config: cleaned,
        }),
    });
}
