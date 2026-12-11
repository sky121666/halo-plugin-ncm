import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import type { musicUcApi, MusicProviderView } from '@/api'
import UcBindModal from '../views/uc/UcBindModal.vue'

type UcStub<Method extends (...args: never[]) => Promise<{ data: unknown }>> =
  (...args: Parameters<Method>) => Promise<{ data: Partial<Awaited<ReturnType<Method>>['data']> }>

const api = vi.hoisted(() => ({
  issueUcRiskAck: vi.fn<UcStub<typeof musicUcApi.issueUcRiskAck>>(),
  startUcBinding: vi.fn<UcStub<typeof musicUcApi.startUcBinding>>(),
  pollUcBinding: vi.fn<UcStub<typeof musicUcApi.pollUcBinding>>(),
  cancelUcBinding: vi.fn<UcStub<typeof musicUcApi.cancelUcBinding>>(),
  confirmUcBinding: vi.fn<UcStub<typeof musicUcApi.confirmUcBinding>>(),
}))

vi.mock('@/api', () => ({ musicUcApi: api, MUSIC_WRITE_HEADER: {}, formatApiError: () => 'error' }))

vi.mock('@halo-dev/components', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    Toast: { error: vi.fn<(message: string) => void>() },
    VButton: defineComponent({ setup: (_, { slots }) => () => h('button', slots.default?.()) }),
    VModal: defineComponent({ setup: (_, { slots }) => () => h('section', [slots.default?.(), slots.footer?.()]) }),
    VSpace: defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) }),
    VLoading: { render: () => h('span') },
    VEmpty: { render: () => h('span') },
  }
})

const FormKit = defineComponent({
  props: ['name', 'type'],
  emits: ['submit', 'update:modelValue'],
  setup: (props, { emit, slots }) => () => props.type === 'form'
    ? h('form', { onSubmit: (event: Event) => {
      event.preventDefault()
      emit('submit')
    } }, slots.default?.())
    : h('input', { name: props.name, onClick: () => emit('update:modelValue', true) }),
})

const provider: MusicProviderView = {
  id: 'qq', displayName: 'QQ 音乐', order: 10, badge: { glyph: 'Q', color: '#16A34A' }, enabled: true,
  playbackSurface: 'audio', accessModel: 'PUBLIC_GUEST_AND_ACCOUNT', serverModel: 'FIXED_UPSTREAM',
  authFlows: [{ id: 'qqmusic', kind: 'QR', label: 'QQ 音乐 App', fields: [], multiReplicaStateless: false, requiresUpstreamServer: false }],
  capabilities: ['AUTH'], operations: [], lyricFormats: [], supportsGuestPreflight: false, supportsRelayDiscovery: false,
  showcaseAuthFlows: [], effective: {
    ownerKey: 'sample-owner', canBind: true, bound: false, canPublicRead: true, canReadLibrary: false, canWrite: false, authzEpoch: 0,
  },
}

afterEach(() => {
  vi.useRealTimers()
  vi.resetAllMocks()
})

it('expires during an in-flight UC poll and refreshes the same channel', async () => {
  vi.useFakeTimers()
  vi.setSystemTime(new Date('2099-01-03T12:00:00Z'))
  api.issueUcRiskAck.mockResolvedValue({ data: { riskToken: 'sample-ack' } })
  api.cancelUcBinding.mockResolvedValue({ data: { canceled: true } })
  api.startUcBinding.mockImplementation(() => Promise.resolve({ data: {
    opId: `sample-round-${api.startUcBinding.mock.calls.length}`,
    qrImageDataUrl: 'data:image/png;base64,fixture',
    slotDeadline: new Date(Date.now() + 2300).toISOString(),
  } }))
  let reply!: (result: Awaited<ReturnType<typeof api.pollUcBinding>>) => void
  api.pollUcBinding.mockReturnValue(new Promise(resolve => { reply = resolve }))

  const modal = mount(UcBindModal, { props: { provider }, global: { components: { FormKit } } })
  try {
    await modal.get('input[name="riskAck"]').trigger('click')
    await modal.get('form').trigger('submit')
    await flushPromises()
    expect(modal.get('img').attributes('alt')).toBe('登录二维码')

    await vi.advanceTimersByTimeAsync(2300)
    expect(modal.text()).toContain('已过期')
    expect(modal.find('img').exists()).toBe(false)
    expect(api.cancelUcBinding).toHaveBeenCalledWith(expect.objectContaining({ musicUcBindingCancelRequest: { opId: 'sample-round-1' } }))
    reply({ data: { opId: 'sample-round-1', state: 'CONFIRMED' } })
    await flushPromises()
    await vi.advanceTimersByTimeAsync(3600)
    expect(api.pollUcBinding).toHaveBeenCalledTimes(1)
    expect(api.confirmUcBinding).not.toHaveBeenCalled()

    const refresh = modal.findAll('button').find(button => button.text() === '刷新二维码')!
    await refresh.trigger('click')
    await flushPromises()
    expect(api.startUcBinding).toHaveBeenCalledTimes(2)
    expect(modal.find('img').exists()).toBe(true)
  } finally {
    modal.unmount()
  }
})
