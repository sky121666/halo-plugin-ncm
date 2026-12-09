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
  vClosePopper,
} from '@halo-dev/components'
import { onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiLockLine from '~icons/ri/lock-line'
import RiMore2Fill from '~icons/ri/more-2-fill'
import RiMusic2Line from '~icons/ri/music-2-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import {
  formatApiError,
  getUcProviderProfile,
  MUSIC_WRITE_HEADER,
  musicPublicApi,
  musicUcApi,
  type MusicProviderView,
  type MusicUcBindingStatusView,
} from '@/api'
import { useMusicBranding } from '@/composables/useMusicBranding'
import { formatBindingStatus, formatDateTime } from './musicLabels'
import UcBindModal from './uc/UcBindModal.vue'

const route = useRoute()
const { branding, hasCustomIcon } = useMusicBranding()
const iconFailed = ref(false)
const providers = ref<MusicProviderView[]>([])
const statuses = reactive<Record<string, MusicUcBindingStatusView>>({})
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

async function loadAll() {
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    const list = (data.items ?? [])
      .filter((p) => p.enabled && p.authFlows.length > 0)
      .sort((a, b) => a.order - b.order)
    providers.value = list
    await Promise.all(
      list.map(async (p) => {
        try {
          const res = await musicUcApi.getUcBindingStatus({ p: p.id })
          const status = res.data
          if (status.bound && status.binding && p.capabilities.includes('LIBRARY_READ')) {
            try {
              const profRes = await getUcProviderProfile(p.id)
              const liveProf = profRes.data
              if (liveProf) {
                const cur = status.binding.profile ?? {}
                status.binding.profile = {
                  ...cur,
                  nickname: liveProf.nickname?.trim() || cur.nickname,
                  avatarUrl: liveProf.avatarUrl?.trim() || cur.avatarUrl,
                }
              }
            } catch {
              // ignore live profile fetch fallback
            }
          }
          statuses[p.id] = status
        } catch {
          // ignore per-provider read error
        }
      }),
    )
    const q = typeof route.query.provider === 'string' ? route.query.provider : ''
    if (q) {
      const target = list.find((p) => p.id === q && p.effective.canBind && !statuses[p.id]?.bound)
      if (target) activeProvider.value = target
    }
  } catch (e) {
    loadError.value = formatApiError(e, '加载失败')
  } finally {
    loading.value = false
  }
}

async function handleBound(providerId: string) {
  broadcastAuthChange(providerId, 'bound')
  await loadAll()
}

async function releaseReservation(providerId: string, opId: string) {
  try {
    await musicUcApi.cancelUcBinding({
      ...MUSIC_WRITE_HEADER,
      p: providerId,
      musicUcBindingCancelRequest: { opId },
    })
    Toast.success('已释放占位')
    await loadAll()
  } catch (e) {
    Toast.error(formatApiError(e, '释放失败'))
  }
}

function unbind(p: MusicProviderView) {
  const bindingId = statuses[p.id]?.binding?.bindingId
  if (!bindingId) return
  Dialog.warning({
    title: `解绑 ${p.displayName}`,
    description: '将立即销毁加密凭据并终止个人曲库播放。',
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
    description: `清除 ${p.displayName} 保留的独立设备指纹？`,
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
        <button
          type="button"
          class="wb-icon-btn"
          title="刷新"
          aria-label="刷新连接状态"
          :disabled="loading"
          @click="loadAll"
        >
          <RiRefreshLine />
        </button>
        <VButton size="sm" @click="openMusicPage">
          <template #icon><RiExternalLinkLine /></template>
          音乐页
        </VButton>
      </VSpace>
    </template>
  </VPageHeader>

  <div class="music-scope wb-canvas wb-canvas--narrow">
    <VAlert
      v-if="loadError"
      type="error"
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
        :class="{ 'wb-account-card--locked': !statuses[p.id]?.bound && (!p.effective.canBind || statuses[p.id]?.denied) }"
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
                  v-if="statuses[p.id]?.bound"
                  class="wb-dot wb-dot--ok"
                  :title="formatBindingStatus(statuses[p.id]?.binding?.status)"
                />
                <span
                  v-else-if="statuses[p.id]?.activeReservation"
                  class="wb-dot wb-dot--warn"
                  title="进行中占位"
                />
              </div>
              <span v-if="statuses[p.id]?.bound && statuses[p.id]?.binding" class="wb-soft wb-trunc">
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
              <VDropdownItem v-close-popper @click="resetDevice(p)">重置设备</VDropdownItem>
              <VDropdownDivider />
              <VDropdownItem v-close-popper type="danger" @click="unbind(p)">解绑</VDropdownItem>
            </template>
          </VDropdown>

          <VButton
            v-else-if="p.effective.canBind && !statuses[p.id]?.denied"
            size="xs"
            type="secondary"
            @click="activeProvider = p"
          >
            连接
          </VButton>

          <RiLockLine
            v-else
            class="wb-soft"
            :title="statuses[p.id]?.denied ? '已被管理员限制' : '当前角色未开放绑定'"
          />
        </div>

        <!-- 底部极简元信息（仅已绑或有占位时显现） -->
        <div
          v-if="statuses[p.id]?.bound && statuses[p.id]?.binding"
          class="wb-row wb-row--between wb-soft wb-num"
        >
          <span>{{ formatDateTime(statuses[p.id]!.binding!.boundAt) }}</span>
          <span>{{ p.effective.canWrite ? '可写曲库' : '只读' }}</span>
        </div>

        <div
          v-else-if="statuses[p.id]?.activeReservation"
          class="wb-row wb-row--between wb-soft"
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
      @close="activeProvider = null"
      @bound="handleBound"
    />
  </div>
</template>
