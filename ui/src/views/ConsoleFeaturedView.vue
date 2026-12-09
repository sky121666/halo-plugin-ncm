<script setup lang="ts">
import { submitForm } from '@formkit/core'
import {
  Dialog,
  Toast,
  VAlert,
  VAvatar,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
  VDropdown,
  VDropdownDivider,
  VDropdownItem,
  VEmpty,
  VEntity,
  VEntityContainer,
  VEntityField,
  VLoading,
  VModal,
  VPagination,
  VSpace,
  VStatusDot,
  VTag,
  vClosePopper,
} from '@halo-dev/components'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import RiAddCircleLine from '~icons/ri/add-circle-line'
import RiCloseLine from '~icons/ri/close-line'
import RiFilter3Line from '~icons/ri/filter-3-line'
import RiLinkM from '~icons/ri/link-m'
import RiRefreshLine from '~icons/ri/refresh-line'
import RiSearchLine from '~icons/ri/search-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicFrontstageApi,
  musicPublicApi,
  type MusicFeaturedPlaylistView,
  type MusicNasServerView,
  type MusicPreflightJobView,
  type MusicProviderView,
} from '@/api'
import { encodeResourceRef } from '@/api/resourceRef'
import { formatDateTime, formatIssueStatus, formatJobState } from './musicLabels'

interface PreviewTrack {
  id: string
  title: string
  artist: string
  hint: string
}

const providers = ref<MusicProviderView[]>([])
const items = ref<MusicFeaturedPlaylistView[]>([])
const jobs = reactive<Record<string, MusicPreflightJobView>>({})
const serverCache = reactive<Record<string, MusicNasServerView[]>>({})
const loading = ref(false)
const busy = ref(false)
const loadError = ref('')
let pollTimer: number | null = null

// 搜索、筛选、分页
const searchQuery = ref('')
const providerFilter = ref('ALL')
const publishFilter = ref<'ALL' | 'PUBLISHED' | 'DRAFT'>('ALL')
const page = ref(1)
const size = ref(10)

// 新增弹窗 + 链接自动识别 + 曲目预览
const addModalVisible = ref(false)
const rawLinkInput = ref('')
const resolving = ref(false)
const resolveNote = ref('')
const previewLoading = ref(false)
const previewTracks = ref<PreviewTrack[]>([])
const addForm = reactive({
  providerId: '',
  serverId: '',
  playlistId: '',
  title: '',
  description: '',
  coverUrl: '',
  creatorName: '',
  trackCount: 0,
  published: true,
  guestDefaultPlayer: false,
})

// 编辑弹窗
const editModalVisible = ref(false)
const editingItem = ref<MusicFeaturedPlaylistView | null>(null)
const editForm = reactive({
  title: '',
  description: '',
  published: true,
  guestDefaultPlayer: false,
})

// 预检 L3 明细弹窗
const detailJobVisible = ref(false)
const detailItem = ref<MusicFeaturedPlaylistView | null>(null)
const detailIssueFilter = ref<'ALL' | 'TRIAL' | 'UNAVAILABLE' | 'PENDING'>('ALL')

const detailJob = computed(() => (detailItem.value ? jobs[detailItem.value.id] ?? null : null))

const filteredIssues = computed(() => {
  const list = detailJob.value?.issues ?? []
  if (detailIssueFilter.value === 'ALL') return list
  return list.filter((x) => x.status === detailIssueFilter.value)
})

const providerOptions = computed(() =>
  providers.value.map((p) => ({
    value: p.id,
    label: p.enabled ? p.displayName : `${p.displayName}（已停用）`,
  })),
)

const addSelectedProvider = computed(() => providerOf(addForm.providerId))
const addServerOptions = computed(() => {
  const list = (serverCache[addForm.providerId] ?? []).filter((s) => !s.retired)
  return list.map((s) => ({ value: s.serverId, label: `${s.displayName} (${s.baseUrl})` }))
})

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
      (it.description ?? '').toLowerCase().includes(q) ||
      (it.creatorName ?? '').toLowerCase().includes(q)
    )
  })
})

const hasFilter = computed(
  () =>
    searchQuery.value.trim().length > 0 ||
    providerFilter.value !== 'ALL' ||
    publishFilter.value !== 'ALL',
)

const pagedItems = computed(() => {
  const start = (page.value - 1) * size.value
  return filteredItems.value.slice(start, start + size.value)
})

watch([searchQuery, providerFilter, publishFilter], () => {
  page.value = 1
})

watch(
  () => addForm.providerId,
  (pid) => {
    addForm.serverId = ''
    previewTracks.value = []
    if (pid && providerOf(pid)?.serverModel === 'ADMIN_MANAGED_SERVER') {
      void ensureServersLoaded(pid)
    }
  },
)

function clearFilters() {
  searchQuery.value = ''
  providerFilter.value = 'ALL'
  publishFilter.value = 'ALL'
  page.value = 1
}

function providerOf(id: string): MusicProviderView | undefined {
  return providers.value.find((p) => p.id === id)
}

async function ensureServersLoaded(providerId: string) {
  if (serverCache[providerId]) {
    const first = serverCache[providerId].find((s) => !s.retired)
    if (first && !addForm.serverId) addForm.serverId = first.serverId
    return
  }
  try {
    const { data } = await musicConsoleApi.listConsoleNasServers({ p: providerId })
    serverCache[providerId] = data.items ?? []
    const first = serverCache[providerId].find((s) => !s.retired)
    if (first && !addForm.serverId) addForm.serverId = first.serverId
  } catch {
    serverCache[providerId] = []
  }
}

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
    const firstProv = providers.value.find((p) => p.enabled) ?? providers.value[0]
    if (!addForm.providerId && firstProv) {
      addForm.providerId = firstProv.id
    }
    ensurePolling()
  } catch (e) {
    loadError.value = formatApiError(e, '加载精选歌单失败')
  } finally {
    loading.value = false
  }
}

function openAddModal() {
  rawLinkInput.value = ''
  resolveNote.value = ''
  previewTracks.value = []
  addForm.providerId =
    (providers.value.find((p) => p.enabled) ?? providers.value[0])?.id ?? ''
  addForm.serverId = ''
  addForm.playlistId = ''
  addForm.title = ''
  addForm.description = ''
  addForm.coverUrl = ''
  addForm.creatorName = ''
  addForm.trackCount = 0
  addForm.published = true
  addForm.guestDefaultPlayer = false
  addModalVisible.value = true
  if (addForm.providerId && providerOf(addForm.providerId)?.serverModel === 'ADMIN_MANAGED_SERVER') {
    void ensureServersLoaded(addForm.providerId)
  }
}

async function resolveInputLink() {
  const raw = rawLinkInput.value.trim()
  if (!raw) {
    Toast.error('请先粘贴分享链接或 ID')
    return
  }
  resolving.value = true
  resolveNote.value = ''
  previewTracks.value = []
  try {
    const { data } = await musicPublicApi.resolveMusicLink({
      ...MUSIC_WRITE_HEADER,
      musicResolveLinkRequest: {
        text: raw,
        providerId: addForm.providerId || undefined,
        serverId: addForm.serverId || undefined,
        preferredKind: 'PLAYLIST',
      },
    })
    if (!data.matched || !data.providerId || !data.itemId) {
      resolveNote.value = data.message || '未识别出歌单，请手动选择音源并填写 ID'
      return
    }
    if (data.kind && data.kind !== 'PLAYLIST') {
      resolveNote.value = `识别到 ${data.kind}（${data.itemId}），精选列表仅支持歌单`
      return
    }
    addForm.providerId = data.providerId
    addForm.playlistId = data.itemId
    if (data.serverId) addForm.serverId = data.serverId
    if (data.title) addForm.title = data.title
    if (data.coverUrl) addForm.coverUrl = data.coverUrl
    if (data.subtitle) addForm.creatorName = data.subtitle
    if (typeof data.trackCount === 'number') addForm.trackCount = data.trackCount
    resolveNote.value = data.message || '已自动识别并填入'
    if (data.encodedRef) {
      void loadTrackPreview(data.encodedRef)
    }
  } catch (e) {
    resolveNote.value = formatApiError(e, '识别失败')
  } finally {
    resolving.value = false
  }
}

async function loadTrackPreview(explicitRef?: string) {
  const pid = addForm.providerId.trim()
  const itemId = addForm.playlistId.trim()
  if (!pid || !itemId) return
  const refStr =
    explicitRef ||
    encodeResourceRef({
      provider: pid,
      serverId: addForm.serverId.trim() || null,
      kind: 'PLAYLIST',
      itemId,
    })
  previewLoading.value = true
  try {
    const { data } = await musicFrontstageApi.frontstageCatalog({
      ref: refStr,
      offset: 0,
      limit: 15,
    })
    const payload = data as unknown as Record<string, unknown>
    const summary = payload.summary as Record<string, unknown> | undefined
    if (summary) {
      if (!addForm.title && typeof summary.title === 'string') addForm.title = summary.title
      if (!addForm.coverUrl && typeof summary.coverUrl === 'string') addForm.coverUrl = summary.coverUrl
      if (!addForm.creatorName && typeof summary.creatorName === 'string') {
        addForm.creatorName = summary.creatorName
      }
    }
    if (typeof payload.total === 'number') addForm.trackCount = payload.total
    const list = Array.isArray(payload.tracks) ? payload.tracks : []
    previewTracks.value = list.slice(0, 15).map((raw, i) => {
      const t = raw as Record<string, unknown>
      const artists = Array.isArray(t.artists)
        ? t.artists
            .map((a) => String((a as Record<string, unknown>).name ?? ''))
            .filter(Boolean)
            .join(' / ')
        : ''
      return {
        id: String((t.ref as Record<string, unknown> | undefined)?.itemId ?? i),
        title: String(t.title ?? '未知曲目'),
        artist: artists,
        hint: String(t.availabilityHint ?? ''),
      }
    })
  } catch {
    previewTracks.value = []
  } finally {
    previewLoading.value = false
  }
}

async function addFeatured() {
  if (!addForm.providerId || !addForm.playlistId.trim()) {
    Toast.error('请选择音源并填写歌单 ID')
    return
  }
  if (
    addSelectedProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER' &&
    !addForm.serverId.trim()
  ) {
    Toast.error('请选择托管服务器')
    return
  }
  busy.value = true
  try {
    await musicConsoleApi.createConsoleFeaturedPlaylist({
      ...MUSIC_WRITE_HEADER,
      musicFeaturedPlaylistCreateRequest: {
        providerId: addForm.providerId,
        serverId:
          addSelectedProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER'
            ? addForm.serverId.trim()
            : undefined,
        playlistId: addForm.playlistId.trim(),
        title: addForm.title.trim() || addForm.playlistId.trim(),
        description: addForm.description.trim() || undefined,
        coverUrl: addForm.coverUrl.trim() || undefined,
        creatorName: addForm.creatorName.trim() || undefined,
        trackCount: addForm.trackCount > 0 ? addForm.trackCount : undefined,
        published: addForm.published,
        guestDefaultPlayer: addForm.guestDefaultPlayer,
        sortOrder: items.value.length,
      },
    })
    addModalVisible.value = false
    Toast.success('歌单已添加')
    await loadData()
  } catch (e) {
    Toast.error(formatApiError(e, '添加失败'))
  } finally {
    busy.value = false
  }
}

function openEditModal(item: MusicFeaturedPlaylistView) {
  editingItem.value = item
  editForm.title = item.title
  editForm.description = item.description ?? ''
  editForm.published = item.published
  editForm.guestDefaultPlayer = item.guestDefaultPlayer
  editModalVisible.value = true
}

async function saveEdit() {
  if (!editingItem.value) return
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleFeaturedPlaylist({
      ...MUSIC_WRITE_HEADER,
      id: editingItem.value.id,
      musicFeaturedPlaylistUpdateRequest: {
        title: editForm.title.trim() || editingItem.value.playlistId,
        description: editForm.description.trim(),
        published: editForm.published,
        guestDefaultPlayer: editForm.guestDefaultPlayer,
      },
    })
    editModalVisible.value = false
    Toast.success('歌单已更新')
    await loadData()
  } catch (e) {
    Toast.error(formatApiError(e, '更新失败'))
  } finally {
    busy.value = false
  }
}

async function toggleField(
  item: MusicFeaturedPlaylistView,
  field: 'published' | 'guestDefaultPlayer',
) {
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
          ? '已设为默认'
          : '已取消默认',
    )
    await loadData()
  } catch (e) {
    Toast.error(formatApiError(e, '更新失败'))
  } finally {
    busy.value = false
  }
}

async function moveItem(itemId: string, delta: -1 | 1) {
  const index = items.value.findIndex((x) => x.id === itemId)
  const target = index + delta
  if (index < 0 || target < 0 || target >= items.value.length) return
  const next = items.value.slice()
  const [moved] = next.splice(index, 1)
  if (!moved) return
  next.splice(target, 0, moved)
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

function removeItem(item: MusicFeaturedPlaylistView) {
  Dialog.warning({
    title: '删除精选歌单',
    description: `确定移除「${item.title}」吗？`,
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
        Toast.success('歌单已删除')
        await loadData()
      } catch (e) {
        Toast.error(formatApiError(e, '删除失败'))
      } finally {
        busy.value = false
      }
    },
  })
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
    ensurePolling()
    Toast.success(isResume ? '已续跑预检' : '已启动预检')
  } catch (e) {
    Toast.error(formatApiError(e, '预检启动失败'))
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
    Toast.success('已取消预检')
  } catch (e) {
    Toast.error(formatApiError(e, '取消失败'))
  }
}

function openPreflightDetail(item: MusicFeaturedPlaylistView) {
  detailItem.value = item
  detailIssueFilter.value = 'ALL'
  detailJobVisible.value = true
}

function countsOf(item: MusicFeaturedPlaylistView) {
  const j = jobs[item.id]
  if (j) {
    return {
      total: j.total,
      full: j.full,
      trial: j.trial,
      unavailable: j.unavailable,
      pending: j.pending,
      state: j.state,
      verifiedAt: j.updatedAt,
    }
  }
  const s = item.preflight
  if (s) {
    return {
      total: s.totalTracks,
      full: s.fullCount,
      trial: s.trialCount,
      unavailable: s.unavailableCount,
      pending: s.pendingCount,
      state: 'COMPLETED' as const,
      verifiedAt: s.verifiedAt,
    }
  }
  return null
}

function pct(part: number, total: number): string {
  if (total <= 0 || part <= 0) return '0%'
  return `${Math.min(100, (part / total) * 100).toFixed(1)}%`
}

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
}

function ensurePolling() {
  const hasRunning = Object.values(jobs).some((j) => j.state === 'RUNNING')
  if (!hasRunning) {
    stopPolling()
    return
  }
  if (pollTimer !== null) return
  pollTimer = window.setInterval(async () => {
    const running = Object.entries(jobs).filter(([, j]) => j.state === 'RUNNING')
    if (running.length === 0) {
      stopPolling()
      return
    }
    let finishedAny = false
    for (const [fid, j] of running) {
      try {
        const { data } = await musicConsoleApi.getConsolePreflightJob({ jobId: j.jobId })
        jobs[fid] = data
        if (data.state !== 'RUNNING') finishedAny = true
      } catch {
        // 下次轮询重试
      }
    }
    if (finishedAny) {
      try {
        const { data } = await musicConsoleApi.listConsoleFeaturedPlaylists()
        items.value = (data.items ?? []).slice().sort((a, b) => a.sortOrder - b.sortOrder)
      } catch {
        // ignore
      }
    }
  }, 1500)
}

function itemGlobalIndex(id: string): number {
  return items.value.findIndex((x) => x.id === id)
}

onMounted(() => {
  void loadData()
})

onBeforeUnmount(stopPolling)
</script>

<template>
  <VAlert
    v-if="loadError"
    type="error"
    title="加载失败"
    :description="loadError"
    closable
    @close="loadError = ''"
  />

  <VCard :body-class="['!p-0']">
    <template #header>
      <div class="music-head-row">
        <div class="music-head-title">
          <span>精选歌单</span>
          <VTag class="music-num">{{ items.length }}</VTag>
        </div>
        <VSpace>
          <VButton size="sm" :loading="loading" @click="loadData">
            <template #icon><RiRefreshLine /></template>
            刷新
          </VButton>
          <VButton type="secondary" size="sm" @click="openAddModal">
            <template #icon><RiAddCircleLine /></template>
            新增精选歌单
          </VButton>
        </VSpace>
      </div>
    </template>

    <div class="music-toolbar">
      <div class="music-toolbar-group">
        <div class="music-search-box">
          <RiSearchLine class="music-search-icon" aria-hidden="true" />
          <input
            v-model="searchQuery"
            type="search"
            class="music-search-input"
            placeholder="搜索标题、歌单 ID 或创建者…"
            aria-label="搜索精选歌单"
          />
          <button
            v-if="searchQuery"
            type="button"
            class="music-search-clear"
            aria-label="清空搜索"
            @click="searchQuery = ''"
          >
            <RiCloseLine />
          </button>
        </div>

        <VDropdown>
          <VButton size="sm">
            <template #icon><RiFilter3Line /></template>
            {{ providerFilter === 'ALL' ? '全部音源' : (providerOf(providerFilter)?.displayName ?? providerFilter) }}
          </VButton>
          <template #popper>
            <VDropdownItem
              v-close-popper
              :selected="providerFilter === 'ALL'"
              @click="providerFilter = 'ALL'"
            >
              全部音源
            </VDropdownItem>
            <VDropdownItem
              v-for="p in providers"
              :key="p.id"
              v-close-popper
              :selected="providerFilter === p.id"
              @click="providerFilter = p.id"
            >
              {{ p.displayName }}
            </VDropdownItem>
          </template>
        </VDropdown>

        <VDropdown>
          <VButton size="sm">
            {{
              publishFilter === 'ALL'
                ? '全部状态'
                : publishFilter === 'PUBLISHED'
                  ? '已发布'
                  : '草稿'
            }}
          </VButton>
          <template #popper>
            <VDropdownItem
              v-close-popper
              :selected="publishFilter === 'ALL'"
              @click="publishFilter = 'ALL'"
            >
              全部状态
            </VDropdownItem>
            <VDropdownItem
              v-close-popper
              :selected="publishFilter === 'PUBLISHED'"
              @click="publishFilter = 'PUBLISHED'"
            >
              已发布
            </VDropdownItem>
            <VDropdownItem
              v-close-popper
              :selected="publishFilter === 'DRAFT'"
              @click="publishFilter = 'DRAFT'"
            >
              草稿
            </VDropdownItem>
          </template>
        </VDropdown>
      </div>
      <span class="music-soft music-num">显示 {{ filteredItems.length }} / {{ items.length }}</span>
    </div>

    <VLoading v-if="loading && items.length === 0" />

    <VEmpty
      v-else-if="filteredItems.length === 0"
      :title="hasFilter ? '没有匹配的精选歌单' : '尚未添加精选歌单'"
      :message="hasFilter ? '尝试更换关键词或清除筛选。' : '支持粘贴分享链接自动识别并预览曲目。'"
    >
      <template #actions>
        <VButton v-if="hasFilter" size="sm" @click="clearFilters">清除筛选</VButton>
        <VButton v-else size="sm" type="secondary" @click="openAddModal">新增精选歌单</VButton>
      </template>
    </VEmpty>

    <VEntityContainer v-else>
      <VEntity v-for="item in pagedItems" :key="item.id">
        <template #start>
          <VEntityField>
            <template #description>
              <VAvatar
                v-if="item.coverUrl"
                :src="item.coverUrl"
                :alt="item.title"
                size="md"
              />
              <span
                v-else
                class="music-glyph music-glyph--lg"
                :style="{ backgroundColor: providerOf(item.providerId)?.badge.color || '#64748b' }"
              >
                {{ providerOf(item.providerId)?.badge.glyph || '音' }}
              </span>
            </template>
          </VEntityField>
          <VEntityField
            :title="item.title"
            :description="`${providerOf(item.providerId)?.displayName || item.providerId} · ID ${item.playlistId}${item.trackCount > 0 ? ` · ${item.trackCount} 首` : ''}${item.description ? ` · ${item.description}` : ''}`"
          />
        </template>

        <template #end>
          <VEntityField v-if="countsOf(item)">
            <template #description>
              <button
                type="button"
                style="border: 0; background: transparent; padding: 0; color: inherit; cursor: pointer; text-align: left; min-width: 10.5rem"
                title="点击查看预检明细"
                @click="openPreflightDetail(item)"
              >
                <div class="music-soft music-num" style="margin-bottom: 0.25rem">
                  <template v-if="countsOf(item)!.state === 'RUNNING'">
                    预检中 {{ countsOf(item)!.full + countsOf(item)!.trial + countsOf(item)!.unavailable }}/{{ countsOf(item)!.total }}
                  </template>
                  <template v-else-if="countsOf(item)!.state === 'CANCELED'">
                    已暂停 · 完整 {{ countsOf(item)!.full }}/{{ countsOf(item)!.total }}
                  </template>
                  <template v-else>
                    完整 {{ countsOf(item)!.full }} · 试听 {{ countsOf(item)!.trial }} · 不可播 {{ countsOf(item)!.unavailable }}
                  </template>
                </div>
                <div class="music-progress" aria-hidden="true">
                  <span
                    class="music-progress-seg music-progress-seg--ok"
                    :style="{ width: pct(countsOf(item)!.full, countsOf(item)!.total) }"
                  />
                  <span
                    class="music-progress-seg music-progress-seg--warn"
                    :style="{ width: pct(countsOf(item)!.trial, countsOf(item)!.total) }"
                  />
                  <span
                    class="music-progress-seg music-progress-seg--danger"
                    :style="{ width: pct(countsOf(item)!.unavailable, countsOf(item)!.total) }"
                  />
                </div>
              </button>
            </template>
          </VEntityField>

          <VEntityField>
            <template #description>
              <VSpace spacing="xs">
                <VTag v-if="item.guestDefaultPlayer" theme="primary">默认播放器</VTag>
                <VTag v-if="item.usesShowcase" theme="default">展柜</VTag>
                <VStatusDot
                  :state="item.published ? 'success' : 'default'"
                  :text="item.published ? '已发布' : '草稿'"
                />
              </VSpace>
            </template>
          </VEntityField>
        </template>

        <template #dropdownItems>
          <VDropdownItem v-close-popper @click="openEditModal(item)">编辑信息</VDropdownItem>
          <VDropdownItem v-close-popper @click="toggleField(item, 'published')">
            {{ item.published ? '下架' : '发布到前台' }}
          </VDropdownItem>
          <VDropdownItem v-close-popper @click="toggleField(item, 'guestDefaultPlayer')">
            {{ item.guestDefaultPlayer ? '取消默认播放器' : '设为默认播放器' }}
          </VDropdownItem>
          <VDropdownDivider />
          <VDropdownItem
            v-close-popper
            :disabled="busy || itemGlobalIndex(item.id) <= 0"
            @click="moveItem(item.id, -1)"
          >
            上移一位
          </VDropdownItem>
          <VDropdownItem
            v-close-popper
            :disabled="busy || itemGlobalIndex(item.id) >= items.length - 1"
            @click="moveItem(item.id, 1)"
          >
            下移一位
          </VDropdownItem>
          <template v-if="providerOf(item.providerId)?.supportsGuestPreflight">
            <VDropdownDivider />
            <VDropdownItem
              v-if="jobs[item.id]?.state !== 'RUNNING'"
              v-close-popper
              @click="startPreflight(item)"
            >
              {{ jobs[item.id]?.state === 'CANCELED' ? '续跑游客预检' : '启动游客预检' }}
            </VDropdownItem>
            <VDropdownItem
              v-else
              v-close-popper
              @click="cancelPreflight(item.id)"
            >
              取消预检
            </VDropdownItem>
            <VDropdownItem
              v-if="countsOf(item)"
              v-close-popper
              @click="openPreflightDetail(item)"
            >
              查看预检明细
            </VDropdownItem>
          </template>
          <VDropdownDivider />
          <VDropdownItem v-close-popper type="danger" @click="removeItem(item)">
            删除歌单
          </VDropdownItem>
        </template>
      </VEntity>
    </VEntityContainer>

    <template v-if="filteredItems.length > size" #footer>
      <VPagination
        v-model:page="page"
        v-model:size="size"
        :total="filteredItems.length"
        :size-options="[10, 20, 50]"
        show-total
        total-label="共"
        size-label="条/页"
      />
    </template>
  </VCard>

  <!-- 弹窗：新增精选歌单（支持链接自动解析 + 曲目预览） -->
  <VModal v-model:visible="addModalVisible" :width="560" title="新增精选歌单">
    <div class="music-modal-stack">
      <div class="music-list-field" style="margin-bottom: 0">
        <label class="music-list-label" for="music-featured-resolve-input">
          <RiLinkM aria-hidden="true" />
          <span>粘贴分享链接或文案</span>
        </label>
        <div class="music-list-row">
          <input
            id="music-featured-resolve-input"
            v-model="rawLinkInput"
            type="text"
            class="music-list-input"
            placeholder="粘贴歌单分享链接，自动识别音源与元数据"
            @keydown.enter.prevent="resolveInputLink"
          />
          <VButton size="sm" :loading="resolving" @click="resolveInputLink">识别</VButton>
        </div>
        <span v-if="resolveNote" class="music-soft">{{ resolveNote }}</span>
      </div>

      <div v-if="addForm.coverUrl || addForm.title" class="music-preview-card">
        <VAvatar
          v-if="addForm.coverUrl"
          :src="addForm.coverUrl"
          :alt="addForm.title"
          size="md"
        />
        <div class="music-preview-meta">
          <span class="music-preview-title">{{ addForm.title || addForm.playlistId }}</span>
          <span class="music-soft">
            {{ providerOf(addForm.providerId)?.displayName || addForm.providerId }}
            <template v-if="addForm.creatorName"> · {{ addForm.creatorName }}</template>
            <template v-if="addForm.trackCount > 0"> · {{ addForm.trackCount }} 首</template>
          </span>
        </div>
        <VButton
          v-if="addForm.providerId && addForm.playlistId"
          size="xs"
          :loading="previewLoading"
          @click="loadTrackPreview()"
        >
          预览曲目
        </VButton>
      </div>

      <div v-if="previewTracks.length > 0" class="music-preview-tracks">
        <div v-for="(t, i) in previewTracks" :key="t.id" class="music-preview-track-row">
          <span style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
            <span class="music-soft music-num">{{ i + 1 }}.</span>
            {{ t.title }}
            <span v-if="t.artist" class="music-soft"> — {{ t.artist }}</span>
          </span>
          <span class="music-soft" style="flex-shrink: 0">
            {{ t.hint === 'FREE_FULL' ? '完整' : t.hint === 'TRIAL_ONLY' || t.hint === 'VIP_OR_PAID' ? '试听' : t.hint === 'UNAVAILABLE' ? '不可播' : '' }}
          </span>
        </div>
      </div>

      <FormKit
        id="music-add-featured-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="addFeatured"
      >
        <FormKit
          v-model="addForm.providerId"
          type="select"
          name="providerId"
          label="音源"
          :options="providerOptions"
          validation="required"
        />
        <FormKit
          v-if="addSelectedProvider?.serverModel === 'ADMIN_MANAGED_SERVER'"
          v-model="addForm.serverId"
          type="select"
          name="serverId"
          label="托管服务器"
          :options="addServerOptions"
          placeholder="请先在音源管理中注册服务器"
          validation="required"
        />
        <FormKit
          v-model="addForm.playlistId"
          type="text"
          name="playlistId"
          label="歌单 ID"
          placeholder="填写音源原生歌单 ID"
          validation="required"
        />
        <FormKit
          v-model="addForm.title"
          type="text"
          name="title"
          label="展示标题"
          placeholder="留空则使用歌单 ID"
          validation="length:0,120"
        />
        <FormKit
          v-model="addForm.description"
          type="textarea"
          name="description"
          label="简介（可选）"
          validation="length:0,300"
        />
        <FormKit
          v-model="addForm.published"
          type="switch"
          name="published"
          label="立即发布到前台"
        />
        <FormKit
          v-model="addForm.guestDefaultPlayer"
          type="switch"
          name="guestDefaultPlayer"
          label="设为游客默认播放器歌单"
        />
      </FormKit>

      <VAlert
        v-if="addForm.published"
        type="info"
        title="公开试听提醒"
        description="公开发布的歌单仅以纯游客或只读展柜身份提供试听，请确保内容合规；建议使用预检确认游客可播率。"
        :closable="false"
      />
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-add-featured-form')">
          添加
        </VButton>
        <VButton @click="addModalVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 弹窗：编辑精选歌单 -->
  <VModal v-model:visible="editModalVisible" :width="480" title="编辑精选歌单">
    <div v-if="editingItem" class="music-modal-stack">
      <FormKit
        id="music-edit-featured-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="saveEdit"
      >
        <FormKit
          v-model="editForm.title"
          type="text"
          name="title"
          label="展示标题"
          validation="required|length:1,120"
        />
        <FormKit
          v-model="editForm.description"
          type="textarea"
          name="description"
          label="简介"
          validation="length:0,300"
        />
        <FormKit v-model="editForm.published" type="switch" name="published" label="发布到前台" />
        <FormKit
          v-model="editForm.guestDefaultPlayer"
          type="switch"
          name="guestDefaultPlayer"
          label="设为游客默认播放器歌单"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-edit-featured-form')">
          保存
        </VButton>
        <VButton @click="editModalVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 弹窗：L3 预检明细 -->
  <VModal
    v-model:visible="detailJobVisible"
    :width="560"
    :title="detailItem ? `游客预检明细 · ${detailItem.title}` : '游客预检明细'"
  >
    <div v-if="detailItem && countsOf(detailItem)" class="music-modal-stack">
      <VDescription>
        <VDescriptionItem label="状态">
          <span>{{ formatJobState(countsOf(detailItem)!.state) }}</span>
        </VDescriptionItem>
        <VDescriptionItem label="核验时间">
          <span>{{ formatDateTime(countsOf(detailItem)!.verifiedAt) }}</span>
        </VDescriptionItem>
        <VDescriptionItem label="结果统计">
          <VSpace spacing="xs" class="music-num">
            <VTag theme="default">总计 {{ countsOf(detailItem)!.total }}</VTag>
            <VTag theme="primary">完整 {{ countsOf(detailItem)!.full }}</VTag>
            <VTag theme="secondary">试听 {{ countsOf(detailItem)!.trial }}</VTag>
            <VTag theme="danger">不可播 {{ countsOf(detailItem)!.unavailable }}</VTag>
            <VTag v-if="countsOf(detailItem)!.pending > 0">待查 {{ countsOf(detailItem)!.pending }}</VTag>
          </VSpace>
        </VDescriptionItem>
      </VDescription>

      <div class="music-progress" aria-hidden="true">
        <span
          class="music-progress-seg music-progress-seg--ok"
          :style="{ width: pct(countsOf(detailItem)!.full, countsOf(detailItem)!.total) }"
        />
        <span
          class="music-progress-seg music-progress-seg--warn"
          :style="{ width: pct(countsOf(detailItem)!.trial, countsOf(detailItem)!.total) }"
        />
        <span
          class="music-progress-seg music-progress-seg--danger"
          :style="{ width: pct(countsOf(detailItem)!.unavailable, countsOf(detailItem)!.total) }"
        />
      </div>

      <template v-if="detailJob">
        <div class="music-toolbar-group" style="justify-content: space-between">
          <span class="music-muted">非完整可播曲目（最多展示 200 条）</span>
          <VDropdown>
            <VButton size="xs">
              {{ detailIssueFilter === 'ALL' ? '全部类型' : formatIssueStatus(detailIssueFilter) }}
            </VButton>
            <template #popper>
              <VDropdownItem v-close-popper @click="detailIssueFilter = 'ALL'">全部类型</VDropdownItem>
              <VDropdownItem v-close-popper @click="detailIssueFilter = 'TRIAL'">仅试听</VDropdownItem>
              <VDropdownItem v-close-popper @click="detailIssueFilter = 'UNAVAILABLE'">不可播</VDropdownItem>
              <VDropdownItem v-close-popper @click="detailIssueFilter = 'PENDING'">待查</VDropdownItem>
            </template>
          </VDropdown>
        </div>

        <VEmpty
          v-if="filteredIssues.length === 0"
          title="无受限曲目"
          message="当前筛选下没有仅试听或不可播曲目。"
        />
        <div v-else class="music-preview-tracks" style="max-height: 16rem">
          <div v-for="iss in filteredIssues" :key="iss.itemId" class="music-preview-track-row">
            <span style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap">
              {{ iss.title }}
              <span v-if="iss.artist" class="music-soft"> — {{ iss.artist }}</span>
            </span>
            <VTag :theme="iss.status === 'UNAVAILABLE' ? 'danger' : iss.status === 'TRIAL' ? 'secondary' : 'default'">
              {{ formatIssueStatus(iss.status) }}
            </VTag>
          </div>
        </div>
      </template>
      <p v-else class="music-soft" style="margin: 0">
        重启后仅保留统计摘要；重新运行预检可查看逐曲明细。
      </p>
    </div>
    <template #footer>
      <VSpace>
        <VButton
          v-if="detailItem && jobs[detailItem.id]?.state === 'RUNNING'"
          type="danger"
          size="sm"
          @click="cancelPreflight(detailItem.id)"
        >
          取消预检
        </VButton>
        <VButton
          v-else-if="detailItem && providerOf(detailItem.providerId)?.supportsGuestPreflight"
          type="secondary"
          size="sm"
          :loading="busy"
          @click="startPreflight(detailItem)"
        >
          {{ jobs[detailItem.id]?.state === 'CANCELED' ? '续跑预检' : '重新预检' }}
        </VButton>
        <VButton size="sm" @click="detailJobVisible = false">关闭</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
