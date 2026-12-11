// AGPL-3.0 · Narrow Folia Explore requests for the fixed Halo music catalogs

import type { UnifiedSong } from '../types';
import { haloTrackRef } from './haloProviderResources';
import { getHaloSourcePolicy } from './haloSourcePolicy';
import { encodeResourceRef } from './resourceRef';

const MAX_SEEDS = 3;
let browserInstance: string | undefined;

export function haloExploreHeaders(
    providerId: string, authenticated: boolean, readPersonal: boolean, cursor?: string, listened?: UnifiedSong[],
): Record<string, string> | undefined {
    const policy = getHaloSourcePolicy(providerId)?.explore;
    if (!policy) return undefined;
    browserInstance ??= Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join('');
    const headers: Record<string, string> = {
        'X-Music-Explore-Session': `${authenticated ? 'member' : 'guest'}.${browserInstance}`,
    };
    if (cursor || !listened || (policy.personalSeedsOnly && !readPersonal)) return headers;

    const seeds = new Set<string>();
    for (const song of listened) {
        const source = song.sourceRef;
        if (source?.kind !== 'online' || source.providerId !== providerId || source.variant
            || song.isLocal || song.isNavidrome || song.isVideo || song.sourceType === 'cloud' || song.itemKind === 'cloud'
            || song.t === 1 || song.t === 2) continue;
        try {
            const ref = haloTrackRef(providerId, song, null);
            if (ref.kind === 'TRACK' && ref.serverId === null && policy.seedId.test(ref.itemId)) {
                seeds.add(encodeResourceRef(ref));
            }
        } catch {
            // Obsolete or mismatched local references do not contribute a seed.
        }
        if (seeds.size === MAX_SEEDS) break;
    }
    if (seeds.size > 0) headers['X-Music-Explore-Seeds'] = [...seeds].join(',');
    return headers;
}
