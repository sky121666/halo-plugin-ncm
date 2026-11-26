<script setup lang="ts">
import { Dialog, VButton, VPageHeader, VTabbar } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, defineAsyncComponent, nextTick, provide, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import RiMusic2Line from '~icons/ri/music-2-line'
import {
  accountsTabId,
  apiDebugTabId,
  featuredTabId,
  maintenanceTabId,
  musicPageTabId,
  musicPageSettingsLabel,
  toolSettingsTabId,
  pluginDisplayName,
  pluginEntryTabId,
  pluginSettingsRoute,
} from '@/consoleNavigation'
import { vKeyboardTabbar } from './console-tabbar'
import FeaturedPanel from './FeaturedPanel.vue'
import { settingsDraftsKey } from './settings-drafts'
import './console-settings.css'

const MusicPageSettings = defineAsyncComponent(() => import('./MusicPageSettings.vue'))
const NcmAccountsView = defineAsyncComponent(() => import('./NcmAccountsView.vue'))
const NcmToolSettingsView = defineAsyncComponent(() => import('./NcmToolSettingsView.vue'))
const route = useRoute()
const router = useRouter()
const tabsShell = ref<HTMLElement>()
const canViewPlugin = computed(() => utils.permission.has(['system:plugins:view']))
const canManageFeatured = computed(() => utils.permission.has(['plugin:ncm:manage']))
const canManageAccounts = computed(() => utils.permission.has(['plugin:ncm:account']))
const canEditSettings = computed(() => utils.permission.has(['system:plugins:manage']))
const canDebug = computed(() => utils.permission.has(['plugin:ncm:debug']))
const tabs = computed(() => [
  ...(canEditSettings.value ? [{ id: musicPageTabId, label: musicPageSettingsLabel }] : []),
  ...(canManageFeatured.value ? [{ id: featuredTabId, label: '精选歌单' }] : []),
  ...(canManageAccounts.value ? [{ id: accountsTabId, label: '账号与游客' }] : []),
  ...(canEditSettings.value ? [{ id: toolSettingsTabId, label: '工具设置' }] : []),
])
function findTab(queryTab: unknown) {
  return tabs.value.find((tab) => tab.id === queryTab)?.id ?? tabs.value[0]?.id
}

const activeTab = computed(() => findTab(route.query.tab))
const drafts = new Set<() => boolean | Promise<boolean>>()
provide(settingsDraftsKey, drafts)

let leaveConfirmation: Promise<boolean> | undefined

async function checkDrafts() {
  const unsaved = await Promise.all([...drafts].map((check) => check()))
  if (!unsaved.some(Boolean)) return true

  return new Promise<boolean>((resolve) => {
    Dialog.warning({
      title: '还有未保存的修改',
      description: '离开后会丢失这次修改。',
      confirmType: 'danger',
      confirmText: '放弃修改',
      cancelText: '继续编辑',
      onConfirm: () => resolve(true),
      onCancel: () => resolve(false),
    })
  })
}

function confirmLeaving() {
  leaveConfirmation ??= checkDrafts().finally(() => {
    leaveConfirmation = undefined
  })
  return leaveConfirmation
}

onBeforeRouteLeave(confirmLeaving)
onBeforeRouteUpdate((to) => {
  if (findTab(to.query.tab) !== activeTab.value) return confirmLeaving()
  return true
})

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
watch(
  [() => route.query.tab, canViewPlugin, canEditSettings, canDebug],
  ([tab, canView, canEdit, debug]) => {
    if (route.name !== 'NcmConsole' || !canView || tab !== 'maintenance') return
    if (route.query.view === 'api' && debug) {
      void router.replace(pluginSettingsRoute(apiDebugTabId))
    } else if (canEdit) {
      void router.replace(pluginSettingsRoute(maintenanceTabId))
    }
  },
  { immediate: true },
)

function selectTab(tab: string | number) {
  if (tab === activeTab.value) return
  void router.push({
    query: { ...route.query, tab, view: undefined, section: undefined, playlist: undefined },
  })
}
</script>

<template>
  <VPageHeader :title="pluginDisplayName">
    <template #icon>
      <RiMusic2Line />
    </template>
    <template #actions>
      <VButton v-if="canViewPlugin" :route="pluginSettingsRoute(pluginEntryTabId)">
        插件详情
      </VButton>
    </template>
  </VPageHeader>

  <div class="ncm-console-content">
    <nav ref="tabsShell" aria-label="网抑云管理分区" class="ncm-console-navigation">
      <VTabbar
        v-keyboard-tabbar
        :active-id="activeTab"
        :items="tabs"
        class="ncm-console-tabs"
        type="outline"
        @update:active-id="selectTab"
      />
    </nav>
    <MusicPageSettings v-if="activeTab === musicPageTabId" />
    <NcmAccountsView v-else-if="activeTab === accountsTabId" />
    <NcmToolSettingsView v-else-if="activeTab === toolSettingsTabId" />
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
