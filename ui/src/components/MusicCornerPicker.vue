<script setup lang="ts">
import '@/views/consoleLayout.css'
import { computed } from 'vue'

type Corner = 'bottom-left' | 'bottom-right'

interface CornerPickerContext {
  label?: string
  viewport?: unknown
  _value?: unknown
  disabled?: boolean
  node: {
    input: (value: unknown) => unknown
  }
}

const props = defineProps<{
  context: CornerPickerContext
}>()

const viewport = computed<'wide' | 'compact'>(() =>
  props.context.viewport === 'compact' ? 'compact' : 'wide',
)

const value = computed<Corner>(() =>
  props.context._value === 'bottom-left' ? 'bottom-left' : 'bottom-right',
)

const isDisabled = computed(() => Boolean(props.context.disabled))

function select(corner: Corner) {
  if (isDisabled.value || value.value === corner) return
  props.context.node.input(corner)
}

function onKeydown(e: KeyboardEvent) {
  if (isDisabled.value) return
  if (e.key === 'ArrowLeft') {
    e.preventDefault()
    select('bottom-left')
  } else if (e.key === 'ArrowRight') {
    e.preventDefault()
    select('bottom-right')
  }
}
</script>

<template>
  <div
    class="music-scope wb-corner-wrap"
    role="radiogroup"
    :aria-label="props.context.label || '悬浮位置'"
    @keydown="onKeydown"
  >
    <div
      class="wb-corner-frame"
      :class="viewport === 'compact' ? 'wb-corner-frame--compact' : 'wb-corner-frame--wide'"
    >
      <div class="wb-corner-chrome" aria-hidden="true">
        <i />
        <i v-if="viewport === 'wide'" />
        <i v-if="viewport === 'wide'" />
      </div>
      <div class="wb-corner-lines" aria-hidden="true">
        <span :style="{ width: viewport === 'wide' ? '52%' : '68%' }" />
        <span :style="{ width: viewport === 'wide' ? '82%' : '90%' }" />
        <span :style="{ width: viewport === 'wide' ? '66%' : '74%' }" />
      </div>

      <button
        type="button"
        role="radio"
        class="wb-corner-disc wb-corner-disc--left"
        :class="{ 'wb-corner-disc--active': value === 'bottom-left' }"
        :aria-checked="value === 'bottom-left'"
        aria-label="左下角"
        title="左下角"
        :disabled="isDisabled"
        @click="select('bottom-left')"
      />
      <button
        type="button"
        role="radio"
        class="wb-corner-disc wb-corner-disc--right"
        :class="{ 'wb-corner-disc--active': value === 'bottom-right' }"
        :aria-checked="value === 'bottom-right'"
        aria-label="右下角"
        title="右下角"
        :disabled="isDisabled"
        @click="select('bottom-right')"
      />
    </div>

    <span class="wb-muted">{{ value === 'bottom-left' ? '左下角' : '右下角' }}</span>
  </div>
</template>
