import { ApiMusic5eeNetV1alpha1MusicApiAxiosParamCreator } from '../api/generated/api/api-music5ee-net-v1alpha1-music-api'
import { expect, it } from 'vitest'
import { UcApiMusic5eeNetV1alpha1MusicUcApiAxiosParamCreator } from '../api/generated/api/uc-api-music5ee-net-v1alpha1-music-uc-api'

it('sends the exact reviewed revision for each library DELETE without moving the write header', async () => {
  const api = UcApiMusic5eeNetV1alpha1MusicUcApiAxiosParamCreator()
  const requests = await Promise.all([
    api.deleteUcLibraryAll('17', '1'),
    api.deleteUcLibraryPlaylist('road', '17', '1'),
    api.deleteUcLibraryScratchpad('17', '1'),
    api.deleteUcLibraryNotes('0', '17', '1'),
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
  for (const create of [api.deleteMyMusicConfig, api.rollbackMusicConfigDefaults]) {
    const args = await create('folia', '13', '1')
    expect(args.options.headers).toMatchObject({
      'X-Music-Expected-Revision': '13',
      'X-Music-Request': '1',
    })
    await expect(create('folia', undefined as unknown as string)).rejects.toThrow(
      'xMusicExpectedRevision',
    )
  }
})
