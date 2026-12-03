<script setup lang="ts">
import { onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  legacyDebugTabId,
  maintenanceTabId,
  musicAiSettingsTabId,
  pluginSettingsRoute,
  settingsSectionRoute,
} from '@/consoleNavigation'

const router = useRouter()
const route = useRoute()
const section =
  route.query.tab === musicAiSettingsTabId || route.query.section === 'music-ai'
    ? 'music-ai'
    : route.query.section === 'mini-player' || route.query.playlist
      ? 'mini-player'
      : 'music-page'
const fromDebug = route.query.tab === legacyDebugTabId
const destination = fromDebug
  ? pluginSettingsRoute(maintenanceTabId)
  : settingsSectionRoute(section)
onMounted(() => void router.replace(destination))
</script>

<template>
  <RouterLink :to="destination" class="m-4 inline-block text-sm underline underline-offset-4">
    {{
      fromDebug
        ? '打开维护'
        : section === 'mini-player'
          ? '打开主题播放器'
          : section === 'music-ai'
            ? '打开音乐 AI'
            : '打开音乐页'
    }}
  </RouterLink>
</template>
