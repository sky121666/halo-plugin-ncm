<script setup lang="ts">
import { submitForm } from '@formkit/core'
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VDropdown,
  VDropdownDivider,
  VDropdownItem,
  VEmpty,
  VLoading,
  VModal,
  VSpace,
  VSwitch,
  VTag,
  vClosePopper,
} from '@halo-dev/components'
import { computed, type DirectiveBinding, onMounted, reactive, ref, useId, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import RiAddLine from '~icons/ri/add-line'
import RiArrowDownSLine from '~icons/ri/arrow-down-s-line'
import RiArrowRightSLine from '~icons/ri/arrow-right-s-line'
import RiMore2Fill from '~icons/ri/more-2-fill'
import RiRefreshLine from '~icons/ri/refresh-line'
import RiServerLine from '~icons/ri/server-line'
import RiShieldKeyholeLine from '~icons/ri/shield-keyhole-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicPublicApi,
  MusicProviderPolicyViewBindModeEnum,
  MusicProviderPolicyViewLibraryWriteModeEnum,
  type MusicNasServerView,
  type MusicProviderPolicyView,
  type MusicProviderPolicyViewBindModeEnum as AudienceMode,
  type MusicProviderPolicyViewLibraryWriteModeEnum as LibraryWriteMode,
  type MusicProviderQuotaView,
  type MusicProviderView,
  type MusicShowcaseView,
} from '@/api'
import { useUnsavedChangesWarning } from '@/composables/useUnsavedChangesWarning'
import {
  formatAudienceMode,
  formatHostHint,
  formatWriteMode,
  isLanAccessIncomplete,
} from './musicLabels'
import ProviderAudioDelivery from './providers/ProviderAudioDelivery.vue'
import ProviderInspectorDrawer from './providers/ProviderInspectorDrawer.vue'
import ProviderServerModals, {
  type EditServerTarget,
  type ShowcaseTarget,
} from './providers/ProviderServerModals.vue'
import ProviderTraffic from './providers/ProviderTraffic.vue'

// 兼容 Halo 2.28 的 VSwitch：无论外部属性落在根节点还是内层开关，均同步可访问名称与状态。
function vSwitchState(
  container: HTMLElement,
  { value }: DirectiveBinding<{ label: string; checked: boolean }>,
) {
  const control = container.matches('[role="switch"]')
    ? container
    : container.querySelector('[role="switch"]')
  control?.setAttribute('aria-label', value.label)
  control?.setAttribute('aria-checked', String(value.checked))
}

interface RowDraft {
  enabled: boolean
  publicReadMode: AudienceMode
  publicReadRoles: string[]
  bindMode: AudienceMode
  bindRoles: string[]
  libraryWriteMode: LibraryWriteMode
  cloudPlaybackEnabled?: boolean
  effectiveMaxBindings: number
}

const PUBLIC_AUDIENCE_OPTIONS: Array<{ value: AudienceMode; label: string }> = [
  { value: MusicProviderPolicyViewBindModeEnum.All, label: '所有访客' },
  { value: MusicProviderPolicyViewBindModeEnum.Authenticated, label: '已登录' },
  { value: MusicProviderPolicyViewBindModeEnum.RoleAllowlist, label: '指定角色' },
  { value: MusicProviderPolicyViewBindModeEnum.AdminOnly, label: '仅管理员' },
  { value: MusicProviderPolicyViewBindModeEnum.Disabled, label: '关闭' },
]

/** 账号绑定严格排除 ALL：匿名游客无法绑定个人账号。 */
const BIND_AUDIENCE_OPTIONS: Array<{ value: AudienceMode; label: string }> = [
  { value: MusicProviderPolicyViewBindModeEnum.Authenticated, label: '已登录' },
  { value: MusicProviderPolicyViewBindModeEnum.RoleAllowlist, label: '指定角色' },
  { value: MusicProviderPolicyViewBindModeEnum.AdminOnly, label: '仅管理员' },
  { value: MusicProviderPolicyViewBindModeEnum.Disabled, label: '关闭' },
]

const WRITE_OPTIONS: Array<{ value: LibraryWriteMode; label: string }> = [
  { value: MusicProviderPolicyViewLibraryWriteModeEnum.InheritBind, label: '跟随绑定' },
  { value: MusicProviderPolicyViewLibraryWriteModeEnum.AdminOnly, label: '仅管理员' },
  { value: MusicProviderPolicyViewLibraryWriteModeEnum.Disabled, label: '只读' },
]

const route = useRoute()
const router = useRouter()

const providers = ref<MusicProviderView[]>([])
const trafficOpen = ref(false)
const trafficId = useId()
const policies = reactive<Record<string, MusicProviderPolicyView>>({})
const quotas = reactive<Record<string, MusicProviderQuotaView>>({})
const serversByProvider = reactive<Record<string, MusicNasServerView[]>>({})
const showcasesByProvider = reactive<Record<string, MusicShowcaseView[]>>({})
const drafts = reactive<Record<string, RowDraft>>({})
const conflictingFields = new Map<string, Set<keyof RowDraft>>()
const rowLoads = new Map<string, number>()
const loading = ref(false)
const saving = ref(false)
const loadError = ref('')
const inspectingId = ref<string | null>(null)

// 顶层服务器注册 / 编辑 / 展柜弹窗状态（常驻单实例，直达免进 L3 抽屉）
const createInitialProviderId = ref<string | null>(null)
const createServerOpen = ref(false)
const editServerTarget = ref<EditServerTarget | null>(null)
const showcaseTarget = ref<ShowcaseTarget | null>(null)

// 角色白名单快捷弹窗（官方 FormKit roleSelect）
const roleModal = ref<{
  open: boolean
  providerId: string
  providerName: string
  field: 'publicReadRoles' | 'bindRoles'
  roles: string[]
}>({
  open: false,
  providerId: '',
  providerName: '',
  field: 'bindRoles',
  roles: [],
})

const inspectingProvider = computed(
  () => providers.value.find((p) => p.id === inspectingId.value) ?? null,
)
const inspectingQuota = computed(() =>
  inspectingId.value ? (quotas[inspectingId.value] ?? null) : null,
)
const inspectingDraft = computed(() =>
  inspectingId.value ? drafts[inspectingId.value] : undefined,
)
const managedProviders = computed(() =>
  providers.value.filter((p) => p.serverModel === 'ADMIN_MANAGED_SERVER'),
)

interface ManagedServerRow {
  provider: MusicProviderView
  server: MusicNasServerView
  showcase: MusicShowcaseView | undefined
}

const allManagedServers = computed<ManagedServerRow[]>(() => {
  const rows: ManagedServerRow[] = []
  for (const prov of managedProviders.value) {
    const showcaseMap = new Map<string, MusicShowcaseView>()
    for (const sc of showcasesByProvider[prov.id] ?? []) {
      showcaseMap.set(sc.serverId, sc)
    }
    const list = (serversByProvider[prov.id] ?? [])
      .slice()
      .sort((a, b) => Number(a.retired) - Number(b.retired))
    for (const server of list) {
      rows.push({
        provider: prov,
        server,
        showcase: showcaseMap.get(server.serverId),
      })
    }
  }
  return rows
})

const activeManagedServerTotal = computed(() =>
  allManagedServers.value.filter((item) => !item.server.retired).length,
)

function openInspector(id: string) {
  inspectingId.value = id
}

function openCreateServer(providerId?: string) {
  editServerTarget.value = null
  showcaseTarget.value = null
  createInitialProviderId.value = providerId ?? null
  createServerOpen.value = true
}

function openEditServer(prov: MusicProviderView, srv: MusicNasServerView) {
  createServerOpen.value = false
  showcaseTarget.value = null
  editServerTarget.value = { provider: prov, server: srv }
}

function openShowcaseModal(prov: MusicProviderView, serverId: string) {
  createServerOpen.value = false
  editServerTarget.value = null
  showcaseTarget.value = { provider: prov, serverId }
}

async function loadProviderState(prov: MusicProviderView) {
  const generation = (rowLoads.get(prov.id) ?? 0) + 1
  rowLoads.set(prov.id, generation)
  const isManaged = prov.serverModel === 'ADMIN_MANAGED_SERVER'
  const hasShowcase = prov.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE'
  const [polRes, quoRes, srvRes, scRes] = await Promise.all([
    musicConsoleApi.getConsoleProviderPolicy({ p: prov.id }),
    musicConsoleApi.getConsoleProviderQuota({ p: prov.id }),
    isManaged
      ? musicConsoleApi.listConsoleNasServers({ p: prov.id })
      : Promise.resolve(null),
    isManaged && hasShowcase
      ? musicConsoleApi.getConsoleShowcase({ p: prov.id })
      : Promise.resolve(null),
  ])
  if (rowLoads.get(prov.id) !== generation) return
  reconcileDraft(prov, polRes.data, quoRes.data)
  policies[prov.id] = polRes.data
  quotas[prov.id] = quoRes.data
  if (polRes.data.cloudPlaybackEnabled !== undefined) {
    prov.cloudPlaybackEnabled = polRes.data.cloudPlaybackEnabled
  }
  if (srvRes) {
    serversByProvider[prov.id] = srvRes.data.items ?? []
  } else {
    delete serversByProvider[prov.id]
  }
  if (scRes) {
    showcasesByProvider[prov.id] = scRes.data.items ?? []
  } else {
    delete showcasesByProvider[prov.id]
  }
}

function sameSet(a: string[], b: Iterable<string> | undefined): boolean {
  const sa = [...a].map((x) => x.trim()).filter(Boolean).sort()
  const sb = [...(b ?? [])].map((x) => x.trim()).filter(Boolean).sort()
  return sa.length === sb.length && sa.every((v, i) => v === sb[i])
}

// A role allowlist belongs to its audience mode. Refresh both together.
function changedFields(base: RowDraft, draft: RowDraft): Partial<RowDraft> {
  const changes: Partial<RowDraft> = {}
  if (base.enabled !== draft.enabled) changes.enabled = draft.enabled
  if (base.libraryWriteMode !== draft.libraryWriteMode) {
    changes.libraryWriteMode = draft.libraryWriteMode
  }
  if (
    draft.cloudPlaybackEnabled !== undefined &&
    draft.cloudPlaybackEnabled !== base.cloudPlaybackEnabled
  ) {
    changes.cloudPlaybackEnabled = draft.cloudPlaybackEnabled
  }
  if (Number(draft.effectiveMaxBindings) !== base.effectiveMaxBindings) {
    changes.effectiveMaxBindings = draft.effectiveMaxBindings
  }
  if (
    draft.publicReadMode !== base.publicReadMode ||
    (draft.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
      !sameSet(draft.publicReadRoles, base.publicReadRoles))
  ) {
    changes.publicReadMode = draft.publicReadMode
    changes.publicReadRoles = draft.publicReadRoles
  }
  if (
    draft.bindMode !== base.bindMode ||
    (draft.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
      !sameSet(draft.bindRoles, base.bindRoles))
  ) {
    changes.bindMode = draft.bindMode
    changes.bindRoles = draft.bindRoles
  }
  return changes
}

function rowChanges(id: string): Partial<RowDraft> {
  const provider = providers.value.find((p) => p.id === id)
  const policy = policies[id]
  const quota = quotas[id]
  const draft = drafts[id]
  if (!provider || !policy || !quota || !draft) return {}
  return changedFields(makeDraft(provider, policy, quota), draft)
}

function reconcileDraft(
  provider: MusicProviderView,
  policy: MusicProviderPolicyView,
  quota: MusicProviderQuotaView,
) {
  const id = provider.id
  const incoming = makeDraft(provider, policy, quota)
  const oldPolicy = policies[id]
  const oldQuota = quotas[id]
  const draft = drafts[id]
  if (!draft || !oldPolicy || !oldQuota) {
    drafts[id] = incoming
    return
  }
  // Diff against the previous snapshot before replacing it with the server's new version.
  const baseline = makeDraft(provider, oldPolicy, oldQuota)
  const local = changedFields(baseline, draft)
  const remote = changedFields(baseline, incoming)
  const merged = { ...incoming, ...local }
  const pending = changedFields(incoming, merged)
  const previous = conflictingFields.get(id)
  const keys = Object.keys(pending) as (keyof RowDraft)[]
  conflictingFields.set(id, new Set(keys.filter((key) => key in remote || previous?.has(key))))
  drafts[id] = merged
}

// A new snapshot is computed for any relevant edit or server refresh. A dialog
// can only authorize the batch that was displayed when it opened.
const pendingRows = computed(() =>
  providers.value
    .map((provider) => ({ provider, edits: rowChanges(provider.id) }))
    .filter(({ edits }) => Object.keys(edits).length > 0),
)
const dirtyIds = computed(() => pendingRows.value.map(({ provider }) => provider.id))
const hasDirty = computed(() => dirtyIds.value.length > 0)

useUnsavedChangesWarning(hasDirty)

function makeDraft(
  provider: MusicProviderView,
  pol: MusicProviderPolicyView,
  quo: MusicProviderQuotaView,
): RowDraft {
  const accountOnly = provider.accessModel === 'ACCOUNT_ONLY'
  return {
    enabled: pol.enabled,
    publicReadMode: accountOnly ? MusicProviderPolicyViewBindModeEnum.Disabled : pol.publicReadMode,
    publicReadRoles: Array.from(pol.publicReadRoles ?? []),
    bindMode:
      pol.bindMode === MusicProviderPolicyViewBindModeEnum.All
        ? MusicProviderPolicyViewBindModeEnum.AdminOnly
        : pol.bindMode,
    bindRoles: Array.from(pol.bindRoles ?? []),
    libraryWriteMode: pol.libraryWriteMode,
    cloudPlaybackEnabled: pol.cloudPlaybackEnabled,
    effectiveMaxBindings: quo.effectiveMaxBindings,
  }
}

async function loadAll() {
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    const list = (data.items ?? []).slice().sort((a, b) => a.order - b.order)
    providers.value = list
    await Promise.all(list.map((prov) => loadProviderState(prov)))
    consumeRegisterServerQuery()
  } catch (e) {
    loadError.value = formatApiError(e, '加载音源失败')
  } finally {
    loading.value = false
  }
}

async function refreshSingle(providerId: string) {
  const prov = providers.value.find((p) => p.id === providerId)
  if (!prov) return
  try {
    await loadProviderState(prov)
  } catch {
    // ignore
  }
}

function retireServer(prov: MusicProviderView, srv: MusicNasServerView) {
  Dialog.warning({
    title: '永久退役服务器',
    description: `「${srv.displayName}」退役后立即阻断所有请求且 ID 不可复用。`,
    confirmType: 'danger',
    confirmText: '退役',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicConsoleApi.retireConsoleNasServer({
          ...MUSIC_WRITE_HEADER,
          p: prov.id,
          serverId: srv.serverId,
        })
        Toast.success('已退役')
        await refreshSingle(prov.id)
      } catch (e) {
        Toast.error(formatApiError(e, '退役失败'))
      }
    },
  })
}

function disableShowcase(prov: MusicProviderView, serverId: string) {
  Dialog.warning({
    title: '停用展柜',
    description: '停用后销毁展柜凭据，访客无法继续试听该服务器精选歌单。',
    confirmType: 'danger',
    confirmText: '停用',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicConsoleApi.deleteConsoleShowcase({
          ...MUSIC_WRITE_HEADER,
          p: prov.id,
          serverId,
        })
        Toast.success('已停用展柜')
        await refreshSingle(prov.id)
      } catch (e) {
        Toast.error(formatApiError(e, '停用失败'))
      }
    },
  })
}

function consumeRegisterServerQuery() {
  const raw = route.query.registerServer
  const targetId = typeof raw === 'string' ? raw.trim() : ''
  if (!targetId) return
  const target = managedProviders.value.find((p) => p.id === targetId)
  if (!target) return
  openCreateServer(target.id)
  const restQuery = { ...route.query }
  delete restQuery.registerServer
  void router.replace({ query: restQuery })
}

watch(
  () => route.query.registerServer,
  () => {
    consumeRegisterServerQuery()
  },
)

function resetDrafts() {
  conflictingFields.clear()
  for (const prov of providers.value) {
    const pol = policies[prov.id]
    const quo = quotas[prov.id]
    if (pol && quo) drafts[prov.id] = makeDraft(prov, pol, quo)
  }
}

function pickPublicMode(prov: MusicProviderView, mode: AudienceMode) {
  const d = drafts[prov.id]
  if (!d) return
  d.publicReadMode = mode
  if (mode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist) {
    openRoleModal(prov, 'publicReadRoles')
  }
}

function pickBindMode(prov: MusicProviderView, mode: AudienceMode) {
  const d = drafts[prov.id]
  if (!d) return
  d.bindMode = mode
  if (mode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist) {
    openRoleModal(prov, 'bindRoles')
  }
}

function openRoleModal(prov: MusicProviderView, field: 'publicReadRoles' | 'bindRoles') {
  const d = drafts[prov.id]
  if (!d) return
  roleModal.value = {
    open: true,
    providerId: prov.id,
    providerName: prov.displayName,
    field,
    roles: [...d[field]],
  }
}

function confirmRoles() {
  const m = roleModal.value
  const d = drafts[m.providerId]
  if (d) {
    d[m.field] = Array.isArray(m.roles) ? m.roles.map((x) => String(x).trim()).filter(Boolean) : []
  }
  roleModal.value.open = false
}

function stepQuota(id: string, delta: number) {
  const d = drafts[id]
  const cap = quotas[id]?.maxAllowedBindings ?? 1024
  if (!d) return
  d.effectiveMaxBindings = Math.max(0, Math.min(cap, Math.trunc(d.effectiveMaxBindings + delta)))
}

function clampQuotaInput(id: string, raw: string) {
  const d = drafts[id]
  const cap = quotas[id]?.maxAllowedBindings ?? 1024
  if (!d) return
  const n = Number(raw)
  if (!Number.isFinite(n)) return
  d.effectiveMaxBindings = Math.max(0, Math.min(cap, Math.trunc(n)))
}

function occupancyPct(id: string): number {
  const q = quotas[id]
  const d = drafts[id]
  if (!q || !d || d.effectiveMaxBindings <= 0) return q && q.occupied > 0 ? 100 : 0
  return Math.min(100, Math.round((q.occupied / d.effectiveMaxBindings) * 100))
}

function cellLabel(mode: AudienceMode, roles: string[]): string {
  if (mode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist) {
    return roles.length > 0 ? `角色 (${roles.length})` : '选角色'
  }
  return formatAudienceMode(mode)
}

function requestApply() {
  if (saving.value || loading.value) return
  const batch = pendingRows.value
  const conflicts = batch.filter(({ provider, edits }) =>
    Array.from(conflictingFields.get(provider.id) ?? []).some((key) => key in edits),
  )
  if (!conflicts.length) return applyChanges()
  Dialog.warning({
    title: '同一设置已被修改',
    description:
      conflicts.map(({ provider }) => provider.displayName).join('、') +
      ' 的设置有冲突。继续会覆盖冲突项，撤销可恢复站点设置。',
    confirmType: 'danger',
    confirmText: '覆盖并应用',
    cancelText: '取消',
    onConfirm: () => {
      if (batch === pendingRows.value) return applyChanges()
    },
  })
}

async function applyChanges() {
  if (saving.value || loading.value) return
  const targets = pendingRows.value
  if (targets.length === 0) return
  saving.value = true
  try {
    // Policy and quota share a version but load independently. A successful policy
    // write must not turn stale quota data into a current-version overwrite.
    const mixedVersions = targets.some(
      ({ provider: { id }, edits }) =>
        'effectiveMaxBindings' in edits &&
        Object.keys(edits).length > 1 &&
        policies[id]?.poolVersion !== quotas[id]?.poolVersion,
    )
    if (mixedVersions) {
      Toast.info('站点设置有变化，正在刷新。请核对后重新应用')
      await loadAll()
      return
    }
    for (const { provider: prov, edits } of targets) {
      const id = prov.id
      const d = drafts[id]
      const q = quotas[id]
      if (!d || !q) continue
      let version = q.poolVersion

      const accessChanged =
        'enabled' in edits ||
        'publicReadMode' in edits ||
        'bindMode' in edits ||
        'libraryWriteMode' in edits
      const cloudChanged = 'cloudPlaybackEnabled' in edits
      const quotaChanged = 'effectiveMaxBindings' in edits
      if (accessChanged || cloudChanged) {
        if (
          accessChanged &&
          d.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
          d.publicReadRoles.length === 0
        ) {
          Toast.error(`${prov.displayName} 未选公开角色`)
          return
        }
        if (
          accessChanged &&
          d.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
          d.bindRoles.length === 0
        ) {
          Toast.error(`${prov.displayName} 未选绑定角色`)
          return
        }
        const policy = policies[id]!
        const { data } = await musicConsoleApi.updateConsoleProviderPolicy({
          ...MUSIC_WRITE_HEADER,
          p: id,
          musicProviderPolicyUpdateRequest: {
            ...(accessChanged ? {
              enabled: d.enabled,
              publicReadMode:
                prov.accessModel === 'ACCOUNT_ONLY'
                  ? MusicProviderPolicyViewBindModeEnum.Disabled
                  : d.publicReadMode,
              publicReadRoles:
                d.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist
                  ? d.publicReadRoles
                  : [],
              bindMode: d.bindMode,
              bindRoles:
                d.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist ? d.bindRoles : [],
              libraryWriteMode: d.libraryWriteMode,
            } : {}),
            ...(cloudChanged ? { cloudPlaybackEnabled: d.cloudPlaybackEnabled } : {}),
            expectedPoolVersion: policy.poolVersion ?? version,
          },
        })
        version = data.poolVersion
      }

      if (quotaChanged) {
        await musicConsoleApi.updateConsoleProviderQuota({
          ...MUSIC_WRITE_HEADER,
          p: id,
          musicProviderQuotaUpdateRequest: {
            effectiveMaxBindings: d.effectiveMaxBindings,
            expectedPoolVersion: version,
          },
        })
      }
    }
    Toast.success('已应用变更')
    await loadAll()
  } catch (e) {
    Toast.error(formatApiError(e, '保存失败'))
    await loadAll()
  } finally {
    saving.value = false
  }
}

onMounted(() => {
  void loadAll()
})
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
          音源矩阵
          <span class="wb-soft wb-num">{{ providers.length }}</span>
        </span>
        <div class="wb-row">
          <button
            type="button"
            class="wb-cell-btn"
            :aria-expanded="trafficOpen"
            :aria-controls="trafficOpen ? trafficId : undefined"
            @click="trafficOpen = !trafficOpen"
          >
            转发流量
            <RiArrowDownSLine v-if="trafficOpen" aria-hidden="true" />
            <RiArrowRightSLine v-else aria-hidden="true" />
          </button>
          <button
            type="button"
            class="wb-icon-btn"
            title="刷新"
            aria-label="刷新音源矩阵"
            :disabled="loading || saving"
            @click="loadAll"
          >
            <RiRefreshLine />
          </button>
        </div>
      </div>
    </template>

    <ProviderTraffic v-if="trafficOpen" :id="trafficId" :providers="providers" />

    <VLoading v-if="loading && providers.length === 0" />

    <VEmpty v-else-if="providers.length === 0" title="暂无音源" />

    <div v-else class="wb-matrix-wrap">
      <table class="wb-matrix">
        <thead>
          <tr>
            <th>音源</th>
            <th>启停</th>
            <th>公开</th>
            <th>绑定</th>
            <th>写入</th>
            <th>名额</th>
            <th aria-label="详情" />
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="prov in providers"
            :key="prov.id"
            class="wb-matrix-row"
            :class="{
              'wb-matrix-row--dirty': dirtyIds.includes(prov.id),
              'wb-matrix-row--active': inspectingId === prov.id,
            }"
          >
            <!-- 音频标签只读，点击音源名查看详情 -->
            <td>
              <div class="wb-row">
                <button
                  type="button"
                  class="wb-provider-btn"
                  @click="openInspector(prov.id)"
                >
                  <span class="wb-glyph" :style="{ backgroundColor: prov.badge.color }">
                    {{ prov.badge.glyph }}
                  </span>
                  <span>{{ prov.displayName }}</span>
                </button>
                <ProviderAudioDelivery v-if="prov.trackDelivery" :provider="prov" />
                <RiServerLine
                  v-else-if="prov.serverModel === 'ADMIN_MANAGED_SERVER'"
                  class="wb-soft"
                  title="托管服务器"
                  aria-hidden="true"
                />
              </div>
            </td>

            <!-- 启停 -->
            <td>
              <span
                v-if="drafts[prov.id]"
                v-switch-state="{
                  label: `启用 ${prov.displayName}`,
                  checked: drafts[prov.id]!.enabled,
                }"
                class="wb-switch-cell"
              >
                <VSwitch v-model="drafts[prov.id]!.enabled" :disabled="saving" />
              </span>
            </td>

            <!-- 公开读取 -->
            <td>
              <span
                v-if="prov.accessModel === 'ACCOUNT_ONLY'"
                class="wb-cell-na"
                title="仅个人绑定"
              >
                —
              </span>
              <VDropdown v-else-if="drafts[prov.id]">
                <button
                  type="button"
                  class="wb-cell-btn"
                  :class="{
                    'wb-cell-btn--off': drafts[prov.id]!.publicReadMode === 'DISABLED',
                    'wb-cell-btn--role': drafts[prov.id]!.publicReadMode === 'ROLE_ALLOWLIST',
                  }"
                  :disabled="saving"
                >
                  <span>{{ cellLabel(drafts[prov.id]!.publicReadMode, drafts[prov.id]!.publicReadRoles) }}</span>
                  <RiArrowDownSLine aria-hidden="true" />
                </button>
                <template #popper>
                  <VDropdownItem
                    v-for="opt in PUBLIC_AUDIENCE_OPTIONS"
                    :key="opt.value"
                    v-close-popper
                    :selected="drafts[prov.id]!.publicReadMode === opt.value"
                    @click="pickPublicMode(prov, opt.value)"
                  >
                    {{ opt.label }}
                  </VDropdownItem>
                </template>
              </VDropdown>
            </td>

            <!-- 账号绑定（严格排除 ALL） -->
            <td>
              <VDropdown v-if="drafts[prov.id]">
                <button
                  type="button"
                  class="wb-cell-btn"
                  :class="{
                    'wb-cell-btn--off': drafts[prov.id]!.bindMode === 'DISABLED',
                    'wb-cell-btn--role': drafts[prov.id]!.bindMode === 'ROLE_ALLOWLIST',
                  }"
                  :disabled="saving"
                >
                  <span>{{ cellLabel(drafts[prov.id]!.bindMode, drafts[prov.id]!.bindRoles) }}</span>
                  <RiArrowDownSLine aria-hidden="true" />
                </button>
                <template #popper>
                  <VDropdownItem
                    v-for="opt in BIND_AUDIENCE_OPTIONS"
                    :key="opt.value"
                    v-close-popper
                    :selected="drafts[prov.id]!.bindMode === opt.value"
                    @click="pickBindMode(prov, opt.value)"
                  >
                    {{ opt.label }}
                  </VDropdownItem>
                </template>
              </VDropdown>
            </td>

            <!-- 曲库写入 -->
            <td>
              <VDropdown v-if="drafts[prov.id]">
                <button
                  type="button"
                  class="wb-cell-btn"
                  :class="{ 'wb-cell-btn--off': drafts[prov.id]!.libraryWriteMode === 'DISABLED' }"
                  :disabled="saving"
                >
                  <span>{{ formatWriteMode(drafts[prov.id]!.libraryWriteMode) }}</span>
                  <RiArrowDownSLine aria-hidden="true" />
                </button>
                <template #popper>
                  <VDropdownItem
                    v-for="opt in WRITE_OPTIONS"
                    :key="opt.value"
                    v-close-popper
                    :selected="drafts[prov.id]!.libraryWriteMode === opt.value"
                    @click="drafts[prov.id]!.libraryWriteMode = opt.value"
                  >
                    {{ opt.label }}
                  </VDropdownItem>
                </template>
              </VDropdown>
            </td>

            <!-- 名额行内步进 + 等宽 4px 占用条 -->
            <td>
              <div v-if="drafts[prov.id] && quotas[prov.id]" class="wb-quota-cell">
                <div class="wb-quota-stack">
                  <div class="wb-stepper">
                    <button
                      type="button"
                      class="wb-stepper-btn"
                      aria-label="减少名额"
                      :aria-description="prov.displayName"
                      :disabled="saving || drafts[prov.id]!.effectiveMaxBindings <= 0"
                      @click="stepQuota(prov.id, -1)"
                    >
                      −
                    </button>
                    <input
                      type="number"
                      class="wb-stepper-input"
                      :value="drafts[prov.id]!.effectiveMaxBindings"
                      :min="0"
                      :max="quotas[prov.id]!.maxAllowedBindings"
                      :disabled="saving"
                      :aria-label="`${prov.displayName}名额上限`"
                      @input="clampQuotaInput(prov.id, ($event.target as HTMLInputElement).value)"
                    />
                    <button
                      type="button"
                      class="wb-stepper-btn"
                      aria-label="增加名额"
                      :aria-description="prov.displayName"
                      :disabled="
                        saving ||
                        drafts[prov.id]!.effectiveMaxBindings >= quotas[prov.id]!.maxAllowedBindings
                      "
                      @click="stepQuota(prov.id, 1)"
                    >
                      +
                    </button>
                  </div>
                  <div class="wb-bar" aria-hidden="true">
                    <span
                      class="wb-bar-seg"
                      :class="occupancyPct(prov.id) >= 100 ? 'wb-bar-seg--warn' : 'wb-bar-seg--ok'"
                      :style="{ width: `${occupancyPct(prov.id)}%` }"
                    />
                  </div>
                </div>
                <span class="wb-soft wb-num" title="已占用">
                  {{ quotas[prov.id]!.occupied }}/{{ drafts[prov.id]!.effectiveMaxBindings }}
                </span>
              </div>
            </td>

            <!-- 右侧 Inspector 抽屉入口 -->
            <td style="text-align: right; width: 2.5rem">
              <button
                type="button"
                class="wb-icon-btn"
                title="账号与指标"
                :aria-label="`查看 ${prov.displayName} 详情`"
                @click="openInspector(prov.id)"
              >
                <RiArrowRightSLine class="wb-chevron" />
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </VCard>

  <!-- 顶层托管服务器卡片：全页唯一入口，1 次点击直达注册 / 编辑 / 展柜 -->
  <VCard v-if="managedProviders.length > 0" flush>
    <template #header>
      <div class="wb-head">
        <span class="wb-title">
          托管服务器
          <span class="wb-soft wb-num">{{ activeManagedServerTotal }}</span>
        </span>
        <VButton size="xs" color="neutral" variant="solid" @click="openCreateServer()">
          <template #icon><RiAddLine /></template>
          注册服务器
        </VButton>
      </div>
    </template>

    <div v-if="allManagedServers.length === 0" class="wb-quiet-empty">尚未注册托管服务器</div>

    <div v-else>
      <div
        v-for="item in allManagedServers"
        :key="`${item.provider.id}:${item.server.serverId}`"
        class="wb-server-row"
      >
        <div class="wb-row" style="flex: 1">
          <span
            class="wb-glyph wb-glyph--sm"
            :style="{ backgroundColor: item.provider.badge.color }"
          >
            {{ item.provider.badge.glyph }}
          </span>
          <div class="wb-stack wb-trunc" style="gap: 0.1rem">
            <div class="wb-row">
              <span
                class="wb-dot"
                :class="item.server.retired ? '' : 'wb-dot--ok'"
                :title="item.server.retired ? '已退役' : '运行中'"
              />
              <span class="wb-trunc" style="font-size: 0.875rem; font-weight: 500">
                {{ item.server.displayName }}
              </span>
              <span class="wb-soft wb-trunc">{{ item.provider.displayName }}</span>
            </div>
            <span class="wb-soft wb-mono wb-trunc" :title="item.server.baseUrl">
              {{ formatHostHint(item.server.baseUrl) || '中继发现' }}
            </span>
          </div>
        </div>

        <div class="wb-row">
          <span
            v-if="item.server.spkiSha256Pins.length > 0"
            class="wb-row wb-soft wb-num"
            :title="`TLS SPKI Pin ×${item.server.spkiSha256Pins.length}`"
            style="gap: 0.15rem"
          >
            <RiShieldKeyholeLine />{{ item.server.spkiSha256Pins.length }}
          </span>
          <span class="wb-soft wb-num" title="最大并发流">
            {{ item.server.maxConcurrentStreams }}流
          </span>
          <VTag
            v-if="
              item.provider.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE' &&
              item.showcase?.active
            "
            size="sm"
            color="info"
          >
            展柜
          </VTag>
          <VTag
            v-if="isLanAccessIncomplete(item.server)"
            size="sm"
            color="danger"
            dot
          >
            内网未放行
          </VTag>
          <VTag v-if="item.server.retired" size="sm">已退役</VTag>
          <VDropdown v-if="!item.server.retired">
            <button type="button" class="wb-icon-btn" aria-label="服务器操作">
              <RiMore2Fill />
            </button>
            <template #popper>
              <VDropdownItem v-close-popper @click="openEditServer(item.provider, item.server)">
                编辑 / Pin
              </VDropdownItem>
              <VDropdownItem
                v-if="item.provider.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE'"
                v-close-popper
                @click="openShowcaseModal(item.provider, item.server.serverId)"
              >
                {{ item.showcase?.active ? '更新展柜' : '启用展柜' }}
              </VDropdownItem>
              <VDropdownItem
                v-if="
                  item.provider.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE' &&
                  item.showcase?.active
                "
                v-close-popper
                type="danger"
                @click="disableShowcase(item.provider, item.server.serverId)"
              >
                停用展柜
              </VDropdownItem>
              <VDropdownDivider />
              <VDropdownItem
                v-close-popper
                type="danger"
                @click="retireServer(item.provider, item.server)"
              >
                永久退役
              </VDropdownItem>
            </template>
          </VDropdown>
        </div>
      </div>
    </div>
  </VCard>

  <!-- 底部悬浮变更条 -->
  <Transition name="wb-pill">
    <div v-if="hasDirty" class="wb-dirty-bar" role="status">
      <span class="wb-muted wb-num">{{ dirtyIds.length }} 项待应用</span>
      <VSpace spacing="xs">
        <VButton size="xs" :disabled="saving" @click="resetDrafts">撤销</VButton>
        <VButton size="xs" color="neutral" variant="solid" :disabled="loading" :loading="saving" @click="requestApply">应用</VButton>
      </VSpace>
    </div>
  </Transition>

  <!-- 角色白名单选择弹窗（官方 roleSelect） -->
  <VModal
    v-model:visible="roleModal.open"
    :width="440"
    :title="`${roleModal.providerName} · ${roleModal.field === 'publicReadRoles' ? '公开角色' : '绑定角色'}`"
  >
    <FormKit
      id="wb-role-select-form"
      type="form"
      :actions="false"
      @submit="confirmRoles"
    >
      <FormKit
        v-model="roleModal.roles"
        type="roleSelect"
        name="roles"
        label="允许角色"
        multiple
        validation="required"
      />
    </FormKit>
    <template #footer>
      <VSpace>
        <VButton color="neutral" variant="solid" @click="submitForm('wb-role-select-form')">确定</VButton>
        <VButton @click="roleModal.open = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- L3 右侧滑出 Inspector 抽屉 -->
  <ProviderInspectorDrawer
    :provider="inspectingProvider"
    :quota="inspectingQuota"
    @close="inspectingId = null"
    @mutated="refreshSingle"
  >
    <template #playback>
      <div
        v-if="inspectingProvider && inspectingDraft?.cloudPlaybackEnabled !== undefined"
        v-switch-state="{ label: '云盘播放', checked: inspectingDraft.cloudPlaybackEnabled }"
        class="wb-row wb-row--between"
      >
        <div class="wb-stack">
          <span>云盘播放</span>
          <span class="wb-soft">
            开启后，云盘音频经站点转发，占用出口带宽。关闭后仍可浏览。
          </span>
          <span
            v-if="inspectingDraft.cloudPlaybackEnabled !== policies[inspectingProvider.id]?.cloudPlaybackEnabled"
            class="wb-soft"
            role="status"
          >
            关闭详情后点「应用」生效
          </span>
        </div>
        <VSwitch v-model="inspectingDraft.cloudPlaybackEnabled" :disabled="saving" />
      </div>
    </template>
  </ProviderInspectorDrawer>

  <!-- 顶层常驻服务器管理弹窗（严禁 v-if，保证 VModal 严格从 false->true 触发） -->
  <ProviderServerModals
    v-model:create-open="createServerOpen"
    v-model:edit-target="editServerTarget"
    v-model:showcase-target="showcaseTarget"
    :providers="managedProviders"
    :initial-provider-id="createInitialProviderId"
    @saved="refreshSingle"
  />
</template>
