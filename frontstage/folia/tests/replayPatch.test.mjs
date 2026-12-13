import assert from 'node:assert/strict';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { replayPatch } from '../replayPatch.mjs';

const file = 'test/unit/example.test.ts';
const source = 'a\nb\nc\nd\ne\nf\ng\n';
const diff = `--- a/${file}
+++ b/${file}
@@ -1,7 +1,7 @@
 a
 b
 c
-d
+D
 e
 f
 g
`;

function fixture(t, input, patch = diff) {
    const project = mkdtempSync(join(tmpdir(), 'folia-replay-'));
    t.after(() => rmSync(project, { recursive: true, force: true }));
    mkdirSync(join(project, 'test/unit'), { recursive: true });
    writeFileSync(join(project, file), input);
    const patchFile = join(project, 'upstream.patch');
    writeFileSync(patchFile, patch);
    return () => replayPatch(project, patchFile, process.env);
}

test('replays successive edits to one file and identifies patched unit tests', t => {
    const replay = fixture(t, source, diff + diff.replace('-d\n+D', '-D\n+X'));
    assert.deepEqual([...new Set(replay())], [file]);
});

test('rejects a displaced match and reports its file and hunk', t => {
    assert.throws(fixture(t, 'extra\n' + source), /example\.test\.ts: Hunk #1 .*offset 1 line/);
});

test('rejects a mismatch on the outer context line even when fuzz would work', t => {
    assert.throws(fixture(t, source.replace('a', 'A')), /example\.test\.ts: Hunk #1 .*?(failed|fuzz)/i);
});

test('rejects an empty patch', t => {
    assert.throws(fixture(t, source, '\n'), /Empty upstream patch/);
});

test('accepts unequal context lengths only when the full result matches', t => {
    const asymmetric = diff.replaceAll('1,7', '1,6').replace(' g\n', '');
    assert.deepEqual(fixture(t, source, asymmetric)(), [file]);
    assert.throws(fixture(t, source.replace('a', 'A'), asymmetric), /example\.test\.ts: Hunk #1/);
});
