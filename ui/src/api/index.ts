import { axiosInstance } from '@halo-dev/api-client'
import { isAxiosError } from 'axios'
import {
  ApiMusic5eeNetV1alpha1MusicApi,
  ConsoleApiMusic5eeNetV1alpha1MusicConsoleApi,
  MusicV1FrontstageApi,
  UcApiMusic5eeNetV1alpha1MusicUcApi,
  type MusicFeaturedPlaylistView,
} from './generated'

/*
 * ./generated 由 Halo 官方 Gradle DevTools (`./gradlew generateApiClient`) 根据后端
 * SpringdocRouteBuilder OpenAPI 契约自动生成，请勿手动修改。
 * 此处仅绑定宿主共享的 `axiosInstance`（自带登录会话与错误处理），不手写 fetch 或重复 DTO。
 */

export const MUSIC_WRITE_HEADER = { xMusicRequest: '1' } as const

export const musicPublicApi = new ApiMusic5eeNetV1alpha1MusicApi(undefined, '', axiosInstance)
export const musicConsoleApi = new ConsoleApiMusic5eeNetV1alpha1MusicConsoleApi(
  undefined,
  '',
  axiosInstance,
)
export const musicUcApi = new UcApiMusic5eeNetV1alpha1MusicUcApi(undefined, '', axiosInstance)
export const musicFrontstageApi = new MusicV1FrontstageApi(undefined, '', axiosInstance)

export interface MusicBrandingView {
  title: string
  subtitle: string
  icon: string
  pageEnabled: boolean
  defaultHomeTab: string
  showMyPlaylistsTab: boolean
  showLocalTab: boolean
}

export interface UcProviderProfileResponse {
  accountId?: string
  nickname?: string
  avatarUrl?: string
  vip?: boolean
}

export function getMusicBranding() {
  return axiosInstance.get<MusicBrandingView>('/apis/api.music.5ee.net/v1alpha1/branding')
}

export function getUcProviderProfile(providerId: string) {
  return axiosInstance.get<UcProviderProfileResponse>(
    `/apis/uc.api.music.5ee.net/v1alpha1/providers/${encodeURIComponent(providerId)}/me/profile`,
  )
}

export function refreshConsoleFeaturedMetadata(id: string) {
  return axiosInstance.post<MusicFeaturedPlaylistView>(
    `/apis/console.api.music.5ee.net/v1alpha1/featured-playlists/${encodeURIComponent(id)}/refresh-metadata`,
    undefined,
    { headers: { 'X-Music-Request': MUSIC_WRITE_HEADER.xMusicRequest } },
  )
}

export * from './generated'

export function localizeNetworkGuardMessage(message: string): string {
  if (message.includes('Private LAN address rejected')) {
    return '目标为内网地址，请开启「允许内网」并配置对应内网 CIDR 白名单'
  }
  if (message.includes("outside server's approved CIDR allowlist")) {
    return '目标内网地址不在已配置的内网 CIDR 白名单内，请补充对应网段'
  }
  if (message.includes('Blocked reserved/loopback/metadata IP')) {
    return '目标为回环、保留或元数据地址，安全策略禁止访问'
  }
  return message
}

export function formatApiError(error: unknown, fallback = '请求失败'): string {
  if (isAxiosError(error)) {
    const data = error.response?.data as Record<string, unknown> | undefined
    if (data && typeof data.message === 'string' && data.message.trim()) {
      return localizeNetworkGuardMessage(data.message)
    }
    if (data && typeof data.detail === 'string' && data.detail.trim()) {
      return localizeNetworkGuardMessage(data.detail)
    }
    if (error.response?.status) {
      return `${fallback} (${error.response.status})`
    }
  }
  if (error instanceof Error && error.message.trim()) {
    return localizeNetworkGuardMessage(error.message)
  }
  return fallback
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`
}

export function splitCommaList(raw: string | undefined | null): string[] {
  if (!raw) return []
  return raw
    .split(/[,，\n]/)
    .map((s) => s.trim())
    .filter(Boolean)
}
