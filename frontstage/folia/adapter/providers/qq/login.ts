import { HaloApiError, haloFetchJson, type HaloProviderDescriptorDto } from '../../haloApi';
import { haloLoginProvidersEndpoint, type HaloAuthFlowDto } from '../../haloAuthFlows';
import type { HaloQrLoginPolicy } from '../../haloSourcePolicy';

const QQ_LOGIN_CHANNELS = ['qqmusic', 'qq', 'wechat', 'ptlogin'] as const;
type HaloQqLoginChannel = (typeof QQ_LOGIN_CHANNELS)[number];
const isHaloQqLoginChannel = (id: string): id is HaloQqLoginChannel =>
    QQ_LOGIN_CHANNELS.some(channel => channel === id);

const cannotReadFlows = '无法读取 QQ 登录通道';
const bindingForbidden = '当前站点未开放 QQ 绑定';
const ownerChanged = '站点登录已更换，请刷新页面';

async function readHaloQqLoginFlows(apiBase: string, ownerKey: string, signal: AbortSignal): Promise<HaloAuthFlowDto[]> {
    const endpoint = haloLoginProvidersEndpoint(apiBase);
    if (!endpoint) throw new HaloApiError(0, 'invalid_response', cannotReadFlows);
    const controller = new AbortController();
    const abort = () => controller.abort();
    signal.addEventListener('abort', abort, { once: true });
    const timeout = setTimeout(() => controller.abort(), 8000);
    try {
        signal.throwIfAborted();
        const data = await haloFetchJson<{ items?: HaloProviderDescriptorDto[]; ownerKey?: string } | null>(endpoint, {
            cache: 'no-store', mode: 'same-origin', redirect: 'manual', signal: controller.signal,
        });
        controller.signal.throwIfAborted();
        if (!Array.isArray(data?.items) || typeof data.ownerKey !== 'string') {
            throw new HaloApiError(502, 'invalid_response', cannotReadFlows);
        }
        if (data.ownerKey !== ownerKey || data.ownerKey === 'guest') {
            throw new HaloApiError(401, 'auth_required', ownerChanged);
        }
        const provider = data.items.find(item => item?.id === 'qq');
        if (provider?.effective?.ownerKey && provider.effective.ownerKey !== ownerKey) {
            throw new HaloApiError(401, 'auth_required', ownerChanged);
        }
        if (provider?.enabled !== true || provider.effective?.canBind !== true) {
            throw new HaloApiError(403, 'forbidden', bindingForbidden);
        }
        const flows = Array.isArray(provider.authFlows) ? provider.authFlows.filter(flow => (
            flow?.kind === 'QR' && flow.requiresUpstreamServer === false
            && isHaloQqLoginChannel(flow.id) && typeof flow.label === 'string'
        )) : [];
        if (!flows.length || new Set(flows.map(flow => flow.id)).size !== flows.length) {
            throw new HaloApiError(502, 'invalid_response', '没有可用的 QQ 登录通道');
        }
        return flows;
    } catch (error) {
        if (!signal.aborted && controller.signal.aborted) {
            throw new HaloApiError(408, 'timeout', '读取 QQ 登录通道超时，请重试');
        }
        throw error;
    } finally {
        clearTimeout(timeout);
        signal.removeEventListener('abort', abort);
    }
}

export const qqQrLogin: HaloQrLoginPolicy = {
    readFlows: readHaloQqLoginFlows,
    describeReadError(error) {
        const status = error instanceof HaloApiError ? error.status : null;
        if (status === 401) return ownerChanged;
        if (status === 403) return bindingForbidden;
        return '暂时无法读取 QQ 登录通道';
    },
    readFailedMessage: '无法读取 QQ 登录通道，请重试',
    methodUnavailableMessage: '所选 QQ 登录通道已不可用，请重开登录窗口',
    diagnostics: {
        discoveryLabel: 'QQ channel discovery',
        channelSummary(flows, current) {
            const channels = flows.map(flow => flow.id).filter(isHaloQqLoginChannel);
            if (!isHaloQqLoginChannel(current) || !channels.includes(current)) return undefined;
            return [
                `QQ login channels: ${channels.join(', ')}`,
                `QQ login method shown: ${current} (${channels.length > 1 ? 'picker' : 'no picker'})`,
            ];
        },
        // Account and session rejection codes during credential exchange.
        upstreamCodes: new Set(['104400', '104401', '200501']),
        upstreamErrorKeys: new Set(['wx_unknown', 'ptlogin_rejected', 'mqtt_session_missing', 'mqtt_disconnected', 'loginFailed']),
    },
};
