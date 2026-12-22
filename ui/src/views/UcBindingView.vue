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
  VSpace,
  VTag,
  vClosePopper,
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
const statuses = ref<Record<string, MusicUcBindingStatusView | null>>({})
let currentLoad: AbortController | undefined
const loading = ref(false)
const loadError = ref('')
const activeProvider = ref<MusicProviderView | null>(null)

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

function validityBadge(p: MusicProviderView): { label: string; color: 'success' | 'warning' | 'danger' } {
  const status = statuses.value[p.id]
  if (status?.denied) return { label: '已限制', color: 'danger' }
  if (status?.binding?.status === 'REBIND_REQUIRED') return { label: '已失效', color: 'danger' }
  if (status?.binding?.status === 'PENDING_RECOVERY') return { label: '恢复中', color: 'warning' }
  if (status?.profileUnavailable) return { label: '暂无法验证', color: 'warning' }
  if (!p.effective.canReadLibrary) return { label: '不可用', color: 'warning' }
  return { label: '有效', color: 'success' }
}

function cardTone(p: MusicProviderView): 'danger' | 'warn' | '' {
  const status = statuses.value[p.id]
  if (!status?.bound) return ''
  if (status.denied || status.binding?.status === 'REBIND_REQUIRED') return 'danger'
  if (
    status.binding?.status === 'PENDING_RECOVERY' ||
    status.profileUnavailable ||
    !p.effective.canReadLibrary
  ) {
    return 'warn'
  }
  return ''
}

function canVerifyBinding(p: MusicProviderView) {
  return Boolean(
    statuses.value[p.id]?.bound &&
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
  if (!canVerifyBinding(p)) return
  try {
    const { data } = await musicUcApi.getUcBindingStatus({
      p: p.id,
      xMusicExpectedOwner: p.effective.ownerKey,
      refreshProfile: true,
    })
    statuses.value[p.id] = data
    if (data.binding?.status === 'REBIND_REQUIRED') {
      Toast.error?.(`${p.displayName} 登录已失效，请重新连接`)
    } else if (data.profileUnavailable) {
      Toast.warning?.(`${p.displayName} 暂无法验证，已保留当前绑定`)
    } else {
      Toast.success?.(`${p.displayName} 登录有效`)
    }
  } catch (e) {
    Toast.error?.(formatApiError(e, '验证失败，请稍后重试'))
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
          if (!signal.aborted) statuses.value[p.id] = response.data
        } catch {
          if (!signal.aborted) statuses.value[p.id] = null
        }
      }),
    )
    if (signal.aborted) return
    const q = typeof route.query.provider === 'string' ? route.query.provider : ''
    if (q) {
      const target = list.find((p) => p.id === q && canConnect(p))
      if (target) activeProvider.value = target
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

async function releaseReservation(providerId: string, opId: string) {
  Dialog.warning({
    title: '释放连接占位',
    description: '这次连接将结束。需要连接时请重新开始。',
    confirmType: 'danger',
    confirmText: '释放',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicUcApi.cancelUcBinding({
          ...MUSIC_WRITE_HEADER,
          p: providerId,
          musicUcBindingCancelRequest: { opId },
        })
        Toast.success('已释放连接占位')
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
                  :color="validityBadge(p).color"
                  dot
                >
                  {{ validityBadge(p).label }}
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
                v-close-popper
                @click="verifyBinding(p)"
              >
                验证有效性
              </VDropdownItem>
              <VDropdownItem v-close-popper @click="resetDevice(p)">重置设备</VDropdownItem>
              <VDropdownDivider />
              <VDropdownItem v-close-popper type="danger" @click="unbind(p)">解绑</VDropdownItem>
            </template>
          </VDropdown>

          <VButton
            v-else-if="canConnect(p)"
            size="xs"
            color="neutral"
            variant="solid"
            @click="activeProvider = p"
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
          <VButton v-if="canConnect(p)" size="xs" color="neutral" variant="solid" @click="activeProvider = p">
            重新连接
          </VButton>
          <span v-else-if="!bindingWarning(p)">{{ bindingCapabilityLabel(p) }}</span>
        </div>

        <div
          v-else-if="statuses[p.id]?.activeReservation"
          class="wb-row wb-row--between wb-soft wb-account-foot"
        >
          <span class="wb-num">
            占位截止 {{ formatDateTime(statuses[p.id]!.activeReservation!.slotDeadline) }}
          </span>
          <VButton
            size="xs"
            @click="releaseReservation(p.id, statuses[p.id]!.activeReservation!.opId)"
          >
            释放
          </VButton>
        </div>
      </article>
    </div>

    <UcBindModal
      :provider="activeProvider"
      :initial-flow-id="activeProvider ? statuses[activeProvider.id]?.binding?.authFlowId : null"
      @close="activeProvider = null"
      @bound="handleBound"
    />
  </div>
</template>
