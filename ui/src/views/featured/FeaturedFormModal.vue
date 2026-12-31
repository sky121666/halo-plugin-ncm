<script setup lang="ts">
import { submitForm } from '@formkit/vue'
import { Toast, VButton, VModal, VSpace } from '@halo-dev/components'
import { computed, reactive, ref, watch } from 'vue'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  musicPublicApi,
  type MusicFeaturedPlaylistView,
  type MusicNasServerView,
  type MusicProviderView,
} from '@/api'
import InfoTip from '@/components/InfoTip.vue'

const props = defineProps<{
  open: boolean
  editing: MusicFeaturedPlaylistView | null
  providers: MusicProviderView[]
  nextSortOrder: number
}>()

const emit = defineEmits<{
  'update:open': [value: boolean]
  saved: []
}>()

const busy = ref(false)
const resolving = ref(false)
const serverCache = reactive<Record<string, MusicNasServerView[]>>({})
let serverReqSeq = 0
let lookupReqSeq = 0

const form = ref({
  providerId: '',
  serverId: '',
  playlistId: '',
  title: '',
  description: '',
  coverUrl: '',
  creatorName: '',
  trackCount: 0,
  published: true,
  guestDefaultPlayer: false,
})

const isEdit = computed(() => Boolean(props.editing))

const providerOptions = computed(() =>
  props.providers.map((p) => ({
    value: p.id,
    label: p.enabled ? p.displayName : `${p.displayName}（停用）`,
  })),
)

const selectedProvider = computed(() =>
  props.providers.find((p) => p.id === form.value.providerId),
)

const serverOptions = computed(() =>
  (serverCache[form.value.providerId] ?? [])
    .filter((s) => !s.retired)
    .map((s) => ({ value: s.serverId, label: s.displayName })),
)

async function ensureServers(pid: string) {
  const prov = props.providers.find((p) => p.id === pid)
  if (!prov || prov.serverModel !== 'ADMIN_MANAGED_SERVER') return
  const seq = ++serverReqSeq
  if (!serverCache[pid]) {
    try {
      const { data } = await musicConsoleApi.listConsoleNasServers({ p: pid })
      serverCache[pid] = data.items ?? []
    } catch {
      return
    }
  }
  if (!props.open || seq !== serverReqSeq || form.value.providerId !== pid) return
  const first = serverCache[pid]?.find((s) => !s.retired)
  if (!form.value.serverId && first) {
    form.value.serverId = first.serverId
  }
}

watch(
  () => props.open,
  (v) => {
    serverReqSeq++
    lookupReqSeq++
    resolving.value = false
    if (!v) return
    if (props.editing) {
      form.value = {
        providerId: props.editing.providerId,
        serverId: props.editing.serverId ?? '',
        playlistId: props.editing.playlistId,
        title: props.editing.title,
        description: props.editing.description ?? '',
        coverUrl: props.editing.coverUrl ?? '',
        creatorName: props.editing.creatorName ?? '',
        trackCount: props.editing.trackCount ?? 0,
        published: props.editing.published,
        guestDefaultPlayer: props.editing.guestDefaultPlayer,
      }
    } else {
      const firstProv = props.providers.find((p) => p.enabled) ?? props.providers[0]
      form.value = {
        providerId: firstProv?.id ?? '',
        serverId: '',
        playlistId: '',
        title: '',
        description: '',
        coverUrl: '',
        creatorName: '',
        trackCount: 0,
        published: true,
        guestDefaultPlayer: false,
      }
      if (form.value.providerId) void ensureServers(form.value.providerId)
    }
  },
)

watch(
  () => form.value.providerId,
  (pid) => {
    serverReqSeq++
    lookupReqSeq++
    resolving.value = false
    if (!isEdit.value && pid) {
      form.value.serverId = ''
      void ensureServers(pid)
    }
  },
)

async function lookupPlaylistMeta() {
  const pid = form.value.providerId
  const plId = form.value.playlistId.trim()
  if (!pid || !plId) {
    Toast.error('请先选择音源并填写歌单 ID')
    return
  }
  const seq = ++lookupReqSeq
  resolving.value = true
  try {
    const { data } = await musicPublicApi.resolveMusicLink({
      ...MUSIC_WRITE_HEADER,
      musicResolveLinkRequest: {
        text: plId,
        providerId: pid,
        serverId:
          selectedProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER'
            ? form.value.serverId.trim() || undefined
            : undefined,
        preferredKind: 'PLAYLIST',
      },
    })
    if (!props.open || seq !== lookupReqSeq || form.value.providerId !== pid) return
    if (data.itemId) form.value.playlistId = data.itemId
    if (data.title) form.value.title = data.title
    if (data.subtitle) form.value.creatorName = data.subtitle
    if (data.coverUrl) form.value.coverUrl = data.coverUrl
    if (typeof data.trackCount === 'number' && data.trackCount > 0) {
      form.value.trackCount = data.trackCount
    }
    if (data.title) {
      Toast.success(`已读取：${data.title}`)
    } else {
      Toast.info(data.message ?? '已识别 ID，保存时将由服务端补全')
    }
  } catch (e) {
    if (!props.open || seq !== lookupReqSeq || form.value.providerId !== pid) return
    Toast.error(formatApiError(e, '读取失败'))
  } finally {
    if (seq === lookupReqSeq) resolving.value = false
  }
}

async function submit() {
  const d = form.value
  busy.value = true
  try {
    if (props.editing) {
      await musicConsoleApi.updateConsoleFeaturedPlaylist({
        ...MUSIC_WRITE_HEADER,
        id: props.editing.id,
        musicFeaturedPlaylistUpdateRequest: {
          title: d.title.trim() || props.editing.playlistId,
          description: d.description.trim(),
          published: d.published,
          guestDefaultPlayer: d.guestDefaultPlayer,
        },
      })
      Toast.success('歌单已更新')
    } else {
      if (!d.providerId || !d.playlistId.trim()) {
        Toast.error('请选音源并填歌单 ID')
        return
      }
      if (selectedProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER' && !d.serverId.trim()) {
        Toast.error('请选择托管服务器')
        return
      }
      await musicConsoleApi.createConsoleFeaturedPlaylist({
        ...MUSIC_WRITE_HEADER,
        musicFeaturedPlaylistCreateRequest: {
          providerId: d.providerId,
          serverId:
            selectedProvider.value?.serverModel === 'ADMIN_MANAGED_SERVER'
              ? d.serverId.trim()
              : undefined,
          playlistId: d.playlistId.trim(),
          title: d.title.trim() || undefined,
          description: d.description.trim() || undefined,
          coverUrl: d.coverUrl || undefined,
          creatorName: d.creatorName || undefined,
          trackCount: d.trackCount > 0 ? d.trackCount : undefined,
          published: d.published,
          guestDefaultPlayer: d.guestDefaultPlayer,
          sortOrder: props.nextSortOrder,
        },
      })
      Toast.success('已加入精选')
    }
    emit('update:open', false)
    emit('saved')
  } catch (e) {
    Toast.error(formatApiError(e, isEdit.value ? '更新失败' : '添加失败'))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <VModal
    :visible="props.open"
    :width="460"
    :title="isEdit ? '编辑歌单' : '手动添加歌单'"
    @update:visible="(v: boolean) => emit('update:open', v)"
  >
    <div class="music-scope wb-modal-body">
      <FormKit
        id="wb-featured-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="submit"
      >
        <div class="wb-form-stack">
          <template v-if="!isEdit">
            <div class="wb-grid-2">
              <FormKit
                v-model="form.providerId"
                type="select"
                name="providerId"
                label="音源"
                :options="providerOptions"
                validation="required"
              />
              <FormKit
                v-model="form.playlistId"
                type="text"
                name="playlistId"
                label="歌单 ID"
                validation="required"
              >
                <template #suffix>
                  <VButton
                    size="xs"
                    :loading="resolving"
                    :disabled="!form.playlistId.trim()"
                    @click.prevent="lookupPlaylistMeta"
                  >
                    读取信息
                  </VButton>
                </template>
              </FormKit>
            </div>
            <FormKit
              v-if="selectedProvider?.serverModel === 'ADMIN_MANAGED_SERVER'"
              v-model="form.serverId"
              type="select"
              name="serverId"
              label="托管服务器"
              :options="serverOptions"
              placeholder="请先注册服务器"
              validation="required"
            />
          </template>
          <FormKit
            v-model="form.title"
            type="text"
            name="title"
            label="标题"
            :placeholder="isEdit ? '' : '留空自动获取'"
            :validation="isEdit ? 'required|length:1,120' : 'length:0,120'"
          />
          <FormKit
            v-model="form.description"
            type="textarea"
            name="description"
            label="简介"
            placeholder="可选"
            validation="length:0,300"
          />
          <div class="wb-row wb-row--between">
            <div class="wb-row">
              <FormKit v-model="form.published" type="switch" name="published" label="发布" />
              <InfoTip text="公开歌单仅使用纯游客或只读展柜身份试听，建议运行预检确认可播率。" label="发布说明" />
            </div>
            <FormKit
              v-model="form.guestDefaultPlayer"
              type="switch"
              name="guestDefaultPlayer"
              label="默认播放器"
            />
          </div>
        </div>
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton color="neutral" variant="solid" :loading="busy" @click="submitForm('wb-featured-form')">
          {{ isEdit ? '保存' : '加入' }}
        </VButton>
        <VButton @click="emit('update:open', false)">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
