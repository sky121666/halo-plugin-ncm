import { definePlugin, type PluginTab } from '@halo-dev/ui-shared'
import { defineAsyncComponent, markRaw } from 'vue'
import RiMusic2Line from '~icons/ri/music-2-line'
import {
  legacyConsoleDestination,
  legacyDebugTabId,
  legacySettingsTabId,
  maintenanceTabId,
  musicAiSettingsTabId,
  pluginDisplayName,
  positionSettingsTabId,
} from '@/consoleNavigation'
import { enablePluginDetailTabbar } from './views/console-tabbar'
import './views/console-settings.css'

const maintenanceTab = markRaw(defineAsyncComponent(() => import('./views/NcmMaintenanceTab.vue')))
const positionSettingsTab = markRaw(
  defineAsyncComponent(() => import('./views/MiniPlayerPositionSettings.vue')),
)
const legacySettingsTab = markRaw(
  defineAsyncComponent(() => import('./views/NcmLegacySettingsTab.vue')),
)

export default definePlugin({
  components: {},
  // Halo 系统工具下的音乐数据入口。
  routes: [
    {
      parentName: 'ToolsRoot',
      route: {
        path: 'ncm',
        name: 'NcmConsole',
        component: () => import('./views/NcmConsoleView.vue'),
        meta: {
          title: pluginDisplayName,
          searchable: true,
          permissions: ['plugin:ncm:manage', 'plugin:ncm:account'],
          menu: {
            name: pluginDisplayName,
            icon: markRaw(RiMusic2Line),
            priority: 0,
          },
        },
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/ncm',
        redirect: ({ query }) => legacyConsoleDestination(query),
      },
    },
  ],
  // 个人中心：注册用户绑定自己的网易云账号
  ucRoutes: [
    {
      parentName: 'Root',
      route: {
        path: '/ncm',
        name: 'NcmUcBinding',
        component: () => import('./views/NcmUcBindingView.vue'),
        meta: {
          title: pluginDisplayName,
          searchable: true,
          menu: {
            name: pluginDisplayName,
            icon: markRaw(RiMusic2Line),
            priority: 10,
          },
        },
      },
    },
  ],
  extensionPoints: {
    'plugin:self:tabs:create': (): PluginTab[] => {
      enablePluginDetailTabbar()
      const query = new URLSearchParams(window.location.search)
      const tabs: PluginTab[] = [
        {
          id: positionSettingsTabId,
          label: '播放器位置',
          component: positionSettingsTab,
          permissions: ['system:plugins:manage'],
        },
        {
          id: maintenanceTabId,
          label: '维护',
          component: maintenanceTab,
          permissions: ['system:plugins:manage'],
        },
      ]
      const tab = query.get('tab')
      if (tab === musicAiSettingsTabId || tab === legacySettingsTabId || tab === legacyDebugTabId) {
        tabs.push({
          id: tab,
          label: '设置',
          component: legacySettingsTab,
          permissions: ['system:plugins:manage'],
        })
      }
      return tabs
    },
    // 默认编辑器的音乐卡片。按需加载，不进入后台首屏。
    'default:editor:extension:create': async () => {
      const { ExtensionNcmCard } = await import('./editor')
      return [ExtensionNcmCard]
    },
  },
})
