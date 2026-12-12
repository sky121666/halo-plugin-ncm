<script setup lang="ts">
import './consoleLayout.css'
import {
  Dialog,
  Toast,
  VAlert,
  VButton,
  VCard,
  VDescription,
  VDescriptionItem,
  VLoading,
  VModal,
  VSpace,
  VTag,
} from '@halo-dev/components'
import { isAxiosError } from 'axios'
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import RiArrowGoBackLine from '~icons/ri/arrow-go-back-line'
import RiCodeSSlashLine from '~icons/ri/code-s-slash-line'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import {
  formatApiError,
  formatBytes,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicPublicApi,
  type MusicAiStatusResponse,
  type MusicConfigDefaultsView,
  type MusicLibrarySyncConsoleStatusResponse,
  type MusicProviderView,
} from '@/api'
import { formatAudienceMode } from './musicLabels'

const router = useRouter()
const loading = ref(false)
const busy = ref(false)
const loadError = ref('')
const snapshotOpen = ref(false)

const aiStatus = ref<MusicAiStatusResponse | null>(null)
const providers = ref<MusicProviderView[]>([])
const siteDefaults = ref<MusicConfigDefaultsView | null>(null)
const libSyncStatus = ref<MusicLibrarySyncConsoleStatusResponse | null>(null)

const enabledCount = computed(() => providers.value.filter((p) => p.enabled).length)
const aiUsagePct = computed(() => {
  const s = aiStatus.value
  if (!s || s.dailyCallLimit <= 0) return 0
  return Math.min(100, Math.round((s.usedToday / s.dailyCallLimit) * 100))
})
const aiStateText = computed(() => {
  const s = aiStatus.value
  if (!s) return '—'
  if (!s.runtimePresent) return '未安装'
  if (!s.enabled) return '已关闭'
  return s.available ? '就绪' : '受限'
})
const snapshotJson = computed(() => JSON.stringify(siteDefaults.value?.config ?? {}, null, 2))
const configKeys = computed(() => Object.keys(siteDefaults.value?.config ?? {}).length)

async function loadStatus() {
  loading.value = true
  loadError.value = ''
  try {
    const [aiRes, provRes, cfgRes, libRes] = await Promise.all([
      musicPublicApi.getMusicAiStatus(),
      musicPublicApi.listMusicProviders(),
      musicPublicApi.getMusicConfigDefaults({ client: 'folia' }),
      musicConsoleApi.getConsoleLibrarySyncStatus().catch(() => null),
    ])
    aiStatus.value = aiRes.data
    providers.value = (provRes.data.items ?? []).slice().sort((a, b) => a.order - b.order)
    siteDefaults.value = cfgRes.data
    libSyncStatus.value = libRes?.data ?? null
  } catch (e) {
    loadError.value = formatApiError(e, '加载失败')
  } finally {
    loading.value = false
  }
}

function rollbackDefaults() {
  if (!siteDefaults.value?.hasPrevious) return
  const reviewedRevision = siteDefaults.value.revision
  Dialog.warning({
    title: '回滚默认偏好',
    description: `将从第 ${reviewedRevision} 版恢复到上一版。游客和未保存个人偏好的用户会看到更改。`,
    confirmType: 'danger',
    confirmText: '回滚',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        const { data } = await musicPublicApi.rollbackMusicConfigDefaults({
          ...MUSIC_WRITE_HEADER,
          client: 'folia',
          xMusicExpectedRevision: String(reviewedRevision),
        })
        siteDefaults.value = data
        Toast.success('已回滚')
      } catch (e) {
        if (isAxiosError(e) && e.response?.status === 409) {
          Toast.error('默认偏好已更新，请重新确认')
          await loadStatus()
        } else Toast.error(formatApiError(e, '回滚失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

onMounted(() => void loadStatus())
</script>

<template>
  <div class="music-scope wb-canvas wb-canvas--narrow">
    <VAlert
      v-if="loadError"
      type="error"
      title="加载失败"
      :description="loadError"
      closable
      @close="loadError = ''"
    />

    <VLoading v-if="loading && !aiStatus && providers.length === 0" />

    <template v-else>
      <div class="wb-kpi-grid">
        <div class="wb-kpi">
          <span class="wb-soft">启用音源</span>
          <span class="wb-kpi-val">{{ enabledCount }} / {{ providers.length }}</span>
        </div>
        <div class="wb-kpi">
          <span class="wb-soft">AI 底座</span>
          <div class="wb-row">
            <span
              class="wb-dot"
              :class="aiStatus?.available ? 'wb-dot--ok' : aiStatus?.runtimePresent ? 'wb-dot--warn' : ''"
            />
            <span class="wb-kpi-val">{{ aiStateText }}</span>
          </div>
        </div>
        <div class="wb-kpi">
          <span class="wb-soft">今日 AI</span>
          <span class="wb-kpi-val">
            {{ aiStatus?.usedToday ?? 0 }}/{{ aiStatus?.dailyCallLimit === 0 ? '∞' : (aiStatus?.dailyCallLimit ?? 0) }}
          </span>
          <div v-if="aiStatus && aiStatus.dailyCallLimit > 0" class="wb-bar" aria-hidden="true">
            <span
              class="wb-bar-seg"
              :class="aiUsagePct > 85 ? 'wb-bar-seg--danger' : 'wb-bar-seg--accent'"
              :style="{ width: `${aiUsagePct}%` }"
            />
          </div>
        </div>
        <div class="wb-kpi">
          <span class="wb-soft">默认偏好</span>
          <span class="wb-kpi-val">r{{ siteDefaults?.revision ?? 0 }}</span>
        </div>
      </div>

      <VCard :body-class="['wb-flush']">
        <template #header>
          <div class="wb-head">
            <span class="wb-title">运行概览</span>
            <VSpace spacing="xs">
              <VButton size="xs" @click="router.push({ name: 'MusicConsole' })">
                <template #icon><RiExternalLinkLine /></template>
                管理台
              </VButton>
              <button
                type="button"
                class="wb-icon-btn"
                title="刷新"
                aria-label="刷新状态"
                :disabled="loading"
                @click="loadStatus"
              >
                <RiRefreshLine />
              </button>
            </VSpace>
          </div>
        </template>

        <VDescription>
          <VDescriptionItem v-if="aiStatus" label="AI 模型">
            <span class="wb-mono">{{ aiStatus.modelName || '默认槽位' }}</span>
          </VDescriptionItem>
          <VDescriptionItem v-if="aiStatus" label="AI 范围">
            <VSpace spacing="xs">
              <span>{{ formatAudienceMode(aiStatus.audience) }}</span>
              <VTag v-for="r in aiStatus.allowedRoles" :key="r">{{ r }}</VTag>
            </VSpace>
          </VDescriptionItem>
          <VDescriptionItem v-if="libSyncStatus" label="资料库存储">
            <div class="wb-row wb-row--between" style="width: 100%">
              <div class="wb-row">
                <span
                  class="wb-dot"
                  :class="libSyncStatus.enabled ? 'wb-dot--ok' : ''"
                />
                <span>{{ libSyncStatus.enabled ? '已启用' : '已关闭' }}</span>
                <span class="wb-soft">· {{ formatAudienceMode(libSyncStatus.audience) }}</span>
              </div>
              <span class="wb-mono">
                {{ libSyncStatus.activeUsers }} 用户 · {{ formatBytes(libSyncStatus.totalUsedBytes) }}
                <span class="wb-soft">
                  （上限 {{ libSyncStatus.maxPlaylistsPerUser }} 歌单 / {{ libSyncStatus.maxLibraryKiBPerUser }} KiB）
                </span>
              </span>
            </div>
          </VDescriptionItem>
          <VDescriptionItem v-if="siteDefaults" label="站点偏好">
            <div class="wb-row wb-row--between" style="width: 100%">
              <span class="wb-mono">
                {{ siteDefaults.client }} · v{{ siteDefaults.schemaVersion }} · {{ configKeys }} 项
              </span>
              <VSpace spacing="xs">
                <VButton size="xs" @click="snapshotOpen = true">
                  <template #icon><RiCodeSSlashLine /></template>
                  快照
                </VButton>
                <VButton
                  size="xs"
                  :disabled="!siteDefaults.hasPrevious || busy"
                  :loading="busy"
                  @click="rollbackDefaults"
                >
                  <template #icon><RiArrowGoBackLine /></template>
                  回滚
                </VButton>
              </VSpace>
            </div>
          </VDescriptionItem>
        </VDescription>
      </VCard>
    </template>

    <VModal v-model:visible="snapshotOpen" :width="560" title="默认偏好快照">
      <div class="music-scope">
        <pre class="wb-code wb-mono">{{ snapshotJson }}</pre>
      </div>
      <template #footer>
        <VButton size="sm" @click="snapshotOpen = false">关闭</VButton>
      </template>
    </VModal>
  </div>
</template>
