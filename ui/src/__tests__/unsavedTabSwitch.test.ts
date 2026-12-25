import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, reactive, ref } from 'vue'
import { useUnsavedChangesWarning } from '@/composables/useUnsavedChangesWarning'
import MusicConsoleShell from '@/views/MusicConsoleShell.vue'

const mocks = vi.hoisted(() => ({
  route: { query: { tab: 'providers' } as Record<string, string> },
  push: vi.fn<(to: unknown) => Promise<void>>(),
  dialogWarning: vi.fn<
    (options: { onConfirm?: () => void; onCancel?: () => void; title?: string }) => void
  >(),
  leaveGuards: [] as Array<() => boolean | Promise<boolean>>,
  updateGuards: [] as Array<() => boolean | Promise<boolean>>,
}))

vi.mock('vue-router', () => ({
  useRoute: () => mocks.route,
  useRouter: () => ({ push: mocks.push }),
  onBeforeRouteLeave: (fn: () => boolean | Promise<boolean>) => {
    mocks.leaveGuards.push(fn)
  },
  onBeforeRouteUpdate: (fn: () => boolean | Promise<boolean>) => {
    mocks.updateGuards.push(fn)
  },
}))

vi.mock('@halo-dev/ui-shared', () => ({
  utils: {
    permission: {
      has: () => true,
    },
  },
}))

vi.mock('@/composables/useMusicBranding', () => ({
  useMusicBranding: () => ({
    branding: ref({ title: '网抑云', icon: '', pageEnabled: true }),
    hasCustomIcon: ref(false),
  }),
}))

vi.mock('@halo-dev/components', async () => {
  const { defineComponent: def, h: createEl } = await import('vue')
  return {
    Dialog: { warning: mocks.dialogWarning },
    VButton: def({
      setup: (_, { slots }) => () => createEl('button', slots.default?.()),
    }),
    VEmpty: def({
      setup: () => () => createEl('div'),
    }),
    VPageHeader: def({
      setup: (_, { slots }) => () => createEl('header', slots.actions?.()),
    }),
    VPageShell: def({
      setup: (_, { slots }) => () =>
        createEl('div', { class: 'v-page' }, [slots.header?.(), slots.default?.()]),
    }),
    VSpace: def({
      setup: (_, { slots }) => () => createEl('div', slots.default?.()),
    }),
    VTabbar: def({
      props: ['activeId', 'items'],
      emits: ['update:active-id'],
      setup: (props, { emit }) => () =>
        createEl(
          'div',
          (props.items as Array<{ id: string; label: string }>).map((item) =>
            createEl(
              'button',
              {
                type: 'button',
                'data-tab': item.id,
                onClick: () => emit('update:active-id', item.id),
              },
              item.label,
            ),
          ),
        ),
    }),
  }
})

const dirtyState = reactive({ value: false })

vi.mock('@/views/ConsoleProvidersView.vue', () => ({
  __esModule: true,
  default: defineComponent({
    setup() {
      const dirty = ref(false)
      useUnsavedChangesWarning(dirty)
      dirty.value = dirtyState.value
      return () =>
        h('button', {
          class: 'toggle-dirty',
          onClick: () => {
            dirty.value = !dirty.value
          },
        })
    },
  }),
}))

vi.mock('@/views/ConsoleFeaturedView.vue', () => ({
  __esModule: true,
  default: defineComponent({
    setup: () => () => h('div', { class: 'featured-stub' }),
  }),
}))

beforeEach(() => {
  mocks.route.query = { tab: 'providers' }
  mocks.push.mockReset().mockResolvedValue(undefined)
  mocks.dialogWarning.mockReset()
  mocks.leaveGuards.length = 0
  mocks.updateGuards.length = 0
  dirtyState.value = false
})

describe('同页切 Tab 与路由更新未保存修改拦截', () => {
  it('onBeforeRouteUpdate 在存在脏状态时拦截，取消保留，确认放行', async () => {
    const dirty = ref(true)
    const Comp = defineComponent({
      setup() {
        useUnsavedChangesWarning(dirty)
        return () => h('div')
      },
    })
    const wrapper = mount(Comp)
    expect(mocks.updateGuards).toHaveLength(1)

    const cancelPromise = mocks.updateGuards[0]!()
    expect(mocks.dialogWarning).toHaveBeenCalledTimes(1)
    mocks.dialogWarning.mock.calls[0]![0].onCancel?.()
    expect(await cancelPromise).toBe(false)

    const confirmPromise = mocks.updateGuards[0]!()
    expect(mocks.dialogWarning).toHaveBeenCalledTimes(2)
    mocks.dialogWarning.mock.calls[1]![0].onConfirm?.()
    expect(await confirmPromise).toBe(true)

    wrapper.unmount()
  })

  it('MusicConsoleShell selectTab 在脏状态下先弹窗确认，取消不跳转，确认只弹一次并跳转', async () => {
    dirtyState.value = true
    const wrapper = mount(MusicConsoleShell)
    await flushPromises()
    expect(wrapper.find('.v-page').exists()).toBe(true)

    const featuredTab = wrapper.get('[data-tab="featured"]')
    await featuredTab.trigger('click')
    expect(mocks.dialogWarning).toHaveBeenCalledTimes(1)
    mocks.dialogWarning.mock.calls[0]![0].onCancel?.()
    await flushPromises()
    expect(mocks.push).not.toHaveBeenCalled()

    await featuredTab.trigger('click')
    expect(mocks.dialogWarning).toHaveBeenCalledTimes(2)
    mocks.dialogWarning.mock.calls[1]![0].onConfirm?.()
    await flushPromises()
    expect(mocks.push).toHaveBeenCalledWith({ query: { tab: 'featured' } })

    // 紧随确认触发的 onBeforeRouteUpdate 不应二次弹窗
    const guardResult = await mocks.updateGuards[0]!()
    expect(guardResult).toBe(true)
    expect(mocks.dialogWarning).toHaveBeenCalledTimes(2)

    wrapper.unmount()
  })
})
