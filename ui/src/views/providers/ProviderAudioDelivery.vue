<script setup lang="ts">
import { VDropdown } from '@halo-dev/components'
import { computed, onBeforeUnmount, shallowRef } from 'vue'
import type { MusicProviderView } from '@/api'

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

// 触屏点按也可能合成鼠标事件，避免同时触发延迟悬停和即时点按。
const hoverTriggers: 'hover'[] = window.matchMedia?.('(hover: none)').matches ? [] : ['hover']

type DropdownToggle = (options?: { skipDelay?: boolean }) => void

const dropdown = shallowRef<{ hide: DropdownToggle }>()
let opening = false

function reveal(event: FocusEvent | MouseEvent, show: DropdownToggle, shown: boolean) {
  // WebKit 点按按钮不一定转移焦点，显式聚焦让上一条说明同步收起。
  const button = event.currentTarget as HTMLButtonElement
  if (event.type === 'click' && button !== document.activeElement) {
    button.focus({ preventScroll: true })
    return
  }
  // 同一按压连续产生 focus、click 时，只向 Floating Vue 登记一次弹层。
  if (opening) return
  opening = !shown
  show({ skipDelay: true })
}

function dismiss(event: KeyboardEvent) {
  if (event.key !== 'Escape') return
  event.stopPropagation()
  dropdown.value?.hide({ skipDelay: true })
}

function onShown() {
  opening = false
  // 纯悬停不抢键盘焦点，此时 Escape 也应先关闭说明。
  document.addEventListener('keydown', dismiss, true)
}

function onHidden() {
  document.removeEventListener('keydown', dismiss, true)
}

onBeforeUnmount(onHidden)
</script>

<template>
  <VDropdown
    v-if="delivery"
    ref="dropdown"
    theme="tooltip"
    placement="top"
    :triggers="hoverTriggers"
    :hide-triggers="hoverTriggers"
    :popper-triggers="hoverTriggers"
    :delay="{ show: 450, hide: 300 }"
    :overflow-padding="12"
    auto-hide
    no-auto-focus
    @apply-show="onShown"
    @apply-hide="onHidden"
    @hide="opening = false"
  >
    <template #default="{ hide, show, shown }">
      <button
        type="button"
        class="wb-audio-delivery"
        :aria-label="`${provider.displayName}音频传输，${delivery.label}`"
        :aria-expanded="shown"
        @focus="reveal($event, show, shown)"
        @blur="hide({ skipDelay: true })"
        @click.stop="reveal($event, show, shown)"
      >
        {{ delivery.label }}
      </button>
    </template>
    <template #popper>
      <span class="wb-audio-detail" role="tooltip">{{ delivery.detail }}</span>
    </template>
  </VDropdown>
</template>

<style scoped>
/* Halo 的 tooltip 主题默认禁止指针事件，仅恢复本组件的触发按钮和说明。 */
.wb-audio-delivery,
.wb-audio-detail {
  pointer-events: auto;
}
.wb-audio-delivery {
  display: inline-flex;
  align-items: center;
  min-height: 24px;
  padding: 0 0.4rem;
  border: 0;
  border-radius: var(--w-r-sm);
  background: var(--w-hover);
  color: inherit;
  font-size: 0.75rem;
  line-height: 1.4;
  white-space: nowrap;
  cursor: help;
}
@media (hover: hover) {
  .wb-audio-delivery:hover {
    background: var(--w-active);
  }
}
.wb-audio-delivery[aria-expanded='true'] {
  background: var(--w-active);
}
.wb-audio-delivery:focus-visible {
  outline: 2px solid var(--w-accent);
  outline-offset: 2px;
}
.wb-audio-detail {
  display: block;
  max-width: min(16rem, calc(100vw - 4rem));
  line-height: 1.6;
  white-space: normal;
  text-align: left;
  text-wrap: pretty;
}
@media (pointer: coarse) {
  .wb-audio-delivery {
    min-height: 32px;
  }
}
</style>
