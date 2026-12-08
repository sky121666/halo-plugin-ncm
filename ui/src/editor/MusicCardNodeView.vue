<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NodeViewWrapper, type NodeViewProps } from '@halo-dev/richtext-editor'
import { musicApi, type ProviderDescriptor } from '@/api/musicClient'
import { buildSharePath, decodeResourceRef, encodeResourceRef, type ResourceKind } from '@/api/resourceRef'

const props = defineProps<NodeViewProps>()
const providers = ref<ProviderDescriptor[]>([])
const editing = ref(!props.node.attrs.encodedRef && !props.node.attrs.legacyId)
const provider = ref<string>(props.node.attrs.provider || 'netease')
const serverId = ref<string>(props.node.attrs.serverId || '')
const kind = ref<ResourceKind>((props.node.attrs.kind as ResourceKind) || 'TRACK')
const itemId = ref<string>(props.node.attrs.itemId || props.node.attrs.legacyId || '')
const title = ref<string>(props.node.attrs.title || '')
const err = ref('')

onMounted(async () => {
  if (props.node.attrs.encodedRef && !itemId.value) {
    try {
      const parsed = decodeResourceRef(String(props.node.attrs.encodedRef))
      provider.value = parsed.provider
      serverId.value = parsed.serverId ?? ''
      kind.value = parsed.kind
      itemId.value = parsed.itemId
    } catch {
      // keep existing attrs
    }
  }
  try {
    providers.value = (await musicApi.listProviders()).filter(p => p.enabled)
  } catch {
    providers.value = []
  }
})

function apply() {
  err.value = ''
  const id = itemId.value.trim()
  if (!provider.value.trim() || !id) {
    err.value = '请填写音源和资源 ID'
    return
  }
  try {
    const refObj = {
      provider: provider.value.trim(),
      serverId: serverId.value.trim() || null,
      kind: kind.value,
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
      title: title.value.trim() || `${refObj.provider}:${refObj.kind.toLowerCase()}:${refObj.itemId}`,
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
  <NodeViewWrapper as="div" style="margin: 10px 0; padding: 12px; border: 1px solid #d1d5db; border-radius: 10px; background: #f9fafb">
    <div v-if="!editing" style="display: flex; align-items: center; justify-content: space-between; gap: 12px">
      <div>
        <span style="font-size: 11px; font-weight: 700; padding: 2px 6px; border-radius: 999px; background: #111827; color: #fff">
          {{ (node.attrs.provider || 'netease').toUpperCase() }} · {{ node.attrs.kind || node.attrs.legacyType || 'TRACK' }}
        </span>
        <strong style="margin-left: 8px">{{ node.attrs.title || node.attrs.itemId || node.attrs.legacyId }}</strong>
        <span v-if="node.attrs.legacyId" style="margin-left: 6px; font-size: 11px; color: #92400e">(旧版只读卡片)</span>
      </div>
      <div style="display: flex; gap: 6px">
        <button type="button" style="padding: 4px 10px; border: 1px solid #d1d5db; border-radius: 6px; background: #fff; cursor: pointer" @click="editing = true">
          编辑
        </button>
        <button type="button" style="padding: 4px 10px; border: 1px solid #ef4444; color: #b91c1c; border-radius: 6px; background: #fff; cursor: pointer" @click="deleteNode">
          删除
        </button>
      </div>
    </div>

    <div v-else style="display: flex; flex-direction: column; gap: 8px">
      <div style="font-weight: 600; font-size: 13px">插入多音源音乐卡片</div>
      <div v-if="err" style="font-size: 12px; color: #b91c1c">{{ err }}</div>
      <div style="display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 8px">
        <select v-if="providers.length > 0" v-model="provider" style="padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px">
          <option v-for="p in providers" :key="p.id" :value="p.id">{{ p.displayName }} ({{ p.id }})</option>
        </select>
        <input v-else v-model="provider" type="text" placeholder="音源 ID (如 netease)" style="padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px" />
        <select v-model="kind" style="padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px">
          <option value="TRACK">单曲 (TRACK)</option>
          <option value="PLAYLIST">歌单 (PLAYLIST)</option>
          <option value="ALBUM">专辑 (ALBUM)</option>
        </select>
        <input v-model="itemId" type="text" placeholder="原生 ID (如 24381616)" style="padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px" />
        <input v-model="title" type="text" placeholder="链接回退标题" style="padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px" />
      </div>
      <input v-model="serverId" type="text" placeholder="可选：NAS serverId (UUIDv4)" style="padding: 5px 8px; border: 1px solid #d1d5db; border-radius: 6px" />
      <div style="display: flex; gap: 6px">
        <button type="button" style="padding: 5px 12px; border-radius: 6px; border: 0; background: #111827; color: #fff; cursor: pointer" @click="apply">
          确认插入
        </button>
        <button v-if="node.attrs.encodedRef || node.attrs.legacyId" type="button" style="padding: 5px 12px; border-radius: 6px; border: 1px solid #d1d5db; background: #fff; cursor: pointer" @click="editing = false">
          取消
        </button>
      </div>
    </div>
  </NodeViewWrapper>
</template>
