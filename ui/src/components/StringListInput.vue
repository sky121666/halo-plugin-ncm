<script setup lang="ts">
import { VButton, VTag } from '@halo-dev/components'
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
    itemTags?: string[]
    max?: number
    disabled?: boolean
    required?: boolean
  }>(),
  {
    placeholder: '',
    addLabel: '添加一项',
    tip: '',
    itemTags: () => [],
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
  const next = model.value.filter((_, i) => i !== index)
  model.value = next
}
</script>

<template>
  <div class="music-list-field">
    <div class="music-list-label">
      <span>{{ props.label }}</span>
      <span v-if="props.required" aria-hidden="true" style="color: var(--m-danger)">*</span>
      <InfoTip v-if="props.tip" :text="props.tip" :label="`${props.label}说明`" />
    </div>

    <div v-for="(item, idx) in model" :key="idx" class="music-list-row">
      <VTag v-if="props.itemTags[idx]" :theme="idx === 0 ? 'primary' : 'default'">
        {{ props.itemTags[idx] }}
      </VTag>
      <input
        type="text"
        class="music-list-input music-mono"
        :value="item"
        :placeholder="props.placeholder"
        :disabled="props.disabled"
        :aria-label="`${props.label} #${idx + 1}`"
        @input="updateAt(idx, ($event.target as HTMLInputElement).value)"
      />
      <VButton
        size="xs"
        type="default"
        :disabled="props.disabled"
        aria-label="移除"
        @click="removeAt(idx)"
      >
        <template #icon><RiDeleteBinLine /></template>
      </VButton>
    </div>

    <div>
      <VButton
        size="xs"
        type="default"
        :disabled="props.disabled || model.length >= props.max"
        @click="addItem"
      >
        <template #icon><RiAddLine /></template>
        {{ props.addLabel }}
      </VButton>
    </div>
  </div>
</template>
