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
  VMenu,
  VMenuItem,
  VModal,
  VPagination,
  VSpace,
  VStatusDot,
  VSwitch,
  VTabbar,
  VTag,
  vClosePopper,
} from '@halo-dev/components'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import RiAddCircleLine from '~icons/ri/add-circle-line'
import RiCloseLine from '~icons/ri/close-line'
import RiFilter3Line from '~icons/ri/filter-3-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import RiSearchLine from '~icons/ri/search-line'
import {
  formatApiError,
  formatBytes,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicPublicApi,
  MusicProviderPolicyViewBindModeEnum,
  MusicProviderPolicyViewLibraryWriteModeEnum,
  type MusicAccountBindingAuditView,
  type MusicAuthFlowView,
  type MusicDenylistEntryView,
  type MusicNasServerView,
  type MusicProviderPolicyView,
  type MusicProviderPolicyViewBindModeEnum as AudienceMode,
  type MusicProviderPolicyViewLibraryWriteModeEnum as LibraryWriteMode,
  type MusicProviderQuotaView,
  type MusicProviderView,
  type MusicReservationAuditView,
  type MusicShowcaseView,
} from '@/api'
import InfoTip from '@/components/InfoTip.vue'
import StringListInput from '@/components/StringListInput.vue'
import { useUnsavedChangesWarning } from '@/composables/useUnsavedChangesWarning'
import {
  formatAccessModel,
  formatAudienceMode,
  formatBindingStatus,
  formatCapability,
  formatDateTime,
  formatFieldLabel,
  isSensitiveField,
} from './musicLabels'

const PUBLIC_READ_ALL_OPTIONS: Array<{ value: AudienceMode; label: string }> = [
  { value: MusicProviderPolicyViewBindModeEnum.All, label: '所有人（含游客）' },
  { value: MusicProviderPolicyViewBindModeEnum.Authenticated, label: '仅已登录用户' },
  { value: MusicProviderPolicyViewBindModeEnum.RoleAllowlist, label: '指定角色' },
  { value: MusicProviderPolicyViewBindModeEnum.AdminOnly, label: '仅管理员' },
  { value: MusicProviderPolicyViewBindModeEnum.Disabled, label: '关闭' },
]

/** 账号绑定严格排除 ALL：匿名游客无法绑定个人账号。 */
const BIND_AUDIENCE_OPTIONS: Array<{ value: AudienceMode; label: string }> = [
  { value: MusicProviderPolicyViewBindModeEnum.Authenticated, label: '仅已登录用户' },
  { value: MusicProviderPolicyViewBindModeEnum.RoleAllowlist, label: '指定角色' },
  { value: MusicProviderPolicyViewBindModeEnum.AdminOnly, label: '仅管理员' },
  { value: MusicProviderPolicyViewBindModeEnum.Disabled, label: '关闭' },
]

const WRITE_OPTIONS: Array<{ value: LibraryWriteMode; label: string }> = [
  { value: MusicProviderPolicyViewLibraryWriteModeEnum.InheritBind, label: '跟随绑定资格' },
  { value: MusicProviderPolicyViewLibraryWriteModeEnum.AdminOnly, label: '仅管理员可写' },
  { value: MusicProviderPolicyViewLibraryWriteModeEnum.Disabled, label: '全局只读' },
]

const PIN_TAGS = ['主 Pin', '下一把 Pin']

const providers = ref<MusicProviderView[]>([])
const selectedId = ref('')
const loading = ref(false)
const detailLoading = ref(false)
const busy = ref(false)
const loadError = ref('')

const policy = ref<MusicProviderPolicyView | null>(null)
const quota = ref<MusicProviderQuotaView | null>(null)
const servers = ref<MusicNasServerView[]>([])
const showcases = ref<MusicShowcaseView[]>([])
const bindings = ref<MusicAccountBindingAuditView[]>([])
const reservations = ref<MusicReservationAuditView[]>([])
const denylist = ref<MusicDenylistEntryView[]>([])

const policyForm = reactive<{
  enabled: boolean
  publicReadMode: AudienceMode
  publicReadRoles: string[]
  bindMode: AudienceMode
  bindRoles: string[]
  libraryWriteMode: LibraryWriteMode
}>({
  enabled: true,
  publicReadMode: MusicProviderPolicyViewBindModeEnum.All,
  publicReadRoles: [],
  bindMode: MusicProviderPolicyViewBindModeEnum.AdminOnly,
  bindRoles: [],
  libraryWriteMode: MusicProviderPolicyViewLibraryWriteModeEnum.InheritBind,
})

const quotaInput = ref(1)
const savedPolicySnap = ref('')
const savedQuotaSnap = ref(1)

// 账号池子页签、搜索、筛选与分页
const poolTab = ref<'bindings' | 'reservations' | 'denylist'>('bindings')
const poolQuery = ref('')
const statusFilter = ref<string>('ALL')
const poolPage = ref(1)
const poolSize = ref(10)

// 弹窗状态使用 ref，规避 vue-tsc 3.3 多根 VModal 中对 reactive 的解包误报
const createServerVisible = ref(false)
const createServerForm = ref({
  displayName: '',
  baseUrl: '',
  fnId: '',
  maxConcurrentStreams: 8,
  allowLan: false,
  allowedLanCidrs: [] as string[],
  spkiPins: [] as string[],
})

// 编辑 NAS 服务器弹窗（非身份属性与双 SPKI Pin 轮换）
const editServerVisible = ref(false)
const editingServer = ref<MusicNasServerView | null>(null)
const editServerForm = ref({
  displayName: '',
  maxConcurrentStreams: 8,
  spkiPins: [] as string[],
})

// Showcase 展柜配置弹窗（完全由后端 showcaseAuthFlows 驱动）
const showcaseVisible = ref(false)
const showcaseForm = ref<{
  serverId: string
  flowId: string
  credentials: Record<string, string>
  ack: boolean
}>({
  serverId: '',
  flowId: '',
  credentials: {},
  ack: false,
})

// 强退 / 取消占位弹窗（含审计原因与 deny 开关）
const actionModal = ref<{
  visible: boolean
  mode: 'revoke' | 'cancel-res'
  bindingId: string
  ownerKey: string
  opId: string
  label: string
  deny: boolean
  reason: string
}>({
  visible: false,
  mode: 'revoke',
  bindingId: '',
  ownerKey: '',
  opId: '',
  label: '',
  deny: false,
  reason: '',
})

const showTechDetails = ref(false)

const current = computed(() => providers.value.find((p) => p.id === selectedId.value) ?? null)
const isManagedServer = computed(() => current.value?.serverModel === 'ADMIN_MANAGED_SERVER')
const isAccountOnly = computed(() => current.value?.accessModel === 'ACCOUNT_ONLY')
const supportsShowcase = computed(() => current.value?.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE')
const supportsRelay = computed(() => Boolean(current.value?.supportsRelayDiscovery))

const showcaseFlows = computed<MusicAuthFlowView[]>(() => current.value?.showcaseAuthFlows ?? [])
const selectedShowcaseFlow = computed<MusicAuthFlowView | null>(
  () =>
    showcaseFlows.value.find((f) => f.id === showcaseForm.value.flowId) ??
    showcaseFlows.value[0] ??
    null,
)
const showcaseFlowOptions = computed(() =>
  showcaseFlows.value.map((f) => ({ value: f.id, label: f.label })),
)

const publicReadOptions = computed(() =>
  isAccountOnly.value
    ? [{ value: MusicProviderPolicyViewBindModeEnum.Disabled, label: '关闭（仅个人绑定音源）' }]
    : PUBLIC_READ_ALL_OPTIONS,
)

const maxAllowedBindings = computed(() => quota.value?.maxAllowedBindings ?? 1024)

const showPublicRoleSelect = computed(
  () =>
    !isAccountOnly.value &&
    policyForm.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist,
)
const showBindRoleSelect = computed(
  () => policyForm.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist,
)

function serializePolicy(): string {
  return JSON.stringify({
    enabled: policyForm.enabled,
    publicReadMode: policyForm.publicReadMode,
    publicReadRoles: [...normalizeStringArray(policyForm.publicReadRoles)].sort(),
    bindMode: policyForm.bindMode,
    bindRoles: [...normalizeStringArray(policyForm.bindRoles)].sort(),
    libraryWriteMode: policyForm.libraryWriteMode,
  })
}

const isPolicyDirty = computed(() => savedPolicySnap.value !== '' && serializePolicy() !== savedPolicySnap.value)
const isQuotaDirty = computed(() => quota.value !== null && Number(quotaInput.value) !== savedQuotaSnap.value)
const hasUnsavedChanges = computed(() => isPolicyDirty.value || isQuotaDirty.value)

useUnsavedChangesWarning(hasUnsavedChanges)

const showcaseByServer = computed(() => {
  const m = new Map<string, MusicShowcaseView>()
  for (const s of showcases.value) m.set(s.serverId, s)
  return m
})

const deleteSlotPct = computed(() => {
  if (!quota.value || quota.value.hardDeleteQueueCap <= 0) return 0
  return Math.min(100, Math.round((quota.value.totalWorstCaseDeleteSlots / quota.value.hardDeleteQueueCap) * 100))
})

const poolBytesPct = computed(() => {
  if (!quota.value || quota.value.maxPoolBytes <= 0) return 0
  return Math.min(
    100,
    Math.round(((quota.value.serializedBytes + quota.value.reservedRevokeBytes) / quota.value.maxPoolBytes) * 100),
  )
})

const poolTabs = computed(() => [
  { id: 'bindings', label: `已绑定 (${bindings.value.length})` },
  { id: 'reservations', label: `占位 (${reservations.value.length})` },
  { id: 'denylist', label: `黑名单 (${denylist.value.length})` },
])

const filteredBindings = computed(() => {
  const q = poolQuery.value.trim().toLowerCase()
  return bindings.value.filter((b) => {
    if (statusFilter.value !== 'ALL' && b.status !== statusFilter.value) return false
    if (!q) return true
    return (
      b.ownerKey.toLowerCase().includes(q) ||
      b.accountId.toLowerCase().includes(q) ||
      (b.profile?.nickname ?? '').toLowerCase().includes(q) ||
      (b.serverId ?? '').toLowerCase().includes(q)
    )
  })
})

const filteredReservations = computed(() => {
  const q = poolQuery.value.trim().toLowerCase()
  if (!q) return reservations.value
  return reservations.value.filter(
    (r) =>
      r.ownerKey.toLowerCase().includes(q) ||
      r.flowId.toLowerCase().includes(q) ||
      r.opId.toLowerCase().includes(q),
  )
})

const filteredDenylist = computed(() => {
  const q = poolQuery.value.trim().toLowerCase()
  if (!q) return denylist.value
  return denylist.value.filter(
    (d) =>
      d.ownerKey.toLowerCase().includes(q) ||
      (d.reason ?? '').toLowerCase().includes(q) ||
      (d.by ?? '').toLowerCase().includes(q),
  )
})

const activePoolTotal = computed(() => {
  if (poolTab.value === 'bindings') return filteredBindings.value.length
  if (poolTab.value === 'reservations') return filteredReservations.value.length
  return filteredDenylist.value.length
})

const pagedBindings = computed(() => {
  const start = (poolPage.value - 1) * poolSize.value
  return filteredBindings.value.slice(start, start + poolSize.value)
})

const pagedReservations = computed(() => {
  const start = (poolPage.value - 1) * poolSize.value
  return filteredReservations.value.slice(start, start + poolSize.value)
})

const pagedDenylist = computed(() => {
  const start = (poolPage.value - 1) * poolSize.value
  return filteredDenylist.value.slice(start, start + poolSize.value)
})

const hasPoolFilter = computed(
  () => poolQuery.value.trim().length > 0 || (poolTab.value === 'bindings' && statusFilter.value !== 'ALL'),
)

watch([poolTab, poolQuery, statusFilter], () => {
  poolPage.value = 1
})

function clearPoolFilters() {
  poolQuery.value = ''
  statusFilter.value = 'ALL'
  poolPage.value = 1
}

function normalizeStringArray(val: unknown): string[] {
  if (Array.isArray(val)) {
    return val.map((x) => String(x ?? '').trim()).filter(Boolean)
  }
  if (typeof val === 'string' && val.trim()) {
    return val
      .split(/[,，\n]/)
      .map((s) => s.trim())
      .filter(Boolean)
  }
  return []
}

function bindingDotState(status?: string): 'success' | 'warning' | 'error' | 'default' {
  if (status === 'ACTIVE') return 'success'
  if (status === 'PENDING_RECOVERY') return 'warning'
  if (status === 'REBIND_REQUIRED') return 'error'
  return 'default'
}

function onSidebarKeydown(e: KeyboardEvent) {
  if (providers.value.length < 2) return
  if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return
  e.preventDefault()
  const idx = providers.value.findIndex((p) => p.id === selectedId.value)
  const step = e.key === 'ArrowDown' ? 1 : -1
  const next = providers.value[(idx + step + providers.value.length) % providers.value.length]
  if (next) requestSelectProvider(next.id)
}

function requestSelectProvider(id: string) {
  if (id === selectedId.value) return
  if (!hasUnsavedChanges.value) {
    selectedId.value = id
    return
  }
  Dialog.warning({
    title: '放弃未保存修改',
    description: '当前音源的策略或名额尚未保存，切换后将丢失修改。',
    confirmType: 'danger',
    confirmText: '放弃并切换',
    cancelText: '留在当前',
    onConfirm: () => {
      selectedId.value = id
    },
  })
}

async function loadProviders() {
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = (data.items ?? []).slice().sort((a, b) => a.order - b.order)
    const firstProv = providers.value[0]
    if (!selectedId.value && firstProv) {
      selectedId.value = firstProv.id
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载音源列表失败')
  } finally {
    loading.value = false
  }
}

async function loadSelected() {
  const p = selectedId.value
  if (!p) return
  detailLoading.value = true
  loadError.value = ''
  try {
    const [polRes, quoRes, accRes, denyRes] = await Promise.all([
      musicConsoleApi.getConsoleProviderPolicy({ p }),
      musicConsoleApi.getConsoleProviderQuota({ p }),
      musicConsoleApi.listConsoleProviderAccounts({ p }),
      musicConsoleApi.listConsoleDenylist({ p }),
    ])
    const pol = polRes.data
    policy.value = pol
    policyForm.enabled = pol.enabled
    policyForm.publicReadMode = isAccountOnly.value
      ? MusicProviderPolicyViewBindModeEnum.Disabled
      : pol.publicReadMode
    policyForm.publicReadRoles = Array.isArray(pol.publicReadRoles) ? [...pol.publicReadRoles] : []
    policyForm.bindMode =
      pol.bindMode === MusicProviderPolicyViewBindModeEnum.All
        ? MusicProviderPolicyViewBindModeEnum.AdminOnly
        : pol.bindMode
    policyForm.bindRoles = Array.isArray(pol.bindRoles) ? [...pol.bindRoles] : []
    policyForm.libraryWriteMode = pol.libraryWriteMode
    savedPolicySnap.value = serializePolicy()

    quota.value = quoRes.data
    quotaInput.value = quoRes.data.effectiveMaxBindings
    savedQuotaSnap.value = quoRes.data.effectiveMaxBindings

    bindings.value = accRes.data.bindings ?? []
    reservations.value = accRes.data.reservations ?? []
    denylist.value = denyRes.data.items ?? []

    if (isManagedServer.value) {
      const srvRes = await musicConsoleApi.listConsoleNasServers({ p })
      servers.value = srvRes.data.items ?? []
    } else {
      servers.value = []
    }
    if (supportsShowcase.value) {
      const scRes = await musicConsoleApi.getConsoleShowcase({ p })
      showcases.value = scRes.data.items ?? []
    } else {
      showcases.value = []
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载音源详情失败')
  } finally {
    detailLoading.value = false
  }
}

async function refreshAll() {
  await loadProviders()
  await loadSelected()
}

async function savePolicy() {
  if (!selectedId.value || !policy.value) return
  if (policyForm.bindMode === MusicProviderPolicyViewBindModeEnum.All) {
    Toast.error('游客不可绑定个人账号')
    return
  }
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleProviderPolicy({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicProviderPolicyUpdateRequest: {
        enabled: policyForm.enabled,
        publicReadMode: isAccountOnly.value
          ? MusicProviderPolicyViewBindModeEnum.Disabled
          : policyForm.publicReadMode,
        publicReadRoles: showPublicRoleSelect.value
          ? normalizeStringArray(policyForm.publicReadRoles)
          : [],
        bindMode: policyForm.bindMode,
        bindRoles: showBindRoleSelect.value ? normalizeStringArray(policyForm.bindRoles) : [],
        libraryWriteMode: policyForm.libraryWriteMode,
        expectedPoolVersion: quota.value?.poolVersion ?? policy.value.poolVersion,
      },
    })
    Toast.success('策略已保存')
    await refreshAll()
  } catch (e) {
    Toast.error(formatApiError(e, '保存策略失败'))
  } finally {
    busy.value = false
  }
}

async function saveQuota() {
  if (!selectedId.value || !quota.value) return
  const val = Number(quotaInput.value)
  const cap = maxAllowedBindings.value
  if (!Number.isInteger(val) || val < 0 || val > cap) {
    Toast.error(`名额须为 0–${cap} 的整数`)
    return
  }
  busy.value = true
  try {
    const { data } = await musicConsoleApi.updateConsoleProviderQuota({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicProviderQuotaUpdateRequest: {
        effectiveMaxBindings: val,
        expectedPoolVersion: quota.value.poolVersion,
      },
    })
    quota.value = data
    quotaInput.value = data.effectiveMaxBindings
    savedQuotaSnap.value = data.effectiveMaxBindings
    Toast.success('名额已更新')
  } catch (e) {
    Toast.error(formatApiError(e, '更新名额失败'))
  } finally {
    busy.value = false
  }
}

function openRevokeModal(b: MusicAccountBindingAuditView, deny: boolean) {
  actionModal.value = {
    visible: true,
    mode: 'revoke',
    bindingId: b.bindingId,
    ownerKey: b.ownerKey,
    opId: '',
    label: b.profile?.nickname || b.accountId,
    deny,
    reason: '',
  }
}

function openCancelResModal(r: MusicReservationAuditView) {
  actionModal.value = {
    visible: true,
    mode: 'cancel-res',
    bindingId: '',
    ownerKey: r.ownerKey,
    opId: r.opId,
    label: r.ownerKey,
    deny: false,
    reason: '',
  }
}

async function confirmPoolAction() {
  if (!selectedId.value) return
  const p = selectedId.value
  const modal = actionModal.value
  const reason = modal.reason.trim() || undefined
  busy.value = true
  try {
    if (modal.mode === 'revoke') {
      await musicConsoleApi.revokeConsoleBinding({
        ...MUSIC_WRITE_HEADER,
        p,
        bindingId: modal.bindingId,
        deny: modal.deny ? '1' : '0',
        reason,
      })
      Toast.success(modal.deny ? '已强退并拉黑' : '已强制解绑')
    } else {
      await musicConsoleApi.cancelConsoleReservation({
        ...MUSIC_WRITE_HEADER,
        p,
        musicAdminCancelReservationRequest: {
          ownerKey: modal.ownerKey,
          opId: modal.opId,
          deny: modal.deny,
          reason,
        },
      })
      Toast.success(modal.deny ? '已取消并拉黑' : '已取消占位')
    }
    actionModal.value.visible = false
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '操作失败'))
  } finally {
    busy.value = false
  }
}

function unblockOwner(ownerKey: string) {
  if (!selectedId.value) return
  const p = selectedId.value
  Dialog.info({
    title: '移出黑名单',
    description: `恢复 ${ownerKey} 绑定此音源的资格？`,
    confirmText: '确认移出',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicConsoleApi.removeConsoleDenylist({
          ...MUSIC_WRITE_HEADER,
          p,
          musicRemoveDenylistRequest: { ownerKey },
        })
        Toast.success('已移出黑名单')
        await loadSelected()
      } catch (e) {
        Toast.error(formatApiError(e, '移出失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

function openCreateServerModal() {
  createServerForm.value = {
    displayName: '',
    baseUrl: '',
    fnId: '',
    maxConcurrentStreams: 8,
    allowLan: false,
    allowedLanCidrs: [],
    spkiPins: [],
  }
  createServerVisible.value = true
}

async function registerServer() {
  if (!selectedId.value) return
  const draft = createServerForm.value
  const baseUrl = draft.baseUrl.trim()
  const fnId = supportsRelay.value ? draft.fnId.trim() : ''
  if (!baseUrl && !fnId) {
    Toast.error(supportsRelay.value ? '请填写服务器地址或中继短 ID' : '请填写服务器地址')
    return
  }
  const cidrs = draft.allowedLanCidrs.map((s) => s.trim()).filter(Boolean)
  if (draft.allowLan && cidrs.length === 0) {
    Toast.error('允许内网访问须配置 CIDR')
    return
  }
  const pins = draft.spkiPins.map((s) => s.trim()).filter(Boolean)
  const maxStreams = Math.max(1, Math.min(64, Math.trunc(Number(draft.maxConcurrentStreams) || 8)))
  busy.value = true
  try {
    await musicConsoleApi.createConsoleNasServer({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicNasServerCreateRequest: {
        displayName: draft.displayName.trim() || baseUrl || fnId,
        baseUrl: baseUrl || undefined,
        fnId: fnId || undefined,
        allowLan: draft.allowLan,
        allowedLanCidrs: draft.allowLan ? cidrs : [],
        spkiSha256Pins: pins,
        maxConcurrentStreams: maxStreams,
      },
    })
    createServerVisible.value = false
    Toast.success('服务器已注册')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '注册失败'))
  } finally {
    busy.value = false
  }
}

function openEditServerModal(srv: MusicNasServerView) {
  editingServer.value = srv
  editServerForm.value = {
    displayName: srv.displayName,
    maxConcurrentStreams: srv.maxConcurrentStreams || 8,
    spkiPins: Array.from(srv.spkiSha256Pins ?? []),
  }
  editServerVisible.value = true
}

async function saveServerEdit() {
  if (!selectedId.value || !editingServer.value) return
  const draft = editServerForm.value
  const pins = draft.spkiPins.map((s) => s.trim()).filter(Boolean)
  const maxStreams = Math.max(1, Math.min(64, Math.trunc(Number(draft.maxConcurrentStreams) || 8)))
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleNasServer({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      serverId: editingServer.value.serverId,
      musicNasServerUpdateRequest: {
        displayName: draft.displayName.trim() || editingServer.value.displayName,
        maxConcurrentStreams: maxStreams,
        spkiSha256Pins: pins,
      },
    })
    editServerVisible.value = false
    Toast.success('服务器已更新')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '更新失败'))
  } finally {
    busy.value = false
  }
}

function retireServer(srv: MusicNasServerView) {
  if (!selectedId.value) return
  const p = selectedId.value
  Dialog.warning({
    title: '永久退役服务器',
    description: `「${srv.displayName}」退役后立即阻断所有续期与媒体流，serverId 永不复用。`,
    confirmType: 'danger',
    confirmText: '确认退役',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicConsoleApi.retireConsoleNasServer({
          ...MUSIC_WRITE_HEADER,
          p,
          serverId: srv.serverId,
        })
        Toast.success('服务器已退役')
        await loadSelected()
      } catch (e) {
        Toast.error(formatApiError(e, '退役失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

function openShowcaseModal(serverId: string) {
  showcaseForm.value = {
    serverId,
    flowId: showcaseFlows.value[0]?.id ?? '',
    credentials: {},
    ack: false,
  }
  showcaseVisible.value = true
}

function clearShowcaseSecrets() {
  showcaseForm.value.credentials = {}
  showcaseForm.value.ack = false
}

async function saveShowcase() {
  const draft = showcaseForm.value
  if (!selectedId.value || !draft.serverId || !selectedShowcaseFlow.value) return
  if (!draft.ack) {
    Toast.error('请先确认版权与带宽声明')
    return
  }
  const credentials: Record<string, string> = {}
  for (const field of selectedShowcaseFlow.value.fields) {
    const val = (draft.credentials[field] ?? '').trim()
    if (!val) {
      Toast.error(`请填写${formatFieldLabel(field)}`)
      return
    }
    credentials[field] = val
  }
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleShowcase({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicShowcaseSaveRequest: {
        serverId: draft.serverId,
        flowId: selectedShowcaseFlow.value.id,
        credentials,
        acknowledgeCopyrightAndBandwidth: true,
      },
    })
    clearShowcaseSecrets()
    showcaseVisible.value = false
    Toast.success('展柜已启用')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '保存展柜失败'))
  } finally {
    busy.value = false
  }
}

function disableShowcase(serverId: string) {
  if (!selectedId.value) return
  const p = selectedId.value
  Dialog.warning({
    title: '停用只读展柜',
    description: '停用后销毁展柜凭据，匿名访客将无法访问该服务器精选歌单。',
    confirmType: 'danger',
    confirmText: '确认停用',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicConsoleApi.deleteConsoleShowcase({
          ...MUSIC_WRITE_HEADER,
          p,
          serverId,
        })
        Toast.success('展柜已停用')
        await loadSelected()
      } catch (e) {
        Toast.error(formatApiError(e, '停用失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

watch(selectedId, () => {
  clearPoolFilters()
  poolTab.value = 'bindings'
  showTechDetails.value = false
  void loadSelected()
})

watch(showcaseVisible, (v) => {
  if (!v) clearShowcaseSecrets()
})

onMounted(() => {
  void loadProviders()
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

  <VLoading v-if="loading && providers.length === 0" />

  <VEmpty v-else-if="providers.length === 0" title="暂无已注册音源" message="请检查插件运行状态。" />

  <div v-else class="music-split">
    <aside class="music-sidebar" aria-label="音源列表" @keydown="onSidebarKeydown">
      <p class="music-sidebar-title">音源列表</p>
      <VCard :body-class="['!p-1.5']">
        <VMenu>
          <VMenuItem
            v-for="p in providers"
            :id="p.id"
            :key="p.id"
            :active="p.id === selectedId"
            @select="requestSelectProvider"
          >
            <template #icon>
              <span class="music-glyph music-glyph--sm" :style="{ backgroundColor: p.badge.color }">
                {{ p.badge.glyph }}
              </span>
            </template>
            <span class="music-nav-row">
              <span class="music-nav-name">{{ p.displayName }}</span>
              <span
                class="music-nav-dot"
                :class="{ 'music-nav-dot--on': p.enabled }"
                :title="p.enabled ? '已启用' : '已停用'"
              />
            </span>
          </VMenuItem>
        </VMenu>
      </VCard>
    </aside>

    <section v-if="current" class="music-main">
      <VLoading v-if="detailLoading && !policy" />

      <template v-else>
        <!-- 1. 访问与绑定策略 -->
        <VCard :body-class="['!p-0']">
          <template #header>
            <div class="music-head-row">
              <div class="music-head-title">
                <span class="music-glyph" :style="{ backgroundColor: current.badge.color }">
                  {{ current.badge.glyph }}
                </span>
                <span>{{ current.displayName }}</span>
                <VTag>{{ formatAccessModel(current.accessModel) }}</VTag>
                <VStatusDot
                  :state="policyForm.enabled ? 'success' : 'default'"
                  :text="policyForm.enabled ? '已启用' : '已停用'"
                />
              </div>
              <VSpace>
                <VTag v-if="isPolicyDirty" theme="secondary">未保存</VTag>
                <VButton size="sm" :loading="detailLoading" @click="refreshAll">
                  <template #icon><RiRefreshLine /></template>
                  刷新
                </VButton>
              </VSpace>
            </div>
          </template>

          <FormKit
            id="music-provider-policy-form"
            type="form"
            :actions="false"
            @submit="savePolicy"
          >
            <div class="music-body">
              <div class="music-inline-switch">
                <div class="music-head-title" style="font-size: 0.875rem; font-weight: 500">
                  <span>启用此音源</span>
                  <InfoTip text="关闭后，独立音乐页与个人中心都将停止响应此音源请求。" />
                </div>
                <VSwitch v-model="policyForm.enabled" :disabled="busy" />
              </div>

              <div class="music-grid-3">
                <div>
                  <FormKit
                    v-model="policyForm.publicReadMode"
                    type="select"
                    name="publicReadMode"
                    label="公开读取"
                    :options="publicReadOptions"
                    :disabled="busy || isAccountOnly"
                    :help="isAccountOnly ? '此音源仅支持个人账号访问，不支持公开读取。' : undefined"
                  />
                </div>
                <div>
                  <FormKit
                    v-model="policyForm.bindMode"
                    type="select"
                    name="bindMode"
                    label="账号绑定"
                    :options="BIND_AUDIENCE_OPTIONS"
                    :disabled="busy"
                  />
                </div>
                <div>
                  <FormKit
                    v-model="policyForm.libraryWriteMode"
                    type="select"
                    name="libraryWriteMode"
                    label="曲库写入"
                    :options="WRITE_OPTIONS"
                    :disabled="busy"
                  />
                </div>
              </div>

              <div v-if="showPublicRoleSelect || showBindRoleSelect" class="music-grid-2">
                <FormKit
                  v-if="showPublicRoleSelect"
                  v-model="policyForm.publicReadRoles"
                  type="roleSelect"
                  name="publicReadRoles"
                  label="公开读取允许的角色"
                  multiple
                  validation="required"
                  :disabled="busy"
                />
                <FormKit
                  v-if="showBindRoleSelect"
                  v-model="policyForm.bindRoles"
                  type="roleSelect"
                  name="bindRoles"
                  label="允许绑定的角色"
                  multiple
                  validation="required"
                  :disabled="busy"
                />
              </div>
            </div>

            <div class="music-footer">
              <span class="music-muted">
                当前生效：公开 {{ formatAudienceMode(policy?.publicReadMode) }} · 绑定
                {{ formatAudienceMode(policy?.bindMode) }}
              </span>
              <VButton
                type="secondary"
                size="sm"
                :loading="busy"
                :disabled="!isPolicyDirty"
                @click="submitForm('music-provider-policy-form')"
              >
                保存策略
              </VButton>
            </div>
          </FormKit>
        </VCard>

        <!-- 2. 托管 NAS 服务器与只读展柜（仅 ADMIN_MANAGED_SERVER 音源） -->
        <VCard v-if="isManagedServer" :body-class="['!p-0']">
          <template #header>
            <div class="music-head-row">
              <div class="music-head-title">
                <span>托管服务器 ({{ servers.length }})</span>
                <InfoTip text="地址创建后不可修改；变更主机或端口时请永久退役旧服务器并新建，防止外部卡片引用错位。" />
              </div>
              <VButton size="sm" type="secondary" @click="openCreateServerModal">
                <template #icon><RiAddCircleLine /></template>
                注册服务器
              </VButton>
            </div>
          </template>

          <VEmpty
            v-if="servers.length === 0"
            title="尚未注册服务器"
            message="注册后用户可在个人中心下拉选择该服务器完成绑定。"
          >
            <template #actions>
              <VButton size="sm" type="secondary" @click="openCreateServerModal">注册服务器</VButton>
            </template>
          </VEmpty>

          <VEntityContainer v-else>
            <VEntity v-for="srv in servers" :key="srv.serverId">
              <template #start>
                <VEntityField :title="srv.displayName" :description="srv.baseUrl" />
              </template>
              <template #end>
                <VEntityField>
                  <template #description>
                    <VSpace spacing="xs">
                      <VTag>并发 {{ srv.maxConcurrentStreams }}</VTag>
                      <VTag v-if="srv.allowLan" theme="secondary">内网</VTag>
                      <VTag v-if="srv.spkiSha256Pins.length > 0" theme="primary">
                        SPKI ×{{ srv.spkiSha256Pins.length }}
                      </VTag>
                      <VTag
                        v-if="supportsShowcase && showcaseByServer.get(srv.serverId)?.active"
                        theme="primary"
                      >
                        展柜 · {{ showcaseByServer.get(srv.serverId)?.upstreamSubject }}
                      </VTag>
                      <VStatusDot
                        :state="srv.retired ? 'default' : 'success'"
                        :text="srv.retired ? '已退役' : '运行中'"
                      />
                    </VSpace>
                  </template>
                </VEntityField>
              </template>
              <template v-if="!srv.retired" #dropdownItems>
                <VDropdownItem v-close-popper @click="openEditServerModal(srv)">
                  编辑与轮换 Pin
                </VDropdownItem>
                <VDropdownItem
                  v-if="supportsShowcase"
                  v-close-popper
                  @click="openShowcaseModal(srv.serverId)"
                >
                  {{ showcaseByServer.get(srv.serverId)?.active ? '更新只读展柜' : '配置只读展柜' }}
                </VDropdownItem>
                <VDropdownItem
                  v-if="supportsShowcase && showcaseByServer.get(srv.serverId)?.active"
                  v-close-popper
                  type="danger"
                  @click="disableShowcase(srv.serverId)"
                >
                  停用展柜
                </VDropdownItem>
                <VDropdownDivider />
                <VDropdownItem v-close-popper type="danger" @click="retireServer(srv)">
                  永久退役
                </VDropdownItem>
              </template>
            </VEntity>
          </VEntityContainer>
        </VCard>

        <!-- 3. 账号池名额与安全预算 -->
        <VCard v-if="quota" :body-class="['!p-0']">
          <template #header>
            <div class="music-head-row">
              <div class="music-head-title">
                <span>名额与安全预算</span>
                <InfoTip
                  :text="`单池硬顶为 ${quota.hardDeleteQueueCap} 个待删槽位与 ${formatBytes(quota.maxPoolBytes)} 体积，系统据此将安全名额上界锁为 ${maxAllowedBindings}。`"
                />
              </div>
              <VTag v-if="isQuotaDirty" theme="secondary">未保存</VTag>
            </div>
          </template>

          <div class="music-body">
            <div class="music-metrics">
              <div class="music-metric">
                <span class="music-metric-label">已占用 / 名额</span>
                <span class="music-metric-val">
                  {{ quota.occupied }} / {{ quota.effectiveMaxBindings }}
                </span>
                <span class="music-soft music-num">
                  正式 {{ quota.activeBindings }} · 占位 {{ quota.activeReservations }}
                </span>
              </div>
              <div class="music-metric">
                <span class="music-metric-label">
                  待删队列槽位
                  <InfoTip text="含已退待 GC 与在用账号未来彻底撤权预留的最坏槽位数。" />
                </span>
                <span class="music-metric-val">
                  {{ quota.totalWorstCaseDeleteSlots }} / {{ quota.hardDeleteQueueCap }}
                </span>
                <div class="music-progress" aria-hidden="true">
                  <span
                    class="music-progress-seg"
                    :class="deleteSlotPct > 80 ? 'music-progress-seg--danger' : 'music-progress-seg--accent'"
                    :style="{ width: `${deleteSlotPct}%` }"
                  />
                </div>
              </div>
              <div class="music-metric">
                <span class="music-metric-label">
                  单池体积
                  <InfoTip :text="`撤权预留 ${formatBytes(quota.reservedRevokeBytes)}，确保池满时仍可强退任意账号。`" />
                </span>
                <span class="music-metric-val">
                  {{ formatBytes(quota.serializedBytes) }}
                </span>
                <div class="music-progress" aria-hidden="true">
                  <span
                    class="music-progress-seg"
                    :class="poolBytesPct > 80 ? 'music-progress-seg--warn' : 'music-progress-seg--ok'"
                    :style="{ width: `${poolBytesPct}%` }"
                  />
                </div>
              </div>
            </div>

            <FormKit
              id="music-provider-quota-form"
              type="form"
              :actions="false"
              @submit="saveQuota"
            >
              <div class="music-toolbar-group" style="align-items: flex-end">
                <div style="width: 14rem">
                  <FormKit
                    v-model.number="quotaInput"
                    type="number"
                    name="effectiveMaxBindings"
                    :label="`名额上限（0–${maxAllowedBindings}）`"
                    min="0"
                    :max="maxAllowedBindings"
                    :validation="`required|number|min:0|max:${maxAllowedBindings}`"
                    :disabled="busy"
                  />
                </div>
                <VButton
                  type="secondary"
                  size="sm"
                  style="margin-bottom: 1rem"
                  :loading="busy"
                  :disabled="!isQuotaDirty"
                  @click="submitForm('music-provider-quota-form')"
                >
                  更新名额
                </VButton>
              </div>
            </FormKit>
          </div>
        </VCard>

        <!-- 4. 账号池审计（绑定 / 占位 / 黑名单，含搜索、筛选、分页） -->
        <VCard :body-class="['!p-0']">
          <template #header>
            <div class="music-head-row">
              <VTabbar
                :active-id="poolTab"
                :items="poolTabs"
                type="outline"
                @update:active-id="(id) => (poolTab = id as 'bindings' | 'reservations' | 'denylist')"
              />
            </div>
          </template>

          <div class="music-toolbar">
            <div class="music-toolbar-group">
              <div class="music-search-box">
                <RiSearchLine class="music-search-icon" aria-hidden="true" />
                <input
                  v-model="poolQuery"
                  type="search"
                  class="music-search-input"
                  placeholder="搜索用户、昵称或原因…"
                  aria-label="搜索账号池记录"
                />
                <button
                  v-if="poolQuery"
                  type="button"
                  class="music-search-clear"
                  aria-label="清空搜索"
                  @click="poolQuery = ''"
                >
                  <RiCloseLine />
                </button>
              </div>

              <VDropdown v-if="poolTab === 'bindings'">
                <VButton size="sm">
                  <template #icon><RiFilter3Line /></template>
                  {{ statusFilter === 'ALL' ? '全部状态' : formatBindingStatus(statusFilter) }}
                </VButton>
                <template #popper>
                  <VDropdownItem
                    v-close-popper
                    :selected="statusFilter === 'ALL'"
                    @click="statusFilter = 'ALL'"
                  >
                    全部状态
                  </VDropdownItem>
                  <VDropdownItem
                    v-close-popper
                    :selected="statusFilter === 'ACTIVE'"
                    @click="statusFilter = 'ACTIVE'"
                  >
                    正常
                  </VDropdownItem>
                  <VDropdownItem
                    v-close-popper
                    :selected="statusFilter === 'PENDING_RECOVERY'"
                    @click="statusFilter = 'PENDING_RECOVERY'"
                  >
                    恢复中
                  </VDropdownItem>
                  <VDropdownItem
                    v-close-popper
                    :selected="statusFilter === 'REBIND_REQUIRED'"
                    @click="statusFilter = 'REBIND_REQUIRED'"
                  >
                    需重绑
                  </VDropdownItem>
                </template>
              </VDropdown>
            </div>
            <span class="music-soft music-num">共 {{ activePoolTotal }} 条</span>
          </div>

          <!-- 已绑定 -->
          <template v-if="poolTab === 'bindings'">
            <VEmpty
              v-if="filteredBindings.length === 0"
              :title="hasPoolFilter ? '没有匹配的绑定记录' : '暂无已绑定账号'"
              :message="hasPoolFilter ? '尝试更换关键词或清除筛选条件。' : '用户可在个人中心自助绑定此音源。'"
            >
              <template v-if="hasPoolFilter" #actions>
                <VButton size="sm" @click="clearPoolFilters">清除筛选</VButton>
              </template>
            </VEmpty>

            <VEntityContainer v-else>
              <VEntity v-for="b in pagedBindings" :key="b.bindingId">
                <template #start>
                  <VEntityField>
                    <template #description>
                      <VAvatar
                        :src="b.profile?.avatarUrl || undefined"
                        :alt="b.profile?.nickname || b.ownerKey"
                        size="sm"
                        circle
                      />
                    </template>
                  </VEntityField>
                  <VEntityField
                    :title="b.profile?.nickname || b.accountId"
                    :description="`${b.ownerKey}${b.serverId ? ` · 服务器 ${b.serverId.slice(0, 8)}` : ''}`"
                  />
                </template>
                <template #end>
                  <VEntityField
                    title="绑定时间"
                    :description="formatDateTime(b.boundAt)"
                  />
                  <VEntityField>
                    <template #description>
                      <VStatusDot
                        :state="bindingDotState(b.status)"
                        :text="formatBindingStatus(b.status)"
                      />
                    </template>
                  </VEntityField>
                </template>
                <template #dropdownItems>
                  <VDropdownItem v-close-popper @click="openRevokeModal(b, false)">
                    强制解绑
                  </VDropdownItem>
                  <VDropdownItem v-close-popper type="danger" @click="openRevokeModal(b, true)">
                    强退并拉黑
                  </VDropdownItem>
                </template>
              </VEntity>
            </VEntityContainer>
          </template>

          <!-- 进行中占位 -->
          <template v-else-if="poolTab === 'reservations'">
            <VEmpty
              v-if="filteredReservations.length === 0"
              :title="hasPoolFilter ? '没有匹配的占位记录' : '暂无进行中占位'"
              :message="hasPoolFilter ? '尝试清空搜索关键词。' : '当前无待确认的绑号流程。'"
            >
              <template v-if="hasPoolFilter" #actions>
                <VButton size="sm" @click="clearPoolFilters">清除筛选</VButton>
              </template>
            </VEmpty>

            <VEntityContainer v-else>
              <VEntity v-for="r in pagedReservations" :key="r.opId">
                <template #start>
                  <VEntityField :title="r.ownerKey" :description="`通道 ${r.flowId}`" />
                </template>
                <template #end>
                  <VEntityField title="过期时间" :description="formatDateTime(r.slotDeadline)" />
                </template>
                <template #dropdownItems>
                  <VDropdownItem v-close-popper type="danger" @click="openCancelResModal(r)">
                    取消占位…
                  </VDropdownItem>
                </template>
              </VEntity>
            </VEntityContainer>
          </template>

          <!-- 黑名单 -->
          <template v-else>
            <VEmpty
              v-if="filteredDenylist.length === 0"
              :title="hasPoolFilter ? '没有匹配的黑名单记录' : '禁绑黑名单为空'"
              :message="hasPoolFilter ? '尝试清空搜索关键词。' : '被拉黑的用户无法再次绑定此音源。'"
            >
              <template v-if="hasPoolFilter" #actions>
                <VButton size="sm" @click="clearPoolFilters">清除筛选</VButton>
              </template>
            </VEmpty>

            <VEntityContainer v-else>
              <VEntity v-for="d in pagedDenylist" :key="d.ownerKey">
                <template #start>
                  <VEntityField
                    :title="d.ownerKey"
                    :description="d.reason || '未填写原因'"
                  />
                </template>
                <template #end>
                  <VEntityField
                    :title="d.by ? `操作人 ${d.by}` : '拉黑时间'"
                    :description="formatDateTime(d.deniedAt)"
                  />
                </template>
                <template #dropdownItems>
                  <VDropdownItem v-close-popper @click="unblockOwner(d.ownerKey)">
                    移出黑名单
                  </VDropdownItem>
                </template>
              </VEntity>
            </VEntityContainer>
          </template>

          <template v-if="activePoolTotal > poolSize" #footer>
            <VPagination
              v-model:page="poolPage"
              v-model:size="poolSize"
              :total="activePoolTotal"
              :size-options="[10, 20, 50]"
              show-total
              total-label="共"
              size-label="条/页"
            />
          </template>
        </VCard>

        <!-- 5. 能力与版本信息（官方 VDescription + VTag） -->
        <VCard :body-class="['!p-0']">
          <template #header>
            <div class="music-head-row">
              <span class="music-head-title" style="font-size: 0.875rem">能力与版本信息</span>
              <VButton size="xs" @click="showTechDetails = !showTechDetails">
                {{ showTechDetails ? '收起' : '展开' }}
              </VButton>
            </div>
          </template>

          <VDescription v-if="showTechDetails">
            <VDescriptionItem label="支持能力">
              <div class="music-tag-wrap">
                <VTag v-for="cap in current.capabilities" :key="cap">
                  {{ formatCapability(cap) }}
                </VTag>
              </div>
            </VDescriptionItem>
            <VDescriptionItem label="歌词格式">
              <span class="music-mono">{{ current.lyricFormats.join(', ') || '—' }}</span>
            </VDescriptionItem>
            <VDescriptionItem label="游客预检">
              <span>{{ current.supportsGuestPreflight ? '支持' : '不支持' }}</span>
            </VDescriptionItem>
            <VDescriptionItem v-if="quota" label="策略版本">
              <span class="music-mono">v{{ quota.policyVersion }}</span>
            </VDescriptionItem>
            <VDescriptionItem v-if="quota" label="授权代次">
              <VSpace spacing="xs">
                <span class="music-mono">{{ quota.authzEpoch }}</span>
                <InfoTip text="策略变更或服务器退役时递增，立即令旧媒体票据失效。" />
              </VSpace>
            </VDescriptionItem>
            <VDescriptionItem v-if="quota" label="待删密钥数">
              <span class="music-mono">{{ quota.pendingSecretDeletes }}</span>
            </VDescriptionItem>
          </VDescription>
        </VCard>
      </template>
    </section>
  </div>

  <!-- 弹窗：注册托管 NAS 服务器 -->
  <VModal v-model:visible="createServerVisible" :width="560" title="注册托管服务器">
    <div class="music-modal-stack">
      <FormKit
        id="music-create-server-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="registerServer"
      >
        <FormKit
          v-model="createServerForm.displayName"
          type="text"
          name="displayName"
          label="展示名称"
          placeholder="例如：家用音乐库"
          validation="length:0,60"
        />
        <FormKit
          v-model="createServerForm.baseUrl"
          type="url"
          name="baseUrl"
          label="HTTPS 地址"
          placeholder="https://music.example.com"
          validation="url"
          :help="supportsRelay ? '创建后不可修改；使用中继短 ID 时可留空。' : '创建后不可修改。'"
        />
        <FormKit
          v-if="supportsRelay"
          v-model="createServerForm.fnId"
          type="text"
          name="fnId"
          label="中继短 ID"
          placeholder="填写中继连接标识"
          help="仅在未填写直连地址时用于发现官方中继节点。"
        />
        <FormKit
          v-model.number="createServerForm.maxConcurrentStreams"
          type="number"
          name="maxConcurrentStreams"
          label="单服最大并发流"
          min="1"
          max="64"
          validation="required|number|min:1|max:64"
        />
        <StringListInput
          v-model="createServerForm.spkiPins"
          label="TLS 公钥指纹（可选）"
          placeholder="sha256/..."
          add-label="添加指纹"
          :item-tags="PIN_TAGS"
          :max="4"
          tip="自签名证书建议同时填入主 Pin 与下一把预置公钥，便于后续无停机轮换。"
        />
        <FormKit
          v-model="createServerForm.allowLan"
          type="switch"
          name="allowLan"
          label="允许访问内网地址"
        />
        <StringListInput
          v-if="createServerForm.allowLan"
          v-model="createServerForm.allowedLanCidrs"
          label="内网 CIDR 白名单"
          placeholder="192.168.1.0/24"
          add-label="添加 CIDR"
          required
          tip="必须精确限定可访问的内网主机或网段，防止 SSRF。"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-create-server-form')">
          注册
        </VButton>
        <VButton @click="createServerVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 弹窗：编辑 NAS 服务器与双 SPKI Pin 轮换 -->
  <VModal v-model:visible="editServerVisible" :width="540" title="编辑服务器与 Pin 轮换">
    <div v-if="editingServer" class="music-modal-stack">
      <VDescription>
        <VDescriptionItem label="服务器地址">
          <span class="music-mono">{{ editingServer.baseUrl }}</span>
        </VDescriptionItem>
        <VDescriptionItem label="服务器 ID">
          <span class="music-mono">{{ editingServer.serverId }}</span>
        </VDescriptionItem>
      </VDescription>
      <FormKit
        id="music-edit-server-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="saveServerEdit"
      >
        <FormKit
          v-model="editServerForm.displayName"
          type="text"
          name="displayName"
          label="展示名称"
          validation="required|length:1,60"
        />
        <FormKit
          v-model.number="editServerForm.maxConcurrentStreams"
          type="number"
          name="maxConcurrentStreams"
          label="单服最大并发流"
          min="1"
          max="64"
          validation="required|number|min:1|max:64"
        />
        <StringListInput
          v-model="editServerForm.spkiPins"
          label="TLS 公钥指纹（双 Pin 轮换）"
          placeholder="sha256/..."
          add-label="追加下一把 Pin"
          :item-tags="PIN_TAGS"
          :max="4"
          tip="轮换步骤：先追加新证书公钥 → 切换服务端证书 → 再移除旧公钥。"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-edit-server-form')">
          保存
        </VButton>
        <VButton @click="editServerVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 弹窗：只读展柜配置（100% 由 showcaseAuthFlows 驱动） -->
  <VModal v-model:visible="showcaseVisible" :width="500" title="配置只读展柜">
    <div class="music-modal-stack">
      <VAlert
        type="info"
        title="建议使用独立只读子账号"
        description="切勿复用站长个人主账号；展柜仅用于公开精选歌单试听。"
        :closable="false"
      />
      <FormKit
        id="music-showcase-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="saveShowcase"
      >
        <FormKit
          v-if="showcaseFlowOptions.length > 1"
          v-model="showcaseForm.flowId"
          type="select"
          name="flowId"
          label="认证方式"
          :options="showcaseFlowOptions"
          validation="required"
        />
        <template v-if="selectedShowcaseFlow">
          <FormKit
            v-for="field in selectedShowcaseFlow.fields"
            :key="field"
            v-model="showcaseForm.credentials[field]"
            :type="isSensitiveField(field) ? 'password' : 'text'"
            :name="field"
            :label="formatFieldLabel(field)"
            validation="required"
            autocomplete="off"
          />
        </template>
        <FormKit
          v-model="showcaseForm.ack"
          type="switch"
          name="ack"
          label="我确认已评估版权与出站带宽风险"
          validation="accepted"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton
          type="secondary"
          :loading="busy"
          :disabled="!selectedShowcaseFlow"
          @click="submitForm('music-showcase-form')"
        >
          验证并启用
        </VButton>
        <VButton @click="showcaseVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 弹窗：强退账号 / 取消占位（带审计原因与同时拉黑） -->
  <VModal
    v-model:visible="actionModal.visible"
    :width="440"
    :title="actionModal.mode === 'revoke' ? (actionModal.deny ? '强退并拉黑' : '强制解绑') : '取消绑号占位'"
  >
    <div class="music-modal-stack">
      <p class="music-muted" style="margin: 0">
        对象：<strong style="font-weight: 600">{{ actionModal.label }}</strong>。
        {{
          actionModal.mode === 'revoke'
            ? '凭据与在途媒体票据将立即失效。'
            : '将释放该用户的待确认绑号名额。'
        }}
      </p>
      <FormKit
        id="music-pool-action-form"
        type="form"
        :actions="false"
        @submit="confirmPoolAction"
      >
        <FormKit
          v-model="actionModal.deny"
          type="switch"
          name="deny"
          label="同时加入禁绑黑名单"
        />
        <FormKit
          v-model="actionModal.reason"
          type="text"
          name="reason"
          label="原因（可选）"
          placeholder="记录至审计或黑名单备注"
          validation="length:0,120"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="danger" :loading="busy" @click="submitForm('music-pool-action-form')">
          {{ actionModal.deny ? '确认并拉黑' : '确认执行' }}
        </VButton>
        <VButton @click="actionModal.visible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
