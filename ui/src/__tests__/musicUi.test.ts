import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { axiosInstance } from '@halo-dev/api-client'
import {
  formatApiError,
  formatBytes,
  isAxiosError,
  localizeNetworkGuardMessage,
  musicConsoleApi,
  MusicProviderPolicyViewBindModeEnum,
  refreshConsoleFeaturedMetadata,
  splitCommaList,
} from '@/api'
import { buildSharePath, decodeResourceRef, encodeResourceRef } from '@/api/resourceRef'
import {
  extractPrivateLanHostCidr,
  formatAudienceMode,
  formatAuthFlowLabel,
  formatHostHint,
  formatIssueStatus,
  formatWriteMode,
  isLanAccessIncomplete,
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
    expect(formatAuthFlowLabel('cookie')).toBe('Cookie')
    expect(formatAuthFlowLabel('qr')).toBe('扫码')
    expect(formatAuthFlowLabel('qqmusic')).toBe('QQ 音乐扫码')
    expect(formatAuthFlowLabel('qq')).toBe('手机 QQ 扫码')
    expect(formatAuthFlowLabel('wechat')).toBe('微信扫码')
    expect(formatAuthFlowLabel('ptlogin')).toBe('QQ 网页扫码')
    expect(formatAuthFlowLabel('sms')).toBe('验证码')
    expect(formatAuthFlowLabel('password')).toBe('密码')
    expect(formatAuthFlowLabel('apikey')).toBe('API Key')
    expect(formatHostHint('https://nas.example.com:4533/rest')).toBe('nas.example.com:4533')
    expect(isSensitiveField('password')).toBe(true)
    expect(isSensitiveField('apiKey')).toBe(true)
    expect(isSensitiveField('username')).toBe(false)

    expect(extractPrivateLanHostCidr('http://10.255.255.246:5666/')).toBe('10.255.255.246/32')
    expect(extractPrivateLanHostCidr('http://192.168.1.50:4533/rest')).toBe('192.168.1.50/32')
    expect(extractPrivateLanHostCidr('https://172.16.0.10/')).toBe('172.16.0.10/32')
    expect(extractPrivateLanHostCidr('http://[fd00:1234::1]:5666/')).toBe('fd00:1234::1/128')
    expect(extractPrivateLanHostCidr('http://127.0.0.1:5666/')).toBeNull()
    expect(extractPrivateLanHostCidr('http://169.254.169.254/')).toBeNull()
    expect(extractPrivateLanHostCidr('http://100.64.0.1/')).toBeNull()
    expect(extractPrivateLanHostCidr('http://[fd00:ec2::254]/')).toBeNull()
    expect(extractPrivateLanHostCidr('https://nas.example.com/')).toBeNull()

    expect(
      isLanAccessIncomplete({
        baseUrl: 'http://10.255.255.246:5666/',
        allowLan: false,
        allowedLanCidrs: [],
        retired: false,
      }),
    ).toBe(true)
    expect(
      isLanAccessIncomplete({
        baseUrl: 'http://10.255.255.246:5666/',
        allowLan: true,
        allowedLanCidrs: ['10.255.255.246/32'],
        retired: false,
      }),
    ).toBe(false)
    expect(
      isLanAccessIncomplete({
        baseUrl: 'http://10.255.255.246:5666/',
        allowLan: false,
        allowedLanCidrs: [],
        retired: true,
      }),
    ).toBe(false)

    expect(localizeNetworkGuardMessage('Private LAN address rejected (allowLan is disabled)')).toContain(
      '允许内网',
    )
    expect(localizeNetworkGuardMessage("Private LAN address outside server's approved CIDR allowlist")).toContain(
      '白名单内',
    )
    expect(localizeNetworkGuardMessage('Blocked reserved/loopback/metadata IP address')).toContain('安全策略禁止访问')

    const lanErr = Object.assign(new Error('Request failed with status code 403'), {
      isAxiosError: true,
      response: {
        status: 403,
        statusText: 'Forbidden',
        data: { message: 'Private LAN address rejected (allowLan is disabled)' },
      },
    })
    expect(formatApiError(lanErr, '更新失败')).toContain('允许内网')
  })

  it('enforces low-noise CSS craft: zero !important, reduced-motion, superellipse, CJK switches, and Halo 2.28 layering/tokens', () => {
    const css = readFileSync(resolve(import.meta.dirname, '../views/consoleLayout.css'), 'utf8')
    const cssNoComments = css.replace(/\/\*[\s\S]*?\*\//g, '')
    expect(cssNoComments).not.toContain('!important')
    expect(cssNoComments).toContain('@layer halo-plugins.plugin-ncm')
    expect(cssNoComments).toContain('--plugin-ncm-bg')
    expect(cssNoComments).not.toContain('--w-')
    expect(cssNoComments).not.toContain('#fff')
    expect(cssNoComments).not.toContain('#000')
    expect(cssNoComments).toContain('text-autospace')
    expect(cssNoComments).toContain('scrollbar-gutter: stable')
    expect(cssNoComments).toContain('prefers-reduced-motion: reduce')
    expect(cssNoComments).toContain('corner-shape: superellipse(1.25)')

    const audioDeliverySrc = readFileSync(
      resolve(import.meta.dirname, '../views/providers/ProviderAudioDelivery.vue'),
      'utf8',
    )
    expect(audioDeliverySrc).toContain('@layer halo-plugins.plugin-ncm')
    expect(audioDeliverySrc).toContain('data-halo-overlay')
    expect(audioDeliverySrc).not.toContain('#18181b')
    expect(audioDeliverySrc).not.toContain('#fafafa')
    expect(audioDeliverySrc).not.toContain('--w-')

    const trafficSrc = readFileSync(
      resolve(import.meta.dirname, '../views/providers/ProviderTraffic.vue'),
      'utf8',
    )
    expect(trafficSrc).toContain('@layer halo-plugins.plugin-ncm')
    expect(trafficSrc).not.toContain('--w-')

    const infoTipSrc = readFileSync(
      resolve(import.meta.dirname, '../components/InfoTip.vue'),
      'utf8',
    )
    expect(infoTipSrc).toContain('VPopover')

    const shellSrc = readFileSync(
      resolve(import.meta.dirname, '../views/MusicConsoleShell.vue'),
      'utf8',
    )
    expect(shellSrc).toContain('VPageShell')

    const ucViewSrc = readFileSync(
      resolve(import.meta.dirname, '../views/UcBindingView.vue'),
      'utf8',
    )
    expect(ucViewSrc).toContain('VPageShell')
    expect(ucViewSrc).not.toContain('vClosePopper')
    expect(ucViewSrc).not.toContain('v-close-popper')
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
    expect(featuredSrc).toContain('refreshConsoleFeaturedMetadata')
    expect(featuredSrc).toContain('同步元信息')

    const featuredModalSrc = readFileSync(
      resolve(import.meta.dirname, '../views/featured/FeaturedFormModal.vue'),
      'utf8',
    )
    expect(featuredModalSrc).toContain('读取信息')
    expect(featuredModalSrc).toContain('resolveMusicLink')
    expect(featuredModalSrc).not.toContain('d.title.trim() || d.playlistId.trim()')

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

  it('calls featured-playlists refresh-metadata API with X-Music-Request write header', async () => {
    const postSpy = vi.spyOn(axiosInstance, 'post').mockResolvedValueOnce({ data: { id: 'fp-1' } })
    await refreshConsoleFeaturedMetadata('fp/1')
    expect(postSpy).toHaveBeenCalledWith(
      '/apis/console.api.music.5ee.net/v1alpha1/featured-playlists/fp%2F1/refresh-metadata',
      undefined,
      { headers: { 'X-Music-Request': '1' } },
    )
    postSpy.mockRestore()
  })

  it('rejects null response in isAxiosError and empty required path params in API client', () => {
    expect(isAxiosError({ response: null })).toBe(false)
    expect(isAxiosError({ response: { status: 400 } })).toBe(true)
    expect(() => musicConsoleApi.getConsoleProviderPolicy({ p: '' })).toThrow(/Required parameter p/)
  })
})
