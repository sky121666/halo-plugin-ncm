<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import RiInformationLine from '~icons/ri/information-line'

const props = withDefaults(
  defineProps<{
    text: string
    label?: string
    placement?: 'top' | 'bottom'
  }>(),
  {
    label: '说明',
    placement: 'top',
  },
)

const open = ref(false)
let enterTimer: number | null = null
let leaveTimer: number | null = null

function clearTimers() {
  if (enterTimer !== null) {
    window.clearTimeout(enterTimer)
    enterTimer = null
  }
  if (leaveTimer !== null) {
    window.clearTimeout(leaveTimer)
    leaveTimer = null
  }
}

function scheduleOpen() {
  clearTimers()
  enterTimer = window.setTimeout(() => {
    open.value = true
  }, 360)
}

function scheduleClose() {
  clearTimers()
  leaveTimer = window.setTimeout(() => {
    open.value = false
  }, 240)
}

function toggleClick() {
  clearTimers()
  open.value = !open.value
}

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && open.value) {
    clearTimers()
    open.value = false
  }
}

onBeforeUnmount(clearTimers)
</script>

<template>
  <span
    class="music-infotip"
    @mouseenter="scheduleOpen"
    @mouseleave="scheduleClose"
    @keydown="onKeydown"
  >
    <button
      type="button"
      class="music-infotip-btn"
      :aria-label="props.label"
      :aria-expanded="open"
      @click.stop="toggleClick"
      @focus="open = true"
      @blur="scheduleClose"
    >
      <RiInformationLine aria-hidden="true" />
    </button>
    <Transition name="music-infotip">
      <span
        v-if="open"
        role="tooltip"
        class="music-infotip-pop"
        :class="{ 'music-infotip-pop--bottom': props.placement === 'bottom' }"
      >
        {{ props.text }}
      </span>
    </Transition>
  </span>
</template>
