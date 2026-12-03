<script setup lang="ts">
import { Dialog, Toast, VAlert, VButton, VCard } from '@halo-dev/components'
import { isAxiosError } from 'axios'
import { computed, onMounted, ref, watch } from 'vue'
import { ncmApiClient, ncmWrite } from '@/api'
import type { NcmConfigSnapshot } from '@/api/generated'
import {
  applyEdits,
  bindPositionDrag,
  buttonPosition,
  defaultPosition,
  moveWithKey,
  readPositions,
  type Layout,
  type Point,
  type Positions,
} from '../../../frontstage/mini-player/placement'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute } from 'vue-router'
import { positionSettingsTabId } from '@/consoleNavigation'
import { useUnsavedChangesWarning } from '@/composables/useUnsavedChangesWarning'
import ThemePlayerPlaybackSettings from './ThemePlayerPlaybackSettings.vue'
import './console-settings.css'

const clientId = 'mini-player'
const api = ncmApiClient.clientConfig
const choices: { value: Layout; label: string }[] = [
  { value: 'wide', label: '宽屏' },
  { value: 'compact', label: '窄屏' },
]
const canPublish = ref(false)
const permissionError = ref('')
const checkingPermission = ref(false)
const saved = ref<NcmConfigSnapshot>()
const draft = ref<Positions>({})
const layout = ref<Layout>('wide')
const dragging = ref<Point>()
const disc = ref<HTMLButtonElement>()
const preview = ref<HTMLElement>()
const saving = ref(false)
const loading = ref(false)
const conflict = ref(false)
const error = ref('')
const playbackChanged = ref(false)
const changed = computed(() => {
  const savedPositions = readPositions(saved.value?.config)
  return choices.some(({ value }) => {
    const current = draft.value[value]
    const previous = savedPositions[value]
    return current?.x !== previous?.x || current?.y !== previous?.y
  })
})
const route = useRoute()
const dirty = computed(() => changed.value || playbackChanged.value)
useUnsavedChangesWarning(dirty)
function confirmLeaving() {
  if (!dirty.value) return true
  return new Promise<boolean>((resolve) => {
    Dialog.warning({
      title: '主题播放器设置尚未保存',
      description: '离开后会丢失这次修改。',
      confirmText: '放弃修改',
      cancelText: '继续编辑',
      confirmType: 'danger',
      onConfirm: () => resolve(true),
      onCancel: () => resolve(false),
    })
  })
}
onBeforeRouteLeave(confirmLeaving)
onBeforeRouteUpdate((to) =>
  to.path === route.path && to.query.tab === positionSettingsTabId ? true : confirmLeaving(),
)

const position = computed(() => dragging.value ?? draft.value[layout.value] ?? defaultPosition)
const discStyle = computed(() => ({
  left: `calc(10px + (100% - 60px) * ${position.value.x})`,
  top: `calc(10px + (100% - 60px) * ${position.value.y})`,
}))

function apply(data: NcmConfigSnapshot) {
  saved.value = data
  draft.value = readPositions(data.config)
  conflict.value = false
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    apply((await api.getNcmConfigDefaults({ clientId })).data)
  } catch {
    error.value = '默认位置读取失败。'
  } finally {
    loading.value = false
  }
}

async function checkPermission() {
  if (checkingPermission.value) return
  checkingPermission.value = true
  try {
    const { data } = await api.getNcmMyConfig({ clientId })
    if (typeof data.canPublishSite !== 'boolean') throw new Error('缺少默认位置发布权限')
    canPublish.value = data.canPublishSite
    permissionError.value = ''
    if (canPublish.value) await load()
  } catch (reason) {
    canPublish.value = false
    permissionError.value =
      isAxiosError(reason) && reason.response?.status === 403
        ? '无权查看默认位置的发布权限。'
        : '读取默认位置权限失败，请重试。'
  } finally {
    checkingPermission.value = false
  }
}
onMounted(checkPermission)

function change(point: Point | null) {
  draft.value = applyEdits(draft.value, { [layout.value]: point })
}

function asPosition(point: Point) {
  const rect = preview.value!.getBoundingClientRect()
  return buttonPosition(
    point,
    {
      left: rect.left + 10,
      top: rect.top + 10,
      right: rect.right - 10,
      bottom: rect.bottom - 10,
    },
    { width: 40, height: 40 },
  )
}

watch(
  disc,
  (button, _, onCleanup) => {
    if (!button) return
    const controller = new AbortController()
    bindPositionDrag(
      button,
      {
        origin: () => {
          if (saving.value) return
          const rect = button.getBoundingClientRect()
          return { x: rect.left, y: rect.top }
        },
        move: (pixels) => {
          dragging.value = asPosition(pixels)
        },
        finish: (pixels) => {
          dragging.value = undefined
          if (pixels && preview.value) change(asPosition(pixels))
        },
      },
      controller.signal,
    )
    onCleanup(() => controller.abort())
  },
  { flush: 'post' },
)

function moveByKey(event: KeyboardEvent) {
  if (saving.value || !disc.value) return
  const origin = disc.value.getBoundingClientRect()
  const point = moveWithKey(event, { x: origin.left, y: origin.top })
  if (!point) return
  event.preventDefault()
  change(asPosition(point))
}

async function publish() {
  if (!saved.value || !changed.value || saving.value || conflict.value) return
  saving.value = true
  error.value = ''
  try {
    const { data } = await api.publishNcmConfigDefaults({
      clientId,
      ...ncmWrite,
      ncmConfigWrite: {
        schemaVersion: saved.value.schemaVersion,
        revision: saved.value.revision,
        config: draft.value,
      },
    })
    apply(data)
    Toast.success('已保存站点默认位置')
  } catch (reason) {
    conflict.value = isAxiosError(reason) && reason.response?.status === 409
    error.value = conflict.value
      ? '默认位置已在别处更新，请载入最新设置。'
      : '默认位置保存失败，请重试。'
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <ThemePlayerPlaybackSettings @update:dirty="playbackChanged = $event" />
  <VAlert v-if="permissionError" class="m-4" type="warning" :title="permissionError" :closable="false">
    <template #actions>
      <VButton size="sm" :loading="checkingPermission" @click="checkPermission">重试</VButton>
    </template>
  </VAlert>
  <VCard v-if="canPublish" class="m-4" title="默认悬浮位置" role="region" aria-label="默认悬浮位置">
    <VAlert v-if="error" :type="conflict ? 'warning' : 'error'" :title="error" :closable="false">
      <template v-if="conflict || !saved" #actions>
        <VButton size="sm" :loading="loading" @click="load">载入最新设置</VButton>
      </template>
    </VAlert>
    <div v-if="saved" class="ncm-placement-layout">
      <div class="ncm-settings-fields self-start">
        <FormKit
          v-model="layout"
          type="radio"
          name="previewLayout"
          label="预览尺寸"
          fieldset-class="$reset min-w-0 border-0 p-0"
          legend-class="$reset mb-2 block text-sm font-medium text-gray-700"
          options-class="$reset ncm-settings-options"
          :options="choices"
          :disabled="saving || !!dragging"
        />
        <p class="max-w-xs text-sm text-gray-600">拖动黑胶或按方向键调整访客的默认位置。</p>
      </div>
      <div class="ncm-placement-stage">
        <div ref="preview" class="placement-preview" :data-layout="layout">
          <button
            ref="disc"
            class="placement-disc"
            :class="{ dragging }"
            type="button"
            :style="discStyle"
            :disabled="saving"
            aria-label="默认黑胶位置，可拖动或用方向键调整"
            @keydown="moveByKey"
          >
            <span aria-hidden="true"></span>
          </button>
        </div>
      </div>
    </div>
    <template v-if="saved" #footer>
      <div class="ncm-settings-actions">
        <VButton :disabled="saving || !draft[layout]" @click="change(null)"> 使用右下角 </VButton>
        <VButton
          type="secondary"
          :loading="saving"
          :disabled="!changed || conflict"
          @click="publish"
        >
          保存默认位置
        </VButton>
      </div>
    </template>
  </VCard>
</template>

<style scoped>
.ncm-placement-layout {
  display: grid;
  gap: 1rem 1.5rem;
  align-items: start;
}

.ncm-placement-stage {
  display: grid;
  justify-items: center;
  width: 100%;
  max-width: 32rem;
  min-width: 0;
}

.placement-preview {
  position: relative;
  width: 100%;
  height: 11.25rem;
  overflow: hidden;
  border-radius: 0.5rem;
  outline: 1px solid #d1d5db;
  outline-offset: -1px;
  background: #f3f4f6;
}
.placement-preview[data-layout='compact'] {
  width: min(100%, 7.5rem);
}
.placement-disc {
  position: absolute;
  display: grid;
  place-items: center;
  width: 40px;
  height: 40px;
  border: 1px solid #d9e2f04d;
  border-radius: 50%;
  background: linear-gradient(145deg, #edf3fc45, transparent 55%), #22262d;
  box-shadow: 0 3px 12px #060a1268;
  touch-action: none;
  cursor: grab;
}
.placement-disc.dragging {
  cursor: grabbing;
}
.placement-disc:focus-visible {
  outline: 2px solid #2563eb;
  outline-offset: 2px;
}
.placement-disc span {
  width: 32px;
  height: 32px;
  border-radius: 50%;
  background:
    radial-gradient(circle, #15161b 0 1px, #c2b49e 1.4px 6.7px, transparent 7.2px),
    repeating-radial-gradient(circle, transparent 0 2.4px, #e8edf52b 2.7px, transparent 3.2px),
    conic-gradient(
      from 28deg,
      #111217 0deg,
      #373940 36deg,
      #111217 72deg 174deg,
      #41444b 210deg,
      #111217 248deg 360deg
    );
  box-shadow: inset 0 0 0 1px #ffffff14;
}

@media (min-width: 920px) {
  .ncm-placement-layout {
    grid-template-columns: minmax(12rem, 18rem) minmax(0, 1fr);
  }
}
</style>
