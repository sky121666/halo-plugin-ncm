<script setup lang="ts">
import { VButton, VTag } from '@halo-dev/components'
import { computed, ref } from 'vue'
import RiAddLine from '~icons/ri/add-line'
import RiArrowLeftRightLine from '~icons/ri/arrow-left-right-line'
import RiCheckLine from '~icons/ri/check-line'
import RiDeleteBinLine from '~icons/ri/delete-bin-line'
import RiEditLine from '~icons/ri/edit-line'
import RiFileCopyLine from '~icons/ri/file-copy-line'
import InfoTip from './InfoTip.vue'

const model = defineModel<string[]>({ required: true })

const props = withDefaults(
  defineProps<{
    label?: string
    disabled?: boolean
  }>(),
  {
    label: 'TLS 公钥指纹',
    disabled: false,
  },
)

const editingIdx = ref<number | null>(null)
const draftValue = ref('')
const copiedIdx = ref<number | null>(null)

const primaryPin = computed(() => model.value[0] ?? '')
const standbyPin = computed(() => model.value[1] ?? '')
const extraPins = computed(() => model.value.slice(2))

function shortHash(pin: string): string {
  const s = pin.trim()
  if (s.length <= 22) return s
  return `${s.slice(0, 12)}…${s.slice(-6)}`
}

function startEdit(idx: number) {
  editingIdx.value = idx
  draftValue.value = model.value[idx] ?? ''
}

function commitEdit() {
  if (editingIdx.value === null) return
  const val = draftValue.value.trim()
  const next = [...model.value]
  if (!val) {
    if (editingIdx.value < next.length) next.splice(editingIdx.value, 1)
  } else if (editingIdx.value < next.length) {
    next[editingIdx.value] = val
  } else {
    next.push(val)
  }
  model.value = next.filter(Boolean)
  editingIdx.value = null
  draftValue.value = ''
}

function cancelEdit() {
  editingIdx.value = null
  draftValue.value = ''
}

function removeAt(idx: number) {
  model.value = model.value.filter((_, i) => i !== idx)
  if (editingIdx.value === idx) cancelEdit()
}

function promoteStandby() {
  if (model.value.length < 2) return
  const next = [...model.value]
  const [first, second] = next
  if (!first || !second) return
  next[0] = second
  next[1] = first
  model.value = next
}

async function copyPin(idx: number, val: string) {
  try {
    await navigator.clipboard.writeText(val)
    copiedIdx.value = idx
    window.setTimeout(() => {
      if (copiedIdx.value === idx) copiedIdx.value = null
    }, 1400)
  } catch {
    // ignore
  }
}
</script>

<template>
  <div class="wb-stack">
    <div class="wb-row">
      <span class="wb-muted" style="font-weight: 500; color: inherit">{{ props.label }}</span>
      <InfoTip text="支持双 Pin 过渡：预置新公钥后再切证书，最后设为主用并移除旧项。" label="Pin 说明" />
    </div>

    <div class="wb-pin-grid">
      <!-- 槽位 1：主用 -->
      <div class="wb-pin-slot" :class="{ 'wb-pin-slot--empty': !primaryPin && editingIdx !== 0 }">
        <template v-if="editingIdx === 0">
          <input
            v-model="draftValue"
            type="text"
            class="wb-input wb-mono"
            placeholder="sha256/..."
            autofocus
            @keydown.enter.prevent="commitEdit"
            @keydown.esc.prevent="cancelEdit"
          />
          <div class="wb-row wb-row--end">
            <VButton size="xs" color="neutral" variant="solid" @click="commitEdit">确定</VButton>
            <VButton size="xs" @click="cancelEdit">取消</VButton>
          </div>
        </template>
        <template v-else-if="primaryPin">
          <div class="wb-row wb-row--between">
            <div class="wb-row">
              <span class="wb-dot wb-dot--ok" />
              <VTag size="sm" color="primary">主用</VTag>
            </div>
            <div class="wb-row">
              <button
                type="button"
                class="wb-icon-btn"
                title="复制"
                aria-label="复制主用指纹"
                @click="copyPin(0, primaryPin)"
              >
                <RiCheckLine v-if="copiedIdx === 0" />
                <RiFileCopyLine v-else />
              </button>
              <button
                type="button"
                class="wb-icon-btn"
                title="编辑"
                aria-label="编辑主用指纹"
                :disabled="props.disabled"
                @click="startEdit(0)"
              >
                <RiEditLine />
              </button>
              <button
                type="button"
                class="wb-icon-btn"
                title="移除"
                aria-label="移除主用指纹"
                :disabled="props.disabled"
                @click="removeAt(0)"
              >
                <RiDeleteBinLine />
              </button>
            </div>
          </div>
          <span class="wb-mono wb-trunc" :title="primaryPin">{{ shortHash(primaryPin) }}</span>
        </template>
        <VButton v-else size="xs" :disabled="props.disabled" @click="startEdit(0)">
          <template #icon><RiAddLine /></template>
          主用 Pin
        </VButton>
      </div>

      <!-- 槽位 2：预置 -->
      <div class="wb-pin-slot" :class="{ 'wb-pin-slot--empty': !standbyPin && editingIdx !== 1 }">
        <template v-if="editingIdx === 1">
          <input
            v-model="draftValue"
            type="text"
            class="wb-input wb-mono"
            placeholder="sha256/..."
            autofocus
            @keydown.enter.prevent="commitEdit"
            @keydown.esc.prevent="cancelEdit"
          />
          <div class="wb-row wb-row--end">
            <VButton size="xs" color="neutral" variant="solid" @click="commitEdit">确定</VButton>
            <VButton size="xs" @click="cancelEdit">取消</VButton>
          </div>
        </template>
        <template v-else-if="standbyPin">
          <div class="wb-row wb-row--between">
            <div class="wb-row">
              <span class="wb-dot" />
              <VTag size="sm">预置</VTag>
            </div>
            <div class="wb-row">
              <button
                type="button"
                class="wb-icon-btn"
                title="设为主用"
                aria-label="将预置指纹设为主用"
                :disabled="props.disabled"
                @click="promoteStandby"
              >
                <RiArrowLeftRightLine />
              </button>
              <button
                type="button"
                class="wb-icon-btn"
                title="复制"
                aria-label="复制预置指纹"
                @click="copyPin(1, standbyPin)"
              >
                <RiCheckLine v-if="copiedIdx === 1" />
                <RiFileCopyLine v-else />
              </button>
              <button
                type="button"
                class="wb-icon-btn"
                title="移除"
                aria-label="移除预置指纹"
                :disabled="props.disabled"
                @click="removeAt(1)"
              >
                <RiDeleteBinLine />
              </button>
            </div>
          </div>
          <span class="wb-mono wb-trunc" :title="standbyPin">{{ shortHash(standbyPin) }}</span>
        </template>
        <VButton
          v-else
          size="xs"
          :disabled="props.disabled || !primaryPin"
          @click="startEdit(1)"
        >
          <template #icon><RiAddLine /></template>
          预置下一把
        </VButton>
      </div>
    </div>

    <!-- 兼容超过 2 条的历史指纹 -->
    <div v-if="extraPins.length > 0" class="wb-list-rows">
      <div v-for="(pin, i) in extraPins" :key="pin + i" class="wb-list-item">
        <span class="wb-mono wb-trunc" :title="pin">{{ shortHash(pin) }}</span>
        <button
          type="button"
          class="wb-icon-btn"
          aria-label="移除"
          :disabled="props.disabled"
          @click="removeAt(i + 2)"
        >
          <RiDeleteBinLine />
        </button>
      </div>
    </div>
  </div>
</template>
