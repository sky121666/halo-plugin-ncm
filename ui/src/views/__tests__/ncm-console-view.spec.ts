import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { VButton, VTabbar } from '@halo-dev/components'
import { RouterLink } from 'vue-router'
import { maintenanceTabId, miniPlayerSettingsRoute, pluginEntryTabId } from '@/consoleNavigation'
import plugin from '@/index'
import NcmConsoleView from '../NcmConsoleView.vue'
import NcmPluginEntryTab from '../NcmPluginEntryTab.vue'

const { permissions, currentQuery, push, routeUpdate, routeLeave, warning, draft } = vi.hoisted(() => ({
  permissions: new Set<string>(),
  currentQuery: {} as { tab?: string },
  push: vi.fn(),
  routeUpdate: vi.fn<(guard: (to: { query: { tab?: string; section?: string } }) => boolean | Promise<boolean>) => void>(),
  routeLeave: vi.fn<(guard: () => Promise<boolean>) => void>(),
  warning: vi.fn<(options: { onConfirm: () => void; onCancel: () => void }) => void>(),
  draft: { changed: false },
}))

vi.mock('@halo-dev/ui-shared', () => ({
  definePlugin: (definition: unknown) => definition,
  utils: {
    permission: { has: (required: string[]) => required.some((id) => permissions.has(id)) },
  },
}))

vi.mock('@halo-dev/components', () => ({
  Dialog: { warning },
  VCard: { template: '<div><slot name="header" /><slot /></div>' },
  VPageHeader: { template: '<div><slot name="actions" /></div>' },
  VButton: { props: ['route'], template: '<button><slot /></button>' },
  VTabbar: {
    props: ['activeId', 'items'],
    emits: ['update:activeId'],
    template: `
      <div class="tabbar-items">
        <div v-for="item in items" :key="item.id" class="tabbar-item"
          :class="{ 'tabbar-item-active': item.id === activeId }"
          @click="$emit('update:activeId', item.id)">{{ item.label }}</div>
      </div>
    `,
  },
}))

vi.mock('vue-router', () => ({
  onBeforeRouteLeave: routeLeave,
  onBeforeRouteUpdate: routeUpdate,
  RouterLink: { props: ['to'], template: '<a><slot /></a>' },
  useRoute: () => ({ name: 'NcmConsole', query: currentQuery }),
  useRouter: () => ({ push, replace: vi.fn() }),
}))

vi.mock('../MusicPageSettings.vue', async () => {
  const { registerSettingsDraft } = await import('../settings-drafts')
  return {
    __esModule: true,
    default: {
      setup() {
        registerSettingsDraft(() => draft.changed)
      },
      template: '<div data-panel="settings" />',
    },
  }
})

vi.mock('../FeaturedPanel.vue', () => ({
  default: { template: '<div data-panel="featured" />' },
}))

describe('网抑云工具入口', () => {
  beforeEach(() => {
    permissions.clear()
    delete currentQuery.tab
    push.mockClear()
    routeUpdate.mockClear()
    routeLeave.mockClear()
    warning.mockClear()
    draft.changed = false
  })

  it('允许任一管理权限进入工具页', () => {
    const entry = plugin.routes?.[0]
    const route = entry && 'route' in entry ? entry.route : entry
    expect(route?.meta?.permissions).toEqual(['plugin:ncm:manage', 'plugin:ncm:account', 'system:plugins:manage'])
  })

  it('仅有调试权限时旧调试链接使用临时调试入口', async () => {
    permissions.add('plugin:ncm:debug')
    const url = window.location.href
    const createTabs = plugin.extensionPoints?.['plugin:self:tabs:create']
    const findMaintenance = async () =>
      (await createTabs?.())?.find((t) => t.id === maintenanceTabId)

    try {
      window.history.replaceState(null, '', `?tab=${maintenanceTabId}&view=api`)
      expect(await findMaintenance()).toMatchObject({
        label: '接口调试',
        permissions: ['plugin:ncm:debug'],
      })

      window.history.replaceState(null, '', '?tab=basic&view=debug')
      expect(await findMaintenance()).toMatchObject({
        label: '维护',
        permissions: ['system:plugins:manage'],
      })
    } finally {
      window.history.replaceState(null, '', url)
    }
  })

  it('插件管理员从工具页进入插件详情的管理入口', async () => {
    permissions.add('system:plugins:view')
    permissions.add('system:plugins:manage')
    const view = mount(NcmConsoleView)
    await vi.dynamicImportSettled()
    await flushPromises()

    const navigation = view.getComponent(VTabbar)
    expect(
      ((navigation.props('items') as Array<Record<string, string>>) ?? []).map(
        (item) => item.label,
      ),
    ).toEqual(['音乐页设置', '工具设置'])
    expect(view.find('[data-panel="settings"]').exists()).toBe(true)
    expect(view.find('[data-panel="featured"]').exists()).toBe(false)
    expect(view.getComponent(VButton).text()).toBe('插件详情')
    expect(view.getComponent(VButton).props('route')).toMatchObject({
      name: 'PluginDetail',
      query: { tab: pluginEntryTabId },
    })
    view.unmount()
  })

  it('管理员默认打开首页，并保留精选歌单的直达链接', async () => {
    permissions.add('system:plugins:manage')
    permissions.add('plugin:ncm:manage')
    const home = mount(NcmConsoleView)
    await vi.dynamicImportSettled()
    expect(home.getComponent(VTabbar).props('activeId')).toBe('music-page')
    const featuredTab = home.get('nav [role="button"][aria-pressed="false"]')
    expect(featuredTab.attributes('tabindex')).toBe('0')
    await featuredTab.trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(push).toHaveBeenCalledWith({
      query: { tab: 'featured', view: undefined, section: undefined, playlist: undefined },
    })
    home.unmount()

    currentQuery.tab = 'featured'
    const featured = mount(NcmConsoleView)
    expect(featured.find('[data-panel="featured"]').exists()).toBe(true)
    featured.unmount()
  })

  it('只有网抑云管理权限时保留精选歌单', () => {
    permissions.add('plugin:ncm:manage')
    const view = mount(NcmConsoleView)

    const navigation = view.getComponent(VTabbar)
    expect(
      ((navigation.props('items') as Array<Record<string, string>>) ?? []).map(
        (item) => item.label,
      ),
    ).toEqual(['精选歌单'])
    expect(view.find('[data-panel="featured"]').exists()).toBe(true)
    expect(view.find('[data-panel="settings"]').exists()).toBe(false)
    expect(view.findAllComponents(VButton).some((button) => button.text() === '插件详情')).toBe(false)
    view.unmount()
  })

  it('仅在离开未保存的设置表单时要求确认', async () => {
    permissions.add('system:plugins:manage')
    permissions.add('plugin:ncm:manage')
    const view = mount(NcmConsoleView)
    await vi.dynamicImportSettled()
    await flushPromises()

    const update = routeUpdate.mock.calls[0]![0]
    const leave = routeLeave.mock.calls[0]![0]
    expect(await update({ query: { tab: 'featured' } })).toBe(true)
    draft.changed = true
    expect(await update({ query: { tab: 'music-page', section: 'playback' } })).toBe(true)
    expect(warning).not.toHaveBeenCalled()

    const switchTab = update({ query: { tab: 'featured' } })
    await flushPromises()
    expect(warning).toHaveBeenCalledTimes(1)
    warning.mock.calls[0]![0].onCancel()
    expect(await switchTab).toBe(false)
    expect(view.find('[data-panel="settings"]').exists()).toBe(true)

    const leavePage = leave()
    await flushPromises()
    warning.mock.calls[1]![0].onConfirm()
    expect(await leavePage).toBe(true)
    view.unmount()
  })

  it('内容管理员拥有插件查看权限时也能打开管理入口', () => {
    permissions.add('plugin:ncm:manage')
    permissions.add('system:plugins:view')
    const view = mount(NcmConsoleView)

    expect(view.getComponent(VButton).text()).toBe('插件详情')
    expect(view.getComponent(VButton).props('route')).toMatchObject({
      name: 'PluginDetail',
      query: { tab: pluginEntryTabId },
    })
    view.unmount()
  })

  it.each([
    {
      permission: 'plugin:ncm:manage',
      destinations: ['featured'],
      tools: true,
    },
    {
      permission: 'plugin:ncm:account',
      destinations: ['account'],
      tools: true,
    },
    {
      permission: 'system:plugins:manage',
      destinations: ['music-page', 'tool-settings', 'ncm-maintenance', 'advanced'],
      tools: true,
    },
    {
      permission: 'plugin:ncm:debug',
      destinations: ['basic'],
      tools: false,
    },
  ])('管理入口按 $permission 显示对应链接', ({ permission, destinations, tools }) => {
    permissions.add(permission)
    const view = mount(NcmPluginEntryTab)
    const links = view.findAllComponents(RouterLink).map((link) => {
      const to = link.props('to') as { query: { tab: string; view?: string } }
      return [to.query.tab, to.query.view].filter(Boolean).join(':')
    })

    expect(links).toEqual(destinations)
    expect(view.findComponent(VButton).exists()).toBe(tools)
    view.unmount()
  })

  it('管理者同时拥有接口调试权限时直接显示接口调试', () => {
    permissions.add('system:plugins:manage')
    permissions.add('plugin:ncm:debug')
    const view = mount(NcmPluginEntryTab)
    const apiLinks = view.findAllComponents(RouterLink)
      .filter((link) => (link.props('to') as { query: { tab: string } }).query.tab === 'basic')

    expect(apiLinks).toHaveLength(1)
    expect(apiLinks[0]?.text()).toContain('接口调试')
    view.unmount()
  })

  it('配置精选歌单时直接打开小播放器分区', () => {
    expect(miniPlayerSettingsRoute('123')).toMatchObject({
      name: 'NcmConsole',
      query: { tab: 'tool-settings', section: 'mini-player', playlist: '123' },
    })
  })
})
