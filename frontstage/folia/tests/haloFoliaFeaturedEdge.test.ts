// @vitest-environment jsdom
// AGPL-3.0 · featured discovery store edge cases:
// empty payloads, error retry, single-flight and stale-data behavior.
import { createInstance } from 'i18next';
import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { I18nextProvider, initReactI18next } from 'react-i18next';
import { beforeEach, describe, expect, it, vi } from 'vitest';

const api = vi.hoisted(() => ({
    hasHaloRuntimeConfig: vi.fn(() => true),
    fetchHaloFeatured: vi.fn(async () => [] as Array<Record<string, unknown>>),
}));
vi.mock('../../../src/halo/haloApi', () => ({
    ...api,
    HaloApiError: class HaloApiError extends Error {},
}));
vi.mock('../../../src/halo/haloAuthFlows', () => ({
    getHaloProviderDescriptor: vi.fn(() => undefined),
}));

async function fresh() {
    vi.resetModules();
    return await import('../../../src/halo/haloFeaturedStore');
}

const featured = (title: string, order: number, extra: Record<string, unknown> = {}) => ({
    encodedRef: `ref-${title}`,
    title,
    order,
    published: true,
    ...extra,
});

beforeEach(() => {
    api.hasHaloRuntimeConfig.mockReset();
    api.hasHaloRuntimeConfig.mockReturnValue(true);
    api.fetchHaloFeatured.mockReset();
    api.fetchHaloFeatured.mockResolvedValue([]);
});

describe('Featured discovery store edge cases', () => {
    it('keeps an empty published list loaded and inactive without an extra tab', async () => {
        const store = await fresh();
        api.fetchHaloFeatured.mockResolvedValueOnce([featured('hidden', 1, { published: false }), { title: 'no ref', order: 2 }]);
        const items = await store.loadHaloFeaturedPlaylists();
        expect(items).toEqual([]);
        expect(store.getHaloFeaturedState()).toMatchObject({ items: [], loaded: true, active: false });
        expect(store.isHaloFeaturedTabActive()).toBe(false);
    });

    it('sorts published playlists by order and activates only when items exist', async () => {
        const store = await fresh();
        api.fetchHaloFeatured.mockResolvedValueOnce([
            featured('third', 30), featured('first', 1), featured('second', 2),
        ]);
        const items = await store.loadHaloFeaturedPlaylists();
        expect(items.map(item => item.title)).toEqual(['first', 'second', 'third']);
        store.setHaloFeaturedTabActive(true);
        expect(store.isHaloFeaturedTabActive()).toBe(true);
        expect(store.getHaloFeaturedState().active).toBe(true);
    });

    it('retries after a failed first load instead of caching the failure', async () => {
        const store = await fresh();
        api.fetchHaloFeatured.mockRejectedValueOnce(new Error('upstream 503'));
        await expect(store.loadHaloFeaturedPlaylists()).resolves.toEqual([]);
        expect(store.getHaloFeaturedState().loaded).toBe(true);

        const recovered = [featured('recovered', 1)];
        api.fetchHaloFeatured.mockResolvedValueOnce(recovered);
        await expect(store.loadHaloFeaturedPlaylists(true)).resolves.toEqual(recovered);
        expect(store.getHaloFeaturedState().items).toEqual(recovered);
    });

    it('keeps the last published list visible when a forced reload fails', async () => {
        const store = await fresh();
        const published = [featured('known-good', 1)];
        api.fetchHaloFeatured.mockResolvedValueOnce(published);
        await store.loadHaloFeaturedPlaylists();

        api.fetchHaloFeatured.mockRejectedValueOnce(new Error('upstream 502'));
        await expect(store.loadHaloFeaturedPlaylists(true)).resolves.toEqual(published);
        expect(store.getHaloFeaturedState()).toMatchObject({ loaded: true, items: published });
    });

    it('coalesces simultaneous first loads into one request', async () => {
        const store = await fresh();
        let resolve!: (value: Array<Record<string, unknown>>) => void;
        api.fetchHaloFeatured.mockImplementationOnce(() => new Promise(resolvePromise => { resolve = resolvePromise; }));
        const first = store.loadHaloFeaturedPlaylists();
        const second = store.loadHaloFeaturedPlaylists();
        expect(api.fetchHaloFeatured).toHaveBeenCalledTimes(1);

        resolve([featured('shared', 1)]);
        const [a, b] = await Promise.all([first, second]);
        expect(a).toEqual(b);
        expect(store.getHaloFeaturedState().items).toEqual(a);
    });

    it('falls back to online when a featured preference cannot be satisfied', async () => {
        const store = await fresh();
        expect(store.resolveSmartLandingTarget({
            hadStoredTab: false, userPickedInSession: false, currentTab: 'playlist',
            hasFeatured: false, hasBoundProvider: true, activeSupportsExplore: true,
            defaultHomeTab: 'featured',
        })).toBe('online');
        expect(store.resolveSmartLandingTarget({
            hadStoredTab: false, userPickedInSession: false, currentTab: 'playlist',
            hasFeatured: false, hasBoundProvider: false, activeSupportsExplore: true,
            defaultHomeTab: 'featured',
        })).toBe('explore');
        expect(store.resolveSmartLandingTarget({
            hadStoredTab: false, userPickedInSession: false, currentTab: 'folia',
            hasFeatured: false, hasBoundProvider: false, activeSupportsExplore: false,
            defaultHomeTab: 'folia', showMyPlaylistsTab: false,
        })).toBe('keep');
    });

    it('localizes featured tab, fallback title and empty message when i18n switches languages', async () => {
        vi.resetModules();
        const i18n = createInstance();
        await i18n.use(initReactI18next).init({
            lng: 'zh-CN',
            fallbackLng: 'zh-CN',
            resources: {
                'zh-CN': {
                    translation: {
                        home: {
                            featuredTab: '精选',
                            featuredFallbackTitle: '精选歌单',
                            featuredEmpty: '暂无站长精选歌单',
                        },
                    },
                },
                en: {
                    translation: {
                        home: {
                            featuredTab: 'Featured',
                            featuredFallbackTitle: 'Featured Playlist',
                            featuredEmpty: 'No featured playlists yet',
                        },
                    },
                },
            },
        });
        api.fetchHaloFeatured.mockResolvedValueOnce([
            { encodedRef: 'ref-untitled', title: '', order: 1, published: true },
        ]);
        const store = await import('../../../src/halo/haloFeaturedStore');
        await store.loadHaloFeaturedPlaylists();
        const { useHaloFeaturedHome } = await import('../../../src/halo/useHaloFeaturedHome');

        let latest!: ReturnType<typeof useHaloFeaturedHome>;
        const Probe = () => {
            latest = useHaloFeaturedHome();
            return null;
        };

        renderToStaticMarkup(createElement(I18nextProvider, { i18n }, createElement(Probe)));
        expect(latest.label).toBe('精选');
        expect(latest.extraTab?.label).toBe('精选');
        expect(latest.emptyMessage).toBe('暂无站长精选歌单');
        expect(latest.items[0]?.name).toBe('精选歌单');

        await i18n.changeLanguage('en');
        renderToStaticMarkup(createElement(I18nextProvider, { i18n }, createElement(Probe)));
        expect(latest.label).toBe('Featured');
        expect(latest.extraTab?.label).toBe('Featured');
        expect(latest.emptyMessage).toBe('No featured playlists yet');
        expect(latest.items[0]?.name).toBe('Featured Playlist');
    });
});
