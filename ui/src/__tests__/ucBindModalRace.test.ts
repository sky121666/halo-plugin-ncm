import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import type { MusicProviderView } from '@/api'
import UcBindModal from '../views/uc/UcBindModal.vue'

type Deferred<T> = {
  promise: Promise<T>
  resolve: (value: T) => void
  reject: (reason: unknown) => void
}
function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((ok, fail) => {
    resolve = ok
    reject = fail
  })
  return { promise, resolve, reject }
}

const api = vi.hoisted(() => ({
  issueUcRiskAck: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
  startUcBinding: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
  pollUcBinding: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
  cancelUcBinding: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
  confirmUcBinding: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
  listUcAvailableServers: vi.fn<(...args: unknown[]) => Promise<unknown>>(),
}))
const ui = vi.hoisted(() => ({
  success: vi.fn<(message: string) => void>(),
  error: vi.fn<(message: string) => void>(),
  info: vi.fn<(message: string) => void>(),
}))

vi.mock('@/api', () => ({
  musicUcApi: api,
  MUSIC_WRITE_HEADER: {},
  formatApiError: () => 'error',
}))

vi.mock('@halo-dev/components', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    Toast: ui,
    VButton: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('button', slots.default?.()),
    }),
    VModal: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('section', [slots.default?.(), slots.footer?.()]),
    }),
    VSpace: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('div', slots.default?.()),
    }),
    VLoading: { render: () => h('span') },
    VEmpty: defineComponent({
      props: ['title', 'message'],
      setup: (props) => () => h('span', [props.title, props.message]),
    }),
  }
})

const FormKit = defineComponent({
  props: ['name', 'type', 'modelValue'],
  emits: ['submit', 'update:modelValue'],
  setup:
    (props, { emit, slots }) =>
    () =>
      props.type === 'form'
        ? h(
            'form',
            {
              onSubmit: (event: Event) => {
                event.preventDefault()
                emit('submit')
              },
            },
            slots.default?.(),
          )
        : h('input', {
            type: props.type,
            name: props.name,
            value: props.modelValue,
            onClick: () => props.type === 'switch' && emit('update:modelValue', true),
            onInput: (event: Event) => emit('update:modelValue', (event.target as HTMLInputElement).value),
          }),
})

const provider: MusicProviderView = {
  id: 'qq',
  displayName: 'QQ 音乐',
  order: 10,
  badge: { glyph: 'Q', color: '#16A34A' },
  enabled: true,
  playbackSurface: 'audio',
  accessModel: 'PUBLIC_GUEST_AND_ACCOUNT',
  serverModel: 'FIXED_UPSTREAM',
  authFlows: [
    {
      id: 'qr',
      kind: 'QR',
      label: '二维码',
      fields: [],
      multiReplicaStateless: false,
      requiresUpstreamServer: false,
    },
  ],
  capabilities: ['AUTH'],
  operations: [],
  lyricFormats: [],
  supportsGuestPreflight: false,
  supportsRelayDiscovery: false,
  showcaseAuthFlows: [],
  effective: {
    ownerKey: 'sample-owner',
    canBind: true,
    bound: false,
    canPublicRead: true,
    canReadLibrary: false,
    canWrite: false,
    authzEpoch: 0,
  },
}

async function inFlightConfirm() {
  api.issueUcRiskAck.mockResolvedValue({ data: { riskToken: 'tok' } })
  api.startUcBinding.mockResolvedValue({
    data: {
      opId: 'op1',
      qrImageDataUrl: 'data:image/png;base64,fixture',
      immediateConfirmReady: true,
    },
  })
  api.cancelUcBinding.mockResolvedValue({ data: { canceled: true } })
  const confirm = deferred<{ data: { confirmed: boolean } }>()
  api.confirmUcBinding.mockReturnValue(confirm.promise)

  const modal = mount(UcBindModal, {
    props: { provider },
    global: { components: { FormKit } },
  })
  await modal.get('input[name="riskAck"]').trigger('click')
  await modal.get('form').trigger('submit')
  await flushPromises()
  expect(api.confirmUcBinding).toHaveBeenCalledTimes(1)
  return { modal, confirm }
}

afterEach(() => {
  vi.resetAllMocks()
})

const netease: MusicProviderView = {
  ...provider,
  id: 'netease',
  displayName: '网易云音乐',
  authFlows: [
    ...provider.authFlows,
    {
      id: 'cookie',
      kind: 'COOKIE',
      label: '导入 Cookie',
      fields: ['cookie'],
      multiReplicaStateless: true,
      requiresUpstreamServer: false,
    },
  ],
}

async function cookieModal(update = false) {
  api.issueUcRiskAck.mockResolvedValue({ data: { riskToken: 'ack' } })
  api.startUcBinding.mockResolvedValue({
    data: { opId: 'op', flowId: 'cookie', kind: update ? 'REBIND' : 'NEW', immediateConfirmReady: true },
  })
  api.cancelUcBinding.mockResolvedValue({ data: { canceled: true } })
  api.confirmUcBinding.mockResolvedValue({
    data: { bindingId: 'next', provider: 'netease', status: 'ACTIVE', accountId: '17' },
  })
  const modal = mount(UcBindModal, {
    props: update
      ? {
          provider: { ...netease, authFlows: netease.authFlows.filter((f) => f.kind === 'COOKIE') },
          initialFlowId: 'cookie',
          expectedBindingId: 'first',
        }
      : { provider: netease },
    global: { components: { FormKit } },
  })
  if (!update) await modal.get('input[name="flowId"]').setValue('cookie')
  return modal
}

it('updates the active account with a separate acknowledgement and no unbind step', async () => {
  const modal = await cookieModal(true)
  try {
    expect(modal.find('input[name="flowId"]').exists()).toBe(false)
    expect(modal.text()).toContain('验证并更新')
    expect(modal.text()).toContain('当前账号')
    await modal.get('input[name="cookie"]').setValue('MUSIC_U=fixture')
    await modal.get('form').trigger('submit')
    expect(api.startUcBinding).not.toHaveBeenCalled()
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(api.startUcBinding).toHaveBeenCalledWith({
      p: 'netease',
      xMusicExpectedOwner: 'sample-owner',
      musicUcBindingStartRequest: { flowId: 'cookie', expectedBindingId: 'first' },
    })
    expect(api.confirmUcBinding).toHaveBeenCalledOnce()
    expect(ui.success).toHaveBeenCalledWith('Cookie 已更新')
    expect(modal.emitted('bound')).toEqual([['netease']])
  } finally {
    modal.unmount()
  }
})

it.each(['wrong-session', 'conflict', 'missing-binding', 'blank-binding', 'old-binding'] as const)(
  'does not report a successful Cookie update for %s',
  async (scenario) => {
    const modal = await cookieModal(true)
    try {
      if (scenario === 'wrong-session') {
        api.startUcBinding.mockResolvedValueOnce({
          data: { opId: 'op', flowId: 'cookie', kind: 'NEW', immediateConfirmReady: true },
        })
      } else if (scenario === 'conflict') {
        api.confirmUcBinding.mockRejectedValueOnce({
          isAxiosError: true, response: { status: 409, data: { error: 'conflict', message: 'private' } },
        })
      } else {
        api.confirmUcBinding.mockResolvedValueOnce({
          data: {
            provider: 'netease', status: 'ACTIVE',
            bindingId: scenario === 'old-binding' ? 'first' : scenario === 'blank-binding' ? '  ' : '',
          },
        })
      }
      await modal.get('input[name="riskAck"]').trigger('click')
      await modal.get('input[name="cookie"]').setValue('MUSIC_U=private')
      await modal.get('form').trigger('submit')
      await flushPromises()
      expect(api.confirmUcBinding).toHaveBeenCalledTimes(scenario === 'wrong-session' ? 0 : 1)
      const hint = scenario === 'conflict' ? '当前账号' : '刷新'
      expect(ui.error).toHaveBeenCalledExactlyOnceWith(expect.stringContaining(hint))
      expect(ui.error.mock.calls[0]![0]).not.toContain('private')
      expect(ui.success).not.toHaveBeenCalled()
      expect(modal.emitted('bound')).toBeFalsy()
      expect(modal.get<HTMLInputElement>('input[name="cookie"]').element.value).toBe('')
    } finally {
      modal.unmount()
    }
  },
)

it('masks Cookie input, requires consent and sends only the session fields at confirmation', async () => {
  const modal = await cookieModal()
  try {
    const field = modal.get('input[name="cookie"]')
    expect(field.attributes('type')).toBe('password')
    expect(field.attributes('autocomplete')).toBe('off')
    expect(modal.text()).toContain('可信')
    await field.setValue('Cookie: unrelated=private; MUSIC_U=sample==; __csrf=csrf; ignore=1')
    await modal.get('form').trigger('submit')
    expect(api.issueUcRiskAck).not.toHaveBeenCalled()
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(api.issueUcRiskAck).toHaveBeenCalledWith({ p: 'netease' })
    expect(api.startUcBinding).toHaveBeenCalledWith({
      p: 'netease',
      xMusicExpectedOwner: 'sample-owner',
      musicUcBindingStartRequest: { flowId: 'cookie' },
    })
    expect(api.confirmUcBinding).toHaveBeenCalledWith({
      p: 'netease',
      xMusicExpectedOwner: 'sample-owner',
      musicUcBindingConfirmRequest: {
        opId: 'op',
        riskToken: 'ack',
        input: { cookie: 'MUSIC_U=sample==; __csrf=csrf' },
      },
    })
    expect(api.pollUcBinding).not.toHaveBeenCalled()
    expect(modal.emitted('bound')).toEqual([['netease']])
  } finally {
    modal.unmount()
  }
})

it('rejects missing, empty, duplicate and oversized session fields before contacting the server', async () => {
  const modal = await cookieModal()
  try {
    await modal.get('input[name="riskAck"]').trigger('click')
    const paste = new Event('paste', { cancelable: true, bubbles: true })
    Object.defineProperty(paste, 'clipboardData', { value: { getData: () => 'MUSIC_U=a\r\nX: b' } })
    modal.get('input[name="cookie"]').element.dispatchEvent(paste)
    expect(paste.defaultPrevented).toBe(true)
    for (const invalid of [
      'foo=1',
      'MUSIC_U=',
      'MUSIC_U=a; MUSIC_U=b',
      'MUSIC_U=a; __csrf=',
      'MUSIC_U=a b',
      'MUSIC_U=a,b',
      'MUSIC_U=' + 'x'.repeat(4097),
      'MUSIC_U=a; extra=' + 'x'.repeat(8192),
    ]) {
      await modal.get('input[name="cookie"]').setValue(invalid)
      await modal.get('form').trigger('submit')
      expect(ui.error).toHaveBeenLastCalledWith(expect.stringContaining('MUSIC_U'))
    }
    expect(api.issueUcRiskAck).not.toHaveBeenCalled()
    expect(api.startUcBinding).not.toHaveBeenCalled()
  } finally {
    modal.unmount()
  }
})

it.each([
  [400, 'invalid_argument', '格式'],
  [403, 'rebind_required', '重新导入'],
  [403, 'forbidden', '权限'],
  [429, 'rate_limited', '稍后重试'],
  [503, 'upstream_unavailable', '稍后重试'],
] as const)('clears the Cookie after %s %s and lets the owner retry', async (status, error, hint) => {
  const modal = await cookieModal()
  try {
    api.confirmUcBinding.mockRejectedValueOnce({
      isAxiosError: true,
      response: { status, data: { error, message: 'MUSIC_U=private' } },
    })
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('input[name="cookie"]').setValue('MUSIC_U=private')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(ui.error).toHaveBeenCalledWith(expect.stringContaining(hint))
    expect(ui.error.mock.calls[0]![0]).not.toContain('private')
    expect(/失效|过期/.test(ui.error.mock.calls[0]![0])).toBe(error === 'rebind_required')
    expect(api.cancelUcBinding).toHaveBeenCalledOnce()
    expect(modal.emitted('bound')).toBeFalsy()
    expect(modal.get<HTMLInputElement>('input[name="cookie"]').element.value).toBe('')
    await modal.get('input[name="cookie"]').setValue('MUSIC_U=next')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(api.confirmUcBinding).toHaveBeenCalledTimes(2)
    expect(modal.emitted('bound')).toEqual([['netease']])
  } finally {
    modal.unmount()
  }
})

it('never submits a Cookie after switching to another flow during acknowledgement', async () => {
  const modal = await cookieModal()
  const pending = deferred<{ data: { riskToken: string } }>()
  api.issueUcRiskAck.mockReturnValueOnce(pending.promise)
  try {
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('input[name="cookie"]').setValue('MUSIC_U=sample')
    await modal.get('form').trigger('submit')
    await modal.get('input[name="flowId"]').setValue('qr')
    pending.resolve({ data: { riskToken: 'ack' } })
    await flushPromises()
    expect(api.startUcBinding).not.toHaveBeenCalled()
    expect(api.confirmUcBinding).not.toHaveBeenCalled()
    await modal.get('input[name="flowId"]').setValue('cookie')
    expect(modal.get<HTMLInputElement>('input[name="cookie"]').element.value).toBe('')
  } finally {
    modal.unmount()
  }
})

it('pre-selects the Cookie flow when initialFlowId requests it', async () => {
  const modal = mount(UcBindModal, {
    props: { provider: netease, initialFlowId: 'cookie' },
    global: { components: { FormKit } },
  })
  try {
    expect(modal.find('input[name="cookie"]').exists()).toBe(true)
    expect(modal.text()).toContain('验证并导入')
  } finally {
    modal.unmount()
  }
})

it.each(['start', 'poll'])('offers Cookie import on a QR %s HTTP 429', async (stage) => {
  vi.useFakeTimers()
  api.issueUcRiskAck.mockResolvedValue({ data: { riskToken: 'ack' } })
  const limited = { isAxiosError: true, response: { status: 429 } }
  api.cancelUcBinding.mockResolvedValue({ data: {} })
  if (stage === 'start') api.startUcBinding.mockRejectedValue(limited)
  else {
    api.startUcBinding.mockResolvedValue({ data: { opId: 'qr-op', qrImageDataUrl: 'fixture' } })
    api.pollUcBinding.mockRejectedValue(limited)
  }
  const modal = mount(UcBindModal, {
    props: { provider: netease },
    global: { components: { FormKit } },
  })
  try {
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('form').trigger('submit')
    await flushPromises()
    await vi.advanceTimersByTimeAsync(4000)
    expect(ui.error).toHaveBeenCalledWith(expect.stringContaining('导入 Cookie'))
    expect(modal.find('input[name="flowId"]').exists()).toBe(true)
    expect(api.pollUcBinding).toHaveBeenCalledTimes(stage === 'poll' ? 1 : 0)
    expect(api.cancelUcBinding).toHaveBeenCalledTimes(stage === 'poll' ? 1 : 0)
    expect(api.confirmUcBinding).not.toHaveBeenCalled()
    await modal.get('input[name="flowId"]').setValue('cookie')
    await modal.get('input[name="cookie"]').setValue('MUSIC_U=sample')
    await modal.get('form').trigger('submit')
    expect(api.issueUcRiskAck).toHaveBeenCalledOnce()
    expect(ui.error).toHaveBeenLastCalledWith('请先勾选同意')
  } finally {
    vi.useRealTimers()
    modal.unmount()
  }
})

it('keeps SMS confirmation separate from Cookie credentials', async () => {
  const sms = { ...netease.authFlows[0]!, id: 'sms', kind: 'SMS' as const, fields: ['phone', 'captcha'] }
  api.issueUcRiskAck.mockResolvedValue({ data: { riskToken: 'ack' } })
  api.startUcBinding.mockResolvedValue({ data: { opId: 'sms-op', immediateConfirmReady: true } })
  api.confirmUcBinding.mockResolvedValue({ data: {} })
  const modal = mount(UcBindModal, {
    props: { provider: { ...netease, authFlows: [sms, ...netease.authFlows] } },
    global: { components: { FormKit } },
  })
  try {
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('input[name="phone"]').setValue('123')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(api.confirmUcBinding).not.toHaveBeenCalled()
    await modal.get('input[name="captcha"]').setValue('4567')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(api.confirmUcBinding).toHaveBeenCalledWith({
      p: 'netease',
      xMusicExpectedOwner: 'sample-owner',
      musicUcBindingConfirmRequest: {
        opId: 'sms-op',
        riskToken: 'ack',
        input: { phone: '123', captcha: '4567' },
      },
    })
  } finally {
    modal.unmount()
  }
})

it('drops a late success toast when the provider is switched mid-confirm', async () => {
  const { modal, confirm } = await inFlightConfirm()
  try {
    await modal.setProps({ provider: { ...provider, id: 'netease', displayName: '网易云音乐' } })
    await flushPromises()

    confirm.resolve({ data: { confirmed: true } })
    await flushPromises()

    expect(ui.success).not.toHaveBeenCalledWith('绑定成功')
    expect(modal.emitted('bound')).toBeFalsy()
    expect(modal.emitted('close')).toBeFalsy()
  } finally {
    modal.unmount()
  }
})

it('drops a late error toast when the provider is switched mid-confirm', async () => {
  const { modal, confirm } = await inFlightConfirm()
  try {
    await modal.setProps({ provider: { ...provider, id: 'netease', displayName: '网易云音乐' } })
    await flushPromises()

    confirm.reject(new Error('late failure'))
    await flushPromises()

    expect(ui.error).not.toHaveBeenCalled()
  } finally {
    modal.unmount()
  }
})

it('still reports a success when no switch happened', async () => {
  const { modal, confirm } = await inFlightConfirm()
  try {
    confirm.resolve({ data: { confirmed: true } })
    await flushPromises()

    expect(ui.success).toHaveBeenCalledWith('绑定成功')
    expect(modal.emitted('bound')).toEqual([['qq']])
    expect(modal.emitted('close')).toHaveLength(1)
    expect(api.cancelUcBinding).not.toHaveBeenCalled()
  } finally {
    modal.unmount()
  }
})

const managed = (id: string): MusicProviderView => ({
  ...provider,
  id,
  serverModel: 'ADMIN_MANAGED_SERVER',
})

it('releases only the original QR operation on a provider switch', async () => {
  api.issueUcRiskAck.mockResolvedValue({ data: { riskToken: 'test' } })
  api.startUcBinding.mockResolvedValue({
    data: { opId: 'old-qr', qrImageDataUrl: 'data:image/png;base64,fixture' },
  })
  api.cancelUcBinding.mockResolvedValue({ data: {} })
  const modal = mount(UcBindModal, {
    props: { provider },
    global: { components: { FormKit } },
  })
  try {
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(modal.get('img').attributes('alt')).toBe('登录二维码')
    await modal.setProps({ provider: { ...provider, id: 'netease' } })
    expect(api.cancelUcBinding).toHaveBeenCalledWith(
      expect.objectContaining({ p: 'qq', musicUcBindingCancelRequest: { opId: 'old-qr' } }),
    )
    expect(modal.find('img').exists()).toBe(false)
    expect(modal.emitted('close')).toBeFalsy()
  } finally {
    modal.unmount()
  }
  expect(api.cancelUcBinding).toHaveBeenCalledOnce()
})

it('loads available servers when a non-managed provider flow sets requiresUpstreamServer', async () => {
  api.listUcAvailableServers.mockResolvedValueOnce({
    data: { items: [{ serverId: 'ext-1', displayName: '扩展节点' }] },
  })
  const nonManagedWithServer: MusicProviderView = {
    ...provider,
    id: 'ext-provider',
    serverModel: 'FIXED_UPSTREAM',
    authFlows: [
      {
        ...provider.authFlows[0]!,
        id: 'server-qr',
        requiresUpstreamServer: true,
      },
    ],
  }
  const modal = mount(UcBindModal, {
    props: { provider: nonManagedWithServer },
    global: { components: { FormKit } },
  })
  try {
    await flushPromises()
    expect(api.listUcAvailableServers).toHaveBeenCalledWith(
      { p: 'ext-provider' },
      { timeout: 10000 },
    )
    expect(modal.text()).not.toContain('暂无可用服务器')
    expect(modal.find('input[name="serverId"]').exists()).toBe(true)
  } finally {
    modal.unmount()
  }
})

it('distinguishes an unavailable server list from an empty one and allows retry', async () => {
  api.listUcAvailableServers
    .mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce({ data: { items: [] } })
  const modal = mount(UcBindModal, {
    props: { provider: managed('fnmusic') },
    global: { components: { FormKit } },
  })
  try {
    await flushPromises()
    expect(modal.text()).toContain('服务器列表加载失败')
    expect(modal.text()).not.toContain('暂无可用服务器')
    const retry = modal.findAll('button').find((button) => button.text() === '重试')!
    await retry.trigger('click')
    await flushPromises()
    expect(api.listUcAvailableServers).toHaveBeenCalledTimes(2)
    expect(modal.text()).toContain('暂无可用服务器')
    expect(modal.text()).not.toContain('重试')
  } finally {
    modal.unmount()
  }
})

it.each(['success', 'failure'])(
  'ignores a stale NAS server list after switching back (%s)',
  async (outcome) => {
    const pending = deferred<{ data: { items: { serverId: string }[] } }>()
    const servers = (serverId: string) => ({ data: { items: [{ serverId }] } })
    api.listUcAvailableServers
      .mockReturnValueOnce(pending.promise)
      .mockResolvedValueOnce(servers('other'))
      .mockResolvedValueOnce(servers('current'))
    api.issueUcRiskAck.mockResolvedValue({ data: { riskToken: 'test' } })
    api.startUcBinding.mockResolvedValue({ data: { opId: 'new-op' } })
    api.cancelUcBinding.mockResolvedValue({ data: {} })
    const modal = mount(UcBindModal, {
      props: { provider: managed('fnmusic') },
      global: { components: { FormKit } },
    })
    try {
      await modal.setProps({ provider: managed('subsonic') })
      await modal.setProps({ provider: managed('fnmusic') })
      await flushPromises()
      if (outcome === 'success') pending.resolve(servers('old'))
      else pending.reject(new Error('old failure'))
      await flushPromises()
      await modal.get('input[name="riskAck"]').trigger('click')
      await modal.get('form').trigger('submit')
      await flushPromises()
      expect(api.startUcBinding).toHaveBeenCalledWith(
        expect.objectContaining({
          p: 'fnmusic',
          musicUcBindingStartRequest: expect.objectContaining({ serverId: 'current' }),
        }),
      )
    } finally {
      modal.unmount()
    }
  },
)

it('lets a new source start immediately and keeps it busy when the old confirmation completes', async () => {
  const { modal, confirm } = await inFlightConfirm()
  const pending = deferred<{ data: { riskToken: string } }>()
  api.issueUcRiskAck.mockReturnValue(pending.promise)
  try {
    await modal.setProps({ provider: { ...provider, id: 'netease' } })
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('form').trigger('submit')
    expect(api.issueUcRiskAck).toHaveBeenCalledTimes(2)
    confirm.resolve({ data: { confirmed: true } })
    await flushPromises()
    await modal.get('form').trigger('submit')
    expect(api.issueUcRiskAck).toHaveBeenCalledTimes(2)
  } finally {
    modal.unmount()
    pending.resolve({ data: { riskToken: 'test' } })
    await flushPromises()
  }
})

it('closes immediately and never closes the next provider when cancellation finishes', async () => {
  const { modal, confirm } = await inFlightConfirm()
  const pending = deferred<void>()
  api.cancelUcBinding.mockReturnValueOnce(pending.promise)
  try {
    await modal.get('button').trigger('click')
    expect(api.cancelUcBinding).toHaveBeenCalledOnce()
    expect(modal.emitted('close')).toHaveLength(1)
    await modal.setProps({ provider: { ...provider, id: 'netease' } })
    pending.resolve()
    await flushPromises()
    expect(modal.emitted('close')).toHaveLength(1)
    expect(api.cancelUcBinding).toHaveBeenCalledOnce()
  } finally {
    modal.unmount()
    confirm.resolve({ data: { confirmed: true } })
    await flushPromises()
  }
})
