<script setup lang="ts">
import { submitForm } from '@formkit/vue'
import { Toast, VButton, VEmpty, VLoading, VModal, VSpace } from '@halo-dev/components'
import QRCode from 'qrcode'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicUcApi,
  type MusicAuthFlowView,
  type MusicProviderView,
  type MusicUcBindingPollView,
  type MusicUcBindingStartView,
  type MusicUcNasServerView,
} from '@/api'
import { isAxiosError } from '@/api/httpError'
import { formatFieldLabel, formatPollState, isSensitiveField } from '../musicLabels'

const props = defineProps<{
  provider: MusicProviderView | null
  initialFlowId?: string | null
  expectedBindingId?: string
}>()

const emit = defineEmits<{
  close: []
  bound: [providerId: string]
}>()

const selectedFlowId = ref('')
const serverId = ref('')
const servers = ref<MusicUcNasServerView[]>([])
const serversLoading = ref(false)
const serverLoadFailed = ref(false)
const serverRetry = ref(0)
const inputFields = reactive<Record<string, string>>({})
const riskAck = ref(false)
const riskToken = ref('')

const activeStart = ref<(MusicUcBindingStartView & { providerId: string }) | null>(null)
const qrDataUrl = ref('')
const pollState = ref<MusicUcBindingPollView | null>(null)
const busy = ref(false)
let pollTimer: number | null = null
let qrExpiryTimer: number | null = null
let pollController: AbortController | null = null
let sessionVersion = 0
let confirmingSession: number | null = null

const isManaged = computed(() => props.provider?.serverModel === 'ADMIN_MANAGED_SERVER')
const currentFlow = computed<MusicAuthFlowView | null>(() => {
  const list = props.provider?.authFlows ?? []
  return list.find((f) => f.id === selectedFlowId.value) ?? list[0] ?? null
})
const flowOptions = computed(() =>
  (props.provider?.authFlows ?? []).map((f) => ({ value: f.id, label: f.label })),
)
const serverOptions = computed(() =>
  servers.value.map((s) => ({
    value: s.serverId,
    label: s.hostHint && s.hostHint !== s.displayName ? `${s.displayName} (${s.hostHint})` : s.displayName,
  })),
)

const isQr = computed(() => currentFlow.value?.kind === 'QR')
const qrEnded = computed(() => ['EXPIRED', 'REJECTED', 'CHANNEL_UNAVAILABLE'].includes(pollState.value?.state ?? ''))
const isSms = computed(() => currentFlow.value?.kind === 'SMS')
const isCookie = computed(() => currentFlow.value?.kind === 'COOKIE')
const updatingCookie = computed(() => isCookie.value && Boolean(props.expectedBindingId))
const needsServer = computed(
  () => isManaged.value || Boolean(currentFlow.value?.requiresUpstreamServer),
)

const startFields = computed(() => {
  const fields = currentFlow.value?.fields ?? []
  return isSms.value
    ? fields.filter((f) => !['captcha', 'code'].includes(f.toLowerCase()))
    : fields
})

const confirmFields = computed(() => {
  const fields = currentFlow.value?.fields ?? []
  return isSms.value
    ? fields.filter((f) => ['captcha', 'code'].includes(f.toLowerCase()))
    : []
})

function stopPolling() {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
  if (qrExpiryTimer !== null) {
    window.clearTimeout(qrExpiryTimer)
    qrExpiryTimer = null
  }
  pollController?.abort()
  pollController = null
}

function clearSensitiveInputs() {
  for (const k of Object.keys(inputFields)) delete inputFields[k]
}

function clearCredentialInputsOnly() {
  for (const k of Object.keys(inputFields)) {
    if (isSensitiveField(k) || ['captcha', 'code'].includes(k.toLowerCase())) {
      delete inputFields[k]
    }
  }
}

function resetSession() {
  sessionVersion++
  busy.value = false
  stopPolling()
  activeStart.value = null
  qrDataUrl.value = ''
  pollState.value = null
  riskToken.value = ''
  clearSensitiveInputs()
  for (const f of currentFlow.value?.fields ?? []) {
    if (f.toLowerCase() === 'countrycode') inputFields[f] = '86'
  }
}

function abandonSession() {
  // The provider prop may already point at the next source. Cancel only the original operation.
  const start = activeStart.value
  if (start && !qrEnded.value) void cancelBindingOp(start.providerId, start.opId)
  resetSession()
}

async function loadServers(pid: string, isCurrent: () => boolean) {
  try {
    const { data } = await musicUcApi.listUcAvailableServers({ p: pid }, { timeout: 10000 })
    if (!isCurrent()) return
    servers.value = data.items ?? []
    serverId.value = servers.value[0]?.serverId ?? ''
  } catch {
    if (isCurrent()) serverLoadFailed.value = true
  } finally {
    if (isCurrent()) serversLoading.value = false
  }
}

async function renderQr(start: MusicUcBindingStartView) {
  if (start.qrImageDataUrl) return start.qrImageDataUrl
  if (start.qrUrl) {
    try {
      return await QRCode.toDataURL(start.qrUrl, {
        width: 220,
        margin: 1,
        errorCorrectionLevel: 'M',
      })
    } catch {
      return ''
    }
  }
  return ''
}

async function cancelBindingOp(pid: string, opId: string) {
  await musicUcApi.cancelUcBinding({
    ...MUSIC_WRITE_HEADER,
    p: pid,
    musicUcBindingCancelRequest: { opId },
  }).catch(() => undefined)
}

// 只把登录所需字段交给本站。其余浏览器 Cookie 不参与绑定。
function cookieForImport(raw: string) {
  if (raw.length > 8192 || /[^\x20-\x7e]/.test(raw)) return
  const fields = new Map<string, string>()
  for (const pair of raw.trim().replace(/^cookie:\s*/i, '').split(';')) {
    const [name, ...rest] = pair.trim().split('=')
    const key = name?.trim()
    if (key !== 'MUSIC_U' && key !== '__csrf') continue
    const value = rest.join('=').trim()
    if (!value || value.length > 4096 || /[\s",\\]/.test(value) || fields.has(key)) return
    fields.set(key, value)
  }
  if (!fields.has('MUSIC_U')) return
  return [...fields].map(([key, value]) => `${key}=${value}`).join('; ')
}

function rejectMultilineCookie(event: ClipboardEvent) {
  // 密码框会自动删除换行符，需在粘贴时拦截，避免拼接多行请求头。
  if (isCookie.value && /[\r\n]/.test(event.clipboardData?.getData('text/plain') ?? '')) {
    event.preventDefault()
    inputFields.cookie = ''
    Toast.error('请仅粘贴单行 Cookie')
  }
}

function offerCookieOnQrLimit(error: unknown) {
  if (
    !isQr.value ||
    !isAxiosError(error) ||
    error.response?.status !== 429 ||
    !props.provider?.authFlows.some((flow) => flow.kind === 'COOKIE')
  ) return false
  abandonSession()
  Toast.error('扫码请求过于频繁，请稍后重试，或选择「导入 Cookie」')
  return true
}

function cookieError(error: unknown) {
  // 不展示可能包含登录凭据的上游错误原文。
  const response = isAxiosError(error) ? error.response : undefined
  if (response?.status === 409 && updatingCookie.value) {
    return '请确认 Cookie 属于当前账号，刷新连接状态后再试'
  }
  if (response?.status === 429) return '请求过于频繁，请稍后重试'
  if (response?.status === 403) {
    return response.data?.error === 'rebind_required'
      ? 'Cookie 无效或已过期，请重新导入'
      : '请检查当前账号的绑定权限'
  }
  if (response?.status === 401) return '请刷新页面并确认本站登录状态'
  if (response?.status === 400) return '请检查 Cookie 格式，需包含 MUSIC_U'
  return '暂时无法验证 Cookie，请稍后重试'
}

async function startBinding() {
  const p = props.provider
  const flow = currentFlow.value
  if (!p || !flow || busy.value) return
  if (needsServer.value && !serverId.value.trim()) {
    Toast.error('请选择服务器')
    return
  }
  if (!riskAck.value) {
    Toast.error('请先勾选同意')
    return
  }
  const cookie = isCookie.value ? cookieForImport(inputFields.cookie ?? '') : undefined
  if (isCookie.value) {
    inputFields.cookie = ''
    if (!cookie) {
      Toast.error('请粘贴包含 MUSIC_U 的单行 Cookie')
      return
    }
  }
  const input: Record<string, string> = {}
  for (const f of startFields.value) {
    if (f === 'cookie') continue
    const raw = (inputFields[f] ?? '').trim()
    const v = f.toLowerCase() === 'countrycode' ? (raw.replace(/^\+/, '').trim() || '86') : raw
    if (!v) {
      Toast.error(`请填写${formatFieldLabel(f)}`)
      return
    }
    input[f] = v
  }
  busy.value = true
  const startedOn = sessionVersion
  try {
    const ackRes = await musicUcApi.issueUcRiskAck({ ...MUSIC_WRITE_HEADER, p: p.id })
    if (startedOn !== sessionVersion) return
    riskToken.value = ackRes.data.riskToken
    if (cookie && !riskToken.value) {
      Toast.error('未能确认登录信息托管授权，请刷新后重试')
      return
    }

    const { data } = await musicUcApi.startUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: p.id,
      xMusicExpectedOwner: p.effective.ownerKey,
      musicUcBindingStartRequest: {
        flowId: flow.id,
        expectedBindingId: updatingCookie.value ? props.expectedBindingId : undefined,
        serverId: needsServer.value ? serverId.value.trim() : undefined,
        input: Object.keys(input).length > 0 ? input : undefined,
      },
    })
    if (startedOn !== sessionVersion) {
      void cancelBindingOp(p.id, data.opId)
      return
    }
    activeStart.value = { ...data, providerId: p.id }
    pollState.value = null

    if (cookie && (typeof data.opId !== 'string' || !data.opId.trim() || data.flowId !== flow.id || data.immediateConfirmReady !== true ||
      (updatingCookie.value && data.kind !== 'REBIND'))) {
      abandonSession()
      Toast.error('暂时无法导入 Cookie，请刷新后重试')
      return
    }
    if (data.immediateConfirmReady && !isSms.value && confirmFields.value.length === 0) {
      await confirmBinding(cookie)
      return
    }
    if (flow.kind === 'QR') {
      startQrPolling(p.id, data)
      const image = await renderQr(data)
      if (startedOn === sessionVersion && activeStart.value?.opId === data.opId && !qrEnded.value) {
        qrDataUrl.value = image
      }
      return
    }
    if (data.smsSent) Toast.success('验证码已发送')
  } catch (e) {
    if (startedOn !== sessionVersion || offerCookieOnQrLimit(e)) return
    riskToken.value = ''
    clearCredentialInputsOnly()
    Toast.error(cookie ? cookieError(e) : formatApiError(e, '发起失败'))
  } finally {
    if (confirmingSession === startedOn) confirmingSession = null
    if (startedOn === sessionVersion) busy.value = false
  }
}

function startQrPolling(pid: string, start: MusicUcBindingStartView) {
  stopPolling()
  const { opId } = start
  const controller = new AbortController()
  pollController = controller
  const current = () => !controller.signal.aborted && activeStart.value?.opId === opId
  let deadline = Date.now() + 300_000
  let polling = false
  let consecutiveErrors = 0
  const MAX_POLL_ERRORS = 5
  const end = () => {
    stopPolling()
    qrDataUrl.value = ''
    void cancelBindingOp(pid, opId)
  }
  const expire = () => {
    if (!current()) return
    pollState.value = { opId, state: 'EXPIRED' }
    end()
  }
  const failPolling = (message: string) => {
    if (!current()) return
    pollState.value = { opId, state: 'CHANNEL_UNAVAILABLE', message }
    end()
    Toast.error(message)
  }
  const armExpiry = (slotDeadline?: string) => {
    const announced = slotDeadline ? Date.parse(slotDeadline) : NaN
    if (Number.isFinite(announced)) deadline = Math.min(deadline, announced)
    if (qrExpiryTimer !== null) window.clearTimeout(qrExpiryTimer)
    if (Date.now() >= deadline) expire()
    else qrExpiryTimer = window.setTimeout(expire, deadline - Date.now())
  }
  const scheduleNext = (delayMs: number) => {
    if (!current()) return
    pollTimer = window.setTimeout(() => {
      pollTimer = null
      void runPoll()
    }, delayMs)
  }
  const runPoll = async () => {
    if (!current()) return
    if (Date.now() >= deadline) {
      expire()
      return
    }
    if (polling) return
    polling = true
    let nextDelay = 1800
    try {
      const { data } = await musicUcApi.pollUcBinding({ p: pid, opId }, { signal: controller.signal })
      if (!current()) return
      consecutiveErrors = 0
      armExpiry(data.slotDeadline)
      if (!current()) return
      pollState.value = data
      if (data.state === 'CONFIRMED') {
        stopPolling()
        await confirmBinding()
      } else if (qrEnded.value) {
        end()
      }
    } catch (error) {
      if (!current() || offerCookieOnQrLimit(error)) return
      const status = isAxiosError(error) ? error.response?.status : undefined
      if (status === 410) {
        expire()
        return
      }
      if (status === 401 || status === 403 || status === 404 || status === 429) {
        failPolling(formatApiError(error, '轮询扫码状态失败'))
        return
      }
      consecutiveErrors += 1
      const msg = formatApiError(error, '轮询扫码状态失败')
      if (consecutiveErrors >= MAX_POLL_ERRORS) {
        failPolling(msg)
        return
      }
      pollState.value = { opId, state: 'TRANSIENT_ERROR', message: msg }
      nextDelay = Math.min(10_000, 1800 * Math.pow(2, consecutiveErrors - 1))
    } finally {
      polling = false
      if (current() && !qrEnded.value) {
        scheduleNext(nextDelay)
      }
    }
  }
  armExpiry(start.slotDeadline)
  if (!current()) return
  scheduleNext(1800)
}

async function confirmBinding(cookie?: string) {
  const p = props.provider
  if (!p || !activeStart.value) return
  if (confirmingSession === sessionVersion) return
  const startedOn = sessionVersion
  confirmingSession = startedOn
  const input: Record<string, string> = {}
  if (isCookie.value && cookie) input.cookie = cookie
  for (const f of currentFlow.value?.fields ?? []) {
    if (f === 'cookie') continue
    const raw = (inputFields[f] ?? '').trim()
    const v = f.toLowerCase() === 'countrycode' ? (raw.replace(/^\+/, '').trim() || '86') : raw
    if (v) input[f] = v
  }
  busy.value = true
  try {
    const { data } = await musicUcApi.confirmUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: p.id,
      xMusicExpectedOwner: p.effective.ownerKey,
      musicUcBindingConfirmRequest: {
        opId: activeStart.value.opId,
        riskToken: riskToken.value || undefined,
        input: Object.keys(input).length > 0 ? input : undefined,
      },
    })
    // 切源会重置会话并使本代请求失效；迟到的响应不能再弹提示或关闭新弹窗。
    if (startedOn !== sessionVersion) return
    if (cookie && (
      typeof data?.bindingId !== 'string' || !data.bindingId.trim() ||
      data.provider !== p.id || data.status !== 'ACTIVE' ||
      data.bindingId === (props.expectedBindingId ?? p.effective.bindingId)
    )) {
      abandonSession()
      Toast.error('未能确认登录结果，请刷新连接状态')
      return
    }
    const pid = p.id
    resetSession()
    riskAck.value = false
    Toast.success(updatingCookie.value ? 'Cookie 已更新' : '绑定成功')
    emit('bound', pid)
    emit('close')
  } catch (e) {
    if (startedOn !== sessionVersion || offerCookieOnQrLimit(e)) return
    const failedOpId = activeStart.value?.opId
    if (failedOpId) {
      const cancel = cancelBindingOp(p.id, failedOpId)
      activeStart.value = null
      riskToken.value = ''
      if (updatingCookie.value) {
        await cancel
        if (startedOn !== sessionVersion) return
      }
    }
    clearCredentialInputsOnly()
    Toast.error(cookie ? cookieError(e) : formatApiError(e, '绑定失败'))
  } finally {
    if (confirmingSession === startedOn) confirmingSession = null
    if (startedOn === sessionVersion) busy.value = false
  }
}

function cancelAndClose() {
  abandonSession()
  emit('close')
}

watch(
  [() => props.provider?.id, () => props.expectedBindingId],
  () => {
    riskAck.value = false
    const flows = props.provider?.authFlows ?? []
    const preferred = props.initialFlowId && flows.some((f) => f.id === props.initialFlowId)
      ? props.initialFlowId
      : flows[0]?.id ?? ''
    selectedFlowId.value = preferred
    abandonSession()
  },
  { immediate: true },
)

watch(
  [() => props.provider?.id, needsServer, serverRetry],
  ([pid, required], _previous, onCleanup) => {
    serverLoadFailed.value = false
    servers.value = []
    serverId.value = ''
    serversLoading.value = Boolean(pid && required)
    if (pid && required) {
      let current = true
      onCleanup(() => { current = false })
      void loadServers(pid, () => current)
    }
  },
  { immediate: true },
)

watch(isCookie, () => { riskAck.value = false })
watch(selectedFlowId, abandonSession)
onBeforeUnmount(abandonSession)
</script>

<template>
  <VModal
    :visible="Boolean(props.provider)"
    width="min(420px, calc(100vw - 2rem))"
    :title="updatingCookie ? '更新 Cookie' : props.provider ? `连接 ${props.provider.displayName}` : '连接账号'"
    @update:visible="(v: boolean) => { if (!v) cancelAndClose() }"
  >
    <div v-if="props.provider" class="music-scope wb-modal-body wb-bind-body">
      <VEmpty v-if="serverLoadFailed" title="服务器列表加载失败" />
      <VEmpty
        v-else-if="needsServer && !serversLoading && servers.length === 0"
        title="暂无可用服务器"
        message="请先由管理员注册托管服务器。"
      />

      <!-- 扫码 / 短信进行中 -->
      <template v-else-if="activeStart">
        <div v-if="isQr" class="wb-qr-wrap">
          <div v-if="qrDataUrl" class="wb-qr-frame">
            <img :src="qrDataUrl" alt="登录二维码" />
          </div>
          <VLoading v-else-if="!qrEnded" />
          <strong style="font-size: 0.9375rem">{{ formatPollState(pollState?.state) }}</strong>
          <span v-if="pollState?.nickname" class="wb-muted">{{ pollState.nickname }}</span>
          <span v-if="pollState?.failureHint || pollState?.message" class="wb-soft">
            {{ pollState?.failureHint || pollState?.message }}
          </span>
        </div>

        <div v-else-if="isCookie" role="status" class="wb-row wb-muted">
          <VLoading />正在验证账号…
        </div>
        <FormKit
          v-else
          id="wb-uc-confirm-form"
          type="form"
          :actions="false"
          :config="{ validationVisibility: 'submit' }"
          @submit="confirmBinding()"
        >
          <div class="wb-form-stack">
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
          </div>
        </FormKit>
      </template>

      <!-- 发起绑定表单（严格走 submitForm 校验） -->
      <FormKit
        v-else
        id="wb-uc-bind-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="startBinding"
      >
        <div class="wb-form-stack">
          <FormKit
            v-if="flowOptions.length > 1"
            v-model="selectedFlowId"
            type="select"
            name="flowId"
            label="方式"
            :options="flowOptions"
            validation="required"
          />
          <FormKit
            v-if="needsServer"
            v-model="serverId"
            type="select"
            name="serverId"
            label="服务器"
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
            :disabled="isCookie && busy"
            validation="required"
            autocomplete="off"
            @paste="rejectMultilineCookie"
          />
          <p v-if="isCookie" class="wb-callout">
            <template v-if="updatingCookie">只限当前账号，验证失败保留原绑定。</template>
            请在可信站点粘贴含 MUSIC_U 的单行 Cookie，勿分享。
          </p>
          <FormKit
            v-model="riskAck"
            type="switch"
            name="riskAck"
            label="仅连接本人账号，同意站点加密保存登录信息"
            validation="accepted"
          />
        </div>
      </FormKit>
    </div>

    <template #footer>
      <VSpace class="wb-bind-actions">
        <template v-if="activeStart">
          <VButton
            v-if="isQr && qrEnded"
            size="sm"
            color="neutral"
            variant="solid"
            :loading="busy"
            @click="startBinding"
          >
            刷新二维码
          </VButton>
          <VButton
            v-else-if="!isQr && !isCookie"
            size="sm"
            color="neutral"
            variant="solid"
            :loading="busy"
            @click="submitForm('wb-uc-confirm-form')"
          >
            确认绑定
          </VButton>
          <VButton size="sm" @click="cancelAndClose">取消</VButton>
        </template>
        <template v-else-if="!(needsServer && !serversLoading && servers.length === 0)">
          <VButton
            size="sm"
            color="neutral"
            variant="solid"
            :loading="busy"
            @click="submitForm('wb-uc-bind-form')"
          >
            {{ isQr ? '获取二维码' : isSms ? '发送验证码' : updatingCookie ? '验证并更新' : isCookie ? '验证并导入' : '连接' }}
          </VButton>
          <VButton size="sm" @click="cancelAndClose">取消</VButton>
        </template>
        <template v-else>
          <VButton v-if="serverLoadFailed" size="sm" color="neutral" variant="solid" @click="serverRetry++">
            重试
          </VButton>
          <VButton size="sm" @click="cancelAndClose">关闭</VButton>
        </template>
      </VSpace>
    </template>
  </VModal>
</template>
