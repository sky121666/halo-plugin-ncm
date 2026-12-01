import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import { LoaderCircle, LogIn, UserRound } from 'lucide-react';
import { PlatformMark } from '../components/login/PlatformMark';
import { useOnlineProviderAccountStore } from '../stores/useOnlineProviderAccountStore';
import { omni } from '../services/onlineMusic/omni';
import { libraryApi, LibraryRequestError, readOwnMusic } from './haloLibraryApi';
import { foliaBindingKey, invalidateFoliaBinding, setFoliaBinding } from './haloFoliaBinding';
import { notifyHaloAccountChange } from './haloAccountNotice';
import { watchHaloAccount, type AccountCheckReason } from './haloAccountWatch';
import type { NcmAccountView } from './generated/ncm-account-view';
import type { NcmMeProfile } from './generated/ncm-me-profile';
import { HaloAuthDialog } from './HaloAuthDialog';
import { useHaloMusicAiAvailability } from './haloMusicAi';
import { HaloBindingDialog } from './HaloBindingDialog';
import { providerLabel, visibleBounds } from './HaloBindingMotion';

type AccountState =
    | { kind: 'loading' }
    | { kind: 'guest' }
    | { kind: 'account'; account: NcmAccountView }
    | { kind: 'error'; error: unknown };
type ConfirmedAccount = Extract<AccountState, { kind: 'account' | 'guest' }>;
type AccountDialog = 'login' | 'binding';
type DialogOrigin = {
    mode: AccountDialog;
    control: HTMLElement;
    group: Element | null;
    home: boolean;
    bindingAccount?: NcmAccountView;
    resumeBinding?: boolean;
};

const AccountContext = createContext<{
    state: AccountState;
    retry: () => void;
    openDialog: (mode: AccountDialog, control: HTMLElement, bindingAccount?: NcmAccountView) => void;
    bindingSheet: ReactNode;
} | null>(null);

function refreshProviderAccount() {
    useOnlineProviderAccountStore.getState().clearAccount('netease');
    void omni.readAccount('netease', 'sign-in');
}

function updateFoliaBinding(account?: NcmAccountView, forceChange = false) {
    if (setFoliaBinding(account, forceChange)) refreshProviderAccount();
}

async function readBinding(signal: AbortSignal): Promise<NcmAccountView> {
    const account = await libraryApi.binding(signal);
    if (!account.bound || account.readable === false || account.sessionExpired || account.userId) return account;
    try {
        const profile = await readOwnMusic<NcmMeProfile>('profile', {}, signal);
        const userId = Number(profile.userId);
        return Number.isSafeInteger(userId) && userId > 0 ? { ...account, userId } : account;
    } catch (error) {
        if (error instanceof LibraryRequestError && error.status === 403) return libraryApi.binding(signal);
        throw error;
    }
}

function accountControl(source: DialogOrigin | undefined, boundOnly: boolean) {
    if (!source) return null;
    if (!boundOnly && visibleBounds(source.control)) return source.control;

    const selector = boundOnly ? '[data-halo-account="bound"]' : '[data-halo-account]';
    const groupControl = source.group?.querySelector<HTMLElement>(selector);
    if (groupControl && visibleBounds(groupControl)) return groupControl;
    if (!boundOnly && source.group?.classList.contains('halo-library')) {
        const heading = source.group.querySelector<HTMLElement>('h1');
        return heading && visibleBounds(heading) ? heading : null;
    }
    if (!source.home) return null;

    const bravais = boundOnly ? '[data-bravais-account="signed-in"] [data-bravais-account-toggle], [data-bravais-account-toggle="compact"]' :
        '[data-bravais-account-toggle]';
    const controls = document.querySelectorAll<HTMLElement>(`[data-halo-home-account] ${selector}, ${bravais}`);
    return Array.from(controls).find(control => visibleBounds(control)) ?? null;
}

export function HaloAccountProvider({ children }: { children: ReactNode }) {
    const [state, setState] = useState<AccountState>({ kind: 'loading' });
    useHaloMusicAiAvailability(state.kind === 'account');
    const [dialog, setDialog] = useState<AccountDialog>();
    const origin = useRef<DialogOrigin | undefined>(undefined);
    const bindingSession = useRef(0);
    const request = useRef<AbortController | null>(null);
    const confirmed = useRef<ConfirmedAccount | undefined>(undefined);

    const closeDialog = useCallback(() => {
        const previous = origin.current;
        origin.current = undefined;
        setDialog(undefined);
        window.requestAnimationFrame(() => {
            if (origin.current) return;
            accountControl(previous, false)?.focus({ preventScroll: true });
        });
    }, []);

    const openDialog = useCallback((mode: AccountDialog, control: HTMLElement, bindingAccount?: NcmAccountView) => {
        if (origin.current) return;
        origin.current = {
            mode, control,
            group: control.closest('.halo-account-controls, .halo-library'),
            home: Boolean(control.closest('[data-halo-home-account], .bravais-account-switcher')),
            bindingAccount: bindingAccount ?? (confirmed.current?.kind === 'account' ? confirmed.current.account : undefined),
        };
        if (mode === 'binding') bindingSession.current += 1;
        setDialog(mode);
    }, []);

    const read = useCallback(async (reason: AccountCheckReason | 'login' = 'foreground'): Promise<AccountState | undefined> => {
        if (reason === 'poll' && request.current) return undefined;
        request.current?.abort();
        const controller = new AbortController();
        request.current = controller;
        if (reason === 'notification') {
            invalidateFoliaBinding();
            refreshProviderAccount();
        }
        let next: ConfirmedAccount;
        try {
            next = { kind: 'account', account: await readBinding(controller.signal) };
        } catch (error) {
            if (controller.signal.aborted) return undefined;
            if (error instanceof LibraryRequestError && error.status === 401) {
                next = { kind: 'guest' };
            } else {
                request.current = null;
                const denied = error instanceof LibraryRequestError && error.status === 403;
                if (denied) {
                    updateFoliaBinding();
                    if (origin.current?.mode === 'binding') {
                        bindingSession.current += 1;
                        closeDialog();
                    }
                }
                const failure = { kind: 'error', error } as const;
                if (reason !== 'poll' || denied) setState(failure);
                return failure;
            }
        }
        if (controller.signal.aborted) return undefined;
        request.current = null;
        const previous = confirmed.current;
        const account = next.kind === 'account' ? next.account : undefined;
        const ownerChanged = previous?.kind === 'account' && next.kind === 'account'
            && previous.account.bindingContext !== next.account.bindingContext;
        const authChanged = previous && (previous.kind !== next.kind || ownerChanged);
        const bindingChanged = foliaBindingKey(previous?.kind === 'account' ? previous.account : undefined)
            !== foliaBindingKey(account);
        confirmed.current = next;
        updateFoliaBinding(account, ownerChanged && reason !== 'notification');
        if (origin.current?.mode === 'binding'
            && (!account || origin.current.bindingAccount?.bindingContext !== account.bindingContext)) {
            bindingSession.current += 1;
            closeDialog();
        }
        setState(current => reason !== 'poll' || current.kind !== next.kind || authChanged || bindingChanged ? next : current);
        if (reason !== 'notification' && (authChanged || (reason === 'login' && next.kind === 'account'))) {
            notifyHaloAccountChange();
        }
        if (origin.current?.mode === 'login' && next.kind === 'account') {
            if (origin.current.resumeBinding) {
                origin.current.mode = 'binding';
                origin.current.bindingAccount = next.account;
                origin.current.resumeBinding = false;
                bindingSession.current += 1;
                setDialog('binding');
            } else {
                closeDialog();
            }
        }
        return next;
    }, [closeDialog]);
    const retry = useCallback(() => {
        setState({ kind: 'loading' });
        void read();
    }, [read]);

    useEffect(() => {
        const stopWatching = watchHaloAccount(reason => { void read(reason); }, () => {
            const current = confirmed.current;
            return origin.current?.mode === 'binding' || (current?.kind === 'account' && Boolean(foliaBindingKey(current.account)));
        });
        void read();
        return () => {
            request.current?.abort();
            stopWatching();
        };
    }, [read]);

    const closeAndRefresh = useCallback(() => {
        closeDialog();
        void read();
    }, [closeDialog, read]);

    function acceptBinding(account: NcmAccountView) {
        if (origin.current?.mode !== 'binding' || confirmed.current?.kind !== 'account'
            || origin.current.bindingAccount?.bindingContext !== confirmed.current.account.bindingContext
            || account.bindingContext !== confirmed.current.account.bindingContext) return;
        request.current?.abort();
        request.current = null;
        const next = { kind: 'account', account } as const;
        confirmed.current = next;
        updateFoliaBinding(account, true);
        setState(next);
        notifyHaloAccountChange();
    }

    const resolveLanding = useCallback(() => accountControl(origin.current, true), []);

    function reauthenticateBinding() {
        if (!origin.current) return;
        origin.current.mode = 'login';
        delete origin.current.bindingAccount;
        origin.current.resumeBinding = true;
        setDialog('login');
    }

    const bindingSheet = <HaloBindingDialog key={bindingSession.current} isOpen={dialog === 'binding'}
        trigger={origin.current?.control}
        account={origin.current?.bindingAccount}
        onBound={acceptBinding} onLogin={reauthenticateBinding} onClose={closeAndRefresh} resolveLanding={resolveLanding} />;
    return <AccountContext.Provider value={{ state, retry, openDialog, bindingSheet }}>
        {children}
        {dialog === 'login' && <HaloAuthDialog verify={async () => (await read('login'))?.kind === 'account'} onClose={closeAndRefresh} />}
    </AccountContext.Provider>;
}

export function HaloBindingHost() {
    return useHaloAccount().bindingSheet;
}

export function useHaloAccount() {
    const value = useContext(AccountContext);
    if (!value) throw new Error('HaloAccountProvider is missing');
    return value;
}

export function HaloAccountAction({ variant }: { variant?: 'panel' }) {
    const { state, retry, openDialog } = useHaloAccount();
    const className = 'halo-account-action' + (variant ? ' halo-account-action--' + variant : '');
    if (state.kind === 'loading') return <div className="halo-account-controls">
        <span className={className} role="status" data-halo-account="loading">
            <LoaderCircle size={16} aria-hidden="true" /><span>读取账号</span>
        </span>
    </div>;
    if (state.kind === 'guest') return <div className="halo-account-controls">
        <button type="button" className={className} data-halo-account="guest" aria-haspopup="dialog"
            onClick={event => openDialog('login', event.currentTarget)}>
            <LogIn size={16} aria-hidden="true" /><span>登录 Halo</span>
        </button>
    </div>;
    if (state.kind === 'error') return <div className="halo-account-controls">
        <button type="button" className={className} onClick={retry}
            data-halo-account="error" title="账号状态暂时无法读取">
            <UserRound size={16} aria-hidden="true" /><span>重试账号</span>
        </button>
    </div>;

    const { account } = state;
    if (account.bound && account.readable !== false && !account.sessionExpired) {
        const name = account.nickname?.trim() || '网易云账号';
        return <div className="halo-account-controls">
            <span className={className + ' halo-account-identity'} data-halo-account="bound" title={name} tabIndex={-1}>
                {account.avatarUrl ? <img data-halo-binding-mark src={account.avatarUrl} alt="" width="22" height="22" />
                    : <span data-halo-binding-mark className="inline-flex shrink-0"><UserRound size={16} aria-hidden="true" /></span>}
                <span className="halo-account-name">{name}</span>
            </span>
        </div>;
    }

    return <div className="halo-account-controls">
        <button type="button" className={className} aria-haspopup="dialog"
            data-halo-account={account.bound ? 'unreadable' : 'unbound'}
            title={account.sessionExpired ? '网易云登录已过期' : undefined}
            onClick={event => openDialog('binding', event.currentTarget)}>
            <span data-halo-binding-mark className="inline-flex shrink-0">
                <PlatformMark providerId="netease" label={providerLabel} size={16} />
            </span>
            <span className="halo-account-name">{account.bound ? '重新绑定' : '绑定网易云'}</span>
        </button>
    </div>;
}
