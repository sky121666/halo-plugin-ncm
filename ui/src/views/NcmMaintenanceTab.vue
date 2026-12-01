<script setup lang="ts">
import { utils } from '@halo-dev/ui-shared'
import { computed, defineAsyncComponent } from 'vue'
import { RouterLink } from 'vue-router'
import { accountsRoute, networkSettingsTabId, pluginSettingsRoute } from '@/consoleNavigation'

const DevicePanel = defineAsyncComponent(() => import('./DevicePanel.vue'))
const canMaintain = computed(() => utils.permission.has(['system:plugins:manage']))
const canManageAccounts = computed(() => utils.permission.has(['plugin:ncm:account']))
</script>

<template>
  <section v-if="canMaintain" class="p-4" aria-label="维护">
    <div class="ncm-settings-heading mb-4">
      <h2 class="font-medium">维护</h2>
      <nav aria-label="维护相关入口" class="ncm-settings-heading-actions">
        <RouterLink
          v-if="canManageAccounts"
          :to="accountsRoute"
          class="ncm-settings-action-link"
        >
          游客状态
        </RouterLink>
        <RouterLink
          :to="pluginSettingsRoute(networkSettingsTabId)"
          class="ncm-settings-action-link"
        >
          网络与限流
        </RouterLink>
      </nav>
    </div>
    <DevicePanel />
  </section>
</template>
