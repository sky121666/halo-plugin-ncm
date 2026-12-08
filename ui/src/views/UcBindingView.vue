<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import QRCode from 'qrcode'
import {
  musicApi,
  type AuthFlowDescriptor,
  type ProviderDescriptor,
  type UcBindingPollResult,
  type UcBindingStartResult,
  type UcBindingStatus,
} from '@/api/musicClient'
import './music.css'

const providers = ref<ProviderDescriptor[]>([])
const selectedId = ref('')
const status = ref<UcBindingStatus | null>(null)
const selectedFlowId = ref('')
const serverId = ref('')
const inputFields = reactive<Record<string, string>>({})
const riskAckAccepted = ref(false)
const riskToken = ref('')

const activeStart = ref<UcBindingStartResult | null>(null)
const qrDataUrl = ref('')
const pollState = ref<UcBindingPollResult | null>(null)
const busy = ref(false)
const notice = ref('')
const error = ref('')
let pollTimer: number | null = null

const currentProvider = computed(() => providers.value.find(p => p.id === selectedId.value) ?? null)
const currentFlow = computed<AuthFlowDescriptor | null>(() => {
  const list = currentProvider.value?.authFlows ?? []
  return list.find(f => f.id === selectedFlowId.value) ?? list[0] ?? null
})
const needsServerId = computed(
  () => currentProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER' || Boolean(currentFlow.value?.requiresUpstreamServer),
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
  error.value = ''
  try {
    const all = await musicApi.listProviders()
    providers.value = all
      .filter(p => p.enabled && (p.effective.canBind || p.effective.bound))
      .sort((a, b) => a.order - b.order)
    if (!selectedId.value && providers.value.length > 0) {
      selectedId.value = providers.value[0]!.id
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : '加载音源列表失败'
  }
}

async function loadStatus() {
  if (!selectedId.value) return
  clearFlowSession()
  error.value = ''
  notice.value = ''
  try {
    status.value = await musicApi.ucBindingStatus(selectedId.value)
    const flows = currentProvider.value?.authFlows ?? []
    selectedFlowId.value = flows[0]?.id ?? ''
    Object.keys(inputFields).forEach(k => delete inputFields[k])
    riskAckAccepted.value = false
  } catch (e) {
    error.value = e instanceof Error ? e.message : '读取绑定状态失败'
  }
}

watch(selectedId, () => {
  void loadStatus()
})

watch(selectedFlowId, () => {
  clearFlowSession()
  Object.keys(inputFields).forEach(k => delete inputFields[k])
})

async function renderQr(start: UcBindingStartResult) {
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
    error.value = '请填写管理员分配的服务器 ID (serverId)'
    return
  }
  if (needsServerId.value && !riskAckAccepted.value) {
    error.value = '绑定托管 NAS 账号前请先勾选凭据安全确认'
    return
  }
  busy.value = true
  error.value = ''
  notice.value = ''
  clearFlowSession()
  try {
    if (needsServerId.value) {
      const ack = await musicApi.ucRiskAck(currentProvider.value.id)
      riskToken.value = ack.riskToken
    }
    const payloadInput: Record<string, string> = {}
    for (const k of currentFlow.value.fields ?? []) {
      if (inputFields[k]) payloadInput[k] = inputFields[k]!.trim()
    }
    const res = await musicApi.ucStartBinding(currentProvider.value.id, {
      flowId: currentFlow.value.id,
      serverId: needsServerId.value ? serverId.value.trim() : null,
      input: payloadInput,
    })
    activeStart.value = res
    notice.value = res.message || '已发起绑定流程'
    await renderQr(res)

    if (currentFlow.value.kind === 'QR' && !res.immediateConfirmReady) {
      beginPolling(currentProvider.value.id, res.opId)
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : '发起绑定失败'
  } finally {
    busy.value = false
  }
}

function beginPolling(providerId: string, opId: string) {
  stopPolling()
  const tick = async () => {
    try {
      const p = await musicApi.ucPollBinding(providerId, opId)
      pollState.value = p
      if (p.state === 'CONFIRMED') {
        stopPolling()
        await confirmBinding()
      } else if (p.state === 'EXPIRED' || p.state === 'REJECTED' || p.state === 'CHANNEL_UNAVAILABLE') {
        stopPolling()
      }
    } catch (e) {
      stopPolling()
      error.value = e instanceof Error ? e.message : '轮询失败'
    }
  }
  void tick()
  pollTimer = window.setInterval(() => void tick(), 2500)
}

async function confirmBinding() {
  if (!currentProvider.value || !activeStart.value) return
  busy.value = true
  error.value = ''
  try {
    const payloadInput: Record<string, string> = {}
    for (const k of currentFlow.value?.fields ?? []) {
      if (inputFields[k]) payloadInput[k] = inputFields[k]!.trim()
    }
    await musicApi.ucConfirmBinding(currentProvider.value.id, {
      opId: activeStart.value.opId,
      riskToken: riskToken.value || undefined,
      input: payloadInput,
    })
    clearFlowSession()
    notice.value = '账号绑定成功！凭据已采用独立密钥加密保存，仅您本人可使用。'
    await loadProviders()
    await loadStatus()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '确认绑定失败'
  } finally {
    busy.value = false
  }
}

async function cancelActiveReservation() {
  const opId = activeStart.value?.opId || status.value?.activeReservation?.opId
  if (!currentProvider.value || !opId) return
  busy.value = true
  error.value = ''
  try {
    await musicApi.ucCancelBinding(currentProvider.value.id, opId)
    clearFlowSession()
    notice.value = '已取消当前绑号会话并释放名额'
    await loadStatus()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '取消失败'
  } finally {
    busy.value = false
  }
}

async function unbindAccount() {
  const bindingId = status.value?.binding?.bindingId
  if (!currentProvider.value || !bindingId) return
  if (!window.confirm('确定解绑当前账号？解绑后您的个人凭据将被立即销毁且媒体票据即刻失效。')) return
  busy.value = true
  error.value = ''
  try {
    await musicApi.ucUnbind(currentProvider.value.id, bindingId, true)
    notice.value = '已安全解绑'
    await loadProviders()
    await loadStatus()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '解绑失败'
  } finally {
    busy.value = false
  }
}

async function resetDevice() {
  if (!currentProvider.value) return
  if (!window.confirm('重置该音源的个人独立设备标识（不会影响其他用户）？')) return
  busy.value = true
  error.value = ''
  try {
    await musicApi.ucResetDevice(currentProvider.value.id)
    notice.value = '已重置设备标识'
  } catch (e) {
    error.value = e instanceof Error ? e.message : '重置失败'
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  void loadProviders()
})

onBeforeUnmount(() => {
  stopPolling()
})
</script>

<template>
  <div class="hm-page">
    <div class="hm-row" style="justify-content: space-between">
      <div>
        <h2 style="margin: 0; font-size: 18px">我的音乐账号绑定</h2>
        <p class="hm-muted" style="margin: 4px 0 0">
          每个音源凭据独立加密存储、仅本人可见可用；游客及其他用户永远不会借用您的登录态。
        </p>
      </div>
      <a class="hm-btn" href="/music" target="_blank" rel="noopener">打开音乐页</a>
    </div>

    <div v-if="error" class="hm-alert hm-alert-err">{{ error }}</div>
    <div v-if="notice" class="hm-alert hm-alert-ok">{{ notice }}</div>

    <div v-if="providers.length === 0" class="hm-card">
      <div class="hm-muted">当前没有对您开放个人绑定的音源（默认仅管理员可绑定，可在后台「多音源音乐 → 音源管理」调整策略）。</div>
    </div>

    <template v-else>
      <div class="hm-provider-strip">
        <button
          v-for="p in providers"
          :key="p.id"
          type="button"
          class="hm-pill"
          :class="{ 'is-active': p.id === selectedId }"
          @click="selectedId = p.id"
        >
          <span class="hm-badge" :style="{ background: p.badge.color }">{{ p.badge.glyph }}</span>
          <span>{{ p.displayName }}</span>
          <span v-if="p.effective.bound" class="hm-tag hm-tag-ok">已绑定</span>
        </button>
      </div>

      <div v-if="currentProvider && status" class="hm-card">
        <h3 class="hm-card-title">{{ currentProvider.displayName }} · 绑定状态</h3>

        <div v-if="status.denied" class="hm-alert hm-alert-err">
          管理员已限制您在此音源上的绑定权限，如需恢复请联系站点管理员。
        </div>

        <div v-else-if="status.bound && status.binding" class="hm-row" style="justify-content: space-between">
          <div>
            <div>
              <strong>{{ status.binding.profile?.nickname || status.binding.accountId }}</strong>
              <span class="hm-tag" style="margin-left: 8px">{{ status.binding.status }}</span>
            </div>
            <div class="hm-muted">
              账号 ID: {{ status.binding.accountId }} · Binding: {{ status.binding.bindingId }}
              <span v-if="status.binding.serverId"> · Server: {{ status.binding.serverId }}</span>
            </div>
          </div>
          <div class="hm-row">
            <button type="button" class="hm-btn" :disabled="busy" @click="resetDevice">重置设备标识</button>
            <button type="button" class="hm-btn hm-btn-danger" :disabled="busy" @click="unbindAccount">解绑账号</button>
          </div>
        </div>

        <template v-else-if="currentProvider.effective.canBind">
          <div v-if="status.activeReservation && !activeStart" class="hm-alert hm-alert-warn hm-row" style="justify-content: space-between">
            <span>存在进行中的绑号占位（通道 {{ status.activeReservation.flowId }}），可取消后重新发起。</span>
            <button type="button" class="hm-btn" :disabled="busy" @click="cancelActiveReservation">取消占位</button>
          </div>

          <div class="hm-grid">
            <label class="hm-field">
              <span>登录通道</span>
              <select v-model="selectedFlowId">
                <option v-for="f in currentProvider.authFlows" :key="f.id" :value="f.id">
                  {{ f.label }} ({{ f.id }}{{ f.multiReplicaStateless ? '' : ' · 实时通道' }})
                </option>
              </select>
            </label>

            <label v-if="needsServerId" class="hm-field">
              <span>托管服务器 ID (serverId)</span>
              <input v-model="serverId" type="text" placeholder="填写管理员注册的 UUIDv4 serverId" />
            </label>

            <label v-for="field in currentFlow?.fields ?? []" :key="field" class="hm-field">
              <span>{{ field }}</span>
              <input
                v-model="inputFields[field]"
                :type="field.toLowerCase().includes('pass') || field.toLowerCase().includes('key') ? 'password' : 'text'"
                :placeholder="`输入 ${field}`"
              />
            </label>
          </div>

          <label v-if="needsServerId" class="hm-row" style="font-size: 13px">
            <input v-model="riskAckAccepted" type="checkbox" />
            <span>我已知晓并确认该托管服务器的凭据加密保存提示，凭据仅用于本人访问。</span>
          </label>

          <div class="hm-row">
            <button type="button" class="hm-btn hm-btn-primary" :disabled="busy || !currentFlow" @click="startBinding">
              {{ currentFlow?.kind === 'QR' ? '获取二维码' : (currentFlow?.kind === 'SMS' ? '发送验证码' : '开始验证') }}
            </button>
            <button
              v-if="activeStart && (activeStart.immediateConfirmReady || currentFlow?.kind !== 'QR')"
              type="button"
              class="hm-btn hm-btn-primary"
              :disabled="busy"
              @click="confirmBinding"
            >
              提交确认绑定
            </button>
            <button v-if="activeStart" type="button" class="hm-btn" :disabled="busy" @click="cancelActiveReservation">
              取消本次会话
            </button>
          </div>

          <div v-if="qrDataUrl" class="hm-qr-box">
            <img :src="qrDataUrl" alt="登录二维码" />
            <div class="hm-muted">
              状态：<strong>{{ pollState?.state || 'WAITING' }}</strong>
              <span v-if="pollState?.nickname">（{{ pollState.nickname }}）</span>
            </div>
            <div v-if="pollState?.message" class="hm-muted">{{ pollState.message }}</div>
          </div>

          <div v-if="pollState?.switchChannelSuggested" class="hm-alert hm-alert-warn">
            {{ pollState.failureHint || '当前通道暂不可用，请手动改选上方其他登录通道并重新获取二维码（系统不会自动跨非等价身份切换）。' }}
          </div>
        </template>
      </div>
    </template>
  </div>
</template>
