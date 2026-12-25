<script setup lang="ts">
import {
  Toast,
  VAvatar,
  VButton,
  VDescription,
  VDescriptionItem,
  VDialog,
  VDropdown,
  VDropdownItem,
  VLoading,
  VPagination,
  VTabbar,
  VTag,
} from '@halo-dev/components'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import RiCloseLine from '~icons/ri/close-line'
import RiMore2Fill from '~icons/ri/more-2-fill'
import RiRefreshLine from '~icons/ri/refresh-line'
import {
  formatApiError,
  formatBytes,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  type MusicAccountBindingAuditView,
  type MusicAccountsAuditResponse,
  type MusicDenylistEntryView,
  type MusicProviderQuotaView,
  type MusicProviderView,
  type MusicReservationAuditView,
} from '@/api'
import InfoTip from '@/components/InfoTip.vue'
import {
  formatAccessModel,
  formatAuthFlowLabel,
  formatBindingStatus,
  formatCapability,
  formatDateTime,
} from '../musicLabels'
import ProviderAudioDelivery from './ProviderAudioDelivery.vue'
import ProviderPoolActionModal, { type PoolActionTarget } from './ProviderPoolActionModal.vue'

const props = defineProps<{
  provider: MusicProviderView | null
  quota: MusicProviderQuotaView | null
}>()

const emit = defineEmits<{
  close: []
  mutated: [providerId: string]
}>()

const loading = ref(false)
const drawerRef = ref<HTMLElement | null>(null)
let previouslyFocused: HTMLElement | null = null
const tab = ref<'accounts' | 'metrics'>('accounts')
const poolSub = ref<'bindings' | 'reservations' | 'denylist'>('bindings')
const query = ref('')
const statusFilter = ref('ALL')
const page = ref(1)
const size = ref(10)

type Details = MusicAccountsAuditResponse & { denylist: MusicDenylistEntryView[] }
type DrawerDialog =
  | { action: PoolActionTarget; unblock?: never }
  | { action?: never; unblock: { ownerKey: string; confirm: () => Promise<void> } }

let request: AbortController | undefined
const details = shallowRef<Details>()
const bindings = computed(() => details.value?.bindings ?? [])
const reservations = computed(() => details.value?.reservations ?? [])
const denylist = computed(() => details.value?.denylist ?? [])
const dialog = shallowRef<DrawerDialog>()
const dialogKey = ref(0)

const drawerTabs = computed(() => [
  { id: 'accounts', label: `账号 ${bindings.value.length}` },
  { id: 'metrics', label: '指标' },
])

const filteredBindings = computed(() => {
  const q = query.value.trim().toLowerCase()
  return bindings.value.filter((b) => {
    if (statusFilter.value !== 'ALL' && b.status !== statusFilter.value) return false
    if (!q) return true
    return (
      b.ownerKey.toLowerCase().includes(q) ||
      b.accountId.toLowerCase().includes(q) ||
      (b.profile?.nickname ?? '').toLowerCase().includes(q)
    )
  })
})

const filteredReservations = computed(() => {
  const q = query.value.trim().toLowerCase()
  return q
    ? reservations.value.filter(
        (r) => r.ownerKey.toLowerCase().includes(q) || r.flowId.toLowerCase().includes(q),
      )
    : reservations.value
})

const filteredDenylist = computed(() => {
  const q = query.value.trim().toLowerCase()
  return q
    ? denylist.value.filter(
        (d) =>
          d.ownerKey.toLowerCase().includes(q) || (d.reason ?? '').toLowerCase().includes(q),
      )
    : denylist.value
})

const currentRawCount = computed(() =>
  poolSub.value === 'bindings'
    ? bindings.value.length
    : poolSub.value === 'reservations'
      ? reservations.value.length
      : denylist.value.length,
)

const currentFilteredCount = computed(() =>
  poolSub.value === 'bindings'
    ? filteredBindings.value.length
    : poolSub.value === 'reservations'
      ? filteredReservations.value.length
      : filteredDenylist.value.length,
)

const showSearch = computed(() => currentRawCount.value > 5 || query.value.length > 0 || statusFilter.value !== 'ALL')

const pagedBindings = computed(() =>
  filteredBindings.value.slice((page.value - 1) * size.value, page.value * size.value),
)
const pagedReservations = computed(() =>
  filteredReservations.value.slice((page.value - 1) * size.value, page.value * size.value),
)
const pagedDenylist = computed(() =>
  filteredDenylist.value.slice((page.value - 1) * size.value, page.value * size.value),
)

const slotPct = computed(() => {
  const q = props.quota
  if (!q || q.hardDeleteQueueCap <= 0) return 0
  return Math.min(100, Math.round((q.totalWorstCaseDeleteSlots / q.hardDeleteQueueCap) * 100))
})

const bytePct = computed(() => {
  const q = props.quota
  if (!q || q.maxPoolBytes <= 0) return 0
  return Math.min(100, Math.round(((q.serializedBytes + q.reservedRevokeBytes) / q.maxPoolBytes) * 100))
})

function statusTagColor(status?: string): 'success' | 'warning' | 'danger' | 'default' {
  if (status === 'ACTIVE') return 'success'
  if (status === 'PENDING_RECOVERY') return 'warning'
  if (status === 'REBIND_REQUIRED') return 'danger'
  return 'default'
}

function closeDialog() {
  if (!dialog.value) return
  // Halo 的弹窗需先以不可见状态挂载，关闭后换实例，隔离延迟的 close。
  dialog.value = undefined
  dialogKey.value++
}

function clearDetails() {
  request?.abort()
  request = undefined
  loading.value = false
  details.value = undefined
  page.value = 1
  closeDialog()
}

async function load() {
  clearDetails()
  const p = props.provider?.id
  if (!p) return
  // 每次加载独有的控制器也标识请求代次，兼容不响应取消的客户端。
  const current = new AbortController()
  request = current
  const { signal } = current
  const isCurrent = () => request === current && props.provider?.id === p
  loading.value = true
  try {
    const [accRes, denyRes] = await Promise.all([
      musicConsoleApi.listConsoleProviderAccounts({ p }, { signal }),
      musicConsoleApi.listConsoleDenylist({ p }, { signal }),
    ])
    if (!isCurrent()) return
    if (accRes.data.provider !== p) throw new Error('音源不匹配')
    details.value = { ...accRes.data, denylist: denyRes.data.items ?? [] }
  } catch (e) {
    if (!isCurrent()) return
    current.abort()
    Toast.error(formatApiError(e, '加载详情失败'))
  } finally {
    if (isCurrent()) {
      request = undefined
      loading.value = false
    }
  }
}

function handleMutated(source: Details) {
  if (details.value !== source || source.provider !== props.provider?.id) return
  void load()
  emit('mutated', source.provider)
}

async function verifyBinding(b: MusicAccountBindingAuditView) {
  const source = details.value
  const p = props.provider?.id
  if (!source || !p || source.provider !== p) return
  try {
    const { data } = await musicConsoleApi.verifyConsoleBinding({
      ...MUSIC_WRITE_HEADER,
      p,
      musicAdminVerifyBindingRequest: { bindingId: b.bindingId },
    })
    if (data.outcome === 'VALID') {
      Toast.success(data.message || '账号登录状态有效')
    } else if (data.outcome === 'INVALID') {
      Toast.error(data.message || '登录状态已失效')
    } else {
      Toast.warning(data.message || '暂无法验证，已保留原状态')
    }
    if (props.provider?.id === p) {
      await load()
    }
  } catch (e) {
    Toast.error(formatApiError(e, '验活失败，请稍后重试'))
  }
}

function openAction(
  row: MusicAccountBindingAuditView | MusicReservationAuditView,
  initialDeny = false,
) {
  const source = details.value
  if (dialog.value || !source || source.provider !== props.provider?.id) return
  const binding = 'bindingId' in row
  if (binding ? !bindings.value.includes(row) : !reservations.value.includes(row)) return
  dialog.value = {
    action: {
      providerId: source.provider,
      mode: binding ? 'revoke' : 'cancel-res',
      bindingId: binding ? row.bindingId : '',
      opId: binding ? '' : row.opId,
      ownerKey: row.ownerKey,
      label: binding ? row.profile?.nickname || row.accountId : row.ownerKey,
      initialDeny,
    },
  }
}

const actionEvents = computed(() => {
  const opened = dialog.value
  const source = details.value
  return {
    done() {
      if (opened?.action && dialog.value === opened && source) handleMutated(source)
    },
    close() {
      if (opened?.action && dialog.value === opened) closeDialog()
    },
  }
})

function unblock(entry: MusicDenylistEntryView) {
  const source = details.value
  if (dialog.value || !source || source.provider !== props.provider?.id) return
  if (!source.denylist.includes(entry)) return
  const { ownerKey } = entry
  const isCurrent = () =>
    dialog.value?.unblock?.confirm === confirm &&
    details.value === source &&
    props.provider?.id === source.provider
  const confirm = async () => {
    if (!isCurrent()) return
    try {
      await musicConsoleApi.removeConsoleDenylist({
        ...MUSIC_WRITE_HEADER,
        p: source.provider,
        musicRemoveDenylistRequest: { ownerKey },
      })
      if (!isCurrent()) return
      Toast.success('已移出')
      handleMutated(source)
    } catch (e) {
      if (isCurrent()) Toast.error(formatApiError(e, '操作失败'))
    }
  }
  dialog.value = { unblock: { ownerKey, confirm } }
}

function close() {
  clearDetails()
  emit('close')
}

function onEsc(e: KeyboardEvent) {
  if (e.key === 'Escape' && props.provider && !dialog.value) {
    close()
  }
}

watch([poolSub, query, statusFilter], () => {
  page.value = 1
})

function restoreFocus() {
  const target = previouslyFocused
  previouslyFocused = null
  if (target && target.isConnected && typeof target.focus === 'function') {
    target.focus()
  }
}

watch(
  () => props.provider?.id,
  (nextId, prevId) => {
    query.value = ''
    statusFilter.value = 'ALL'
    poolSub.value = 'bindings'
    tab.value = 'accounts'
    size.value = 10
    void load()
    if (nextId && !prevId) {
      previouslyFocused =
        document.activeElement instanceof HTMLElement ? document.activeElement : null
      void nextTick(() => {
        drawerRef.value?.focus()
      })
    } else if (!nextId && prevId) {
      restoreFocus()
    }
  },
  { immediate: true },
)

onMounted(() => window.addEventListener('keydown', onEsc))
onBeforeUnmount(() => {
  clearDetails()
  restoreFocus()
  window.removeEventListener('keydown', onEsc)
})
</script>

<template>
  <Transition name="wb-drawer">
    <div
      v-if="props.provider"
      class="music-scope wb-drawer-mask"
      data-halo-overlay
      @click.self="close"
    >
      <aside
        ref="drawerRef"
        class="wb-drawer"
        role="dialog"
        aria-modal="true"
        tabindex="-1"
        :aria-label="props.provider.displayName"
      >
        <header class="wb-drawer-head">
          <div class="wb-row">
            <span
              class="wb-glyph"
              :style="{ backgroundColor: props.provider.badge.color }"
            >
              {{ props.provider.badge.glyph }}
            </span>
            <div class="wb-stack" style="gap: 0.1rem">
              <strong style="font-size: 0.9375rem">{{ props.provider.displayName }}</strong>
              <span class="wb-soft">{{ formatAccessModel(props.provider.accessModel) }}</span>
            </div>
          </div>
          <div class="wb-row">
            <button
              type="button"
              class="wb-icon-btn"
              title="刷新"
              aria-label="刷新"
              @click="load"
            >
              <RiRefreshLine />
            </button>
            <button
              type="button"
              class="wb-icon-btn"
              title="关闭"
              aria-label="关闭抽屉"
              @click="close"
            >
              <RiCloseLine />
            </button>
          </div>
        </header>

        <div class="wb-drawer-tabs">
          <VTabbar
            :active-id="tab"
            :items="drawerTabs"
            variant="outline"
            @update:active-id="(id) => (tab = id as 'accounts' | 'metrics')"
          />
        </div>

        <div class="wb-drawer-body">
          <slot name="playback" />
          <VLoading v-if="loading" />

          <!-- Tab 1: 账号池 -->
          <template v-else-if="tab === 'accounts'">
            <div class="wb-row wb-row--between">
              <div class="wb-row">
                <button
                  type="button"
                  class="wb-filter-chip"
                  :class="{ 'wb-filter-chip--on': poolSub === 'bindings' }"
                  @click="poolSub = 'bindings'"
                >
                  已绑 {{ bindings.length }}
                </button>
                <button
                  type="button"
                  class="wb-filter-chip"
                  :class="{ 'wb-filter-chip--on': poolSub === 'reservations' }"
                  @click="poolSub = 'reservations'"
                >
                  占位 {{ reservations.length }}
                </button>
                <button
                  type="button"
                  class="wb-filter-chip"
                  :class="{ 'wb-filter-chip--on': poolSub === 'denylist' }"
                  @click="poolSub = 'denylist'"
                >
                  黑名单 {{ denylist.length }}
                </button>
              </div>
              <select
                v-if="poolSub === 'bindings' && showSearch"
                v-model="statusFilter"
                class="wb-select-sm"
                aria-label="状态筛选"
              >
                <option value="ALL">全部</option>
                <option value="ACTIVE">有效</option>
                <option value="PENDING_RECOVERY">恢复中</option>
                <option value="REBIND_REQUIRED">已失效</option>
              </select>
            </div>

            <input
              v-if="showSearch"
              v-model="query"
              type="search"
              class="wb-input"
              placeholder="筛选用户、昵称或原因…"
              aria-label="筛选记录"
            />

            <template v-if="poolSub === 'bindings'">
              <div v-if="pagedBindings.length === 0" class="wb-quiet-empty">
                {{ query || statusFilter !== 'ALL' ? '无匹配账号' : '暂无绑定账号' }}
              </div>
              <div v-else class="wb-list-rows" style="max-height: none">
                <div v-for="b in pagedBindings" :key="b.bindingId" class="wb-list-item wb-binding-row">
                  <div class="wb-row" style="flex: 1; min-width: 0">
                    <VAvatar
                      :src="b.profile?.avatarUrl || undefined"
                      :alt="b.profile?.nickname || b.ownerKey"
                      size="sm"
                      circle
                    />
                    <div class="wb-stack wb-trunc" style="gap: 0.15rem">
                      <div class="wb-row">
                        <span class="wb-trunc" style="font-size: 0.8125rem; font-weight: 500">
                          {{ b.profile?.nickname || b.accountId }}
                        </span>
                        <VTag size="sm" :color="statusTagColor(b.status)" dot>
                          {{ formatBindingStatus(b.status) }}
                        </VTag>
                      </div>
                      <div class="wb-binding-meta wb-soft">
                        <span class="wb-trunc">{{ b.ownerKey }}</span>
                        <span v-if="b.authFlowId">· {{ formatAuthFlowLabel(b.authFlowId) }}</span>
                        <span class="wb-num">· {{ formatDateTime(b.verifiedAt || b.boundAt) }}</span>
                      </div>
                    </div>
                  </div>
                  <div class="wb-row" style="flex-shrink: 0">
                    <VDropdown>
                      <button type="button" class="wb-icon-btn" aria-label="更多操作">
                        <RiMore2Fill />
                      </button>
                      <template #popper>
                        <VDropdownItem
                          v-if="props.provider?.operations?.includes('PROFILE')"
                          @click="verifyBinding(b)"
                        >
                          立即验活
                        </VDropdownItem>
                        <VDropdownItem
                          @click="openAction(b)"
                        >
                          强制解绑
                        </VDropdownItem>
                        <VDropdownItem
                          type="danger"
                          @click="openAction(b, true)"
                        >
                          强退并拉黑
                        </VDropdownItem>
                      </template>
                    </VDropdown>
                  </div>
                </div>
              </div>
            </template>

            <template v-else-if="poolSub === 'reservations'">
              <div v-if="pagedReservations.length === 0" class="wb-quiet-empty">
                {{ query ? '无匹配占位' : '暂无占位' }}
              </div>
              <div v-else class="wb-list-rows" style="max-height: none">
                <div v-for="r in pagedReservations" :key="r.opId" class="wb-list-item" style="padding: 0.55rem 0.625rem">
                  <div class="wb-stack wb-trunc" style="gap: 0.1rem">
                    <span class="wb-trunc" style="font-size: 0.8125rem">{{ r.ownerKey }}</span>
                    <span class="wb-soft wb-num">截止 {{ formatDateTime(r.slotDeadline) }}</span>
                  </div>
                  <VButton
                    size="xs"
                    color="danger"
                    @click="openAction(r)"
                  >
                    取消
                  </VButton>
                </div>
              </div>
            </template>

            <template v-else>
              <div v-if="pagedDenylist.length === 0" class="wb-quiet-empty">
                {{ query ? '无匹配记录' : '黑名单为空' }}
              </div>
              <div v-else class="wb-list-rows" style="max-height: none">
                <div v-for="d in pagedDenylist" :key="d.ownerKey" class="wb-list-item" style="padding: 0.55rem 0.625rem">
                  <div class="wb-stack wb-trunc" style="gap: 0.1rem">
                    <span class="wb-trunc" style="font-size: 0.8125rem">{{ d.ownerKey }}</span>
                    <span class="wb-soft wb-trunc">{{ d.reason || formatDateTime(d.deniedAt) }}</span>
                  </div>
                  <VButton size="xs" @click="unblock(d)">移出</VButton>
                </div>
              </div>
            </template>

            <VPagination
              v-if="currentFilteredCount > size"
              v-model:page="page"
              v-model:size="size"
              :total="currentFilteredCount"
              :size-options="[10, 20, 50]"
            />
          </template>

          <!-- Tab 2: 底层指标与能力（L3 专属） -->
          <template v-else>
            <div v-if="props.quota" class="wb-grid-2">
              <div class="wb-kpi">
                <div class="wb-row wb-soft">
                  <span>待删槽位</span>
                  <InfoTip text="含待回收与在用账号最坏撤权预留槽位。" placement="bottom" />
                </div>
                <span class="wb-kpi-val">
                  {{ props.quota.totalWorstCaseDeleteSlots }} / {{ props.quota.hardDeleteQueueCap }}
                </span>
                <div class="wb-bar">
                  <span
                    class="wb-bar-seg"
                    :class="slotPct > 80 ? 'wb-bar-seg--danger' : 'wb-bar-seg--accent'"
                    :style="{ width: `${slotPct}%` }"
                  />
                </div>
              </div>
              <div class="wb-kpi">
                <div class="wb-row wb-soft">
                  <span>池体积</span>
                  <InfoTip
                    :text="`撤权预留 ${formatBytes(props.quota.reservedRevokeBytes)} / 硬顶 ${formatBytes(props.quota.maxPoolBytes)}`"
                    placement="bottom"
                  />
                </div>
                <span class="wb-kpi-val">{{ formatBytes(props.quota.serializedBytes) }}</span>
                <div class="wb-bar">
                  <span
                    class="wb-bar-seg"
                    :class="bytePct > 80 ? 'wb-bar-seg--warn' : 'wb-bar-seg--ok'"
                    :style="{ width: `${bytePct}%` }"
                  />
                </div>
              </div>
            </div>

            <VDescription>
              <VDescriptionItem label="能力">
                <div class="wb-tags">
                  <template v-for="c in props.provider.capabilities" :key="c">
                    <VTag
                      v-if="c !== 'MEDIA_PROXY' || !props.provider.trackDelivery"
                      size="sm"
                    >
                      {{ formatCapability(c) }}
                    </VTag>
                  </template>
                  <ProviderAudioDelivery :provider="props.provider" />
                </div>
              </VDescriptionItem>
              <VDescriptionItem label="歌词">
                <span class="wb-mono">{{ props.provider.lyricFormats.join(' / ') || '—' }}</span>
              </VDescriptionItem>
              <VDescriptionItem label="游客预检">
                <span>{{ props.provider.supportsGuestPreflight ? '支持' : '不支持' }}</span>
              </VDescriptionItem>
              <VDescriptionItem v-if="props.quota" label="名额硬顶">
                <span class="wb-mono">{{ props.quota.maxAllowedBindings }}</span>
              </VDescriptionItem>
              <VDescriptionItem v-if="props.quota?.pendingSecretDeletes" label="待清理的登录信息">
                <span class="wb-mono">{{ props.quota.pendingSecretDeletes }}</span>
              </VDescriptionItem>
            </VDescription>
            <details v-if="props.quota" class="wb-soft">
              <summary>诊断信息</summary>
              <div class="wb-num">策略版本 {{ props.quota.policyVersion }} · 授权代次 {{ props.quota.authzEpoch }}</div>
            </details>
          </template>
        </div>

        <ProviderPoolActionModal
          :key="dialogKey"
          :target="dialog?.action ?? null"
          v-on="actionEvents"
        />
        <Teleport to="body">
          <VDialog
            :key="dialogKey"
            :visible="!!dialog?.unblock"
            title="移出黑名单"
            :description="dialog?.unblock ? `恢复 ${dialog.unblock.ownerKey} 绑定资格？` : ''"
            confirm-text="移出"
            cancel-text="取消"
            :on-confirm="dialog?.unblock?.confirm"
            @update:visible="(v: boolean) => { if (!v) closeDialog() }"
            @close="closeDialog"
          />
        </Teleport>
      </aside>
    </div>
  </Transition>
</template>
