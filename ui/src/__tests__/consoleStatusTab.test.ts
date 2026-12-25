import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, expect, it, vi } from 'vitest'
import ConsoleStatusTab from '../views/ConsoleStatusTab.vue'

const mocks = vi.hoisted(() => ({
  push: vi.fn<(to: unknown) => void>(),
  fetchPluginJsonConfig: vi.fn<() => Promise<{ data: unknown } | null>>(),
  sendConsoleTestNotification: vi.fn<() => Promise<{ data: { sent: boolean; message: string } }>>(),
  toastSuccess: vi.fn<(message: string) => void>(),
  toastWarning: vi.fn<(message: string) => void>(),
  toastError: vi.fn<(message: string) => void>(),
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.push }),
}))

vi.mock('@halo-dev/api-client', () => ({
  consoleApiClient: {
    plugin: {
      plugin: {
        fetchPluginJsonConfig: mocks.fetchPluginJsonConfig,
      },
    },
  },
}))

vi.mock('@/api', () => ({
  MUSIC_WRITE_HEADER: { xMusicRequest: '1' },
  formatApiError: (_e: unknown, fallback: string) => fallback,
  formatBytes: (n: number) => `${n} B`,
  musicPublicApi: {
    getMusicAiStatus: async () => ({
      data: {
        runtimePresent: true,
        enabled: true,
        available: true,
        modelName: 'test-model',
        audience: 'ADMIN_ONLY',
        allowedRoles: [],
        usedToday: 1,
        dailyCallLimit: 100,
      },
    }),
    listMusicProviders: async () => ({
      data: { items: [{ id: 'netease', enabled: true, order: 1 }] },
    }),
    getMusicConfigDefaults: async () => ({
      data: { client: 'folia', schemaVersion: 1, revision: 2, hasPrevious: false, config: {} },
    }),
  },
  musicConsoleApi: {
    getConsoleLibrarySyncStatus: async () => ({
      data: {
        enabled: true,
        audience: 'ADMIN_ONLY',
        activeUsers: 1,
        totalUsedBytes: 512,
        maxPlaylistsPerUser: 50,
        maxLibraryKiBPerUser: 1024,
      },
    }),
    sendConsoleTestNotification: mocks.sendConsoleTestNotification,
  },
}))

vi.mock('@halo-dev/components', async () => {
  const { defineComponent, h } = await import('vue')
  const box = defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        h('div', [slots.header?.(), slots.default?.()]),
  })
  return {
    Dialog: { warning: vi.fn<() => void>() },
    Toast: {
      success: mocks.toastSuccess,
      warning: mocks.toastWarning,
      error: mocks.toastError,
    },
    VAlert: box,
    VButton: defineComponent({
      props: { loading: Boolean, disabled: Boolean },
      emits: ['click'],
      setup:
        (_, { slots, emit }) =>
        () =>
          h('button', { type: 'button', onClick: () => emit('click') }, [
            slots.icon?.(),
            slots.default?.(),
          ]),
    }),
    VCard: box,
    VDescription: box,
    VDescriptionItem: defineComponent({
      props: { label: String },
      setup:
        (props, { slots }) =>
        () =>
          h('div', { class: 'desc-item', 'data-label': props.label }, slots.default?.()),
    }),
    VLoading: box,
    VModal: { render: () => null },
    VPopover: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('span', [slots.default?.({ open: false }), slots.content?.()]),
    }),
    VSpace: box,
    VTag: defineComponent({
      props: { color: String, size: String, dot: Boolean },
      setup:
        (props, { slots }) =>
        () =>
          h(
            'span',
            { class: 'v-tag', 'data-color': props.color, 'data-dot': props.dot ? 'true' : undefined },
            slots.default?.(),
          ),
    }),
  }
})

beforeEach(() => {
  vi.resetAllMocks()
  mocks.fetchPluginJsonConfig.mockResolvedValue({
    data: {
      notifications: {
        expiryNotificationsEnabled: true,
        backgroundProbeIntervalHours: '0',
      },
    },
  })
  mocks.sendConsoleTestNotification.mockResolvedValue({
    data: { sent: true, message: '已发送测试通知' },
  })
})

it('renders live notification status, low-noise probe label, and SPA navigation', async () => {
  const wrapper = mount(ConsoleStatusTab)
  await flushPromises()

  const notifRow = wrapper.get('[data-label="失效通知"]')
  expect(notifRow.get('.v-tag').attributes('data-color')).toBe('success')
  expect(notifRow.get('.v-tag').attributes('data-dot')).toBe('true')
  expect(notifRow.text()).toContain('已启用')
  expect(notifRow.text()).toContain('按使用检测')

  await notifRow.findAll('button').find((b) => b.text().includes('测试通知'))!.trigger('click')
  await flushPromises()
  expect(mocks.sendConsoleTestNotification).toHaveBeenCalledWith({ xMusicRequest: '1' })
  expect(mocks.toastSuccess).toHaveBeenCalledWith('已发送测试通知')

  await notifRow.findAll('button').find((b) => b.text().includes('通知通道'))!.trigger('click')
  expect(mocks.push).toHaveBeenCalledWith({ path: '/settings', query: { tab: 'notification' } })
})

it('shows warning tag when background probe is enabled in plugin settings', async () => {
  mocks.fetchPluginJsonConfig.mockResolvedValueOnce({
    data: {
      notifications: {
        expiryNotificationsEnabled: false,
        backgroundProbeIntervalHours: '12',
      },
    },
  })
  const wrapper = mount(ConsoleStatusTab)
  await flushPromises()

  const notifRow = wrapper.get('[data-label="失效通知"]')
  const tags = notifRow.findAll('.v-tag')
  expect(tags[0]!.attributes('data-color')).toBe('neutral')
  expect(tags[0]!.text()).toBe('已关闭')
  expect(tags[1]!.attributes('data-color')).toBe('warning')
  expect(tags[1]!.text()).toBe('每 12h 巡检')
})
