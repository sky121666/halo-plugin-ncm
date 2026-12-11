import { detectTimedLyricFormat } from '../../../utils/lyrics/formatDetection';
import { extractNeteaseLyricPayload } from '../../../utils/lyrics/neteaseProcessing';
import { parseLyricsByFormat } from '../../../utils/lyrics/parserCore';
import { ensureLyricDataRenderHints } from '../../../utils/lyrics/renderHints';
import type { BackendLyricTrackDto, HaloLyricPolicy } from '../../haloSourcePolicy';

// NetEase pairs line-timed and word-timed companions and can supply chorus ranges on its own.
function companions(tracks: BackendLyricTrackDto[], role: 'translation' | 'romanization') {
    const sideTracks = tracks.filter(track => track.role === role && track.content?.trim());
    const line = sideTracks.find(track => track.appliesTo !== 'wordByWord' && track.format?.toLowerCase() !== 'yrc');
    // Older servers emitted the line variant first and appended the word-timed variant.
    const word = sideTracks.find(track => track.appliesTo === 'wordByWord') ?? sideTracks.find(track => track !== line);
    return { line: line?.content ?? null, word };
}

function companionForParser(track: BackendLyricTrackDto): string {
    if (track.format?.toLowerCase() !== 'yrc') return track.content;
    // Folia pairs YRC's companions by LRC timestamp. Project each YRC companion line while keeping its raw text.
    return track.content.replace(/^\[(\d+),\d+\](.*)$/gm, (line, start: string, content: string) => {
        const ms = Number(start);
        if (!Number.isSafeInteger(ms)) return line;
        const minutes = String(Math.floor(ms / 60000)).padStart(2, '0');
        const seconds = String(Math.floor(ms / 1000) % 60).padStart(2, '0');
        const fraction = String(ms % 1000).padStart(3, '0');
        return `[${minutes}:${seconds}.${fraction}]${content.replace(/\(\d+,\d+,\d+\)/g, '')}`;
    });
}

export const neteaseLyrics: HaloLyricPolicy = {
    normalizeId(id) {
        const text = String(id).trim();
        if (!/^\d+$/.test(text)) return null;
        const value = Number(text);
        return Number.isSafeInteger(value) && value > 0 ? String(value) : null;
    },
    invalidIdMessage: 'Invalid NetEase lyric song id',
    prepare(tracks, mainText, wordByWordText, wordByWordFormat) {
        const translation = companions(tracks, 'translation');
        const romanization = companions(tracks, 'romanization');
        const yrcInMain = !wordByWordText && Boolean(mainText && /^\[\d+,\d+\]\(\d+,\d+,\d+\)/m.test(mainText));
        const yrc = wordByWordFormat === 'yrc' && wordByWordText ? wordByWordText : yrcInMain ? mainText : null;
        return {
            raw: () => ({
                type: 'netease',
                ...(yrc ? { yrc: { lyric: yrc } } : {}),
                ...(mainText && !yrcInMain ? { lrc: { lyric: mainText } } : {}),
                ...(translation.line ? { tlyric: { lyric: translation.line } } : {}),
                ...(romanization.line ? { romalrc: { lyric: romanization.line } } : {}),
                ...(translation.word ? { ytlrc: { lyric: companionForParser(translation.word) } } : {}),
                ...(romanization.word ? { yromalrc: { lyric: companionForParser(romanization.word) } } : {}),
                pureMusic: false,
            }),
            translationText: translation.line,
            romanizationText: romanization.line,
            parsedTranslationText: yrc ? translation.word?.content : undefined,
            parsedRomanizationText: yrc ? romanization.word?.content : undefined,
        };
    },
    parseWithoutWorker(source) {
        if (source.type !== 'netease') return null;
        const { yrcLrc, mainLrc, transLrc, romanizationLrc } = extractNeteaseLyricPayload(source);
        const yrc = yrcLrc?.trim();
        const lrc = mainLrc?.trim();
        const trans = transLrc ?? '';
        const roma = romanizationLrc ?? '';
        if (yrc) {
            const parsed = parseLyricsByFormat('yrc', yrc, trans, {}, roma);
            parsed.isWordByWord = true;
            return ensureLyricDataRenderHints(parsed);
        }
        return lrc
            ? ensureLyricDataRenderHints(parseLyricsByFormat(detectTimedLyricFormat(lrc), lrc, trans, {}, roma))
            : null;
    },
    chorusWithoutLines: true,
};
