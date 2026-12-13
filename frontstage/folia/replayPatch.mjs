import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

// GNU patch 会将前后上下文不等长的段判为需要 fuzz，即使每行都匹配。
// 仅对报告 fuzz 的段核对应用后的全部行（含未修改的上下文），不依赖工具的容差。
function matchesResult(project, file, hunk, start) {
    const [header, ...body] = hunk.split(/\r?\n/);
    const range = header.match(/^@@ -[\d,]+ \+\d+(?:,(\d+))? @@/);
    if (!range) return false;
    const count = Number(range[1] ?? 1);
    const expected = body.filter(line => !/^[-\\]/.test(line)).slice(0, count);
    const actual = readFileSync(join(project, file), 'utf8').split(/\r?\n/);
    return expected.length === count && expected.every((line, index) => line.slice(1) === actual[start - 1 + index]);
}

export function replayPatch(project, patchFile, env) {
    const patch = readFileSync(patchFile, 'utf8');
    if (!patch.trim()) throw new Error(`Empty upstream patch: ${patchFile}`);

    // BSD patch 默认连偏移也不显示。用 C locale 读取 BSD / GNU 的详细输出。
    const result = spawnSync('patch', ['-p1', '--batch', '--forward', '--verbose', '-i', patchFile], {
        cwd: project, env: { ...env, LC_ALL: 'C' }, encoding: 'utf8',
    });
    if (result.error) throw result.error;
    const hunks = patch.split(/^(?=@@ )/m).slice(1);
    let seen = 0;
    let file = patchFile;
    const errors = [];
    for (const line of result.stdout.split(/\r?\n/)) {
        if (line.startsWith('|+++ b/')) file = line.slice(7).split('\t')[0];
        if (!line.startsWith('Hunk #')) continue;
        const hunk = hunks[seen++];
        if (/^Hunk #\d+ succeeded at \d+\.$/.test(line)) continue;
        const fuzzy = line.match(/^Hunk #\d+ succeeded at (\d+) with fuzz/);
        if (fuzzy && !line.includes('offset') && hunk && matchesResult(project, file, hunk, Number(fuzzy[1]))) {
            continue;
        }
        errors.push(`${file}: ${line}`);
    }
    if (result.status !== 0 || errors.length) {
        const details = errors.length ? errors.join('\n') : result.stdout;
        throw new Error(`upstream.patch replay failed:\n${details}\n${result.stderr}`);
    }
    if (seen !== hunks.length || !seen) {
        throw new Error(`upstream.patch: patch reported ${seen} of ${hunks.length} hunks`);
    }
    return Array.from(patch.matchAll(/^\+\+\+ b\/(test\/unit\/.+\.test\.ts)\r?$/gm), match => match[1]);
}
