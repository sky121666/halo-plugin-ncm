import { createInput } from '@formkit/vue'
import { definePlugin, type PluginTab } from '@halo-dev/ui-shared'
import { defineAsyncComponent, markRaw } from 'vue'
import RiMusic2Line from '~icons/ri/music-2-line'

const DISPLAY_NAME = '网抑云'
const statusTab = markRaw(defineAsyncComponent(() => import('./views/ConsoleStatusTab.vue')))
const cornerPickerInput = createInput(
  defineAsyncComponent(() => import('./components/MusicCornerPicker.vue')),
  { props: ['viewport'] },
)

export default definePlugin({
  components: {},
  formkit: {
    inputs: {
      musicCornerPicker: cornerPickerInput,
    },
  },
  routes: [
    {
      parentName: 'ToolsRoot',
      route: {
        path: 'music',
        name: 'MusicConsole',
        component: () => import('./views/MusicConsoleShell.vue'),
        meta: {
          title: DISPLAY_NAME,
          searchable: true,
          permissions: ['plugin:music:providers:manage', 'plugin:music:featured:manage'],
          menu: {
            name: DISPLAY_NAME,
            icon: markRaw(RiMusic2Line),
            priority: 0,
          },
        },
      },
    },
    {
      parentName: 'ToolsRoot',
      route: {
        path: 'ncm',
        redirect: { name: 'MusicConsole' },
      },
    },
  ],
  ucRoutes: [
    {
      parentName: 'Root',
      route: {
        path: '/music',
        name: 'MusicUcBinding',
        component: () => import('./views/UcBindingView.vue'),
        meta: {
          title: DISPLAY_NAME,
          searchable: true,
          menu: {
            name: DISPLAY_NAME,
            icon: markRaw(RiMusic2Line),
            priority: 10,
          },
        },
      },
    },
    {
      parentName: 'Root',
      route: {
        path: '/ncm',
        redirect: { name: 'MusicUcBinding' },
      },
    },
  ],
  extensionPoints: {
    'plugin:self:tabs:create': (): PluginTab[] => [
      {
        id: 'status',
        label: '运行状态',
        component: statusTab,
        permissions: ['system:plugins:view', 'system:plugins:manage'],
      },
    ],
    'default:editor:extension:create': async () => {
      const { ExtensionMusicCard } = await import('./editor')
      return [ExtensionMusicCard]
    },
  },
})
