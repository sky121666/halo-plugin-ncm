<script setup lang="ts">
import type { NetworkDraft } from '@/api/networkSettings'
import { validProxyAddress } from './networkProxyAddress'

const draft = defineModel<NetworkDraft>('draft', { required: true })
defineProps<{ busy: boolean }>()

const quotas = [
  { key: 'rateLimitPublic', label: '公开请求（次 / IP / 分钟）', min: 0, max: 1073741823 },
  { key: 'rateLimitUser', label: '个人请求（次 / 用户 / 分钟）', min: 0, max: 1073741823 },
  { key: 'musicSearchPerMinute', label: '音乐页搜索（次 / IP / 分钟）', min: 1, max: 600 },
  { key: 'musicSuggestPerMinute', label: '音乐页搜索联想（次 / IP / 分钟）', min: 1, max: 600 },
] as const
const caches = [
  { key: 'apiCacheSeconds', label: '通用公开接口缓存（秒）', min: 0, help: '0 表示关闭缓存。' },
  {
    key: 'siteContentCacheSeconds',
    label: '音乐页与主题查询缓存（秒）',
    min: 60,
    help: '最短 60 秒。',
  },
] as const

function selectAuth(draft: NetworkDraft, mode: NetworkDraft['proxyAuth']) {
  draft.proxyAuth = mode
  if (mode !== 'REPLACE') {
    draft.username = ''
    draft.password = ''
  }
}

function changeProxy(draft: NetworkDraft, address: string | undefined) {
  draft.proxy = address ?? ''
  if (!draft.proxy.trim()) selectAuth(draft, 'NONE')
}
</script>

<template>
  <fieldset class="ncm-native-fieldset" :disabled="busy">
    <legend>连接网易云服务</legend>
    <FormKit
      :model-value="draft.proxy"
      type="text"
      name="proxy"
      label="出站代理地址"
      placeholder="http://proxy:7890"
      help="留空时直连。支持 HTTP 和 SOCKS，私网或认证代理须在部署环境的允许名单中。"
      maxlength="2048"
      validation="validProxyAddress"
      validation-visibility="dirty"
      :validation-rules="{ validProxyAddress }"
      :validation-messages="{ validProxyAddress: '请输入有效的 HTTP 或 SOCKS 代理地址。' }"
      @update:model-value="changeProxy(draft, $event)"
    />
    <template v-if="draft.proxy.trim() || draft.canKeep">
      <FormKit
        :model-value="draft.proxyAuth"
        type="select"
        name="proxyAuth"
        label="代理认证"
        :options="[
          { label: '无认证', value: 'NONE' },
          ...(draft.canKeep ? [{ label: '保留现有凭据', value: 'KEEP' }] : []),
          ...(draft.proxy.trim()
            ? [{ label: draft.canKeep ? '更换账号和密码' : '设置账号和密码', value: 'REPLACE' }]
            : []),
        ]"
        :help="draft.proxyAuth === 'KEEP' ? '更改代理目标时，请重新填写凭据。' : undefined"
        @update:model-value="selectAuth(draft, $event)"
      />
      <template v-if="draft.proxyAuth === 'REPLACE'">
        <FormKit
          v-model="draft.username"
          type="text"
          name="username"
          label="代理账号"
          autocomplete="off"
          maxlength="255"
          validation="required"
        />
        <FormKit
          v-model="draft.password"
          type="password"
          name="password"
          label="代理密码"
          autocomplete="new-password"
          maxlength="1024"
          validation="required"
        />
      </template>
    </template>
  </fieldset>
  <fieldset class="ncm-native-fieldset" :disabled="busy">
    <legend>访客 IP</legend>
    <FormKit
      v-model="draft.trustProxyHeaders"
      type="switch"
      name="trustProxyHeaders"
      label="使用代理转发的访客 IP"
    />
    <template v-if="draft.trustProxyHeaders">
      <FormKit
        v-model="draft.trustedProxies"
        type="textarea"
        name="trustedProxies"
        label="可信代理 IP 或网段"
        maxlength="4096"
        help="填写与 Halo 直连的反向代理 IP 或 CIDR，以逗号或换行分隔。留空时仅信任本机环回地址。"
      />
      <FormKit
        v-model="draft.proxyHops"
        type="number"
        number="float"
        name="proxyHops"
        label="反向代理层数"
        min="1"
        max="5"
        step="1"
        validation="required|between:1,5|matches:/^\d+$/"
        help="仅经 Nginx 时填 1，经 CDN 和 Nginx 时填 2。"
      />
    </template>
  </fieldset>
  <fieldset class="ncm-native-fieldset" :disabled="busy">
    <legend>请求额度</legend>
    <FormKit
      v-for="field in quotas"
      :key="field.key"
      v-model="draft[field.key]"
      type="number"
      number="float"
      :name="field.key"
      :label="field.label"
      :min="field.min"
      :max="field.max"
      step="1"
      :validation="[['required'], ['between', field.min, field.max], ['matches', /^\d+$/]]"
      :help="field.min === 0 ? '0 关闭该项额度，站点级保护仍生效。' : undefined"
    />
  </fieldset>
  <fieldset class="ncm-native-fieldset" :disabled="busy">
    <legend>缓存</legend>
    <FormKit
      v-for="field in caches"
      :key="field.key"
      v-model="draft[field.key]"
      type="number"
      number="float"
      :name="field.key"
      :label="field.label"
      :min="field.min"
      :max="2147483647"
      step="1"
      :validation="[['required'], ['between', field.min, 2147483647], ['matches', /^\d+$/]]"
      :help="field.help"
    />
  </fieldset>
</template>
