// AGPL-3.0 · Bridge Folia AI theme generation & lyric segmentation to Halo ai-foundation endpoints

import type { DualTheme, Theme } from '../types';
import { getHaloRuntimeConfig, HaloApiError, haloFetchJson, hasHaloRuntimeConfig } from './haloApi';
import { getActivePrivacyScope } from './haloPrivacyScope';

interface HaloAiStatusDto {
    enabled?: boolean;
    runtimePresent?: boolean;
    available?: boolean;
    dailyCallLimit?: number;
    usedToday?: number;
}

interface RawPalette {
    name?: string;
    description?: string;
    backgroundColor?: string;
    primaryColor?: string;
    accentColor?: string;
    secondaryColor?: string;
}

interface HaloAiThemeResponse {
    light?: RawPalette;
    dark?: RawPalette;
    wordColors?: Array<{ word: string; color: string }>;
    lyricsIcons?: string[];
}

interface HaloAiSegmentationResponse {
    lines?: Array<string[] | null>;
}

let cachedAvailable: boolean | null = null;
let statusAbort: AbortController | null = null;

function isHaloUserAuthenticated(): boolean {
    const scope = getActivePrivacyScope();
    if (scope.ownerKey !== 'guest') return true;
    if (scope.generation > 0) return false;
    return getHaloRuntimeConfig().authenticated;
}

export function isHaloAiAvailable(): boolean {
    if (!hasHaloRuntimeConfig()) return false;
    if (!isHaloUserAuthenticated()) return false;
    const cfg = getHaloRuntimeConfig();
    return cachedAvailable !== null ? cachedAvailable : cfg.aiAvailable;
}

export async function refreshHaloAiStatus(): Promise<boolean> {
    if (!hasHaloRuntimeConfig()) return false;
    if (!isHaloUserAuthenticated()) {
        cachedAvailable = false;
        return false;
    }
    const cfg = getHaloRuntimeConfig();
    statusAbort?.abort();
    const ctrl = new AbortController();
    statusAbort = ctrl;
    try {
        const res = await haloFetchJson<HaloAiStatusDto>(`${cfg.publicApiBase}/ai-status`, {
            cache: 'no-store',
            signal: ctrl.signal,
        });
        const next = res.available === true;
        cachedAvailable = next;
        return next;
    } catch {
        cachedAvailable = false;
        return false;
    } finally {
        if (statusAbort === ctrl) statusAbort = null;
    }
}

export function resetHaloAiAvailability(): void {
    statusAbort?.abort();
    statusAbort = null;
    cachedAvailable = false;
}

function normalizePalette(
    raw: RawPalette | undefined,
    fallback: { name: string; bg: string; primary: string; accent: string; secondary: string },
    wordColors?: Array<{ word: string; color: string }>,
    lyricsIcons?: string[],
): Theme {
    return {
        name: typeof raw?.name === 'string' && raw.name.trim() ? raw.name.trim() : fallback.name,
        description: typeof raw?.description === 'string' ? raw.description : undefined,
        backgroundColor: typeof raw?.backgroundColor === 'string' ? raw.backgroundColor : fallback.bg,
        primaryColor: typeof raw?.primaryColor === 'string' ? raw.primaryColor : fallback.primary,
        accentColor: typeof raw?.accentColor === 'string' ? raw.accentColor : fallback.accent,
        secondaryColor: typeof raw?.secondaryColor === 'string' ? raw.secondaryColor : fallback.secondary,
        fontStyle: 'sans',
        animationIntensity: 'normal',
        wordColors: Array.isArray(wordColors) ? wordColors : undefined,
        lyricsIcons: Array.isArray(lyricsIcons) ? lyricsIcons : undefined,
        provider: 'halo-ai-foundation',
    };
}

function friendlyAiError(err: unknown, fallback: string): Error {
    if (err instanceof HaloApiError) {
        if (err.status === 401) return new Error('请先登录 Halo 账号后使用音乐 AI 功能');
        if (err.status === 429) {
            cachedAvailable = false;
            return new Error('今日全站音乐 AI 额度已用完，请明日再试');
        }
        if (err.status === 503) {
            cachedAvailable = false;
            return new Error('站点未启用音乐 AI 或未配置 ai-foundation 语言模型');
        }
        return new Error(err.message || fallback);
    }
    return err instanceof Error ? err : new Error(fallback);
}

export async function requestHaloAiTheme(
    lyricsText: string,
    options?: { isPureMusic?: boolean; songTitle?: string },
    signal?: AbortSignal,
): Promise<DualTheme> {
    if (!isHaloUserAuthenticated()) {
        throw new Error('请先登录 Halo 账号后生成 AI 主题');
    }
    const cfg = getHaloRuntimeConfig();
    try {
        const res = await haloFetchJson<HaloAiThemeResponse>(`${cfg.publicApiBase}/ai-themes`, {
            method: 'POST',
            body: JSON.stringify({
                title: options?.songTitle ?? '',
                snippet: (lyricsText ?? '').slice(0, 3000),
                pureMusic: options?.isPureMusic === true,
            }),
            signal,
        });
        return {
            light: normalizePalette(
                res.light,
                { name: '晨光', bg: '#f4f4f0', primary: '#1f2328', accent: '#2563eb', secondary: '#57606a' },
                res.wordColors,
                res.lyricsIcons,
            ),
            dark: normalizePalette(
                res.dark,
                { name: '夜幕', bg: '#14171d', primary: '#eef2f6', accent: '#60a5fa', secondary: '#9aa4b2' },
                res.wordColors,
                res.lyricsIcons,
            ),
        };
    } catch (err) {
        throw friendlyAiError(err, 'AI 主题生成失败');
    }
}

export async function requestHaloAiSegmentation(
    lines: string[],
    signal?: AbortSignal,
): Promise<Array<string[] | null>> {
    if (!isHaloUserAuthenticated()) {
        throw new Error('请先登录 Halo 账号后使用 AI 歌词分词');
    }
    const cfg = getHaloRuntimeConfig();
    try {
        const res = await haloFetchJson<HaloAiSegmentationResponse>(`${cfg.publicApiBase}/ai-segmentations`, {
            method: 'POST',
            body: JSON.stringify({ lines }),
            signal,
        });
        if (!Array.isArray(res.lines)) {
            throw new Error('AI 分词返回格式无效');
        }
        return res.lines;
    } catch (err) {
        throw friendlyAiError(err, 'AI 歌词分词失败');
    }
}
