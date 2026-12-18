import { expect, it, vi } from 'vitest';
import { getLyricProviderLabel } from '@/utils/lyrics/lyricSourceLabels';

vi.mock('@/i18n/config', () => ({ default: { t: (key: string) => key } }));
vi.mock('@/utils/lyrics/lyricSources', () => ({
    isLyricProviderSource: (id: string) => id === 'amll' || id === 'qq',
    getLyricSource: (id: string) => id === 'netease' ? undefined : { labelKey: id },
}));

it('adds the AMLL separator only when the platform has a name', () => {
    expect(getLyricProviderLabel('amll', 'ncm')).toBe('amll');
    expect(getLyricProviderLabel('amll', 'qq')).toBe('amll · qq');
});
