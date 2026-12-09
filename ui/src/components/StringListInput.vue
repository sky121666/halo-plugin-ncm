<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import RiAddLine from '~icons/ri/add-line'
import RiDeleteBinLine from '~icons/ri/delete-bin-line'
import InfoTip from './InfoTip.vue'

const model = defineModel<string[]>({ required: true })

const props = withDefaults(
  defineProps<{
    label: string
    placeholder?: string
    addLabel?: string
    tip?: string
    max?: number
    disabled?: boolean
    required?: boolean
  }>(),
  {
    placeholder: '',
    addLabel: '添加',
    tip: '',
    max: 16,
    disabled: false,
    required: false,
  },
)

function updateAt(index: number, value: string) {
  const next = [...model.value]
  next[index] = value
  model.value = next
}

function addItem() {
  if (model.value.length >= props.max) return
  model.value = [...model.value, '']
}

function removeAt(index: number) {
  model.value = model.value.filter((_, i) => i !== index)
}
</script>

<template>
  <div class="wb-stack">
    <div class="wb-row">
      <span class="wb-muted">{{ props.label }}</span>
      <span v-if="props.required" aria-hidden="true" class="wb-req">*</span>
      <InfoTip v-if="props.tip" :text="props.tip" :label="`${props.label}说明`" />
    </div>

    <div v-for="(item, idx) in model" :key="idx" class="wb-row">
      <input
        type="text"
        class="wb-input wb-mono"
        :value="item"
        :placeholder="props.placeholder"
        :disabled="props.disabled"
        :aria-label="`${props.label} #${idx + 1}`"
        @input="updateAt(idx, ($event.target as HTMLInputElement).value)"
      />
      <button
        type="button"
        class="wb-icon-btn"
        :disabled="props.disabled"
        aria-label="移除"
        @click="removeAt(idx)"
      >
        <RiDeleteBinLine />
      </button>
    </div>

    <div>
      <VButton
        size="xs"
        :disabled="props.disabled || model.length >= props.max"
        @click="addItem"
      >
        <template #icon><RiAddLine /></template>
        {{ props.addLabel }}
      </VButton>
    </div>
  </div>
</template>
