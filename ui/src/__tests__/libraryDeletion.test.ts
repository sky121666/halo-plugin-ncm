import {
  ApiMusic5eeNetV1alpha1MusicApiAxiosParamCreator,
  UcApiMusic5eeNetV1alpha1MusicUcApiAxiosParamCreator,
} from '../api'
import { expect, it } from 'vitest'

it('sends the exact reviewed revision for each library DELETE without moving the write header', async () => {
  const api = UcApiMusic5eeNetV1alpha1MusicUcApiAxiosParamCreator()
  const requests = await Promise.all([
    api.deleteUcLibraryAll('17', '1'),
    api.deleteUcLibraryPlaylist('road', '17', '1'),
    api.deleteUcLibraryScratchpad('17', '1'),
    api.deleteUcLibraryNotes('0', '17', '1'),
  ])
  expect(requests.map((r) => r.url)).toEqual([
    '/apis/uc.api.music.5ee.net/v1alpha1/library/manifest/doc',
    '/apis/uc.api.music.5ee.net/v1alpha1/library/playlists/road/doc',
    '/apis/uc.api.music.5ee.net/v1alpha1/library/scratchpad/doc',
    '/apis/uc.api.music.5ee.net/v1alpha1/library/notes/0/doc',
  ])
  for (const request of requests) {
    expect(request.options.method).toBe('DELETE')
    expect(request.options.headers).toMatchObject({
      'X-Music-Expected-Revision': '17',
      'X-Music-Request': '1',
    })
  }
  await expect(api.deleteUcLibraryAll(undefined as unknown as string)).rejects.toThrow(
    'xMusicExpectedRevision',
  )
})

it('pins personal reset and admin rollback to the reviewed version', async () => {
  const api = ApiMusic5eeNetV1alpha1MusicApiAxiosParamCreator()
  const cases = [
    {
      create: api.deleteMyMusicConfig,
      url: '/apis/api.music.5ee.net/v1alpha1/my-configs/folia',
    },
    {
      create: api.rollbackMusicConfigDefaults,
      url: '/apis/api.music.5ee.net/v1alpha1/config-defaults/folia/rollback',
    },
  ]
  for (const { create, url } of cases) {
    const args = await create('folia', '13', '1')
    expect(args.url).toBe(url)
    expect(args.options.headers).toMatchObject({
      'X-Music-Expected-Revision': '13',
      'X-Music-Request': '1',
    })
    await expect(create('folia', undefined as unknown as string)).rejects.toThrow(
      'xMusicExpectedRevision',
    )
  }
})
