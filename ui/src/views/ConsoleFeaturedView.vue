<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAlert,
  VAvatar,
  VButton,
  VCard,
  VDropdown,
  VDropdownDivider,
  VDropdownItem,
  VLoading,
  VPagination,
  VSpace,
  VTag,
} from '@halo-dev/components'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { RiAddLine, RiCloseLine, RiDraggable, RiLinkM, RiMore2Fill, RiRefreshLine, RiStarFill, RiStarLine, RiStopFill } from '@/components/icons'
import {
  formatApiError,
  isAxiosError,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicFrontstageApi,
  musicPublicApi,
  refreshConsoleFeaturedMetadata,
  type MusicFeaturedPlaylistView,
  type MusicPreflightJobView,
  type MusicProviderView,
} from '@/api'
import FeaturedFormModal from './featured/FeaturedFormModal.vue'
import PreflightDetailModal from './featured/PreflightDetailModal.vue'

interface ResolvedPreview {
  sourceInput: string
  providerId: string
  serverId?: string
  itemId: string
  encodedRef?: string
  title: string
  creatorName: string
  coverUrl: string
  trackCount: number
}

interface PeekTrack {
  id: string
  title: string
  artist: string
  hint: string
}

const providers = ref<MusicProviderView[]>([])
const items = ref<MusicFeaturedPlaylistView[]>([])
const jobs = reactive<Record<string, MusicPreflightJobView>>({})
const loading = ref(false)
const busy = ref(false)
const loadError = ref('')
let pollTimer: number | null = null
let pollController: AbortController | null = null
let pollInFlight = false
const pollFailures: Record<string, number> = {}
const MAX_POLL_FAILURES = 5
let resolveSeq = 0
let peekSeq = 0

// Quick-Add 粘贴即解析
const quickInput = ref('')
const resolving = ref(false)
const quickPreview = ref<ResolvedPreview | null>(null)
const peekTracks = ref<PeekTrack[]>([])
const peekRef = ref('')
const peekOpen = ref(false)
const peekLoading = ref(false)

// 筛选与分页（>5 条自动显示）
const searchQuery = ref('')
const providerFilter = ref('ALL')
const publishFilter = ref<'ALL' | 'PUBLISHED' | 'DRAFT'>('ALL')
const page = ref(1)
const size = ref(12)

// 拖拽排序
const draggingId = ref<string | null>(null)
const dragOverId = ref<string | null>(null)

// 弹窗
const formOpen = ref(false)
const editingItem = ref<MusicFeaturedPlaylistView | null>(null)
const detailItem = ref<MusicFeaturedPlaylistView | null>(null)

const hasFilter = computed(
  () =>
    searchQuery.value.trim().length > 0 ||
    providerFilter.value !== 'ALL' ||
    publishFilter.value !== 'ALL',
)
const showFilterBar = computed(() => items.value.length > 5 || hasFilter.value)
const canDrag = computed(() => !hasFilter.value && items.value.length > 1 && !busy.value)
const quickCanCommit = computed(
  () => Boolean(quickPreview.value && !resolving.value && quickPreview.value.sourceInput === quickInput.value.trim()),
)

const filteredItems = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  return items.value.filter((it) => {
    if (providerFilter.value !== 'ALL' && it.providerId !== providerFilter.value) return false
    if (publishFilter.value === 'PUBLISHED' && !it.published) return false
    if (publishFilter.value === 'DRAFT' && it.published) return false
    if (!q) return true
    return (
      it.title.toLowerCase().includes(q) ||
      it.playlistId.toLowerCase().includes(q) ||
      (it.creatorName ?? '').toLowerCase().includes(q)
    )
  })
})

const pagedItems = computed(() =>
  filteredItems.value.slice((page.value - 1) * size.value, page.value * size.value),
)

watch([searchQuery, providerFilter, publishFilter], () => {
  page.value = 1
})

function providerOf(id: string): MusicProviderView | undefined {
  return providers.value.find((p) => p.id === id)
}

function resetPeek() {
  peekSeq += 1
  peekRef.value = ''
  peekTracks.value = []
  peekOpen.value = false
  peekLoading.value = false
}

function clearQuick() {
  resolveSeq += 1
  resolving.value = false
  quickInput.value = ''
  quickPreview.value = null
  resetPeek()
}

watch(quickInput, (next) => {
  resolveSeq += 1
  resolving.value = false
  if (quickPreview.value && next.trim() !== quickPreview.value.sourceInput) {
    quickPreview.value = null
    resetPeek()
  }
})

async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    const [pRes, fRes, jRes] = await Promise.all([
      musicPublicApi.listMusicProviders(),
      musicConsoleApi.listConsoleFeaturedPlaylists(),
      musicConsoleApi.listConsolePreflightJobs().catch(() => ({ data: { items: [] } })),
    ])
    providers.value = (pRes.data.items ?? []).slice().sort((a, b) => a.order - b.order)
    items.value = (fRes.data.items ?? []).slice().sort((a, b) => a.sortOrder - b.sortOrder)
    for (const job of jRes.data.items ?? []) {
      jobs[job.featuredId] = job
    }
    ensurePolling()
  } catch (e) {
    loadError.value = formatApiError(e, '加载失败')
  } finally {
    loading.value = false
  }
}

async function resolveQuick() {
  const raw = quickInput.value.trim()
  if (!raw) return
  const seq = ++resolveSeq
  resolving.value = true
  quickPreview.value = null
  resetPeek()
  try {
    const { data } = await musicPublicApi.resolveMusicLink({
      ...MUSIC_WRITE_HEADER,
      musicResolveLinkRequest: {
        text: raw,
        preferredKind: 'PLAYLIST',
      },
    })
    if (seq !== resolveSeq || raw !== quickInput.value.trim()) return
    if (!data.matched || !data.providerId || !data.itemId) {
      Toast.error(data.message || '未识别出歌单链接')
      return
    }
    if (data.kind && data.kind !== 'PLAYLIST') {
      Toast.error('仅支持添加歌单链接')
      return
    }
    quickPreview.value = {
      sourceInput: raw,
      providerId: data.providerId,
      serverId: data.serverId ?? undefined,
      itemId: data.itemId,
      encodedRef: data.encodedRef ?? undefined,
      title: data.title || data.itemId,
      creatorName: data.subtitle ?? '',
      coverUrl: data.coverUrl ?? '',
      trackCount: typeof data.trackCount === 'number' ? data.trackCount : 0,
    }
  } catch (e) {
    if (seq !== resolveSeq || raw !== quickInput.value.trim()) return
    Toast.error(formatApiError(e, '识别失败'))
  } finally {
    if (seq === resolveSeq) {
      resolving.value = false
    }
  }
}

async function togglePeek() {
  const encodedRef = quickPreview.value?.encodedRef
  if (!encodedRef) return
  if (peekOpen.value) {
    peekOpen.value = false
    return
  }
  peekOpen.value = true
  if (peekRef.value === encodedRef && peekTracks.value.length > 0) return
  const seq = ++peekSeq
  peekTracks.value = []
  peekRef.value = ''
  peekLoading.value = true
  try {
    const { data } = await musicFrontstageApi.frontstageCatalog({
      ref: encodedRef,
      offset: 0,
      limit: 12,
    })
    if (seq !== peekSeq || quickPreview.value?.encodedRef !== encodedRef) return
    const payload = data as unknown as Record<string, unknown>
    const list = Array.isArray(payload.tracks) ? payload.tracks : []
    peekTracks.value = list.slice(0, 12).map((raw, i) => {
      const t = raw as Record<string, unknown>
      const artists = Array.isArray(t.artists)
        ? t.artists
            .map((a) => String((a as Record<string, unknown>).name ?? ''))
            .filter(Boolean)
            .join(' / ')
        : ''
      return {
        id: String((t.ref as Record<string, unknown> | undefined)?.itemId ?? i),
        title: String(t.title ?? ''),
        artist: artists,
        hint: String(t.availabilityHint ?? ''),
      }
    })
    peekRef.value = encodedRef
  } catch (e) {
    if (seq !== peekSeq || quickPreview.value?.encodedRef !== encodedRef) return
    peekTracks.value = []
    peekRef.value = ''
    peekOpen.value = false
    Toast.error(formatApiError(e, '加载曲目失败'))
  } finally {
    if (seq === peekSeq) {
      peekLoading.value = false
    }
  }
}

async function commitQuick() {
  const pv = quickPreview.value
  if (!pv || !quickCanCommit.value) return
  busy.value = true
  try {
    await musicConsoleApi.createConsoleFeaturedPlaylist({
      ...MUSIC_WRITE_HEADER,
      musicFeaturedPlaylistCreateRequest: {
        providerId: pv.providerId,
        serverId: pv.serverId,
        playlistId: pv.itemId,
        title: pv.title || pv.itemId,
        coverUrl: pv.coverUrl || undefined,
        creatorName: pv.creatorName || undefined,
        trackCount: pv.trackCount > 0 ? pv.trackCount : undefined,
        published: true,
        guestDefaultPlayer: false,
        sortOrder: items.value.length,
      },
    })
    clearQuick()
    Toast.success('已加入精选')
    await loadData()
  } catch (e) {
    Toast.error(formatApiError(e, '添加失败'))
  } finally {
    busy.value = false
  }
}

function openManualAdd() {
  editingItem.value = null
  formOpen.value = true
}

function openEdit(item: MusicFeaturedPlaylistView) {
  editingItem.value = item
  formOpen.value = true
}

async function toggleField(item: MusicFeaturedPlaylistView, field: 'published' | 'guestDefaultPlayer') {
  if (busy.value) return
  busy.value = true
  try {
    const nextVal = !item[field]
    await musicConsoleApi.updateConsoleFeaturedPlaylist({
      ...MUSIC_WRITE_HEADER,
      id: item.id,
      musicFeaturedPlaylistUpdateRequest: { [field]: nextVal },
    })
    Toast.success(
      field === 'published'
        ? nextVal
          ? '已发布'
          : '已下架'
        : nextVal
          ? '已设默认'
          : '已取消默认',
    )
    await loadData()
  } catch (e) {
    Toast.error(formatApiError(e, '更新失败'))
  } finally {
    busy.value = false
  }
}

async function persistOrder(next: MusicFeaturedPlaylistView[]) {
  items.value = next
  busy.value = true
  try {
    await musicConsoleApi.reorderConsoleFeaturedPlaylists({
      ...MUSIC_WRITE_HEADER,
      musicFeaturedReorderRequest: { ids: next.map((x) => x.id) },
    })
    Toast.success('顺序已保存')
  } catch (e) {
    Toast.error(formatApiError(e, '排序失败'))
    await loadData()
  } finally {
    busy.value = false
  }
}

function onDragStart(id: string, e: DragEvent) {
  if (!canDrag.value) return
  draggingId.value = id
  e.dataTransfer?.setData('text/plain', id)
  if (e.dataTransfer) e.dataTransfer.effectAllowed = 'move'
}

function onDragOver(id: string, e: DragEvent) {
  if (!draggingId.value || draggingId.value === id) return
  e.preventDefault()
  dragOverId.value = id
}

function onDrop(targetId: string, e: DragEvent) {
  e.preventDefault()
  const fromId = draggingId.value
  draggingId.value = null
  dragOverId.value = null
  if (!fromId || fromId === targetId) return
  const fromIdx = items.value.findIndex((x) => x.id === fromId)
  const toIdx = items.value.findIndex((x) => x.id === targetId)
  if (fromIdx < 0 || toIdx < 0) return
  const next = items.value.slice()
  const [moved] = next.splice(fromIdx, 1)
  if (!moved) return
  next.splice(toIdx, 0, moved)
  void persistOrder(next)
}

function onDragEnd() {
  draggingId.value = null
  dragOverId.value = null
}

function onHandleKeydown(id: string, e: KeyboardEvent) {
  if (!canDrag.value || (e.key !== 'ArrowUp' && e.key !== 'ArrowDown')) return
  e.preventDefault()
  const idx = items.value.findIndex((x) => x.id === id)
  const target = idx + (e.key === 'ArrowUp' ? -1 : 1)
  if (idx < 0 || target < 0 || target >= items.value.length) return
  const next = items.value.slice()
  const [moved] = next.splice(idx, 1)
  if (!moved) return
  next.splice(target, 0, moved)
  void persistOrder(next)
}

function removeItem(item: MusicFeaturedPlaylistView) {
  Dialog.warning({
    title: '删除歌单',
    description: `移除「${item.title}」？`,
    confirmType: 'danger',
    confirmText: '删除',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicConsoleApi.deleteConsoleFeaturedPlaylist({
          ...MUSIC_WRITE_HEADER,
          id: item.id,
        })
        delete jobs[item.id]
        delete pollFailures[item.id]
        Toast.success('已删除')
        await loadData()
      } catch (e) {
        Toast.error(formatApiError(e, '删除失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

async function refreshMetadata(item: MusicFeaturedPlaylistView) {
  busy.value = true
  try {
    const { data } = await refreshConsoleFeaturedMetadata(item.id)
    const idx = items.value.findIndex((x) => x.id === item.id)
    if (idx >= 0) {
      items.value.splice(idx, 1, data)
    }
    Toast.success('已同步歌单元数据')
  } catch (e) {
    Toast.error(formatApiError(e, '同步失败'))
  } finally {
    busy.value = false
  }
}

async function startPreflight(item: MusicFeaturedPlaylistView) {
  const isResume = jobs[item.id]?.state === 'CANCELED'
  busy.value = true
  try {
    const { data } = await musicConsoleApi.startConsoleFeaturedPreflight({
      ...MUSIC_WRITE_HEADER,
      id: item.id,
    })
    jobs[item.id] = data
    delete pollFailures[item.id]
    ensurePolling()
    Toast.success(isResume ? '已续跑' : '已启动预检')
  } catch (e) {
    Toast.error(formatApiError(e, '启动失败'))
  } finally {
    busy.value = false
  }
}

async function cancelPreflight(itemId: string) {
  const job = jobs[itemId]
  if (!job) return
  try {
    await musicConsoleApi.cancelConsolePreflightJob({
      ...MUSIC_WRITE_HEADER,
      jobId: job.jobId,
    })
    const latest = await musicConsoleApi.getConsolePreflightJob({ jobId: job.jobId }).catch(() => null)
    jobs[itemId] = latest?.data ?? { ...job, state: 'CANCELED' }
    Toast.success('已暂停')
  } catch (e) {
    Toast.error(formatApiError(e, '取消失败'))
  }
}

function healthOf(item: MusicFeaturedPlaylistView) {
  const j = jobs[item.id]
  if (j) {
    return {
      total: j.total,
      full: j.full,
      trial: j.trial,
      unavailable: j.unavailable,
      done: j.full + j.trial + j.unavailable,
      state: j.state,
    }
  }
  const s = item.preflight
  if (!s) return null
  return {
    total: s.totalTracks,
    full: s.fullCount,
    trial: s.trialCount,
    unavailable: s.unavailableCount,
    done: s.fullCount + s.trialCount + s.unavailableCount,
    state: 'COMPLETED' as const,
  }
}

function pct(part: number, total: number): string {
  return total > 0 && part > 0 ? `${Math.min(100, (part / total) * 100).toFixed(1)}%` : '0%'
}

function stopPolling() {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
  pollController?.abort()
  pollController = null
  pollInFlight = false
}

function hasRunningJobs() {
  return Object.values(jobs).some((j) => j.state === 'RUNNING')
}

async function pollTick(controller: AbortController) {
  const { signal } = controller
  if (signal.aborted || pollController !== controller || pollInFlight) return
  const running = Object.entries(jobs).filter(([, j]) => j.state === 'RUNNING')
  if (running.length === 0) {
    stopPolling()
    return
  }
  pollInFlight = true
  let anyDone = false
  let maxFailures = 0
  try {
    for (const [fid, j] of running) {
      if (signal.aborted || pollController !== controller) return
      try {
        const { data } = await musicConsoleApi.getConsolePreflightJob(
          { jobId: j.jobId },
          { signal },
        )
        if (signal.aborted || pollController !== controller) return
        delete pollFailures[fid]
        jobs[fid] = data
        if (data.state !== 'RUNNING') anyDone = true
      } catch (e) {
        if (signal.aborted || pollController !== controller) return
        const status = isAxiosError(e) ? e.response?.status : undefined
        if (status === 401 || status === 403 || status === 404 || status === 410) {
          delete jobs[fid]
          delete pollFailures[fid]
          Toast.error(formatApiError(e, '预检任务已失效，已停止轮询'))
        } else {
          const count = (pollFailures[fid] ?? 0) + 1
          pollFailures[fid] = count
          if (count >= MAX_POLL_FAILURES) {
            delete jobs[fid]
            delete pollFailures[fid]
            Toast.error(formatApiError(e, '预检状态轮询失败，已停止'))
          } else {
            maxFailures = Math.max(maxFailures, count)
          }
        }
      }
    }
    if (anyDone && !signal.aborted && pollController === controller) {
      try {
        const { data } = await musicConsoleApi.listConsoleFeaturedPlaylists({ signal })
        if (signal.aborted || pollController !== controller) return
        items.value = (data.items ?? []).slice().sort((a, b) => a.sortOrder - b.sortOrder)
      } catch {
        // ignore
      }
    }
  } finally {
    if (pollController === controller) {
      pollInFlight = false
      if (!signal.aborted && hasRunningJobs()) {
        const delay = maxFailures > 0 ? Math.min(15_000, 1500 * Math.pow(2, maxFailures - 1)) : 1500
        pollTimer = window.setTimeout(() => {
          pollTimer = null
          void pollTick(controller)
        }, delay)
      } else {
        stopPolling()
      }
    }
  }
}

function ensurePolling() {
  if (!hasRunningJobs()) {
    stopPolling()
    return
  }
  if (pollController !== null) return
  const controller = new AbortController()
  pollController = controller
  pollTimer = window.setTimeout(() => {
    pollTimer = null
    void pollTick(controller)
  }, 1500)
}

onMounted(() => void loadData())
onBeforeUnmount(stopPolling)
</script>

<template>
  <VAlert
    v-if="loadError"
    color="danger"
    title="加载失败"
    :description="loadError"
    closable
    @close="loadError = ''"
  />

  <VCard flush>
    <template #header>
      <div class="wb-head">
        <span class="wb-title">
          精选歌单
          <span class="wb-soft wb-num">{{ items.length }}</span>
        </span>
        <VSpace spacing="xs">
          <button
            type="button"
            class="wb-icon-btn"
            title="刷新"
            aria-label="刷新精选歌单"
            :disabled="loading"
            @click="loadData"
          >
            <RiRefreshLine />
          </button>
          <VButton size="xs" @click="openManualAdd">
            <template #icon><RiAddLine /></template>
            手动
          </VButton>
        </VSpace>
      </div>
    </template>

    <!-- 顶栏 Quick-Add：粘贴分享链接回车即解析 -->
    <div class="wb-quickbar">
      <RiLinkM class="wb-soft" aria-hidden="true" />
      <input
        v-model="quickInput"
        type="text"
        class="wb-input wb-input--ghost"
        placeholder="粘贴歌单分享链接，回车识别加入…"
        aria-label="粘贴歌单分享链接"
        @keydown.enter.prevent="resolveQuick"
      />
      <VButton
        v-if="quickInput.trim()"
        size="xs"
        color="neutral"
        variant="solid"
        :loading="resolving"
        @click="resolveQuick"
      >
        识别
      </VButton>
      <kbd v-else class="wb-kbd" aria-hidden="true">↵</kbd>
      <button
        v-if="quickInput || quickPreview"
        type="button"
        class="wb-icon-btn"
        aria-label="清空"
        @click="clearQuick"
      >
        <RiCloseLine />
      </button>
    </div>

    <!-- 原地解析预览条 -->
    <div v-if="quickPreview" class="wb-preview-strip">
      <div class="wb-row wb-row--between">
        <div class="wb-row wb-trunc" style="flex: 1">
          <VAvatar v-if="quickPreview.coverUrl" :src="quickPreview.coverUrl" :alt="quickPreview.title" size="md" />
          <span
            v-else
            class="wb-glyph wb-glyph--lg"
            :style="{ backgroundColor: providerOf(quickPreview.providerId)?.badge.color || 'var(--ui-color-neutral)' }"
          >
            {{ providerOf(quickPreview.providerId)?.badge.glyph || '音' }}
          </span>
          <div class="wb-stack wb-trunc" style="gap: 0.1rem">
            <span class="wb-trunc" style="font-size: 0.875rem; font-weight: 600">
              {{ quickPreview.title }}
            </span>
            <span class="wb-soft wb-num">
              {{ providerOf(quickPreview.providerId)?.displayName || quickPreview.providerId }}
              <template v-if="quickPreview.trackCount > 0"> · {{ quickPreview.trackCount }} 首</template>
            </span>
          </div>
        </div>
        <VSpace spacing="xs">
          <VButton
            v-if="quickPreview.encodedRef"
            size="xs"
            :loading="peekLoading"
            @click="togglePeek"
          >
            {{ peekOpen ? '收起' : '曲目' }}
          </VButton>
          <VButton
            size="xs"
            color="neutral"
            variant="solid"
            :disabled="!quickCanCommit"
            :loading="busy"
            @click="commitQuick"
          >
            加入
          </VButton>
        </VSpace>
      </div>

      <div v-if="peekOpen && peekTracks.length > 0" class="wb-list-rows">
        <div v-for="(t, i) in peekTracks" :key="t.id" class="wb-list-item">
          <span class="wb-trunc">
            <span class="wb-soft wb-num">{{ i + 1 }}.</span>
            {{ t.title }}
            <span v-if="t.artist" class="wb-soft"> — {{ t.artist }}</span>
          </span>
          <span class="wb-soft">
            {{ t.hint === 'FREE_FULL' ? '完整' : t.hint === 'UNAVAILABLE' ? '不可播' : t.hint ? '试听' : '' }}
          </span>
        </div>
      </div>
    </div>

    <!-- 自适应筛选条（>5 条才显现） -->
    <div v-if="showFilterBar" class="wb-subbar">
      <div class="wb-row" style="flex: 1">
        <input
          v-model="searchQuery"
          type="search"
          class="wb-input"
          style="max-width: 15rem"
          placeholder="筛选标题…"
          aria-label="筛选精选歌单"
        />
        <select v-model="providerFilter" class="wb-select-sm" aria-label="音源筛选">
          <option value="ALL">全部音源</option>
          <option v-for="p in providers" :key="p.id" :value="p.id">{{ p.displayName }}</option>
        </select>
        <select v-model="publishFilter" class="wb-select-sm" aria-label="状态筛选">
          <option value="ALL">全部</option>
          <option value="PUBLISHED">已发布</option>
          <option value="DRAFT">草稿</option>
        </select>
      </div>
      <VButton
        v-if="hasFilter"
        size="xs"
        @click="searchQuery = ''; providerFilter = 'ALL'; publishFilter = 'ALL'"
      >
        重置
      </VButton>
    </div>

    <VLoading v-if="loading && items.length === 0" />

    <div v-else-if="filteredItems.length === 0" class="wb-quiet-empty">
      {{ hasFilter ? '无匹配歌单' : '暂无精选歌单，在上方粘贴链接即可添加' }}
    </div>

    <!-- 可拖拽直接操纵列表 -->
    <div v-else>
      <div
        v-for="item in pagedItems"
        :key="item.id"
        class="wb-drag-row"
        :class="{
          'wb-drag-row--dragging': draggingId === item.id,
          'wb-drag-row--over': dragOverId === item.id,
        }"
        :draggable="canDrag"
        @dragstart="onDragStart(item.id, $event)"
        @dragover="onDragOver(item.id, $event)"
        @drop="onDrop(item.id, $event)"
        @dragend="onDragEnd"
      >
        <span
          v-if="canDrag"
          class="wb-drag-handle"
          tabindex="0"
          role="button"
          title="拖拽或 ↑↓ 排序"
          aria-label="排序手柄"
          @keydown="onHandleKeydown(item.id, $event)"
        >
          <RiDraggable />
        </span>

        <VAvatar v-if="item.coverUrl" :src="item.coverUrl" :alt="item.title" size="md" />
        <span
          v-else
          class="wb-glyph wb-glyph--lg"
          :style="{ backgroundColor: providerOf(item.providerId)?.badge.color || 'var(--ui-color-neutral)' }"
        >
          {{ providerOf(item.providerId)?.badge.glyph || '音' }}
        </span>

        <div class="wb-stack wb-trunc" style="flex: 1; gap: 0.1rem">
          <div class="wb-row">
            <span class="wb-trunc" style="font-size: 0.875rem; font-weight: 500">{{ item.title }}</span>
            <VTag v-if="item.usesShowcase" size="sm">展柜</VTag>
          </div>
          <span class="wb-soft wb-num wb-trunc">
            {{ providerOf(item.providerId)?.displayName || item.providerId }}
            <template v-if="item.trackCount > 0"> · {{ item.trackCount }} 首</template>
          </span>
        </div>

        <!-- 4px 三色健康条 + 紧凑数字 -->
        <div v-if="healthOf(item)" class="wb-row" style="gap: 0.125rem">
          <button
            type="button"
            class="wb-health-btn"
            :title="`完整 ${healthOf(item)!.full} · 试听 ${healthOf(item)!.trial} · 不可播 ${healthOf(item)!.unavailable}`"
            @click="detailItem = item"
          >
            <span class="wb-soft wb-num">
              {{
                healthOf(item)!.state === 'RUNNING'
                  ? `${healthOf(item)!.done}/${healthOf(item)!.total}`
                  : `${healthOf(item)!.full}/${healthOf(item)!.total}`
              }}
            </span>
            <span class="wb-bar" aria-hidden="true">
              <span
                class="wb-bar-seg wb-bar-seg--ok"
                :style="{ width: pct(healthOf(item)!.full, healthOf(item)!.total) }"
              />
              <span
                class="wb-bar-seg wb-bar-seg--warn"
                :style="{ width: pct(healthOf(item)!.trial, healthOf(item)!.total) }"
              />
              <span
                class="wb-bar-seg wb-bar-seg--danger"
                :style="{ width: pct(healthOf(item)!.unavailable, healthOf(item)!.total) }"
              />
            </span>
          </button>
          <button
            v-if="jobs[item.id]?.state === 'RUNNING'"
            type="button"
            class="wb-icon-btn"
            title="停止预检"
            aria-label="停止预检"
            @click="cancelPreflight(item.id)"
          >
            <RiStopFill />
          </button>
        </div>

        <!-- 行内星标：切换唯一默认播放器 -->
        <button
          type="button"
          class="wb-icon-btn"
          :class="{ 'wb-icon-btn--star': item.guestDefaultPlayer }"
          :title="item.guestDefaultPlayer ? '默认播放器（点击取消）' : '设为默认播放器'"
          :aria-label="item.guestDefaultPlayer ? '取消默认播放器' : '设为默认播放器'"
          :disabled="busy"
          @click="toggleField(item, 'guestDefaultPlayer')"
        >
          <RiStarFill v-if="item.guestDefaultPlayer" />
          <RiStarLine v-else />
        </button>

        <!-- 行内圆点：切换发布/草稿 -->
        <button
          type="button"
          class="wb-icon-btn"
          :title="item.published ? '已发布（点击下架）' : '草稿（点击发布）'"
          :aria-label="item.published ? '下架' : '发布'"
          :disabled="busy"
          @click="toggleField(item, 'published')"
        >
          <span class="wb-dot" :class="{ 'wb-dot--ok': item.published }" />
        </button>

        <!-- 溢出菜单 -->
        <VDropdown>
          <button type="button" class="wb-icon-btn" aria-label="更多操作">
            <RiMore2Fill />
          </button>
          <template #popper>
            <VDropdownItem @click="openEdit(item)">编辑</VDropdownItem>
            <VDropdownItem @click="refreshMetadata(item)">同步元信息</VDropdownItem>
            <template v-if="providerOf(item.providerId)?.supportsGuestPreflight">
              <VDropdownItem
                v-if="jobs[item.id]?.state !== 'RUNNING'"
                @click="startPreflight(item)"
              >
                {{ jobs[item.id]?.state === 'CANCELED' ? '续跑预检' : '游客预检' }}
              </VDropdownItem>
              <VDropdownItem v-else @click="cancelPreflight(item.id)">
                停止预检
              </VDropdownItem>
              <VDropdownItem v-if="healthOf(item)" @click="detailItem = item">
                预检明细
              </VDropdownItem>
            </template>
            <VDropdownDivider />
            <VDropdownItem type="danger" @click="removeItem(item)">删除</VDropdownItem>
          </template>
        </VDropdown>
      </div>
    </div>

    <template v-if="filteredItems.length > size" #footer>
      <VPagination
        v-model:page="page"
        v-model:size="size"
        :total="filteredItems.length"
        :size-options="[12, 24, 50]"
      />
    </template>
  </VCard>

  <FeaturedFormModal
    v-model:open="formOpen"
    :editing="editingItem"
    :providers="providers"
    :next-sort-order="items.length"
    @saved="loadData"
  />

  <PreflightDetailModal
    :item="detailItem"
    :job="detailItem ? (jobs[detailItem.id] ?? null) : null"
    :can-preflight="Boolean(detailItem && providerOf(detailItem.providerId)?.supportsGuestPreflight)"
    :busy="busy"
    @close="detailItem = null"
    @start="startPreflight"
    @cancel="cancelPreflight"
  />
</template>
