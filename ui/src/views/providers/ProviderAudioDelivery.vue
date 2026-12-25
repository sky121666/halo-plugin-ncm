<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue'
import type { MusicProviderView } from '@/api'

const SHOW_DELAY_MS = 450
const HIDE_DELAY_MS = 300
const VIEWPORT_PADDING = 12
const GAP_PX = 8

const props = defineProps<{
  provider: Pick<
    MusicProviderView,
    'displayName' | 'trackDelivery' | 'cloudTrackDelivery' | 'cloudPlaybackEnabled' | 'serverModel'
  >
}>()

const delivery = computed(() => {
  const { trackDelivery, cloudTrackDelivery, serverModel } = props.provider
  if (trackDelivery === 'DIRECT') {
    if (cloudTrackDelivery === 'PROXY') {
      if (props.provider.cloudPlaybackEnabled === false) {
        return {
          label: '音频直连',
          detail: '普通歌曲直连音源。云盘仅可浏览，可在音源详情中开启播放。',
        }
      }
      return {
        label: '直连优先',
        detail: '普通歌曲直连音源。私有云盘音频由站点转发，占用站点带宽，可在音源详情中关闭。',
      }
    }
    return {
      label: '音频直连',
      detail: '站点解析播放地址，浏览器直接从音源获取音频。播放音频不占用站点带宽。',
    }
  }
  if (trackDelivery === 'PROXY') {
    return {
      label: '站点转发',
      detail:
        serverModel === 'ADMIN_MANAGED_SERVER'
          ? '站点代为验证身份并转发音频，可连接内网曲库。外网收听会占用站点出口带宽。'
          : '音频经过站点转发，播放会占用站点带宽。',
    }
  }
  return null
})

const tooltipId = useId()
const buttonRef = ref<HTMLButtonElement | null>(null)
const tooltipRef = ref<HTMLDivElement | null>(null)
const shown = ref(false)
const tooltipStyle = ref<Record<string, string>>({
  top: '0px',
  left: '0px',
  visibility: 'hidden',
})

let showTimer: number | null = null
let hideTimer: number | null = null
let listenersBound = false

function canHover() {
  return !window.matchMedia?.('(hover: none)').matches
}

function clearShowTimer() {
  if (showTimer !== null) {
    window.clearTimeout(showTimer)
    showTimer = null
  }
}

function clearHideTimer() {
  if (hideTimer !== null) {
    window.clearTimeout(hideTimer)
    hideTimer = null
  }
}

function clearTimers() {
  clearShowTimer()
  clearHideTimer()
}

function updatePosition() {
  const trigger = buttonRef.value
  const popper = tooltipRef.value
  if (!trigger || !popper) return
  const triggerRect = trigger.getBoundingClientRect()
  const popperRect = popper.getBoundingClientRect()
  const vw = window.innerWidth || document.documentElement.clientWidth
  const vh = window.innerHeight || document.documentElement.clientHeight

  let left = triggerRect.left + (triggerRect.width - popperRect.width) / 2
  left = Math.max(VIEWPORT_PADDING, Math.min(left, vw - popperRect.width - VIEWPORT_PADDING))

  let top = triggerRect.top - popperRect.height - GAP_PX
  if (top < VIEWPORT_PADDING) {
    top = Math.min(triggerRect.bottom + GAP_PX, vh - popperRect.height - VIEWPORT_PADDING)
  }
  top = Math.max(VIEWPORT_PADDING, top)

  tooltipStyle.value = {
    top: `${Math.round(top)}px`,
    left: `${Math.round(left)}px`,
    visibility: 'visible',
  }
}

function showNow() {
  clearTimers()
  if (shown.value) return
  shown.value = true
}

function hideNow() {
  clearTimers()
  if (!shown.value) return
  shown.value = false
}

function scheduleShow() {
  if (!canHover()) return
  clearHideTimer()
  if (shown.value || showTimer !== null) return
  showTimer = window.setTimeout(() => {
    showTimer = null
    shown.value = true
  }, SHOW_DELAY_MS)
}

function scheduleHide() {
  clearShowTimer()
  if (!shown.value) return
  clearHideTimer()
  hideTimer = window.setTimeout(() => {
    hideTimer = null
    shown.value = false
  }, HIDE_DELAY_MS)
}

function onButtonMouseEnter() {
  scheduleShow()
}

function onButtonMouseLeave() {
  if (!canHover()) return
  scheduleHide()
}

function onTooltipMouseEnter() {
  clearHideTimer()
}

function onTooltipMouseLeave() {
  if (!canHover()) return
  scheduleHide()
}

function onButtonFocus() {
  showNow()
}

function onButtonBlur() {
  hideNow()
}

function onButtonClick() {
  if (!shown.value) {
    showNow()
  }
}

function onKeydown(event: KeyboardEvent) {
  if (event.key !== 'Escape' || !shown.value) return
  event.stopPropagation()
  hideNow()
}

function onOutsideClick(event: MouseEvent) {
  if (!shown.value) return
  const target = event.target as Node | null
  if (target && (buttonRef.value?.contains(target) || tooltipRef.value?.contains(target))) {
    return
  }
  hideNow()
}

function bindListeners() {
  if (listenersBound) return
  listenersBound = true
  document.addEventListener('keydown', onKeydown, true)
  document.addEventListener('click', onOutsideClick, true)
  window.addEventListener('scroll', updatePosition, true)
  window.addEventListener('resize', updatePosition)
}

function unbindListeners() {
  if (!listenersBound) return
  listenersBound = false
  document.removeEventListener('keydown', onKeydown, true)
  document.removeEventListener('click', onOutsideClick, true)
  window.removeEventListener('scroll', updatePosition, true)
  window.removeEventListener('resize', updatePosition)
}

watch(shown, async (isShown) => {
  if (isShown) {
    bindListeners()
    await nextTick()
    if (shown.value) updatePosition()
  } else {
    unbindListeners()
    tooltipStyle.value = { top: '0px', left: '0px', visibility: 'hidden' }
  }
})

watch(delivery, (next) => {
  if (!next) hideNow()
})

onBeforeUnmount(() => {
  clearTimers()
  unbindListeners()
})
</script>

<template>
  <button
    v-if="delivery"
    ref="buttonRef"
    type="button"
    class="wb-audio-delivery"
    :aria-label="`${provider.displayName}音频传输，${delivery.label}`"
    :aria-expanded="shown"
    :aria-describedby="shown ? tooltipId : undefined"
    @mouseenter="onButtonMouseEnter"
    @mouseleave="onButtonMouseLeave"
    @focus="onButtonFocus"
    @blur="onButtonBlur"
    @click.stop="onButtonClick"
  >
    {{ delivery.label }}
  </button>
  <Teleport to="body">
    <div
      v-if="shown && delivery"
      :id="tooltipId"
      ref="tooltipRef"
      class="wb-audio-tooltip"
      data-halo-overlay
      :style="tooltipStyle"
      @mouseenter="onTooltipMouseEnter"
      @mouseleave="onTooltipMouseLeave"
    >
      <span class="wb-audio-detail" role="tooltip">{{ delivery.detail }}</span>
    </div>
  </Teleport>
</template>

<style scoped>
@layer halo-plugins.plugin-ncm {
  .wb-audio-delivery {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    padding: 0 0.4rem;
    border: 0;
    border-radius: var(--plugin-ncm-r-sm);
    background: var(--plugin-ncm-hover);
    color: inherit;
    font-size: 0.75rem;
    line-height: 1.4;
    white-space: nowrap;
    cursor: help;
  }
  @media (hover: hover) {
    .wb-audio-delivery:hover {
      background: var(--plugin-ncm-active);
    }
  }
  .wb-audio-delivery[aria-expanded='true'] {
    background: var(--plugin-ncm-active);
  }
  .wb-audio-delivery:focus-visible {
    outline: 2px solid var(--plugin-ncm-accent);
    outline-offset: 2px;
  }
  .wb-audio-tooltip {
    position: fixed;
    z-index: 90;
    padding: 0.4rem 0.6rem;
    border-radius: var(--ui-radius-md);
    background: var(--ui-color-inverse);
    color: var(--ui-color-foreground-inverse);
    font-size: 0.75rem;
    box-shadow: var(--ui-shadow-md);
    pointer-events: auto;
  }
  .wb-audio-detail {
    display: block;
    max-width: min(16rem, calc(100vw - 4rem));
    line-height: 1.6;
    white-space: normal;
    text-align: left;
    text-wrap: pretty;
  }
}
</style>
