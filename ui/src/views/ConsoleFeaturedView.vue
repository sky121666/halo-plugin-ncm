<script setup lang="ts">
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import {
  musicApi,
  type FeaturedPlaylistItem,
  type PreflightJobStatus,
  type ProviderDescriptor,
} from '@/api/musicClient'

const providers = ref<ProviderDescriptor[]>([])
const items = ref<FeaturedPlaylistItem[]>([])
const jobs = reactive<Record<string, PreflightJobStatus>>({})
const busy = ref(false)
const notice = ref('')
const error = ref('')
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

function providerOf(id: string): ProviderDescriptor | undefined {
  return providers.value.find(p => p.id === id)
}

async function loadData() {
  error.value = ''
  try {
    const [ps, list] = await Promise.all([musicApi.listProviders(), musicApi.listFeatured()])
    providers.value = ps.sort((a, b) => a.order - b.order)
    items.value = list.sort((a, b) => a.sortOrder - b.sortOrder)
    if (!form.providerId && providers.value.length > 0) {
      form.providerId = providers.value[0]!.id
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载精选歌单失败'
  }
}

async function addFeatured() {
  if (!form.providerId || !form.playlistId.trim()) {
    error.value = '请选择音源并填写歌单 ID'
    return
  }
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await musicApi.createFeatured({
      providerId: form.providerId,
      serverId: form.serverId.trim() || null,
      playlistId: form.playlistId.trim(),
      title: form.title.trim() || form.playlistId.trim(),
      description: form.description.trim(),
      published: form.published,
      guestDefaultPlayer: form.guestDefaultPlayer,
      sortOrder: items.value.length,
    })
    form.playlistId = ''
    form.title = ''
    form.description = ''
    form.guestDefaultPlayer = false
    notice.value = '已添加到站点精选歌单'
    await loadData()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '添加失败'
  } finally {
    busy.value = false
  }
}

async function toggleField(item: FeaturedPlaylistItem, key: 'published' | 'guestDefaultPlayer') {
  busy.value = true; error.value = ''
  try {
    await musicApi.updateFeatured(item.id, { [key]: !item[key] })
    await loadData()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '更新失败'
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
  busy.value = true; error.value = ''
  try {
    await musicApi.reorderFeatured(next.map(x => x.id))
    items.value = next
    notice.value = '排序已保存'
  } catch (e) {
    error.value = e instanceof Error ? e.message : '保存排序失败'
  } finally {
    busy.value = false
  }
}

async function removeItem(item: FeaturedPlaylistItem) {
  if (!window.confirm(`确定删除精选歌单「${item.title}」？`)) return
  busy.value = true; error.value = ''
  try {
    await musicApi.deleteFeatured(item.id)
    delete jobs[item.id]
    await loadData()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '删除失败'
  } finally {
    busy.value = false
  }
}

async function startPreflight(item: FeaturedPlaylistItem) {
  busy.value = true; error.value = ''; notice.value = ''
  try {
    const status = await musicApi.startPreflight(item.id)
    jobs[item.id] = status
    ensurePolling()
    notice.value = `已启动「${item.title}」的纯游客可播率预检任务`
  } catch (e) {
    error.value = e instanceof Error ? e.message : '启动预检失败'
  } finally {
    busy.value = false
  }
}

async function cancelPreflight(itemId: string) {
  const job = jobs[itemId]
  if (!job) return
  try {
    jobs[itemId] = await musicApi.cancelPreflight(job.jobId)
  } catch (e) {
    error.value = e instanceof Error ? e.message : '取消预检失败'
  }
}

function ensurePolling() {
  if (pollTimer !== null) return
  pollTimer = window.setInterval(async () => {
    const running = Object.entries(jobs).filter(([, j]) => j.state === 'RUNNING')
    if (running.length === 0) {
      if (pollTimer !== null) { window.clearInterval(pollTimer); pollTimer = null }
      return
    }
    for (const [fid, j] of running) {
      try {
        jobs[fid] = await musicApi.getPreflight(j.jobId)
      } catch {
        // stop silently on gone job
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
  <div style="display: flex; flex-direction: column; gap: 16px">
    <div v-if="error" class="hm-alert hm-alert-err">{{ error }}</div>
    <div v-if="notice" class="hm-alert hm-alert-ok">{{ notice }}</div>

    <section class="hm-card">
      <h3 class="hm-card-title">新增多源精选歌单</h3>
      <div class="hm-grid">
        <label class="hm-field">
          <span>音源</span>
          <select v-model="form.providerId">
            <option v-for="p in providers" :key="p.id" :value="p.id">
              {{ p.displayName }} ({{ p.id }})
            </option>
          </select>
        </label>
        <label v-if="providerOf(form.providerId)?.serverModel === 'ADMIN_MANAGED_SERVER'" class="hm-field">
          <span>serverId（NAS 必填）</span>
          <input v-model="form.serverId" type="text" placeholder="UUIDv4" />
        </label>
        <label class="hm-field">
          <span>歌单原生 ID</span>
          <input v-model="form.playlistId" type="text" placeholder="如 24381616" />
        </label>
        <label class="hm-field">
          <span>展示标题</span>
          <input v-model="form.title" type="text" placeholder="留空则默认使用歌单 ID" />
        </label>
      </div>
      <div class="hm-row">
        <label class="hm-row" style="font-size: 13px">
          <input v-model="form.published" type="checkbox" /> 立即发布
        </label>
        <label class="hm-row" style="font-size: 13px">
          <input v-model="form.guestDefaultPlayer" type="checkbox" /> 设为游客默认播放器歌单
        </label>
        <button type="button" class="hm-btn hm-btn-primary" :disabled="busy" @click="addFeatured">添加歌单</button>
      </div>
    </section>

    <section class="hm-card">
      <h3 class="hm-card-title">已配置精选歌单（{{ items.length }}）</h3>
      <table v-if="items.length > 0" class="hm-table">
        <thead>
          <tr>
            <th>顺序</th>
            <th>音源</th>
            <th>标题 / ID</th>
            <th>状态</th>
            <th>游客可播率预检（纯游客身份）</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(item, idx) in items" :key="item.id">
            <td class="hm-row">
              <button type="button" class="hm-btn" :disabled="busy || idx === 0" @click="moveItem(idx, -1)">↑</button>
              <button type="button" class="hm-btn" :disabled="busy || idx === items.length - 1" @click="moveItem(idx, 1)">↓</button>
            </td>
            <td>
              <span class="hm-tag">{{ providerOf(item.providerId)?.displayName || item.providerId }}</span>
              <span v-if="item.usesShowcase" class="hm-tag hm-tag-warn" style="margin-left: 4px">Showcase</span>
            </td>
            <td>
              <div><strong>{{ item.title }}</strong></div>
              <div class="hm-muted">ID: {{ item.playlistId }}</div>
            </td>
            <td>
              <button type="button" class="hm-btn" :disabled="busy" @click="toggleField(item, 'published')">
                {{ item.published ? '已发布' : '草稿' }}
              </button>
              <button
                type="button"
                class="hm-btn"
                style="margin-left: 4px"
                :disabled="busy"
                @click="toggleField(item, 'guestDefaultPlayer')"
              >
                {{ item.guestDefaultPlayer ? '★ 默认' : '设为默认' }}
              </button>
            </td>
            <td>
              <template v-if="jobs[item.id]">
                <div class="hm-row">
                  <span class="hm-tag hm-tag-ok">完整 {{ jobs[item.id]!.full }}</span>
                  <span class="hm-tag hm-tag-warn">试听 {{ jobs[item.id]!.trial }}</span>
                  <span class="hm-tag hm-tag-err">不可播 {{ jobs[item.id]!.unavailable }}</span>
                  <span class="hm-tag">待查 {{ jobs[item.id]!.pending }}</span>
                </div>
                <div class="hm-muted">{{ jobs[item.id]!.state }}</div>
              </template>
              <template v-else-if="item.lastPreflight">
                <div class="hm-row">
                  <span class="hm-tag hm-tag-ok">完整 {{ item.lastPreflight.fullCount }}</span>
                  <span class="hm-tag hm-tag-warn">试听 {{ item.lastPreflight.trialCount }}</span>
                  <span class="hm-tag hm-tag-err">不可播 {{ item.lastPreflight.unavailableCount }}</span>
                  <span class="hm-tag">待查 {{ item.lastPreflight.pendingCount }}</span>
                </div>
              </template>
              <span v-else class="hm-muted">未预检</span>
            </td>
            <td class="hm-row">
              <button
                v-if="providerOf(item.providerId)?.supportsGuestPreflight && jobs[item.id]?.state !== 'RUNNING'"
                type="button"
                class="hm-btn"
                :disabled="busy"
                @click="startPreflight(item)"
              >
                预检
              </button>
              <button
                v-if="jobs[item.id]?.state === 'RUNNING'"
                type="button"
                class="hm-btn"
                @click="cancelPreflight(item.id)"
              >
                取消预检
              </button>
              <button type="button" class="hm-btn hm-btn-danger" :disabled="busy" @click="removeItem(item)">删除</button>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else class="hm-muted">暂无精选歌单。</div>
    </section>
  </div>
</template>
