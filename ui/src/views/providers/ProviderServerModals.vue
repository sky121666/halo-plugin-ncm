<script setup lang="ts">
import { submitForm } from '@formkit/core'
import { Toast, VButton, VDescription, VDescriptionItem, VModal, VSpace } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import RiArrowDownSLine from '~icons/ri/arrow-down-s-line'
import {
  formatApiError,
  MUSIC_WRITE_HEADER,
  musicConsoleApi,
  type MusicAuthFlowView,
  type MusicNasServerView,
  type MusicProviderView,
} from '@/api'
import DualPinEditor from '@/components/DualPinEditor.vue'
import StringListInput from '@/components/StringListInput.vue'
import { formatFieldLabel, isSensitiveField } from '../musicLabels'

const props = defineProps<{
  provider: MusicProviderView
  createOpen: boolean
  editServer: MusicNasServerView | null
  showcaseServerId: string | null
}>()

const emit = defineEmits<{
  'update:createOpen': [value: boolean]
  'update:editServer': [value: MusicNasServerView | null]
  'update:showcaseServerId': [value: string | null]
  saved: []
}>()

const busy = ref(false)
const advancedOpen = ref(false)
const supportsRelay = computed(() => Boolean(props.provider.supportsRelayDiscovery))
const showcaseFlows = computed<MusicAuthFlowView[]>(() => props.provider.showcaseAuthFlows ?? [])
const showcaseFlowOptions = computed(() =>
  showcaseFlows.value.map((f) => ({ value: f.id, label: f.label })),
)

const createForm = ref({
  displayName: '',
  baseUrl: '',
  fnId: '',
  maxConcurrentStreams: '8',
  allowLan: false,
  allowedLanCidrs: [] as string[],
  spkiPins: [] as string[],
})

const editForm = ref({
  displayName: '',
  maxConcurrentStreams: '8',
  spkiPins: [] as string[],
})

const showcaseForm = ref<{
  flowId: string
  credentials: Record<string, string>
  ack: boolean
}>({
  flowId: '',
  credentials: {},
  ack: false,
})

const selectedFlow = computed<MusicAuthFlowView | null>(
  () =>
    showcaseFlows.value.find((f) => f.id === showcaseForm.value.flowId) ??
    showcaseFlows.value[0] ??
    null,
)

watch(
  () => props.createOpen,
  (open) => {
    if (open) {
      advancedOpen.value = false
      createForm.value = {
        displayName: '',
        baseUrl: '',
        fnId: '',
        maxConcurrentStreams: '8',
        allowLan: false,
        allowedLanCidrs: [],
        spkiPins: [],
      }
    }
  },
)

watch(
  () => props.editServer,
  (srv) => {
    if (srv) {
      editForm.value = {
        displayName: srv.displayName,
        maxConcurrentStreams: String(srv.maxConcurrentStreams || 8),
        spkiPins: Array.from(srv.spkiSha256Pins ?? []),
      }
    }
  },
)

watch(
  () => props.showcaseServerId,
  (sid) => {
    showcaseForm.value = {
      flowId: sid ? (showcaseFlows.value[0]?.id ?? '') : '',
      credentials: {},
      ack: false,
    }
  },
)

async function submitCreate() {
  const d = createForm.value
  const baseUrl = d.baseUrl.trim()
  const fnId = supportsRelay.value ? d.fnId.trim() : ''
  if (!baseUrl && !fnId) {
    Toast.error(supportsRelay.value ? '请填地址或中继 ID' : '请填服务器地址')
    return
  }
  const cidrs = d.allowedLanCidrs.map((s) => s.trim()).filter(Boolean)
  if (d.allowLan && cidrs.length === 0) {
    Toast.error('请添加内网 CIDR')
    return
  }
  busy.value = true
  try {
    await musicConsoleApi.createConsoleNasServer({
      ...MUSIC_WRITE_HEADER,
      p: props.provider.id,
      musicNasServerCreateRequest: {
        displayName: d.displayName.trim() || baseUrl || fnId,
        baseUrl: baseUrl || undefined,
        fnId: fnId || undefined,
        allowLan: d.allowLan,
        allowedLanCidrs: d.allowLan ? cidrs : [],
        spkiSha256Pins: d.spkiPins.map((s) => s.trim()).filter(Boolean),
        maxConcurrentStreams: Math.max(1, Math.min(64, Math.trunc(Number(d.maxConcurrentStreams) || 8))),
      },
    })
    Toast.success('服务器已注册')
    emit('update:createOpen', false)
    emit('saved')
  } catch (e) {
    Toast.error(formatApiError(e, '注册失败'))
  } finally {
    busy.value = false
  }
}

async function submitEdit() {
  if (!props.editServer) return
  const d = editForm.value
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleNasServer({
      ...MUSIC_WRITE_HEADER,
      p: props.provider.id,
      serverId: props.editServer.serverId,
      musicNasServerUpdateRequest: {
        displayName: d.displayName.trim() || props.editServer.displayName,
        maxConcurrentStreams: Math.max(1, Math.min(64, Math.trunc(Number(d.maxConcurrentStreams) || 8))),
        spkiSha256Pins: d.spkiPins.map((s) => s.trim()).filter(Boolean),
      },
    })
    Toast.success('服务器已更新')
    emit('update:editServer', null)
    emit('saved')
  } catch (e) {
    Toast.error(formatApiError(e, '更新失败'))
  } finally {
    busy.value = false
  }
}

async function submitShowcase() {
  if (!props.showcaseServerId || !selectedFlow.value) return
  const d = showcaseForm.value
  if (!d.ack) {
    Toast.error('请先确认风险声明')
    return
  }
  const credentials: Record<string, string> = {}
  for (const field of selectedFlow.value.fields) {
    const val = (d.credentials[field] ?? '').trim()
    if (!val) {
      Toast.error(`请填写${formatFieldLabel(field)}`)
      return
    }
    credentials[field] = val
  }
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleShowcase({
      ...MUSIC_WRITE_HEADER,
      p: props.provider.id,
      musicShowcaseSaveRequest: {
        serverId: props.showcaseServerId,
        flowId: selectedFlow.value.id,
        credentials,
        acknowledgeCopyrightAndBandwidth: true,
      },
    })
    showcaseForm.value.credentials = {}
    Toast.success('展柜已启用')
    emit('update:showcaseServerId', null)
    emit('saved')
  } catch (e) {
    Toast.error(formatApiError(e, '保存失败'))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <!-- 注册服务器 -->
  <VModal
    :visible="props.createOpen"
    :width="520"
    :title="`${props.provider.displayName} · 注册服务器`"
    @update:visible="(v: boolean) => emit('update:createOpen', v)"
  >
    <div class="music-scope wb-modal-body">
      <FormKit
        id="wb-create-server-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="submitCreate"
        @submit-invalid="advancedOpen = true"
      >
        <FormKit
          v-model="createForm.displayName"
          type="text"
          name="displayName"
          label="名称"
          placeholder="家用音乐库"
          validation="length:0,60"
        />
        <FormKit
          v-model="createForm.baseUrl"
          type="url"
          name="baseUrl"
          label="HTTPS 地址"
          placeholder="https://music.example.com"
          help="创建后不可改"
          validation="url"
        />
        <FormKit
          v-if="supportsRelay"
          v-model="createForm.fnId"
          type="text"
          name="fnId"
          label="中继短 ID"
          placeholder="可选 · 填写后可留空地址"
        />
        <FormKit v-model="createForm.allowLan" type="switch" name="allowLan" label="允许内网" />
        <StringListInput
          v-if="createForm.allowLan"
          v-model="createForm.allowedLanCidrs"
          label="内网 CIDR"
          placeholder="192.168.1.0/24"
          required
          :disabled="busy"
        />

        <div class="wb-advanced-box">
          <button
            type="button"
            class="wb-advanced-btn"
            :aria-expanded="advancedOpen"
            @click="advancedOpen = !advancedOpen"
          >
            <span>高级设置</span>
            <span class="wb-row wb-soft wb-num">
              <span>
                {{ createForm.maxConcurrentStreams || '8' }} 并发 ·
                {{ createForm.spkiPins.length > 0 ? `${createForm.spkiPins.length} Pin` : '未设 Pin' }}
              </span>
              <RiArrowDownSLine
                class="wb-advanced-chevron"
                :class="{ 'wb-advanced-chevron--open': advancedOpen }"
                aria-hidden="true"
              />
            </span>
          </button>
          <div v-show="advancedOpen" class="wb-advanced-body">
            <FormKit
              v-model="createForm.maxConcurrentStreams"
              type="number"
              name="maxConcurrentStreams"
              label="最大并发流"
              min="1"
              max="64"
              validation="required|number|min:1|max:64"
            />
            <DualPinEditor v-model="createForm.spkiPins" :disabled="busy" />
          </div>
        </div>
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('wb-create-server-form')">
          注册
        </VButton>
        <VButton @click="emit('update:createOpen', false)">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 编辑服务器与双 Pin 轮换 -->
  <VModal
    :visible="Boolean(props.editServer)"
    :width="520"
    :title="`${props.provider.displayName} · 编辑服务器`"
    @update:visible="(v: boolean) => { if (!v) emit('update:editServer', null) }"
  >
    <div v-if="props.editServer" class="music-scope wb-modal-body">
      <VDescription>
        <VDescriptionItem label="地址">
          <span class="wb-mono">{{ props.editServer.baseUrl }}</span>
        </VDescriptionItem>
        <VDescriptionItem label="ID">
          <span class="wb-mono">{{ props.editServer.serverId }}</span>
        </VDescriptionItem>
      </VDescription>
      <FormKit
        id="wb-edit-server-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="submitEdit"
      >
        <div class="wb-grid-2">
          <FormKit
            v-model="editForm.displayName"
            type="text"
            name="displayName"
            label="名称"
            validation="required|length:1,60"
          />
          <FormKit
            v-model="editForm.maxConcurrentStreams"
            type="number"
            name="maxConcurrentStreams"
            label="最大并发流"
            min="1"
            max="64"
            validation="required|number|min:1|max:64"
          />
        </div>
        <DualPinEditor v-model="editForm.spkiPins" :disabled="busy" />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton type="secondary" :loading="busy" @click="submitForm('wb-edit-server-form')">
          保存
        </VButton>
        <VButton @click="emit('update:editServer', null)">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 只读展柜（数据驱动） -->
  <VModal
    :visible="Boolean(props.showcaseServerId)"
    :width="460"
    :title="`${props.provider.displayName} · 只读展柜`"
    @update:visible="(v: boolean) => { if (!v) emit('update:showcaseServerId', null) }"
  >
    <div v-if="props.showcaseServerId" class="music-scope wb-modal-body">
      <FormKit
        id="wb-showcase-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="submitShowcase"
      >
        <FormKit
          v-if="showcaseFlowOptions.length > 1"
          v-model="showcaseForm.flowId"
          type="select"
          name="flowId"
          label="方式"
          :options="showcaseFlowOptions"
          validation="required"
        />
        <template v-if="selectedFlow">
          <FormKit
            v-for="field in selectedFlow.fields"
            :key="field"
            v-model="showcaseForm.credentials[field]"
            :type="isSensitiveField(field) ? 'password' : 'text'"
            :name="field"
            :label="formatFieldLabel(field)"
            validation="required"
            autocomplete="off"
          />
        </template>
        <FormKit
          v-model="showcaseForm.ack"
          type="switch"
          name="ack"
          label="已使用独立只读账号并确认版权与带宽风险"
          validation="accepted"
        />
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton
          type="secondary"
          :loading="busy"
          :disabled="!selectedFlow"
          @click="submitForm('wb-showcase-form')"
        >
          启用
        </VButton>
        <VButton @click="emit('update:showcaseServerId', null)">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
