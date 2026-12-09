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
const activeHitIdx = ref(0)
const searched = ref(false)
let searchTimer: number | null = null

const form = ref<{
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

const displayTitle = computed(
  () =>
    String(props.node.attrs.title || form.value.title || '').trim() ||
    (props.node.attrs.itemId
      ? `${formatResourceKind(props.node.attrs.kind)} ${props.node.attrs.itemId}`
      : '音乐卡片'),
)
const displaySubtitle = computed(() => String(props.node.attrs.subtitle || form.value.subtitle || '').trim())
const displayCover = computed(() => String(props.node.attrs.coverUrl || form.value.coverUrl || '').trim())
const displayProvider = computed(() => {
  const pid = String(props.node.attrs.provider || form.value.provider || '')
  return providers.value.find((p) => p.id === pid)
})

async function ensureUcServers(pid: string) {
  if (!pid || serverCache[pid]) return
  const p = providers.value.find((x) => x.id === pid)
  if (!p || p.serverModel !== 'ADMIN_MANAGED_SERVER') return
  try {
    const { data } = await musicUcApi.listUcAvailableServers({ p: pid })
    serverCache[pid] = data.items ?? []
    const first = serverCache[pid]?.[0]
    if (!form.value.serverId && first) form.value.serverId = first.serverId
  } catch {
    serverCache[pid] = []
  }
}

async function hydrateExisting() {
  const encoded = String(props.node.attrs.encodedRef || '')
  if (encoded) {
    try {
      const parsed = decodeResourceRef(encoded)
      form.value.provider = parsed.provider
      form.value.serverId = parsed.serverId ?? ''
      form.value.kind = parsed.kind
      form.value.itemId = parsed.itemId
    } catch {
      // ignore
    }
    if (!props.node.attrs.coverUrl || !props.node.attrs.title) {
      try {
        const { data } = await musicFrontstageApi.frontstageCard({ ref: encoded })
        const card = data as unknown as Record<string, unknown>
        if (typeof card.title === 'string' && card.title && !form.value.title) form.value.title = card.title
        if (typeof card.subtitle === 'string' && card.subtitle && !form.value.subtitle) {
          form.value.subtitle = card.subtitle
        }
        if (typeof card.coverUrl === 'string' && card.coverUrl && !form.value.coverUrl) {
          form.value.coverUrl = card.coverUrl
        }
      } catch {
        // ignore
      }
    }
  }
}

async function loadProviders() {
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = (data.items ?? []).slice().sort((a, b) => a.order - b.order)
    const fallback = enabledProviders.value[0] ?? providers.value[0]
    if (!form.value.provider && fallback) form.value.provider = fallback.id
    if (!activeProvider.value) {
      activeProvider.value = (searchableProviders.value[0] ?? fallback)?.id ?? ''
    }
    if (form.value.provider) await ensureUcServers(form.value.provider)
  } catch {
    // ignore
  }
}

async function runOmni() {
  const q = omniQuery.value.trim()
  if (!q) {
    hits.value = []
    searched.value = false
    return
  }
  busy.value = true
  searched.value = false
  try {
    if (isUrlInput.value) {
      const { data } = await musicPublicApi.resolveMusicLink({
        ...MUSIC_WRITE_HEADER,
        musicResolveLinkRequest: {
          text: q,
          providerId: activeProvider.value || undefined,
          preferredKind: activeScope.value,
        },
      })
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
        activeHitIdx.value = 0
      } else {
        hits.value = []
      }
    } else if (activeProvider.value) {
      const { data } = await musicFrontstageApi.frontstageSearch({
        provider: activeProvider.value,
        q,
        scope: activeScope.value,
        offset: 0,
        limit: 8,
      })
      const payload = data as unknown as Record<string, unknown>
      const key =
        activeScope.value === 'PLAYLIST'
          ? 'playlists'
          : activeScope.value === 'ALBUM'
            ? 'albums'
            : 'tracks'
      const rawList = Array.isArray(payload[key]) ? payload[key] : []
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
            kind: activeScope.value,
            itemId: String(refObj.itemId ?? r.id ?? ''),
            providerId: String(refObj.provider ?? activeProvider.value),
            serverId: typeof refObj.serverId === 'string' && refObj.serverId ? refObj.serverId : null,
            title: String(r.title ?? ''),
            subtitle: artists || String(r.creatorName ?? ''),
            coverUrl: String(r.coverUrl ?? ''),
          }
        })
        .filter((x) => x.itemId)
      activeHitIdx.value = 0
    }
  } catch (e) {
    Toast.error(formatApiError(e, '检索失败'))
    hits.value = []
  } finally {
    busy.value = false
    searched.value = true
  }
}

function scheduleOmni() {
  if (searchTimer !== null) window.clearTimeout(searchTimer)
  if (!omniQuery.value.trim()) {
    hits.value = []
    searched.value = false
    return
  }
  searchTimer = window.setTimeout(() => void runOmni(), isUrlInput.value ? 80 : 280)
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
    const hit = hits.value[activeHitIdx.value]
    if (hit) pickHit(hit)
    else void runOmni()
  } else if (e.key === 'Escape' && (props.node.attrs.encodedRef || props.node.attrs.legacyId)) {
    editing.value = false
  }
}

function pickHit(hit: OmniHit) {
  form.value = {
    provider: hit.providerId,
    serverId: hit.serverId ?? '',
    kind: hit.kind,
    itemId: hit.itemId,
    title: hit.title,
    subtitle: hit.subtitle,
    coverUrl: hit.coverUrl,
  }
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
  (pid) => {
    form.value.serverId = ''
    if (pid) void ensureUcServers(pid)
  },
)

watch([activeProvider, activeScope], () => {
  if (omniQuery.value.trim() && !isUrlInput.value) void runOmni()
})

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
          :style="{ backgroundColor: displayProvider?.badge.color || '#64748b' }"
        >
          {{ displayProvider?.badge.glyph || '音' }}
        </span>
        <div class="wb-stack wb-trunc" style="gap: 0.1rem">
          <span class="wb-trunc" style="font-size: 0.875rem; font-weight: 600">{{ displayTitle }}</span>
          <span class="wb-soft wb-trunc">
            {{ displayProvider?.displayName || props.node.attrs.provider || '音乐' }}
            <template v-if="displaySubtitle"> · {{ displaySubtitle }}</template>
          </span>
        </div>
      </div>

      <div class="wb-row">
        <VTag>{{ formatResourceKind(props.node.attrs.kind || form.kind) }}</VTag>
        <div class="wb-card-actions">
          <button type="button" class="wb-icon-btn" title="编辑" aria-label="编辑卡片" @click="editing = true">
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
            <VTag>{{ formatResourceKind(hit.kind) }}</VTag>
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
            <VButton size="xs" type="secondary" @click="submitForm(formId)">插入</VButton>
            <VButton
              v-if="props.node.attrs.encodedRef || props.node.attrs.legacyId"
              size="xs"
              @click="editing = false"
            >
              取消
            </VButton>
          </VSpace>
        </FormKit>
      </div>
    </template>
  </NodeViewWrapper>
</template>
