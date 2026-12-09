<script setup lang="ts">
import './consoleLayout.css'
import { VButton, VEmpty, VPageHeader, VSpace, VTabbar } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, defineAsyncComponent } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiMusic2Line from '~icons/ri/music-2-line'
import RiPulseLine from '~icons/ri/pulse-line'
import RiSettings3Line from '~icons/ri/settings-3-line'

const ConsoleProvidersView = defineAsyncComponent(() => import('./ConsoleProvidersView.vue'))
const ConsoleFeaturedView = defineAsyncComponent(() => import('./ConsoleFeaturedView.vue'))

const route = useRoute()
const router = useRouter()

const canManageProviders = computed(() =>
  utils.permission.has(['plugin:music:providers:manage']),
)
const canManageFeatured = computed(() => utils.permission.has(['plugin:music:featured:manage']))
const canEditSettings = computed(() =>
  utils.permission.has(['system:plugins:view', 'system:plugins:manage'], false),
)

const tabs = computed(() => [
  ...(canManageProviders.value ? [{ id: 'providers', label: '音源管理' }] : []),
  ...(canManageFeatured.value ? [{ id: 'featured', label: '精选歌单' }] : []),
])

const activeTab = computed(
  () => tabs.value.find((tab) => tab.id === route.query.tab)?.id ?? tabs.value[0]?.id,
)

const settingsRoute = {
  name: 'PluginDetail',
  params: { name: 'plugin-ncm' },
  query: { tab: 'frontstage' },
}

const statusRoute = {
  name: 'PluginDetail',
  params: { name: 'plugin-ncm' },
  query: { tab: 'status' },
}

function selectTab(id: string | number) {
  if (id === activeTab.value) return
  void router.push({ query: { ...route.query, tab: String(id) } })
}

function openMusicPage() {
  window.open('/music', '_blank', 'noopener,noreferrer')
}
</script>

<template>
  <VPageHeader title="网抑云">
    <template #icon>
      <RiMusic2Line />
    </template>
    <template #actions>
      <VSpace>
        <VButton v-if="canEditSettings" :route="statusRoute">
          <template #icon>
            <RiPulseLine />
          </template>
          运行状态
        </VButton>
        <VButton v-if="canEditSettings" :route="settingsRoute">
          <template #icon>
            <RiSettings3Line />
          </template>
          插件设置
        </VButton>
        <VButton @click="openMusicPage">
          <template #icon>
            <RiExternalLinkLine />
          </template>
          打开音乐页
        </VButton>
      </VSpace>
    </template>
  </VPageHeader>

  <div class="music-scope music-page">
    <nav v-if="tabs.length > 1" aria-label="网抑云管理分区" class="music-page-tabs">
      <VTabbar
        :active-id="activeTab"
        :items="tabs"
        type="outline"
        @update:active-id="selectTab"
      />
    </nav>

    <ConsoleProvidersView v-if="activeTab === 'providers'" />
    <ConsoleFeaturedView v-else-if="activeTab === 'featured'" />
    <VEmpty
      v-else
      title="无可用管理分区"
      message="当前账号缺少音源管理或精选歌单管理权限。"
    />
  </div>
</template>
