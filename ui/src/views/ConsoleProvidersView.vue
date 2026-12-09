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
import { computed, onMounted, reactive, ref, watch } from 'vue'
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
import { formatAudienceMode, formatHostHint, formatWriteMode } from './musicLabels'
import ProviderInspectorDrawer from './providers/ProviderInspectorDrawer.vue'
import ProviderServerModals from './providers/ProviderServerModals.vue'

interface RowDraft {
  enabled: boolean
  publicReadMode: AudienceMode
  publicReadRoles: string[]
  bindMode: AudienceMode
  bindRoles: string[]
  libraryWriteMode: LibraryWriteMode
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
const policies = reactive<Record<string, MusicProviderPolicyView>>({})
const quotas = reactive<Record<string, MusicProviderQuotaView>>({})
const serversByProvider = reactive<Record<string, MusicNasServerView[]>>({})
const showcasesByProvider = reactive<Record<string, MusicShowcaseView[]>>({})
const drafts = reactive<Record<string, RowDraft>>({})
const loading = ref(false)
const saving = ref(false)
const loadError = ref('')
const inspectingId = ref<string | null>(null)
const inspectingTab = ref<'accounts' | 'servers' | 'metrics' | undefined>(undefined)
const inspectingNonce = ref(0)
const drawerRefreshKey = ref(0)

// 顶层服务器注册 / 编辑 / 展柜弹窗状态（直达，免进 L3 抽屉）
const serverModalProvider = ref<MusicProviderView | null>(null)
const createServerOpen = ref(false)
const editServer = ref<MusicNasServerView | null>(null)
const showcaseServerId = ref<string | null>(null)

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
const managedProviders = computed(() =>
  providers.value.filter((p) => p.serverModel === 'ADMIN_MANAGED_SERVER'),
)

function activeServerCount(id: string): number {
  return (serversByProvider[id] ?? []).filter((s) => !s.retired).length
}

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

function openInspector(id: string, tab?: 'accounts' | 'servers' | 'metrics') {
  inspectingTab.value = tab
  inspectingId.value = id
  inspectingNonce.value += 1
}

function openCreateServer(prov: MusicProviderView) {
  serverModalProvider.value = prov
  editServer.value = null
  showcaseServerId.value = null
  createServerOpen.value = true
}

function openEditServer(prov: MusicProviderView, srv: MusicNasServerView) {
  serverModalProvider.value = prov
  createServerOpen.value = false
  showcaseServerId.value = null
  editServer.value = srv
}

function openShowcaseModal(prov: MusicProviderView, serverId: string) {
  serverModalProvider.value = prov
  createServerOpen.value = false
  editServer.value = null
  showcaseServerId.value = serverId
}

async function loadProviderState(prov: MusicProviderView) {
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
  policies[prov.id] = polRes.data
  quotas[prov.id] = quoRes.data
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
  if (!isRowDirty(prov.id)) {
    syncDraft(prov, polRes.data, quoRes.data)
  }
}

function sameSet(a: string[], b: Iterable<string> | undefined): boolean {
  const sa = [...a].map((x) => x.trim()).filter(Boolean).sort()
  const sb = [...(b ?? [])].map((x) => x.trim()).filter(Boolean).sort()
  return sa.length === sb.length && sa.every((v, i) => v === sb[i])
}

function isPolicyChanged(id: string): boolean {
  const p = policies[id]
  const d = drafts[id]
  if (!p || !d) return false
  const origBind =
    p.bindMode === MusicProviderPolicyViewBindModeEnum.All
      ? MusicProviderPolicyViewBindModeEnum.AdminOnly
      : p.bindMode
  const accountOnly = providers.value.find((x) => x.id === id)?.accessModel === 'ACCOUNT_ONLY'
  const origPub = accountOnly ? MusicProviderPolicyViewBindModeEnum.Disabled : p.publicReadMode
  return (
    d.enabled !== p.enabled ||
    d.publicReadMode !== origPub ||
    d.bindMode !== origBind ||
    d.libraryWriteMode !== p.libraryWriteMode ||
    (d.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
      !sameSet(d.publicReadRoles, p.publicReadRoles)) ||
    (d.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
      !sameSet(d.bindRoles, p.bindRoles))
  )
}

function isQuotaChanged(id: string): boolean {
  const q = quotas[id]
  const d = drafts[id]
  if (!q || !d) return false
  return Number(d.effectiveMaxBindings) !== q.effectiveMaxBindings
}

function isRowDirty(id: string): boolean {
  return isPolicyChanged(id) || isQuotaChanged(id)
}

const dirtyIds = computed(() => providers.value.map((p) => p.id).filter(isRowDirty))
const hasDirty = computed(() => dirtyIds.value.length > 0)

useUnsavedChangesWarning(hasDirty)

function syncDraft(provider: MusicProviderView, pol: MusicProviderPolicyView, quo: MusicProviderQuotaView) {
  const accountOnly = provider.accessModel === 'ACCOUNT_ONLY'
  drafts[provider.id] = {
    enabled: pol.enabled,
    publicReadMode: accountOnly ? MusicProviderPolicyViewBindModeEnum.Disabled : pol.publicReadMode,
    publicReadRoles: Array.from(pol.publicReadRoles ?? []),
    bindMode:
      pol.bindMode === MusicProviderPolicyViewBindModeEnum.All
        ? MusicProviderPolicyViewBindModeEnum.AdminOnly
        : pol.bindMode,
    bindRoles: Array.from(pol.bindRoles ?? []),
    libraryWriteMode: pol.libraryWriteMode,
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

async function handleServerModalSaved() {
  const pid = serverModalProvider.value?.id
  if (pid) {
    await refreshSingle(pid)
  }
  drawerRefreshKey.value += 1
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
        drawerRefreshKey.value += 1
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
        drawerRefreshKey.value += 1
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
  openCreateServer(target)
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
  for (const prov of providers.value) {
    const pol = policies[prov.id]
    const quo = quotas[prov.id]
    if (pol && quo) syncDraft(prov, pol, quo)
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

async function applyChanges() {
  const targets = [...dirtyIds.value]
  if (targets.length === 0) return
  saving.value = true
  try {
    for (const id of targets) {
      const prov = providers.value.find((p) => p.id === id)
      const d = drafts[id]
      const q = quotas[id]
      if (!prov || !d || !q) continue
      let version = q.poolVersion

      if (isPolicyChanged(id)) {
        if (
          d.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
          d.publicReadRoles.length === 0
        ) {
          Toast.error(`${prov.displayName} 未选公开角色`)
          return
        }
        if (
          d.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist &&
          d.bindRoles.length === 0
        ) {
          Toast.error(`${prov.displayName} 未选绑定角色`)
          return
        }
        const { data } = await musicConsoleApi.updateConsoleProviderPolicy({
          ...MUSIC_WRITE_HEADER,
          p: id,
          musicProviderPolicyUpdateRequest: {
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
            expectedPoolVersion: version,
          },
        })
        version = data.poolVersion
      }

      if (isQuotaChanged(id)) {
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
    type="error"
    title="加载失败"
    :description="loadError"
    closable
    @close="loadError = ''"
  />

  <VCard :body-class="['wb-flush']">
    <template #header>
      <div class="wb-head">
        <span class="wb-title">
          音源矩阵
          <span class="wb-soft wb-num">{{ providers.length }}</span>
        </span>
        <button
          type="button"
          class="wb-icon-btn"
          title="刷新"
          aria-label="刷新音源矩阵"
          :disabled="loading"
          @click="loadAll"
        >
          <RiRefreshLine />
        </button>
      </div>
    </template>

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
              'wb-matrix-row--dirty': isRowDirty(prov.id),
              'wb-matrix-row--active': inspectingId === prov.id,
            }"
          >
            <!-- 音源（托管源直接附带服务器状态/注册入口） -->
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
                <button
                  v-if="prov.serverModel === 'ADMIN_MANAGED_SERVER'"
                  type="button"
                  class="wb-server-pill"
                  :class="{ 'wb-server-pill--empty': activeServerCount(prov.id) === 0 }"
                  :title="activeServerCount(prov.id) > 0 ? '管理服务器' : '注册服务器'"
                  @click="
                    activeServerCount(prov.id) > 0
                      ? openInspector(prov.id, 'servers')
                      : openCreateServer(prov)
                  "
                >
                  <span
                    class="wb-dot"
                    :class="activeServerCount(prov.id) > 0 ? 'wb-dot--ok' : 'wb-dot--warn'"
                    aria-hidden="true"
                  />
                  <RiServerLine v-if="activeServerCount(prov.id) > 0" aria-hidden="true" />
                  <span class="wb-num">
                    {{
                      activeServerCount(prov.id) > 0
                        ? `${activeServerCount(prov.id)} 台`
                        : '+ 服务器'
                    }}
                  </span>
                </button>
              </div>
            </td>

            <!-- 启停 -->
            <td>
              <span v-if="drafts[prov.id]" class="wb-switch-cell">
                <VSwitch
                  v-model="drafts[prov.id]!.enabled"
                  :disabled="saving"
                />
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
                      :disabled="saving || drafts[prov.id]!.effectiveMaxBindings >= quotas[prov.id]!.maxAllowedBindings"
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

  <!-- 顶层托管服务器卡片：1 次点击直达注册 / 编辑 / 展柜 -->
  <VCard v-if="managedProviders.length > 0" :body-class="['wb-flush']">
    <template #header>
      <div class="wb-head">
        <span class="wb-title">
          托管服务器
          <span class="wb-soft wb-num">{{ activeManagedServerTotal }}</span>
        </span>
        <VButton
          v-if="managedProviders.length === 1"
          size="xs"
          type="secondary"
          @click="openCreateServer(managedProviders[0]!)"
        >
          <template #icon><RiAddLine /></template>
          注册服务器
        </VButton>
        <VDropdown v-else>
          <VButton size="xs" type="secondary">
            <template #icon><RiAddLine /></template>
            注册服务器
          </VButton>
          <template #popper>
            <VDropdownItem
              v-for="mp in managedProviders"
              :key="mp.id"
              v-close-popper
              @click="openCreateServer(mp)"
            >
              <span class="wb-row">
                <span class="wb-glyph wb-glyph--sm" :style="{ backgroundColor: mp.badge.color }">
                  {{ mp.badge.glyph }}
                </span>
                <span>{{ mp.displayName }}</span>
              </span>
            </VDropdownItem>
          </template>
        </VDropdown>
      </div>
    </template>

    <div v-if="allManagedServers.length === 0" class="wb-servers-empty">
      <span class="wb-soft">尚未注册托管服务器</span>
      <div class="wb-tags" style="justify-content: center">
        <VButton
          v-for="mp in managedProviders"
          :key="mp.id"
          size="xs"
          @click="openCreateServer(mp)"
        >
          <template #icon><RiAddLine /></template>
          {{ mp.displayName }}
        </VButton>
      </div>
    </div>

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
            theme="primary"
          >
            展柜
          </VTag>
          <VTag v-if="item.server.retired">已退役</VTag>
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
        <VButton size="xs" type="secondary" :loading="saving" @click="applyChanges">应用</VButton>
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
        <VButton type="secondary" @click="submitForm('wb-role-select-form')">确定</VButton>
        <VButton @click="roleModal.open = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- L3 右侧滑出 Inspector 抽屉 -->
  <ProviderInspectorDrawer
    :provider="inspectingProvider"
    :quota="inspectingQuota"
    :initial-tab="inspectingTab"
    :open-nonce="inspectingNonce"
    :refresh-key="drawerRefreshKey"
    @close="inspectingId = null"
    @mutated="refreshSingle"
  />

  <!-- 顶层直达服务器管理弹窗 -->
  <ProviderServerModals
    v-if="serverModalProvider"
    :provider="serverModalProvider"
    v-model:create-open="createServerOpen"
    v-model:edit-server="editServer"
    v-model:showcase-server-id="showcaseServerId"
    @saved="handleServerModalSaved"
  />
</template>
