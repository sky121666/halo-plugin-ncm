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
} from '@halo-dev/components'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import RiAddCircleLine from '~icons/ri/add-circle-line'
import RiArrowRightSLine from '~icons/ri/arrow-right-s-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import RiServerLine from '~icons/ri/server-line'
import RiUserLine from '~icons/ri/user-line'
import {
  formatApiError,
  formatBytes,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicPublicApi,
  MusicProviderPolicyViewBindModeEnum,
  MusicProviderPolicyViewLibraryWriteModeEnum,
  splitCommaList,
  type MusicAccountBindingAuditView,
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
import { formatAccessModel, formatBindingStatus, formatCapability } from './musicLabels'

const AUDIENCE_OPTIONS: Array<{ value: AudienceMode; label: string }> = [
  { value: MusicProviderPolicyViewBindModeEnum.All, label: '所有人（含游客）' },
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

const SHOWCASE_FLOW_OPTIONS = [
  { value: 'password', label: '只读用户名 / 密码' },
  { value: 'apikey', label: 'OpenSubsonic API Key' },
]

interface ServerFormState {
  displayName: string
  baseUrl: string
  fnId: string
  allowLan: boolean
  allowedLanCidrsText: string
  spkiPinsText: string
}

interface ShowcaseFormState {
  serverId: string
  flowId: string
  username: string
  password: string
  apiKey: string
  ack: boolean
}

function emptyServerForm(): ServerFormState {
  return {
    displayName: '',
    baseUrl: '',
    fnId: '',
    allowLan: false,
    allowedLanCidrsText: '',
    spkiPinsText: '',
  }
}

function emptyShowcaseForm(serverId = ''): ShowcaseFormState {
  return {
    serverId,
    flowId: 'password',
    username: '',
    password: '',
    apiKey: '',
    ack: false,
  }
}

const providers = ref<MusicProviderView[]>([])
const selectedId = ref('')
const policy = ref<MusicProviderPolicyView | null>(null)
const quota = ref<MusicProviderQuotaView | null>(null)
const bindings = ref<MusicAccountBindingAuditView[]>([])
const reservations = ref<MusicReservationAuditView[]>([])
const denylist = ref<MusicDenylistEntryView[]>([])
const servers = ref<MusicNasServerView[]>([])
const showcases = ref<MusicShowcaseView[]>([])

const loading = ref(false)
const busy = ref(false)
const loadError = ref('')
const serverModalVisible = ref(false)
const showcaseModalVisible = ref(false)

const policyForm = reactive<{
  enabled: boolean
  publicReadMode: AudienceMode
  publicReadRolesText: string
  bindMode: AudienceMode
  bindRolesText: string
  libraryWriteMode: LibraryWriteMode
}>({
  enabled: true,
  publicReadMode: MusicProviderPolicyViewBindModeEnum.All,
  publicReadRolesText: '',
  bindMode: MusicProviderPolicyViewBindModeEnum.AdminOnly,
  bindRolesText: '',
  libraryWriteMode: MusicProviderPolicyViewLibraryWriteModeEnum.InheritBind,
})

const quotaInput = ref(1)
const serverForm = ref<ServerFormState>(emptyServerForm())
const showcaseForm = ref<ShowcaseFormState>(emptyShowcaseForm())

const current = computed(() => providers.value.find((p) => p.id === selectedId.value) ?? null)
const isNas = computed(() => current.value?.serverModel === 'ADMIN_MANAGED_SERVER')
const supportsShowcase = computed(
  () => current.value?.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE',
)
const activeServerOptions = computed(() =>
  servers.value
    .filter((s) => !s.retired)
    .map((s) => ({ value: s.serverId, label: `${s.displayName} (${s.serverId.slice(0, 8)})` })),
)
const showRoleInputs = computed(
  () =>
    policyForm.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist ||
    policyForm.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist,
)
const quotaRatio = computed(() => {
  if (!quota.value) return 0
  const max = quota.value.effectiveMaxBindings
  if (max <= 0) return quota.value.occupied > 0 ? 100 : 0
  return Math.min(100, Math.round((quota.value.occupied / max) * 100))
})
const quotaMeterClass = computed(() => {
  if (quotaRatio.value >= 100) return 'music-meter__fill--full'
  if (quotaRatio.value >= 80) return 'music-meter__fill--warn'
  return ''
})

function badgeStyle(provider: MusicProviderView) {
  return { '--music-badge-color': provider.badge?.color || '#4b5563' }
}

function badgeGlyph(provider: MusicProviderView): string {
  return provider.badge?.glyph || provider.displayName.slice(0, 1)
}

async function loadAllProviders() {
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = [...(data.items ?? [])].sort((a, b) => a.order - b.order)
    if (!selectedId.value && providers.value.length > 0) {
      selectedId.value = providers.value[0]!.id
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载音源列表失败')
  } finally {
    loading.value = false
  }
}

async function loadSelected() {
  if (!selectedId.value) return
  const p = selectedId.value
  loading.value = true
  loadError.value = ''
  try {
    const [polRes, qRes, accRes, denyRes] = await Promise.all([
      musicConsoleApi.getConsoleProviderPolicy({ p }),
      musicConsoleApi.getConsoleProviderQuota({ p }),
      musicConsoleApi.listConsoleProviderAccounts({ p }),
      musicConsoleApi.listConsoleDenylist({ p }),
    ])
    const pol = polRes.data
    const q = qRes.data
    policy.value = pol
    quota.value = q
    bindings.value = accRes.data.bindings ?? []
    reservations.value = accRes.data.reservations ?? []
    denylist.value = denyRes.data.items ?? []

    policyForm.enabled = pol.enabled
    policyForm.publicReadMode = pol.publicReadMode
    policyForm.publicReadRolesText = (pol.publicReadRoles ?? []).join(', ')
    policyForm.bindMode = pol.bindMode
    policyForm.bindRolesText = (pol.bindRoles ?? []).join(', ')
    policyForm.libraryWriteMode = pol.libraryWriteMode
    quotaInput.value = q.effectiveMaxBindings

    if (current.value?.serverModel === 'ADMIN_MANAGED_SERVER') {
      const [srvRes, scRes] = await Promise.all([
        musicConsoleApi.listConsoleNasServers({ p }),
        supportsShowcase.value
          ? musicConsoleApi.getConsoleShowcase({ p })
          : Promise.resolve({ data: { items: [] as MusicShowcaseView[] } }),
      ])
      servers.value = srvRes.data.items ?? []
      showcases.value = scRes.data.items ?? []
      if (!showcaseForm.value.serverId && servers.value.some((s) => !s.retired)) {
        showcaseForm.value.serverId = servers.value.find((s) => !s.retired)!.serverId
      }
    } else {
      servers.value = []
      showcases.value = []
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载音源配置失败')
  } finally {
    loading.value = false
  }
}

function selectProvider(id: string) {
  if (id === selectedId.value) return
  selectedId.value = id
}

async function savePolicy() {
  if (!selectedId.value || !policy.value) return
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleProviderPolicy({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicProviderPolicyUpdateRequest: {
        enabled: policyForm.enabled,
        publicReadMode: policyForm.publicReadMode,
        publicReadRoles: splitCommaList(policyForm.publicReadRolesText),
        bindMode: policyForm.bindMode,
        bindRoles: splitCommaList(policyForm.bindRolesText),
        libraryWriteMode: policyForm.libraryWriteMode,
        expectedPoolVersion: policy.value.poolVersion,
      },
    })
    Toast.success('策略已保存')
    await loadAllProviders()
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '保存策略失败'))
  } finally {
    busy.value = false
  }
}

async function saveQuota() {
  if (!selectedId.value || !quota.value) return
  const val = Number(quotaInput.value)
  if (!Number.isInteger(val) || val < 0 || val > 5000) {
    Toast.error('名额上限须为 0–5000 的整数')
    return
  }
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleProviderQuota({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicProviderQuotaUpdateRequest: {
        effectiveMaxBindings: val,
        expectedPoolVersion: quota.value.poolVersion,
      },
    })
    Toast.success('名额上限已更新')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '更新名额失败'))
  } finally {
    busy.value = false
  }
}

function revokeBinding(bindingId: string, deny: boolean) {
  if (!selectedId.value) return
  const p = selectedId.value
  Dialog.warning({
    title: deny ? '强制解绑并拉黑' : '强制解绑账号',
    description: deny
      ? '该用户的加密凭据与媒体票据将立即失效，且无法再次绑定此音源。'
      : '该用户的加密凭据与媒体票据将立即失效。',
    confirmType: 'danger',
    confirmText: deny ? '强退并拉黑' : '强制解绑',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicConsoleApi.revokeConsoleBinding({
          ...MUSIC_WRITE_HEADER,
          p,
          bindingId,
          deny: deny ? '1' : '0',
        })
        Toast.success(deny ? '已强退并加入黑名单' : '已强制解绑')
        await loadSelected()
      } catch (e) {
        Toast.error(formatApiError(e, '操作失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

async function cancelRes(ownerKey: string, opId: string) {
  if (!selectedId.value) return
  busy.value = true
  try {
    await musicConsoleApi.cancelConsoleReservation({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicAdminCancelReservationRequest: { ownerKey, opId, deny: false },
    })
    Toast.success('已取消占位')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '取消占位失败'))
  } finally {
    busy.value = false
  }
}

async function unblockOwner(ownerKey: string) {
  if (!selectedId.value) return
  busy.value = true
  try {
    await musicConsoleApi.removeConsoleDenylist({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicRemoveDenylistRequest: { ownerKey },
    })
    Toast.success(`已移出黑名单：${ownerKey}`)
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '解除黑名单失败'))
  } finally {
    busy.value = false
  }
}

function openServerModal() {
  serverForm.value = emptyServerForm()
  serverModalVisible.value = true
}

async function createNasServer() {
  if (!selectedId.value) return
  busy.value = true
  try {
    const draft = serverForm.value
    await musicConsoleApi.createConsoleNasServer({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicNasServerCreateRequest: {
        displayName: draft.displayName.trim() || draft.baseUrl.trim() || draft.fnId.trim(),
        baseUrl: draft.baseUrl.trim() || undefined,
        fnId: draft.fnId.trim() || undefined,
        allowLan: draft.allowLan,
        allowedLanCidrs: splitCommaList(draft.allowedLanCidrsText),
        spkiSha256Pins: splitCommaList(draft.spkiPinsText),
      },
    })
    serverModalVisible.value = false
    Toast.success('服务器已注册')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '注册服务器失败'))
  } finally {
    busy.value = false
  }
}

function retireNasServer(serverId: string) {
  if (!selectedId.value) return
  const p = selectedId.value
  Dialog.warning({
    title: '退役托管服务器',
    description: '退役后将立即阻断关联请求并撤销绑定与展柜账号，操作不可恢复。',
    confirmType: 'danger',
    confirmText: '确认退役',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicConsoleApi.retireConsoleNasServer({
          ...MUSIC_WRITE_HEADER,
          p,
          serverId,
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

function openShowcaseModal() {
  showcaseForm.value = emptyShowcaseForm(activeServerOptions.value[0]?.value ?? '')
  showcaseModalVisible.value = true
}

async function saveShowcase() {
  if (!selectedId.value) return
  const draft = showcaseForm.value
  if (!draft.ack) {
    Toast.error('请先勾选版权与带宽风险确认')
    return
  }
  busy.value = true
  try {
    const credentials: Record<string, string> =
      draft.flowId === 'apikey'
        ? { apiKey: draft.apiKey.trim() }
        : { username: draft.username.trim(), password: draft.password }
    await musicConsoleApi.updateConsoleShowcase({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicShowcaseSaveRequest: {
        serverId: draft.serverId,
        flowId: draft.flowId,
        credentials,
        acknowledgeCopyrightAndBandwidth: true,
      },
    })
    showcaseForm.value.password = ''
    showcaseForm.value.apiKey = ''
    showcaseModalVisible.value = false
    Toast.success('只读展柜账号已启用')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '保存展柜账号失败'))
  } finally {
    busy.value = false
  }
}

function removeShowcase(serverId: string) {
  if (!selectedId.value) return
  const p = selectedId.value
  Dialog.warning({
    title: '停用展柜账号',
    description: '停用后已签发的展柜媒体票据将立即失效。',
    confirmType: 'danger',
    confirmText: '立即停用',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicConsoleApi.deleteConsoleShowcase({
          ...MUSIC_WRITE_HEADER,
          p,
          serverId,
        })
        Toast.success('展柜账号已停用')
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
  void loadSelected()
})

onMounted(() => {
  void loadAllProviders()
})
</script>

<template>
  <section class="music-stack" aria-label="音源管理">
    <VAlert v-if="loadError" type="error" :title="loadError" :closable="false">
      <template #actions>
        <VButton size="sm" @click="selectedId ? loadSelected() : loadAllProviders()">重试</VButton>
      </template>
    </VAlert>

    <VLoading v-if="loading && providers.length === 0" />

    <div v-else-if="providers.length > 0" class="music-workspace">
      <!-- 左侧音源列表 -->
      <aside class="music-rail" aria-label="音源列表">
        <VCard :body-class="['!p-0']">
          <div class="music-rail-list" role="tablist">
            <button
              v-for="item in providers"
              :key="item.id"
              type="button"
              role="tab"
              :aria-selected="item.id === selectedId"
              class="music-rail-item"
              :class="{ 'music-rail-item--active': item.id === selectedId }"
              @click="selectProvider(item.id)"
            >
              <span class="music-badge" :style="badgeStyle(item)" aria-hidden="true">
                {{ badgeGlyph(item) }}
              </span>
              <span class="music-rail-label">{{ item.displayName }}</span>
              <span
                class="music-rail-dot"
                :class="item.enabled ? 'music-rail-dot--on' : 'music-rail-dot--off'"
                :title="item.enabled ? '已启用' : '已停用'"
                :aria-label="item.enabled ? '已启用' : '已停用'"
              />
            </button>
          </div>
        </VCard>
      </aside>

      <!-- 右侧音源详情 -->
      <div class="music-stack">
        <VLoading v-if="loading && !policy" />

        <template v-else-if="current && policy && quota">
          <!-- 1. 开关与访问策略 -->
          <VCard :body-class="['!p-0']">
            <template #header>
              <div class="music-card-header">
                <div class="music-card-header-main">
                  <span class="music-badge" :style="badgeStyle(current)" aria-hidden="true">
                    {{ badgeGlyph(current) }}
                  </span>
                  <h3 class="music-card-title">{{ current.displayName }}</h3>
                  <VStatusDot
                    :state="current.enabled ? 'success' : 'default'"
                    :text="current.enabled ? '已启用' : '已停用'"
                  />
                </div>
                <span class="music-card-meta">{{ formatAccessModel(current.accessModel) }}</span>
              </div>
            </template>

            <div class="music-form-clean">
              <FormKit
                id="music-policy-form"
                type="form"
                :actions="false"
                @submit="savePolicy"
              >
                <div class="music-card-pad">
                  <div class="music-switch-row">
                    <FormKit
                      v-model="policyForm.enabled"
                      type="checkbox"
                      name="enabled"
                      label="启用此音源"
                    />
                  </div>

                  <div class="music-form-grid">
                    <FormKit
                      v-model="policyForm.publicReadMode"
                      type="select"
                      name="publicReadMode"
                      label="公开读取"
                      :options="AUDIENCE_OPTIONS"
                    />
                    <FormKit
                      v-model="policyForm.bindMode"
                      type="select"
                      name="bindMode"
                      label="账号绑定"
                      :options="AUDIENCE_OPTIONS"
                    />
                    <FormKit
                      v-model="policyForm.libraryWriteMode"
                      type="select"
                      name="libraryWriteMode"
                      label="曲库写入"
                      :options="WRITE_OPTIONS"
                    />
                  </div>

                  <div v-if="showRoleInputs" class="music-role-row">
                    <FormKit
                      v-if="
                        policyForm.publicReadMode ===
                        MusicProviderPolicyViewBindModeEnum.RoleAllowlist
                      "
                      v-model="policyForm.publicReadRolesText"
                      type="text"
                      name="publicReadRolesText"
                      label="公开读取角色白名单"
                      placeholder="多个角色用逗号分隔"
                    />
                    <FormKit
                      v-if="
                        policyForm.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist
                      "
                      v-model="policyForm.bindRolesText"
                      type="text"
                      name="bindRolesText"
                      label="允许绑定角色白名单"
                      placeholder="多个角色用逗号分隔"
                    />
                  </div>
                </div>

                <div class="music-card-footer music-card-footer--end">
                  <VButton
                    type="secondary"
                    :loading="busy"
                    @click="submitForm('music-policy-form')"
                  >
                    保存策略
                  </VButton>
                </div>
              </FormKit>
            </div>
          </VCard>

          <!-- 2. 托管服务器与展柜（仅 NAS 类音源） -->
          <VCard v-if="isNas" :body-class="['!p-0']">
            <template #header>
              <div class="music-card-header">
                <div class="music-card-header-main">
                  <h3 class="music-card-title">托管服务器</h3>
                  <span class="music-card-count">{{ servers.length }}</span>
                </div>
                <VSpace spacing="xs">
                  <VButton
                    v-if="supportsShowcase"
                    size="sm"
                    :disabled="activeServerOptions.length === 0"
                    @click="openShowcaseModal"
                  >
                    配置展柜
                  </VButton>
                  <VButton type="secondary" size="sm" @click="openServerModal">
                    <template #icon><RiAddCircleLine /></template>
                    注册服务器
                  </VButton>
                </VSpace>
              </div>
            </template>

            <div v-if="servers.length === 0" class="music-empty-compact">
              <RiServerLine class="music-empty-compact__icon" aria-hidden="true" />
              <p class="music-empty-compact__title">尚未注册服务器</p>
              <div class="music-empty-compact__action">
                <VButton size="sm" @click="openServerModal">注册服务器</VButton>
              </div>
            </div>

            <VEntityContainer v-else>
              <VEntity v-for="s in servers" :key="s.serverId">
                <template #start>
                  <VEntityField
                    :title="s.displayName"
                    :description="`${s.baseUrl} · ${s.serverId.slice(0, 8)}`"
                  />
                </template>
                <template #end>
                  <VEntityField>
                    <template #description>
                      <VStatusDot
                        :state="s.retired ? 'error' : 'success'"
                        :text="s.retired ? '已退役' : '运行中'"
                      />
                    </template>
                  </VEntityField>
                  <VEntityField v-if="!s.retired">
                    <template #description>
                      <VButton
                        size="xs"
                        type="danger"
                        :disabled="busy"
                        @click="retireNasServer(s.serverId)"
                      >
                        退役
                      </VButton>
                    </template>
                  </VEntityField>
                </template>
              </VEntity>
            </VEntityContainer>

            <template v-if="supportsShowcase && showcases.length > 0">
              <div class="music-sub-header">
                <span>只读展柜账号</span>
                <span class="music-num">{{ showcases.length }}</span>
              </div>
              <VEntityContainer>
                <VEntity v-for="sc in showcases" :key="sc.serverId">
                  <template #start>
                    <VEntityField
                      :title="sc.upstreamSubject"
                      :description="`服务器 ${sc.serverId.slice(0, 8)}`"
                    />
                  </template>
                  <template #end>
                    <VEntityField>
                      <template #description>
                        <VStatusDot
                          :state="sc.active ? 'success' : 'default'"
                          :text="sc.active ? '启用中' : '已停用'"
                        />
                      </template>
                    </VEntityField>
                    <VEntityField v-if="sc.active">
                      <template #description>
                        <VButton
                          size="xs"
                          type="danger"
                          :disabled="busy"
                          @click="removeShowcase(sc.serverId)"
                        >
                          停用
                        </VButton>
                      </template>
                    </VEntityField>
                  </template>
                </VEntity>
              </VEntityContainer>
            </template>
          </VCard>

          <!-- 3. 账号池名额与绑定记录 -->
          <VCard :body-class="['!p-0']">
            <template #header>
              <div class="music-card-header">
                <div class="music-card-header-main">
                  <h3 class="music-card-title">账号池与绑定</h3>
                  <span class="music-card-count">{{ bindings.length }}</span>
                </div>
                <VButton size="sm" :loading="loading" @click="loadSelected">
                  <template #icon><RiRefreshLine /></template>
                  刷新
                </VButton>
              </div>
            </template>

            <div class="music-quota-strip music-form-clean">
              <div class="music-quota-metric">
                <div class="music-quota-headline">
                  <span class="music-muted">
                    绑定 <span class="music-num">{{ quota.activeBindings }}</span> · 占位
                    <span class="music-num">{{ quota.activeReservations }}</span>
                  </span>
                  <span class="music-quota-value">
                    {{ quota.occupied }} / {{ quota.effectiveMaxBindings }}
                  </span>
                </div>
                <div class="music-meter" aria-hidden="true">
                  <div
                    class="music-meter__fill"
                    :class="quotaMeterClass"
                    :style="{ width: `${quotaRatio}%` }"
                  />
                </div>
              </div>

              <FormKit id="music-quota-form" type="form" :actions="false" @submit="saveQuota">
                <div class="music-quota-editor">
                  <label class="music-quota-editor-label" for="music-quota-max">名额上限</label>
                  <div class="music-quota-input">
                    <FormKit
                      id="music-quota-max"
                      v-model.number="quotaInput"
                      type="number"
                      name="effectiveMaxBindings"
                      min="0"
                      max="5000"
                      number="integer"
                      validation="required|min:0|max:5000"
                    />
                  </div>
                  <VButton
                    size="sm"
                    type="secondary"
                    :loading="busy"
                    @click="submitForm('music-quota-form')"
                  >
                    更新
                  </VButton>
                </div>
              </FormKit>
            </div>

            <div
              v-if="bindings.length === 0 && reservations.length === 0 && denylist.length === 0"
              class="music-empty-compact"
            >
              <RiUserLine class="music-empty-compact__icon" aria-hidden="true" />
              <p class="music-empty-compact__title">暂无已绑定账号</p>
            </div>

            <VEntityContainer v-if="bindings.length > 0">
              <VEntity v-for="b in bindings" :key="b.bindingId">
                <template #start>
                  <VEntityField
                    :title="b.profile?.nickname || b.accountId"
                    :description="`${b.ownerKey} · ${b.accountId}`"
                  />
                </template>
                <template #end>
                  <VEntityField>
                    <template #description>
                      <VStatusDot
                        :state="b.status === 'ACTIVE' ? 'success' : 'warning'"
                        :text="formatBindingStatus(b.status)"
                      />
                    </template>
                  </VEntityField>
                  <VEntityField>
                    <template #description>
                      <VSpace spacing="xs">
                        <VButton
                          size="xs"
                          :disabled="busy"
                          @click="revokeBinding(b.bindingId, false)"
                        >
                          解绑
                        </VButton>
                        <VButton
                          size="xs"
                          type="danger"
                          :disabled="busy"
                          @click="revokeBinding(b.bindingId, true)"
                        >
                          拉黑
                        </VButton>
                      </VSpace>
                    </template>
                  </VEntityField>
                </template>
              </VEntity>
            </VEntityContainer>

            <template v-if="reservations.length > 0">
              <div class="music-sub-header">
                <span>进行中占位</span>
                <span class="music-num">{{ reservations.length }}</span>
              </div>
              <VEntityContainer>
                <VEntity v-for="r in reservations" :key="r.opId">
                  <template #start>
                    <VEntityField
                      :title="r.ownerKey"
                      :description="`通道 ${r.flowId} · ${r.opId.slice(0, 8)}`"
                    />
                  </template>
                  <template #end>
                    <VEntityField>
                      <template #description>
                        <VButton size="xs" :disabled="busy" @click="cancelRes(r.ownerKey, r.opId)">
                          取消占位
                        </VButton>
                      </template>
                    </VEntityField>
                  </template>
                </VEntity>
              </VEntityContainer>
            </template>

            <template v-if="denylist.length > 0">
              <div class="music-sub-header">
                <span>黑名单</span>
                <span class="music-num">{{ denylist.length }}</span>
              </div>
              <VEntityContainer>
                <VEntity v-for="d in denylist" :key="d.ownerKey">
                  <template #start>
                    <VEntityField
                      :title="d.ownerKey"
                      :description="`操作人 ${d.by || '-'} · ${d.reason || '管理员限制'}`"
                    />
                  </template>
                  <template #end>
                    <VEntityField>
                      <template #description>
                        <VButton size="xs" :disabled="busy" @click="unblockOwner(d.ownerKey)">
                          解除
                        </VButton>
                      </template>
                    </VEntityField>
                  </template>
                </VEntity>
              </VEntityContainer>
            </template>
          </VCard>

          <!-- 4. L3 可折叠技术详情（默认收起，保持主界面安静） -->
          <details class="music-details">
            <summary class="music-details__summary">
              <span>能力与诊断详情</span>
              <RiArrowRightSLine class="music-details__chevron" aria-hidden="true" />
            </summary>
            <div class="music-details__body">
              <div class="music-cap-list">
                <span v-for="cap in current.capabilities" :key="cap" class="music-cap-chip">
                  {{ formatCapability(cap) }}
                </span>
              </div>
              <div class="music-kv-grid">
                <div>
                  <div class="music-kv__label">音源 ID</div>
                  <div class="music-kv__val">{{ current.id }}</div>
                </div>
                <div>
                  <div class="music-kv__label">策略 / 账号池版本</div>
                  <div class="music-kv__val">v{{ policy.policyVersion }} / v{{ policy.poolVersion }}</div>
                </div>
                <div>
                  <div class="music-kv__label">授权代次 (authzEpoch)</div>
                  <div class="music-kv__val">{{ quota.authzEpoch }}</div>
                </div>
                <div>
                  <div class="music-kv__label">待删凭据队列</div>
                  <div class="music-kv__val">
                    {{ quota.pendingSecretDeletes }} / {{ quota.totalWorstCaseDeleteSlots }}（上限
                    {{ quota.hardDeleteQueueCap }}）
                  </div>
                </div>
                <div>
                  <div class="music-kv__label">序列化体积</div>
                  <div class="music-kv__val">{{ formatBytes(quota.serializedBytes) }}</div>
                </div>
              </div>
            </div>
          </details>
        </template>
      </div>
    </div>
  </section>

  <!-- 注册 NAS 服务器弹窗 -->
  <VModal v-model:visible="serverModalVisible" :width="520" title="注册托管服务器">
    <div class="music-modal-body">
      <FormKit
        id="music-create-server-form"
        type="form"
        :actions="false"
        @submit="createNasServer"
      >
        <FormKit
          v-model="serverForm.displayName"
          type="text"
          name="displayName"
          label="展示名称"
          placeholder="家用 Navidrome / 飞牛"
        />
        <FormKit
          v-model="serverForm.baseUrl"
          type="url"
          name="baseUrl"
          label="HTTPS 地址"
          placeholder="https://music.example.com"
          help="创建后不可更改；填写中继短 ID 时可留空。"
        />
        <FormKit
          v-model="serverForm.fnId"
          type="text"
          name="fnId"
          label="中继短 ID（可选）"
          placeholder="如 FN Connect ID"
        />
        <FormKit
          v-model="serverForm.spkiPinsText"
          type="text"
          name="spkiPinsText"
          label="TLS 公钥指纹（可选）"
          placeholder="sha256/...，多个用逗号分隔"
        />
        <FormKit
          v-model="serverForm.allowLan"
          type="checkbox"
          name="allowLan"
          label="允许访问内网（需配置 CIDR 白名单）"
        />
        <FormKit
          v-if="serverForm.allowLan"
          v-model="serverForm.allowedLanCidrsText"
          type="text"
          name="allowedLanCidrsText"
          label="内网 CIDR 白名单"
          placeholder="192.168.1.0/24, 10.0.0.10/32"
          validation="required"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-create-server-form')">
          注册
        </VButton>
        <VButton :disabled="busy" @click="serverModalVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 配置只读展柜弹窗 -->
  <VModal v-model:visible="showcaseModalVisible" :width="500" title="配置只读展柜账号">
    <div class="music-modal-body">
      <VAlert
        type="info"
        title="仅用于已发布精选歌单的只读试听"
        description="与个人绑定账号互相隔离，不开放任意搜索。"
        :closable="false"
        style="margin-bottom: 1rem"
      />
      <FormKit
        id="music-showcase-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="saveShowcase"
      >
        <FormKit
          v-model="showcaseForm.serverId"
          type="select"
          name="serverId"
          label="服务器"
          :options="activeServerOptions"
          validation="required"
        />
        <FormKit
          v-model="showcaseForm.flowId"
          type="select"
          name="flowId"
          label="认证方式"
          :options="SHOWCASE_FLOW_OPTIONS"
        />
        <template v-if="showcaseForm.flowId !== 'apikey'">
          <FormKit
            v-model="showcaseForm.username"
            type="text"
            name="username"
            label="只读用户名"
            validation="required"
          />
          <FormKit
            v-model="showcaseForm.password"
            type="password"
            name="password"
            label="密码"
            validation="required"
          />
        </template>
        <FormKit
          v-else
          v-model="showcaseForm.apiKey"
          type="password"
          name="apiKey"
          label="API Key"
          validation="required"
        />
        <FormKit
          v-model="showcaseForm.ack"
          type="checkbox"
          name="ack"
          label="我已确认发布曲目符合版权规范，并知晓服务器代理带宽开销。"
          validation="accepted"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-showcase-form')">
          保存并启用
        </VButton>
        <VButton :disabled="busy" @click="showcaseModalVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
