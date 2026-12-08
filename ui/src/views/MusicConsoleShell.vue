<script setup lang="ts">
import { VButton, VEmpty, VPageHeader, VSpace, VTabbar } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, defineAsyncComponent } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiMusic2Line from '~icons/ri/music-2-line'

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
  ...(canManageProviders.value ? [{ id: 'providers', label: '音源与账号池' }] : []),
  ...(canManageFeatured.value ? [{ id: 'featured', label: '精选歌单与预检' }] : []),
])

const activeTab = computed(
  () => tabs.value.find((tab) => tab.id === route.query.tab)?.id ?? tabs.value[0]?.id,
)

const settingsRoute = {
  name: 'PluginDetail',
  params: { name: 'plugin-ncm' },
  query: { tab: 'frontstage' },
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
  <VPageHeader title="多音源音乐">
    <template #icon>
      <RiMusic2Line />
    </template>
    <template #actions>
      <VSpace>
        <VButton v-if="canEditSettings" :route="settingsRoute">插件设置</VButton>
        <VButton @click="openMusicPage">
          <template #icon>
            <RiExternalLinkLine />
          </template>
          预览 /music
        </VButton>
      </VSpace>
    </template>
  </VPageHeader>

  <div class="music-console-content">
    <VTabbar
      v-if="tabs.length > 1"
      :active-id="activeTab"
      :items="tabs"
      type="outline"
      class="music-console-tabs"
      @update:active-id="selectTab"
    />

    <ConsoleProvidersView v-if="activeTab === 'providers'" />
    <ConsoleFeaturedView v-else-if="activeTab === 'featured'" />
    <VEmpty
      v-else
      title="无可用管理分区"
      message="当前账号缺少音源管理或精选歌单管理权限，请联系站点管理员。"
    />
  </div>
</template>

<style scoped>
.music-console-content {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 1rem;
  margin: 1rem;
}

.music-console-tabs {
  justify-self: start;
  max-width: 100%;
}
</style>
