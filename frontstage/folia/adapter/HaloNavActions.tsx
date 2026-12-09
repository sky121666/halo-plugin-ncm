// AGPL-3.0 · Header brand icon, return-to-blog link, and admin console shortcut for Halo /music

import React from 'react';
import { House, SlidersHorizontal } from 'lucide-react';
import { getHaloRuntimeConfig } from './haloApi';

type EmbeddedFrame = Element & { ncmReturnToBlog?: () => void };

function getOwningFrame(): EmbeddedFrame | null {
    if (typeof window === 'undefined') return null;
    try {
        return window.frameElement as EmbeddedFrame | null;
    } catch {
        return null;
    }
}

export interface HaloNavActionsProps {
    onBeforeLeave?: () => void;
    compact?: boolean;
}

const btnClass = 'relative inline-flex shrink-0 items-center justify-center gap-1.5 rounded-full p-2 opacity-50 transition-all hover:bg-white/10 hover:opacity-100 focus-visible:opacity-100';

export const HaloBrandMark: React.FC<{ className?: string }> = ({ className = 'h-5 w-5 shrink-0 rounded object-contain' }) => {
    const cfg = getHaloRuntimeConfig();
    if (!cfg.icon) return null;
    return <img src={cfg.icon} alt={cfg.title} className={className} />;
};

export const HaloNavActions: React.FC<HaloNavActionsProps> = ({ onBeforeLeave, compact = false }) => {
    const cfg = getHaloRuntimeConfig();
    const frame = getOwningFrame();

    const handleReturnBlog = (event: React.MouseEvent<HTMLAnchorElement>) => {
        onBeforeLeave?.();
        if (
            frame?.ncmReturnToBlog
            && !event.defaultPrevented
            && event.button === 0
            && !event.metaKey
            && !event.ctrlKey
            && !event.shiftKey
            && !event.altKey
        ) {
            event.preventDefault();
            frame.ncmReturnToBlog();
        }
    };

    return (
        <span className="inline-flex shrink-0 items-center gap-0.5" data-halo-nav-actions>
            <a
                href="/"
                target={frame ? '_top' : undefined}
                onClick={handleReturnBlog}
                title="返回博客"
                aria-label="返回博客"
                className={btnClass}
                style={{ color: 'var(--text-primary)' }}
            >
                <House size={18} aria-hidden="true" />
                {!compact && <span className="hidden text-xs font-medium xl:inline">返回博客</span>}
            </a>
            {cfg.isAdmin && (
                <a
                    href={cfg.consoleUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    title="管理网抑云插件"
                    aria-label="管理网抑云插件"
                    className={btnClass}
                    style={{ color: 'var(--text-primary)' }}
                >
                    <SlidersHorizontal size={18} aria-hidden="true" />
                </a>
            )}
        </span>
    );
};

export default HaloNavActions;
