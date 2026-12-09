// AGPL-3.0 · Admin-only diagnostics gate (disables console log capture & debug overlays for non-admins)

import { setIsDevDebugOverlayVisible, setIsMemoryMonitorVisible } from '../stores/useAppChromeStore';
import { clearConsoleLog, setConsoleCaptureEnabled } from '../utils/consoleLogBuffer';
import { getHaloRuntimeConfig, hasHaloRuntimeConfig } from './haloApi';

export function canUseHaloDiagnostics(): boolean {
    if (!hasHaloRuntimeConfig()) return true;
    return getHaloRuntimeConfig().isAdmin;
}

export function enforceHaloDiagnosticsPolicy(): void {
    if (!hasHaloRuntimeConfig()) return;
    if (getHaloRuntimeConfig().isAdmin) return;
    try {
        setConsoleCaptureEnabled(false);
        clearConsoleLog();
    } catch {
        // ignore
    }
    try {
        setIsDevDebugOverlayVisible(false);
        setIsMemoryMonitorVisible(false);
    } catch {
        // ignore
    }
}
