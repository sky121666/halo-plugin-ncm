import { describe, expect, it } from 'vitest';
import { clampHaloTrialPosition, reachedHaloTrialEnd } from '../../../src/halo/haloTrialPlayback';

describe('Halo试听边界', () => {
    it('限制试听跳转，普通曲目仍使用原位置', () => {
        expect(clampHaloTrialPosition(170, 60)).toBe(60);
        expect(clampHaloTrialPosition(-2, 60)).toBe(0);
        expect(clampHaloTrialPosition(52, 60)).toBe(52);
        expect(clampHaloTrialPosition(170)).toBe(170);
    });

    it('长文件到试听终点时按片段结束', () => {
        expect(reachedHaloTrialEnd({ currentTime: 59.9, duration: 270, paused: false, ended: false }, 60)).toBeUndefined();
        expect(reachedHaloTrialEnd({ currentTime: 60.1, duration: 270, paused: false, ended: false }, 60)).toBe(60);
    });

    it('已暂停和原生结束的媒体不触发第二次结束', () => {
        expect(reachedHaloTrialEnd({ currentTime: 60, duration: 270, paused: true, ended: false }, 60)).toBeUndefined();
        expect(reachedHaloTrialEnd({ currentTime: 60, duration: 60, paused: false, ended: false }, 60)).toBeUndefined();
        expect(reachedHaloTrialEnd({ currentTime: 60, duration: 60, paused: false, ended: true }, 60)).toBeUndefined();
        expect(reachedHaloTrialEnd({ currentTime: 270, duration: 270, paused: false, ended: false })).toBeUndefined();
    });
});
