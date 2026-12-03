import { axiosInstance } from '@halo-dev/api-client'
import { ncmWrite } from '@/api'
import {
  ConsoleApiNcm5eeNetV1alpha1NetworkSettingsApi,
  type NcmNetworkConfig,
  type NcmNetworkSettings,
} from '@/api/generated'

export interface NetworkDraft extends NcmNetworkSettings {
  canKeep: boolean
  username: string
  password: string
}

const api = new ConsoleApiNcm5eeNetV1alpha1NetworkSettingsApi(undefined, '', axiosInstance)

function formSnapshot({ revision, settings }: NcmNetworkConfig) {
  return {
    revision,
    settings: { ...settings, canKeep: settings.proxyAuth === 'KEEP', username: '', password: '' },
  }
}

export async function loadNetworkSettings() {
  return formSnapshot((await api.getNcmNetworkSettings()).data)
}

export async function saveNetworkSettings(revision: number, draft: NetworkDraft) {
  const { canKeep: _canKeep, username, password, ...settings } = draft
  // 关闭时服务端保留已有配置，避免隐藏字段的草稿影响请求解析。
  if (!settings.trustProxyHeaders) {
    settings.trustedProxies = ''
    settings.proxyHops = 1
  }
  const credentials = settings.proxyAuth === 'REPLACE' ? { username, password } : {}
  const { data } = await api.updateNcmNetworkSettings({
    ...ncmWrite,
    ncmNetworkUpdate: { revision, settings, ...credentials },
  })
  return formSnapshot(data)
}
