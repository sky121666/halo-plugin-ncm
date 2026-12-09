// AGPL-3.0 · Header brand icon, return-to-blog link, and admin console shortcut for Halo /music

import React, { useEffect, useState } from 'react';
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

const btnClass = 'relative inline-flex h-9 w-9 shrink-0 items-center justify-center rounded-full opacity-55 transition-all hover:bg-white/10 hover:opacity-100 focus-visible:opacity-100';

export const HaloBrandMark: React.FC<{ className?: string }> = ({ className = 'h-6 w-6 shrink-0 rounded-md object-contain' }) => {
    const cfg = getHaloRuntimeConfig();
    const [failed, setFailed] = useState(false);

    useEffect(() => {
        setFailed(false);
    }, [cfg.icon]);

    if (!cfg.icon || failed) return null;
    return <img src={cfg.icon} alt={cfg.title} className={className} onError={() => setFailed(true)} />;
};

export const HaloNavActions: React.FC<HaloNavActionsProps> = ({ onBeforeLeave }) => {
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

    const consoleTitle = `管理 ${cfg.title}`;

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
                <House size={19} aria-hidden="true" />
            </a>
            {cfg.isAdmin && (
                <a
                    href={cfg.consoleUrl}
                    target="_blank"
                    rel="noopener noreferrer"
                    title={consoleTitle}
                    aria-label={consoleTitle}
                    className={btnClass}
                    style={{ color: 'var(--text-primary)' }}
                >
                    <SlidersHorizontal size={19} aria-hidden="true" />
                </a>
            )}
        </span>
    );
};

export default HaloNavActions;
