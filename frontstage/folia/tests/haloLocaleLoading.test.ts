import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createInstance } from 'i18next';

// test/unit/halo/haloLocaleLoading.test.ts
// 语言包按语言拆片：简中随主 chunk 常驻（它同时是所有语言的缺键兜底），en / zh-TW / in / vi
// 只在真正用到时才下载。这里守住：
//   - 简中启动不额外取任何包，其他语言只取自己那一片；
//   - 切换要等目标包到位才生效，期间界面还是旧语言（不闪 key）；
//   - 并行切换时后到的旧包不抢回语言，后发起的切换始终赢；
//   - 加载失败不卡首帧，文案退回中文兜底；
//   - halo/entry.ts 先写进来的「我的歌单」覆盖不被后到的整包冲掉。

type Bundle = Record<string, unknown>;

const storage = new Map<string, string>();
const setAppLocale = vi.fn(async () => {});

/** 每种语言的假文案：够 t() 命中、够区分来源，不含 zh-CN 的键。 */
const bundleFor = (locale: string): Bundle => {
    const bundle: Bundle = {
        greeting: `${locale} greeting`,
        home: { other: `${locale} home other` },
    };
    if (locale === 'en') {
        bundle.onlyEnglish = 'English only text';
    }
    return bundle;
};

function createDeferred<T>() {
    let resolve!: (value: T) => void;
    let reject!: (error: unknown) => void;
    const promise = new Promise<T>((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}

type LaunchOptions = {
    system?: string;
    stored?: string;
    loader?: (locale: string) => Promise<Bundle>;
};

/**
 * 起一次「启动」：按 appLanguagePreference.test.ts 的做法换掉 i18next 单例和浏览器全局，
 * 再把 localeBundles 的取包实现换成记录器，这样能看清这次启动到底取了哪几片。
 */
async function launch({ system = 'zh-CN', stored, loader }: LaunchOptions = {}) {
    storage.clear();
    if (stored) storage.set('folia_app_language', stored);

    vi.stubGlobal('navigator', { language: system, languages: [system] });
    const localStorage = {
        getItem: (key: string) => storage.get(key) ?? null,
        setItem: (key: string, value: string) => storage.set(key, value),
        removeItem: (key: string) => storage.delete(key),
    };
    vi.stubGlobal('localStorage', localStorage);
    vi.stubGlobal('window', { localStorage, electron: { setAppLocale } });
    vi.stubGlobal('document', { documentElement: { lang: '' } });

    vi.resetModules();
    vi.doMock('i18next', () => ({ default: createInstance() }));

    const requested: string[] = [];
    const bundles = await import('../../../src/i18n/localeBundles');
    bundles.setLocaleBundleLoaderForTests(async locale => {
        requested.push(locale);
        if (loader) return loader(locale);
        return bundleFor(locale);
    });

    const config = await import('../../../src/i18n/config');
    await config.whenI18nReady;
    return { ...config, i18n: config.default, requested };
}

beforeEach(() => {
    storage.clear();
    vi.clearAllMocks();
});

afterEach(() => {
    vi.doUnmock('i18next');
    vi.unstubAllGlobals();
});

describe('locale bundle loader', () => {
    it('serves the shipped bundle behind every dynamic import', async () => {
        vi.resetModules();
        const { loadLocaleBundle } = await import('../../../src/i18n/localeBundles');

        const zhTW = await loadLocaleBundle('zh-TW') as Bundle & { options: Record<string, string> };
        // 繁中是构建期从 zh-CN 转出来的虚拟模块，动态 import 走的必须还是那一条。
        expect(zhTW.options.appLanguageZhTW).toBe('繁體中文');

        for (const locale of ['en', 'zh-CN', 'in', 'vi'] as const) {
            const bundle = await loadLocaleBundle(locale) as Bundle & { options: Record<string, string> };
            expect(Object.keys(bundle).length, locale).toBeGreaterThan(10);
            expect(bundle.options.appLanguageZhCN, locale).toBeTruthy();
        }
        // 取到的确实是这一种语言的那一份，而不是别的语言的包。
        expect((await loadLocaleBundle('en') as Bundle & { options: Record<string, string> }).options.appLanguageEnUS)
            .toBe('English');
        expect((await loadLocaleBundle('in') as Bundle & { options: Record<string, string> }).options.appLanguageEnUS)
            .toBe('Inggris');
    });

    it('shares one request per locale and retries after a failure', async () => {
        vi.resetModules();
        const { loadLocaleBundle, setLocaleBundleLoaderForTests } = await import('../../../src/i18n/localeBundles');

        let calls = 0;
        let failNext = true;
        setLocaleBundleLoaderForTests(async () => {
            calls += 1;
            if (failNext) {
                failNext = false;
                throw new Error('chunk unavailable');
            }
            return { ok: 'yes' };
        });

        await expect(loadLocaleBundle('in')).rejects.toThrow('chunk unavailable');
        const [first, second] = await Promise.all([loadLocaleBundle('in'), loadLocaleBundle('in')]);
        expect(first).toEqual({ ok: 'yes' });
        expect(second).toBe(first);
        expect(await loadLocaleBundle('in')).toBe(first);
        // 一次失败 + 一次成功（两个并发调用共享同一个请求）。
        expect(calls).toBe(2);
    });
});

describe('launch downloads', () => {
    it('starts a Simplified Chinese system without fetching any other bundle', async () => {
        const { i18n, requested } = await launch({ system: 'zh-CN' });

        expect(requested).toEqual([]);
        expect(i18n.resolvedLanguage).toBe('zh-CN');
        expect(document.documentElement.lang).toBe('zh-CN');
        expect(i18n.t('options.appLanguageZhCN')).toBe('简体中文');
    });

    it('follows a stored Simplified Chinese preference without fetching either', async () => {
        const { i18n, requested } = await launch({ system: 'en', stored: 'zh-CN' });

        expect(requested).toEqual([]);
        expect(i18n.resolvedLanguage).toBe('zh-CN');
    });

    it.each(['en', 'zh-TW', 'in', 'vi'] as const)('fetches only the %s bundle for that language', async language => {
        const { i18n, requested } = await launch({ system: language });

        expect(requested).toEqual([language]);
        expect(i18n.resolvedLanguage).toBe(language);
        expect(document.documentElement.lang).toBe(language);
        expect(i18n.t('greeting')).toBe(`${language} greeting`);
        expect(setAppLocale).toHaveBeenLastCalledWith(language);
    });

    it('maps a regional system tag onto the bundle the follow-system switch picks', async () => {
        const { i18n, requested } = await launch({ system: 'id-ID' });

        expect(requested).toEqual(['in']);
        expect(i18n.resolvedLanguage).toBe('in');
        expect(document.documentElement.lang).toBe('in');
    });
});

describe('missing key fallbacks', () => {
    it('answers from the Chinese fallback without fetching English', async () => {
        const { i18n, requested } = await launch({ system: 'in' });

        // 这条键只有 zh-CN 有：兜底直接给中文，英文包不需要为此下载。
        expect(i18n.t('options.appLanguageZhCN')).toBe('简体中文');
        expect(requested).toEqual(['in']);
    });

    it('fetches English only when Chinese also misses, then answers in English', async () => {
        const { i18n, requested } = await launch({ system: 'in' });

        // 两种兜底都没有：先给 key（不闪空），同时去取英文包。
        expect(i18n.t('onlyEnglish')).toBe('onlyEnglish');
        await vi.waitFor(() => expect(i18n.t('onlyEnglish')).toBe('English only text'));
        expect(requested.filter(locale => locale === 'en')).toHaveLength(1);
    });

    it('does not ask for English again once it is loaded', async () => {
        const { i18n, requested } = await launch({ system: 'in' });

        expect(i18n.t('onlyEnglish')).toBe('onlyEnglish');
        await vi.waitFor(() => expect(i18n.t('onlyEnglish')).toBe('English only text'));
        i18n.t('another.missing.key');
        i18n.t('yet.another.missing.key');
        expect(requested.filter(locale => locale === 'en')).toHaveLength(1);
    });
});

describe('switching language', () => {
    it('waits for the target bundle before it switches, keeping the old language meanwhile', async () => {
        const gate = createDeferred<Bundle>();
        const { i18n, applyAppLanguagePreference, requested } = await launch({
            system: 'zh-CN',
            loader: locale => (locale === 'vi' ? gate.promise : Promise.resolve(bundleFor(locale))),
        });

        const switching = applyAppLanguagePreference('vi');
        await Promise.resolve();
        expect(i18n.language).toBe('zh-CN');
        expect(document.documentElement.lang).toBe('zh-CN');

        gate.resolve(bundleFor('vi'));
        await switching;

        expect(i18n.language).toBe('vi');
        expect(i18n.resolvedLanguage).toBe('vi');
        expect(document.documentElement.lang).toBe('vi');
        expect(i18n.t('greeting')).toBe('vi greeting');
        expect(storage.get('folia_app_language')).toBe('vi');
        expect(setAppLocale).toHaveBeenLastCalledWith('vi');
        expect(requested).toEqual(['vi']);
    });

    it('lets the newest switch win when the earlier bundle arrives last', async () => {
        const viGate = createDeferred<Bundle>();
        const twGate = createDeferred<Bundle>();
        const { i18n, applyAppLanguagePreference, requested } = await launch({
            system: 'zh-CN',
            loader: locale => (locale === 'vi' ? viGate.promise : twGate.promise),
        });

        const toVietnamese = applyAppLanguagePreference('vi');
        const toTraditional = applyAppLanguagePreference('zh-TW');

        viGate.resolve(bundleFor('vi'));
        await toVietnamese;
        // 后一次切换已经接管：先到的是被取代的那一片，不能生效。
        expect(i18n.language).toBe('zh-CN');

        twGate.resolve(bundleFor('zh-TW'));
        await toTraditional;
        expect(i18n.language).toBe('zh-TW');
        expect(document.documentElement.lang).toBe('zh-TW');
        expect(setAppLocale).toHaveBeenLastCalledWith('zh-TW');
        expect(requested).toEqual(['vi', 'zh-TW']);
    });

    it('still lets the newest switch win when it arrives first', async () => {
        const viGate = createDeferred<Bundle>();
        const twGate = createDeferred<Bundle>();
        const { i18n, applyAppLanguagePreference } = await launch({
            system: 'zh-CN',
            loader: locale => (locale === 'vi' ? viGate.promise : twGate.promise),
        });

        const toVietnamese = applyAppLanguagePreference('vi');
        const toTraditional = applyAppLanguagePreference('zh-TW');

        twGate.resolve(bundleFor('zh-TW'));
        await toTraditional;
        expect(i18n.language).toBe('zh-TW');

        viGate.resolve(bundleFor('vi'));
        await toVietnamese;
        expect(i18n.language).toBe('zh-TW');
        expect(setAppLocale).toHaveBeenLastCalledWith('zh-TW');
    });

    it('keeps switching to a language it already fetched without another request', async () => {
        const { i18n, applyAppLanguagePreference, requested } = await launch({ system: 'zh-CN' });

        await applyAppLanguagePreference('en');
        await applyAppLanguagePreference('zh-CN');
        await applyAppLanguagePreference('en');

        expect(i18n.language).toBe('en');
        expect(requested).toEqual(['en']);
    });
});

describe('failed bundle loads', () => {
    it('renders the Chinese fallback instead of hanging when the launch bundle fails', async () => {
        let attempts = 0;
        const { i18n, applyAppLanguagePreference, requested } = await launch({
            system: 'en',
            loader: locale => {
                attempts += 1;
                if (attempts === 1) return Promise.reject(new Error('chunk unavailable'));
                return Promise.resolve(bundleFor(locale));
            },
        });

        // whenI18nReady 已经 resolve（launch 里等过），界面可以挂载：不闪 key，也不卡首屏。
        expect(i18n.isInitialized).toBe(true);
        expect(document.documentElement.lang).toBe('en');
        expect(i18n.t('options.appLanguageZhCN')).toBe('简体中文');

        // 下一次切换重试同一个 chunk，成功后就是英文。
        await applyAppLanguagePreference('en');
        expect(i18n.t('greeting')).toBe('en greeting');
        expect(requested).toEqual(['en', 'en']);
    });
});

describe('Halo i18n overrides', () => {
    it('survive a bundle that arrives after the override', async () => {
        const { i18n, applyAppLanguagePreference } = await launch({ system: 'zh-CN' });

        // 和 src/halo/entry.ts 的 applyHaloI18nOverrides 同一组调用：用户还没打开过繁中，
        // 所以这一步只往 store 里放了 Halo 的 home.* 键。
        i18n.addResourceBundle('zh-TW', 'translation', {
            home: {
                foliaTab: '我的歌單',
                featuredTab: '精選',
                featuredFallbackTitle: '精選歌單',
                featuredEmpty: '暫無站長精選歌單',
            },
        }, true, true);
        i18n.addResourceBundle('en', 'translation', {
            home: {
                foliaTab: 'My Playlists',
                featuredTab: 'Featured',
                featuredFallbackTitle: 'Featured Playlist',
                featuredEmpty: 'No featured playlists yet',
            },
        }, true, true);

        await applyAppLanguagePreference('zh-TW');
        expect(i18n.t('home.foliaTab')).toBe('我的歌單');
        expect(i18n.t('home.featuredTab')).toBe('精選');
        expect(i18n.t('home.featuredEmpty')).toBe('暫無站長精選歌單');
        // 整包其余的键照常补齐，覆盖不是以「挡住整包」为代价。
        expect(i18n.t('home.other')).toBe('zh-TW home other');

        await applyAppLanguagePreference('en');
        expect(i18n.t('home.foliaTab')).toBe('My Playlists');
        expect(i18n.t('home.featuredTab')).toBe('Featured');
        expect(i18n.t('home.featuredFallbackTitle')).toBe('Featured Playlist');
        expect(i18n.t('home.featuredEmpty')).toBe('No featured playlists yet');
    });
});
