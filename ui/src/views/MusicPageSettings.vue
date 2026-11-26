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
  VTabbar,
} from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed, nextTick, onMounted, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { isAxiosError } from 'axios'
import { ncmConsoleApiClient, ncmWrite, siteAccountApi } from '@/api'
import type { NcmFrontstageConfig, NcmMusicPageMetadata } from '@/api/generated'
import { accountsRoute, featuredRoute, musicPageUrl } from '@/consoleNavigation'
import { vKeyboardTabbar } from './console-tabbar'
import { registerSettingsDraft } from './settings-drafts'
import './console-settings.css'

const formId = 'ncm-music-page-settings'
const api = ncmConsoleApiClient.frontstageSettings
type MusicPageForm = Omit<NcmFrontstageConfig, 'settings'> & {
  settings: NcmFrontstageConfig['settings'] & { metadata: Required<NcmMusicPageMetadata> }
}
const form = ref<MusicPageForm>()
const savedSettings = ref('')
const sections = [
  { id: 'page', label: '页面与分享' },
  { id: 'search', label: '搜索' },
  { id: 'explore', label: '探索' },
  { id: 'playback', label: '播放' },
]
const section = ref('page')
const shareOptions = ref<HTMLDetailsElement>()
const loading = ref(true)
const loadFailed = ref(false)
const saving = ref(false)
const saveError = ref('')
const conflict = ref(false)
const bound = ref<boolean>()
const canManageAccounts = computed(() => utils.permission.has(['plugin:ncm:account']))

registerSettingsDraft(async () => {
  await getNode(formId)?.settled
  const settings = form.value?.settings
  return !!settings && JSON.stringify(settings) !== savedSettings.value
})

function applySettings(data: NcmFrontstageConfig) {
  const metadata = data.settings.metadata
  form.value = {
    revision: data.revision,
    settings: {
      ...data.settings,
      metadata: {
        icon: metadata?.icon ?? '',
        iconSource: metadata?.iconSource ?? (metadata?.icon?.trim() ? 'custom' : 'site'),
        seoTitle: metadata?.seoTitle ?? '',
        shareImage: metadata?.shareImage ?? '',
      },
    },
  }
  savedSettings.value = JSON.stringify(form.value.settings)
}

async function showInvalidSection() {
  section.value = 'page'
  await nextTick()
  document
    .getElementById(formId)
    ?.querySelector<HTMLButtonElement>('.ncm-music-icon-field button')
    ?.focus()
}

async function load() {
  loading.value = true
  loadFailed.value = false
  saveError.value = ''
  conflict.value = false
  try {
    applySettings((await api.getNcmFrontstageSettings()).data)
  } catch {
    loadFailed.value = true
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!form.value || saving.value || conflict.value) return
  saving.value = true
  saveError.value = ''
  try {
    const settings = form.value.settings
    const { data } = await api.updateNcmFrontstageSettings({
      ...ncmWrite,
      ncmFrontstageConfig: {
        revision: form.value.revision,
        settings: {
          ...settings,
          metadata: { ...settings.metadata, icon: settings.metadata.icon ?? '' },
        },
      },
    })
    applySettings(data)
    Toast.success('已保存音乐页设置')
  } catch (error) {
    const status = isAxiosError(error) ? error.response?.status : undefined
    conflict.value = status === 409
    if (conflict.value) {
      saveError.value = '音乐页设置已在别处更新，请载入最新设置。'
    } else if (status === 400) {
      section.value = 'page'
      if (shareOptions.value) shareOptions.value.open = true
      saveError.value = '请检查图标和分享封面是否使用站内路径或 HTTP(S) 图片地址。'
    } else {
      saveError.value = '音乐页设置保存失败，请重试。'
    }
  } finally {
    saving.value = false
  }
}

onMounted(() => {
  void load()
  if (canManageAccounts.value) {
    void siteAccountApi
      .status()
      .then((account) => (bound.value = account.bound))
      .catch(() => undefined)
  }
})
</script>

<template>
  <section class="ncm-music-settings min-w-0" aria-label="音乐页设置">
    <VLoading v-if="loading" />
    <VAlert v-else-if="loadFailed" type="error" title="音乐页设置读取失败" :closable="false">
      <template #actions>
        <VButton size="sm" @click="load">重试</VButton>
      </template>
    </VAlert>

    <FormKit
      v-else-if="form"
      :id="formId"
      type="form"
      :actions="false"
      :disabled="saving"
      @submit="save"
      @submit-invalid="showInvalidSection"
    >
      <VCard class="min-w-0">
        <template #header>
          <div class="ncm-settings-heading">
            <VTabbar
              v-keyboard-tabbar
              :active-id="section"
              :items="sections"
              aria-label="音乐页设置分区"
              class="ncm-settings-tabs min-w-0"
              type="pills"
              @update:active-id="section = String($event)"
            />
          </div>
        </template>
        <div v-show="section === 'page'" class="ncm-settings-fields">
          <FormKit
            v-model="form.settings.enabled"
            type="switch"
            name="enabled"
            label="开启音乐页"
            help="控制音乐页 /music 的访问。"
          />
          <div class="ncm-music-identity ncm-settings-fields ncm-settings-group">
            <FormKit
              v-model="form.settings.title"
              type="text"
              name="title"
              label="音乐页名称"
              wrapper-class="$reset flex flex-col gap-2"
              label-class="$reset block text-sm font-medium text-gray-700"
              placeholder="网抑云"
              help="显示在音乐页左上角。"
            />
            <div class="ncm-settings-fields">
              <FormKit
                v-model="form.settings.metadata.iconSource"
                type="radio"
                name="iconSource"
                label="音乐页图标"
                fieldset-class="$reset min-w-0 border-0 p-0"
                legend-class="$reset mb-2 block text-sm font-medium text-gray-700"
                wrapper-class="$reset flex cursor-pointer items-center"
                options-class="$reset ncm-settings-options ncm-music-icon-options"
                :options="[
                  { label: '使用站点图标', value: 'site' },
                  { label: '自定义', value: 'custom' },
                ]"
              />
              <FormKit
                v-if="form.settings.metadata.iconSource === 'custom'"
                v-model="form.settings.metadata.icon"
                id="ncm-music-icon"
                type="attachment"
                name="icon"
                outer-class="ncm-music-icon-field"
                label="选择图标"
                :accepts="['image/*']"
                width="60px"
                aspect-ratio="1"
                validation="required"
                :validation-messages="{ required: '请选择自定义图标' }"
                preserve
              />
            </div>
          </div>
          <details ref="shareOptions" class="ncm-settings-disclosure">
            <summary class="text-sm font-medium">
              分享与搜索摘要 <IconArrowDownLine aria-hidden="true" />
            </summary>
            <div class="ncm-settings-fields py-3">
              <FormKit
                v-model="form.settings.metadata.seoTitle"
                type="text"
                name="seoTitle"
                label="搜索和分享标题"
                :placeholder="form.settings.title || '音乐'"
                help="用于首页浏览器标签、搜索结果和分享卡片。留空时使用音乐页名称。"
              />
              <FormKit
                v-model="form.settings.description"
                type="textarea"
                name="description"
                label="页面描述"
                help="用于搜索摘要和链接分享。"
                :rows="3"
              />
              <FormKit
                v-model="form.settings.metadata.shareImage"
                type="attachment"
                name="shareImage"
                label="首页分享封面"
                :accepts="['image/*']"
                width="144px"
                aspect-ratio="1.91 / 1"
                help="分享首页链接时使用。详情页优先使用自己的封面。"
              />
            </div>
          </details>
        </div>

        <div v-show="section === 'search'" class="ncm-settings-fields">
          <FormKit
            v-model="form.settings.searchEnabled"
            type="switch"
            name="searchEnabled"
            label="开放音乐搜索"
            help="可搜索歌曲、歌单、专辑和歌手。"
          />
          <div v-show="form.settings.searchEnabled" class="ncm-settings-fields">
            <FormKit
              v-model="form.settings.suggestEnabled"
              type="switch"
              name="suggestEnabled"
              label="搜索联想"
              help="输入关键词时显示候选词。"
            />
          </div>
        </div>

        <div v-show="section === 'explore'" class="ncm-settings-fields">
          <VAlert v-if="bound === false" type="info" title="站长账号尚未绑定" :closable="false">
            <template v-if="canManageAccounts" #actions>
              <VButton size="sm" :route="accountsRoute">管理站长账号</VButton>
            </template>
          </VAlert>
          <section class="ncm-settings-fields" aria-labelledby="ncm-public-content-heading">
            <div class="ncm-settings-heading">
              <div class="min-w-0">
                <h3 id="ncm-public-content-heading" class="text-sm font-medium">公开内容</h3>
                <p class="mt-1 text-sm text-gray-600">显示在音乐页的「探索」。</p>
              </div>
              <div v-if="canManageAccounts" class="ncm-settings-heading-actions">
                <RouterLink :to="featuredRoute" class="ncm-settings-action-link">
                  管理精选歌单
                </RouterLink>
              </div>
            </div>
            <FormKit
              v-model="form.settings.sitePlaylists"
              type="switch"
              name="sitePlaylists"
              label="站长的公开歌单"
              help="读取网易云账号下公开的歌单。精选歌单在独立列表发布。"
            />
            <FormKit
              v-model="form.settings.siteRank"
              type="switch"
              name="siteRank"
              label="站长的公开听歌排行"
              help="显示网易云允许游客查看的本周排行。"
            />
          </section>
          <section
            class="ncm-settings-fields ncm-settings-group"
            aria-labelledby="ncm-theme-access-heading"
          >
            <h3 id="ncm-theme-access-heading" class="text-sm font-medium">主题接入</h3>
            <FormKit
              v-model="form.settings.siteProfile"
              type="switch"
              name="siteProfile"
              label="开放站长资料"
              help="供主题或前端适配读取网易云昵称、头像等公开资料。"
            />
          </section>
        </div>

        <div v-show="section === 'playback'" class="ncm-settings-fields">
          <FormKit
            v-model="form.settings.resume"
            type="switch"
            name="resume"
            label="跨页自动续播"
            help="在同一标签页切换博客和音乐页时，接续正在播放的曲目。整页跳转需要浏览器允许自动播放。"
          />
        </div>

        <VAlert v-if="saveError" type="error" :title="saveError" :closable="false" class="mt-4">
          <template v-if="conflict" #actions>
            <VButton size="sm" @click="load">载入最新设置</VButton>
          </template>
        </VAlert>
        <template #footer>
          <div class="ncm-settings-actions">
            <a :href="musicPageUrl" target="_blank" rel="noopener" class="ncm-settings-action-link">
              查看音乐页 <IconExternalLinkLine aria-hidden="true" />
            </a>
            <VButton
              type="secondary"
              :loading="saving"
              :disabled="conflict"
              @click="submitForm(formId)"
            >
              保存音乐页设置
            </VButton>
          </div>
        </template>
      </VCard>
    </FormKit>
  </section>
</template>

<style scoped>
.ncm-music-identity {
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 18rem), 1fr));
  column-gap: 1.5rem;
  align-items: start;
}

.ncm-music-identity :deep(.ncm-music-icon-options) {
  min-height: 2.25rem;
  align-items: center;
}
</style>
