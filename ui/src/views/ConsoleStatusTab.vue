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
  VSpace,
  VStatusDot,
  VTag,
} from '@halo-dev/components'
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import RiArrowGoBackLine from '~icons/ri/arrow-go-back-line'
import RiExternalLinkLine from '~icons/ri/external-link-line'
import RiRefreshLine from '~icons/ri/refresh-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicPublicApi,
  type MusicAiStatusResponse,
  type MusicConfigDefaultsView,
  type MusicProviderView,
} from '@/api'
import { formatAudienceMode } from './musicLabels'

const router = useRouter()
const loading = ref(false)
const busy = ref(false)
const loadError = ref('')
const showSnapshot = ref(false)

const aiStatus = ref<MusicAiStatusResponse | null>(null)
const providers = ref<MusicProviderView[]>([])
const siteDefaults = ref<MusicConfigDefaultsView | null>(null)

const enabledCount = computed(() => providers.value.filter((p) => p.enabled).length)
const preflightCount = computed(() => providers.value.filter((p) => p.supportsGuestPreflight).length)
const managedCount = computed(
  () => providers.value.filter((p) => p.serverModel === 'ADMIN_MANAGED_SERVER').length,
)

const aiUsagePct = computed(() => {
  const s = aiStatus.value
  if (!s || s.dailyCallLimit <= 0) return 0
  return Math.min(100, Math.round((s.usedToday / s.dailyCallLimit) * 100))
})

const configKeyCount = computed(() => Object.keys(siteDefaults.value?.config ?? {}).length)

const snapshotJson = computed(() => JSON.stringify(siteDefaults.value?.config ?? {}, null, 2))

async function loadStatus() {
  loading.value = true
  loadError.value = ''
  try {
    const [aiRes, provRes, cfgRes] = await Promise.all([
      musicPublicApi.getMusicAiStatus(),
      musicPublicApi.listMusicProviders(),
      musicPublicApi.getMusicConfigDefaults({ client: 'folia' }),
    ])
    aiStatus.value = aiRes.data
    providers.value = (provRes.data.items ?? []).slice().sort((a, b) => a.order - b.order)
    siteDefaults.value = cfgRes.data
  } catch (e) {
    loadError.value = formatApiError(e, '加载运行状态失败')
  } finally {
    loading.value = false
  }
}

function rollbackDefaults() {
  if (!siteDefaults.value?.hasPrevious) return
  Dialog.warning({
    title: '回滚站点默认偏好',
    description: '将 /music 前台默认偏好恢复至上一已发布版本？',
    confirmType: 'danger',
    confirmText: '确认回滚',
    cancelText: '取消',
    onConfirm: async () => {
      busy.value = true
      try {
        const { data } = await musicPublicApi.rollbackMusicConfigDefaults({
          ...MUSIC_WRITE_HEADER,
          client: 'folia',
        })
        siteDefaults.value = data
        Toast.success('已回滚默认偏好')
      } catch (e) {
        Toast.error(formatApiError(e, '回滚失败'))
      } finally {
        busy.value = false
      }
    },
  })
}

function goTab(tab: string) {
  void router.push({
    name: 'PluginDetail',
    params: { name: 'plugin-ncm' },
    query: { tab },
  })
}

function goConsole() {
  void router.push({ name: 'MusicConsole' })
}

onMounted(() => {
  void loadStatus()
})
</script>

<template>
  <div class="music-scope" style="display: flex; flex-direction: column; gap: 0.875rem; padding: 1rem">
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
      <div class="music-toolbar-group" style="justify-content: space-between">
        <span class="music-muted">只读运行态与诊断快照；常规配置请前往各设置页签。</span>
        <VSpace>
          <VButton size="sm" @click="goConsole">
            <template #icon><RiExternalLinkLine /></template>
            打开管理台
          </VButton>
          <VButton size="sm" :loading="loading" @click="loadStatus">
            <template #icon><RiRefreshLine /></template>
            刷新
          </VButton>
        </VSpace>
      </div>

      <!-- 1. 音源运行总览 -->
      <VCard :body-class="['!p-0']">
        <template #header>
          <div class="music-head-row">
            <span class="music-head-title">音源运行总览</span>
            <VButton size="xs" @click="goConsole">管理音源</VButton>
          </div>
        </template>
        <div class="music-body">
          <div class="music-metrics">
            <div class="music-metric">
              <span class="music-metric-label">已启用 / 已注册</span>
              <span class="music-metric-val">{{ enabledCount }} / {{ providers.length }}</span>
            </div>
            <div class="music-metric">
              <span class="music-metric-label">托管 NAS 音源</span>
              <span class="music-metric-val">{{ managedCount }}</span>
            </div>
            <div class="music-metric">
              <span class="music-metric-label">支持游客预检</span>
              <span class="music-metric-val">{{ preflightCount }}</span>
            </div>
          </div>
          <div class="music-tag-wrap">
            <VTag
              v-for="p in providers"
              :key="p.id"
              :theme="p.enabled ? 'primary' : 'default'"
            >
              {{ p.displayName }} · {{ p.enabled ? '已启用' : '已停用' }}
            </VTag>
          </div>
        </div>
      </VCard>

      <!-- 2. AI Foundation 运行态 -->
      <VCard v-if="aiStatus" :body-class="['!p-0']">
        <template #header>
          <div class="music-head-row">
            <div class="music-head-title">
              <span>AI 辅助运行态</span>
              <VStatusDot
                :state="aiStatus.available ? 'success' : aiStatus.runtimePresent ? 'warning' : 'default'"
                :text="aiStatus.available ? '可用' : !aiStatus.runtimePresent ? '未安装底座' : !aiStatus.enabled ? '未启用' : '额度已满或无权'"
              />
            </div>
            <VButton size="xs" @click="goTab('ai')">前往 AI 设置</VButton>
          </div>
        </template>

        <VDescription>
          <VDescriptionItem label="AI Foundation 底座">
            <span>{{ aiStatus.runtimePresent ? '已安装并就绪' : '未检测到（可选依赖）' }}</span>
          </VDescriptionItem>
          <VDescriptionItem label="功能开关">
            <span>{{ aiStatus.enabled ? '已启用' : '已关闭' }}</span>
          </VDescriptionItem>
          <VDescriptionItem label="语言模型">
            <span class="music-mono">{{ aiStatus.modelName || '默认语言模型槽位' }}</span>
          </VDescriptionItem>
          <VDescriptionItem label="允许范围">
            <VSpace spacing="xs">
              <span>{{ formatAudienceMode(aiStatus.audience) }}</span>
              <VTag v-for="role in aiStatus.allowedRoles" :key="role">{{ role }}</VTag>
            </VSpace>
          </VDescriptionItem>
          <VDescriptionItem label="今日全站用量">
            <div style="display: flex; flex-direction: column; gap: 0.35rem; min-width: 14rem">
              <span class="music-num">
                {{ aiStatus.usedToday }} / {{ aiStatus.dailyCallLimit === 0 ? '不限' : aiStatus.dailyCallLimit }}
              </span>
              <div v-if="aiStatus.dailyCallLimit > 0" class="music-progress" aria-hidden="true">
                <span
                  class="music-progress-seg"
                  :class="aiUsagePct > 85 ? 'music-progress-seg--danger' : 'music-progress-seg--accent'"
                  :style="{ width: `${aiUsagePct}%` }"
                />
              </div>
            </div>
          </VDescriptionItem>
        </VDescription>
      </VCard>

      <!-- 3. 音乐页站点默认偏好快照 -->
      <VCard v-if="siteDefaults" :body-class="['!p-0']">
        <template #header>
          <div class="music-head-row">
            <span class="music-head-title">音乐页站点默认偏好</span>
            <VSpace>
              <VButton
                size="xs"
                :disabled="!siteDefaults.hasPrevious || busy"
                :loading="busy"
                @click="rollbackDefaults"
              >
                <template #icon><RiArrowGoBackLine /></template>
                回滚上一版本
              </VButton>
              <VButton size="xs" @click="showSnapshot = !showSnapshot">
                {{ showSnapshot ? '收起快照' : '查看快照' }}
              </VButton>
            </VSpace>
          </div>
        </template>

        <VDescription>
          <VDescriptionItem label="客户端">
            <span class="music-mono">{{ siteDefaults.client }}</span>
          </VDescriptionItem>
          <VDescriptionItem label="配置版本">
            <span class="music-mono">
              r{{ siteDefaults.revision }} · schema v{{ siteDefaults.schemaVersion }}
            </span>
          </VDescriptionItem>
          <VDescriptionItem label="已发布字段数">
            <span class="music-num">{{ configKeyCount }} 项（不含个人私有字段）</span>
          </VDescriptionItem>
        </VDescription>

        <div v-if="showSnapshot" class="music-body" style="padding-top: 0">
          <pre class="music-code-box music-mono">{{ snapshotJson }}</pre>
        </div>
      </VCard>
    </template>
  </div>
</template>
