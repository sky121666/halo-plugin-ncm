<script setup lang="ts">
import {
  Dialog,
  Toast,
  VAvatar,
  VButton,
  VDescription,
  VDescriptionItem,
  VDropdown,
  VDropdownDivider,
  VDropdownItem,
  VLoading,
  VPagination,
  VTabbar,
  VTag,
  vClosePopper,
} from '@halo-dev/components'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import RiAddLine from '~icons/ri/add-line'
import RiCloseLine from '~icons/ri/close-line'
import RiMore2Fill from '~icons/ri/more-2-fill'
import RiRefreshLine from '~icons/ri/refresh-line'
import RiShieldKeyholeLine from '~icons/ri/shield-keyhole-line'
import {
  formatApiError,
  formatBytes,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  type MusicAccountBindingAuditView,
  type MusicDenylistEntryView,
  type MusicNasServerView,
  type MusicProviderQuotaView,
  type MusicProviderView,
  type MusicReservationAuditView,
  type MusicShowcaseView,
} from '@/api'
import InfoTip from '@/components/InfoTip.vue'
import {
  formatAccessModel,
  formatBindingStatus,
  formatCapability,
  formatDateTime,
  formatHostHint,
} from '../musicLabels'
import ProviderPoolActionModal, { type PoolActionTarget } from './ProviderPoolActionModal.vue'
import ProviderServerModals from './ProviderServerModals.vue'

const props = defineProps<{
  provider: MusicProviderView | null
  quota: MusicProviderQuotaView | null
  initialTab?: 'accounts' | 'servers' | 'metrics'
  openNonce?: number
  refreshKey?: number
}>()

const emit = defineEmits<{
  close: []
  mutated: [providerId: string]
}>()

const loading = ref(false)
const tab = ref<'accounts' | 'servers' | 'metrics'>('accounts')
const userPickedTab = ref(false)
const poolSub = ref<'bindings' | 'reservations' | 'denylist'>('bindings')
const query = ref('')
const statusFilter = ref('ALL')
const page = ref(1)
const size = ref(10)

const bindings = ref<MusicAccountBindingAuditView[]>([])
const reservations = ref<MusicReservationAuditView[]>([])
const denylist = ref<MusicDenylistEntryView[]>([])
const servers = ref<MusicNasServerView[]>([])
const showcases = ref<MusicShowcaseView[]>([])

const createServerOpen = ref(false)
const editServer = ref<MusicNasServerView | null>(null)
const showcaseServerId = ref<string | null>(null)
const actionTarget = ref<PoolActionTarget | null>(null)

const isManaged = computed(() => props.provider?.serverModel === 'ADMIN_MANAGED_SERVER')
const supportsShowcase = computed(() => props.provider?.accessModel === 'ACCOUNT_ONLY_WITH_SHOWCASE')

const drawerTabs = computed(() => [
  { id: 'accounts', label: `账号 ${bindings.value.length}` },
  ...(isManaged.value ? [{ id: 'servers', label: `服务器 ${servers.value.length}` }] : []),
  { id: 'metrics', label: '指标' },
])

const showcaseMap = computed(() => {
  const m = new Map<string, MusicShowcaseView>()
  for (const s of showcases.value) m.set(s.serverId, s)
  return m
})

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

function dotClass(status?: string): string {
  if (status === 'ACTIVE') return 'wb-dot--ok'
  if (status === 'PENDING_RECOVERY') return 'wb-dot--warn'
  if (status === 'REBIND_REQUIRED') return 'wb-dot--danger'
  return ''
}

async function load() {
  const p = props.provider?.id
  if (!p) return
  loading.value = true
  try {
    const [accRes, denyRes] = await Promise.all([
      musicConsoleApi.listConsoleProviderAccounts({ p }),
      musicConsoleApi.listConsoleDenylist({ p }),
    ])
    bindings.value = accRes.data.bindings ?? []
    reservations.value = accRes.data.reservations ?? []
    denylist.value = denyRes.data.items ?? []
    servers.value = isManaged.value
      ? ((await musicConsoleApi.listConsoleNasServers({ p })).data.items ?? [])
      : []
    showcases.value = supportsShowcase.value
      ? ((await musicConsoleApi.getConsoleShowcase({ p })).data.items ?? [])
      : []
    if (
      isManaged.value &&
      !props.initialTab &&
      !userPickedTab.value &&
      servers.value.filter((s) => !s.retired).length === 0
    ) {
      tab.value = 'servers'
    }
  } catch (e) {
    Toast.error(formatApiError(e, '加载详情失败'))
  } finally {
    loading.value = false
  }
}

async function handleMutated() {
  await load()
  if (props.provider) emit('mutated', props.provider.id)
}

function retireServer(srv: MusicNasServerView) {
  if (!props.provider) return
  const pid = props.provider.id
  Dialog.warning({
    title: '永久退役服务器',
    description: `「${srv.displayName}」退役后立即阻断所有请求且 ID 不可复用。`,
    confirmType: 'danger',
    confirmText: '退役',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicConsoleApi.retireConsoleNasServer({
          ...MUSIC_WRITE_HEADER,
          p: pid,
          serverId: srv.serverId,
        })
        Toast.success('已退役')
        await handleMutated()
      } catch (e) {
        Toast.error(formatApiError(e, '退役失败'))
      }
    },
  })
}

function disableShowcase(serverId: string) {
  if (!props.provider) return
  const pid = props.provider.id
  Dialog.warning({
    title: '停用展柜',
    description: '停用后销毁展柜凭据，访客无法继续试听该服务器精选歌单。',
    confirmType: 'danger',
    confirmText: '停用',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicConsoleApi.deleteConsoleShowcase({
          ...MUSIC_WRITE_HEADER,
          p: pid,
          serverId,
        })
        Toast.success('已停用展柜')
        await handleMutated()
      } catch (e) {
        Toast.error(formatApiError(e, '停用失败'))
      }
    },
  })
}

function unblock(ownerKey: string) {
  if (!props.provider) return
  const pid = props.provider.id
  Dialog.info({
    title: '移出黑名单',
    description: `恢复 ${ownerKey} 绑定资格？`,
    confirmText: '移出',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await musicConsoleApi.removeConsoleDenylist({
          ...MUSIC_WRITE_HEADER,
          p: pid,
          musicRemoveDenylistRequest: { ownerKey },
        })
        Toast.success('已移出')
        await handleMutated()
      } catch (e) {
        Toast.error(formatApiError(e, '操作失败'))
      }
    },
  })
}

function onEsc(e: KeyboardEvent) {
  if (
    e.key === 'Escape' &&
    props.provider &&
    !createServerOpen.value &&
    !editServer.value &&
    !showcaseServerId.value &&
    !actionTarget.value
  ) {
    emit('close')
  }
}

watch([poolSub, query, statusFilter], () => {
  page.value = 1
})

watch(
  [() => props.provider?.id, () => props.openNonce],
  ([id]) => {
    query.value = ''
    statusFilter.value = 'ALL'
    poolSub.value = 'bindings'
    userPickedTab.value = false
    const wantTab = props.initialTab
    tab.value =
      wantTab === 'servers' && !isManaged.value ? 'accounts' : (wantTab ?? 'accounts')
    if (id) void load()
  },
  { immediate: true },
)

watch(
  () => props.refreshKey,
  (n) => {
    if (n && props.provider?.id) {
      void load()
    }
  },
)

onMounted(() => window.addEventListener('keydown', onEsc))
onBeforeUnmount(() => window.removeEventListener('keydown', onEsc))
</script>

<template>
  <Transition name="wb-drawer">
    <div
      v-if="props.provider"
      class="music-scope wb-drawer-mask"
      @click.self="emit('close')"
    >
      <aside class="wb-drawer" role="dialog" :aria-label="props.provider.displayName">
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
              @click="emit('close')"
            >
              <RiCloseLine />
            </button>
          </div>
        </header>

        <div class="wb-drawer-tabs">
          <VTabbar
            :active-id="tab"
            :items="drawerTabs"
            type="outline"
            @update:active-id="
              (id) => {
                userPickedTab = true
                tab = id as 'accounts' | 'servers' | 'metrics'
              }
            "
          />
        </div>

        <div class="wb-drawer-body">
          <VLoading v-if="loading && bindings.length === 0 && servers.length === 0" />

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
                <option value="ACTIVE">正常</option>
                <option value="PENDING_RECOVERY">恢复中</option>
                <option value="REBIND_REQUIRED">需重绑</option>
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
                <div v-for="b in pagedBindings" :key="b.bindingId" class="wb-list-item" style="padding: 0.55rem 0.625rem">
                  <div class="wb-row" style="flex: 1">
                    <VAvatar
                      :src="b.profile?.avatarUrl || undefined"
                      :alt="b.profile?.nickname || b.ownerKey"
                      size="sm"
                      circle
                    />
                    <div class="wb-stack wb-trunc" style="gap: 0.1rem">
                      <span class="wb-trunc" style="font-size: 0.8125rem; font-weight: 500">
                        {{ b.profile?.nickname || b.accountId }}
                      </span>
                      <span class="wb-soft wb-trunc">{{ b.ownerKey }}</span>
                    </div>
                  </div>
                  <div class="wb-row">
                    <span class="wb-soft wb-num">{{ formatDateTime(b.boundAt) }}</span>
                    <span
                      class="wb-dot"
                      :class="dotClass(b.status)"
                      :title="formatBindingStatus(b.status)"
                    />
                    <VDropdown>
                      <button type="button" class="wb-icon-btn" aria-label="更多操作">
                        <RiMore2Fill />
                      </button>
                      <template #popper>
                        <VDropdownItem
                          v-close-popper
                          @click="
                            actionTarget = {
                              mode: 'revoke',
                              providerId: props.provider!.id,
                              bindingId: b.bindingId,
                              ownerKey: b.ownerKey,
                              opId: '',
                              label: b.profile?.nickname || b.accountId,
                              initialDeny: false,
                            }
                          "
                        >
                          强制解绑
                        </VDropdownItem>
                        <VDropdownItem
                          v-close-popper
                          type="danger"
                          @click="
                            actionTarget = {
                              mode: 'revoke',
                              providerId: props.provider!.id,
                              bindingId: b.bindingId,
                              ownerKey: b.ownerKey,
                              opId: '',
                              label: b.profile?.nickname || b.accountId,
                              initialDeny: true,
                            }
                          "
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
                    <span class="wb-soft wb-num">{{ r.flowId }} · 截止 {{ formatDateTime(r.slotDeadline) }}</span>
                  </div>
                  <VButton
                    size="xs"
                    type="danger"
                    @click="
                      actionTarget = {
                        mode: 'cancel-res',
                        providerId: props.provider!.id,
                        bindingId: '',
                        ownerKey: r.ownerKey,
                        opId: r.opId,
                        label: r.ownerKey,
                        initialDeny: false,
                      }
                    "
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
                  <VButton size="xs" @click="unblock(d.ownerKey)">移出</VButton>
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

          <!-- Tab 2: 托管 NAS 服务器 -->
          <template v-else-if="tab === 'servers'">
            <div class="wb-row wb-row--between">
              <span class="wb-soft">{{ servers.length }} 台</span>
              <VButton size="xs" type="secondary" @click="createServerOpen = true">
                <template #icon><RiAddLine /></template>
                注册
              </VButton>
            </div>

            <div v-if="servers.length === 0" class="wb-quiet-empty wb-stack" style="align-items: center">
              <span>尚未注册服务器</span>
              <VButton size="xs" type="secondary" @click="createServerOpen = true">
                <template #icon><RiAddLine /></template>
                注册服务器
              </VButton>
            </div>

            <div v-else class="wb-list-rows" style="max-height: none">
              <div v-for="srv in servers" :key="srv.serverId" class="wb-list-item" style="padding: 0.6rem 0.625rem">
                <div class="wb-stack wb-trunc" style="flex: 1; gap: 0.1rem">
                  <div class="wb-row">
                    <span class="wb-dot" :class="srv.retired ? '' : 'wb-dot--ok'" :title="srv.retired ? '已退役' : '运行中'" />
                    <span class="wb-trunc" style="font-size: 0.8125rem; font-weight: 500">
                      {{ srv.displayName }}
                    </span>
                  </div>
                  <span class="wb-soft wb-mono wb-trunc" :title="srv.baseUrl">
                    {{ formatHostHint(srv.baseUrl) }}
                  </span>
                </div>

                <div class="wb-row">
                  <span
                    v-if="srv.spkiSha256Pins.length > 0"
                    class="wb-row wb-soft wb-num"
                    :title="`TLS SPKI Pin ×${srv.spkiSha256Pins.length}`"
                    style="gap: 0.15rem"
                  >
                    <RiShieldKeyholeLine />{{ srv.spkiSha256Pins.length }}
                  </span>
                  <span class="wb-soft wb-num" title="最大并发流">{{ srv.maxConcurrentStreams }}流</span>
                  <VTag
                    v-if="supportsShowcase && showcaseMap.get(srv.serverId)?.active"
                    theme="primary"
                  >
                    展柜
                  </VTag>
                  <VDropdown v-if="!srv.retired">
                    <button type="button" class="wb-icon-btn" aria-label="服务器操作">
                      <RiMore2Fill />
                    </button>
                    <template #popper>
                      <VDropdownItem v-close-popper @click="editServer = srv">
                        编辑 / Pin
                      </VDropdownItem>
                      <VDropdownItem
                        v-if="supportsShowcase"
                        v-close-popper
                        @click="showcaseServerId = srv.serverId"
                      >
                        {{ showcaseMap.get(srv.serverId)?.active ? '更新展柜' : '启用展柜' }}
                      </VDropdownItem>
                      <VDropdownItem
                        v-if="supportsShowcase && showcaseMap.get(srv.serverId)?.active"
                        v-close-popper
                        type="danger"
                        @click="disableShowcase(srv.serverId)"
                      >
                        停用展柜
                      </VDropdownItem>
                      <VDropdownDivider />
                      <VDropdownItem v-close-popper type="danger" @click="retireServer(srv)">
                        永久退役
                      </VDropdownItem>
                    </template>
                  </VDropdown>
                </div>
              </div>
            </div>
          </template>

          <!-- Tab 3: 底层指标与能力（L3 专属） -->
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
                  <VTag v-for="c in props.provider.capabilities" :key="c">
                    {{ formatCapability(c) }}
                  </VTag>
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
              <VDescriptionItem v-if="props.quota" label="策略版本">
                <span class="wb-mono">v{{ props.quota.policyVersion }}</span>
              </VDescriptionItem>
              <VDescriptionItem v-if="props.quota" label="授权代次">
                <span class="wb-mono">{{ props.quota.authzEpoch }}</span>
              </VDescriptionItem>
              <VDescriptionItem v-if="props.quota" label="待删密钥">
                <span class="wb-mono">{{ props.quota.pendingSecretDeletes }}</span>
              </VDescriptionItem>
            </VDescription>
          </template>
        </div>

        <ProviderServerModals
          v-if="props.provider && isManaged"
          :provider="props.provider"
          v-model:create-open="createServerOpen"
          v-model:edit-server="editServer"
          v-model:showcase-server-id="showcaseServerId"
          @saved="handleMutated"
        />

        <ProviderPoolActionModal
          :target="actionTarget"
          @close="actionTarget = null"
          @done="handleMutated"
        />
      </aside>
    </div>
  </Transition>
</template>
