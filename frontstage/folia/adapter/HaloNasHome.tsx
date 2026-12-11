// AGPL-3.0 · Bound NAS home library, using Folia collection navigation and playback.

import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import { Disc3, Play, RotateCw, Shuffle, UserRound } from 'lucide-react';
import { createOnlineGridViewCollection } from '../components/app/home/gridViewCollectionAdapters';
import type { HomeViewModel } from '../components/app/home/buildHomeModel';
import { closeFoliumHomeTab, homeTabsRegistry } from '../mods/folium/registries/homeTabs';
import type { ProviderCollection, ProviderPage } from '../types/onlineMusic';
import type { SongResult } from '../types';
import { subscribeHaloProviderDescriptors } from './haloAuthFlows';
import { subscribePrivacyScope } from './haloPrivacyScope';
import {
    createHaloNasBrowser, getHaloNasHomeKey, type HaloNasServerProfile, type HaloNasView,
} from './haloNasLibrary';

const MOD_ID = 'halo-music';
export const HALO_NAS_HOME_ID = `${MOD_ID}:nas-library`;
const PAGE_SIZE = 30;
const control = 'inline-flex min-h-10 items-center justify-center gap-2 rounded-full px-4 text-sm outline-offset-2 hover:bg-current/10 disabled:opacity-40';

function subscribeNasHome(listener: () => void) {
    const stopBinding = subscribePrivacyScope(listener);
    const stopDescriptors = subscribeHaloProviderDescriptors(listener);
    return () => { stopBinding(); stopDescriptors(); };
}

export function useHaloNasHomeTab() {
    const key = useSyncExternalStore(subscribeNasHome, getHaloNasHomeKey, () => null);
    useEffect(() => {
        if (!key) return;
        const handle = homeTabsRegistry.register(MOD_ID, {
            id: 'nas-library',
            label: { 'zh-CN': 'NAS 曲库', en: 'NAS Library' },
            // Home renders this built-in page inside the Folium chrome so it can use the native player.
            mount: () => undefined,
        });
        return handle.unregister;
    }, [key]);
    return key;
}

type Browser = NonNullable<ReturnType<typeof createHaloNasBrowser>>;
type IndexView = Exclude<HaloNasView, 'profile'>;
const sections = { albums: '专辑', artists: '歌手', random: '随机歌曲' } as const;

export function HaloNasHome({ model }: { model: HomeViewModel }) {
    const browser = useMemo(createHaloNasBrowser, []);
    const visible = (Object.keys(sections) as IndexView[]).filter(section => browser?.supports(section));
    const [active, setActive] = useState<IndexView | undefined>(visible[0]);
    if (!browser) return null;

    const openCollection = (collection: ProviderCollection) => {
        if (!browser.isCurrent()) return;
        closeFoliumHomeTab();
        model.onOpenCollection(createOnlineGridViewCollection(collection, collection.providerId));
    };
    const play = (songs: SongResult[]) => {
        if (browser.isCurrent() && songs.length > 0) model.surfaceProps.onPlayAll?.(songs);
    };
    const bottomPadding = model.surfaceProps.currentTrack ? 'pb-28 md:pb-32' : 'pb-4 sm:pb-6';
    return (
        <div className={`mx-auto w-full max-w-6xl px-4 pt-4 sm:px-8 sm:pt-6 ${bottomPadding}`} data-testid="halo-nas-library">
            <header className="mb-5 flex flex-wrap items-start justify-between gap-3">
                <div role="group" aria-label="NAS 曲库分类" className="flex flex-wrap gap-1">
                    {visible.map(section => (
                        <button key={section} type="button" className={`${control} ${active === section ? 'bg-current/10' : ''}`}
                            aria-pressed={active === section} onClick={() => setActive(section)}>{sections[section]}</button>
                    ))}
                </div>
                {browser.supports('profile') && <NasServerProfile read={browser.profile} />}
            </header>
            {active === 'random' && <NasRandomTracks read={browser.random} onPlay={play} />}
            {(active === 'albums' || active === 'artists') && (
                <NasIndex key={active} read={browser[active]} artist={active === 'artists'} onOpen={openCollection} />
            )}
        </div>
    );
}

function NasServerProfile({ read }: { read: Browser['profile'] }) {
    const [profile, setProfile] = useState<HaloNasServerProfile>();
    const [failed, setFailed] = useState(false);
    const [attempt, retry] = useState(0);
    useEffect(() => {
        const controller = new AbortController();
        void read(controller.signal).then(result => {
            if (!controller.signal.aborted) setProfile(result);
        }, () => {
            if (!controller.signal.aborted) setFailed(true);
        });
        return () => controller.abort();
    }, [read, attempt]);
    return (
        <details className="min-w-0 max-w-full rounded-2xl bg-current/5 px-4 py-2 text-sm [overflow-wrap:anywhere]">
            <summary className="cursor-pointer">服务器资料{profile ? ` · ${profile.username}` : ''}</summary>
            {profile ? (
                <dl className="mt-3 grid grid-cols-[auto_1fr] gap-x-4 gap-y-2">
                    <dt className="opacity-60">服务</dt><dd>{[profile.serverType, profile.serverVersion].filter(Boolean).join(' ') || 'Subsonic'}</dd>
                    {profile.apiVersion && <><dt className="opacity-60">API</dt><dd>{profile.apiVersion}</dd></>}
                    <dt className="opacity-60">音乐库</dt><dd>{profile.musicFolderCount ?? '未提供'}</dd>
                    {profile.openSubsonic && <><dt className="opacity-60">扩展</dt><dd>
                        {profile.extensions.map(extension => `${extension.name}${extension.versions.length ? ` ${extension.versions.join('/')}` : ''}`).join('、') || 'OpenSubsonic'}
                    </dd></>}
                </dl>
            ) : failed ? (
                <button type="button" className={control} onClick={() => { setFailed(false); retry(index => index + 1); }}>重试读取资料</button>
            ) : <p role="status" className="my-2 opacity-60">正在读取资料…</p>}
        </details>
    );
}

function NasIndex({ read, artist, onOpen }: {
    read(offset: number, limit: number, signal: AbortSignal): Promise<ProviderPage<ProviderCollection>>;
    artist: boolean;
    onOpen(collection: ProviderCollection): void;
}) {
    const [items, setItems] = useState<ProviderCollection[]>([]);
    const [nextOffset, setNextOffset] = useState<number | null>(0);
    const [error, setError] = useState(false);
    const [loading, setLoading] = useState(true);
    const pending = useRef<AbortController | null>(null);
    const load = useCallback(async (offset: number) => {
        if (pending.current) return;
        const controller = new AbortController();
        pending.current = controller;
        setLoading(true);
        setError(false);
        try {
            const page = await read(offset, PAGE_SIZE, controller.signal);
            if (controller.signal.aborted) return;
            setItems(previous => [...previous, ...page.items]);
            setNextOffset(page.hasMore ? page.nextOffset : null);
        } catch {
            if (!controller.signal.aborted) setError(true);
        } finally {
            if (!controller.signal.aborted) {
                pending.current = null;
                setLoading(false);
            }
        }
    }, [read]);
    useEffect(() => {
        void load(0);
        return () => { pending.current?.abort(); pending.current = null; };
    }, [load]);

    const Icon = artist ? UserRound : Disc3;
    return (
        <section aria-label={artist ? sections.artists : sections.albums} aria-busy={loading}>
            <ul className="grid grid-cols-2 gap-3 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-5 xl:grid-cols-6">
                {items.map(collection => (
                    <li key={collection.id} className="min-w-0">
                        <button type="button" onClick={() => onOpen(collection)} className="w-full rounded-2xl p-2 text-start hover:bg-current/5">
                            <span className={`relative block aspect-square overflow-hidden bg-current/5 ${artist ? 'rounded-full' : 'rounded-xl'}`}>
                                <span className="absolute inset-0 grid place-items-center opacity-40"><Icon size={28} aria-hidden="true" /></span>
                                {collection.coverUrl && <img loading="lazy" src={collection.coverUrl} alt=""
                                    className="absolute inset-0 h-full w-full object-cover" onError={event => { event.currentTarget.hidden = true; }} />}
                            </span>
                            <span className="mt-2 block truncate text-sm" title={collection.name}>{collection.name}</span>
                        </button>
                    </li>
                ))}
            </ul>
            {items.length === 0 && !loading && !error && <p role="status" className="py-10 text-center opacity-60">曲库暂无{artist ? '歌手' : '专辑'}</p>}
            {nextOffset !== null && <div className="flex justify-center py-4">
                <button type="button" className={control} disabled={loading} onClick={() => void load(nextOffset)}>
                    {loading ? '正在读取…' : error ? '读取失败，重试' : '加载更多'}
                </button>
            </div>}
        </section>
    );
}

function NasRandomTracks({ read, onPlay }: { read: Browser['random']; onPlay(songs: SongResult[]): void }) {
    const [songs, setSongs] = useState<SongResult[]>([]);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState(false);
    const [round, nextRound] = useState(0);
    useEffect(() => {
        const controller = new AbortController();
        void read(PAGE_SIZE, controller.signal).then(result => {
            if (!controller.signal.aborted) setSongs(result);
        }, () => {
            if (!controller.signal.aborted) setError(true);
        }).finally(() => {
            if (!controller.signal.aborted) setLoading(false);
        });
        return () => controller.abort();
    }, [read, round]);
    return (
        <section aria-label={sections.random} aria-busy={loading}>
            <div className="mb-2 flex flex-wrap gap-2">
                <button className={`${control} bg-current/10`} type="button" disabled={!songs.length || loading} onClick={() => onPlay(songs)}>
                    <Play size={16} aria-hidden="true" />播放全部
                </button>
                <button className={control} type="button" disabled={loading} onClick={() => { setError(false); setLoading(true); nextRound(value => value + 1); }}>
                    <Shuffle size={16} aria-hidden="true" />换一批
                </button>
            </div>
            {loading && <p role="status" className="px-4 py-2 opacity-60">正在读取随机歌曲…</p>}
            {error && <p role="alert" className="flex items-center gap-2 px-4 py-2"><RotateCw size={16} aria-hidden="true" />读取随机歌曲失败</p>}
            {!loading && !error && songs.length === 0 && <p role="status" className="py-10 text-center opacity-60">曲库暂无歌曲</p>}
            <ul className="grid gap-x-4 md:grid-cols-2">
                {songs.map((song, index) => <li key={`${song.id}:${index}`} className="min-w-0">
                    <button className="flex min-h-12 w-full items-center gap-3 rounded-xl px-4 text-start hover:bg-current/5"
                        type="button" onClick={() => onPlay(songs.slice(index))}>
                        <Play size={16} className="shrink-0 opacity-60" aria-hidden="true" />
                        <span className="min-w-0 flex-1 truncate text-sm">{song.name}</span>
                        <span className="max-w-[40%] truncate text-xs opacity-65">{song.artists.map(artist => artist.name).join(' / ')}</span>
                    </button>
                </li>)}
            </ul>
        </section>
    );
}
