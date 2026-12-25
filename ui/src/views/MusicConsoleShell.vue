<script setup lang="ts">
import './consoleLayout.css'
import { VButton, VEmpty, VPageHeader, VPageShell, VSpace, VTabbar } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, defineAsyncComponent, provide, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiMusic2Line from '~icons/ri/music-2-line'
import RiSettings3Line from '~icons/ri/settings-3-line'
import { useMusicBranding } from '@/composables/useMusicBranding'
import {
  UNSAVED_LEAVE_GUARD_KEY,
  type UnsavedLeaveGuard,
} from '@/composables/useUnsavedChangesWarning'

const ConsoleProvidersView = defineAsyncComponent(() => import('./ConsoleProvidersView.vue'))
const ConsoleFeaturedView = defineAsyncComponent(() => import('./ConsoleFeaturedView.vue'))

const route = useRoute()
const router = useRouter()
const { branding, hasCustomIcon } = useMusicBranding()
const iconFailed = ref(false)
const tabLeaveGuard = ref<UnsavedLeaveGuard | null>(null)
provide(UNSAVED_LEAVE_GUARD_KEY, tabLeaveGuard)

const canManageProviders = computed(() =>
  utils.permission.has(['plugin:music:providers:manage']),
)
const canManageFeatured = computed(() => utils.permission.has(['plugin:music:featured:manage']))
const canEditSettings = computed(() =>
  utils.permission.has(['system:plugins:view', 'system:plugins:manage'], false),
)

const tabs = computed(() => [
  ...(canManageProviders.value ? [{ id: 'providers', label: '音源' }] : []),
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

async function selectTab(id: string | number) {
  if (id === activeTab.value) return
  if (tabLeaveGuard.value) {
    const allowed = await tabLeaveGuard.value()
    if (!allowed) return
  }
  void router.push({ query: { ...route.query, tab: String(id) } })
}

function openMusicPage() {
  window.open('/music', '_blank', 'noopener,noreferrer')
}
</script>

<template>
  <VPageShell>
    <template #header>
      <VPageHeader :title="branding.title">
        <template #icon>
          <img
            v-if="hasCustomIcon && !iconFailed"
            :src="branding.icon"
            :alt="branding.title"
            class="wb-brand-icon"
            @error="iconFailed = true"
          />
          <RiMusic2Line v-else />
        </template>
        <template #actions>
          <VSpace spacing="xs">
            <VButton v-if="canEditSettings" size="sm" :route="settingsRoute">
              <template #icon><RiSettings3Line /></template>
              设置
            </VButton>
            <VButton v-if="branding.pageEnabled" size="sm" @click="openMusicPage">
              <template #icon><RiExternalLinkLine /></template>
              音乐页
            </VButton>
          </VSpace>
        </template>
      </VPageHeader>
    </template>

    <div class="music-scope wb-canvas">
      <nav v-if="tabs.length > 1" class="wb-tab-nav" aria-label="网抑云管理分区">
        <VTabbar
          :active-id="activeTab"
          :items="tabs"
          variant="outline"
          @update:active-id="selectTab"
        />
      </nav>

      <ConsoleProvidersView v-if="activeTab === 'providers'" />
      <ConsoleFeaturedView v-else-if="activeTab === 'featured'" />
      <VEmpty v-else title="无可用分区" />
    </div>
  </VPageShell>
</template>
