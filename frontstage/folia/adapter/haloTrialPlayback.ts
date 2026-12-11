export function clampHaloTrialPosition(seconds: number, endSeconds?: number): number {
    if (endSeconds === undefined) return seconds;
    return Math.max(0, Math.min(seconds, endSeconds));
}

/** A short media file ends natively. A longer file must finish at the reported clip boundary. */
export function reachedHaloTrialEnd(
    audio: Pick<HTMLMediaElement, 'currentTime' | 'duration' | 'paused' | 'ended'>,
    endSeconds?: number,
): number | undefined {
    if (endSeconds === undefined || audio.paused || audio.ended) return undefined;
    if (Number.isFinite(audio.duration) && audio.duration <= endSeconds) return undefined;
    return audio.currentTime >= endSeconds ? endSeconds : undefined;
}
