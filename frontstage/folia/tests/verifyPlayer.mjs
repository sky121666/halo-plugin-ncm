// AGPL-3.0 · Optional production-bundle test. The pinned upstream project supplies Playwright.
// All HTTP requests are fulfilled in memory, including the silent PCM track.
import assert from 'node:assert/strict';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { gzipSync } from 'node:zlib';
import { chromium } from 'playwright';

const resources = resolve(process.argv[2]);
const origin = 'https://fixture.invalid';
const assets = '/plugins/plugin-ncm/assets/static/';
const mini = assets + 'mini-player/';
const deferred = [
    'SettingsModal', 'LyricMatchDialog', 'LoginScreen', 'DevDebugOverlay', 'MemoryMonitorWindow',
    'ScratchpadQueue', 'ScratchpadHistory', 'ScratchpadSheet', 'ScratchpadCanvas', 'ScratchpadComments',
];
const builtFiles = readdirSync(join(resources, 'static/folia/assets'));
for (const name of deferred) {
    assert.ok(builtFiles.some(file => file.startsWith(name + '-') && file.endsWith('.js')),
        name + ' no longer has a separate chunk');
}
const host = `<!doctype html><html><head>
    <script type="module" src="${mini}appearance.js?v=test" data-ncm-appearance-source></script>
    <link rel="stylesheet" href="${mini}theme.css?v=test">
    <script type="module" src="${mini}index.js?v=test" data-ncm-mini-player
        data-ncm-autoplay-on-entry="true" data-ncm-resume="true"></script>
    </head><body>Blog</body></html>`;
const shell = readFileSync(join(resources, 'folia/index.html'), 'utf8')
    .replace('__MUSIC_FOLIA_CONFIG__', JSON.stringify({
        ownerKey: 'guest', defaultHomeTab: 'featured', autoPlayOnEnter: true, resumeAcrossPages: true,
    }));
const provider = {
    id: 'qq', displayName: 'QQ 音乐', order: 10, enabled: true, playbackSurface: 'audio',
    accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'NONE', badge: { glyph: 'Q', color: '#000' },
    capabilities: ['CATALOG', 'PLAYBACK'], operations: ['PLAYBACK', 'TRACK_DETAIL', 'PLAYLIST_TRACKS', 'PLAYLIST_DETAIL'],
    authFlows: [], lyricFormats: [], supportsGuestPreflight: false,
    effective: { canPublicRead: true, canBind: false, bound: false, canWrite: false, ownerKey: 'guest' },
};
const playlist = {
    provider: 'qq', encodedRef: 'AQQCcXEAAAI0Mg', guestDefaultPlayer: true,
    published: true, title: 'Fixture list', trackCount: 2,
};
const tracks = ['1', '2'].map(itemId => ({
    ref: { provider: 'qq', serverId: null, kind: 'TRACK', itemId },
    title: 'Song ' + itemId, artists: [], durationMs: 60000, aliases: [], availability: 'FULL',
}));
const localizedLabels = {
    'zh-CN': ['我的歌单', '速记簿'],
    'zh-TW': ['我的歌單', '速記簿'],
    en: ['My Playlists', '2 Tracks'],
    'id-ID': ['Semua', '2 Trek'],
    vi: ['Thư mục', '2 Bài hát'],
};

function silentMinute() {
    const data = Buffer.alloc(44 + 60 * 8000, 128);
    data.write('RIFF');
    data.writeUInt32LE(data.length - 8, 4);
    data.write('WAVEfmt ', 8);
    data.writeUInt32LE(16, 16);
    data.writeUInt16LE(1, 20);
    data.writeUInt16LE(1, 22);
    data.writeUInt32LE(8000, 24);
    data.writeUInt32LE(8000, 28);
    data.writeUInt16LE(1, 32);
    data.writeUInt16LE(8, 34);
    data.write('data', 36);
    data.writeUInt32LE(data.length - 44, 40);
    return data;
}

// Install before navigation in the host and every same-origin player frame.
// Use the host clock for both ends, even when toggle() creates a fresh iframe.
function observePlayback() {
    if (window === top) {
        window.playbackSample = { start: 'navigationStart', startMs: 0, interruptions: [] };
        return;
    }
    document.addEventListener('playing', event => {
        const media = event.target;
        const sample = top.playbackSample;
        if (!(media instanceof HTMLAudioElement) || media.paused || sample.media) return;
        // A playing event queued before loadedmetadata can arrive during the initial
        // restore seek. Count it separately until the deck has data to advance.
        if (media.seeking && media.readyState < HTMLMediaElement.HAVE_FUTURE_DATA) {
            sample.playingDuringInitialSeek = (sample.playingDuringInitialSeek ?? 0) + 1;
            return;
        }
        sample.playingMs = top.performance.now();
        sample.media = media;
        sample.initialTime = media.currentTime;
        for (const type of ['pause', 'waiting', 'seeking', 'ended', 'emptied', 'error']) {
            media.addEventListener(type, () => sample.interruptions.push(type));
        }
    }, true);
}

function playbackRequests(page, delayed) {
    const pending = new Map();
    let injected = false;
    const samples = { provider: [], link: [], audio: [] };
    const requestedTracks = new Set();
    page.on('request', request => {
        const { pathname } = new URL(request.url());
        const kind = pathname === '/music/v1/providers' ? 'provider'
            : pathname === '/audio.wav' ? 'audio'
            : pathname.startsWith('/music/v1/play/') ? 'link' : null;
        if (!kind) return;
        if (kind === 'link') requestedTracks.add(pathname);
        const row = { injectedDelayMs: 0 };
        samples[kind].push(row);
        pending.set(request, { row, start: performance.now() });
    });
    const finish = (request, failed) => {
        const entry = pending.get(request);
        if (!entry) return;
        pending.delete(request);
        entry.row.ms = Math.round(performance.now() - entry.start);
        entry.row.failed = failed;
    };
    page.on('requestfinished', request => finish(request, false));
    page.on('requestfailed', request => finish(request, true));
    async function delayFirstLink(request) {
        if (!delayed || injected) return;
        injected = true;
        const { row } = pending.get(request);
        row.injectedDelayMs = 500;
        await delay(row.injectedDelayMs);
    }
    function takeRequests() {
        assert.equal(pending.size, 0, 'Unfinished playback requests');
        // The engine may prefetch the next track. Repeated resolution of the same
        // fixture track in one startup would be a separate request regression.
        assert.equal(samples.link.length, requestedTracks.size, 'Duplicate link lookup');
        requestedTracks.clear();
        return Object.fromEntries(Object.entries(samples).map(([kind, rows]) =>
            [kind, { count: rows.length, samples: rows.splice(0) }]));
    }
    return { delayFirstLink, takeRequests };
}

// Exercise computed styles after the startup measurements, including the older article markup.
async function verifyReducedMotion(page) {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await page.addStyleTag({ path: join(resources, 'static/card.css') });
    await page.evaluate(() => {
        document.body.insertAdjacentHTML('afterbegin', `
            <article class="ncm-card is-playing" data-ncm-card>
                <div class="ncm-pc__cover"><img alt=""></div>
                <button class="ncm-pc__play">Play</button>
            </article>
            <article class="ncm-card" data-music-card data-music-card-state="ready">
                <button class="ncm-card__play">Play</button>
            </article>`);
    });
    // Reach the controls by keyboard. A programmatic focus alone can hide the focus ring.
    async function checkFocus(selector) {
        const visible = await page.locator(selector).evaluate(el => {
            const css = getComputedStyle(el);
            return el.matches(':focus-visible') && css.outlineStyle !== 'none' && parseFloat(css.outlineWidth) > 0;
        });
        assert.ok(visible, 'Missing keyboard focus on ' + selector);
    }
    await page.locator('.ncm-card__play').focus();
    await page.keyboard.press('Shift+Tab');
    await checkFocus('.ncm-pc__play');
    await page.keyboard.press('Tab');
    await checkFocus('.ncm-card__play');
    await page.keyboard.press('Tab');
    await checkFocus('ncm-mini-player .disc');

    for (const selector of ['.ncm-pc__play', '.ncm-card__play', 'ncm-mini-player .disc', 'ncm-mini-player .play']) {
        const button = page.locator(selector);
        await button.hover();
        const background = () => button.evaluate(el => getComputedStyle(el).backgroundColor);
        const resting = await background();
        await page.mouse.down();
        try {
            assert.equal(await button.evaluate(el => getComputedStyle(el).transform), 'none', selector);
            assert.notEqual(await background(), resting, 'Missing press feedback on ' + selector);
        } finally {
            // Release away from the transport button so this check never pauses playback.
            if (selector === 'ncm-mini-player .play') await page.mouse.move(0, 0);
            await page.mouse.up();
        }
        await button.hover();
        assert.equal(await background(), resting, 'Press feedback stuck on ' + selector);
    }
    await page.locator('ncm-mini-player .panel').waitFor({ state: 'visible' });
    for (const selector of ['.ncm-pc__cover img', 'ncm-mini-player .grooves', 'ncm-mini-player .panel']) {
        const style = await page.locator(selector).evaluate(el => {
            const css = getComputedStyle(el);
            return [css.animationName, css.transform];
        });
        assert.deepEqual(style, ['none', 'none'], selector);
    }
}

async function verify(browser, mode, locale) {
    const context = await browser.newContext({ locale, serviceWorkers: 'block' });
    const page = await context.newPage();
    const surfaceFailure = ['failedView', 'failedQueue', 'offlineTools'].includes(mode);
    const lyricFailure = mode === 'lyricFailure';
    const embedded = surfaceFailure || lyricFailure || ['embedded', 'delayed', 'frameRetry'].includes(mode);
    const lyricReads = [];
    let unavailableReads = 0;
    const requestsProbe = embedded && playbackRequests(page, mode === 'delayed');
    if (embedded) await page.addInitScript(observePlayback);
    const reportPlayback = async scenario => {
        await page.waitForFunction(() => {
            const { media, initialTime } = window.playbackSample;
            return media?.isConnected && !media.paused && media.currentTime > initialTime;
        });
        await page.waitForLoadState('networkidle');
        const result = await page.evaluate(() => {
            const { start, startMs, playingMs, media, initialTime, interruptions, playingDuringInitialSeek = 0 } = window.playbackSample;
            return { start, end: 'HTMLMediaElement.playing', toPlayingMs: Math.round(playingMs - startMs),
                initialTime, playingDuringInitialSeek, advancedMs: Math.round((media.currentTime - initialTime) * 1000), interruptions };
        });
        const requests = requestsProbe.takeRequests();
        console.log(JSON.stringify({ stage: 'playback', scenario, locale, ...result,
            requestWindow: 'request to requestfinished/requestfailed', ...requests }));
        assert.equal(requests.link.samples.filter(row => row.injectedDelayMs).length, scenario === 'delayed' ? 1 : 0);
        assert.deepEqual(result.interruptions, [], 'Playback interrupted after playing');
        if (scenario === 'manualResume' || scenario === 'reloadResume') {
            assert.ok(result.initialTime >= 17.7, 'The deck started before the saved seek');
        }
        if (scenario === 'cold' || scenario === 'delayed') {
            assert.ok(requests.link.count && requests.audio.count, 'Missing cold playback requests');
        }
    };
    const errors = [];
    const scripts = new Map();
    let providers = 0;
    let catalogReads = 0;
    let frameReads = 0;
    let chunkReads = 0;
    const interruptedChunk = {
        failedView: /\/player-view-.+\.js$/,
        failedQueue: /\/ScratchpadQueue-.+\.js$/,
        failedSettings: /\/SettingsModal-.+\.js$/,
        offlineTools: /\/WallToolsDock-.+\.js$/,
    }[mode];
    page.setDefaultTimeout(15000);
    page.on('pageerror', () => errors.push('Uncaught page error'));
    await context.route('**/*', async route => {
        const url = new URL(route.request().url());
        if (url.origin !== origin) return route.abort();
        const path = url.pathname;
        if (interruptedChunk?.test(path) && (++chunkReads === 1 || mode === 'offlineTools')) return route.abort();
        if (path === '/') return route.fulfill({ contentType: 'text/html', body: host });
        if (path === '/music') {
            if (++frameReads === 1 && mode === 'frameRetry') {
                return route.fulfill({ status: 503, contentType: 'text/html', body: 'Unavailable' });
            }
            return route.fulfill({ contentType: 'text/html', body: shell });
        }
        if (path.startsWith(assets)) {
            const file = join(resources, 'static', path.slice(assets.length));
            if (/\.(js|css)$/.test(file)) {
                if (!existsSync(file)) errors.push('Missing script or stylesheet');
                else scripts.set(url.href, gzipSync(readFileSync(file), { level: 6 }).length);
            }
            if (existsSync(file)) return route.fulfill({ path: file });
        }
        if (path === '/audio.wav') {
            // Chromium needs a seekable resource to exercise the paused theme slider.
            const data = silentMinute();
            const range = /^bytes=(\d+)-(\d*)$/.exec(route.request().headers().range ?? '');
            const start = Number(range?.[1] ?? 0);
            const end = Math.min(Number(range?.[2] || data.length - 1), data.length - 1);
            if (start > end) {
                return route.fulfill({ status: 416, headers: { 'Content-Range': `bytes */${data.length}` } });
            }
            const headers = { 'Accept-Ranges': 'bytes' };
            if (range) headers['Content-Range'] = `bytes ${start}-${end}/${data.length}`;
            return route.fulfill({ status: range ? 206 : 200, headers,
                contentType: 'audio/wav', body: data.subarray(start, end + 1) });
        }
        if (path === '/music/v1/providers') {
            providers++;
            const source = lyricFailure ? {
                ...provider,
                capabilities: [...provider.capabilities, 'LYRICS'],
                operations: [...provider.operations, 'LYRICS'],
                lyricFormats: ['lrc', 'qrc'],
            } : provider;
            return route.fulfill({ json: { items: [source], ownerKey: 'guest' } });
        }
        if (path === '/music/v1/featured') return route.fulfill({ json: { items: [playlist] } });
        if (lyricFailure && path.startsWith('/music/v1/lyrics/')) {
            lyricReads.push(path.split('/').at(-1));
            return route.fulfill({ status: 502, json: { error: 'protocol_error', message: 'Fixture' } });
        }
        if (path.startsWith('/music/v1/play/')) {
            if (embedded) await requestsProbe.delayFirstLink(route.request());
            // Encoded QQ TRACK ref for the second fixture (itemId '2').
            if (lyricFailure && path === '/music/v1/play/AQECcXEAAAEy') {
                unavailableReads++;
                return route.fulfill({ json: { status: 'UNAVAILABLE', failure: { reason: 'TAKEN_DOWN' } } });
            }
            return route.fulfill({ json: {
                status: 'FULL', url: origin + '/audio.wav', actualQuality: 'STANDARD',
                expiresAt: new Date(Date.now() + 900000).toISOString(),
            } });
        }
        if (path.startsWith('/music/v1/catalog/')) {
            if (path.endsWith(playlist.encodedRef)) {
                catalogReads++;
                return route.fulfill({ json: { tracks, summary: playlist, hasMore: false } });
            }
            return route.fulfill({ json: tracks[0] });
        }
        if (path.startsWith('/apis/') || path.startsWith('/music/v1/')) {
            return route.fulfill({ json: { items: [], enabled: false } });
        }
        return route.fulfill({ status: 204 });
    });

    const measure = async stage => {
        await page.waitForLoadState('networkidle');
        const bytes = [...scripts.values()].reduce((a, b) => a + b, 0);
        console.log(JSON.stringify({ stage, locale, urls: scripts.size, gzipBytes: bytes, providers }));
        const files = [...scripts.keys()].map(url => new URL(url).pathname.split('/').at(-1));
        assert.deepEqual(files.filter(file => deferred.some(name => file.startsWith(name + '-'))), [],
            'A secondary feature was requested before being opened');
        const bundles = files.flatMap(file => {
            const match = /^(en|vi|in|_virtual_folia-locale-zh-TW)-.+\.js$/.exec(file);
            return match ? [match[1]] : [];
        });
        const selected = { 'id-ID': 'in', 'zh-TW': '_virtual_folia-locale-zh-TW' }[locale] ?? locale;
        assert.deepEqual(bundles, locale === 'zh-CN' ? [] : [selected], 'Unexpected first-screen language bundle');
        if (stage === 'embedded') {
            assert.deepEqual(files.filter(file => /^(player-view|Visualizer|nebbiaShaderWarmup)-/.test(file)), [],
                'A hidden player pulled in visual components');
        }
        for (const url of scripts.keys()) {
            if (url.includes(mini)) assert.equal(new URL(url).searchParams.get('v'), 'test',
                'An unversioned mini-player module can outlive the current build');
        }
        assert.ok(![...scripts.keys()].some(url => /\/(?:RemoteControl|Obs\w+Source)App-/.test(url)),
            'An auxiliary window was loaded on the main page');
        return bytes;
    };
    try {
        if (mode === 'features' || interruptedChunk) {
            // A returning listener can open the player controls without first-run onboarding.
            await page.addInitScript(() => localStorage.setItem('library_suite_prompt_seen', 'true'));
        }
        await page.goto(origin + (embedded ? '/' : '/music'));
        if (embedded) {
            if (mode === 'frameRetry') {
                await page.waitForFunction(() => window.MusicPlayer?.getState().phase === 'error');
                assert.equal(await page.locator('iframe').count(), 0);
                assert.equal(frameReads, 1);
                assert.equal(requestsProbe.takeRequests().link.count, 0);
                await page.evaluate(() => {
                    window.playbackSample = { start: 'MusicPlayer.toggle', startMs: performance.now(), interruptions: [] };
                    window.MusicPlayer.toggle();
                });
                await reportPlayback('frameRetry');
                assert.equal(frameReads, 2);
                assert.equal(catalogReads, 1);
                assert.deepEqual(errors, []);
                return;
            }
            await page.waitForFunction(() =>
                document.querySelector('iframe')?.ncmPlayback?.view().phase === 'playing');
            if (lyricFailure) {
                await reportPlayback('lyricFailure');
                const current = await page.evaluate(() => window.MusicPlayer.getState().current.ref);
                assert.equal(unavailableReads, 1, 'Missing unavailable neighbor prefetch');
                assert.deepEqual(lyricReads, [current], 'Unavailable neighbor requested lyrics');
                assert.deepEqual(errors, []);
                return;
            }
            if (mode === 'delayed') {
                await reportPlayback('delayed');
                assert.equal(providers, 1);
                assert.deepEqual(errors, []);
                return;
            }
            // Include the upstream idle visualizer prewarm window in the hidden-player budget.
            if (!surfaceFailure) {
                await page.waitForFunction(() => document.querySelector('iframe').contentWindow.performance.now() > 3500);
            }
            const initial = surfaceFailure ? 0 : await measure('embedded');
            await page.evaluate(() => {
                const frame = document.querySelector('iframe');
                const engine = frame.ncmPlayback;
                const playing = [...frame.contentDocument.querySelectorAll('audio')].find(a => !a.paused);
                if (!playing || engine.view().size !== 2) throw new Error('No playing deck or queue');
                const hooks = {};
                document.dispatchEvent(new CustomEvent('ncm:swup-ready', { detail: {
                    hooks: { on: (name, fn) => { hooks[name] = fn; }, before() {}, once() {} }, navigate() {},
                } }));
                const visit = open => hooks['page:view']({ meta: { ncmMusic: open }, to: { url: open ? '/music' : '/' } });
                window.fixture = { frame, engine, playing, time: playing.currentTime, visit };
                visit(true);
            });
            if (surfaceFailure) {
                const popup = page.frameLocator('iframe[data-ncm-folia-frame]');
                const retry = popup.getByRole('button', { name: /加载失败.*重新加载/ });
                if (mode === 'failedQueue') {
                    await popup.getByText('Fixture list', { exact: true }).first().waitFor();
                    await popup.getByTestId('scratchpad-handle').press('Enter');
                    await popup.getByRole('button', { name: /^播放队列/ }).first().press('Enter');
                    await retry.waitFor();
                    assert.equal(chunkReads, 1, 'Unexpected automatic retry');
                    await retry.click();
                    await popup.getByTestId('scratchpad-drawer').getByText('Song 2', { exact: true }).first().waitFor();
                    await retry.waitFor({ state: 'hidden' });
                    assert.equal(chunkReads, 2, 'Retry did not fetch a fresh module');
                } else {
                    const attempts = mode === 'offlineTools' ? 3 : 0;
                    for (let n = 1; n <= attempts; n++) {
                        await retry.waitFor();
                        assert.equal(chunkReads, n, 'Unexpected automatic retry');
                        await retry.click();
                    }
                    await popup.getByRole('alert').filter({ hasText: '刷新会中断播放' }).waitFor();
                    assert.equal(await retry.count(), 0);
                    assert.equal(chunkReads, 1 + attempts, 'Exceeded the manual retry limit');
                }
                await reportPlayback(mode);
                assert.ok(await page.evaluate(() => {
                    const { frame, engine, playing, time } = window.fixture;
                    return frame.ncmPlayback === engine && playing.isConnected && !playing.paused
                        && playing.currentTime > time && engine.view().size === 2 && engine.view().track.title === 'Song 1';
                }), 'Surface failure interrupted playback or discarded the queue');
                assert.equal(frameReads, 1);
                assert.equal(catalogReads, 1);
                assert.equal(providers, 1);
                assert.deepEqual(errors, []);
                return;
            }
            await page.waitForFunction(() => document.querySelector('dialog').open
                && window.fixture.frame.contentDocument.body.innerText.includes('Fixture list'));
            const expanded = await measure('expanded');
            assert.ok(expanded > initial, 'The hidden player already loaded the whole interface');
            await page.evaluate(() => {
                const { frame, engine, playing, time, visit } = window.fixture;
                visit(false);
                if (frame.ncmPlayback !== engine || !playing.isConnected || playing.paused
                    || playing.currentTime < time || engine.view().size !== 2 || engine.view().track.title !== 'Song 1') {
                    throw new Error('Swup replaced or interrupted playback');
                }
                visit(true);
                visit(false);
                if (frame.ncmPlayback !== engine || !playing.isConnected || playing.paused) {
                    throw new Error('A second visit interrupted playback');
                }
                window.fixture.afterVisit = playing.currentTime;
            });
            await page.waitForFunction(() => window.fixture.playing.currentTime > window.fixture.afterVisit);
            await reportPlayback('cold');
            await page.evaluate(() => window.MusicPlayer.pause());
            await page.waitForFunction(() => window.fixture.playing.paused
                && window.NcmThemePlayer.getSnapshot().phase === 'paused');
            await page.evaluate(() => window.NcmThemePlayer.seek(17.8));
            await page.waitForFunction(() => Math.abs(window.fixture.playing.currentTime - 17.8) < 0.1
                && !window.fixture.playing.seeking);
            assert.equal(await page.evaluate(() => window.fixture.playing.paused
                && window.MusicPlayer.getState().phase === 'paused'), true, 'Theme seek resumed playback');
            // A paused session should show its saved queue without loading the frame.
            assert.equal(providers, 1, 'Duplicate provider read on first boot');
            providers = 0;
            await page.reload();
            await page.waitForLoadState('networkidle');
            assert.equal(await page.evaluate(() => window.MusicPlayer.getState().phase), 'paused');
            assert.ok(Math.abs(await page.evaluate(() => window.NcmThemePlayer.getSnapshot().position) - 17.8) < 0.1,
                'Paused seek was lost during reload');
            assert.equal(await page.locator('iframe').count(), 0);
            requestsProbe.takeRequests();
            await page.evaluate(() => {
                window.playbackSample = { start: 'MusicPlayer.toggle', startMs: performance.now(), interruptions: [] };
                return window.MusicPlayer.toggle();
            });
            await page.waitForFunction(() => window.MusicPlayer.getState().phase === 'playing');
            await reportPlayback('manualResume');
            assert.equal(providers, 1, 'Duplicate provider read on manual resume');
            providers = 0;
            await page.reload();
            await page.waitForFunction(() => window.MusicPlayer?.getState().phase === 'playing');
            assert.equal(await page.evaluate(() => window.MusicPlayer.getState().queue.length), 2);
            await reportPlayback('reloadResume');
            assert.equal(catalogReads, 1, 'Resuming a saved queue reloaded its catalog');
            await verifyReducedMotion(page);
        } else {
            await page.waitForFunction(() => !document.querySelector('#app-splash')
                && document.body.innerText.includes('Fixture list'));
            if (mode === 'standalone') await measure('standalone');
            assert.equal(await page.evaluate(() => document.documentElement.lang), locale === 'id-ID' ? 'in' : locale);
            const text = await page.locator('body').innerText();
            for (const label of localizedLabels[locale]) {
                assert.ok(text.includes(label), `Missing ${locale} label ${label}`);
            }
            if (mode === 'features' || mode === 'failedSettings') {
                const openPad = () => page.getByTestId('scratchpad-handle').press('Enter');
                const drawer = page.getByTestId('scratchpad-drawer');
                const loaded = name => [...scripts.keys()].some(url => url.includes('/' + name + '-'));
                assert.ok(!loaded('SettingsModal') && !loaded('ScratchpadQueue'));
                if (mode === 'features') {
                    await openPad();
                    await page.getByRole('button', { name: /^播放队列/ }).first().press('Enter');
                    await drawer.getByText('Song 2', { exact: true }).first().waitFor();
                    assert.ok(loaded('ScratchpadQueue'));
                    await page.getByRole('button', { name: '展开整页' }).press('Enter');
                    await page.getByRole('button', { name: '收回侧栏' }).waitFor();
                    assert.ok(loaded('ScratchpadSheet') && loaded('ScratchpadCanvas'));
                    await page.getByRole('button', { name: '收回侧栏' }).press('Enter');
                    await page.locator('.scratchpad-drawer.is-expanded').waitFor({ state: 'detached' });
                    await page.getByRole('button', { name: '收起速记簿' }).press('Enter');
                    await drawer.waitFor({ state: 'hidden' });
                }
                assert.ok(!loaded('SettingsModal'));
                await page.locator('[title="选项"],[aria-label="选项"]').first().press('Enter');
                if (mode === 'failedSettings') {
                    await page.getByText('加载失败', { exact: true }).first().waitFor();
                    await openPad();
                    await drawer.waitFor();
                    await page.getByRole('button', { name: '收起速记簿' }).press('Enter');
                    await drawer.waitFor({ state: 'hidden' });
                    assert.equal(chunkReads, 1);
                    await page.locator('[title="选项"],[aria-label="选项"]').first().press('Enter');
                }
                await page.getByRole('dialog', { name: '设置' }).waitFor();
                assert.ok(loaded('SettingsModal'));
                if (mode === 'failedSettings') assert.equal(chunkReads, 2);
                console.log('Verified deferred UI', mode);
            }
        }
        assert.equal(providers, 1, 'Duplicate provider read');
        assert.deepEqual(errors, []);
    } finally {
        await context.close();
    }
}

const browser = await chromium.launch({ args: ['--autoplay-policy=no-user-gesture-required', '--mute-audio'] });
try {
    await verify(browser, 'embedded', 'zh-CN');
    await verify(browser, 'delayed', 'zh-CN');
    await verify(browser, 'lyricFailure', 'zh-CN');
    await verify(browser, 'frameRetry', 'zh-CN');
    for (const mode of ['failedView', 'failedQueue', 'offlineTools']) await verify(browser, mode, 'zh-CN');
    for (const locale of Object.keys(localizedLabels)) await verify(browser, 'standalone', locale);
    for (const mode of ['features', 'failedSettings']) await verify(browser, mode, 'zh-CN');
} finally {
    await browser.close();
}
