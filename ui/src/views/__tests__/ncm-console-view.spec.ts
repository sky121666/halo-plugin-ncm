import { flushPromises, mount, RouterLinkStub, type VueWrapper } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { VButton, VTabbar } from '@halo-dev/components'
import { h, type Component } from 'vue'
import { createMemoryHistory, createRouter, RouterView, type LocationQuery } from 'vue-router'
import {
  legacySettingsTabId,
  maintenanceTabId,
  miniPlayerSettingsRoute,
  musicAiSettingsTabId,
  networkSettingsTabId,
  positionSettingsTabId,
  settingsTabId,
} from '@/consoleNavigation'
import type { NcmConfigSnapshot } from '@/api/generated'
import plugin from '@/index'
import NcmConsoleView from '../NcmConsoleView.vue'

type TestRoute = { path: string; query: LocationQuery }

const {
  permissions,
  currentRoute,
  push,
  replace,
  routeUpdate,
  routeLeave,
  warning,
  success,
  configApi,
  toolSettingsApi,
} = vi.hoisted(() => ({
  permissions: new Set<string>(),
  currentRoute: { path: '/console/tools/ncm', query: {} } as TestRoute,
  push: vi.fn(),
  replace: vi.fn(),
  routeUpdate: vi.fn<(guard: (to: TestRoute) => boolean | Promise<boolean>) => void>(),
  routeLeave: vi.fn<(guard: () => boolean | Promise<boolean>) => void>(),
  warning: vi.fn<(options: { onConfirm: () => void; onCancel: () => void }) => void>(),
  success: vi.fn(),
  configApi: {
    getNcmMyConfig: vi.fn(),
    getNcmConfigDefaults: vi.fn(),
    publishNcmConfigDefaults: vi.fn(),
  },
  toolSettingsApi: {
    getNcmPlaybackSettings: vi.fn(),
    updateNcmPlaybackSettings: vi.fn(),
  },
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api')>()
  return {
    ...actual,
    ncmApiClient: { clientConfig: configApi },
    ncmConsoleApiClient: { ...actual.ncmConsoleApiClient, toolSettings: toolSettingsApi },
  }
})

vi.mock('@halo-dev/ui-shared', () => ({
  definePlugin: (definition: unknown) => definition,
  utils: {
    permission: {
      has: (required: string[], any = true) =>
        any
          ? required.some((id) => permissions.has(id))
          : required.every((id) => permissions.has(id)),
    },
  },
}))

vi.mock('@halo-dev/components', () => ({
  Dialog: { warning },
  Toast: { success },
  VCard: { template: '<section><slot /><slot name="footer" /></section>' },
  VAlert: {
    props: ['title'],
    template: '<div role="alert">{{ title }}<slot name="actions" /></div>',
  },
  VPageHeader: { template: '<div><slot name="actions" /></div>' },
  VButton: {
    props: ['route', 'disabled'],
    template: '<button :disabled="disabled"><slot /></button>',
  },
  VSwitch: {
    props: ['modelValue', 'disabled', 'loading'],
    emits: ['update:modelValue'],
    template: `<button role="switch" :aria-checked="modelValue" :disabled="disabled || loading"
      @click="$emit('update:modelValue', !modelValue)" />`,
  },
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

vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  onBeforeRouteUpdate: routeUpdate,
  onBeforeRouteLeave: routeLeave,
  useRoute: () => currentRoute,
  useRouter: () => ({ push, replace }),
}))

vi.mock('../NcmAccountsView.vue', () => ({
  __esModule: true,
  default: { template: '<div data-panel="guest" />' },
}))

vi.mock('../FeaturedPanel.vue', () => ({
  default: { template: '<div data-panel="featured" />' },
}))

async function detailTabs(search: string) {
  const url = window.location.href
  try {
    window.history.replaceState(null, '', `?${search}`)
    return await plugin.extensionPoints!['plugin:self:tabs:create']!()
  } finally {
    window.history.replaceState(null, '', url)
  }
}

async function mountDetailTab(component: Component) {
  const view = mount(
    { render: () => h(component) },
    {
      global: { stubs: { FormKit: true, RouterLink: RouterLinkStub } },
    },
  )
  await vi.dynamicImportSettled()
  await flushPromises()
  return view
}

describe('网抑云工具与插件设置', () => {
  beforeEach(() => {
    permissions.clear()
    currentRoute.path = '/console/tools/ncm'
    currentRoute.query = {}
    vi.resetAllMocks()
  })

  it('作为 Halo 系统工具的子菜单注册，同时保留原链接跳转', async () => {
    const entry = plugin.routes?.[0]
    const route = entry && 'route' in entry ? entry.route : entry
    expect(entry).toMatchObject({ parentName: 'ToolsRoot' })
    expect(route?.path).toBe('ncm')
    expect(route?.meta?.permissions).toEqual(['plugin:ncm:manage', 'plugin:ncm:account'])
    expect(route?.meta?.menu).not.toHaveProperty('group')
    expect(plugin.routes?.[1]).toMatchObject({ parentName: 'Root', route: { path: '/ncm' } })
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', name: 'Root', component: RouterView },
        { path: '/tools', name: 'ToolsRoot', component: RouterView },
        { path: '/plugins/:name', name: 'PluginDetail', component: RouterView },
      ],
    })
    for (const entry of plugin.routes ?? []) {
      if ('route' in entry) router.addRoute(entry.parentName, entry.route)
      else router.addRoute(entry)
    }
    for (const [search, destination] of [
      ['tab=music-page', '/plugins/plugin-ncm?tab=ncm-general'],
      ['tab=tool-settings&playlist=123', '/plugins/plugin-ncm?tab=ncm-position'],
      ['tab=tool-settings&section=music-ai', '/plugins/plugin-ncm?tab=ai'],
      ['tab=maintenance&view=api', '/plugins/plugin-ncm?tab=ncm-maintenance'],
      ['tab=account', '/tools/ncm?tab=account'],
      ['tab=featured', '/tools/ncm?tab=featured'],
    ]) {
      await router.push(`/ncm?${search}`)
      expect(router.currentRoute.value.fullPath).toBe(destination)
    }
  })

  it('系统工具页只展示数据操作，插件权限另给设置入口', async () => {
    for (const permission of [
      'plugin:ncm:manage',
      'plugin:ncm:account',
      'system:plugins:view',
      'system:plugins:manage',
    ]) {
      permissions.add(permission)
    }
    const view = mount(NcmConsoleView)
    const data = view.getComponent(VTabbar)
    expect(data.props('items')).toEqual([
      { id: 'featured', label: '精选歌单' },
      { id: 'account', label: '游客状态' },
    ])
    expect(data.props('activeId')).toBe('featured')
    expect(view.find('[data-panel="featured"]').exists()).toBe(true)
    expect(view.getComponent(VButton).text()).toBe('插件设置')
    expect(view.getComponent(VButton).props('route')).toEqual({
      name: 'PluginDetail',
      params: { name: 'plugin-ncm' },
      query: { tab: settingsTabId },
    })
    const guestTab = view.get('nav [role="button"][aria-pressed="false"]')
    expect(guestTab.attributes('tabindex')).toBe('0')
    await guestTab.trigger('keydown', { key: 'Enter' })
    expect(push).toHaveBeenCalledExactlyOnceWith({ query: { tab: 'account' } })
    view.unmount()

    currentRoute.query = { tab: 'account' }
    const guest = mount(NcmConsoleView)
    await vi.dynamicImportSettled()
    expect(guest.getComponent(VTabbar).props('activeId')).toBe('account')
    expect(guest.find('[data-panel="guest"]').exists()).toBe(true)
    expect(guest.find('[data-panel="featured"]').exists()).toBe(false)
    guest.unmount()
  })

  it.each([
    { grants: ['plugin:ncm:manage'], requested: 'account', panel: 'featured' },
    { grants: ['plugin:ncm:account'], requested: 'featured', panel: 'guest' },
    {
      grants: ['plugin:ncm:manage', 'system:plugins:view'],
      requested: 'account',
      panel: 'featured',
    },
    {
      grants: ['plugin:ncm:account', 'system:plugins:manage'],
      requested: 'featured',
      panel: 'guest',
    },
  ])('只有 $grants 时显示 $panel，禁止进入其他分区和设置', async ({ grants, requested, panel }) => {
    grants.forEach((id) => permissions.add(id))
    currentRoute.query.tab = requested
    const view = mount(NcmConsoleView)
    await vi.dynamicImportSettled()
    expect(view.findComponent(VTabbar).exists()).toBe(false)
    expect(view.findAll('[data-panel]').map((item) => item.attributes('data-panel'))).toEqual([
      panel,
    ])
    expect(view.findComponent(VButton).exists()).toBe(false)
    view.unmount()
  })

  it.each([
    { grants: ['plugin:ncm:debug'] },
    { grants: ['plugin:ncm:debug', 'system:plugins:manage'] },
  ])('持有 $grants 时插件详情常驻管理页签按用途排列', async ({ grants }) => {
    grants.forEach((id) => permissions.add(id))
    const tabs = await detailTabs(`tab=${maintenanceTabId}&view=api`)
    expect(tabs.map(({ id, label, permissions }) => ({ id, label, permissions }))).toEqual([
      { id: settingsTabId, label: '音乐页', permissions: ['system:plugins:manage'] },
      { id: positionSettingsTabId, label: '主题播放器', permissions: ['system:plugins:manage'] },
      { id: musicAiSettingsTabId, label: '音乐 AI', permissions: ['system:plugins:manage'] },
      { id: networkSettingsTabId, label: '网络与限流', permissions: ['system:plugins:manage'] },
      { id: maintenanceTabId, label: '维护', permissions: ['system:plugins:manage'] },
    ])
  })

  it.each([
    { search: 'tab=ncm-entry', tab: settingsTabId, hash: '' },
    { search: `tab=${legacySettingsTabId}&section=music-ai`, tab: musicAiSettingsTabId, hash: '' },
    { search: 'tab=ncm-entry&playlist=123', tab: positionSettingsTabId, hash: '' },
    { search: 'tab=basic&view=debug', tab: maintenanceTabId, hash: '' },
  ])('旧插件页签 $search 只向管理员提供跳转', async ({ search, tab, hash }) => {
    currentRoute.query = Object.fromEntries(new URLSearchParams(search))
    const tabs = await detailTabs(search)
    const legacy = tabs.find((item) => item.id === currentRoute.query.tab)
    expect(legacy).toMatchObject({ label: '设置', permissions: ['system:plugins:manage'] })
    const view = await mountDetailTab(legacy!.component)
    const destination = {
      name: 'PluginDetail',
      params: { name: 'plugin-ncm' },
      query: { tab },
      ...(hash ? { hash } : {}),
    }
    expect(replace).toHaveBeenCalledExactlyOnceWith(destination)
    expect(view.getComponent(RouterLinkStub).props('to')).toEqual(destination)
    view.unmount()
  })

  it('精选歌单页打开主题播放器', () => {
    expect(miniPlayerSettingsRoute).toEqual({
      name: 'PluginDetail',
      params: { name: 'plugin-ncm' },
      query: { tab: positionSettingsTabId },
    })
  })

  const defaults = {
    schemaVersion: 1,
    revision: 'r1',
    config: { wide: { x: 0.2, y: 0.7 }, compact: { x: 0.4, y: 0.6 } },
  } satisfies NcmConfigSnapshot

  async function openPositionSettings(canPublishSite = true) {
    currentRoute.path = '/console/plugins/plugin-ncm'
    currentRoute.query = { tab: positionSettingsTabId }
    configApi.getNcmMyConfig.mockResolvedValue({ data: { canPublishSite } })
    configApi.getNcmConfigDefaults.mockResolvedValue({ data: defaults })
    toolSettingsApi.getNcmPlaybackSettings.mockResolvedValue({
      data: {
        revision: 1, miniPlayer: { enabled: false, playlistId: '' }, playlists: [],
        resume: true, musicPageEnabled: true, selectedPlaylistAvailable: false,
      },
    })
    const tabs = await detailTabs(`tab=${positionSettingsTabId}`)
    const position = tabs.find((tab) => tab.id === positionSettingsTabId)!
    return mountDetailTab(position.component)
  }

  function positionButtons(view: VueWrapper) {
    const buttons = view.findAll('button')
    return {
      reset: buttons.find((button) => button.text() === '使用右下角')!,
      save: buttons.find((button) => button.text() === '保存默认位置')!,
    }
  }

  it('没有站点发布权限时不读取默认位置或显示保存操作', async () => {
    const view = await openPositionSettings(false)
    expect(configApi.getNcmMyConfig).toHaveBeenCalledExactlyOnceWith({ clientId: 'mini-player' })
    expect(configApi.getNcmConfigDefaults).not.toHaveBeenCalled()
    expect(view.find('[aria-label="默认悬浮位置"]').exists()).toBe(false)
    expect(configApi.publishNcmConfigDefaults).not.toHaveBeenCalled()
    view.unmount()
  })

  it('仅在离开未保存的播放器位置设置时要求确认', async () => {
    const view = await openPositionSettings()
    const { reset, save } = positionButtons(view)
    const update = routeUpdate.mock.calls[0]![0]
    const leave = routeLeave.mock.calls[0]![0]
    const maintenance = { path: currentRoute.path, query: { tab: maintenanceTabId } }
    expect(await update(maintenance)).toBe(true)
    expect(await leave()).toBe(true)
    expect(save.element.disabled).toBe(true)

    await reset.trigger('click')
    expect(
      await update({
        path: currentRoute.path,
        query: { tab: positionSettingsTabId, section: 'preview' },
      }),
    ).toBe(true)
    expect(warning).not.toHaveBeenCalled()
    const switchTab = update(maintenance)
    expect(warning).toHaveBeenCalledTimes(1)
    warning.mock.calls[0]![0].onCancel()
    expect(await switchTab).toBe(false)
    expect(save.element.disabled).toBe(false)

    const leavePage = leave()
    expect(warning).toHaveBeenCalledTimes(2)
    warning.mock.calls[1]![0].onConfirm()
    expect(await leavePage).toBe(true)
    expect(configApi.publishNcmConfigDefaults).not.toHaveBeenCalled()
    view.unmount()
  })

  it('保存默认位置按读取的版本发布，失败保留草稿，成功后允许直接离开', async () => {
    const config = { compact: defaults.config.compact }
    configApi.publishNcmConfigDefaults
      .mockRejectedValueOnce(new Error('写入失败'))
      .mockResolvedValueOnce({ data: { ...defaults, revision: 'r2', config } })
    const view = await openPositionSettings()
    const { reset, save } = positionButtons(view)
    const leave = routeLeave.mock.calls[0]![0]
    expect(configApi.getNcmMyConfig).toHaveBeenCalledExactlyOnceWith({ clientId: 'mini-player' })
    expect(configApi.getNcmConfigDefaults).toHaveBeenCalledExactlyOnceWith({
      clientId: 'mini-player',
    })
    await reset.trigger('click')
    await save.trigger('click')
    await flushPromises()
    expect(view.get('[role="alert"]').text()).toBe('默认位置保存失败，请重试。')
    expect(success).not.toHaveBeenCalled()
    expect(save.element.disabled).toBe(false)
    const pending = leave()
    warning.mock.calls[0]![0].onCancel()
    expect(await pending).toBe(false)

    await save.trigger('click')
    await flushPromises()
    const request = {
      clientId: 'mini-player',
      xNCMRequest: '1',
      ncmConfigWrite: {
        schemaVersion: defaults.schemaVersion,
        revision: defaults.revision,
        config,
      },
    }
    expect(configApi.publishNcmConfigDefaults.mock.calls).toEqual([[request], [request]])
    expect(success).toHaveBeenCalledExactlyOnceWith('已保存站点默认位置')
    expect(save.element.disabled).toBe(true)
    expect(await leave()).toBe(true)
    expect(warning).toHaveBeenCalledTimes(1)
    view.unmount()
  })
})
