import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { parseAst } from 'vite';

// Check both boundaries without treating TypeScript-only imports as JS dependencies.
// verifyPlayer.mjs also checks the emitted files and real first-screen network requests.
const hosts = [
    ['./dialogs/AppDialogs', ['../../modal/SettingsModal', '../../modal/lyric-match/LyricMatchDialog']],
    ['./overlays/AppOverlays', ['../../DevDebugOverlay', '../../debug/MemoryMonitorWindow']],
    ['../login/LoginHost', ['./window/LoginScreen']],
    ['./scratchpad/ScratchpadHost', [
        './ScratchpadSheet', './ScratchpadCanvas', './ScratchpadHistory',
        './ScratchpadQueue', './ScratchpadComments', './ScratchpadOverview',
    ]],
] as const;

function imports(name: string) {
    const file = new URL('../../../src/components/app/' + name + '.tsx', import.meta.url);
    const source = readFileSync(file, 'utf8');
    const root = parseAst(source, { lang: 'tsx' });
    const eager = root.body.flatMap(node => {
        if (node.type !== 'ImportDeclaration' || ('importKind' in node && node.importKind === 'type')) return [];
        return [node.source.value];
    });
    const lazy = [...source.matchAll(/\bimport\(\s*['"]([^'"]+)['"]\s*\)/g)].map(m => m[1]);
    return { eager, lazy };
}

describe('player loading boundaries', () => {
    it('leaves visible hosts out of the hidden audio engine', () => {
        const { eager, lazy } = imports('lazySurfaces');
        for (const [host] of hosts) {
            expect(lazy).toContain(host);
            expect(eager).not.toContain(host);
        }
    });

    for (const [host, features] of hosts) {
        it(host + ' loads secondary features only on demand', () => {
            const { eager, lazy } = imports(host);
            for (const feature of features) {
                expect(lazy).toContain(feature);
                expect(eager).not.toContain(feature);
            }
        });
    }
});
