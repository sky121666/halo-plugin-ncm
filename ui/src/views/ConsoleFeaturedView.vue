<script setup lang="ts">
import { submitForm } from '@formkit/core'
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEntity,
  VEntityContainer,
  VEntityField,
  VLoading,
  VModal,
  VSpace,
  VStatusDot,
  VTag,
} from '@halo-dev/components'
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import RiAddCircleLine from '~icons/ri/add-circle-line'
import RiArrowDownLine from '~icons/ri/arrow-down-line'
import RiArrowUpLine from '~icons/ri/arrow-up-line'
import RiPlayList2Line from '~icons/ri/play-list-2-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicPublicApi,
  type MusicFeaturedPlaylistView,
  type MusicPreflightJobView,
  type MusicProviderView,
} from '@/api'
import { formatJobState } from './musicLabels'

const providers = ref<MusicProviderView[]>([])
const items = ref<MusicFeaturedPlaylistView[]>([])
const jobs = reactive<Record<string, MusicPreflightJobView>>({})
const loading = ref(false)
const busy = ref(false)
const loadError = ref('')
const addModalVisible = ref(false)
let pollTimer: number | null = null

const form = reactive({
  providerId: '',
  serverId: '',
  playlistId: '',
  title: '',
  description: '',
  published: true,
  guestDefaultPlayer: false,
})

const providerOptions = computed(() =>
  providers.value.map((p) => ({ value: p.id, label: p.displayName })),
)

function badgeStyle(providerId: string) {
  const color = providerOf(providerId)?.badge?.color || '#4b5563'
  return { '--music-badge-color': color }
}

function badgeGlyph(providerId: string): string {
  const p = providerOf(providerId)
  return p?.badge?.glyph || (p?.displayName || providerId).slice(0, 1)
}

function providerOf(id: string): MusicProviderView | undefined {
  return providers.value.find((p) => p.id === id)
}

async function loadData() {
  loading.value = true
  loadError.value = ''
  try {
    const [provRes, listRes] = await Promise.all([
      musicPublicApi.listMusicProviders(),
      musicConsoleApi.listConsoleFeaturedPlaylists(),
    ])
    providers.value = [...(provRes.data.items ?? [])].sort((a, b) => a.order - b.order)
    items.value = [...(listRes.data.items ?? [])].sort((a, b) => a.sortOrder - b.sortOrder)
    if (!form.providerId && providers.value.length > 0) {
      form.providerId = providers.value[0]!.id
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载精选歌单失败')
  } finally {
    loading.value = false
  }
}

function openAddModal() {
  if (!form.providerId && providers.value.length > 0) {
    form.providerId = providers.value[0]!.id
  }
  form.serverId = ''
  form.playlistId = ''
  form.title = ''
  form.description = ''
  form.published = true
  form.guestDefaultPlayer = false
  addModalVisible.value = true
}

async function addFeatured() {
  if (!form.providerId || !form.playlistId.trim()) {
    Toast.error('请选择音源并填写歌单 ID')
    return
  }
  busy.value = true
  try {
    await musicConsoleApi.createConsoleFeaturedPlaylist({
      ...MUSIC_WRITE_HEADER,
      musicFeaturedPlaylistCreateRequest: {
        providerId: form.providerId,
        serverId: form.serverId.trim() || undefined,
        playlistId: form.playlistId.trim(),
        title: form.title.trim() || form.playlistId.trim(),
        description: form.description.trim() || undefined,
        published: form.published,
        guestDefaultPlayer: form.guestDefaultPlayer,
        sortOrder: items.value.length,
      },
    })
    addModalVisible.value = false
    Toast.success('已添加到站点精选歌单')
    await loadData()
  } catch (e) {
    Toast.error(formatApiError(e, '添加精选歌单失败'))
  } finally {
    busy.value = false
  }
}

async function toggleField(
  item: MusicFeaturedPlaylistView,
  key: 'published' | 'guestDefaultPlayer',
) {
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleFeaturedPlaylist({
      ...MUSIC_WRITE_HEADER,
      id: item.id,
      musicFeaturedPlaylistUpdateRequest: {
        [key]: !item[key],
      },
    })
    Toast.success(
      key === 'published'
        ? item.published
          ? '已下架为草稿'
          : '已发布到前台'
        : item.guestDefaultPlayer
          ? '已取消游客默认歌单'
          : '已设为游客默认歌单',
    )
    await loadData()
  } catch (e) {
    Toast.error(formatApiError(e, '更新精选歌单失败'))
  } finally {
    busy.value = false
  }
}

async function moveItem(index: number, delta: -1 | 1) {
  const target = index + delta
  if (target < 0 || target >= items.value.length) return
  const next = items.value.slice()
  const [moved] = next.splice(index, 1)
  next.splice(target, 0, moved!)
  busy.value = true
  try {
    await musicConsoleApi.reorderConsoleFeaturedPlaylists({
      ...MUSIC_WRITE_HEADER,
      musicFeaturedReorderRequest: {
        ids: next.map((x) => x.id),
      },
    })
    items.value = next
    Toast.success('排序已保存')
  } catch (e) {
    Toast.error(formatApiError(e, '保存排序失败'))
  } finally {
    busy.value = false
  }
}

function removeItem(item: MusicFeaturedPlaylistView) {
  Dialog.warning({
    title: '删除精选歌单',
    description: item.usesShowcase
      ? `确定删除「${item.title}」？关联的 Showcase 子资源访问白名单将立即失效。`
      : `确定删除「${item.title}」？`,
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
        Toast.success('已删除精选歌单')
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
  busy.value = true
  try {
    const { data } = await musicConsoleApi.startConsoleFeaturedPreflight({
      ...MUSIC_WRITE_HEADER,
      id: item.id,
    })
    jobs[item.id] = data
    ensurePolling()
    Toast.success(`已启动「${item.title}」纯游客可播率预检`)
  } catch (e) {
    Toast.error(formatApiError(e, '启动预检失败'))
  } finally {
    busy.value = false
  }
}

async function cancelPreflight(itemId: string) {
  const job = jobs[itemId]
  if (!job) return
  try {
    const { data } = await musicConsoleApi.cancelConsolePreflightJob({
      ...MUSIC_WRITE_HEADER,
      jobId: job.jobId,
    })
    if (data.canceled) {
      jobs[itemId] = { ...job, state: 'CANCELED' }
      Toast.info('已取消预检任务')
    }
  } catch (e) {
    Toast.error(formatApiError(e, '取消预检失败'))
  }
}

function ensurePolling() {
  if (pollTimer !== null) return
  pollTimer = window.setInterval(async () => {
    const running = Object.entries(jobs).filter(([, j]) => j.state === 'RUNNING')
    if (running.length === 0) {
      if (pollTimer !== null) {
        window.clearInterval(pollTimer)
        pollTimer = null
      }
      return
    }
    for (const [fid, j] of running) {
      try {
        const { data } = await musicConsoleApi.getConsolePreflightJob({ jobId: j.jobId })
        jobs[fid] = data
        if (data.state === 'COMPLETED') {
          await loadData()
        }
      } catch {
        // stop quietly on expired job
      }
    }
  }, 2000)
}

onMounted(() => {
  void loadData()
})

onBeforeUnmount(() => {
  if (pollTimer !== null) window.clearInterval(pollTimer)
})
</script>

<template>
  <VCard :body-class="['!p-0']">
    <template #header>
      <div class="music-card-header">
        <div class="music-card-header-main">
          <h3 class="music-card-title">精选歌单</h3>
          <span class="music-card-count">{{ items.length }}</span>
        </div>
        <VSpace spacing="xs">
          <VButton size="sm" :loading="loading" @click="loadData">
            <template #icon><RiRefreshLine /></template>
            刷新
          </VButton>
          <VButton type="secondary" size="sm" @click="openAddModal">
            <template #icon><RiAddCircleLine /></template>
            新增歌单
          </VButton>
        </VSpace>
      </div>
    </template>

    <div v-if="loadError" class="music-card-pad">
      <VAlert type="error" :title="loadError" :closable="false">
        <template #actions>
          <VButton size="sm" @click="loadData">重试</VButton>
        </template>
      </VAlert>
    </div>

    <VLoading v-else-if="loading && items.length === 0" />

    <div v-else-if="items.length === 0" class="music-empty-compact">
      <RiPlayList2Line class="music-empty-compact__icon" aria-hidden="true" />
      <p class="music-empty-compact__title">暂无精选歌单</p>
      <div class="music-empty-compact__action">
        <VButton size="sm" type="secondary" @click="openAddModal">新增歌单</VButton>
      </div>
    </div>

    <VEntityContainer v-else>
      <VEntity v-for="(item, idx) in items" :key="item.id">
        <template #start>
          <VEntityField>
            <template #description>
              <span
                class="music-badge"
                :style="badgeStyle(item.providerId)"
                :title="providerOf(item.providerId)?.displayName || item.providerId"
                aria-hidden="true"
              >
                {{ badgeGlyph(item.providerId) }}
              </span>
            </template>
          </VEntityField>
          <VEntityField
            :title="item.title"
            :description="`${providerOf(item.providerId)?.displayName || item.providerId} · ${item.playlistId}`"
          >
            <template #extra>
              <VTag v-if="item.guestDefaultPlayer" theme="secondary" rounded>游客默认</VTag>
              <VTag v-else-if="item.usesShowcase" theme="default" rounded>展柜</VTag>
            </template>
          </VEntityField>
        </template>

        <template #end>
          <VEntityField>
            <template #description>
              <VStatusDot
                :state="item.published ? 'success' : 'default'"
                :text="item.published ? '已发布' : '草稿'"
              />
            </template>
          </VEntityField>

          <VEntityField>
            <template #description>
              <span v-if="jobs[item.id]" class="music-preflight-line">
                <span class="music-preflight-ok">{{ jobs[item.id]!.full }} 完整</span>
                <span>{{ jobs[item.id]!.trial }} 试听</span>
                <span v-if="jobs[item.id]!.unavailable > 0" class="music-preflight-bad">
                  {{ jobs[item.id]!.unavailable }} 不可播
                </span>
                <span class="music-muted">{{ formatJobState(jobs[item.id]!.state) }}</span>
              </span>
              <span v-else-if="item.preflight" class="music-preflight-line">
                <span class="music-preflight-ok">{{ item.preflight.fullCount }} 完整</span>
                <span>{{ item.preflight.trialCount }} 试听</span>
                <span v-if="item.preflight.unavailableCount > 0" class="music-preflight-bad">
                  {{ item.preflight.unavailableCount }} 不可播
                </span>
              </span>
              <span v-else class="music-muted">未预检</span>
            </template>
          </VEntityField>

          <VEntityField>
            <template #description>
              <VSpace spacing="xs">
                <VButton
                  size="xs"
                  :disabled="busy || idx === 0"
                  title="上移"
                  aria-label="上移"
                  @click="moveItem(idx, -1)"
                >
                  <template #icon><RiArrowUpLine /></template>
                </VButton>
                <VButton
                  size="xs"
                  :disabled="busy || idx === items.length - 1"
                  title="下移"
                  aria-label="下移"
                  @click="moveItem(idx, 1)"
                >
                  <template #icon><RiArrowDownLine /></template>
                </VButton>
                <VButton size="xs" :disabled="busy" @click="toggleField(item, 'published')">
                  {{ item.published ? '下架' : '发布' }}
                </VButton>
                <VButton
                  size="xs"
                  :disabled="busy"
                  @click="toggleField(item, 'guestDefaultPlayer')"
                >
                  {{ item.guestDefaultPlayer ? '取消默认' : '设为默认' }}
                </VButton>
                <VButton
                  v-if="
                    providerOf(item.providerId)?.supportsGuestPreflight &&
                    jobs[item.id]?.state !== 'RUNNING'
                  "
                  size="xs"
                  :disabled="busy"
                  @click="startPreflight(item)"
                >
                  预检
                </VButton>
                <VButton
                  v-if="jobs[item.id]?.state === 'RUNNING'"
                  size="xs"
                  @click="cancelPreflight(item.id)"
                >
                  取消预检
                </VButton>
                <VButton size="xs" type="danger" :disabled="busy" @click="removeItem(item)">
                  删除
                </VButton>
              </VSpace>
            </template>
          </VEntityField>
        </template>
      </VEntity>
    </VEntityContainer>
  </VCard>

  <VModal v-model:visible="addModalVisible" :width="500" title="新增精选歌单">
    <div class="music-modal-body">
      <FormKit
        id="music-add-featured-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="addFeatured"
      >
        <FormKit
          v-model="form.providerId"
          type="select"
          name="providerId"
          label="音源"
          :options="providerOptions"
          validation="required"
        />
        <FormKit
          v-if="providerOf(form.providerId)?.serverModel === 'ADMIN_MANAGED_SERVER'"
          v-model="form.serverId"
          type="text"
          name="serverId"
          label="托管服务器 ID"
          placeholder="填写已注册服务器的 UUID"
          validation="required"
        />
        <FormKit
          v-model="form.playlistId"
          type="text"
          name="playlistId"
          label="歌单 ID"
          placeholder="如 24381616"
          validation="required"
        />
        <FormKit
          v-model="form.title"
          type="text"
          name="title"
          label="展示标题"
          placeholder="留空则默认使用歌单 ID"
        />
        <FormKit
          v-model="form.description"
          type="textarea"
          name="description"
          label="简介（可选）"
        />
        <FormKit v-model="form.published" type="checkbox" name="published" label="立即发布到前台" />
        <FormKit
          v-model="form.guestDefaultPlayer"
          type="checkbox"
          name="guestDefaultPlayer"
          label="设为游客默认播放器歌单"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-add-featured-form')">
          添加
        </VButton>
        <VButton :disabled="busy" @click="addModalVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
