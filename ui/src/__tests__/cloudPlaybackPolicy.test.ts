import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import ConsoleProvidersView from '../views/ConsoleProvidersView.vue'

const policy = vi.hoisted(() => ({
  enabled: true,
  active: true,
  version: 9,
  quota: 6,
  quotaVersion: 10,
  warning:
    vi.fn<(options: { onConfirm: () => Promise<void> | undefined; confirmText: string }) => void>(),
  writes: [] as Array<Record<string, unknown>>,
}))

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: {
    defaults: {},
    async request({ url, method, data }: { url: string; method: string; data?: string }) {
      if (method.toUpperCase() === 'PUT') {
        const body = JSON.parse(data!) as Record<string, unknown>
        if (url.endsWith('/netease/quota')) {
          policy.writes.push(body)
          policy.quota = Number(body.effectiveMaxBindings)
          return { data: { poolVersion: ++policy.quotaVersion } }
        }
        if (!url.endsWith('/netease/policy')) throw new Error('Unexpected policy update')
        policy.writes.push(body)
        if (typeof body.cloudPlaybackEnabled === 'boolean')
          policy.enabled = body.cloudPlaybackEnabled
        if (typeof body.enabled === 'boolean') policy.active = body.enabled
        return { data: { poolVersion: ++policy.version } }
      }
      if (url.endsWith('/providers')) {
        return {
          data: {
            items: ['netease', 'qq'].map((id, order) => ({
              id,
              displayName: id,
              badge: { glyph: id[0], color: 'red' },
              order,
              trackDelivery: 'DIRECT',
              ...(id === 'netease'
                ? { cloudTrackDelivery: 'PROXY', cloudPlaybackEnabled: policy.enabled }
                : {}),
            })),
          },
        }
      }
      if (url.endsWith('/policy')) {
        return {
          data: {
            enabled: policy.active,
            bindMode: 'AUTHENTICATED',
            publicReadMode: 'ALL',
            libraryWriteMode: 'DISABLED',
            poolVersion: policy.version,
            ...(url.includes('/netease/') ? { cloudPlaybackEnabled: policy.enabled } : {}),
          },
        }
      }
      if (url.endsWith('/quota')) {
        return {
          data: {
            occupied: 0,
            effectiveMaxBindings: url.includes('/netease/') ? policy.quota : 6,
            maxAllowedBindings: 32,
            poolVersion: url.includes('/netease/') ? policy.quotaVersion : 10,
          },
        }
      }
      if (url.endsWith('/denylist/list')) return { data: { items: [] } }
      if (url.endsWith('/accounts')) {
        const provider = url.split('/').slice(-2)[0]
        return { data: { provider, poolVersion: policy.version, bindings: [], reservations: [] } }
      }
      throw new Error('Unexpected request ' + url)
    },
  },
}))
vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({}),
  onBeforeRouteLeave: () => undefined,
  onBeforeRouteUpdate: () => undefined,
}))
vi.mock('@halo-dev/components', async () => {
  const { defineComponent, h } = await import('vue')
  const block = defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        h('div', slots.default?.({ hide: () => {}, shown: false })),
  })
  const empty = { render: () => null }
  return {
    Dialog: { warning: policy.warning },
    Toast: {
      info: () => {},
      success: () => {},
      error: () => {
        throw new Error('Failed to save policy')
      },
    },
    VAlert: block,
    VAvatar: empty,
    VButton: { template: '<button><slot /></button>' },
    VCard: { template: '<section><slot name="header" /><slot /></section>' },
    VDescription: block,
    VDescriptionItem: block,
    VDialog: empty,
    VDropdown: block,
    VDropdownItem: empty,
    VDropdownDivider: empty,
    VEmpty: block,
    VLoading: empty,
    VModal: empty,
    VPagination: empty,
    VPopover: block,
    VSpace: block,
    VSwitch: {
      props: ['modelValue'],
      emits: ['update:modelValue'],
      // Halo 2.27 puts attributes on the wrapper and renders a static aria-checked inside it.
      template:
        '<div><button role="switch" aria-checked="false" @click="$emit(\'update:modelValue\', !modelValue)" /></div>',
    },
    VTag: block,
    VTabbar: empty,
  }
})

afterEach(() => {
  policy.enabled = true
  policy.active = true
  policy.version = 9
  policy.quota = 6
  policy.quotaVersion = 10
  policy.warning.mockClear()
  policy.writes.length = 0
})

it('音源开关向读屏软件报告音源名称和当前草稿状态', async () => {
  const view = mount(ConsoleProvidersView, { global: { stubs: { FormKit: true } } })
  try {
    await flushPromises()
    const [first, second] = view.findAll('.wb-switch-cell [role="switch"]')
    expect(first!.attributes('aria-label')).toBe('启用 netease')
    expect(second!.attributes('aria-label')).toBe('启用 qq')
    expect(first!.attributes('aria-checked')).toBe('true')
    await first!.trigger('click')
    expect(first!.attributes('aria-checked')).toBe('false')
    expect(second!.attributes('aria-checked')).toBe('true')
    expect(policy.writes).toHaveLength(0)
  } finally {
    view.unmount()
  }
})

it('只在支持的音源显示云盘开关，撤销不写入，应用带原策略版本并更新标签', async () => {
  const view = mount(ConsoleProvidersView, { global: { stubs: { FormKit: true } } })
  try {
    await flushPromises()
    const rows = view.findAll('.wb-matrix-row')
    const control = '[aria-label="云盘播放"]'
    const close = '[aria-label="关闭抽屉"]'
    expect(rows).toHaveLength(2)
    expect(rows[0]!.get('.wb-audio-delivery').text()).toBe('直连优先')
    await rows[1]!.get('.wb-provider-btn').trigger('click')
    await flushPromises()
    expect(view.find(control).exists()).toBe(false)
    await view.get(close).trigger('click')
    for (const apply of [false, true]) {
      await rows[0]!.get('.wb-provider-btn').trigger('click')
      await flushPromises()
      expect(view.get(control).attributes('aria-checked')).toBe('true')
      expect(view.get('.wb-drawer').text()).toContain('出口带宽')
      await view.get(control).trigger('click')
      expect(view.get(control).attributes('aria-checked')).toBe('false')
      expect(view.get('.wb-drawer').text()).toContain('点「应用」生效')
      await view.get(close).trigger('click')
      expect(policy.writes).toHaveLength(0)
      await view.get('.wb-dirty-bar').findAll('button')[apply ? 1 : 0]!.trigger('click')
      await flushPromises()
      expect(view.find('.wb-dirty-bar').exists()).toBe(false)
    }
    expect(policy.writes).toHaveLength(1)
    expect(policy.writes[0]).toEqual({
      cloudPlaybackEnabled: false,
      expectedPoolVersion: 9,
    })
    expect(rows[0]!.get('.wb-audio-delivery').text()).toBe('音频直连')
  } finally {
    view.unmount()
  }
})

it('刷新接受其他管理员的设置，不将旧值误认为本地草稿', async () => {
  const view = mount(ConsoleProvidersView, { global: { stubs: { FormKit: true } } })
  try {
    await flushPromises()
    policy.enabled = false
    policy.version++
    await view.get('[aria-label="刷新音源矩阵"]').trigger('click')
    await flushPromises()
    expect(view.find('.wb-dirty-bar').exists()).toBe(false)
    await view.get('.wb-provider-btn').trigger('click')
    await flushPromises()
    expect(view.get('[aria-label="云盘播放"]').attributes('aria-checked')).toBe('false')
    expect(policy.writes).toHaveLength(0)
  } finally {
    view.unmount()
  }
})

it('刷新只保留本人改动的字段，应用启停不覆盖他人刚关闭的云盘', async () => {
  const view = mount(ConsoleProvidersView, { global: { stubs: { FormKit: true } } })
  try {
    await flushPromises()
    await view.get('.wb-switch-cell button').trigger('click')
    policy.enabled = false
    policy.version++
    await view.get('[aria-label="刷新音源矩阵"]').trigger('click')
    await flushPromises()
    expect(view.get('.wb-switch-cell button').attributes('aria-checked')).toBe('false')
    await view.get('.wb-dirty-bar').findAll('button')[1]!.trigger('click')
    await flushPromises()
    expect(policy.writes[0]).toMatchObject({ enabled: false, expectedPoolVersion: 10 })
    expect(policy.writes[0]).not.toHaveProperty('cloudPlaybackEnabled')
    expect(policy.enabled).toBe(false)
    expect(view.find('.wb-dirty-bar').exists()).toBe(false)
  } finally {
    view.unmount()
  }
})

it('双方把名额改为相同值时自动消除待办', async () => {
  const view = mount(ConsoleProvidersView, { global: { stubs: { FormKit: true } } })
  try {
    await flushPromises()
    await view.get('[aria-label="增加名额"]').trigger('click')
    policy.quota = 7
    policy.quotaVersion++
    await view.get('[aria-label="刷新音源矩阵"]').trigger('click')
    await flushPromises()
    expect(view.find('.wb-dirty-bar').exists()).toBe(false)
    expect(policy.warning).not.toHaveBeenCalled()
    expect(policy.writes).toHaveLength(0)
  } finally {
    view.unmount()
  }
})

it.each(['确认', '撤销', '变更草稿', '再次刷新'])(
  '多人修改名额时仅对当前冲突确认生效 · %s',
  async (action) => {
    const view = mount(ConsoleProvidersView, { global: { stubs: { FormKit: true } } })
    try {
      await flushPromises()
      const refresh = async () => {
        await view.get('[aria-label="刷新音源矩阵"]').trigger('click')
        await flushPromises()
      }
      const quota = () => view.get<HTMLInputElement>('[aria-label="netease名额上限"]').element.value
      await view.get('[aria-label="增加名额"]').trigger('click')
      policy.quota = 8
      policy.quotaVersion++
      await refresh()
      expect(quota()).toBe('7')
      await view.get('.wb-dirty-bar').findAll('button')[1]!.trigger('click')
      expect(policy.warning).toHaveBeenCalledTimes(1)
      const dialog = policy.warning.mock.calls[0]![0]
      expect(dialog.confirmText).toBe('覆盖并应用')
      expect(policy.writes).toHaveLength(0)
      if (action === '撤销') {
        await view.get('.wb-dirty-bar').findAll('button')[0]!.trigger('click')
      }
      if (action === '变更草稿') await view.get('.wb-switch-cell button').trigger('click')
      if (action === '再次刷新') await refresh()
      await dialog.onConfirm()
      await flushPromises()
      const writes = action === '确认' ? [{ effectiveMaxBindings: 7, expectedPoolVersion: 11 }] : []
      expect(policy.writes).toEqual(writes)
      expect(quota()).toBe(action === '撤销' ? '8' : '7')
      expect(view.find('.wb-dirty-bar').exists()).toBe(['变更草稿', '再次刷新'].includes(action))
    } finally {
      view.unmount()
    }
  },
)

it('策略和名额读取跨版本时，先刷新再确认，不能用策略写入后的版本覆盖旧名额', async () => {
  policy.version = 11
  const view = mount(ConsoleProvidersView, { global: { stubs: { FormKit: true } } })
  try {
    await flushPromises()
    await view.get('[aria-label="增加名额"]').trigger('click')
    await view.get('.wb-switch-cell button').trigger('click')
    policy.quotaVersion = 11
    policy.quota = 8
    const apply = async () => {
      await view.get('.wb-dirty-bar').findAll('button')[1]!.trigger('click')
      await flushPromises()
    }
    await apply()
    expect(policy.writes).toHaveLength(0)
    await apply()
    expect(policy.warning).toHaveBeenCalledTimes(1)
    expect(policy.writes).toHaveLength(0)
    await policy.warning.mock.calls[0]![0].onConfirm()
    expect(policy.writes[0]).toMatchObject({ enabled: false, expectedPoolVersion: 11 })
    expect(policy.writes[1]).toEqual({ effectiveMaxBindings: 7, expectedPoolVersion: 12 })
  } finally {
    view.unmount()
  }
})
