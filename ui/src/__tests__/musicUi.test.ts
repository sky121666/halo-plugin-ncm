import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  formatApiError,
  formatBytes,
  MusicProviderPolicyViewBindModeEnum,
  splitCommaList,
} from '@/api'
import { buildSharePath, decodeResourceRef, encodeResourceRef } from '@/api/resourceRef'
import {
  formatAudienceMode,
  formatHostHint,
  formatIssueStatus,
  formatWriteMode,
  isSensitiveField,
} from '@/views/musicLabels'

describe('UI v1 workbench, official capabilities, and low-noise contracts', () => {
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

  it('formats labels, hosts, bytes, and detects sensitive credential fields', () => {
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
    expect(formatAudienceMode('ROLE_ALLOWLIST')).toBe('指定角色')
    expect(formatWriteMode('INHERIT_BIND')).toBe('跟随绑定')
    expect(formatIssueStatus('TRIAL')).toBe('试听')
    expect(formatHostHint('https://nas.example.com:4533/rest')).toBe('nas.example.com:4533')
    expect(isSensitiveField('password')).toBe(true)
    expect(isSensitiveField('apiKey')).toBe(true)
    expect(isSensitiveField('username')).toBe(false)
  })

  it('enforces low-noise CSS craft: zero !important, reduced-motion, superellipse, CJK switches', () => {
    const css = readFileSync(resolve(import.meta.dirname, '../views/consoleLayout.css'), 'utf8')
    const cssNoComments = css.replace(/\/\*[\s\S]*?\*\//g, '')
    expect(cssNoComments).not.toContain('!important')
    expect(cssNoComments).toContain('text-autospace')
    expect(cssNoComments).toContain('scrollbar-gutter: stable')
    expect(cssNoComments).toContain('prefers-reduced-motion: reduce')
    expect(cssNoComments).toContain('corner-shape: superellipse(1.25)')
  })

  it('keeps official Halo capabilities, workbench interactions, and zero provider hardcoding', () => {
    const providersSrc = readFileSync(
      resolve(import.meta.dirname, '../views/ConsoleProvidersView.vue'),
      'utf8',
    )
    expect(providersSrc).toContain('type="roleSelect"')
    expect(providersSrc).toContain('VSwitch')
    expect(providersSrc).toContain('wb-matrix')
    expect(providersSrc).toContain('wb-dirty-bar')
    expect(providersSrc).not.toContain('wb-server-pill')
    expect(providersSrc).not.toContain('wb-servers-empty')
    expect(providersSrc).not.toMatch(/<ProviderServerModals[^>]*\bv-if=/)
    expect(providersSrc).toContain('ProviderServerModals')
    expect(providersSrc).toContain('registerServer')
    expect(providersSrc).not.toContain('fnmusic')
    expect(providersSrc).not.toContain('subsonic')
    expect(providersSrc).not.toContain('SHOWCASE_FLOW_OPTIONS')
    expect(providersSrc).not.toContain('max="5000"')

    const drawerSrc = readFileSync(
      resolve(import.meta.dirname, '../views/providers/ProviderInspectorDrawer.vue'),
      'utf8',
    )
    expect(drawerSrc).not.toContain('ProviderServerModals')

    const serverModalsSrc = readFileSync(
      resolve(import.meta.dirname, '../views/providers/ProviderServerModals.vue'),
      'utf8',
    )
    expect(serverModalsSrc).toContain('wb-advanced-btn')
    expect(serverModalsSrc).toContain('wb-seg-group')
    expect(serverModalsSrc).not.toContain('fnmusic')
    expect(serverModalsSrc).not.toContain('subsonic')
    const bindBlock = providersSrc.match(/BIND_AUDIENCE_OPTIONS[\s\S]*?\]/)?.[0] ?? ''
    expect(bindBlock).not.toContain('.All')

    const featuredSrc = readFileSync(
      resolve(import.meta.dirname, '../views/ConsoleFeaturedView.vue'),
      'utf8',
    )
    expect(featuredSrc).toContain('wb-quickbar')
    expect(featuredSrc).toContain('onDrop')
    expect(featuredSrc).toContain('wb-health-btn')

    const editorIndex = readFileSync(resolve(import.meta.dirname, '../editor/index.ts'), 'utf8')
    const editorIndexCode = editorIndex
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/\/\/[^\n]*/g, '')
    expect(editorIndexCode).toContain("provider: { default: '' }")
    expect(editorIndexCode.match(/netease/g)?.length ?? 0).toBe(1)

    const editorView = readFileSync(
      resolve(import.meta.dirname, '../editor/MusicCardNodeView.vue'),
      'utf8',
    )
    expect(editorView).not.toContain('netease')
    expect(editorView).toContain('submitForm(')
    expect(editorView).toContain('onOmniKeydown')

    const ucModal = readFileSync(
      resolve(import.meta.dirname, '../views/uc/UcBindModal.vue'),
      'utf8',
    )
    expect(ucModal).toContain('listUcAvailableServers')
    expect(ucModal).toContain('submitForm(')
    expect(ucModal).not.toContain('type="checkbox"')

    const entrySrc = readFileSync(resolve(import.meta.dirname, '../index.ts'), 'utf8')
    expect(entrySrc).toContain("DISPLAY_NAME = '网抑云'")
    expect(entrySrc).toContain("'plugin:self:tabs:create'")
    expect(entrySrc).toContain('musicCornerPicker')
  })
})
