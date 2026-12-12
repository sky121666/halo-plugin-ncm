<script setup lang="ts">
import { VDropdown } from '@halo-dev/components'
import { computed } from 'vue'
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

function dismiss(event: KeyboardEvent, shown: boolean, hide: () => void) {
  if (shown) event.stopPropagation()
  hide()
}
</script>

<template>
  <VDropdown
    v-if="delivery"
    theme="tooltip"
    placement="top"
    :triggers="['hover', 'focus', 'click']"
    :hide-triggers="['hover', 'focus']"
    :popper-triggers="['hover']"
    :delay="{ show: 100, hide: 100 }"
    :overflow-padding="12"
    auto-hide
    no-auto-focus
  >
    <template #default="{ hide, shown }">
      <button
        type="button"
        class="wb-audio-delivery"
        :aria-label="`${provider.displayName}音频传输，${delivery.label}`"
        :aria-expanded="shown"
        @click.stop
        @keydown.esc="dismiss($event, shown, hide)"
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
.wb-audio-delivery:hover,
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
}
@media (pointer: coarse) {
  .wb-audio-delivery {
    min-height: 32px;
  }
}
</style>
