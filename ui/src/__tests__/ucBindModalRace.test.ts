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
  props: ['name', 'type'],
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
        : h('input', { name: props.name, onClick: () => emit('update:modelValue', true) }),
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
