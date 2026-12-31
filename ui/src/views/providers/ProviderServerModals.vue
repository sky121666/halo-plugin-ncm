<script setup lang="ts">
import { submitForm } from '@formkit/vue'
import { Toast, VButton, VDescription, VDescriptionItem, VModal, VSpace } from '@halo-dev/components'
import { computed, ref, watch } from 'vue'
import { RiArrowDownSLine } from '@/components/icons'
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
import { extractPrivateLanHostCidr, formatFieldLabel, isSensitiveField } from '../musicLabels'

export interface EditServerTarget {
  provider: MusicProviderView
  server: MusicNasServerView
}

export interface ShowcaseTarget {
  provider: MusicProviderView
  serverId: string
}

const props = defineProps<{
  providers: MusicProviderView[]
  createOpen: boolean
  initialProviderId?: string | null
  editTarget: EditServerTarget | null
  showcaseTarget: ShowcaseTarget | null
}>()

const emit = defineEmits<{
  'update:createOpen': [value: boolean]
  'update:editTarget': [value: EditServerTarget | null]
  'update:showcaseTarget': [value: ShowcaseTarget | null]
  saved: [providerId: string]
}>()

const busy = ref(false)
let createSessionSeq = 0
let editSessionSeq = 0
let showcaseSessionSeq = 0
const advancedOpen = ref(false)
const editAdvancedOpen = ref(false)
const selectedProviderId = ref('')
const autoFilledLanCidr = ref<string | null>(null)
const userTouchedAllowLan = ref(false)

const createProvider = computed<MusicProviderView | null>(
  () => props.providers.find((p) => p.id === selectedProviderId.value) ?? props.providers[0] ?? null,
)
const supportsRelay = computed(() => Boolean(createProvider.value?.supportsRelayDiscovery))
const createModalTitle = computed(() => {
  if (props.providers.length === 1 && createProvider.value) {
    return `${createProvider.value.displayName} · 注册服务器`
  }
  return '注册服务器'
})
const showcaseFlows = computed<MusicAuthFlowView[]>(
  () => props.showcaseTarget?.provider.showcaseAuthFlows ?? [],
)
const showcaseFlowOptions = computed(() =>
  showcaseFlows.value.map((f) => ({ value: f.id, label: f.label })),
)

function pickInitialProviderId(): string {
  const preferred = props.initialProviderId?.trim() ?? ''
  if (preferred && props.providers.some((p) => p.id === preferred)) {
    return preferred
  }
  return props.providers[0]?.id ?? ''
}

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
  allowLan: false,
  allowedLanCidrs: [] as string[],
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
    createSessionSeq++
    if (open) {
      selectedProviderId.value = pickInitialProviderId()
      advancedOpen.value = false
      autoFilledLanCidr.value = null
      userTouchedAllowLan.value = false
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
  { immediate: true },
)

watch(
  () => createForm.value.baseUrl,
  (url) => {
    const cidr = extractPrivateLanHostCidr(url)
    if (cidr) {
      if (!userTouchedAllowLan.value && !createForm.value.allowLan) {
        createForm.value.allowLan = true
      }
      const cur = createForm.value.allowedLanCidrs
      if (
        cur.length === 0 ||
        (autoFilledLanCidr.value && cur.length === 1 && cur[0] === autoFilledLanCidr.value)
      ) {
        createForm.value.allowedLanCidrs = [cidr]
        autoFilledLanCidr.value = cidr
      }
    } else {
      if (
        autoFilledLanCidr.value &&
        createForm.value.allowedLanCidrs.length === 1 &&
        createForm.value.allowedLanCidrs[0] === autoFilledLanCidr.value
      ) {
        createForm.value.allowedLanCidrs = []
      }
      if (!userTouchedAllowLan.value && autoFilledLanCidr.value && createForm.value.allowLan) {
        createForm.value.allowLan = false
      }
      autoFilledLanCidr.value = null
    }
  },
)

watch(
  () => createForm.value.allowLan,
  (enabled, prev) => {
    if (enabled && !prev && createForm.value.allowedLanCidrs.length === 0) {
      const cidr = extractPrivateLanHostCidr(createForm.value.baseUrl)
      if (cidr) {
        createForm.value.allowedLanCidrs = [cidr]
        autoFilledLanCidr.value = cidr
      }
    }
  },
)

watch(
  () => props.providers,
  () => {
    if (
      props.createOpen &&
      (!selectedProviderId.value || !props.providers.some((p) => p.id === selectedProviderId.value))
    ) {
      selectedProviderId.value = pickInitialProviderId()
    }
  },
)

watch(
  () => props.editTarget,
  (target) => {
    editSessionSeq++
    editAdvancedOpen.value = false
    if (target) {
      editForm.value = {
        displayName: target.server.displayName,
        maxConcurrentStreams: String(target.server.maxConcurrentStreams || 8),
        allowLan: Boolean(target.server.allowLan),
        allowedLanCidrs: Array.from(target.server.allowedLanCidrs ?? []),
        spkiPins: Array.from(target.server.spkiSha256Pins ?? []),
      }
    }
  },
  { immediate: true },
)

watch(
  () => editForm.value.allowLan,
  (enabled, prev) => {
    if (enabled && !prev && editForm.value.allowedLanCidrs.length === 0 && props.editTarget) {
      const cidr = extractPrivateLanHostCidr(props.editTarget.server.baseUrl)
      if (cidr) {
        editForm.value.allowedLanCidrs = [cidr]
      }
    }
  },
)

watch(
  () => props.showcaseTarget,
  (target) => {
    showcaseSessionSeq++
    const flows = target?.provider.showcaseAuthFlows ?? []
    showcaseForm.value = {
      flowId: target ? (flows[0]?.id ?? '') : '',
      credentials: {},
      ack: false,
    }
  },
  { immediate: true },
)

async function submitCreate() {
  if (busy.value) return
  const target = createProvider.value
  if (!target) {
    Toast.error('暂无可用托管音源')
    return
  }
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
  const seq = createSessionSeq
  busy.value = true
  try {
    await musicConsoleApi.createConsoleNasServer({
      ...MUSIC_WRITE_HEADER,
      p: target.id,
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
    if (seq !== createSessionSeq || !props.createOpen) return
    Toast.success('服务器已注册')
    emit('update:createOpen', false)
    emit('saved', target.id)
  } catch (e) {
    if (seq !== createSessionSeq || !props.createOpen) return
    Toast.error(formatApiError(e, '注册失败'))
  } finally {
    busy.value = false
  }
}

async function submitEdit() {
  if (busy.value) return
  const target = props.editTarget
  if (!target) return
  const d = editForm.value
  const cidrs = d.allowedLanCidrs.map((s) => s.trim()).filter(Boolean)
  if (d.allowLan && cidrs.length === 0) {
    Toast.error('请添加内网 CIDR')
    return
  }
  const seq = editSessionSeq
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleNasServer({
      ...MUSIC_WRITE_HEADER,
      p: target.provider.id,
      serverId: target.server.serverId,
      musicNasServerUpdateRequest: {
        displayName: d.displayName.trim() || target.server.displayName,
        maxConcurrentStreams: Math.max(1, Math.min(64, Math.trunc(Number(d.maxConcurrentStreams) || 8))),
        allowLan: d.allowLan,
        allowedLanCidrs: d.allowLan ? cidrs : [],
        spkiSha256Pins: d.spkiPins.map((s) => s.trim()).filter(Boolean),
      },
    })
    if (seq !== editSessionSeq || props.editTarget !== target) return
    Toast.success('服务器已更新')
    emit('update:editTarget', null)
    emit('saved', target.provider.id)
  } catch (e) {
    if (seq !== editSessionSeq || props.editTarget !== target) return
    Toast.error(formatApiError(e, '更新失败'))
  } finally {
    busy.value = false
  }
}

async function submitShowcase() {
  if (busy.value) return
  const target = props.showcaseTarget
  if (!target || !selectedFlow.value) return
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
  const seq = showcaseSessionSeq
  busy.value = true
  try {
    await musicConsoleApi.updateConsoleShowcase({
      ...MUSIC_WRITE_HEADER,
      p: target.provider.id,
      musicShowcaseSaveRequest: {
        serverId: target.serverId,
        flowId: selectedFlow.value.id,
        credentials,
        acknowledgeCopyrightAndBandwidth: true,
      },
    })
    if (seq !== showcaseSessionSeq || props.showcaseTarget !== target) return
    showcaseForm.value.credentials = {}
    Toast.success('展柜已启用')
    emit('update:showcaseTarget', null)
    emit('saved', target.provider.id)
  } catch (e) {
    if (seq !== showcaseSessionSeq || props.showcaseTarget !== target) return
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
    :title="createModalTitle"
    @update:visible="(v: boolean) => emit('update:createOpen', v)"
  >
    <div class="music-scope wb-modal-body">
      <div v-if="props.providers.length > 1" class="wb-field-group">
        <span class="wb-field-label">所属音源</span>
        <div class="wb-seg-group" role="radiogroup" aria-label="选择托管音源">
          <button
            v-for="p in props.providers"
            :key="p.id"
            type="button"
            role="radio"
            :aria-checked="createProvider?.id === p.id"
            class="wb-seg-btn"
            :class="{ 'wb-seg-btn--on': createProvider?.id === p.id }"
            :disabled="busy"
            @click="selectedProviderId = p.id"
          >
            <span class="wb-glyph wb-glyph--sm" :style="{ backgroundColor: p.badge.color }">
              {{ p.badge.glyph }}
            </span>
            <span>{{ p.displayName }}</span>
          </button>
        </div>
      </div>

      <FormKit
        id="wb-create-server-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="submitCreate"
        @submit-invalid="advancedOpen = true"
      >
        <div class="wb-form-stack">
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
            label="服务地址"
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
          <div
            @click.capture="userTouchedAllowLan = true"
            @keydown.space.capture="userTouchedAllowLan = true"
            @keydown.enter.capture="userTouchedAllowLan = true"
          >
            <FormKit v-model="createForm.allowLan" type="switch" name="allowLan" label="允许内网" />
          </div>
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
                label="音频转发并发上限"
                min="1"
                max="64"
                validation="required|number|min:1|max:64"
              />
              <DualPinEditor v-model="createForm.spkiPins" :disabled="busy" />
            </div>
          </div>
        </div>
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton
          color="neutral"
          variant="solid"
          :loading="busy"
          :disabled="!createProvider"
          @click="submitForm('wb-create-server-form')"
        >
          注册
        </VButton>
        <VButton @click="emit('update:createOpen', false)">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 编辑服务器与双 Pin 轮换 -->
  <VModal
    :visible="Boolean(props.editTarget)"
    :width="520"
    :title="props.editTarget ? `${props.editTarget.provider.displayName} · 编辑服务器` : '编辑服务器'"
    @update:visible="(v: boolean) => { if (!v) emit('update:editTarget', null) }"
  >
    <div v-if="props.editTarget" class="music-scope wb-modal-body">
      <VDescription>
        <VDescriptionItem label="连接地址">
          <span class="wb-mono">{{ props.editTarget.server.baseUrl }}</span>
        </VDescriptionItem>
      </VDescription>
      <FormKit
        id="wb-edit-server-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="submitEdit"
      >
        <div class="wb-form-stack">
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
              label="音频转发并发上限"
              min="1"
              max="64"
              validation="required|number|min:1|max:64"
            />
          </div>
          <FormKit v-model="editForm.allowLan" type="switch" name="allowLan" label="允许内网" />
          <StringListInput
            v-if="editForm.allowLan"
            v-model="editForm.allowedLanCidrs"
            label="内网 CIDR"
            placeholder="192.168.1.0/24"
            required
            :disabled="busy"
          />
          <div class="wb-advanced-box">
            <button
              type="button"
              class="wb-advanced-btn"
              :aria-expanded="editAdvancedOpen"
              @click="editAdvancedOpen = !editAdvancedOpen"
            >
              <span>高级连接设置</span>
              <RiArrowDownSLine
                class="wb-advanced-chevron"
                :class="{ 'wb-advanced-chevron--open': editAdvancedOpen }"
                aria-hidden="true"
              />
            </button>
            <div v-show="editAdvancedOpen" class="wb-advanced-body">
              <p class="wb-soft">服务器 ID {{ props.editTarget.server.serverId }}</p>
              <DualPinEditor v-model="editForm.spkiPins" :disabled="busy" />
            </div>
          </div>
        </div>
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton color="neutral" variant="solid" :loading="busy" @click="submitForm('wb-edit-server-form')">
          保存
        </VButton>
        <VButton @click="emit('update:editTarget', null)">取消</VButton>
      </VSpace>
    </template>
  </VModal>

  <!-- 只读展柜（数据驱动） -->
  <VModal
    :visible="Boolean(props.showcaseTarget)"
    :width="460"
    :title="props.showcaseTarget ? `${props.showcaseTarget.provider.displayName} · 只读展柜` : '只读展柜'"
    @update:visible="(v: boolean) => { if (!v) emit('update:showcaseTarget', null) }"
  >
    <div v-if="props.showcaseTarget" class="music-scope wb-modal-body">
      <FormKit
        id="wb-showcase-form"
        type="form"
        :actions="false"
        :config="{ validationVisibility: 'submit' }"
        @submit="submitShowcase"
      >
        <div class="wb-form-stack">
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
        </div>
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton
          color="neutral"
          variant="solid"
          :loading="busy"
          :disabled="!selectedFlow"
          @click="submitForm('wb-showcase-form')"
        >
          启用
        </VButton>
        <VButton @click="emit('update:showcaseTarget', null)">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
