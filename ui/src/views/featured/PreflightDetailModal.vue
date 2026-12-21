<script setup lang="ts">
import { VButton, VModal, VSpace, VTag } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import type { MusicFeaturedPlaylistView, MusicPreflightJobView } from '@/api'
import { formatDateTime, formatIssueStatus, formatJobState } from '../musicLabels'

const props = defineProps<{
  item: MusicFeaturedPlaylistView | null
  job: MusicPreflightJobView | null
  canPreflight: boolean
  busy: boolean
}>()

const emit = defineEmits<{
  close: []
  start: [item: MusicFeaturedPlaylistView]
  cancel: [itemId: string]
}>()

const filter = ref<'ALL' | 'TRIAL' | 'UNAVAILABLE' | 'PENDING'>('ALL')

watch(
  () => props.item?.id,
  () => {
    filter.value = 'ALL'
  },
)

const stats = computed(() => {
  if (props.job) {
    return {
      total: props.job.total,
      full: props.job.full,
      trial: props.job.trial,
      unavailable: props.job.unavailable,
      pending: props.job.pending,
      state: props.job.state,
      verifiedAt: props.job.updatedAt,
    }
  }
  const s = props.item?.preflight
  if (!s) return null
  return {
    total: s.totalTracks,
    full: s.fullCount,
    trial: s.trialCount,
    unavailable: s.unavailableCount,
    pending: s.pendingCount,
    state: 'COMPLETED' as const,
    verifiedAt: s.verifiedAt,
  }
})

const issues = computed(() => {
  const list = props.job?.issues ?? []
  return filter.value === 'ALL' ? list : list.filter((x) => x.status === filter.value)
})

function pct(part: number, total: number): string {
  return total > 0 && part > 0 ? `${Math.min(100, (part / total) * 100).toFixed(1)}%` : '0%'
}
</script>

<template>
  <VModal
    :visible="Boolean(props.item)"
    :width="520"
    :title="props.item?.title || '预检明细'"
    @update:visible="(v: boolean) => { if (!v) emit('close') }"
  >
    <div v-if="props.item && stats" class="music-scope wb-modal-body">
      <div class="wb-row wb-row--between wb-soft wb-num">
        <span>{{ formatJobState(stats.state) }} · {{ formatDateTime(stats.verifiedAt) }}</span>
        <span>完整 {{ stats.full }}/{{ stats.total }}</span>
      </div>

      <div class="wb-bar" aria-hidden="true">
        <span class="wb-bar-seg wb-bar-seg--ok" :style="{ width: pct(stats.full, stats.total) }" />
        <span class="wb-bar-seg wb-bar-seg--warn" :style="{ width: pct(stats.trial, stats.total) }" />
        <span class="wb-bar-seg wb-bar-seg--danger" :style="{ width: pct(stats.unavailable, stats.total) }" />
      </div>

      <template v-if="props.job">
        <div class="wb-row" style="flex-wrap: wrap">
          <button
            type="button"
            class="wb-filter-chip"
            :class="{ 'wb-filter-chip--on': filter === 'ALL' }"
            @click="filter = 'ALL'"
          >
            受限 {{ props.job.issues.length }}
          </button>
          <button
            type="button"
            class="wb-filter-chip"
            :class="{ 'wb-filter-chip--on': filter === 'TRIAL' }"
            @click="filter = 'TRIAL'"
          >
            试听 {{ stats.trial }}
          </button>
          <button
            type="button"
            class="wb-filter-chip"
            :class="{ 'wb-filter-chip--on': filter === 'UNAVAILABLE' }"
            @click="filter = 'UNAVAILABLE'"
          >
            不可播 {{ stats.unavailable }}
          </button>
          <button
            v-if="stats.pending > 0"
            type="button"
            class="wb-filter-chip"
            :class="{ 'wb-filter-chip--on': filter === 'PENDING' }"
            @click="filter = 'PENDING'"
          >
            待查 {{ stats.pending }}
          </button>
        </div>

        <div v-if="issues.length === 0" class="wb-quiet-empty">无受限曲目</div>
        <div v-else class="wb-list-rows" style="max-height: 17rem">
          <div v-for="iss in issues" :key="iss.itemId" class="wb-list-item">
            <span class="wb-trunc">
              {{ iss.title }}
              <span v-if="iss.artist" class="wb-soft"> — {{ iss.artist }}</span>
            </span>
            <VTag
              size="sm"
              :color="
                iss.status === 'UNAVAILABLE'
                  ? 'danger'
                  : iss.status === 'TRIAL'
                    ? 'warning'
                    : 'neutral'
              "
            >
              {{ formatIssueStatus(iss.status) }}
            </VTag>
          </div>
        </div>
      </template>
      <div v-else class="wb-quiet-empty">仅保留摘要，重新预检可看逐曲明细</div>
    </div>

    <template #footer>
      <VSpace>
        <VButton
          v-if="props.item && props.job?.state === 'RUNNING'"
          color="danger"
          size="sm"
          @click="emit('cancel', props.item.id)"
        >
          停止
        </VButton>
        <VButton
          v-else-if="props.item && props.canPreflight"
          color="neutral"
          variant="solid"
          size="sm"
          :loading="props.busy"
          @click="emit('start', props.item)"
        >
          {{ props.job?.state === 'CANCELED' ? '续跑' : '重检' }}
        </VButton>
        <VButton size="sm" @click="emit('close')">关闭</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
