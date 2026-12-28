<script setup lang="ts">
import {
  computed,
  onActivated,
  onBeforeUnmount,
  onDeactivated,
  onMounted,
  ref,
  shallowRef,
} from 'vue'
import { RiInformationLine } from '@/components/icons'
import {
  musicConsoleApi,
  type MusicProviderView,
  type MusicTrafficRow,
  type MusicTrafficSummary,
} from '@/api'
import { isAxiosError } from '@/api/httpError'

const props = defineProps<{ providers: Pick<MusicProviderView, 'id' | 'displayName'>[] }>()

const filters = ['全部', '音频', '封面'] as const
const filter = ref<(typeof filters)[number]>('全部')
const showScope = ref(false)
const snapshot = shallowRef<MusicTrafficSummary>()
const state = ref<'loading' | 'ready' | 'failed'>('loading')
const seconds = 60
const pollMs = 2000
let session: AbortController | undefined
let timer: number | undefined

function isCount(n: number) {
  return Number.isInteger(n) && n >= 0
}

// 只有完整快照中缺席的音源可按零计。缺字段、缺秒或非数值均不绘图。
function validSummary(data: MusicTrafficSummary) {
  return (
    data?.zoneId &&
    Number.isInteger(data.windowSeconds) &&
    data.windowSeconds > 0 &&
    Array.isArray(data.items) &&
    data.items.every(
      (item) =>
        item.provider &&
        ['AUDIO', 'CLOUD', 'COVER'].includes(item.kind) &&
        isCount(item.bytesPerSecond) &&
        isCount(item.todayBytes) &&
        isCount(item.monthBytes) &&
        Array.isArray(item.recentBytes) &&
        item.recentBytes.length === seconds &&
        item.recentBytes.every(isCount),
    )
  )
}

async function poll(signal: AbortSignal, previousDelay = pollMs) {
  if (signal.aborted || document.hidden) return
  let delay = pollMs
  try {
    const { data } = await musicConsoleApi.getConsoleTrafficSummary({ signal, timeout: 10000 })
    if (signal.aborted) return
    if (!validSummary(data)) throw new Error('转发流量数据不完整')
    snapshot.value = data
    state.value = 'ready'
  } catch (error) {
    if (signal.aborted) return
    state.value = 'failed'
    const status = isAxiosError(error) ? error.response?.status : undefined
    if (status && status >= 400 && status < 500 && status !== 408 && status !== 429) return
    delay = status === 429 ? 30000 : Math.min(previousDelay * 2, 30000)
  }
  timer = window.setTimeout(() => void poll(signal, delay), delay)
}

function pause() {
  window.clearTimeout(timer)
  session?.abort()
  session = undefined
}

function syncVisibility() {
  if (document.hidden) return pause()
  if (session) return
  session = new AbortController()
  state.value = 'loading'
  void poll(session.signal)
}

function start() {
  document.addEventListener('visibilitychange', syncVisibility)
  syncVisibility()
}

function stop() {
  document.removeEventListener('visibilitychange', syncVisibility)
  pause()
}

onMounted(start)
onActivated(start)
onDeactivated(stop)
onBeforeUnmount(stop)

const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB', 'EiB']
function formatSize(bytes: number) {
  let unit = 0
  while (bytes >= 1023.5 && unit < units.length - 1) {
    bytes /= 1024
    unit++
  }
  return `${Number(bytes.toFixed(bytes >= 100 ? 0 : 1))} ${units[unit]}`
}

function sum(key: string, label: string, items: MusicTrafficRow[], cloud = false) {
  let rate = 0
  let today = 0
  let month = 0
  const recent = Array<number>(seconds).fill(0)
  for (const item of items) {
    rate += item.bytesPerSecond
    today += item.todayBytes
    month += item.monthBytes
    item.recentBytes.forEach((bytes, i) => {
      recent[i] = recent[i]! + bytes
    })
  }
  return { key, label, cloud, rate, today, month, recent, peak: Math.max(...recent) }
}

const rows = computed(() => {
  const names = new Map(props.providers.map(({ id, displayName }) => [id, displayName]))
  const items = snapshot.value?.items ?? []
  // 保留本月有流量、但已从矩阵移除的音源，合计仍能逐项核对。
  for (const { provider } of items) {
    if (!names.has(provider)) names.set(provider, provider)
  }
  const filtered = items.filter(
    ({ kind }) =>
      filter.value === '全部' || (filter.value === '音频' ? kind !== 'COVER' : kind === 'COVER'),
  )
  const result = [sum('total', '合计', filtered)]
  for (const [id, name] of names) {
    const sources = filtered.filter((item) => item.provider === id)
    result.push(sum(`provider:${id}`, name, sources))
    const cloud = sources.filter((item) => item.kind === 'CLOUD')
    if (cloud.length) result.push(sum(`cloud:${id}`, name, cloud, true))
  }
  return result
})

// 所有行共用合计的纵轴，末点为当前秒。零流量保持水平。
function points(recent: number[]) {
  const scale = 18 / (rows.value[0]!.peak || 1)
  return recent.map((bytes, i) => `${i * 2},${(20 - bytes * scale).toFixed(2)}`).join(' ')
}
</script>

<template>
  <section class="traffic" aria-label="转发流量">
    <div class="traffic-toolbar">
      <div class="wb-seg-group" role="group" aria-label="流量类型">
        <button
          v-for="option in filters"
          :key="option"
          type="button"
          class="wb-seg-btn"
          :class="{ 'wb-seg-btn--on': option === filter }"
          :aria-pressed="option === filter"
          @click="filter = option"
        >
          {{ option === '音频' ? '音频（含云盘）' : option }}
        </button>
      </div>
      <div class="traffic-feedback">
        <span class="traffic-window">近 60 秒</span>
        <span role="status">
          <template v-if="state !== 'ready'">
            {{ state === 'failed' ? '流量获取失败' : '正在更新流量'
            }}{{ snapshot ? '，显示上次数据' : '' }}
          </template>
        </span>
      </div>
      <button
        type="button"
        class="wb-icon-btn"
        aria-label="统计口径"
        title="统计口径"
        :aria-expanded="showScope"
        @click="showScope = !showScope"
      >
        <RiInformationLine aria-hidden="true" />
      </button>
    </div>
    <p v-if="showScope" class="traffic-note">
      只统计站点转发，直连不计。云盘音频计入所属音源。 实时速率为当前节点近
      {{ snapshot?.windowSeconds ?? 5 }} 秒平均值，折线按秒显示近 60 秒流量。
      今日和本月按服务器时区{{ snapshot ? `（${snapshot.zoneId}）` : '' }}统计。
    </p>
    <table class="wb-num" aria-label="转发流量统计">
      <thead>
        <tr>
          <th scope="col">
            <div class="traffic-name">音源<span class="traffic-axis">近 60 秒</span></div>
          </th>
          <th scope="col">{{ snapshot && state !== 'ready' ? '上次速率' : '实时' }}</th>
          <th scope="col">今日</th>
          <th scope="col">本月</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="row.key" :class="{ 'traffic-cloud': row.cloud }">
          <th scope="row" :aria-label="row.cloud ? `${row.label}其中云盘` : undefined">
            <div class="traffic-name">
              <span>{{ row.cloud ? '其中云盘' : row.label }}</span>
              <svg
                v-if="snapshot && (row.peak || row.key === 'total')"
                viewBox="0 0 118 22"
                preserveAspectRatio="none"
                role="img"
                :aria-label="`近 60 秒峰值 ${formatSize(row.peak)}/s`"
                :class="{ 'traffic-idle': !row.peak }"
              >
                <polyline
                  :points="points(row.recent)"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="1.5"
                  stroke-linejoin="round"
                  vector-effect="non-scaling-stroke"
                />
              </svg>
            </div>
          </th>
          <td>{{ snapshot ? formatSize(row.rate) + '/s' : '—' }}</td>
          <td>{{ snapshot ? formatSize(row.today) : '—' }}</td>
          <td>{{ snapshot ? formatSize(row.month) : '—' }}</td>
        </tr>
      </tbody>
    </table>
  </section>
</template>

<style scoped>
@layer halo-plugins.plugin-ncm {
  .traffic {
    container-type: inline-size;
    padding: 0.625rem clamp(0.5rem, 2vw, 1.25rem);
    border-bottom: 1px solid var(--plugin-ncm-line);
    font-size: 0.8125rem;
  }
  .traffic-toolbar {
    display: grid;
    grid-template-columns: auto 1fr auto;
    gap: 0.5rem;
    align-items: center;
  }
  .traffic-feedback {
    display: flex;
    justify-content: flex-end;
    color: var(--plugin-ncm-muted);
    font-size: 0.75rem;
    line-height: 1.4;
  }
  .traffic-window {
    display: none;
  }
  .traffic .wb-seg-group {
    padding: 0.125rem;
    gap: 0.125rem;
  }
  .traffic .wb-seg-btn {
    padding: 0 0.5rem;
    height: 1.75rem;
    font-size: 0.75rem;
  }
  .traffic .wb-icon-btn:focus-visible {
    outline: 2px solid var(--plugin-ncm-accent);
  }
  .traffic-note,
  thead,
  .traffic-cloud {
    font-size: 0.75rem;
    color: var(--plugin-ncm-muted);
  }
  .traffic-note {
    margin: 0.5rem 0 0;
    line-height: 1.6;
    overflow-wrap: anywhere;
  }
  table {
    width: 100%;
    table-layout: fixed;
    border-collapse: collapse;
    margin-top: 0.375rem;
  }
  th,
  td {
    text-align: right;
    padding-block: 0.3125rem;
    font-weight: inherit;
    line-height: 1.4;
    vertical-align: middle;
  }
  th:first-child {
    width: 43%;
    text-align: left;
  }
  tbody tr:first-child {
    font-weight: 600;
    border-bottom: 1px solid var(--plugin-ncm-line);
  }
  .traffic-cloud th {
    padding-inline-start: 0.75rem;
  }
  .traffic-name {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 0.5rem;
    overflow-wrap: anywhere;
  }
  tbody .traffic-name {
    min-height: 1.375rem;
  }
  .traffic-name svg {
    width: min(45%, 12rem);
    height: 1.375rem;
    flex-shrink: 0;
    color: var(--plugin-ncm-accent-text);
  }
  .traffic-name .traffic-idle {
    color: var(--plugin-ncm-soft);
  }
  @container (max-width: 34rem) {
    table {
      font-size: 0.75rem;
    }
    th:first-child {
      width: 25%;
    }
    th:nth-child(2) {
      width: 28%;
    }
    .traffic-name {
      flex-direction: column;
      align-items: flex-start;
      gap: 0.125rem;
    }
    /* 无流量时也留出折线所在行，轮询不推动下方的音源开关。 */
    tbody .traffic-name {
      display: grid;
      grid-template-rows: auto 1rem;
      grid-template-columns: minmax(0, 1fr);
    }
    .traffic-name svg {
      width: 100%;
      height: 1rem;
    }
    .traffic-cloud th {
      padding-inline-start: 0.25rem;
    }
  }
  @container (max-width: 26rem) {
    .traffic-toolbar {
      grid-template-columns: minmax(0, 1fr) auto;
      row-gap: 0.375rem;
    }
    .traffic .wb-seg-group {
      justify-self: start;
      max-width: 100%;
    }
    .traffic-feedback {
      grid-row: 2;
      grid-column: 1 / -1;
      justify-content: space-between;
    }
    .traffic-window {
      display: inline;
    }
    .traffic-axis {
      display: none;
    }
  }
}
</style>
