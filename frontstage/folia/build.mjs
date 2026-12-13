import { createHash } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import {
    cpSync, existsSync, mkdirSync, mkdtempSync, readdirSync,
    readFileSync, renameSync, rmSync, writeFileSync,
} from 'node:fs';
import { basename, dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { replayPatch } from './replayPatch.mjs';
import { optimizeFoliaAssets } from './optimizeAssets.mjs';

/**
 * 构建并打包固定版本的 folia-major (AGPL-3.0) Web 客户端。
 * 所有上游坐标、SHA-256、基础路径与共享输入统一从 ../build-manifest.json 读取（与 Gradle 共享）。
 *
 * 用法：
 *   node build.mjs                         完整构建并输出 static/folia + 轻量 AGPL 源码归档
 *   node build.mjs --check                 运行类型检查、Halo 适配层及上游补丁相关测试
 *   node build.mjs --check --player-resources <dir> 另用 Chromium 验证已打包的播放器
 *   node build.mjs --archive               仅生成并校验 AGPL 源码归档（不跑 vite build）
 *   node build.mjs --archive --include-upstream --out <dir> --archive-name <file>
 */
const directory = fileURLToPath(new URL('./', import.meta.url));
const pluginRoot = resolve(directory, '../..');
const manifestPath = resolve(directory, '../build-manifest.json');
const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));

const { repository, archiveUrlTemplate, revision, sha256, license, nodeRequirement } = manifest.upstream;
const upstreamUrl = archiveUrlTemplate.replace('{revision}', revision);
const basePath = manifest.build.basePath;
const placeholders = manifest.build.entryPlaceholders ?? [];

const buildDir = resolve(pluginRoot, 'build/folia');
const cacheDir = join(buildDir, 'downloads');
const outputDir = join(buildDir, 'resources');
const archivePath = join(cacheDir, `${revision}.tar.gz`);
const patchFile = join(directory, 'upstream.patch');
const adapterDir = join(directory, 'adapter');

const cleanEnv = Object.fromEntries(
    Object.entries(process.env).filter(([key]) =>
        !/^(?:VITE_|FOLIA_|VERCEL_|ELECTRON$|REQUIRE_COMMIT_NAME$)/.test(key)),
);

function run(command, args, cwd, env = cleanEnv) {
    const result = spawnSync(command, args, { cwd, env, stdio: 'inherit' });
    if (result.status !== 0) {
        throw result.error ?? new Error(`${command} ${args.join(' ')} exited with ${result.status}`);
    }
}

function sha256Of(file) {
    return createHash('sha256').update(readFileSync(file)).digest('hex');
}

function validArchive(file) {
    return existsSync(file) && sha256Of(file) === sha256;
}

function globToRegex(glob) {
    const escaped = glob.replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*');
    return new RegExp(`^${escaped}$`);
}

function collectGeneratedModels(destDir) {
    mkdirSync(destDir, { recursive: true });
    const modelsDir = resolve(pluginRoot, manifest.inputs.generatedModelsDir);
    if (!existsSync(modelsDir)) return 0;
    const matchers = (manifest.inputs.generatedModelGlobs ?? []).map(globToRegex);
    let copied = 0;
    for (const name of readdirSync(modelsDir)) {
        if (matchers.some(re => re.test(name))) {
            cpSync(join(modelsDir, name), join(destDir, name));
            copied++;
        }
    }
    return copied;
}

function buildSourceNotice(targetDir, upstreamLicensePath, includeUpstream) {
    mkdirSync(targetDir, { recursive: true });
    cpSync(upstreamLicensePath, join(targetDir, 'LICENSE'));
    writeFileSync(join(targetDir, 'SOURCE.txt'), [
        `Folia Web (${license}) · Halo multi-provider adaptation`,
        `Upstream repository: ${repository}`,
        `Pinned commit: ${revision}`,
        `Upstream archive URL: ${upstreamUrl}`,
        `Upstream archive SHA-256: ${sha256}`,
        `Included upstream tarball: ${includeUpstream ? 'yes' : 'no'}`,
        'Full offline source archive: https://github.com/sky121666/halo-plugin-ncm/releases',
        `Node requirement: ${nodeRequirement}`,
        `Base path: ${basePath}`,
        '',
        manifest.archive.offlineNote,
        '',
    ].join('\n'));
}

function writeSourceBundle(sourceOutDir, workDir, modelsDir, upstreamLicensePath, projectDir, options = {}) {
    mkdirSync(sourceOutDir, { recursive: true });
    const bundleStage = join(workDir, 'source-bundle-root');
    mkdirSync(join(bundleStage, 'frontstage/folia'), { recursive: true });

    // 保留脚本实际依赖的相对目录结构，解压到空目录后可直接 `node frontstage/folia/build.mjs`
    cpSync(manifestPath, join(bundleStage, 'frontstage/build-manifest.json'));
    cpSync(join(directory, 'build.mjs'), join(bundleStage, 'frontstage/folia/build.mjs'));
    const optimizerPath = join(directory, 'optimizeAssets.mjs');
    if (existsSync(optimizerPath)) cpSync(optimizerPath, join(bundleStage, 'frontstage/folia/optimizeAssets.mjs'));
    cpSync(join(directory, 'replayPatch.mjs'), join(bundleStage, 'frontstage/folia/replayPatch.mjs'));
    cpSync(patchFile, join(bundleStage, 'frontstage/folia/upstream.patch'));
    if (existsSync(adapterDir)) cpSync(adapterDir, join(bundleStage, 'frontstage/folia/adapter'), { recursive: true });
    const testsDir = join(directory, 'tests');
    if (existsSync(testsDir)) cpSync(testsDir, join(bundleStage, 'frontstage/folia/tests'), { recursive: true });

    for (const rel of manifest.inputs.sharedMiniPlayerFiles ?? []) {
        const abs = resolve(pluginRoot, rel);
        if (existsSync(abs)) {
            const target = join(bundleStage, rel);
            mkdirSync(dirname(target), { recursive: true });
            cpSync(abs, target);
        }
    }
    const brandMark = resolve(pluginRoot, manifest.inputs.brandMark);
    if (existsSync(brandMark)) {
        const target = join(bundleStage, manifest.inputs.brandMark);
        mkdirSync(dirname(target), { recursive: true });
        cpSync(brandMark, target);
    }
    const modelsTarget = join(bundleStage, manifest.inputs.generatedModelsDir);
    mkdirSync(modelsTarget, { recursive: true });
    cpSync(modelsDir, modelsTarget, { recursive: true });

    if (projectDir) {
        const lockFile = join(projectDir, 'package-lock.json');
        if (existsSync(lockFile)) {
            cpSync(lockFile, join(bundleStage, 'upstream-package-lock.json'));
        }
    }
    const includeUpstream = Boolean(options.includeUpstream ?? manifest.archive.includeUpstreamTarball);
    const archiveFilename = options.archiveName || manifest.archive.filename;
    if (includeUpstream && existsSync(archivePath)) {
        const dlTarget = join(bundleStage, 'build/folia/downloads');
        mkdirSync(dlTarget, { recursive: true });
        cpSync(archivePath, join(dlTarget, basename(archivePath)));
    }

    buildSourceNotice(bundleStage, upstreamLicensePath, includeUpstream);

    run('tar', ['-czf', join(sourceOutDir, archiveFilename), '-C', bundleStage, '.'],
        workDir, { ...cleanEnv, COPYFILE_DISABLE: '1' });
    cpSync(join(bundleStage, 'LICENSE'), join(sourceOutDir, 'LICENSE.txt'));
    cpSync(join(bundleStage, 'SOURCE.txt'), join(sourceOutDir, 'SOURCE.txt'));
}

function ensureUpstreamArchive(workDir) {
    if (validArchive(archivePath)) return;
    if (existsSync(archivePath)) {
        throw new Error(`Cached upstream archive SHA-256 mismatch: expected ${sha256}, got ${sha256Of(archivePath)}`);
    }
    const download = join(workDir, 'upstream.tar.gz');
    run('curl', [
        '--fail', '--silent', '--show-error', '--location', '--retry', '2', '--max-time', '180',
        '--output', download, upstreamUrl,
    ], workDir);
    const actual = sha256Of(download);
    if (actual !== sha256) {
        throw new Error(`Downloaded upstream archive SHA-256 mismatch: expected ${sha256}, got ${actual}`);
    }
    renameSync(download, archivePath);
}

function stageProject(workDir, modelsDir) {
    const project = join(workDir, 'upstream');
    mkdirSync(project);
    run('tar', ['-xzf', archivePath, '--strip-components=1', '-C', project], workDir);
    const patchedTests = replayPatch(project, patchFile, cleanEnv);
    if (existsSync(adapterDir)) {
        cpSync(adapterDir, join(project, 'src/halo'), { recursive: true });
    }
    for (const rel of manifest.inputs.sharedMiniPlayerFiles ?? []) {
        const abs = resolve(pluginRoot, rel);
        if (existsSync(abs)) {
            mkdirSync(join(project, 'src/halo'), { recursive: true });
            cpSync(abs, join(project, 'src/halo', basename(abs)));
        }
    }
    cpSync(modelsDir, join(project, 'src/halo/generated'), { recursive: true });
    return { project, patchedTests };
}

const cliArgs = process.argv.slice(2);
function readArgValue(flag) {
    const idx = cliArgs.indexOf(flag);
    if (idx === -1) return null;
    const value = cliArgs[idx + 1];
    if (!value || value.startsWith('--')) {
        throw new Error(`Missing value for ${flag}`);
    }
    return value;
}

const modeArchiveOnly = cliArgs.includes('--archive');
const modeCheck = cliArgs.includes('--check');
const playerResources = readArgValue('--player-resources');
if (playerResources && !modeCheck) throw new Error('--player-resources requires --check');
const includeUpstreamOverride = cliArgs.includes('--include-upstream');
const archiveOutOverride = readArgValue('--out');
const archiveNameOverride = readArgValue('--archive-name');
const archiveOptions = {
    includeUpstream: includeUpstreamOverride || Boolean(manifest.archive.includeUpstreamTarball),
    archiveName: archiveNameOverride || manifest.archive.filename,
};

function build(workDir) {
    ensureUpstreamArchive(workDir);
    const modelsDir = join(workDir, 'api-models');
    collectGeneratedModels(modelsDir);

    const { project, patchedTests } = stageProject(workDir, modelsDir);
    const upstreamLicense = join(project, 'LICENSE');

    if (modeArchiveOnly) {
        const out = archiveOutOverride
            ? resolve(archiveOutOverride)
            : join(outputDir, 'static/folia/source');
        if (!archiveOutOverride) {
            rmSync(out, { recursive: true, force: true });
        }
        writeSourceBundle(out, workDir, modelsDir, upstreamLicense, project, archiveOptions);
        console.log(`AGPL source archive verified and written to ${out}`);
        return;
    }

    run('npm', ['ci', '--include=dev', '--ignore-scripts', '--no-audit', '--no-fund', '--prefer-offline'], project);

    if (modeCheck) {
        const testsDir = join(directory, 'tests');
        run(process.execPath, ['--test', join(testsDir, 'replayPatch.test.mjs')], project);
        cpSync(testsDir, join(project, 'test/unit/halo'), { recursive: true });
        const filters = new Set([
            'test/unit/halo',
            ...patchedTests,
            'test/unit/onlinePlayback.test.ts',
            'test/unit/playback/currentSongPlaySong.test.ts',
            'test/unit/playback/playbackNeighbors.test.ts',
            'test/unit/library/inactiveSurfaceFocus.test.ts',
            'test/unit/i18n',
            'test/unit/command-palette/commandSearchIndex.test.ts',
            'test/unit/command-palette/commandRegistryContract.test.ts',
            'test/unit/command-palette/commandPinyinDictionary.test.ts',
            'test/unit/login/loginHostState.test.ts',
            'test/unit/login/loginWindowDom.test.ts',
            'test/unit/scratchpad',
            'test/unit/settings/settingsNavigationFaults.test.ts',
            'test/unit/hifi/sourceSpec.test.ts',
            'test/unit/services/localMusicService.test.ts',
            'test/unit/utils/metadataParserTypeHint.test.ts',
        ]);
        // Vitest 在其他筛选项命中时会静默忽略升级后已移走的路径。
        for (const filter of filters) {
            if (!existsSync(join(project, filter))) throw new Error(`Missing Folia test path: ${filter}`);
        }
        run('npm', ['run', 'typecheck'], project);
        run('npm', ['test', '--', ...filters], project);
        if (playerResources) {
            run('node', ['test/unit/halo/verifyPlayer.mjs', resolve(playerResources)], project);
        }
        console.log(`folia-major check passed at ${revision.slice(0, 12)}`);
    } else {
        optimizeFoliaAssets(project, workDir);

        const buildEnv = {
            ...cleanEnv,
            FOLIA_BASE_PATH: basePath,
            // Halo registers its own providers. The standalone Web adapters would never run here.
            FOLIA_BUNDLED_SOURCES: '',
            VITE_LIBRARY_INITIAL_SUITE: 'grid',
            FOLIA_DISABLE_PWA: manifest.build.disablePwa ? '1' : '0',
            VERCEL_GIT_COMMIT_SHA: revision,
            VERCEL_GIT_COMMIT_REF: 'main',
        };
        run('npx', ['vite', 'build', '--base', basePath, '--logLevel', 'warn'], project, buildEnv);

        const staging = join(workDir, 'resources');
        const assets = join(staging, 'static/folia');
        const privateEntry = join(staging, 'folia');
        const dist = join(project, 'dist');
        const ignored = new Set([
            'index.html',
            'CNAME',
            'folia-cover-sw.js',
            'runtime-config.js',
            'sw.js',
            'registerSW.js',
            'icon.svg.bak',
            'stage-client.html',
            'mod-export.html',
        ]);
        const index = readFileSync(join(dist, 'index.html'), 'utf8');
        for (const token of placeholders) {
            if (!index.includes(token)) {
                throw new Error(`Missing required placeholder ${token} in built index.html`);
            }
        }
        if (!index.includes(`${basePath}assets/`) || /registerSW|<script[^>]+src="https?:/.test(index)) {
            throw new Error('Invalid Folia HTML entry (unexpected external script, registerSW, or base path)');
        }
        cpSync(dist, assets, { recursive: true, filter: file => !ignored.has(basename(file)) });
        mkdirSync(privateEntry, { recursive: true });
        writeFileSync(join(privateEntry, 'index.html'), index);

        writeSourceBundle(join(assets, 'source'), workDir, modelsDir, upstreamLicense, project, archiveOptions);
        rmSync(outputDir, { recursive: true, force: true });
        renameSync(staging, outputDir);
        console.log(`folia-major packaged at ${revision.slice(0, 12)}`);
    }
}

mkdirSync(cacheDir, { recursive: true });
const workDir = mkdtempSync(join(buildDir, 'stage-'));
try {
    build(workDir);
} finally {
    rmSync(workDir, { recursive: true, force: true });
}
