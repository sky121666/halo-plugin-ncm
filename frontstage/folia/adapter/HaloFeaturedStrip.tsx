// AGPL-3.0 · Compact site featured playlists strip displayed on /music home (#6)

import React, { useEffect, useState } from 'react';
import { Disc3, Sparkles } from 'lucide-react';
import type { OnlineGridViewCollectionDescriptor } from '../library/core/collection/collection.contract';
import { fetchHaloFeatured, hasHaloRuntimeConfig, type HaloFeaturedPlaylistDto } from './haloApi';
import { buildOnlineCollectionDescriptor, rememberHaloPlayedPlaylist } from './haloDirectAndSession';
import { decodeResourceRef } from './resourceRef';

interface HaloFeaturedStripProps {
    onOpenCollection?: (collection: OnlineGridViewCollectionDescriptor) => void;
    isDaylight?: boolean;
}

export const HaloFeaturedStrip: React.FC<HaloFeaturedStripProps> = ({ onOpenCollection, isDaylight = false }) => {
    const [items, setItems] = useState<HaloFeaturedPlaylistDto[]>([]);

    useEffect(() => {
        if (!hasHaloRuntimeConfig()) return;
        let disposed = false;
        void fetchHaloFeatured()
            .then(list => {
                if (!disposed) {
                    setItems(list.filter(x => Boolean(x.encodedRef)).slice(0, 12));
                }
            })
            .catch(() => undefined);
        return () => { disposed = true; };
    }, []);

    if (items.length === 0 || !onOpenCollection) return null;

    const handleOpen = (item: HaloFeaturedPlaylistDto) => {
        if (!item.encodedRef) return;
        try {
            const ref = decodeResourceRef(item.encodedRef);
            rememberHaloPlayedPlaylist(item.encodedRef, false);
            onOpenCollection(buildOnlineCollectionDescriptor(ref, {
                title: item.title,
                coverUrl: item.coverUrl,
                description: item.description,
                trackCount: item.trackCount,
                encodedRef: item.encodedRef,
            }));
        } catch {
            // ignore malformed ref
        }
    };

    const cardTone = isDaylight
        ? 'bg-black/[0.04] hover:bg-black/[0.08] text-zinc-900 border-black/[0.08]'
        : 'bg-white/[0.06] hover:bg-white/[0.12] text-zinc-100 border-white/[0.1]';

    return (
        <section
            aria-label="站点精选歌单"
            data-halo-featured-strip
            className="mx-auto w-full max-w-[1440px] px-6 pt-1 pb-2"
        >
            <div className="mb-1.5 flex items-center gap-1.5 text-[11px] font-medium tracking-wide opacity-60">
                <Sparkles size={12} aria-hidden="true" />
                <span>站长精选</span>
            </div>
            <div className="flex items-center gap-2.5 overflow-x-auto pb-1 [scrollbar-width:none] [&::-webkit-scrollbar]:hidden">
                {items.map(item => (
                    <button
                        key={item.encodedRef}
                        type="button"
                        onClick={() => handleOpen(item)}
                        className={`group inline-flex shrink-0 items-center gap-2.5 rounded-full border py-1 pl-1 pr-3.5 text-left transition-colors ${cardTone}`}
                    >
                        {item.coverUrl ? (
                            <img
                                src={item.coverUrl}
                                alt=""
                                loading="lazy"
                                className="h-7 w-7 shrink-0 rounded-full object-cover"
                            />
                        ) : (
                            <span className="grid h-7 w-7 shrink-0 place-items-center rounded-full bg-white/10">
                                <Disc3 size={14} aria-hidden="true" />
                            </span>
                        )}
                        <span className="max-w-[160px] truncate text-xs font-medium">
                            {item.title || '精选歌单'}
                        </span>
                        {typeof item.trackCount === 'number' && item.trackCount > 0 && (
                            <span className="text-[10px] tabular-nums opacity-55">
                                {item.trackCount}
                            </span>
                        )}
                    </button>
                ))}
            </div>
        </section>
    );
};

export default HaloFeaturedStrip;
