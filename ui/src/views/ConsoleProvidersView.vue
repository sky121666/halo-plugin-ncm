<script setup lang="ts">
import { submitForm } from '@formkit/core'
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VEntity,
  VEntityContainer,
  VEntityField,
  VLoading,
  VModal,
  VSpace,
  VStatusDot,
  VTabbar,
  VTag,
} from '@halo-dev/components'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import RiAddCircleLine from '~icons/ri/add-circle-line'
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
  { value: MusicProviderPolicyViewLibraryWriteModeEnum.Disabled, label: '全局只读禁写' },
]

const SHOWCASE_FLOW_OPTIONS = [
  { value: 'password', label: '只读用户名 / 密码' },
  { value: 'apikey', label: 'OpenSubsonic API Key' },
]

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

const serverForm = ref<ServerFormState>(emptyServerForm())
const showcaseForm = ref<ShowcaseFormState>(emptyShowcaseForm())

const providerTabs = computed(() =>
  providers.value.map((p) => ({
    id: p.id,
    label: `${p.displayName}${p.enabled ? '' : '（已停用）'}`,
  })),
)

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
    policy.value = pol
    policyForm.enabled = pol.enabled
    policyForm.publicReadMode = pol.publicReadMode
    policyForm.publicReadRolesText = (pol.publicReadRoles ?? []).join(', ')
    policyForm.bindMode = pol.bindMode
    policyForm.bindRolesText = (pol.bindRoles ?? []).join(', ')
    policyForm.libraryWriteMode = pol.libraryWriteMode

    quota.value = qRes.data
    quotaInput.value = qRes.data.effectiveMaxBindings
    bindings.value = accRes.data.bindings ?? []
    reservations.value = accRes.data.reservations ?? []
    denylist.value = denyRes.data.items ?? []

    if (isNas.value) {
      const srvRes = await musicConsoleApi.listConsoleNasServers({ p })
      servers.value = srvRes.data.items ?? []
      if (!showcaseForm.value.serverId && servers.value.some((s) => !s.retired)) {
        showcaseForm.value.serverId = servers.value.find((s) => !s.retired)!.serverId
      }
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
    loadError.value = formatApiError(e, '读取音源详情失败')
  } finally {
    loading.value = false
  }
}

watch(selectedId, () => {
  void loadSelected()
})

function selectProvider(id: string | number) {
  selectedId.value = String(id)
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
    Toast.success('受众与开关策略已保存')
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
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleProviderQuota({
      ...MUSIC_WRITE_HEADER,
      p: selectedId.value,
      musicProviderQuotaUpdateRequest: {
        effectiveMaxBindings: Number(quotaInput.value),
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
    title: deny ? '强制解绑并加入黑名单' : '强制解绑账号',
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
        Toast.error(formatApiError(e, '强退失败'))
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
    Toast.success(`已解除 ${ownerKey} 的黑名单`)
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
    Toast.success('NAS 服务器已注册（baseUrl 创建后不可变）')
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
    title: '永久退役托管服务器',
    description: '退役后将立即阻断所有关联请求并分批撤销绑定与 Showcase，操作不可恢复。',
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
        Toast.success('服务器已退役并触发批量撤销')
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
    Toast.error('启用独立 Showcase 展柜前必须勾选版权与带宽风险确认')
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
    Toast.success('独立只读 Showcase 账号已启用')
    await loadSelected()
  } catch (e) {
    Toast.error(formatApiError(e, '保存 Showcase 失败'))
  } finally {
    busy.value = false
  }
}

function removeShowcase(serverId: string) {
  if (!selectedId.value) return
  const p = selectedId.value
  Dialog.warning({
    title: '停用 Showcase 展柜账号',
    description: '停用后已签发的 Showcase 媒体票据将在下一次 Range 请求立即返回 403。',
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
        Toast.success('Showcase 已立即停用')
        await loadSelected()
      } catch (e) {
        Toast.error(formatApiError(e, '停用失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

onMounted(() => {
  void loadAllProviders()
})
</script>

<template>
  <VSpace direction="column" align="stretch" spacing="md">
    <VAlert v-if="loadError" type="error" :title="loadError" :closable="false">
      <template #actions>
        <VButton size="sm" @click="selectedId ? loadSelected() : loadAllProviders()">重试</VButton>
      </template>
    </VAlert>

    <VTabbar
      v-if="providerTabs.length > 0"
      :active-id="selectedId"
      :items="providerTabs"
      type="pills"
      class="music-provider-tabs"
      @update:active-id="selectProvider"
    />

    <VLoading v-if="loading && !policy" />

    <template v-else-if="current && policy && quota">
      <!-- 1. 开关与受众策略 -->
      <VCard>
        <template #header>
          <div class="music-card-header">
            <VSpace align="center">
              <h3 class="music-card-title">{{ current.displayName }} · 开关与受众策略</h3>
              <VStatusDot
                :state="current.enabled ? 'success' : 'default'"
                :text="current.enabled ? '已启用' : '已停用'"
              />
            </VSpace>
            <VSpace spacing="xs">
              <VTag theme="default">{{ current.accessModel }}</VTag>
              <VTag theme="default">
                policy v{{ policy.policyVersion }} · pool v{{ policy.poolVersion }}
              </VTag>
            </VSpace>
          </div>
        </template>

        <FormKit
          id="music-policy-form"
          type="form"
          :actions="false"
          @submit="savePolicy"
        >
          <FormKit
            v-model="policyForm.enabled"
            type="checkbox"
            name="enabled"
            label="启用此音源（关闭后前台与个人中心绑定均不可访问）"
          />
          <div class="music-form-grid">
            <FormKit
              v-model="policyForm.publicReadMode"
              type="select"
              name="publicReadMode"
              label="公开读取受众"
              :options="AUDIENCE_OPTIONS"
            />
            <FormKit
              v-if="policyForm.publicReadMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist"
              v-model="policyForm.publicReadRolesText"
              type="text"
              name="publicReadRolesText"
              label="允许公开读取的角色（逗号分隔）"
              placeholder="role-a, role-b"
            />
            <FormKit
              v-model="policyForm.bindMode"
              type="select"
              name="bindMode"
              label="个人账号绑定受众"
              :options="AUDIENCE_OPTIONS"
            />
            <FormKit
              v-if="policyForm.bindMode === MusicProviderPolicyViewBindModeEnum.RoleAllowlist"
              v-model="policyForm.bindRolesText"
              type="text"
              name="bindRolesText"
              label="允许绑定的角色（逗号分隔）"
              placeholder="editor, member"
            />
            <FormKit
              v-model="policyForm.libraryWriteMode"
              type="select"
              name="libraryWriteMode"
              label="个人曲库写操作策略"
              :options="WRITE_OPTIONS"
            />
          </div>
          <VSpace align="center">
            <VButton type="secondary" :loading="busy" @click="submitForm('music-policy-form')">
              保存策略
            </VButton>
            <span class="music-muted">能力：{{ current.capabilities.join(', ') }}</span>
          </VSpace>
        </FormKit>
      </VCard>

      <!-- 2. 账号池名额与安全预算 -->
      <VCard>
        <template #header>
          <div class="music-card-header">
            <h3 class="music-card-title">账号池名额与安全预算</h3>
            <VTag theme="default">authzEpoch = {{ quota.authzEpoch }}</VTag>
          </div>
        </template>

        <div class="music-stats-grid">
          <div>
            <div class="music-muted">当前占用 / 名额上限</div>
            <strong>{{ quota.occupied }} / {{ quota.effectiveMaxBindings }}</strong>
            <div class="music-muted">
              正式绑定 {{ quota.activeBindings }} · 占位 {{ quota.activeReservations }}
            </div>
          </div>
          <div>
            <div class="music-muted">待删 Secret 队列 / 最坏槽位</div>
            <strong>
              {{ quota.pendingSecretDeletes }} / {{ quota.totalWorstCaseDeleteSlots }}（硬顶
              {{ quota.hardDeleteQueueCap }}）
            </strong>
          </div>
          <div>
            <div class="music-muted">Pool 序列化体积</div>
            <strong>{{ formatBytes(quota.serializedBytes) }}</strong>
          </div>
        </div>

        <FormKit id="music-quota-form" type="form" :actions="false" @submit="saveQuota">
          <div class="music-inline-form">
            <FormKit
              v-model.number="quotaInput"
              type="number"
              name="effectiveMaxBindings"
              label="有效名额上限"
              min="0"
              max="5000"
              number="integer"
              validation="required|min:0|max:5000"
            />
            <VButton type="secondary" :loading="busy" @click="submitForm('music-quota-form')">
              更新名额
            </VButton>
          </div>
        </FormKit>
      </VCard>

      <!-- 3. 托管 NAS 服务器与独立 Showcase -->
      <VCard v-if="isNas" :body-class="['!p-0']">
        <template #header>
          <div class="music-card-header">
            <div>
              <h3 class="music-card-title">托管 NAS 服务器（管理员白名单）</h3>
              <p class="music-card-desc">baseUrl 创建后不可变；更换地址请先退役旧服务器再新建。</p>
            </div>
            <VSpace>
              <VButton
                v-if="supportsShowcase"
                size="sm"
                :disabled="activeServerOptions.length === 0"
                @click="openShowcaseModal"
              >
                配置 Showcase
              </VButton>
              <VButton type="secondary" size="sm" @click="openServerModal">
                <template #icon><RiAddCircleLine /></template>
                注册服务器
              </VButton>
            </VSpace>
          </div>
        </template>

        <VEmpty
          v-if="servers.length === 0"
          title="尚未注册服务器"
          message="点击右上角「注册服务器」添加 HTTPS 地址或官方白名单中继短 ID。"
        />

        <VEntityContainer v-else>
          <VEntity v-for="s in servers" :key="s.serverId">
            <template #start>
              <VEntityField :title="s.displayName" :description="`${s.baseUrl} · ${s.serverId}`" />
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
          <div class="music-sub-header">独立只读 Showcase 展柜账号</div>
          <VEntityContainer>
            <VEntity v-for="sc in showcases" :key="sc.serverId">
              <template #start>
                <VEntityField
                  :title="sc.upstreamSubject"
                  :description="`serverId: ${sc.serverId} · epoch: ${sc.showcaseEpoch}`"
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
                      立即停用
                    </VButton>
                  </template>
                </VEntityField>
              </template>
            </VEntity>
          </VEntityContainer>
        </template>
      </VCard>

      <!-- 4. 已绑定账号（脱敏审计）、进行中占位与黑名单 -->
      <VCard :body-class="['!p-0']">
        <template #header>
          <div class="music-card-header">
            <h3 class="music-card-title">已绑定账号（{{ bindings.length }}）与黑名单</h3>
            <VButton size="sm" :loading="loading" @click="loadSelected">刷新</VButton>
          </div>
        </template>

        <VEmpty
          v-if="bindings.length === 0"
          title="暂无已绑定账号"
          message="此音源当前没有任何有效个人绑定。"
        />

        <VEntityContainer v-else>
          <VEntity v-for="b in bindings" :key="b.bindingId">
            <template #start>
              <VEntityField
                :title="`${b.profile?.nickname || '-'} (${b.accountId})`"
                :description="`Halo: ${b.ownerKey} · Binding: ${b.bindingId.slice(0, 12)}…`"
              />
            </template>
            <template #end>
              <VEntityField>
                <template #description>
                  <VStatusDot
                    :state="b.status === 'ACTIVE' ? 'success' : 'warning'"
                    :text="b.status"
                  />
                </template>
              </VEntityField>
              <VEntityField>
                <template #description>
                  <VSpace spacing="xs">
                    <VButton size="xs" :disabled="busy" @click="revokeBinding(b.bindingId, false)">
                      强退
                    </VButton>
                    <VButton
                      size="xs"
                      type="danger"
                      :disabled="busy"
                      @click="revokeBinding(b.bindingId, true)"
                    >
                      强退并拉黑
                    </VButton>
                  </VSpace>
                </template>
              </VEntityField>
            </template>
          </VEntity>
        </VEntityContainer>

        <template v-if="reservations.length > 0">
          <div class="music-sub-header">进行中占位（{{ reservations.length }}）</div>
          <VEntityContainer>
            <VEntity v-for="r in reservations" :key="r.opId">
              <template #start>
                <VEntityField
                  :title="r.ownerKey"
                  :description="`${r.kind} / ${r.flowId} · opId: ${r.opId.slice(0, 12)}…`"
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
          <div class="music-sub-header">黑名单（{{ denylist.length }}）</div>
          <VEntityContainer>
            <VEntity v-for="d in denylist" :key="d.ownerKey">
              <template #start>
                <VEntityField
                  :title="d.ownerKey"
                  :description="`操作人: ${d.by || '-'} · 原因: ${d.reason || '-'}`"
                />
              </template>
              <template #end>
                <VEntityField>
                  <template #description>
                    <VButton size="xs" :disabled="busy" @click="unblockOwner(d.ownerKey)">
                      解除黑名单
                    </VButton>
                  </template>
                </VEntityField>
              </template>
            </VEntity>
          </VEntityContainer>
        </template>
      </VCard>
    </template>
  </VSpace>

  <!-- 注册 NAS 服务器弹窗 -->
  <VModal v-model:visible="serverModalVisible" :width="540" title="注册托管 NAS 服务器">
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
        label="HTTPS 地址 (baseUrl)"
        placeholder="https://music.example.com"
        help="创建后不可变；若填写中继短 ID 可留空由服务端无凭据探测。"
      />
      <FormKit
        v-model="serverForm.fnId"
        type="text"
        name="fnId"
        label="中继短 ID（可选，如 FN Connect ID）"
        placeholder="仅支持官方后缀中继的源"
      />
      <FormKit
        v-model="serverForm.spkiPinsText"
        type="text"
        name="spkiPinsText"
        label="TLS SPKI SHA-256 Pin（可选，逗号分隔）"
        placeholder="sha256/..."
        help="支持同时预置新旧两把公钥指纹以平滑轮换。"
      />
      <FormKit
        v-model="serverForm.allowLan"
        type="checkbox"
        name="allowLan"
        label="允许访问内网（必须填写 CIDR 白名单，永不放行回环与云元数据段）"
      />
      <FormKit
        v-if="serverForm.allowLan"
        v-model="serverForm.allowedLanCidrsText"
        type="text"
        name="allowedLanCidrsText"
        label="允许的内网 CIDR 白名单（逗号分隔）"
        placeholder="192.168.1.0/24, 10.0.0.10/32"
        validation="required"
      />
    </FormKit>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('music-create-server-form')">
          注册
        </VButton>
        <VButton :disabled="busy" @click="serverModalVisible = false">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 配置 Showcase 弹窗 -->
  <VModal v-model:visible="showcaseModalVisible" :width="520" title="配置独立只读 Showcase 展柜账号">
    <VSpace direction="column" align="stretch" spacing="sm">
      <VAlert
        type="info"
        title="独立只读隔离"
        description="与个人绑定账号严格互斥；仅用于站长显式发布的精选歌单只读试听，禁止任意搜索。"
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
          v-model="showcaseForm.serverId"
          type="select"
          name="serverId"
          label="选择服务器"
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
          label="我已确认所发布曲目符合版权规范，并自行承担服务器代理出站带宽风险。"
          validation="accepted"
        />
      </FormKit>
    </VSpace>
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

<style scoped>
.music-provider-tabs {
  align-self: flex-start;
  max-width: 100%;
}

.music-card-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  flex-wrap: wrap;
  width: 100%;
}

.music-card-title {
  margin: 0;
  font-size: 0.95rem;
  font-weight: 600;
}

.music-card-desc,
.music-muted {
  margin: 0.2rem 0 0;
  font-size: 0.78rem;
  opacity: 0.7;
}

.music-form-grid,
.music-stats-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 0.75rem 1rem;
  margin: 0.75rem 0;
}

.music-inline-form {
  display: flex;
  align-items: flex-end;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.music-sub-header {
  padding: 0.65rem 1rem;
  font-size: 0.8rem;
  font-weight: 600;
  border-top: 1px solid var(--color-border, #e5e7eb);
  opacity: 0.8;
}
</style>
