<script setup lang="ts">
import { VPopover } from '@halo-dev/components'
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
</script>

<template>
  <span class="wb-infotip">
    <VPopover :placement="props.placement" :arrow="true" content-class="wb-infotip-popover">
      <template #default="{ open }">
        <button
          type="button"
          class="wb-infotip-btn"
          :aria-label="props.label"
          :aria-expanded="open"
          @click.stop
        >
          <RiInformationLine aria-hidden="true" />
        </button>
      </template>
      <template #content>
        <span class="wb-infotip-text">{{ props.text }}</span>
      </template>
    </VPopover>
  </span>
</template>
