<script setup lang="ts">
import '../views/consoleLayout.css'
import { VAlert, VButton, VCard, VSpace, VTag } from '@halo-dev/components'
import { NodeViewWrapper, type NodeViewProps } from '@halo-dev/richtext-editor'
import { computed, onMounted, reactive, ref } from 'vue'
import { musicPublicApi, type MusicProviderView } from '@/api'
import {
  buildSharePath,
  decodeResourceRef,
  encodeResourceRef,
  type ResourceKind,
} from '@/api/resourceRef'
import { formatResourceKind } from '../views/musicLabels'

const props = defineProps<NodeViewProps>()
const providers = ref<MusicProviderView[]>([])
const editing = ref(!props.node.attrs.encodedRef && !props.node.attrs.legacyId)
const err = ref('')

const form = reactive({
  provider: String(props.node.attrs.provider || 'netease'),
  serverId: String(props.node.attrs.serverId || ''),
  kind: ((props.node.attrs.kind as ResourceKind) || 'TRACK') as ResourceKind,
  itemId: String(props.node.attrs.itemId || props.node.attrs.legacyId || ''),
  title: String(props.node.attrs.title || ''),
})

const providerOptions = computed(() =>
  providers.value.map((p) => ({ value: p.id, label: p.displayName })),
)

const displayProviderName = computed(() => {
  const id = String(props.node.attrs.provider || 'netease')
  return providers.value.find((p) => p.id === id)?.displayName || id
})

const kindOptions = [
  { value: 'TRACK', label: '单曲' },
  { value: 'PLAYLIST', label: '歌单' },
  { value: 'ALBUM', label: '专辑' },
]

const needsServerId = computed(() => {
  const matched = providers.value.find((p) => p.id === form.provider)
  return matched ? matched.serverModel === 'ADMIN_MANAGED_SERVER' : false
})

onMounted(async () => {
  if (props.node.attrs.encodedRef && !form.itemId) {
    try {
      const parsed = decodeResourceRef(String(props.node.attrs.encodedRef))
      form.provider = parsed.provider
      form.serverId = parsed.serverId ?? ''
      form.kind = parsed.kind
      form.itemId = parsed.itemId
    } catch {
      // keep existing node attrs
    }
  }
  try {
    const { data } = await musicPublicApi.listMusicProviders()
    providers.value = (data.items ?? []).filter((p) => p.enabled)
  } catch {
    providers.value = []
  }
})

function apply() {
  err.value = ''
  const id = form.itemId.trim()
  const providerId = form.provider.trim()
  if (!providerId || !id) {
    err.value = '请填写音源和资源 ID'
    return
  }
  try {
    const refObj = {
      provider: providerId,
      serverId: form.serverId.trim() || null,
      kind: form.kind,
      itemId: id,
    }
    const encoded = encodeResourceRef(refObj)
    const href = buildSharePath(refObj)
    props.updateAttributes({
      encodedRef: encoded,
      provider: refObj.provider,
      serverId: refObj.serverId || '',
      kind: refObj.kind,
      itemId: refObj.itemId,
      title: form.title.trim() || `${refObj.provider}:${refObj.kind.toLowerCase()}:${refObj.itemId}`,
      href,
      legacyType: '',
      legacyId: '',
    })
    editing.value = false
  } catch (e) {
    err.value = e instanceof Error ? e.message : '编码 ResourceRef 失败'
  }
}
</script>

<template>
  <NodeViewWrapper as="div" class="music-card-node">
    <VCard :body-class="['!p-3']">
      <div v-if="!editing" class="music-card-node__row">
        <VSpace align="center">
          <VTag theme="default" rounded>
            {{ displayProviderName }} ·
            {{ formatResourceKind(String(node.attrs.kind || node.attrs.legacyType || 'TRACK')) }}
          </VTag>
          <strong>{{ node.attrs.title || node.attrs.itemId || node.attrs.legacyId }}</strong>
          <VTag v-if="node.attrs.legacyId" theme="default">旧版只读卡片</VTag>
        </VSpace>
        <VSpace>
          <VButton size="sm" @click="editing = true">编辑</VButton>
          <VButton size="sm" type="danger" @click="deleteNode">删除</VButton>
        </VSpace>
      </div>

      <FormKit
        v-else
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="apply"
      >
        <VSpace direction="column" align="stretch" spacing="sm">
          <VAlert v-if="err" type="error" :title="err" :closable="false" />
          <div class="music-card-node__grid">
            <FormKit
              v-if="providerOptions.length > 0"
              v-model="form.provider"
              type="select"
              name="provider"
              label="音源"
              :options="providerOptions"
              validation="required"
            />
            <FormKit
              v-else
              v-model="form.provider"
              type="text"
              name="provider"
              label="音源 ID"
              placeholder="如 netease"
              validation="required"
            />
            <FormKit
              v-model="form.kind"
              type="select"
              name="kind"
              label="资源类型"
              :options="kindOptions"
            />
            <FormKit
              v-model="form.itemId"
              type="text"
              name="itemId"
              label="原生 ID"
              placeholder="如 24381616"
              validation="required"
            />
            <FormKit
              v-model="form.title"
              type="text"
              name="title"
              label="回退标题"
              placeholder="留空自动生成"
            />
          </div>
          <FormKit
            v-if="needsServerId || form.serverId"
            v-model="form.serverId"
            type="text"
            name="serverId"
            label="NAS 服务器 ID (serverId)"
            placeholder="UUIDv4"
          />
          <VSpace>
            <VButton size="sm" type="secondary" @click="apply">确认插入</VButton>
            <VButton
              v-if="node.attrs.encodedRef || node.attrs.legacyId"
              size="sm"
              @click="editing = false"
            >
              取消
            </VButton>
          </VSpace>
        </VSpace>
      </FormKit>
    </VCard>
  </NodeViewWrapper>
</template>

<style scoped>
.music-card-node {
  margin: 0.75rem 0;
}

.music-card-node__row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.music-card-node__grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: 0.75rem;
  align-items: start;
}
</style>
