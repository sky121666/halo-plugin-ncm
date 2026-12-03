<script setup lang="ts" generic="T extends object">
import { submitForm } from '@formkit/core'
import { Dialog, Toast, VAlert, VButton, VCard, VLoading } from '@halo-dev/components'
import { isAxiosError } from 'axios'
import { computed, onMounted, reactive, ref, shallowRef, useId } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate } from 'vue-router'
import { errorText } from '@/views/featured'
import { useUnsavedChangesWarning } from '@/composables/useUnsavedChangesWarning'

type Snapshot = { revision: number; settings: T }
const props = defineProps<{
  title: string
  load: () => Promise<Snapshot>
  save: (revision: number, draft: T) => Promise<Snapshot>
}>()
defineSlots<{ default(props: { draft: T; busy: boolean }): unknown }>()

const formId = 'ncm-settings-' + useId()
const draft = shallowRef<T>()
const revision = ref(0)
const original = ref('')
const dirty = computed(() => !!draft.value && JSON.stringify(draft.value) !== original.value)
const loading = ref(false)
const saving = ref(false)
const conflict = ref(false)
const error = ref('')

function apply(snapshot: Snapshot) {
  revision.value = snapshot.revision
  original.value = JSON.stringify(snapshot.settings)
  draft.value = reactive(JSON.parse(original.value)) as T
  conflict.value = false
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    apply(await props.load())
  } catch (reason) {
    error.value = errorText(reason, '设置读取失败，请重试')
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!draft.value || !dirty.value || conflict.value || saving.value || loading.value) return
  saving.value = true
  error.value = ''
  try {
    apply(await props.save(revision.value, draft.value))
    Toast.success('设置已保存')
  } catch (reason) {
    conflict.value = isAxiosError(reason) && reason.response?.status === 409
    error.value = conflict.value
      ? '设置已在别处更新，请重新载入后再修改。'
      : errorText(reason, '保存失败，请重试')
  } finally {
    saving.value = false
  }
}

function confirmLeaving() {
  if (saving.value) return false
  if (!dirty.value) return true
  return new Promise<boolean>((resolve) =>
    Dialog.warning({
      title: '设置尚未保存',
      description: '离开后会丢失这次修改。',
      confirmText: '放弃修改',
      cancelText: '继续编辑',
      confirmType: 'danger',
      onConfirm: () => resolve(true),
      onCancel: () => resolve(false),
    }),
  )
}
onBeforeRouteLeave(confirmLeaving)
onBeforeRouteUpdate((to, from) =>
  to.path === from.path && to.query.tab === from.query.tab ? true : confirmLeaving(),
)
useUnsavedChangesWarning(dirty)
onMounted(load)
</script>

<template>
  <VCard class="m-4" :title="title" role="region" :aria-label="title">
    <VAlert v-if="error" class="mb-4" :title="error" type="warning" :closable="false">
      <template v-if="conflict || !draft" #actions>
        <VButton size="sm" :loading="loading" @click="load">
          {{ conflict ? '放弃修改并重新载入' : '重新载入' }}
        </VButton>
      </template>
    </VAlert>
    <VLoading v-if="loading && !draft" />
    <FormKit v-if="draft" :id="formId" type="form" :actions="false" @submit="save">
      <div class="ncm-settings-fields">
        <slot :draft="draft" :busy="saving || loading || conflict" />
      </div>
    </FormKit>
    <template v-if="draft" #footer>
      <div class="ncm-settings-actions">
        <VButton
          type="secondary"
          :disabled="!dirty || conflict || loading"
          :loading="saving"
          @click="submitForm(formId)"
        >
          保存设置
        </VButton>
      </div>
    </template>
  </VCard>
</template>
