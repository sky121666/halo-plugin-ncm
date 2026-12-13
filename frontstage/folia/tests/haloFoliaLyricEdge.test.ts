// AGPL-3.0 · lyric mapping edge cases for the five-source catalog.
import { describe, expect, it } from 'vitest';
import { parseHaloBackendLyrics } from '../../../src/halo/haloSourceAdapter';

describe('Halo lyric mapping edge cases', () => {
    it('returns an empty, non-instrumental result for an empty track document', async () => {
        await expect(parseHaloBackendLyrics('fnmusic', { tracks: [] })).resolves.toMatchObject({
            lyrics: null, mainText: null, wordByWordText: null, translationText: null,
            romanizationText: null, isPureMusic: false,
        });
    });

    it('honors pureMusic even when a main track is present', async () => {
        const result = await parseHaloBackendLyrics('qq', {
            pureMusic: true,
            tracks: [{ language: 'und', role: 'main', format: 'lrc', content: '[00:01.00]Ignored' }],
        });
        expect(result.isPureMusic).toBe(true);
        expect(result.lyrics).toBeNull();
        expect(result.mainText).toBe('[00:01.00]Ignored');
    });

    it('uses fallbackText when the main track content is empty or whitespace-only', async () => {
        for (const content of ['', '   ']) {
            const result = await parseHaloBackendLyrics('kugou', {
                tracks: [{ language: 'und', role: 'main', format: 'lrc', content, fallbackText: '[00:02.00]Fallback line' }],
            });
            expect(result.mainText).toBe('[00:02.00]Fallback line');
            expect(result.lyrics?.lines.length).toBeGreaterThan(0);
        }
    });

    it('uses fallbackText for a word-by-word track with empty content', async () => {
        const result = await parseHaloBackendLyrics('qq', {
            tracks: [{ language: 'und', role: 'main', format: 'qrc', content: '', fallbackText: '[1000,500]Word(1000,500)' }],
        });
        expect(result.wordByWordText).toContain('[1000,500]');
        expect(result.lyrics).not.toBeNull();
    });

    it('maps translation and romanization companions for a plain LRC main track', async () => {
        const result = await parseHaloBackendLyrics('subsonic', {
            tracks: [
                { language: 'und', role: 'main', format: 'lrc', content: '[00:01.00]Hello' },
                { language: 'zh', role: 'translation', format: 'lrc', content: '[00:01.00]你好' },
                { language: 'und', role: 'romanization', format: 'lrc', content: '[00:01.00]Ni hao' },
            ],
        });
        expect(result.translationText).toContain('你好');
        expect(result.romanizationText).toContain('Ni hao');
        expect(result.lyrics?.lines[0]).toMatchObject({ fullText: 'Hello' });
    });

    it('parses a QRC word-by-word track without a separate main track', async () => {
        const result = await parseHaloBackendLyrics('qq', {
            tracks: [{ language: 'und', role: 'main', format: 'qrc', content: '[1000,500]Word(1000,500)' }],
        });
        expect(result.wordByWordText).toContain('[1000,500]');
        expect(result.lyrics).not.toBeNull();
    });
});
