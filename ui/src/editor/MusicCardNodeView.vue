<script setup lang="ts">
import '@/views/consoleLayout.css'
import { submitForm } from '@formkit/core'
import { Toast, VAvatar, VButton, VSpace, VTag } from '@halo-dev/components'
import { NodeViewWrapper, type NodeViewProps } from '@halo-dev/richtext-editor'
import { computed, onBeforeUnmount, onMounted, reactive, ref, useId, watch } from 'vue'
import RiDeleteBinLine from '~icons/ri/delete-bin-line'
import RiEditLine from '~icons/ri/edit-line'
import RiLinkM from '~icons/ri/link-m'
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

interface OmniHit {
  kind: ResourceKind
  itemId: string
  title: string
  subtitle: string
  coverUrl: string
  providerId: string
  serverId: string | null
}

const props = defineProps<NodeViewProps>()
const formId = `wb-card-form-${useId()}`

const providers = ref<MusicProviderView[]>([])
const serverCache = reactive<Record<string, MusicUcNasServerView[]>>({})
const editing = ref(!props.node.attrs.encodedRef && !props.node.attrs.legacyId)
const manualMode = ref(false)

// 单框 Omni Picker（粘贴 URL 自动识别 / 输入关键词自动搜歌 / ↑↓+Enter 直插）
const omniQuery = ref('')
const activeProvider = ref('')
const activeScope = ref<ResourceKind>('TRACK')
const busy = ref(false)
const hits = ref<OmniHit[]>([])
const hitsKey = ref('')
const activeHitIdx = ref(0)
const searched = ref(false)
let searchTimer: number | null = null
let omniSeq = 0

const hydratedMeta = reactive({
  encodedRef: '',
  title: '',
  subtitle: '',
  coverUrl: '',
})
let hydrateSeq = 0
let suppressServerReset = false
let activeServerRequestSeq = 0
const serverInFlight: Partial<Record<string, Promise<void>>> = {}

const decodedAttrRef = computed(() => {
  const encoded = String(props.node.attrs.encodedRef || '').trim()
  if (!encoded) return null
  try {
    return decodeResourceRef(encoded)
  } catch {
    return null
  }
})

const kindOptions = [
  { value: 'TRACK', label: '单曲' },
  { value: 'PLAYLIST', label: '歌单' },
  { value: 'ALBUM', label: '专辑' },
]

const enabledProviders = computed(() => providers.value.filter((p) => p.enabled))
const providerOptions = computed(() =>
  providers.value.map((p) => ({
    value: p.id,
    label: p.enabled ? p.displayName : `${p.displayName}（停用）`,
  })),
)
const searchableProviders = computed(() =>
  enabledProviders.value.filter(
    (p) => p.capabilities.includes('SEARCH') && (p.effective.canPublicRead || p.effective.bound),
  ),
)

function buildFormFromNode() {
  const decoded = decodedAttrRef.value
  const attrs = props.node.attrs
  const encoded = String(attrs.encodedRef || '')
  const useHydrated = Boolean(encoded && hydratedMeta.encodedRef === encoded)
  const fallbackProvider = enabledProviders.value[0]?.id ?? providers.value[0]?.id ?? ''
  return {
    provider: String(decoded?.provider || attrs.provider || fallbackProvider || ''),
    serverId: String(decoded?.serverId ?? attrs.serverId ?? ''),
    kind: (decoded?.kind || (attrs.kind as ResourceKind) || 'TRACK') as ResourceKind,
    itemId: String(decoded?.itemId || attrs.itemId || ''),
    title: String(attrs.title || (useHydrated ? hydratedMeta.title : '') || ''),
    subtitle: String(attrs.subtitle || (useHydrated ? hydratedMeta.subtitle : '') || ''),
    coverUrl: String(attrs.coverUrl || (useHydrated ? hydratedMeta.coverUrl : '') || ''),
  }
}

const form = ref<{
  provider: string
  serverId: string
  kind: ResourceKind
  itemId: string
  title: string
  subtitle: string
  coverUrl: string
}>(buildFormFromNode())

const selectedProvider = computed(() =>
  providers.value.find((p) => p.id === form.value.provider),
)
const needsServerId = computed(() => selectedProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER')
const serverOptions = computed(() =>
  (serverCache[form.value.provider] ?? []).map((s) => ({
    value: s.serverId,
    label: s.hostHint && s.hostHint !== s.displayName ? `${s.displayName} (${s.hostHint})` : s.displayName,
  })),
)

const isUrlInput = computed(() => /https?:\/\/|music\.163\.com|y\.qq\.com|kugou\.com/i.test(omniQuery.value))

const metaMatch = computed(() =>
  Boolean(props.node.attrs.encodedRef && hydratedMeta.encodedRef === String(props.node.attrs.encodedRef || '')),
)
const displayKind = computed<ResourceKind>(
  () => decodedAttrRef.value?.kind || (props.node.attrs.kind as ResourceKind) || 'TRACK',
)
const displayItemId = computed(() =>
  String(decodedAttrRef.value?.itemId || props.node.attrs.itemId || '').trim(),
)
const displayProviderId = computed(() =>
  String(decodedAttrRef.value?.provider || props.node.attrs.provider || '').trim(),
)
const displayTitle = computed(
  () =>
    String(props.node.attrs.title || (metaMatch.value ? hydratedMeta.title : '') || '').trim() ||
    (displayItemId.value
      ? `${formatResourceKind(displayKind.value)} ${displayItemId.value}`
      : '音乐卡片'),
)
const displaySubtitle = computed(() =>
  String(props.node.attrs.subtitle || (metaMatch.value ? hydratedMeta.subtitle : '') || '').trim(),
)
const displayCover = computed(() =>
  String(props.node.attrs.coverUrl || (metaMatch.value ? hydratedMeta.coverUrl : '') || '').trim(),
)
const displayProvider = computed(() =>
  providers.value.find((p) => p.id === displayProviderId.value),
)

function currentOmniKey() {
  return `${omniQuery.value.trim()}\u0000${activeProvider.value}\u0000${activeScope.value}`
}

function invalidateOmni() {
  if (searchTimer !== null) {
    window.clearTimeout(searchTimer)
    searchTimer = null
  }
  omniSeq += 1
  hits.value = []
  hitsKey.value = ''
  activeHitIdx.value = 0
  searched.value = false
  busy.value = false
}

function setFormPreservingServer(next: typeof form.value) {
  suppressServerReset = true
  try {
    form.value = next
  } finally {
    suppressServerReset = false
  }
}

function syncFormFromNode() {
  setFormPreservingServer(buildFormFromNode())
}

function applyDefaultServerIfNeeded(pid: string) {
  if (form.value.provider !== pid) return
  const list = serverCache[pid]
  if (!list || list.length === 0) return
  const current = form.value.serverId
  if (current && list.some((s) => s.serverId === current)) return
  form.value.serverId = list[0]!.serverId
}

async function ensureUcServers(pid: string) {
  if (!pid) return
  if (serverCache[pid]) {
    applyDefaultServerIfNeeded(pid)
    return
  }
  const p = providers.value.find((x) => x.id === pid)
  if (!p || p.serverModel !== 'ADMIN_MANAGED_SERVER') return
  const seq = ++activeServerRequestSeq
  let pending = serverInFlight[pid]
  if (!pending) {
    pending = musicUcApi
      .listUcAvailableServers({ p: pid })
      .then(({ data }) => {
        serverCache[pid] = data.items ?? []
      })
      .catch(() => {
        serverCache[pid] = []
      })
      .finally(() => {
        delete serverInFlight[pid]
      })
    serverInFlight[pid] = pending
  }
  await pending
  if (form.value.provider === pid && seq === activeServerRequestSeq) {
    applyDefaultServerIfNeeded(pid)
  }
}

async function hydrateExisting() {
  const seq = ++hydrateSeq
  const encoded = String(props.node.attrs.encodedRef || '')
  if (!encoded) {
    hydratedMeta.encodedRef = ''
    hydratedMeta.title = ''
    hydratedMeta.subtitle = ''
    hydratedMeta.coverUrl = ''
    return
  }
  if (hydratedMeta.encodedRef !== encoded) {
    hydratedMeta.encodedRef = ''
    hydratedMeta.title = ''
    hydratedMeta.subtitle = ''
    hydratedMeta.coverUrl = ''
  }
  if (!props.node.attrs.coverUrl || !props.node.attrs.title) {
    try {
      const { data } = await musicFrontstageApi.frontstageCard({ ref: encoded })
      if (seq !== hydrateSeq || String(props.node.attrs.encodedRef || '') !== encoded) return
      const card = data as unknown as Record<string, unknown>
      hydratedMeta.encodedRef = encoded
      hydratedMeta.title = typeof card.title === 'string' ? card.title : ''
      hydratedMeta.subtitle = typeof card.subtitle === 'string' ? card.subtitle : ''
      hydratedMeta.coverUrl = typeof card.coverUrl === 'string' ? card.coverUrl : ''
      if (!editing.value) {
        if (hydratedMeta.title && !form.value.title) form.value.title = hydratedMeta.title
        if (hydratedMeta.subtitle && !form.value.subtitle) form.value.subtitle = hydratedMeta.subtitle
        if (hydratedMeta.coverUrl && !form.value.coverUrl) form.value.coverUrl = hydratedMeta.coverUrl
      }
    } catch {
      // ignore
    }
  }
}

async function loadProviders() {
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = (data.items ?? []).slice().sort((a, b) => a.order - b.order)
    const fallback = enabledProviders.value[0] ?? providers.value[0]
    if (!form.value.provider && fallback) {
      setFormPreservingServer({ ...form.value, provider: fallback.id })
    }
    if (!activeProvider.value) {
      activeProvider.value = (searchableProviders.value[0] ?? fallback)?.id ?? ''
    }
    if (form.value.provider) await ensureUcServers(form.value.provider)
  } catch {
    // ignore
  }
}

async function runOmni() {
  if (searchTimer !== null) {
    window.clearTimeout(searchTimer)
    searchTimer = null
  }
  const q = omniQuery.value.trim()
  if (!q) {
    invalidateOmni()
    return
  }
  const seq = ++omniSeq
  const expectedProvider = activeProvider.value
  const expectedScope = activeScope.value
  const expectedKey = currentOmniKey()
  hits.value = []
  hitsKey.value = ''
  activeHitIdx.value = 0
  busy.value = true
  searched.value = false
  let didSearch = false
  try {
    if (isUrlInput.value) {
      didSearch = true
      const { data } = await musicPublicApi.resolveMusicLink({
        ...MUSIC_WRITE_HEADER,
        musicResolveLinkRequest: {
          text: q,
          providerId: expectedProvider || undefined,
          preferredKind: expectedScope,
        },
      })
      if (seq !== omniSeq || expectedKey !== currentOmniKey()) return
      if (data.matched && data.providerId && data.itemId) {
        hits.value = [
          {
            kind: (data.kind as ResourceKind) || 'TRACK',
            itemId: data.itemId,
            providerId: data.providerId,
            serverId: data.serverId ?? null,
            title: data.title || data.itemId,
            subtitle: data.subtitle ?? '',
            coverUrl: data.coverUrl ?? '',
          },
        ]
        hitsKey.value = expectedKey
        activeHitIdx.value = 0
      } else {
        hits.value = []
        hitsKey.value = ''
      }
    } else if (expectedProvider) {
      didSearch = true
      const { data } = await musicFrontstageApi.frontstageSearch({
        provider: expectedProvider,
        q,
        scope: expectedScope,
        offset: 0,
        limit: 8,
      })
      if (seq !== omniSeq || expectedKey !== currentOmniKey()) return
      const payload = data as unknown as Record<string, unknown>
      const key =
        expectedScope === 'PLAYLIST'
          ? 'playlists'
          : expectedScope === 'ALBUM'
            ? 'albums'
            : 'tracks'
      const bucket = payload[key]
      const rawList = Array.isArray(bucket)
        ? bucket
        : bucket && typeof bucket === 'object' && Array.isArray((bucket as Record<string, unknown>).items)
          ? ((bucket as Record<string, unknown>).items as unknown[])
          : []
      hits.value = rawList
        .slice(0, 8)
        .map((row) => {
          const r = row as Record<string, unknown>
          const refObj = (r.ref as Record<string, unknown> | undefined) ?? {}
          const artists = Array.isArray(r.artists)
            ? r.artists
                .map((a) => String((a as Record<string, unknown>).name ?? ''))
                .filter(Boolean)
                .join(' / ')
            : ''
          return {
            kind: expectedScope,
            itemId: String(refObj.itemId ?? r.id ?? ''),
            providerId: String(refObj.provider ?? expectedProvider),
            serverId: typeof refObj.serverId === 'string' && refObj.serverId ? refObj.serverId : null,
            title: String(r.title ?? ''),
            subtitle: artists || String(r.creatorName ?? ''),
            coverUrl: String(r.coverUrl ?? ''),
          }
        })
        .filter((x) => x.itemId)
      hitsKey.value = expectedKey
      activeHitIdx.value = 0
    }
  } catch (e) {
    if (seq !== omniSeq || expectedKey !== currentOmniKey()) return
    Toast.error(formatApiError(e, '检索失败'))
    hits.value = []
    hitsKey.value = ''
  } finally {
    if (seq === omniSeq) {
      busy.value = false
      searched.value = didSearch
    }
  }
}

function scheduleOmni() {
  invalidateOmni()
  if (!omniQuery.value.trim()) return
  searchTimer = window.setTimeout(() => {
    searchTimer = null
    void runOmni()
  }, isUrlInput.value ? 80 : 280)
}

function openEdit() {
  syncFormFromNode()
  invalidateOmni()
  editing.value = true
}

function cancelEdit() {
  invalidateOmni()
  syncFormFromNode()
  editing.value = false
}

function onOmniKeydown(e: KeyboardEvent) {
  if (e.key === 'ArrowDown' && hits.value.length > 0) {
    e.preventDefault()
    activeHitIdx.value = (activeHitIdx.value + 1) % hits.value.length
  } else if (e.key === 'ArrowUp' && hits.value.length > 0) {
    e.preventDefault()
    activeHitIdx.value = (activeHitIdx.value - 1 + hits.value.length) % hits.value.length
  } else if (e.key === 'Enter') {
    e.preventDefault()
    const hit = hitsKey.value === currentOmniKey() ? hits.value[activeHitIdx.value] : undefined
    if (hit) pickHit(hit)
    else void runOmni()
  } else if (e.key === 'Escape' && (props.node.attrs.encodedRef || props.node.attrs.legacyId)) {
    cancelEdit()
  }
}

function pickHit(hit: OmniHit) {
  if (hitsKey.value !== currentOmniKey()) return
  setFormPreservingServer({
    provider: hit.providerId,
    serverId: hit.serverId ?? '',
    kind: hit.kind,
    itemId: hit.itemId,
    title: hit.title,
    subtitle: hit.subtitle,
    coverUrl: hit.coverUrl,
  })
  apply()
}

function apply() {
  const d = form.value
  const provider = d.provider.trim()
  const itemId = d.itemId.trim()
  if (!provider || !itemId) {
    Toast.error('请选音源并填 ID')
    return
  }
  if (needsServerId.value && !d.serverId.trim()) {
    Toast.error('请选择服务器')
    return
  }
  const refObj = {
    provider,
    serverId: needsServerId.value ? d.serverId.trim() : null,
    kind: d.kind,
    itemId,
  }
  const encodedRef = encodeResourceRef(refObj)
  props.updateAttributes({
    encodedRef,
    provider,
    serverId: refObj.serverId || '',
    kind: d.kind,
    itemId,
    title: d.title.trim() || `${formatResourceKind(d.kind)} ${itemId}`,
    subtitle: d.subtitle.trim(),
    coverUrl: d.coverUrl.trim(),
    href: buildSharePath(refObj),
    legacyType: '',
    legacyId: '',
  })
  editing.value = false
}

watch(
  () => form.value.provider,
  (pid, prev) => {
    if (!suppressServerReset && pid !== prev) {
      form.value.serverId = ''
    }
    if (pid) void ensureUcServers(pid)
  },
  { flush: 'sync' },
)

watch([activeProvider, activeScope], () => {
  invalidateOmni()
  if (omniQuery.value.trim()) void runOmni()
})

watch(
  () => [
    props.node.attrs.encodedRef,
    props.node.attrs.provider,
    props.node.attrs.serverId,
    props.node.attrs.kind,
    props.node.attrs.itemId,
    props.node.attrs.title,
    props.node.attrs.subtitle,
    props.node.attrs.coverUrl,
    props.node.attrs.legacyType,
    props.node.attrs.legacyId,
  ],
  ([nextRef], [prevRef]) => {
    syncFormFromNode()
    if (nextRef !== prevRef) {
      void hydrateExisting()
    }
  },
)

onMounted(() => {
  void hydrateExisting()
  void loadProviders()
})

onBeforeUnmount(() => {
  if (searchTimer !== null) window.clearTimeout(searchTimer)
})
</script>

<template>
  <NodeViewWrapper
    class="music-scope wb-omni-box"
    :class="{ 'wb-omni-box--selected': selected }"
    contenteditable="false"
  >
    <!-- 预览态：贴近前台真实卡片 -->
    <div v-if="!editing" class="wb-row wb-row--between" style="padding: 0.625rem 0.75rem">
      <div class="wb-row wb-trunc" style="flex: 1">
        <VAvatar v-if="displayCover" :src="displayCover" :alt="displayTitle" size="md" />
        <span
          v-else
          class="wb-glyph wb-glyph--lg"
          :style="{ backgroundColor: displayProvider?.badge.color || 'var(--ui-color-neutral, #64748b)' }"
        >
          {{ displayProvider?.badge.glyph || '音' }}
        </span>
        <div class="wb-stack wb-trunc" style="gap: 0.1rem">
          <span class="wb-trunc" style="font-size: 0.875rem; font-weight: 600">{{ displayTitle }}</span>
          <span class="wb-soft wb-trunc">
            {{ displayProvider?.displayName || displayProviderId || '音乐' }}
            <template v-if="displaySubtitle"> · {{ displaySubtitle }}</template>
          </span>
        </div>
      </div>

      <div class="wb-row">
        <VTag size="sm">{{ formatResourceKind(displayKind) }}</VTag>
        <div class="wb-card-actions">
          <button type="button" class="wb-icon-btn" title="编辑" aria-label="编辑卡片" @click="openEdit">
            <RiEditLine />
          </button>
          <button type="button" class="wb-icon-btn" title="移除" aria-label="移除卡片" @click="deleteNode">
            <RiDeleteBinLine />
          </button>
        </div>
      </div>
    </div>

    <!-- 编辑态：单框 Omni Picker（支持一键切手动） -->
    <template v-else>
      <div class="wb-quickbar">
        <RiLinkM v-if="isUrlInput" class="wb-soft" aria-hidden="true" />
        <RiSearchLine v-else class="wb-soft" aria-hidden="true" />
        <input
          v-if="!manualMode"
          v-model="omniQuery"
          type="text"
          class="wb-input wb-input--ghost"
          placeholder="搜索歌名、歌手，或粘贴分享链接…"
          aria-label="搜索音乐或粘贴链接"
          @input="scheduleOmni"
          @keydown="onOmniKeydown"
        />
        <span v-else class="wb-muted" style="flex: 1">手动指定资源</span>

        <select
          v-if="!manualMode && searchableProviders.length > 0"
          v-model="activeProvider"
          class="wb-select-sm"
          aria-label="音源"
        >
          <option v-for="p in searchableProviders" :key="p.id" :value="p.id">{{ p.displayName }}</option>
        </select>
        <select
          v-if="!manualMode"
          v-model="activeScope"
          class="wb-select-sm"
          aria-label="类型"
        >
          <option v-for="k in kindOptions" :key="k.value" :value="k.value">{{ k.label }}</option>
        </select>
        <VButton size="xs" @click="manualMode = !manualMode">
          {{ manualMode ? '搜歌' : 'ID' }}
        </VButton>
        <button type="button" class="wb-icon-btn" title="移除" aria-label="移除卡片" @click="deleteNode">
          <RiDeleteBinLine />
        </button>
      </div>

      <!-- Omni 实时候选列表 -->
      <template v-if="!manualMode">
        <div v-if="hits.length > 0" class="wb-hits">
          <button
            v-for="(hit, idx) in hits"
            :key="`${hit.providerId}-${hit.kind}-${hit.itemId}`"
            type="button"
            class="wb-hit"
            :class="{ 'wb-hit--active': idx === activeHitIdx }"
            @mouseenter="activeHitIdx = idx"
            @click="pickHit(hit)"
          >
            <VAvatar v-if="hit.coverUrl" :src="hit.coverUrl" :alt="hit.title" size="sm" />
            <div class="wb-stack wb-trunc" style="flex: 1; gap: 0.05rem">
              <span class="wb-trunc" style="font-size: 0.8125rem; font-weight: 500">{{ hit.title }}</span>
              <span v-if="hit.subtitle" class="wb-soft wb-trunc">{{ hit.subtitle }}</span>
            </div>
            <VTag size="sm">{{ formatResourceKind(hit.kind) }}</VTag>
          </button>
        </div>
        <div v-else-if="busy" class="wb-quiet-empty" style="padding: 0.75rem">检索中…</div>
        <div v-else-if="searched" class="wb-quiet-empty" style="padding: 0.75rem">无结果</div>
      </template>

      <!-- 手动 / NAS 指定表单 -->
      <div v-else class="wb-pad">
        <FormKit
          :id="formId"
          type="form"
          :actions="false"
          :config="{ validationVisibility: 'submit' }"
          @submit="apply"
        >
          <div class="wb-form-stack">
            <div class="wb-grid-2">
              <FormKit
                v-model="form.provider"
                type="select"
                name="provider"
                label="音源"
                :options="providerOptions"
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
              label="服务器"
              :options="serverOptions"
              validation="required"
            />
            <div class="wb-grid-2">
              <FormKit
                v-model="form.itemId"
                type="text"
                name="itemId"
                label="资源 ID"
                validation="required"
              />
              <FormKit
                v-model="form.title"
                type="text"
                name="title"
                label="标题"
                placeholder="可选"
              />
            </div>
            <VSpace spacing="xs" class="wb-row wb-row--end">
              <VButton size="xs" color="neutral" variant="solid" @click="submitForm(formId)">插入</VButton>
              <VButton
                v-if="props.node.attrs.encodedRef || props.node.attrs.legacyId"
                size="xs"
                @click="cancelEdit"
              >
                取消
              </VButton>
            </VSpace>
          </div>
        </FormKit>
      </div>
    </template>
  </NodeViewWrapper>
</template>
