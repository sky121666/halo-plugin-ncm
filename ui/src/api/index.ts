import { axiosInstance } from '@halo-dev/api-client'
import { isAxiosError } from 'axios'
import {
  ApiMusic5eeNetV1alpha1MusicApi,
  ConsoleApiMusic5eeNetV1alpha1MusicConsoleApi,
  MusicV1FrontstageApi,
  UcApiMusic5eeNetV1alpha1MusicUcApi,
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

export * from './generated'

export function formatApiError(error: unknown, fallback = '请求失败'): string {
  if (isAxiosError(error)) {
    const data = error.response?.data as Record<string, unknown> | undefined
    if (data && typeof data.message === 'string' && data.message.trim()) {
      return data.message
    }
    if (data && typeof data.detail === 'string' && data.detail.trim()) {
      return data.detail
    }
    if (error.response?.status) {
      return `${fallback} (${error.response.status})`
    }
  }
  if (error instanceof Error && error.message.trim()) {
    return error.message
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
