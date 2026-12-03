<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ncmConsoleApiClient, ncmWrite } from '@/api'
import type { NcmToolConfig, NcmToolAiSettings } from '@/api/generated'
import { getMusicAiModelReady } from '@/api/musicAiStatus'
import SettingsForm from '@/components/SettingsForm.vue'

type AiDraft = Omit<NcmToolAiSettings, 'dailyCallLimit'> & { dailyCallLimit: string }
const api = ncmConsoleApiClient.toolSettings
let snapshot: NcmToolConfig

function apply(data: NcmToolConfig) {
  snapshot = data
  const ai = data.settings.ai
  return {
    revision: data.revision,
    settings: { ...ai, dailyCallLimit: String(ai.dailyCallLimit ?? 100) },
  }
}

async function load() {
  return apply((await api.getNcmToolSettings()).data)
}

function dailyCallLimit(draft: AiDraft) {
  const limit = Number(draft.dailyCallLimit)
  if (/^\d+$/.test(draft.dailyCallLimit) && limit <= 2147483647) return limit
  if (!draft.enabled) return snapshot.settings.ai.dailyCallLimit ?? 100
  throw new Error('每日调用上限须为 0 至 2147483647 的整数')
}

async function save(revision: number, draft: AiDraft) {
  const { data } = await api.updateNcmToolSettings({
    ...ncmWrite,
    ncmToolConfig: {
      ...snapshot,
      revision,
      settings: { ...snapshot.settings, ai: { ...draft, dailyCallLimit: dailyCallLimit(draft) } },
    },
  })
  return apply(data)
}

const modelMessages = {
  checking: '正在检查默认语言模型…',
  ready: '默认语言模型已就绪',
  unavailable: '默认语言模型未就绪，请检查 AI Foundation 是否已启用并配置默认语言模型。',
  unknown: '无法读取模型状态，请重新检查。',
}
const modelStatus = ref<keyof typeof modelMessages>('checking')

async function checkModel() {
  modelStatus.value = 'checking'
  try {
    modelStatus.value = (await getMusicAiModelReady()) ? 'ready' : 'unavailable'
  } catch {
    modelStatus.value = 'unknown'
  }
}
onMounted(checkModel)
</script>

<template>
  <SettingsForm v-slot="{ draft, busy }" title="音乐 AI" :load="load" :save="save">
    <div class="flex flex-wrap items-center gap-2 text-sm">
      <span role="status">{{ modelMessages[modelStatus] }}</span>
      <button
        type="button"
        class="underline underline-offset-4"
        :disabled="modelStatus === 'checking'"
        @click="checkModel"
      >
        重新检查
      </button>
    </div>
    <FormKit
      v-model="draft.enabled"
      type="switch"
      name="enabled"
      label="启用音乐 AI"
      help="歌词分词和歌曲配色可能产生模型费用。"
      :disabled="busy"
    />
    <template v-if="draft.enabled">
      <FormKit
        v-model="draft.audience"
        type="radio"
        name="audience"
        label="使用范围"
        :options="[
          { label: '仅指定角色', value: 'roles' },
          { label: '所有已登录账号', value: 'signed-in' },
        ]"
        :disabled="busy"
      />
      <FormKit
        v-if="draft.audience === 'roles'"
        v-model="draft.allowedRoles"
        type="roleSelect"
        name="allowedRoles"
        label="允许使用的角色"
        help="拥有任一所选角色的用户可使用。留空时不向任何角色开放。"
        :multiple="true"
        :searchable="true"
        :excluded-names="[
          'anonymous',
          'authenticated',
          'role-template-ncm-public',
          'role-template-ncm-personal',
        ]"
        :disabled="busy"
      />
      <FormKit
        v-model="draft.dailyCallLimit"
        type="number"
        name="dailyCallLimit"
        label="全站每日调用上限"
        help="默认 100 次，0 表示不限。北京时间零点重置。"
        min="0"
        max="2147483647"
        step="1"
        :validation="[['required'], ['matches', /^\d+$/], ['max', 2147483647]]"
        :validation-messages="{ matches: '请输入非负整数' }"
        :disabled="busy"
      />
    </template>
  </SettingsForm>
</template>
