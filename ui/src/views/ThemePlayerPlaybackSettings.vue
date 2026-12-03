<script setup lang="ts">
import { Toast, VAlert, VButton, VCard, VSwitch } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { isAxiosError } from 'axios'
import { computed, onMounted, ref, shallowRef, watch } from 'vue'
import { ncmConsoleApiClient, ncmWrite } from '@/api'
import type { NcmMiniPlayerSettings, NcmPlaybackSettings } from '@/api/generated'
import { featuredRoute, musicPageSettingsRoute } from '@/consoleNavigation'
import { errorText } from './featured'

const emit = defineEmits<{ 'update:dirty': [dirty: boolean] }>()
const api = ncmConsoleApiClient.toolSettings
const config = shallowRef<NcmPlaybackSettings>()
const draft = ref<NcmMiniPlayerSettings>({ enabled: false, playlistId: '' })
const resume = ref(false)
const busy = ref(false)
const conflict = ref(false)
const error = ref('')
const playlists = computed(() => config.value?.playlists ?? [])
const canManagePlaylists = computed(() => utils.permission.has(['plugin:ncm:manage']))
const playerChanged = computed(() => {
  const saved = config.value?.miniPlayer
  return (
    !!saved &&
    (draft.value.enabled !== saved.enabled || draft.value.playlistId !== saved.playlistId)
  )
})
const changed = computed(
  () =>
    !!config.value &&
    (playerChanged.value ||
      (draft.value.showFloating ?? true) !== (config.value.miniPlayer.showFloating ?? true) ||
      (draft.value.autoplayOnEntry ?? false) !== (config.value.miniPlayer.autoplayOnEntry ?? false) ||
      resume.value !== config.value.resume),
)
const validSelection = computed(() =>
  draft.value.playlistId === config.value?.miniPlayer.playlistId
    ? config.value.selectedPlaylistAvailable
    : playlists.value.some(({ id }) => id === draft.value.playlistId),
)
const canSave = computed(
  () =>
    changed.value &&
    !conflict.value &&
    !busy.value &&
    (!playerChanged.value ||
      !draft.value.enabled ||
      (config.value?.musicPageEnabled && validSelection.value)),
)
const options = computed(() => {
  const available = playlists.value.map(({ id, title }) => ({ label: title, value: id }))
  const savedId = config.value?.miniPlayer.playlistId
  if (savedId && !available.some(({ value }) => value === savedId)) {
    available.unshift({ label: '原歌单暂不可用', value: savedId })
  }
  return available
})
watch(changed, (dirty) => emit('update:dirty', dirty))

function apply(data: NcmPlaybackSettings) {
  config.value = data
  draft.value = { ...data.miniPlayer }
  resume.value = data.resume
  conflict.value = false
}

async function load() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    apply((await api.getNcmPlaybackSettings()).data)
  } catch (reason) {
    error.value =
      isAxiosError(reason) && reason.response?.status === 403
        ? '没有读取播放设置的权限'
        : '读取播放设置失败，请重试'
  } finally {
    busy.value = false
  }
}

onMounted(load)

async function save() {
  const saved = config.value
  if (!saved || busy.value || !canSave.value) return

  busy.value = true
  error.value = ''
  try {
    const { data } = await api.updateNcmPlaybackSettings({
      ...ncmWrite,
      ncmPlaybackSettingsWrite: {
        revision: saved.revision,
        miniPlayer: { ...draft.value },
        resume: resume.value,
      },
    })
    apply(data)
    Toast.success('已保存播放设置')
  } catch (reason) {
    const status = isAxiosError(reason) ? reason.response?.status : undefined
    conflict.value = status === 409
    error.value = conflict.value
      ? '设置已在别处更新，请载入最新设置'
      : status === 403
        ? '没有保存播放设置的权限'
        : status === 400
          ? errorText(reason, '设置保存失败')
          : '设置保存失败，请重试'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <VCard class="m-4" title="播放设置" role="region" aria-label="播放设置">
    <VAlert v-if="error" type="warning" :title="error" :closable="false">
      <template v-if="!config || conflict" #actions>
        <VButton size="sm" :loading="busy" @click="load">载入最新设置</VButton>
      </template>
    </VAlert>
    <div v-if="config" class="ncm-settings-fields">
      <label class="flex min-h-9 items-center gap-3 text-sm font-medium text-gray-700">
        <VSwitch v-model="draft.enabled" :disabled="busy || conflict" />
        <span>启用主题播放器</span>
      </label>
      <label v-if="draft.enabled" class="flex min-h-9 items-center gap-3 pl-5 text-sm text-gray-700">
        <VSwitch
          :model-value="draft.showFloating ?? true"
          :disabled="busy || conflict"
          @update:model-value="draft.showFloating = $event"
        />
        <span>显示悬浮黑胶</span>
      </label>
      <label v-if="draft.enabled" class="flex min-h-9 items-center gap-3 pl-5 text-sm text-gray-700">
        <VSwitch
          :model-value="draft.autoplayOnEntry ?? false"
          :disabled="busy || conflict"
          @update:model-value="draft.autoplayOnEntry = $event"
        />
        <span>进站自动播放</span>
      </label>
      <label class="flex min-h-9 items-center gap-3 text-sm font-medium text-gray-700">
        <VSwitch v-model="resume" :disabled="busy || conflict" />
        <span>跨页自动续播（与音乐页共用）</span>
      </label>
      <div class="ncm-settings-options items-end">
        <div class="ncm-settings-fields w-full max-w-lg">
          <FormKit
            v-model="draft.playlistId"
            type="select"
            name="themePlayerPlaylist"
            label="播放歌单"
            :placeholder="playlists.length ? '选择已发布的精选歌单' : '暂无已发布的歌单'"
            :options="options"
            :disabled="busy || conflict || !playlists.length"
          />
        </div>
        <VButton v-if="canManagePlaylists" :route="featuredRoute">管理歌单</VButton>
      </div>
      <p v-if="!config.musicPageEnabled && (draft.enabled || resume)" class="text-sm text-gray-600">
        音乐页已关闭，播放设置暂不生效。
        <VButton size="sm" :route="musicPageSettingsRoute">音乐页设置</VButton>
      </p>
      <p v-if="draft.enabled && !validSelection" class="text-sm text-gray-600">
        {{ draft.playlistId ? '所选歌单暂不可用。' : '请选择已发布且游客可访问的歌单。' }}
      </p>
    </div>
    <template v-if="config" #footer>
      <div class="ncm-settings-actions">
        <VButton type="secondary" :disabled="!canSave" :loading="busy" @click="save">
          保存播放设置
        </VButton>
      </div>
    </template>
  </VCard>
</template>
