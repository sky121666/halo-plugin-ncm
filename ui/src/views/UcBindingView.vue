<script setup lang="ts">
import './consoleLayout.css'
import {
  Dialog,
  Toast,
  VAlert,
  VAvatar,
  VButton,
  VDropdown,
  VDropdownDivider,
  VDropdownItem,
  VEmpty,
  VLoading,
  VPageHeader,
  VPageShell,
  VSpace,
  VTag,
} from '@halo-dev/components'
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiLockLine from '~icons/ri/lock-line'
import RiMore2Fill from '~icons/ri/more-2-fill'
import RiMusic2Line from '~icons/ri/music-2-line'
import RiNotification3Line from '~icons/ri/notification-3-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicPublicApi,
  musicUcApi,
  type MusicProviderView,
  type MusicUcBindingStatusView,
} from '@/api'
import { useMusicBranding } from '@/composables/useMusicBranding'
import { formatAuthFlowLabel, formatBindingStatus, formatDateTime } from './musicLabels'
import UcBindModal from './uc/UcBindModal.vue'

const route = useRoute()
const router = useRouter()
const { branding, hasCustomIcon } = useMusicBranding()
const iconFailed = ref(false)
const providers = ref<MusicProviderView[]>([])
type BindingStatus = MusicUcBindingStatusView & { profileChecked: boolean }
const statuses = ref<Record<string, BindingStatus | null>>({})
let currentLoad: AbortController | undefined
const loading = ref(false)
const loadError = ref('')
const dialog = ref<{
  provider: MusicProviderView
  initialFlowId?: string
  expectedBindingId?: string
} | null>(null)
const verifying = ref(new Set<string>())

function broadcastAuthChange(providerId: string, action: 'bound' | 'unbound') {
  const payload = { kind: 'auth-change', providerId, action, at: Date.now() }
  try {
    if (typeof BroadcastChannel !== 'undefined') {
      const ch = new BroadcastChannel('halo-music-auth-change-v1')
      ch.postMessage(payload)
      ch.close()
    }
  } catch {
    // ignore
  }
  try {
    window.localStorage.setItem('halo_music_auth_change_v1', JSON.stringify(payload))
  } catch {
    // ignore
  }
}

function canConnect(p: MusicProviderView) {
  const status = statuses.value[p.id]
  return (
    status && !status.denied && p.effective.canBind &&
    (!status.bound || status.binding?.status === 'REBIND_REQUIRED')
  )
}

function openConnection(p: MusicProviderView) {
  if (!canConnect(p)) return
  dialog.value = { provider: p, initialFlowId: statuses.value[p.id]?.binding?.authFlowId }
}

function cookieUpdateFlow(p: MusicProviderView) {
  const status = statuses.value[p.id]
  if (
    !status?.bound || status.denied || status.activeReservation || !p.effective.canBind ||
    status.binding?.status !== 'ACTIVE' || !status.binding.bindingId?.trim() ||
    status.binding.bindingId !== p.effective.bindingId
  ) return
  return p.authFlows.find((flow) => flow.kind === 'COOKIE')
}

function openCookieUpdate(p: MusicProviderView) {
  const flow = cookieUpdateFlow(p)
  const expectedBindingId = statuses.value[p.id]?.binding?.bindingId
  if (!flow || !expectedBindingId) return
  dialog.value = {
    provider: { ...p, authFlows: [flow] },
    initialFlowId: flow.id,
    expectedBindingId,
  }
}

function bindingState(p: MusicProviderView) {
  const status = statuses.value[p.id]
  if (status?.denied) return 'denied'
  if (status?.bound === false) return 'unbound'
  if (status?.binding?.status === 'REBIND_REQUIRED') return 'expired'
  if (status?.binding?.status === 'PENDING_RECOVERY') return 'recovering'
  if (!p.effective.canReadLibrary) return 'unreadable'
  if (
    !status?.bound || status.binding?.status !== 'ACTIVE' ||
    !status.binding.bindingId?.trim() || status.profileUnavailable
  ) return 'unavailable'
  if (!status.profileChecked) return 'unchecked'
  return 'active'
}

const badges = {
  denied: { label: '已限制', color: 'danger' },
  unbound: { label: '未连接', color: 'warning' },
  expired: { label: '已失效', color: 'danger' },
  recovering: { label: '恢复中', color: 'warning' },
  unchecked: { label: '未验证', color: 'warning' },
  unavailable: { label: '暂无法验证', color: 'warning' },
  unreadable: { label: '不可用', color: 'warning' },
  active: { label: '有效', color: 'success' },
} as const

function cardTone(p: MusicProviderView): 'danger' | 'warn' | '' {
  if (!statuses.value[p.id]?.bound) return ''
  const color = badges[bindingState(p)].color
  return color === 'success' ? '' : color === 'danger' ? 'danger' : 'warn'
}

function canVerifyBinding(p: MusicProviderView) {
  const status = statuses.value[p.id]
  return Boolean(
    status?.bound && !status.denied && status.binding?.status === 'ACTIVE' &&
    status.binding.bindingId?.trim() &&
    p.effective.canReadLibrary &&
    p.operations?.includes('PROFILE'),
  )
}

function bindingMetaLabel(p: MusicProviderView) {
  const b = statuses.value[p.id]?.binding
  if (!b) return ''
  return b.verifiedAt ? `已验证 ${formatDateTime(b.verifiedAt)}` : formatDateTime(b.boundAt)
}

function bindingCapabilityLabel(p: MusicProviderView) {
  const mode = p.effective.canWrite ? '可写曲库' : '只读'
  const method = formatAuthFlowLabel(statuses.value[p.id]?.binding?.authFlowId)
  return method ? `${method} · ${mode}` : mode
}

async function verifyBinding(p: MusicProviderView) {
  if (!canVerifyBinding(p) || verifying.value.has(p.id)) return
  const signal = currentLoad?.signal
  const bindingId = statuses.value[p.id]?.binding?.bindingId
  verifying.value.add(p.id)
  try {
    const { data } = await musicUcApi.getUcBindingStatus({
      p: p.id,
      xMusicExpectedOwner: p.effective.ownerKey,
      refreshProfile: true,
    }, { signal })
    if (signal?.aborted) return
    // 请求期间换绑时，旧请求不能替新账号确认登录状态。
    statuses.value[p.id] = {
      ...data,
      profileChecked: true,
      profileUnavailable: data.profileUnavailable || data.binding?.bindingId !== bindingId,
    }
    switch (bindingState(p)) {
      case 'denied': return Toast.error(`${p.displayName} 无访问权限`)
      case 'unbound': return Toast.warning(`${p.displayName} 已解绑`)
      case 'expired': return Toast.error(`${p.displayName} 登录已失效，请重新连接`)
      case 'recovering': return Toast.warning(`${p.displayName} 登录恢复中，请稍后再试`)
      case 'active': return Toast.success(`${p.displayName} 登录有效`)
      default: return Toast.warning(`${p.displayName} 暂无法验证，请稍后再试`)
    }
  } catch (e) {
    if (!signal?.aborted) Toast.error(formatApiError(e, '验证失败，请稍后重试'))
  } finally {
    if (!signal?.aborted) verifying.value.delete(p.id)
  }
}

function bindingWarning(p: MusicProviderView) {
  const status = statuses.value[p.id]
  if (status?.denied) return '已限制'
  if (status?.binding?.status === 'REBIND_REQUIRED') {
    return canConnect(p) && p.authFlows.some((flow) => flow.kind === 'COOKIE')
      ? '登录已失效 · 可重新导入 Cookie'
      : '登录已失效'
  }
  if (status?.binding?.status !== 'ACTIVE') return formatBindingStatus(status?.binding?.status)
  if (status.profileUnavailable) return '资料暂未更新'
  if (!p.effective.canReadLibrary) return '曲库不可用'
  return ''
}

async function loadAll() {
  currentLoad?.abort()
  verifying.value.clear()
  currentLoad = new AbortController()
  const { signal } = currentLoad
  loading.value = true
  loadError.value = ''
  statuses.value = {}
  try {
    const { data } = await musicPublicApi.listMusicProviders({}, { signal })
    if (signal.aborted) return
    const list = (data.items ?? [])
      .filter((p) => p.enabled && p.authFlows.length > 0)
      .sort((a, b) => a.order - b.order)
    providers.value = list
    await Promise.all(
      list.map(async (p) => {
        const checkProfile =
          p.effective.bound && p.effective.canReadLibrary && p.operations?.includes('PROFILE')
        try {
          const response = await musicUcApi.getUcBindingStatus(
            {
              p: p.id,
              xMusicExpectedOwner: p.effective.ownerKey,
              refreshProfile: checkProfile || undefined,
            },
            { signal },
          )
          if (!signal.aborted) {
            statuses.value[p.id] = { ...response.data, profileChecked: Boolean(checkProfile) }
          }
        } catch {
          if (!signal.aborted) statuses.value[p.id] = null
        }
      }),
    )
    if (signal.aborted) return
    const q = typeof route.query.provider === 'string' ? route.query.provider : ''
    if (q) {
      const target = list.find((p) => p.id === q && canConnect(p))
      if (target) openConnection(target)
    }
  } catch (e) {
    if (signal.aborted) return
    providers.value = []
    loadError.value = formatApiError(e, '加载失败')
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

onBeforeUnmount(() => currentLoad?.abort())

async function handleBound(providerId: string) {
  broadcastAuthChange(providerId, 'bound')
  await loadAll()
}

function releaseReservation(provider: MusicProviderView, opId: string) {
  Dialog.warning({
    title: '释放连接占位',
    description: '这次连接将结束。需要连接时请重新开始。',
    confirmType: 'danger',
    confirmText: '释放',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        const { data } = await musicUcApi.cancelUcBinding({
          ...MUSIC_WRITE_HEADER,
          p: provider.id,
          xMusicExpectedOwner: provider.effective.ownerKey,
          musicUcBindingCancelRequest: { opId },
        })
        if (data.canceled && data.opId === opId) Toast.success('已释放连接占位')
        else Toast.warning('连接状态已变化，请查看最新状态')
        await loadAll()
      } catch (e) {
        Toast.error(formatApiError(e, '释放失败，请重试'))
      }
    },
  })
}

function unbind(p: MusicProviderView) {
  const bindingId = statuses.value[p.id]?.binding?.bindingId
  if (!bindingId) return
  Dialog.warning({
    title: `解绑 ${p.displayName}`,
    description: '将删除此音源保存的登录信息。重新连接后才能播放个人曲库。',
    confirmType: 'danger',
    confirmText: '解绑',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicUcApi.unbindUcAccount({
          ...MUSIC_WRITE_HEADER,
          p: p.id,
          musicUcUnbindRequest: {
            expectedBindingId: bindingId,
            retainDevice: true,
          },
        })
        broadcastAuthChange(p.id, 'unbound')
        Toast.success('已解绑')
        await loadAll()
      } catch (e) {
        Toast.error(formatApiError(e, '解绑失败'))
      }
    },
  })
}

function resetDevice(p: MusicProviderView) {
  Dialog.warning({
    title: '重置设备标识',
    description: `会清除 ${p.displayName} 的设备标识。下次连接可能需要再次验证。`,
    confirmType: 'danger',
    confirmText: '重置',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicUcApi.resetUcDevice({ ...MUSIC_WRITE_HEADER, p: p.id })
        Toast.success('已重置')
      } catch (e) {
        Toast.error(formatApiError(e, '重置失败'))
      }
    },
  })
}

function openMusicPage() {
  window.open('/music', '_blank', 'noopener,noreferrer')
}

function openNotificationPreferences() {
  if (router?.hasRoute?.('Profile')) {
    void router.push({ name: 'Profile', query: { tab: 'notification-preferences' } })
    return
  }
  window.location.assign('/uc/profile?tab=notification-preferences')
}

onMounted(() => void loadAll())
</script>

<template>
  <VPageShell>
    <template #header>
      <VPageHeader :title="branding.title">
        <template #icon>
          <img
            v-if="hasCustomIcon && !iconFailed"
            :src="branding.icon"
            :alt="branding.title"
            class="wb-brand-icon"
            @error="iconFailed = true"
          />
          <RiMusic2Line v-else />
        </template>
        <template #actions>
          <VSpace spacing="xs">
            <VButton
              size="sm"
              label="刷新连接状态"
              :disabled="loading"
              @click="loadAll"
            >
              <template #icon><RiRefreshLine /></template>
            </VButton>
            <VButton size="sm" @click="openNotificationPreferences">
              <template #icon><RiNotification3Line /></template>
              通知配置
            </VButton>
            <VButton v-if="branding.pageEnabled" size="sm" @click="openMusicPage">
              <template #icon><RiExternalLinkLine /></template>
              音乐页
            </VButton>
          </VSpace>
        </template>
      </VPageHeader>
    </template>

    <div class="music-scope wb-canvas wb-canvas--narrow">
    <VAlert
      v-if="loadError"
      color="danger"
      title="加载失败"
      :description="loadError"
      closable
      @close="loadError = ''"
    />

    <VLoading v-if="loading && providers.length === 0" />

    <VEmpty v-else-if="providers.length === 0" title="暂无可连接音源" />

    <div v-else class="wb-accounts-grid">
      <article
        v-for="p in providers"
        :key="p.id"
        class="wb-account-card"
        :class="{
          'wb-account-card--locked': !statuses[p.id]?.bound && (!p.effective.canBind || statuses[p.id]?.denied),
          'wb-account-card--danger': cardTone(p) === 'danger',
          'wb-account-card--warn': cardTone(p) === 'warn',
        }"
      >
        <div class="wb-row wb-row--between">
          <div class="wb-row wb-trunc" style="flex: 1">
            <VAvatar
              v-if="statuses[p.id]?.bound && statuses[p.id]?.binding?.profile?.avatarUrl"
              :src="statuses[p.id]!.binding!.profile!.avatarUrl!"
              :alt="statuses[p.id]!.binding!.profile!.nickname || p.displayName"
              size="md"
              circle
            />
            <span v-else class="wb-glyph wb-glyph--lg" :style="{ backgroundColor: p.badge.color }">
              {{ p.badge.glyph }}
            </span>

            <div class="wb-stack wb-trunc" style="gap: 0.1rem">
              <div class="wb-row">
                <strong class="wb-trunc" style="font-size: 0.875rem">{{ p.displayName }}</strong>
                <span
                  v-if="!statuses[p.id]?.bound && statuses[p.id]?.activeReservation"
                  class="wb-dot wb-dot--warn"
                  title="进行中占位"
                />
                <VTag
                  v-if="statuses[p.id]?.bound"
                  size="sm"
                  :color="badges[bindingState(p)].color"
                  dot
                >
                  {{ badges[bindingState(p)].label }}
                </VTag>
              </div>
              <span v-if="statuses[p.id] === null" class="wb-soft" role="status">状态读取失败</span>
              <span v-else-if="!statuses[p.id]" class="wb-soft">读取中…</span>
              <span v-else-if="statuses[p.id]?.bound && statuses[p.id]?.binding" class="wb-soft wb-trunc">
                {{ statuses[p.id]!.binding!.profile?.nickname || statuses[p.id]!.binding!.accountId }}
              </span>
              <span v-else-if="statuses[p.id]?.denied" class="wb-soft">已限制</span>
              <span v-else-if="!p.effective.canBind" class="wb-soft">无权限</span>
              <span v-else class="wb-soft">未连接</span>
            </div>
          </div>

          <!-- 右侧主控件 -->
          <VDropdown v-if="statuses[p.id]?.bound">
            <button type="button" class="wb-icon-btn" aria-label="账号操作">
              <RiMore2Fill />
            </button>
            <template #popper>
              <VDropdownItem
                v-if="canVerifyBinding(p)"
                :disabled="verifying.has(p.id)"
                @click="verifyBinding(p)"
              >
                验证有效性
              </VDropdownItem>
              <VDropdownItem v-if="cookieUpdateFlow(p)" @click="openCookieUpdate(p)">
                更新 Cookie
              </VDropdownItem>
              <VDropdownItem @click="resetDevice(p)">重置设备</VDropdownItem>
              <VDropdownDivider />
              <VDropdownItem type="danger" @click="unbind(p)">解绑</VDropdownItem>
            </template>
          </VDropdown>

          <VButton
            v-else-if="canConnect(p)"
            size="xs"
            color="neutral"
            variant="solid"
            @click="openConnection(p)"
          >
            连接
          </VButton>

          <RiLockLine
            v-else-if="statuses[p.id]"
            class="wb-soft"
            :title="statuses[p.id]?.denied ? '已被管理员限制' : '当前角色未开放绑定'"
          />
        </div>

        <!-- 底部极简元信息（仅已绑或有占位时显现） -->
        <div
          v-if="statuses[p.id]?.bound && statuses[p.id]?.binding"
          class="wb-row wb-row--between wb-soft wb-num wb-account-foot"
        >
          <span
            v-if="bindingWarning(p)"
            role="status"
            :class="cardTone(p) === 'danger' ? 'wb-status-text--danger' : 'wb-status-text--warn'"
          >
            {{ bindingWarning(p) }}
          </span>
          <span v-else>{{ bindingMetaLabel(p) }}</span>
          <VButton v-if="canConnect(p)" size="xs" color="neutral" variant="solid" @click="openConnection(p)">
            重新连接
          </VButton>
          <span v-else-if="!bindingWarning(p)">{{ bindingCapabilityLabel(p) }}</span>
        </div>

        <div
          v-if="statuses[p.id]?.activeReservation"
          class="wb-row wb-row--between wb-soft wb-account-foot"
        >
          <span class="wb-num">
            占位截止 {{ formatDateTime(statuses[p.id]!.activeReservation!.slotDeadline) }}
          </span>
          <VButton
            size="xs"
            @click="releaseReservation(p, statuses[p.id]!.activeReservation!.opId)"
          >
            释放
          </VButton>
        </div>
      </article>
    </div>

    <UcBindModal
      :provider="dialog?.provider ?? null"
      :initial-flow-id="dialog?.initialFlowId"
      :expected-binding-id="dialog?.expectedBindingId"
      @close="dialog = null"
      @bound="handleBound"
    />
    </div>
  </VPageShell>
</template>
