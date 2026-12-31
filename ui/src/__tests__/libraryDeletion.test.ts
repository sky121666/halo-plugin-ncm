import { afterEach, expect, it, vi } from 'vitest'
import { musicPublicApi, type RequestOptions } from '../api'

const http = vi.hoisted(() => ({
  request: vi.fn<(req: RequestOptions) => Promise<{ data: unknown }>>(async () => ({ data: {} })),
}))

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: {
    request: http.request,
  },
}))

afterEach(() => {
  http.request.mockClear()
})

it('pins admin config-defaults rollback to the reviewed revision and write header', async () => {
  await musicPublicApi.rollbackMusicConfigDefaults({
    client: 'folia',
    xMusicExpectedRevision: '13',
    xMusicRequest: '1',
  })

  expect(http.request).toHaveBeenCalledExactlyOnceWith(
    expect.objectContaining({
      method: 'POST',
      url: '/apis/api.music.5ee.net/v1alpha1/config-defaults/folia/rollback',
      headers: {
        'X-Music-Expected-Revision': '13',
        'X-Music-Request': '1',
      },
    }),
  )

  expect(() =>
    musicPublicApi.rollbackMusicConfigDefaults({
      client: '',
      xMusicExpectedRevision: '13',
      xMusicRequest: '1',
    }),
  ).toThrow('client')
})
