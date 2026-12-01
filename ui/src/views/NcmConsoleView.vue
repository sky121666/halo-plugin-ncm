<script setup lang="ts">
import { VButton, VPageHeader, VTabbar } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, defineAsyncComponent, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import RiMusic2Line from '~icons/ri/music-2-line'
import {
  accountsTabId,
  featuredTabId,
  musicPageSettingsRoute,
  pluginDisplayName,
} from '@/consoleNavigation'
import { vKeyboardTabbar } from './console-tabbar'
import FeaturedPanel from './FeaturedPanel.vue'

const NcmAccountsView = defineAsyncComponent(() => import('./NcmAccountsView.vue'))
const route = useRoute()
const router = useRouter()
const tabsShell = ref<HTMLElement>()
const canManageFeatured = computed(() => utils.permission.has(['plugin:ncm:manage']))
const canManageAccounts = computed(() => utils.permission.has(['plugin:ncm:account']))
const canEditSettings = computed(() =>
  utils.permission.has(['system:plugins:view', 'system:plugins:manage'], false),
)
const tabs = computed(() => [
  ...(canManageFeatured.value ? [{ id: featuredTabId, label: '精选歌单' }] : []),
  ...(canManageAccounts.value ? [{ id: accountsTabId, label: '游客状态' }] : []),
])
const activeTab = computed(
  () => tabs.value.find((tab) => tab.id === route.query.tab)?.id ?? tabs.value[0]?.id,
)

watch(
  activeTab,
  async () => {
    await nextTick()
    tabsShell.value
      ?.querySelector<HTMLElement>('.tabbar-item-active')
      ?.scrollIntoView?.({ block: 'nearest', inline: 'center' })
  },
  { immediate: true, flush: 'post' },
)
function selectTab(tab: string | number) {
  if (tab === activeTab.value) return
  void router.push({ query: { tab } })
}
</script>

<template>
  <VPageHeader :title="pluginDisplayName">
    <template #icon>
      <RiMusic2Line />
    </template>
    <template #actions>
      <VButton v-if="canEditSettings" :route="musicPageSettingsRoute"> 插件设置 </VButton>
    </template>
  </VPageHeader>

  <div class="ncm-console-content">
    <nav
      v-if="tabs.length > 1"
      ref="tabsShell"
      aria-label="网抑云管理分区"
      class="ncm-console-navigation"
    >
      <VTabbar
        v-keyboard-tabbar
        :active-id="activeTab"
        :items="tabs"
        class="ncm-console-tabs"
        type="outline"
        @update:active-id="selectTab"
      />
    </nav>
    <NcmAccountsView v-if="activeTab === accountsTabId" />
    <FeaturedPanel v-else-if="activeTab === featuredTabId" />
  </div>
</template>

<style scoped>
.ncm-console-content {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 1rem;
  margin-block: 1rem;
}

.ncm-console-navigation {
  justify-self: start;
  max-width: 100%;
  min-width: 0;
}

@media (max-width: 640px) {
  .ncm-console-content {
    margin-block: 0.75rem;
  }

  .ncm-console-tabs :deep(.tabbar-item) {
    height: 2.75rem;
    padding-inline: 0.3125rem;
    font-size: 0.8125rem;
  }

  .ncm-console-tabs :deep(.tabbar-items) {
    gap: 0.125rem;
    scroll-padding-inline: 3rem;
  }

  .ncm-console-tabs :deep(.indicator) {
    width: 2.75rem;
  }
}
</style>
