import { axiosInstance } from '@halo-dev/api-client'
import { ConsoleApiNcm5eeNetV1alpha1MusicAiStatusApi } from './generated'

const api = new ConsoleApiNcm5eeNetV1alpha1MusicAiStatusApi(undefined, '', axiosInstance)

export async function getMusicAiModelReady(): Promise<boolean> {
  const { data } = await api.getNcmMusicAiStatus()
  if (typeof data?.modelReady !== 'boolean') throw new Error('模型状态响应无效')
  return data.modelReady
}
