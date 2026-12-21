<script setup lang="ts">
import { submitForm } from '@formkit/core'
import { Toast, VButton, VModal, VSpace } from '@halo-dev/components'
import { onBeforeUnmount, ref, watch } from 'vue'
import { formatApiError, MUSIC_WRITE_HEADER, musicConsoleApi } from '@/api'

export interface PoolActionTarget {
  mode: 'revoke' | 'cancel-res'
  providerId: string
  bindingId: string
  ownerKey: string
  opId: string
  label: string
  initialDeny: boolean
}

const props = defineProps<{
  target: PoolActionTarget | null
}>()

const emit = defineEmits<{
  close: []
  done: []
}>()

const visible = ref(false)
const busy = ref(false)
const form = ref({
  deny: false,
  reason: '',
})

watch(
  () => props.target,
  (t) => {
    if (t) {
      form.value = { deny: t.initialDeny, reason: '' }
      visible.value = true
    } else {
      visible.value = false
    }
  },
  { immediate: true },
)

function handleVisibleChange(v: boolean) {
  visible.value = v
  if (!v) emit('close')
}

onBeforeUnmount(() => {
  visible.value = false
})

async function submit() {
  const t = props.target
  if (!t || !visible.value || busy.value) return
  const isCurrent = () => visible.value && props.target === t
  const deny = form.value.deny
  const reason = form.value.reason.trim() || undefined
  busy.value = true
  try {
    if (t.mode === 'revoke') {
      await musicConsoleApi.revokeConsoleBinding({
        ...MUSIC_WRITE_HEADER,
        p: t.providerId,
        bindingId: t.bindingId,
        deny: deny ? '1' : '0',
        reason,
      })
      if (!isCurrent()) return
      Toast.success(deny ? '已强退并拉黑' : '已强制解绑')
    } else {
      await musicConsoleApi.cancelConsoleReservation({
        ...MUSIC_WRITE_HEADER,
        p: t.providerId,
        musicAdminCancelReservationRequest: {
          ownerKey: t.ownerKey,
          opId: t.opId,
          deny,
          reason,
        },
      })
      if (!isCurrent()) return
      Toast.success(deny ? '已取消并拉黑' : '已取消占位')
    }
    visible.value = false
    emit('done')
    emit('close')
  } catch (e) {
    if (isCurrent()) Toast.error(formatApiError(e, '操作失败'))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <VModal
    :visible="visible"
    :width="420"
    :title="
      props.target?.mode === 'revoke'
        ? form.deny
          ? '强退并拉黑'
          : '强制解绑'
        : '取消占位'
    "
    @update:visible="handleVisibleChange"
  >
    <div v-if="props.target" class="music-scope wb-modal-body">
      <div class="wb-muted">
        <template v-if="props.target.mode === 'revoke'">
          <strong>{{ props.target.label }}</strong> 将立即失去此音源的访问权限。
        </template>
        <template v-else>
          将释放 <strong>{{ props.target.label }}</strong> 的连接占位。对方需要重新发起连接。
        </template>
      </div>
      <FormKit
        id="wb-pool-action-form"
        type="form"
        :actions="false"
        @submit="submit"
      >
        <div class="wb-form-stack">
          <FormKit v-model="form.deny" type="switch" name="deny" label="同时禁止再次连接" />
          <FormKit
            v-model="form.reason"
            type="text"
            name="reason"
            label="处理说明"
            placeholder="可选，供其他管理员查看"
            validation="length:0,120"
          />
        </div>
      </FormKit>
    </div>
    <template #footer>
      <VSpace>
        <VButton color="danger" :loading="busy" @click="submitForm('wb-pool-action-form')">
          {{ form.deny ? '确认并拉黑' : '确认' }}
        </VButton>
        <VButton @click="handleVisibleChange(false)">取消</VButton>
      </VSpace>
    </template>
  </VModal>
</template>
