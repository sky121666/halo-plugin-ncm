import { describe, expect, it } from 'vitest'
import {
  formatApiError,
  formatBytes,
  MusicProviderPolicyViewBindModeEnum,
  splitCommaList,
} from '@/api'
import { buildSharePath, decodeResourceRef, encodeResourceRef } from '@/api/resourceRef'

describe('UI v1 official API & resourceRef helpers', () => {
  it('round-trips canonical binary unpadded Base64URL ResourceRef including / % + : and NAS serverId', () => {
    const ref = {
      provider: 'fnmusic',
      serverId: '550e8400-e29b-41d4-a716-446655440000',
      kind: 'TRACK' as const,
      itemId: 'vol1/music%20dir+cd:2/青花瓷.flac',
    }
    const encoded = encodeResourceRef(ref)
    expect(encoded).toMatch(/^[A-Za-z0-9_-]+$/)
    expect(decodeResourceRef(encoded)).toEqual(ref)
    expect(buildSharePath(ref)).toBe(`/music/r/${encoded}`)

    const pub = {
      provider: 'netease',
      serverId: null,
      kind: 'PLAYLIST' as const,
      itemId: '24381616',
    }
    expect(buildSharePath(pub)).toBe('/music/netease/playlist/24381616')
    expect(() => decodeResourceRef(`${encoded}=`)).toThrow(/ResourceRef/)
  })

  it('formats byte counts, parses role lists, formats errors, and uses generated enums', () => {
    expect(formatBytes(512)).toBe('512 B')
    expect(formatBytes(2048)).toBe('2.0 KiB')
    expect(formatBytes(1024 * 1024)).toBe('1.00 MiB')
    expect(splitCommaList('role-a, role-b，role-c\nrole-d ')).toEqual([
      'role-a',
      'role-b',
      'role-c',
      'role-d',
    ])
    expect(formatApiError(new Error('boom'), 'fallback')).toBe('boom')
    expect(formatApiError(null, 'fallback')).toBe('fallback')
    expect(MusicProviderPolicyViewBindModeEnum.RoleAllowlist).toBe('ROLE_ALLOWLIST')
  })
})
