<script setup lang="ts">
import {
  VAlert,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
  VLoading,
  VStatusDot,
} from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, onMounted, ref } from 'vue'
import { ncmConsoleApiClient } from '@/api'
import type { NcmGuestStatus } from '@/api/generated'
import { maintenanceTabId, pluginSettingsRoute } from '@/consoleNavigation'
import { formatGuestAttempt, guestStatusLabels } from '@/guestStatus'

const guest = ref<NcmGuestStatus>()
const loading = ref(false)
const failed = ref(false)
const canMaintain = computed(() =>
  utils.permission.has(['system:plugins:view', 'system:plugins:manage'], false),
)

async function loadGuest() {
  if (loading.value) return
  loading.value = true
  failed.value = false
  try {
    guest.value = (await ncmConsoleApiClient.guestStatus.getNcmGuestStatus()).data
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

onMounted(loadGuest)
</script>

<template>
  <section aria-label="游客状态" class="min-w-0">
    <VCard
      class="min-w-0"
      role="region"
      aria-label="游客会话"
      :aria-busy="loading"
    >
      <template #header>
        <div class="ncm-settings-heading">
          <h3 class="font-medium">游客会话</h3>
          <div class="ncm-settings-heading-actions">
            <VButton
              v-if="canMaintain"
              size="sm"
              ghost
              :route="pluginSettingsRoute(maintenanceTabId)"
            >
              维护
            </VButton>
            <VButton size="sm" :loading="loading" :disabled="loading" @click="loadGuest">
              刷新状态
            </VButton>
          </div>
        </div>
      </template>
      <VAlert
        v-if="failed"
        type="error"
        title="游客状态读取失败"
        :description="guest ? '当前显示上次读取结果。' : undefined"
        :closable="false"
        class="mb-3"
      />
      <VLoading v-if="!guest && !failed" />
      <VDescription v-if="guest" class="ncm-settings-description">
        <VDescriptionItem label="注册状态">
          <VStatusDot v-bind="guestStatusLabels[guest.state]" />
        </VDescriptionItem>
        <VDescriptionItem label="最近初始化尝试" :content="formatGuestAttempt(guest.lastAttempt)" />
      </VDescription>
    </VCard>
  </section>
</template>
