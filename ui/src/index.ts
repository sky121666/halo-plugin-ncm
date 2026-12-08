import { definePlugin } from '@halo-dev/ui-shared'
import { markRaw } from 'vue'
import RiMusic2Line from '~icons/ri/music-2-line'

const DISPLAY_NAME = '多音源音乐'

export default definePlugin({
  components: {},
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
          title: '音乐账号绑定',
          searchable: true,
          menu: {
            name: '音乐账号',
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
    'default:editor:extension:create': async () => {
      const { ExtensionMusicCard } = await import('./editor')
      return [ExtensionMusicCard]
    },
  },
})
