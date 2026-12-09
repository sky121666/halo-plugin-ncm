<script setup lang="ts">
import '@/views/consoleLayout.css'
import { submitForm } from '@formkit/core'
import { Toast, VAvatar, VButton, VEmpty, VSpace, VTabbar, VTag } from '@halo-dev/components'
import { NodeViewWrapper, type NodeViewProps } from '@halo-dev/richtext-editor'
import { computed, onMounted, reactive, ref, useId, watch } from 'vue'
import RiLinkM from '~icons/ri/link-m'
import RiMusic2Line from '~icons/ri/music-2-line'
import RiSearchLine from '~icons/ri/search-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicFrontstageApi,
  musicPublicApi,
  musicUcApi,
  type MusicProviderView,
  type MusicUcNasServerView,
} from '@/api'
import {
  buildSharePath,
  decodeResourceRef,
  encodeResourceRef,
  type ResourceKind,
} from '@/api/resourceRef'
import { formatResourceKind } from '@/views/musicLabels'

interface SearchHit {
  kind: ResourceKind
  itemId: string
  title: string
  subtitle: string
  coverUrl: string
  providerId: string
  serverId: string | null
}

const props = defineProps<NodeViewProps>()
const formId = `music-card-form-${useId()}`

const providers = ref<MusicProviderView[]>([])
const serverCache = reactive<Record<string, MusicUcNasServerView[]>>({})
const editing = ref(!props.node.attrs.encodedRef && !props.node.attrs.legacyId)
const mode = ref<'link' | 'search' | 'manual'>('link')

// 链接识别
const linkInput = ref('')
const resolving = ref(false)
const resolveHint = ref('')

// 搜索选歌
const searchProvider = ref('')
const searchScope = ref<ResourceKind>('TRACK')
const searchKeyword = ref('')
const searching = ref(false)
const searchHits = ref<SearchHit[]>([])
const searchDone = ref(false)

// 卡片表单（严禁硬编码默认 providerId）
const form = reactive<{
  provider: string
  serverId: string
  kind: ResourceKind
  itemId: string
  title: string
  subtitle: string
  coverUrl: string
}>({
  provider: String(props.node.attrs.provider || ''),
  serverId: String(props.node.attrs.serverId || ''),
  kind: (props.node.attrs.kind as ResourceKind) || 'TRACK',
  itemId: String(props.node.attrs.itemId || ''),
  title: String(props.node.attrs.title || ''),
  subtitle: String(props.node.attrs.subtitle || ''),
  coverUrl: String(props.node.attrs.coverUrl || ''),
})

const modeTabs = [
  { id: 'link', label: '粘贴链接' },
  { id: 'search', label: '搜索选歌' },
  { id: 'manual', label: '手动填写' },
]

const kindOptions = [
  { value: 'TRACK', label: '单曲' },
  { value: 'PLAYLIST', label: '歌单' },
  { value: 'ALBUM', label: '专辑' },
]

const enabledProviders = computed(() => providers.value.filter((p) => p.enabled))
const providerOptions = computed(() =>
  providers.value.map((p) => ({
    value: p.id,
    label: p.enabled ? p.displayName : `${p.displayName}（已停用）`,
  })),
)
const searchableProviders = computed(() =>
  enabledProviders.value.filter(
    (p) =>
      p.capabilities.includes('SEARCH') &&
      (p.effective.canPublicRead || p.effective.bound),
  ),
)

const selectedProviderObj = computed(() =>
  providers.value.find((p) => p.id === (form.provider || props.node.attrs.provider)),
)
const needsServerId = computed(
  () => selectedProviderObj.value?.serverModel === 'ADMIN_MANAGED_SERVER',
)
const serverOptions = computed(() =>
  (serverCache[form.provider] ?? []).map((s) => ({
    value: s.serverId,
    label: s.hostHint && s.hostHint !== s.displayName ? `${s.displayName} (${s.hostHint})` : s.displayName,
  })),
)

const displayTitle = computed(
  () =>
    String(props.node.attrs.title || form.title || '').trim() ||
    (props.node.attrs.itemId ? `${formatResourceKind(props.node.attrs.kind)} ${props.node.attrs.itemId}` : '音乐卡片'),
)
const displaySubtitle = computed(() => String(props.node.attrs.subtitle || form.subtitle || '').trim())
const displayCover = computed(() => String(props.node.attrs.coverUrl || form.coverUrl || '').trim())
const displayProvider = computed(() => {
  const pid = String(props.node.attrs.provider || form.provider || '')
  return providers.value.find((p) => p.id === pid)
})

async function ensureUcServers(providerId: string) {
  if (!providerId || serverCache[providerId]) return
  const target = providers.value.find((p) => p.id === providerId)
  if (!target || target.serverModel !== 'ADMIN_MANAGED_SERVER') return
  try {
    const { data } = await musicUcApi.listUcAvailableServers({ p: providerId })
    serverCache[providerId] = data.items ?? []
    const firstSrv = serverCache[providerId]?.[0]
    if (!form.serverId && firstSrv) {
      form.serverId = firstSrv.serverId
    }
  } catch {
    serverCache[providerId] = []
  }
}

async function hydrateExistingCard() {
  const encoded = String(props.node.attrs.encodedRef || '')
  if (encoded) {
    try {
      const parsed = decodeResourceRef(encoded)
      form.provider = parsed.provider
      form.serverId = parsed.serverId ?? ''
      form.kind = parsed.kind
      form.itemId = parsed.itemId
    } catch {
      // ignore invalid encodedRef
    }
  }
  if (encoded && (!props.node.attrs.coverUrl || !props.node.attrs.title)) {
    try {
      const { data } = await musicFrontstageApi.frontstageCard({ ref: encoded })
      const card = data as unknown as Record<string, unknown>
      if (typeof card.title === 'string' && card.title && !form.title) form.title = card.title
      if (typeof card.subtitle === 'string' && card.subtitle && !form.subtitle) form.subtitle = card.subtitle
      if (typeof card.coverUrl === 'string' && card.coverUrl && !form.coverUrl) form.coverUrl = card.coverUrl
    } catch {
      // ignore offline preview error
    }
  }
}

async function loadProviders() {
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = (data.items ?? []).slice().sort((a, b) => a.order - b.order)
    const fallback = enabledProviders.value[0] ?? providers.value[0]
    if (!form.provider && fallback) {
      form.provider = fallback.id
    }
    if (!searchProvider.value) {
      searchProvider.value = (searchableProviders.value[0] ?? fallback)?.id ?? ''
    }
    if (form.provider) {
      await ensureUcServers(form.provider)
    }
  } catch {
    // 保持空列表，允许手动重试
  }
}

async function resolveLink() {
  const raw = linkInput.value.trim()
  if (!raw) {
    Toast.error('请先粘贴分享链接或 ID')
    return
  }
  resolving.value = true
  resolveHint.value = ''
  try {
    const { data } = await musicPublicApi.resolveMusicLink({
      ...MUSIC_WRITE_HEADER,
      musicResolveLinkRequest: {
        text: raw,
        providerId: form.provider || undefined,
        serverId: form.serverId || undefined,
        preferredKind: form.kind,
      },
    })
    if (!data.matched || !data.providerId || !data.itemId) {
      resolveHint.value = data.message || '未识别出有效链接，可切换「搜索选歌」或「手动填写」'
      return
    }
    form.provider = data.providerId
    form.kind = ((data.kind as ResourceKind) || 'TRACK')
    form.itemId = data.itemId
    form.serverId = data.serverId ?? ''
    if (data.title) form.title = data.title
    if (data.subtitle) form.subtitle = data.subtitle
    if (data.coverUrl) form.coverUrl = data.coverUrl
    resolveHint.value = data.message || '识别成功，点击「确认插入」完成'
    if (form.provider) await ensureUcServers(form.provider)
  } catch (e) {
    resolveHint.value = formatApiError(e, '识别失败')
  } finally {
    resolving.value = false
  }
}

async function runSearch() {
  const q = searchKeyword.value.trim()
  if (!searchProvider.value || !q) return
  searching.value = true
  searchDone.value = false
  try {
    const { data } = await musicFrontstageApi.frontstageSearch({
      provider: searchProvider.value,
      q,
      scope: searchScope.value,
      offset: 0,
      limit: 12,
    })
    const payload = data as unknown as Record<string, unknown>
    const key =
      searchScope.value === 'PLAYLIST'
        ? 'playlists'
        : searchScope.value === 'ALBUM'
          ? 'albums'
          : 'tracks'
    const rawList = Array.isArray(payload[key]) ? payload[key] : []
    searchHits.value = rawList.slice(0, 12).map((row) => {
      const r = row as Record<string, unknown>
      const refObj = (r.ref as Record<string, unknown> | undefined) ?? {}
      const artists = Array.isArray(r.artists)
        ? r.artists
            .map((a) => String((a as Record<string, unknown>).name ?? ''))
            .filter(Boolean)
            .join(' / ')
        : ''
      return {
        kind: searchScope.value,
        itemId: String(refObj.itemId ?? r.id ?? ''),
        providerId: String(refObj.provider ?? searchProvider.value),
        serverId: typeof refObj.serverId === 'string' && refObj.serverId ? refObj.serverId : null,
        title: String(r.title ?? '未命名'),
        subtitle: artists || String(r.creatorName ?? ''),
        coverUrl: String(r.coverUrl ?? ''),
      }
    }).filter((x) => x.itemId)
  } catch (e) {
    Toast.error(formatApiError(e, '搜索失败'))
    searchHits.value = []
  } finally {
    searching.value = false
    searchDone.value = true
  }
}

function pickSearchHit(hit: SearchHit) {
  form.provider = hit.providerId
  form.serverId = hit.serverId ?? ''
  form.kind = hit.kind
  form.itemId = hit.itemId
  form.title = hit.title
  form.subtitle = hit.subtitle
  form.coverUrl = hit.coverUrl
  apply()
}

function apply() {
  const provider = form.provider.trim()
  const itemId = form.itemId.trim()
  if (!provider || !itemId) {
    Toast.error('请选择音源并填写资源 ID')
    return
  }
  if (needsServerId.value && !form.serverId.trim()) {
    Toast.error('请选择托管服务器')
    return
  }
  const refObj = {
    provider,
    serverId: needsServerId.value ? form.serverId.trim() : null,
    kind: form.kind,
    itemId,
  }
  const encodedRef = encodeResourceRef(refObj)
  const href = buildSharePath(refObj)
  props.updateAttributes({
    encodedRef,
    provider,
    serverId: refObj.serverId || '',
    kind: form.kind,
    itemId,
    title: form.title.trim() || `${formatResourceKind(form.kind)} ${itemId}`,
    subtitle: form.subtitle.trim(),
    coverUrl: form.coverUrl.trim(),
    href,
    legacyType: '',
    legacyId: '',
  })
  editing.value = false
}

watch(
  () => form.provider,
  (pid) => {
    form.serverId = ''
    if (pid) void ensureUcServers(pid)
  },
)

onMounted(() => {
  void hydrateExistingCard()
  void loadProviders()
})
</script>

<template>
  <NodeViewWrapper
    class="music-scope music-editor-node"
    :class="{ 'music-editor-node--selected': selected }"
    contenteditable="false"
  >
    <!-- 预览态 -->
    <div v-if="!editing" class="music-preview-card" style="border: 0; padding: 0; background: transparent">
      <VAvatar
        v-if="displayCover"
        :src="displayCover"
        :alt="displayTitle"
        size="md"
      />
      <span
        v-else
        class="music-glyph music-glyph--lg"
        :style="{ backgroundColor: displayProvider?.badge.color || '#64748b' }"
      >
        {{ displayProvider?.badge.glyph || '音' }}
      </span>
      <div class="music-preview-meta">
        <span class="music-preview-title">{{ displayTitle }}</span>
        <span class="music-soft">
          {{ displayProvider?.displayName || props.node.attrs.provider || '未指定音源' }}
          <template v-if="displaySubtitle"> · {{ displaySubtitle }}</template>
          <template v-if="props.node.attrs.legacyId && !props.node.attrs.encodedRef">
            · 旧版兼容
          </template>
        </span>
      </div>
      <VTag>{{ formatResourceKind(props.node.attrs.kind || form.kind) }}</VTag>
      <VSpace spacing="xs">
        <VButton size="xs" @click="editing = true">编辑</VButton>
        <VButton size="xs" type="danger" @click="deleteNode">移除</VButton>
      </VSpace>
    </div>

    <!-- 编辑态 -->
    <template v-else>
      <div class="music-toolbar-group" style="justify-content: space-between">
        <div class="music-head-title" style="font-size: 0.875rem">
          <RiMusic2Line aria-hidden="true" />
          <span>插入音乐卡片</span>
        </div>
        <VTabbar
          :active-id="mode"
          :items="modeTabs"
          type="outline"
          @update:active-id="(id) => (mode = id as 'link' | 'search' | 'manual')"
        />
      </div>

      <!-- 模式 1：粘贴分享链接 -->
      <template v-if="mode === 'link'">
        <div class="music-list-row">
          <input
            v-model="linkInput"
            type="text"
            class="music-list-input"
            placeholder="粘贴单曲 / 歌单 / 专辑分享链接…"
            @keydown.enter.prevent="resolveLink"
          />
          <VButton size="sm" :loading="resolving" @click="resolveLink">
            <template #icon><RiLinkM /></template>
            识别
          </VButton>
        </div>
        <span v-if="resolveHint" class="music-soft">{{ resolveHint }}</span>

        <div v-if="form.provider && form.itemId" class="music-preview-card">
          <VAvatar v-if="form.coverUrl" :src="form.coverUrl" :alt="form.title" size="md" />
          <span
            v-else
            class="music-glyph"
            :style="{ backgroundColor: selectedProviderObj?.badge.color || '#64748b' }"
          >
            {{ selectedProviderObj?.badge.glyph || '音' }}
          </span>
          <div class="music-preview-meta">
            <span class="music-preview-title">{{ form.title || form.itemId }}</span>
            <span class="music-soft">
              {{ selectedProviderObj?.displayName || form.provider }} · {{ formatResourceKind(form.kind) }}
              <template v-if="form.subtitle"> · {{ form.subtitle }}</template>
            </span>
          </div>
        </div>

        <VSpace spacing="xs" style="justify-content: flex-end">
          <VButton
            size="sm"
            type="secondary"
            :disabled="!form.provider || !form.itemId"
            @click="apply"
          >
            确认插入
          </VButton>
          <VButton
            v-if="props.node.attrs.encodedRef || props.node.attrs.legacyId"
            size="sm"
            @click="editing = false"
          >
            取消
          </VButton>
          <VButton size="sm" type="danger" @click="deleteNode">移除</VButton>
        </VSpace>
      </template>

      <!-- 模式 2：在线搜索选歌 -->
      <template v-else-if="mode === 'search'">
        <div v-if="searchableProviders.length === 0">
          <VEmpty title="暂无可搜索音源" message="请先启用公开音源或在个人中心绑定账号。" />
        </div>
        <template v-else>
          <div class="music-list-row" style="flex-wrap: wrap">
            <select
              v-model="searchProvider"
              class="music-list-input"
              style="flex: 0 0 auto; width: auto"
              aria-label="选择音源"
            >
              <option v-for="p in searchableProviders" :key="p.id" :value="p.id">
                {{ p.displayName }}
              </option>
            </select>
            <select
              v-model="searchScope"
              class="music-list-input"
              style="flex: 0 0 auto; width: auto"
              aria-label="选择类型"
            >
              <option v-for="k in kindOptions" :key="k.value" :value="k.value">
                {{ k.label }}
              </option>
            </select>
            <input
              v-model="searchKeyword"
              type="search"
              class="music-list-input"
              placeholder="输入歌名、歌手或歌单关键词…"
              @keydown.enter.prevent="runSearch"
            />
            <VButton size="sm" :loading="searching" @click="runSearch">
              <template #icon><RiSearchLine /></template>
              搜索
            </VButton>
          </div>

          <div v-if="searchHits.length > 0" class="music-search-hits">
            <button
              v-for="hit in searchHits"
              :key="`${hit.providerId}-${hit.kind}-${hit.itemId}`"
              type="button"
              class="music-search-hit"
              @click="pickSearchHit(hit)"
            >
              <VAvatar v-if="hit.coverUrl" :src="hit.coverUrl" :alt="hit.title" size="sm" />
              <div class="music-preview-meta">
                <span class="music-preview-title" style="font-size: 0.8125rem">{{ hit.title }}</span>
                <span v-if="hit.subtitle" class="music-soft">{{ hit.subtitle }}</span>
              </div>
              <VTag>{{ formatResourceKind(hit.kind) }}</VTag>
            </button>
          </div>
          <VEmpty
            v-else-if="searchDone"
            title="未找到匹配结果"
            message="尝试更换关键词或切换其他音源。"
          />
        </template>

        <VSpace spacing="xs" style="justify-content: flex-end">
          <VButton
            v-if="props.node.attrs.encodedRef || props.node.attrs.legacyId"
            size="sm"
            @click="editing = false"
          >
            取消
          </VButton>
          <VButton size="sm" type="danger" @click="deleteNode">移除</VButton>
        </VSpace>
      </template>

      <!-- 模式 3：手动填写（严格走 FormKit @submit 校验） -->
      <FormKit
        v-else
        :id="formId"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="apply"
      >
        <div class="music-grid-2">
          <FormKit
            v-model="form.provider"
            type="select"
            name="provider"
            label="音源"
            :options="providerOptions"
            placeholder="请选择音源"
            validation="required"
          />
          <FormKit
            v-model="form.kind"
            type="select"
            name="kind"
            label="类型"
            :options="kindOptions"
            validation="required"
          />
        </div>
        <FormKit
          v-if="needsServerId"
          v-model="form.serverId"
          type="select"
          name="serverId"
          label="托管服务器"
          :options="serverOptions"
          placeholder="暂无可用服务器"
          validation="required"
        />
        <div class="music-grid-2">
          <FormKit
            v-model="form.itemId"
            type="text"
            name="itemId"
            label="资源 ID"
            placeholder="填写该音源原生 ID"
            validation="required"
          />
          <FormKit
            v-model="form.title"
            type="text"
            name="title"
            label="卡片标题（可选）"
            placeholder="留空自动生成"
          />
        </div>
        <VSpace spacing="xs" style="justify-content: flex-end">
          <VButton size="sm" type="secondary" @click="submitForm(formId)">确认插入</VButton>
          <VButton
            v-if="props.node.attrs.encodedRef || props.node.attrs.legacyId"
            size="sm"
            @click="editing = false"
          >
            取消
          </VButton>
          <VButton size="sm" type="danger" @click="deleteNode">移除</VButton>
        </VSpace>
      </FormKit>
    </template>
  </NodeViewWrapper>
</template>
