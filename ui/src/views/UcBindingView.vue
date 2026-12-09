<script setup lang="ts">
import './consoleLayout.css'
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
  VEmpty,
  VLoading,
  VMenu,
  VMenuItem,
  VPageHeader,
  VSpace,
  VStatusDot,
  VTag,
} from '@halo-dev/components'
import QRCode from 'qrcode'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiLockLine from '~icons/ri/lock-line'
import RiMusic2Line from '~icons/ri/music-2-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicPublicApi,
  musicUcApi,
  type MusicAuthFlowView,
  type MusicProviderView,
  type MusicUcBindingPollView,
  type MusicUcBindingStartView,
  type MusicUcBindingStatusView,
  type MusicUcNasServerView,
} from '@/api'
import InfoTip from '@/components/InfoTip.vue'
import {
  formatBindingStatus,
  formatDateTime,
  formatFieldLabel,
  formatPollState,
  isSensitiveField,
} from './musicLabels'

const route = useRoute()
const providers = ref<MusicProviderView[]>([])
const selectedId = ref('')
const status = ref<MusicUcBindingStatusView | null>(null)
const selectedFlowId = ref('')
const serverId = ref('')
const availableServers = ref<MusicUcNasServerView[]>([])
const serversLoading = ref(false)
const inputFields = reactive<Record<string, string>>({})
const riskAckAccepted = ref(false)
const riskToken = ref('')

const activeStart = ref<MusicUcBindingStartView | null>(null)
const qrDataUrl = ref('')
const pollState = ref<MusicUcBindingPollView | null>(null)
const loading = ref(false)
const busy = ref(false)
const loadError = ref('')
let pollTimer: number | null = null

const currentProvider = computed(
  () => providers.value.find((p) => p.id === selectedId.value) ?? null,
)
const isManagedServer = computed(
  () => currentProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER',
)
const currentFlow = computed<MusicAuthFlowView | null>(() => {
  const list = currentProvider.value?.authFlows ?? []
  return list.find((f) => f.id === selectedFlowId.value) ?? list[0] ?? null
})
const flowOptions = computed(() =>
  (currentProvider.value?.authFlows ?? []).map((f) => ({
    value: f.id,
    label: f.label,
  })),
)
const serverOptions = computed(() =>
  availableServers.value.map((s) => ({
    value: s.serverId,
    label: s.hostHint && s.hostHint !== s.displayName ? `${s.displayName} (${s.hostHint})` : s.displayName,
  })),
)

const isQrFlow = computed(() => currentFlow.value?.kind === 'QR')
const isSmsFlow = computed(() => currentFlow.value?.kind === 'SMS')
const needsServerSelection = computed(
  () => isManagedServer.value || Boolean(currentFlow.value?.requiresUpstreamServer),
)
const startFields = computed(() => {
  const fields = currentFlow.value?.fields ?? []
  if (isSmsFlow.value) {
    return fields.filter((f) => {
      const k = f.toLowerCase()
      return k !== 'captcha' && k !== 'code'
    })
  }
  return fields
})
const confirmFields = computed(() => {
  const fields = currentFlow.value?.fields ?? []
  if (isSmsFlow.value) {
    return fields.filter((f) => {
      const k = f.toLowerCase()
      return k === 'captcha' || k === 'code'
    })
  }
  return []
})

function boundServerLabel(sid?: string | null): string {
  if (!sid) return '—'
  const hit = availableServers.value.find((s) => s.serverId === sid)
  return hit ? hit.displayName : sid.slice(0, 8)
}

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
}

/** 清理登录会话态及全部敏感输入，防止凭据残留在内存中。 */
function clearSensitiveInputs() {
  for (const key of Object.keys(inputFields)) {
    delete inputFields[key]
  }
}

function clearFlowSession(clearInputs = true) {
  stopPolling()
  activeStart.value = null
  qrDataUrl.value = ''
  pollState.value = null
  riskToken.value = ''
  if (clearInputs) {
    clearSensitiveInputs()
  }
}

function broadcastAuthChange(providerId: string, action: 'bound' | 'unbound') {
  const payload = { kind: 'auth-change', providerId, action, at: Date.now() }
  try {
    if (typeof BroadcastChannel !== 'undefined') {
      const ch = new BroadcastChannel('halo-music-auth-change-v1')
      ch.postMessage(payload)
      ch.close()
    }
  } catch {
    // ignore restricted browser contexts
  }
  try {
    window.localStorage.setItem('halo_music_auth_change_v1', JSON.stringify(payload))
  } catch {
    // ignore storage errors
  }
}

function onSidebarKeydown(e: KeyboardEvent) {
  if (providers.value.length < 2) return
  if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return
  e.preventDefault()
  const idx = providers.value.findIndex((p) => p.id === selectedId.value)
  const step = e.key === 'ArrowDown' ? 1 : -1
  const next = providers.value[(idx + step + providers.value.length) % providers.value.length]
  if (next) selectedId.value = next.id
}

async function loadProviders() {
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = (data.items ?? [])
      .filter((p) => p.enabled && p.authFlows.length > 0)
      .sort((a, b) => a.order - b.order)
    const queryProvider = typeof route.query.provider === 'string' ? route.query.provider : ''
    if (queryProvider && providers.value.some((p) => p.id === queryProvider)) {
      selectedId.value = queryProvider
    } else if (!selectedId.value || !providers.value.some((p) => p.id === selectedId.value)) {
      selectedId.value = providers.value[0]?.id ?? ''
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载音源失败')
  } finally {
    loading.value = false
  }
}

async function loadAvailableServers(providerId: string) {
  if (!isManagedServer.value) {
    availableServers.value = []
    serverId.value = ''
    return
  }
  serversLoading.value = true
  try {
    const { data } = await musicUcApi.listUcAvailableServers({ p: providerId })
    availableServers.value = data.items ?? []
    const firstSrv = availableServers.value[0]
    if (
      firstSrv &&
      !availableServers.value.some((s) => s.serverId === serverId.value)
    ) {
      serverId.value = firstSrv.serverId
    } else if (!firstSrv) {
      serverId.value = ''
    }
  } catch {
    availableServers.value = []
    serverId.value = ''
  } finally {
    serversLoading.value = false
  }
}

async function loadStatus() {
  const p = selectedId.value
  if (!p) {
    status.value = null
    return
  }
  try {
    const { data } = await musicUcApi.getUcBindingStatus({ p })
    status.value = data
  } catch (e) {
    loadError.value = formatApiError(e, '读取绑定状态失败')
  }
}

async function refreshSelected() {
  const p = selectedId.value
  if (!p) return
  clearFlowSession(true)
  riskAckAccepted.value = false
  selectedFlowId.value = currentProvider.value?.authFlows[0]?.id ?? ''
  await Promise.all([loadAvailableServers(p), loadStatus()])
}

async function renderQr(start: MusicUcBindingStartView) {
  if (start.qrImageDataUrl) {
    qrDataUrl.value = start.qrImageDataUrl
    return
  }
  if (start.qrUrl) {
    try {
      qrDataUrl.value = await QRCode.toDataURL(start.qrUrl, {
        width: 220,
        margin: 1,
        errorCorrectionLevel: 'M',
      })
    } catch {
      qrDataUrl.value = ''
    }
  }
}

async function startBinding() {
  const p = currentProvider.value
  const flow = currentFlow.value
  if (!p || !flow) return
  if (needsServerSelection.value && !serverId.value.trim()) {
    Toast.error('请选择托管服务器')
    return
  }
  if (!riskAckAccepted.value) {
    Toast.error('请先勾选加密保存确认')
    return
  }
  const payloadInput: Record<string, string> = {}
  for (const f of startFields.value) {
    const val = (inputFields[f] ?? '').trim()
    if (!val) {
      Toast.error(`请填写${formatFieldLabel(f)}`)
      return
    }
    payloadInput[f] = val
  }

  busy.value = true
  loadError.value = ''
  try {
    const ackRes = await musicUcApi.issueUcRiskAck({
      ...MUSIC_WRITE_HEADER,
      p: p.id,
    })
    riskToken.value = ackRes.data.riskToken

    const { data } = await musicUcApi.startUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: p.id,
      musicUcBindingStartRequest: {
        flowId: flow.id,
        serverId: needsServerSelection.value ? serverId.value.trim() : undefined,
        input: Object.keys(payloadInput).length > 0 ? payloadInput : undefined,
      },
    })
    activeStart.value = data
    pollState.value = null

    if (data.immediateConfirmReady) {
      await confirmBinding()
      return
    }
    if (isQrFlow.value) {
      await renderQr(data)
      startQrPolling(p.id, data.opId)
      return
    }
    if (data.smsSent) {
      Toast.success('验证码已发送')
    }
  } catch (e) {
    riskToken.value = ''
    Toast.error(formatApiError(e, '发起绑定失败'))
  } finally {
    busy.value = false
  }
}

function startQrPolling(providerId: string, opId: string) {
  stopPolling()
  pollTimer = window.setInterval(async () => {
    try {
      const { data } = await musicUcApi.pollUcBinding({ p: providerId, opId })
      pollState.value = data
      if (data.state === 'CONFIRMED') {
        stopPolling()
        await confirmBinding()
      } else if (
        data.state === 'EXPIRED' ||
        data.state === 'REJECTED' ||
        data.state === 'CHANNEL_UNAVAILABLE'
      ) {
        stopPolling()
      }
    } catch {
      // 网络波动自动重试
    }
  }, 1800)
}

async function confirmBinding() {
  if (!currentProvider.value || !activeStart.value) return
  const payloadInput: Record<string, string> = {}
  for (const f of currentFlow.value?.fields ?? []) {
    const v = (inputFields[f] ?? '').trim()
    if (v) payloadInput[f] = v
  }
  busy.value = true
  try {
    await musicUcApi.confirmUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: currentProvider.value.id,
      musicUcBindingConfirmRequest: {
        opId: activeStart.value.opId,
        riskToken: riskToken.value || undefined,
        input: Object.keys(payloadInput).length > 0 ? payloadInput : undefined,
      },
    })
    const pid = currentProvider.value.id
    clearFlowSession(true)
    riskAckAccepted.value = false
    broadcastAuthChange(pid, 'bound')
    Toast.success('绑定成功')
    await loadProviders()
    await loadStatus()
  } catch (e) {
    Toast.error(formatApiError(e, '确认绑定失败'))
  } finally {
    busy.value = false
  }
}

async function cancelPending(opId?: string) {
  const pid = currentProvider.value?.id
  const targetOp = opId || activeStart.value?.opId || status.value?.activeReservation?.opId
  if (!pid || !targetOp) {
    clearFlowSession(true)
    return
  }
  busy.value = true
  try {
    await musicUcApi.cancelUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: pid,
      musicUcBindingCancelRequest: { opId: targetOp },
    })
    clearFlowSession(true)
    Toast.success('已取消绑定')
    await loadStatus()
  } catch (e) {
    Toast.error(formatApiError(e, '取消失败'))
  } finally {
    busy.value = false
  }
}

function unbindAccount() {
  const pid = currentProvider.value?.id
  const bindingId = status.value?.binding?.bindingId
  if (!pid || !bindingId) return
  Dialog.warning({
    title: '解绑个人账号',
    description: '解绑后将立即销毁加密凭据，并终止所有标签页的个人曲库播放。',
    confirmType: 'danger',
    confirmText: '确认解绑',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicUcApi.unbindUcAccount({
          ...MUSIC_WRITE_HEADER,
          p: pid,
          musicUcUnbindRequest: {
            expectedBindingId: bindingId,
            retainDevice: true,
          },
        })
        broadcastAuthChange(pid, 'unbound')
        Toast.success('已解绑账号')
        await loadProviders()
        await loadStatus()
      } catch (e) {
        Toast.error(formatApiError(e, '解绑失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

function resetDevice() {
  const pid = currentProvider.value?.id
  if (!pid) return
  Dialog.warning({
    title: '重置设备标识',
    description: '清除当前保留的独立设备指纹，下次绑定将重新生成。',
    confirmType: 'danger',
    confirmText: '确认重置',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicUcApi.resetUcDevice({
          ...MUSIC_WRITE_HEADER,
          p: pid,
        })
        Toast.success('设备标识已重置')
      } catch (e) {
        Toast.error(formatApiError(e, '重置失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

function openMusicPage() {
  window.open('/music', '_blank', 'noopener,noreferrer')
}

watch(selectedId, () => {
  void refreshSelected()
})

watch(selectedFlowId, () => {
  clearFlowSession(true)
})

onMounted(() => {
  void loadProviders()
})

onBeforeUnmount(() => {
  clearFlowSession(true)
})
</script>

<template>
  <VPageHeader title="网抑云">
    <template #icon>
      <RiMusic2Line />
    </template>
    <template #actions>
      <VButton @click="openMusicPage">
        <template #icon><RiExternalLinkLine /></template>
        打开音乐页
      </VButton>
    </template>
  </VPageHeader>

  <div class="music-scope music-page">
    <VAlert
      v-if="loadError"
      type="error"
      title="加载失败"
      :description="loadError"
      closable
      @close="loadError = ''"
    />

    <VLoading v-if="loading && providers.length === 0" />

    <VEmpty
      v-else-if="providers.length === 0"
      title="暂无可绑定音源"
      message="站点管理员尚未启用支持账号绑定的音源。"
    />

    <div v-else class="music-split">
      <aside class="music-sidebar" aria-label="音源列表" @keydown="onSidebarKeydown">
        <p class="music-sidebar-title">音乐音源</p>
        <VCard :body-class="['!p-1.5']">
          <VMenu>
            <VMenuItem
              v-for="p in providers"
              :id="p.id"
              :key="p.id"
              :active="p.id === selectedId"
              @select="(id) => (selectedId = id)"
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
                  :class="{ 'music-nav-dot--on': p.effective.bound }"
                  :title="p.effective.bound ? '已绑定' : '未绑定'"
                />
              </span>
            </VMenuItem>
          </VMenu>
        </VCard>
      </aside>

      <section v-if="currentProvider" class="music-main">
        <VCard :body-class="['!p-0']">
          <template #header>
            <div class="music-head-row">
              <div class="music-head-title">
                <span
                  class="music-glyph"
                  :style="{ backgroundColor: currentProvider.badge.color }"
                >
                  {{ currentProvider.badge.glyph }}
                </span>
                <span>{{ currentProvider.displayName }}</span>
                <VStatusDot
                  v-if="status?.bound"
                  state="success"
                  :text="formatBindingStatus(status.binding?.status)"
                />
                <VStatusDot v-else-if="status?.denied" state="error" text="已限制" />
                <VStatusDot v-else state="default" text="未绑定" />
              </div>
              <VSpace spacing="xs">
                <span class="music-head-title music-soft" style="font-weight: 400">
                  <RiLockLine aria-hidden="true" />
                  <InfoTip
                    text="登录凭据采用独立密钥加密保存，仅限您本人会话使用，绝不向游客或其他用户共享。"
                    label="凭据安全说明"
                  />
                </span>
                <VButton size="sm" :loading="busy" @click="loadStatus">
                  <template #icon><RiRefreshLine /></template>
                  刷新
                </VButton>
              </VSpace>
            </div>
          </template>

          <!-- 状态 A：已绑定 -->
          <template v-if="status?.bound && status.binding">
            <div class="music-body">
              <div class="music-preview-card">
                <VAvatar
                  :src="status.binding.profile?.avatarUrl || undefined"
                  :alt="status.binding.profile?.nickname || status.binding.accountId"
                  size="lg"
                  circle
                />
                <div class="music-preview-meta">
                  <span class="music-preview-title">
                    {{ status.binding.profile?.nickname || status.binding.accountId }}
                  </span>
                  <span class="music-soft music-mono">ID {{ status.binding.accountId }}</span>
                </div>
                <VTag v-if="currentProvider.effective.canWrite" theme="primary">可写曲库</VTag>
                <VTag v-else>只读</VTag>
              </div>
            </div>

            <VDescription>
              <VDescriptionItem label="状态">
                <span>{{ formatBindingStatus(status.binding.status) }}</span>
              </VDescriptionItem>
              <VDescriptionItem v-if="status.binding.serverId" label="托管服务器">
                <span>{{ boundServerLabel(status.binding.serverId) }}</span>
              </VDescriptionItem>
              <VDescriptionItem label="绑定时间">
                <span>{{ formatDateTime(status.binding.boundAt) }}</span>
              </VDescriptionItem>
              <VDescriptionItem label="上次刷新">
                <span>{{ formatDateTime(status.binding.refreshedAt) }}</span>
              </VDescriptionItem>
            </VDescription>

            <div class="music-footer music-footer--end">
              <VSpace>
                <VButton size="sm" :disabled="busy" @click="resetDevice">重置设备标识</VButton>
                <VButton size="sm" type="danger" :loading="busy" @click="unbindAccount">
                  解绑账号
                </VButton>
              </VSpace>
            </div>
          </template>

          <!-- 状态 B：被拉黑或无绑定资格 -->
          <VEmpty
            v-else-if="status?.denied"
            title="已被限制绑定此音源"
            message="如需恢复权限，请联系站点管理员。"
          />

          <VEmpty
            v-else-if="!currentProvider.effective.canBind"
            title="当前账号无此音源绑定权限"
            message="管理员未向当前角色开放该音源的个人绑定。"
          />

          <!-- 状态 C：托管 NAS 尚未注册任何可用服务器 -->
          <VEmpty
            v-else-if="needsServerSelection && !serversLoading && availableServers.length === 0"
            title="暂无可用托管服务器"
            message="请联系站点管理员在后台「音源管理」中先注册服务器。"
          />

          <!-- 状态 D：扫码/短信进行中 -->
          <div v-else-if="activeStart" class="music-body">
            <div v-if="isQrFlow" class="music-qr-panel">
              <div v-if="qrDataUrl" class="music-qr-frame">
                <img :src="qrDataUrl" alt="登录二维码" />
              </div>
              <VLoading v-else />
              <strong style="font-size: 0.9375rem">{{ formatPollState(pollState?.state) }}</strong>
              <span v-if="pollState?.nickname" class="music-muted">{{ pollState.nickname }}</span>
              <span v-if="pollState?.failureHint || pollState?.message" class="music-soft">
                {{ pollState?.failureHint || pollState?.message }}
              </span>
              <VSpace>
                <VButton
                  v-if="
                    pollState?.state === 'EXPIRED' ||
                    pollState?.state === 'REJECTED' ||
                    pollState?.state === 'CHANNEL_UNAVAILABLE'
                  "
                  size="sm"
                  type="secondary"
                  :loading="busy"
                  @click="startBinding"
                >
                  刷新二维码
                </VButton>
                <VButton size="sm" :disabled="busy" @click="cancelPending()">取消</VButton>
              </VSpace>
            </div>

            <FormKit
              v-else
              id="music-uc-confirm-form"
              type="form"
              :actions="false"
              :config="{ validationVisibility: 'submit' }"
              @submit="confirmBinding"
            >
              <FormKit
                v-for="field in confirmFields"
                :key="field"
                v-model="inputFields[field]"
                :type="isSensitiveField(field) ? 'password' : 'text'"
                :name="field"
                :label="formatFieldLabel(field)"
                validation="required"
                autocomplete="one-time-code"
              />
              <VSpace>
                <VButton
                  type="secondary"
                  size="sm"
                  :loading="busy"
                  @click="submitForm('music-uc-confirm-form')"
                >
                  确认绑定
                </VButton>
                <VButton size="sm" :disabled="busy" @click="cancelPending()">取消</VButton>
              </VSpace>
            </FormKit>
          </div>

          <!-- 状态 E：发起绑定表单（严格走 FormKit @submit 校验） -->
          <div v-else class="music-body">
            <VAlert
              v-if="status?.activeReservation"
              type="warning"
              title="存在未完成的绑号占位"
              :description="`过期时间 ${formatDateTime(status.activeReservation.slotDeadline)}`"
              :closable="false"
            >
              <template #actions>
                <VButton size="xs" @click="cancelPending(status.activeReservation.opId)">
                  释放占位
                </VButton>
              </template>
            </VAlert>

            <FormKit
              id="music-uc-bind-form"
              type="form"
              :actions="false"
              :config="{ validationVisibility: 'submit' }"
              @submit="startBinding"
            >
              <FormKit
                v-if="flowOptions.length > 1"
                v-model="selectedFlowId"
                type="select"
                name="flowId"
                label="登录方式"
                :options="flowOptions"
                validation="required"
              />
              <FormKit
                v-if="needsServerSelection"
                v-model="serverId"
                type="select"
                name="serverId"
                label="托管服务器"
                :options="serverOptions"
                validation="required"
                :disabled="serversLoading || busy"
              />
              <FormKit
                v-for="field in startFields"
                :key="field"
                v-model="inputFields[field]"
                :type="isSensitiveField(field) ? 'password' : 'text'"
                :name="field"
                :label="formatFieldLabel(field)"
                validation="required"
                autocomplete="off"
              />
              <FormKit
                v-model="riskAckAccepted"
                type="switch"
                name="riskAck"
                label="我已知晓登录凭据将加密保存于本站并仅限本人使用"
                validation="accepted"
                :validation-messages="{ accepted: '请先确认凭据加密保存说明' }"
              />
              <VSpace>
                <VButton
                  type="secondary"
                  size="sm"
                  :loading="busy"
                  @click="submitForm('music-uc-bind-form')"
                >
                  {{ isQrFlow ? '获取二维码' : isSmsFlow ? '发送验证码' : '验证并绑定' }}
                </VButton>
                <VButton size="sm" :disabled="busy" @click="resetDevice">重置设备标识</VButton>
              </VSpace>
            </FormKit>
          </div>
        </VCard>
      </section>
    </div>
  </div>
</template>
