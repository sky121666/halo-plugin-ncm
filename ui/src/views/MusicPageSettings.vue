<script setup lang="ts">
import { IconArrowDownLine } from '@halo-dev/components'
import { computed, onMounted } from 'vue'
import { onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import { ncmConsoleApiClient, ncmWrite } from '@/api'
import type { NcmFrontstageSettings, NcmMusicPageMetadata } from '@/api/generated'
import SettingsForm from '@/components/SettingsForm.vue'
import { settingsSectionRoute, settingsTabId } from '@/consoleNavigation'

const api = ncmConsoleApiClient.frontstageSettings
const route = useRoute()
const router = useRouter()

function legacyDestination(hash: string) {
  if (hash === '#ncm-ai-settings') return settingsSectionRoute('music-ai')
  if (hash === '#ncm-mini-settings') return settingsSectionRoute('mini-player')
}

const entryDestination = computed(() => legacyDestination(route.hash))
onMounted(() => {
  if (entryDestination.value) void router.replace(entryDestination.value)
})
onBeforeRouteUpdate((to) => {
  if (to.path === route.path && to.query.tab === settingsTabId) {
    const destination = legacyDestination(to.hash)
    if (destination) return { ...destination, replace: true }
  }
})

async function load() {
  return (await api.getNcmFrontstageSettings()).data
}

async function save(revision: number, draft: NcmFrontstageSettings) {
  const { data } = await api.updateNcmFrontstageSettings({
    ...ncmWrite,
    ncmFrontstageConfig: {
      revision,
      settings: { ...draft, title: draft.title ?? '', description: draft.description ?? '' },
    },
  })
  return data
}

function iconSource(metadata?: NcmMusicPageMetadata) {
  return metadata?.iconSource ?? (metadata?.icon?.trim() ? 'custom' : 'site')
}

function updateMetadata(
  draft: NcmFrontstageSettings,
  key: keyof NcmMusicPageMetadata,
  value?: string,
) {
  if (key === 'icon' && iconSource(draft.metadata) !== 'custom') return
  const current = key === 'iconSource' ? iconSource(draft.metadata) : (draft.metadata?.[key] ?? '')
  if ((value ?? '') === current) return
  draft.metadata = { ...draft.metadata, [key]: value ?? '' }
  if (key === 'icon') draft.metadata.iconSource = 'custom'
}
</script>

<template>
  <SettingsForm
    v-if="!entryDestination"
    v-slot="{ draft, busy }"
    title="音乐页"
    :load="load"
    :save="save"
  >
    <FormKit
      v-model="draft.enabled"
      type="switch"
      name="enabled"
      label="开启音乐页"
      :disabled="busy"
    />
    <FormKit
      v-model="draft.title"
      type="text"
      name="title"
      label="音乐页名称"
      placeholder="网抑云"
      :disabled="busy"
    />
    <FormKit
      v-model="draft.description"
      type="textarea"
      name="description"
      label="页面描述"
      help="用于搜索摘要和链接分享。"
      :rows="3"
      :disabled="busy"
    />
    <FormKit
      v-model="draft.searchEnabled"
      type="switch"
      name="searchEnabled"
      label="开放音乐搜索"
      :disabled="busy"
    />
    <FormKit
      v-if="draft.searchEnabled"
      v-model="draft.suggestEnabled"
      type="switch"
      name="suggestEnabled"
      label="搜索联想"
      :disabled="busy"
    />
    <details class="ncm-settings-disclosure">
      <summary class="text-sm font-medium">
        图标与分享 <IconArrowDownLine aria-hidden="true" />
      </summary>
      <div class="ncm-settings-fields">
        <FormKit
          type="radio"
          name="iconSource"
          label="图标来源"
          :model-value="iconSource(draft.metadata)"
          :options="[
            { label: '站点图标', value: 'site' },
            { label: '自定义', value: 'custom' },
          ]"
          :disabled="busy"
          @update:model-value="updateMetadata(draft, 'iconSource', $event)"
        />
        <FormKit
          v-if="iconSource(draft.metadata) === 'custom'"
          type="attachment"
          name="icon"
          label="自定义图标"
          :model-value="draft.metadata?.icon"
          :accepts="['image/*']"
          width="64px"
          aspect-ratio="1"
          validation="required"
          :disabled="busy"
          @update:model-value="updateMetadata(draft, 'icon', $event)"
        />
        <FormKit
          type="text"
          name="seoTitle"
          label="分享标题"
          help="留空时使用音乐页名称。"
          :model-value="draft.metadata?.seoTitle"
          :disabled="busy"
          @update:model-value="updateMetadata(draft, 'seoTitle', $event)"
        />
        <FormKit
          type="attachment"
          name="shareImage"
          label="分享封面"
          :model-value="draft.metadata?.shareImage"
          :accepts="['image/*']"
          width="144px"
          aspect-ratio="1.91 / 1"
          :disabled="busy"
          @update:model-value="updateMetadata(draft, 'shareImage', $event)"
        />
      </div>
    </details>
  </SettingsForm>
</template>
