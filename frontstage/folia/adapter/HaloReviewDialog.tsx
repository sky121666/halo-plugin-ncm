// AGPL-3.0 · One confirmation pattern for settings and library actions.
import React, { useId, useLayoutEffect, useRef } from 'react';
import { Button } from '../components/modal/settings/kit';
import './haloSyncSettings.css';

type Props = {
    title: string;
    confirmLabel: string;
    danger?: boolean;
    dismiss: () => void;
    confirm: () => void;
    children: React.ReactNode;
};

export function HaloReviewDialog({ title, confirmLabel, danger, dismiss, confirm, children }: Props) {
    const id = useId();
    const dialog = useRef<HTMLDialogElement>(null);
    useLayoutEffect(() => {
        const node = dialog.current!;
        node.showModal();
        // Expandable differences can precede the buttons in keyboard order.
        node.querySelector<HTMLButtonElement>('footer button')?.focus({ preventScroll: true });
        return () => node.close();
    }, []);
    return (
        <dialog ref={dialog} aria-labelledby={id} aria-describedby={`${id}-body`} onCancel={dismiss}
            onKeyDown={event => {
                if (event.key === 'Escape') {
                    event.stopPropagation();
                    event.preventDefault();
                    dismiss();
                }
            }}
            className="halo-review m-auto w-[min(26rem,92vw)] rounded-xl bg-[var(--st-card)] p-5 text-[color:var(--st-t1)] shadow-xl backdrop:bg-black/40">
            <h3 id={id} className="text-sm font-semibold">{title}</h3>
            <div id={`${id}-body`} className="my-4 space-y-2 overflow-y-auto overscroll-contain text-[13px] leading-5 [overflow-wrap:anywhere]">
                {children}
            </div>
            <footer className="flex flex-wrap justify-end gap-2">
                <Button onClick={dismiss}>取消</Button>
                {danger
                    ? <button type="button" className="halo-danger" onClick={confirm}>{confirmLabel}</button>
                    : <Button variant="primary" onClick={confirm}>{confirmLabel}</Button>}
            </footer>
        </dialog>
    );
}
