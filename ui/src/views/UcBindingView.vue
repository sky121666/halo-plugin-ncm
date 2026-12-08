<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VEmpty,
  VLoading,
  VPageHeader,
  VSpace,
  VStatusDot,
  VTabbar,
  VTag,
} from '@halo-dev/components'
import QRCode from 'qrcode'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiMusic2Line from '~icons/ri/music-2-line'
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
} from '@/api'

const providers = ref<MusicProviderView[]>([])
const selectedId = ref('')
const status = ref<MusicUcBindingStatusView | null>(null)
const selectedFlowId = ref('')
const serverId = ref('')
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

const providerTabs = computed(() =>
  providers.value.map((p) => ({
    id: p.id,
    label: `${p.displayName}${p.effective.bound ? '（已绑定）' : ''}`,
  })),
)

const currentProvider = computed(
  () => providers.value.find((p) => p.id === selectedId.value) ?? null,
)
const currentFlow = computed<MusicAuthFlowView | null>(() => {
  const list = currentProvider.value?.authFlows ?? []
  return list.find((f) => f.id === selectedFlowId.value) ?? list[0] ?? null
})
const flowOptions = computed(() =>
  (currentProvider.value?.authFlows ?? []).map((f) => ({
    value: f.id,
    label: `${f.label} (${f.id}${f.multiReplicaStateless ? '' : ' · 实时通道'})`,
  })),
)
const needsServerId = computed(
  () =>
    currentProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER' ||
    Boolean(currentFlow.value?.requiresUpstreamServer),
)

function stopPolling() {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
}

function clearFlowSession() {
  stopPolling()
  activeStart.value = null
  qrDataUrl.value = ''
  pollState.value = null
  riskToken.value = ''
}

async function loadProviders() {
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = (data.items ?? [])
      .filter((p) => p.enabled && (p.effective.canBind || p.effective.bound))
      .sort((a, b) => a.order - b.order)
    if (!selectedId.value && providers.value.length > 0) {
      selectedId.value = providers.value[0]!.id
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载音源列表失败')
  } finally {
    loading.value = false
  }
}

async function loadStatus() {
  if (!selectedId.value) return
  clearFlowSession()
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await musicUcApi.getUcBindingStatus({ p: selectedId.value })
    status.value = data
    const flows = currentProvider.value?.authFlows ?? []
    selectedFlowId.value = flows[0]?.id ?? ''
    Object.keys(inputFields).forEach((k) => delete inputFields[k])
    riskAckAccepted.value = false
  } catch (e) {
    loadError.value = formatApiError(e, '读取绑定状态失败')
  } finally {
    loading.value = false
  }
}

watch(selectedId, () => {
  void loadStatus()
})

watch(selectedFlowId, () => {
  clearFlowSession()
  Object.keys(inputFields).forEach((k) => delete inputFields[k])
})

function selectProvider(id: string | number) {
  selectedId.value = String(id)
}

async function renderQr(start: MusicUcBindingStartView) {
  if (start.qrImageDataUrl) {
    qrDataUrl.value = start.qrImageDataUrl
    return
  }
  if (start.qrUrl) {
    // 严格在浏览器本地生成二维码 DataURL，绝不将登录链接发送到第三方 API
    qrDataUrl.value = await QRCode.toDataURL(start.qrUrl, { width: 220, margin: 1 })
  } else {
    qrDataUrl.value = ''
  }
}

async function startBinding() {
  if (!currentProvider.value || !currentFlow.value) return
  if (needsServerId.value && !serverId.value.trim()) {
    Toast.error('请填写管理员分配的服务器 ID (serverId)')
    return
  }
  if (needsServerId.value && !riskAckAccepted.value) {
    Toast.error('绑定托管 NAS 账号前请先勾选凭据安全确认')
    return
  }
  busy.value = true
  clearFlowSession()
  try {
    if (needsServerId.value) {
      const { data: ack } = await musicUcApi.issueUcRiskAck({
        ...MUSIC_WRITE_HEADER,
        p: currentProvider.value.id,
      })
      riskToken.value = ack.riskToken
    }
    const payloadInput: Record<string, string> = {}
    for (const k of currentFlow.value.fields ?? []) {
      if (inputFields[k]) payloadInput[k] = inputFields[k]!.trim()
    }
    const { data: res } = await musicUcApi.startUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: currentProvider.value.id,
      musicUcBindingStartRequest: {
        flowId: currentFlow.value.id,
        serverId: needsServerId.value ? serverId.value.trim() : undefined,
        input: payloadInput,
      },
    })
    activeStart.value = res
    Toast.info(res.message || '已发起绑定流程')
    await renderQr(res)

    if (currentFlow.value.kind === 'QR' && !res.immediateConfirmReady) {
      beginPolling(currentProvider.value.id, res.opId)
    }
  } catch (e) {
    Toast.error(formatApiError(e, '发起绑定失败'))
  } finally {
    busy.value = false
  }
}

function beginPolling(providerId: string, opId: string) {
  stopPolling()
  const tick = async () => {
    try {
      const { data: p } = await musicUcApi.pollUcBinding({ p: providerId, opId })
      pollState.value = p
      if (p.state === 'CONFIRMED') {
        stopPolling()
        await confirmBinding()
      } else if (
        p.state === 'EXPIRED' ||
        p.state === 'REJECTED' ||
        p.state === 'CHANNEL_UNAVAILABLE'
      ) {
        stopPolling()
      }
    } catch (e) {
      stopPolling()
      Toast.error(formatApiError(e, '轮询失败'))
    }
  }
  void tick()
  pollTimer = window.setInterval(() => void tick(), 2500)
}

async function confirmBinding() {
  if (!currentProvider.value || !activeStart.value) return
  busy.value = true
  try {
    const payloadInput: Record<string, string> = {}
    for (const k of currentFlow.value?.fields ?? []) {
      if (inputFields[k]) payloadInput[k] = inputFields[k]!.trim()
    }
    await musicUcApi.confirmUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: currentProvider.value.id,
      musicUcBindingConfirmRequest: {
        opId: activeStart.value.opId,
        riskToken: riskToken.value || undefined,
        input: payloadInput,
      },
    })
    clearFlowSession()
    Toast.success('账号绑定成功！凭据已采用独立密钥加密保存，仅您本人可使用。')
    await loadProviders()
    await loadStatus()
  } catch (e) {
    Toast.error(formatApiError(e, '确认绑定失败'))
  } finally {
    busy.value = false
  }
}

async function cancelActiveReservation() {
  const opId = activeStart.value?.opId || status.value?.activeReservation?.opId
  if (!currentProvider.value || !opId) return
  busy.value = true
  try {
    await musicUcApi.cancelUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: currentProvider.value.id,
      musicUcBindingCancelRequest: { opId },
    })
    clearFlowSession()
    Toast.info('已取消当前绑号会话并释放名额')
    await loadStatus()
  } catch (e) {
    Toast.error(formatApiError(e, '取消失败'))
  } finally {
    busy.value = false
  }
}

function unbindAccount() {
  const bindingId = status.value?.binding?.bindingId
  const p = currentProvider.value?.id
  if (!p || !bindingId) return
  Dialog.warning({
    title: '解绑音乐账号',
    description: '解绑后您的个人加密凭据将被立即销毁，已签发的媒体票据即刻失效。',
    confirmType: 'danger',
    confirmText: '确认解绑',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicUcApi.unbindUcAccount({
          ...MUSIC_WRITE_HEADER,
          p,
          musicUcUnbindRequest: {
            expectedBindingId: bindingId,
            retainDevice: true,
          },
        })
        Toast.success('已安全解绑')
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
  const p = currentProvider.value?.id
  if (!p) return
  Dialog.warning({
    title: '重置独立设备标识',
    description: '仅重置您本人在该音源下的保留设备标识，不会影响其他用户。',
    confirmText: '确认重置',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        await musicUcApi.resetUcDevice({
          ...MUSIC_WRITE_HEADER,
          p,
        })
        Toast.success('已重置设备标识')
      } catch (e) {
        Toast.error(formatApiError(e, '重置失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

function openMusicPage() {
  window.open(status.value?.bound ? '/music/library' : '/music', '_blank', 'noopener,noreferrer')
}

onMounted(() => {
  void loadProviders()
})

onBeforeUnmount(() => {
  stopPolling()
})
</script>

<template>
  <VPageHeader title="我的音乐账号">
    <template #icon>
      <RiMusic2Line />
    </template>
    <template #actions>
      <VButton @click="openMusicPage">
        <template #icon><RiExternalLinkLine /></template>
        {{ status?.bound ? '打开个人曲库' : '打开音乐页' }}
      </VButton>
    </template>
  </VPageHeader>

  <div class="music-uc-content">
    <VAlert
      type="info"
      title="独立加密隔离"
      description="每个音源凭据独立加密存储、仅本人可见可用；游客及其他用户永远不会借用您的登录态。"
      :closable="false"
    />

    <VAlert v-if="loadError" type="error" :title="loadError" :closable="false">
      <template #actions>
        <VButton size="sm" @click="selectedId ? loadStatus() : loadProviders()">重试</VButton>
      </template>
    </VAlert>

    <VLoading v-if="loading && providers.length === 0" />

    <VCard v-else-if="providers.length === 0">
      <VEmpty
        title="暂无可绑定的音源"
        message="当前没有对您开放个人绑定的音源（默认仅管理员可绑定，可在后台「多音源音乐 → 音源与账号池」调整策略）。"
      />
    </VCard>

    <template v-else>
      <VTabbar
        :active-id="selectedId"
        :items="providerTabs"
        type="pills"
        class="music-uc-tabs"
        @update:active-id="selectProvider"
      />

      <VCard v-if="currentProvider && status">
        <template #header>
          <div class="music-card-header">
            <h3 class="music-card-title">{{ currentProvider.displayName }} · 绑定状态</h3>
            <VStatusDot
              v-if="status.bound && status.binding"
              :state="status.binding.status === 'ACTIVE' ? 'success' : 'warning'"
              :text="status.binding.status"
            />
            <VTag v-else-if="status.denied" theme="default">已限制</VTag>
            <VTag v-else theme="default">未绑定</VTag>
          </div>
        </template>

        <VAlert
          v-if="status.denied"
          type="error"
          title="绑定权限已受限"
          description="管理员已限制您在此音源上的绑定权限，如需恢复请联系站点管理员。"
          :closable="false"
        />

        <div v-else-if="status.bound && status.binding" class="music-bound-row">
          <div>
            <strong>{{ status.binding.profile?.nickname || status.binding.accountId }}</strong>
            <div class="music-muted">
              账号 ID: {{ status.binding.accountId }} · Binding: {{ status.binding.bindingId }}
              <span v-if="status.binding.serverId"> · Server: {{ status.binding.serverId }}</span>
            </div>
          </div>
          <VSpace>
            <VButton :disabled="busy" @click="resetDevice">重置设备标识</VButton>
            <VButton type="danger" :disabled="busy" @click="unbindAccount">解绑账号</VButton>
          </VSpace>
        </div>

        <VSpace v-else-if="currentProvider.effective.canBind" direction="column" align="stretch">
          <VAlert
            v-if="status.activeReservation && !activeStart"
            type="warning"
            :title="`存在进行中的绑号占位（通道 ${status.activeReservation.flowId}）`"
            description="可先取消占位释放名额后再重新发起。"
            :closable="false"
          >
            <template #actions>
              <VButton size="sm" :disabled="busy" @click="cancelActiveReservation">取消占位</VButton>
            </template>
          </VAlert>

          <FormKit type="form" :actions="false" @submit="startBinding">
            <div class="music-form-grid">
              <FormKit
                v-model="selectedFlowId"
                type="select"
                name="flowId"
                label="登录通道"
                :options="flowOptions"
              />
              <FormKit
                v-if="needsServerId"
                v-model="serverId"
                type="text"
                name="serverId"
                label="托管服务器 ID (serverId)"
                placeholder="填写管理员注册的 UUIDv4 serverId"
              />
              <FormKit
                v-for="field in currentFlow?.fields ?? []"
                :key="field"
                v-model="inputFields[field]"
                :type="
                  field.toLowerCase().includes('pass') || field.toLowerCase().includes('key')
                    ? 'password'
                    : 'text'
                "
                :name="field"
                :label="field"
                :placeholder="`输入 ${field}`"
              />
            </div>

            <FormKit
              v-if="needsServerId"
              v-model="riskAckAccepted"
              type="checkbox"
              name="riskAck"
              label="我已知晓并确认该托管服务器的凭据加密保存提示，凭据仅用于本人访问。"
            />

            <VSpace>
              <VButton
                type="secondary"
                :loading="busy"
                :disabled="!currentFlow"
                @click="startBinding"
              >
                {{
                  currentFlow?.kind === 'QR'
                    ? '获取二维码'
                    : currentFlow?.kind === 'SMS'
                      ? '发送验证码'
                      : '开始验证'
                }}
              </VButton>
              <VButton
                v-if="activeStart && (activeStart.immediateConfirmReady || currentFlow?.kind !== 'QR')"
                type="primary"
                :loading="busy"
                @click="confirmBinding"
              >
                提交确认绑定
              </VButton>
              <VButton v-if="activeStart" :disabled="busy" @click="cancelActiveReservation">
                取消本次会话
              </VButton>
            </VSpace>
          </FormKit>

          <div v-if="qrDataUrl" class="music-qr-box">
            <img :src="qrDataUrl" alt="登录二维码" class="music-qr-img" />
            <div class="music-muted">
              状态：<strong>{{ pollState?.state || 'WAITING' }}</strong>
              <span v-if="pollState?.nickname">（{{ pollState.nickname }}）</span>
            </div>
            <div v-if="pollState?.message" class="music-muted">{{ pollState.message }}</div>
          </div>

          <VAlert
            v-if="pollState?.switchChannelSuggested"
            type="warning"
            title="当前通道暂不可用"
            :description="
              pollState.failureHint ||
              '请手动改选上方其他登录通道并重新获取二维码（系统不会自动跨非等价身份切换）。'
            "
            :closable="false"
          />
        </VSpace>
      </VCard>
    </template>
  </div>
</template>

<style scoped>
.music-uc-content {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 1rem;
  margin: 1rem;
}

.music-uc-tabs {
  justify-self: start;
  max-width: 100%;
}

.music-card-header,
.music-bound-row {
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

.music-muted {
  margin-top: 0.2rem;
  font-size: 0.78rem;
  opacity: 0.7;
}

.music-form-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 0.75rem 1rem;
  margin-bottom: 0.75rem;
}

.music-qr-box {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 0.4rem;
  padding: 1rem;
  border: 1px dashed var(--color-border, #d1d5db);
  border-radius: 0.5rem;
  max-width: 260px;
}

.music-qr-img {
  width: 200px;
  height: 200px;
}
</style>
