<script setup lang="ts">
import './consoleLayout.css'
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VLoading,
  VPageHeader,
  VSpace,
  VStatusDot,
} from '@halo-dev/components'
import QRCode from 'qrcode'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiLockLine from '~icons/ri/lock-line'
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
import { formatBindingStatus, formatFieldLabel, formatPollState } from './musicLabels'

const route = useRoute()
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
    label: f.label,
  })),
)

function badgeStyle(provider: MusicProviderView) {
  return { '--music-badge-color': provider.badge?.color || '#4b5563' }
}

function badgeGlyph(provider: MusicProviderView): string {
  return provider.badge?.glyph || provider.displayName.slice(0, 1)
}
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
      const requested = typeof route.query.provider === 'string' ? route.query.provider : ''
      const matched = requested ? providers.value.find((p) => p.id === requested) : undefined
      selectedId.value = (matched ?? providers.value[0]!).id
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
    broadcastAuthChange(currentProvider.value.id, 'bound')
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
        broadcastAuthChange(p, 'unbound')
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
  <VPageHeader title="网抑云">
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

  <div class="music-scope music-page-container">
    <VAlert v-if="loadError" type="error" :title="loadError" :closable="false">
      <template #actions>
        <VButton size="sm" @click="selectedId ? loadStatus() : loadProviders()">重试</VButton>
      </template>
    </VAlert>

    <VLoading v-if="loading && providers.length === 0" />

    <VCard v-else-if="providers.length === 0" :body-class="['!p-0']">
      <div class="music-empty-compact">
        <RiMusic2Line class="music-empty-compact__icon" aria-hidden="true" />
        <p class="music-empty-compact__title">暂无开放绑定的音源</p>
      </div>
    </VCard>

    <div v-else class="music-workspace">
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
                :class="item.effective.bound ? 'music-rail-dot--on' : 'music-rail-dot--off'"
                :title="item.effective.bound ? '已绑定' : '未绑定'"
                :aria-label="item.effective.bound ? '已绑定' : '未绑定'"
              />
            </button>
          </div>
        </VCard>
      </aside>

      <div class="music-stack">
        <VCard v-if="currentProvider && status" :body-class="['!p-0']">
          <template #header>
            <div class="music-card-header">
              <div class="music-card-header-main">
                <span class="music-badge" :style="badgeStyle(currentProvider)" aria-hidden="true">
                  {{ badgeGlyph(currentProvider) }}
                </span>
                <h3 class="music-card-title">{{ currentProvider.displayName }}</h3>
                <VStatusDot
                  v-if="status.bound && status.binding"
                  :state="status.binding.status === 'ACTIVE' ? 'success' : 'warning'"
                  :text="formatBindingStatus(status.binding.status)"
                />
                <VStatusDot v-else-if="status.denied" state="error" text="已限制" />
                <VStatusDot v-else state="default" text="未绑定" />
              </div>
              <span class="music-card-meta" style="display: inline-flex; align-items: center; gap: 0.25rem">
                <RiLockLine aria-hidden="true" />
                独立加密 · 仅本人可用
              </span>
            </div>
          </template>

          <div class="music-card-pad">
            <VAlert
              v-if="status.denied"
              type="error"
              title="绑定权限已受限"
              description="管理员已限制当前账号在此音源的绑定权限。"
              :closable="false"
            />

            <div v-else-if="status.bound && status.binding" class="music-bound-row">
              <div>
                <strong style="font-size: 0.9375rem; color: #111827">
                  {{ status.binding.profile?.nickname || status.binding.accountId }}
                </strong>
                <div class="music-muted music-num">
                  账号 {{ status.binding.accountId }}
                  <span v-if="status.binding.serverId">
                    · 服务器 {{ status.binding.serverId.slice(0, 8) }}
                  </span>
                </div>
              </div>
              <VSpace spacing="xs">
                <VButton size="sm" :disabled="busy" @click="resetDevice">重置设备</VButton>
                <VButton size="sm" type="danger" :disabled="busy" @click="unbindAccount">
                  解绑
                </VButton>
              </VSpace>
            </div>

            <div v-else-if="currentProvider.effective.canBind" class="music-form-clean">
              <VAlert
                v-if="status.activeReservation && !activeStart"
                type="warning"
                :title="`存在未完成的绑号会话（${status.activeReservation.flowId}）`"
                description="请先取消占位释放名额后再重新发起。"
                :closable="false"
                style="margin-bottom: 1rem"
              >
                <template #actions>
                  <VButton size="sm" :disabled="busy" @click="cancelActiveReservation">
                    取消占位
                  </VButton>
                </template>
              </VAlert>

              <FormKit type="form" :actions="false" @submit="startBinding">
                <div class="music-form-grid music-form-grid--2">
                  <FormKit
                    v-model="selectedFlowId"
                    type="select"
                    name="flowId"
                    label="登录方式"
                    :options="flowOptions"
                  />
                  <FormKit
                    v-if="needsServerId"
                    v-model="serverId"
                    type="text"
                    name="serverId"
                    label="托管服务器 ID"
                    placeholder="填写管理员提供的服务器 UUID"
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
                    :label="formatFieldLabel(field)"
                    :placeholder="`请输入${formatFieldLabel(field)}`"
                  />
                </div>

                <div v-if="needsServerId" style="margin-top: 1rem">
                  <FormKit
                    v-model="riskAckAccepted"
                    type="checkbox"
                    name="riskAck"
                    label="我确认该服务器的登录凭据将加密保存，且仅用于本人访问。"
                  />
                </div>

                <div style="margin-top: 1rem">
                  <VSpace spacing="xs">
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
                      v-if="
                        activeStart &&
                        (activeStart.immediateConfirmReady || currentFlow?.kind !== 'QR')
                      "
                      type="primary"
                      :loading="busy"
                      @click="confirmBinding"
                    >
                      确认绑定
                    </VButton>
                    <VButton v-if="activeStart" :disabled="busy" @click="cancelActiveReservation">
                      取消
                    </VButton>
                  </VSpace>
                </div>
              </FormKit>

              <div v-if="qrDataUrl" class="music-qr-panel">
                <img :src="qrDataUrl" alt="登录二维码" class="music-qr-img" />
                <div class="music-muted">
                  <strong style="color: #111827">{{ formatPollState(pollState?.state) }}</strong>
                  <span v-if="pollState?.nickname">（{{ pollState.nickname }}）</span>
                </div>
                <div v-if="pollState?.message" class="music-muted">{{ pollState.message }}</div>
              </div>

              <VAlert
                v-if="pollState?.switchChannelSuggested"
                type="warning"
                title="当前通道暂不可用"
                :description="pollState.failureHint || '请改选上方其他登录方式后重试。'"
                :closable="false"
                style="margin-top: 1rem"
              />
            </div>

            <div v-else class="music-empty-compact">
              <RiLockLine class="music-empty-compact__icon" aria-hidden="true" />
              <p class="music-empty-compact__title">当前账号无此音源绑定权限</p>
            </div>
          </div>
        </VCard>
      </div>
    </div>
  </div>
</template>
