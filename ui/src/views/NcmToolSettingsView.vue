<script setup lang="ts">
import { getNode, submitForm } from '@formkit/core'
import {
  IconArrowDownLine,
  IconExternalLinkLine,
  Toast,
  VAlert,
  VButton,
  VCard,
  VLoading,
  VStatusDot,
  VTabbar,
} from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { isAxiosError } from 'axios'
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ncmConsoleApiClient, ncmWrite } from '@/api'
import type { NcmToolConfig, NcmToolSettings } from '@/api/generated'
import {
  featuredRoute,
  musicPageSettingsRoute,
  musicPageUrl,
  toolSettingsSections,
  type ToolSettingsSection,
} from '@/consoleNavigation'
import { vKeyboardTabbar } from './console-tabbar'
import MiniPlayerPositionSettings from './MiniPlayerPositionSettings.vue'
import { registerSettingsDraft } from './settings-drafts'
import './console-settings.css'

const playerFormId = 'ncm-mini-player-settings'
const aiFormId = 'ncm-music-ai-settings'
const api = ncmConsoleApiClient.toolSettings
const route = useRoute()
const toolTabItems = toolSettingsSections.map(({ id, label }) => ({ id, label }))
const router = useRouter()
const activeSection = computed<ToolSettingsSection>(() =>
  typeof route.query.playlist === 'string'
    ? 'mini-player'
    : (toolSettingsSections.find(({ id }) => id === route.query.section)?.id ?? 'mini-player'),
)
const openedSections = ref(new Set<ToolSettingsSection>())
watch(
  activeSection,
  (section) => {
    openedSections.value.add(section)
  },
  { immediate: true },
)

function selectSection(value: string | number) {
  const section = toolSettingsSections.find((item) => item.id === value)?.id
  if (!section || section === activeSection.value) return
  void router.push({ query: { ...route.query, section, playlist: undefined } })
}

const saved = ref<NcmToolConfig>()
const draft = ref<NcmToolSettings>()
const musicPageEnabled = ref<boolean>()
const preset = ref<{ label: string; value: string }>()
const loading = ref(true)
const failed = ref(false)
const saving = ref<'miniPlayer' | 'ai'>()
const conflict = ref(false)
const saveError = ref<{ section: 'miniPlayer' | 'ai'; text: string }>()
const canManageFeatured = computed(() => utils.permission.has(['plugin:ncm:manage']))
const playlists = computed(() =>
  (saved.value?.playlists ?? []).map(({ id, title }) => ({ label: title, value: id })),
)
const presetTitle = computed(() =>
  draft.value?.miniPlayer.playlistId === preset.value?.value ? preset.value?.label : undefined,
)
const playerChanged = computed(() => {
  const next = draft.value?.miniPlayer
  const current = saved.value?.settings.miniPlayer
  return next?.enabled !== current?.enabled || next?.playlistId !== current?.playlistId
})
registerSettingsDraft(async () => {
  await Promise.all([getNode(playerFormId)?.settled, getNode(aiFormId)?.settled])
  return (
    playerChanged.value || JSON.stringify(draft.value?.ai) !== JSON.stringify(saved.value?.settings.ai)
  )
})

const needsPlaylist = computed(() => {
  const player = draft.value?.miniPlayer
  return !!player?.enabled && !playlists.value.some(({ value }) => value === player.playlistId)
})
const playerBlocked = computed(
  () =>
    playerChanged.value &&
    !!draft.value?.miniPlayer.enabled &&
    (needsPlaylist.value || musicPageEnabled.value === false),
)
const savedPlayerStatus = computed<{ state: 'success' | 'warning' | 'default'; text: string }>(
  () => {
    const player = saved.value?.settings.miniPlayer
    if (!player?.enabled) return { state: 'default', text: '已关闭' }
    if (musicPageEnabled.value === false) return { state: 'warning', text: '已暂停 · 音乐页关闭' }
    if (!playlists.value.some(({ value }) => value === player.playlistId)) {
      return { state: 'warning', text: '已暂停 · 歌单不可用' }
    }
    if (musicPageEnabled.value === undefined) return { state: 'warning', text: '音乐页状态待确认' }
    return { state: 'success', text: '已启用' }
  },
)

async function load() {
  loading.value = true
  failed.value = false
  conflict.value = false
  saveError.value = undefined
  preset.value = undefined
  try {
    const [{ data }, musicPage] = await Promise.all([
      api.getNcmToolSettings(),
      ncmConsoleApiClient.frontstageSettings.getNcmFrontstageSettings().catch(() => undefined),
    ])
    saved.value = data
    draft.value = {
      ai: { ...data.settings.ai, allowedRoles: [...data.settings.ai.allowedRoles] },
      miniPlayer: { ...data.settings.miniPlayer },
    }
    musicPageEnabled.value = musicPage?.data.settings.enabled
    const requested = route.query.playlist
    if (typeof requested === 'string') {
      const choice = playlists.value.find(({ value }) => value === requested)
      if (choice) {
        draft.value.miniPlayer.playlistId = choice.value
        preset.value = choice
      }
      void router.replace({
        query: { ...route.query, section: 'mini-player', playlist: undefined },
      })
    }
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

async function save(section: 'miniPlayer' | 'ai') {
  if (!saved.value || !draft.value || saving.value || conflict.value) return
  if (section === 'miniPlayer' && playerBlocked.value) return

  saving.value = section
  saveError.value = undefined
  try {
    const { data } = await api.updateNcmToolSettings({
      ...ncmWrite,
      ncmToolConfig: {
        ...saved.value,
        settings: { ...saved.value.settings, [section]: draft.value[section] },
      },
    })
    saved.value = data
    if (section === 'miniPlayer') {
      draft.value.miniPlayer = { ...data.settings.miniPlayer }
      preset.value = undefined
      Toast.success('已保存站点小播放器')
    } else {
      draft.value.ai = { ...data.settings.ai, allowedRoles: [...data.settings.ai.allowedRoles] }
      Toast.success('已保存音乐 AI')
    }
  } catch (error) {
    const status = isAxiosError(error) ? error.response?.status : undefined
    conflict.value = status === 409
    if (!conflict.value) {
      const fallback =
        section === 'miniPlayer' ? '小播放器保存失败，请重试。' : '音乐 AI 保存失败，请重试。'
      const invalid =
        section === 'miniPlayer'
          ? '请检查音乐页是否开启，以及所选歌单是否仍可公开访问。'
          : '请检查音乐 AI 的使用范围。'
      saveError.value = { section, text: status === 400 ? invalid : fallback }
    }
  } finally {
    saving.value = undefined
  }
}

onMounted(load)
</script>

<template>
  <section class="min-w-0 space-y-4" aria-label="工具设置">
    <VLoading v-if="loading" />
    <VAlert v-else-if="failed" type="error" title="工具设置读取失败" :closable="false">
      <template #actions><VButton size="sm" @click="load">重试</VButton></template>
    </VAlert>
    <template v-else-if="draft">
      <VCard class="min-w-0">
        <template #header>
          <div class="ncm-settings-heading">
            <VTabbar
              v-keyboard-tabbar
              :active-id="activeSection"
              :items="toolTabItems"
              aria-label="工具设置分区"
              class="ncm-settings-tabs min-w-0"
              type="pills"
              @update:active-id="selectSection"
            />
            <VStatusDot
              v-if="activeSection === 'mini-player'"
              :state="savedPlayerStatus.state"
              :text="savedPlayerStatus.text"
            />
          </div>
        </template>

        <VAlert
          v-if="conflict"
          type="warning"
          title="工具设置已在别处更新"
          description="载入最新设置后再继续编辑。"
          :closable="false"
          class="mb-4"
        >
          <template #actions><VButton size="sm" @click="load">载入最新设置</VButton></template>
        </VAlert>

        <FormKit
          v-if="openedSections.has('mini-player')"
          v-show="activeSection === 'mini-player'"
          :id="playerFormId"
          type="form"
          :actions="false"
          :disabled="!!saving"
          form-class="$reset ncm-settings-fields"
          @submit="save('miniPlayer')"
        >
          <VAlert
            v-if="musicPageEnabled === false"
            type="info"
            title="请先开启音乐页"
            description="音乐页开启后，主题页面才能显示小播放器。"
            :closable="false"
          >
            <template #actions>
              <VButton size="sm" :route="musicPageSettingsRoute">设置音乐页</VButton>
            </template>
          </VAlert>
          <VAlert
            v-else-if="!playlists.length"
            type="info"
            title="暂无可用的精选歌单"
            description="发布一张访客可访问的歌单后，即可用作小播放器歌单。"
            :closable="false"
          >
            <template v-if="canManageFeatured" #actions>
              <VButton size="sm" :route="featuredRoute">管理精选歌单</VButton>
            </template>
          </VAlert>
          <p v-if="presetTitle && playerChanged" class="text-sm text-gray-600" role="status">
            已带入「{{ presetTitle }}」。{{
              draft.miniPlayer.enabled ? '保存后切换播放歌单。' : '开启小播放器并保存后生效。'
            }}
          </p>
          <FormKit
            v-model="draft.miniPlayer.enabled"
            type="switch"
            name="miniPlayerEnabled"
            label="在主题页面显示小播放器"
            help="与音乐页共用播放队列。"
            :disabled="
              !draft.miniPlayer.enabled && (musicPageEnabled === false || !playlists.length)
            "
          />
          <FormKit
            v-if="playlists.length && (draft.miniPlayer.enabled || preset)"
            v-model="draft.miniPlayer.playlistId"
            type="select"
            name="miniPlayerPlaylist"
            label="播放歌单"
            :options="playlists"
            placeholder="选择已发布的精选歌单"
            searchable
            preserve
          />
          <p v-if="playlists.length && needsPlaylist" class="text-sm text-gray-600" role="status">
            请选择一张可公开访问的歌单。
          </p>
          <VAlert
            v-if="saveError?.section === 'miniPlayer'"
            type="error"
            :title="saveError.text"
            :closable="false"
          />
        </FormKit>

        <FormKit
          v-if="openedSections.has('music-ai')"
          v-show="activeSection === 'music-ai'"
          :id="aiFormId"
          type="form"
          :actions="false"
          :disabled="!!saving"
          form-class="$reset ncm-settings-fields"
          @submit="save('ai')"
        >
          <FormKit
            v-model="draft.ai.enabled"
            type="switch"
            name="aiEnabled"
            label="启用音乐 AI"
            help="为歌词分词、为歌曲生成配色，使用 AI Foundation 的默认语言模型。"
          />
          <FormKit
            v-if="draft.ai.enabled"
            v-model="draft.ai.audience"
            type="radio"
            name="aiAudience"
            label="使用范围"
            fieldset-class="$reset min-w-0 border-0 p-0"
            legend-class="$reset mb-2 block text-sm font-medium text-gray-700"
            options-class="$reset ncm-settings-options"
            preserve
            :options="[
              { label: '所有已登录账号', value: 'signed-in' },
              { label: '仅指定角色', value: 'roles' },
            ]"
          />
          <FormKit
            v-if="draft.ai.enabled && draft.ai.audience === 'roles'"
            v-model="draft.ai.allowedRoles"
            type="roleSelect"
            name="aiAllowedRoles"
            label="允许使用的角色"
            multiple
            searchable
            preserve
            :excluded-names="[
              'anonymous',
              'authenticated',
              'role-template-ncm-public',
              'role-template-ncm-personal',
            ]"
            placeholder="搜索或选择 Halo 角色"
            help="拥有任一所选角色的登录用户可使用。"
          />
          <details class="ncm-settings-disclosure">
            <summary class="text-sm font-medium">
              音乐页里的 AI 入口 <IconArrowDownLine aria-hidden="true" />
            </summary>
            <dl class="ncm-ai-guide py-3 text-sm">
              <div>
                <dt class="font-medium">歌词分词</dt>
                <dd>自动分词在「设置 → 歌词 → 分词 → 自动 AI 分词」。</dd>
                <dd>单曲分词可通过 Ctrl / ⌘ + K 搜索「歌词分词调整」，选择「AI 分词」。</dd>
              </div>
              <div>
                <dt class="font-medium">歌曲配色</dt>
                <dd>自动生成在「设置 → 外观 → 歌曲主题」中选择「AI 推断」。</dd>
                <dd>单曲配色在「播放页 → 右侧控制面板 → 控制 → 生成 AI 主题」。</dd>
              </div>
            </dl>
          </details>
          <VAlert
            v-if="saveError?.section === 'ai'"
            type="error"
            :title="saveError.text"
            :closable="false"
          />
        </FormKit>

        <template #footer>
          <div class="ncm-settings-actions">
            <template v-if="activeSection === 'mini-player'">
              <a
                v-if="savedPlayerStatus.state === 'success'"
                :href="'/?ncm-player-revision=' + saved?.revision"
                target="_blank"
                rel="noopener"
                class="ncm-settings-action-link"
              >
                查看站点 <IconExternalLinkLine aria-hidden="true" />
              </a>
              <VButton
                type="secondary"
                :loading="saving === 'miniPlayer'"
                :disabled="!!saving || conflict || playerBlocked"
                @click="submitForm(playerFormId)"
              >
                保存小播放器
              </VButton>
            </template>
            <template v-else>
              <a
                v-if="musicPageEnabled"
                :href="musicPageUrl"
                target="_blank"
                rel="noopener"
                class="ncm-settings-action-link"
              >
                查看音乐页 <IconExternalLinkLine aria-hidden="true" />
              </a>
              <VButton
                type="secondary"
                :loading="saving === 'ai'"
                :disabled="!!saving || conflict"
                @click="submitForm(aiFormId)"
              >
                保存音乐 AI
              </VButton>
            </template>
          </div>
        </template>
      </VCard>

      <MiniPlayerPositionSettings
        v-if="openedSections.has('mini-player')"
        v-show="activeSection === 'mini-player'"
      />
    </template>
  </section>
</template>

<style scoped>
.ncm-ai-guide {
  display: grid;
  gap: 0.75rem;
}

.ncm-ai-guide dd {
  margin-top: 0.25rem;
  color: #4b5563;
  overflow-wrap: anywhere;
}
</style>
