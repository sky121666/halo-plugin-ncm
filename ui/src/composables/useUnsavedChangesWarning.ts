import { Dialog } from '@halo-dev/components'
import { onBeforeUnmount, onMounted, type Ref } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'

/**
 * 表单存在未保存修改时提示确认，覆盖浏览器关闭/刷新与 Vue Router 离开。
 */
export function useUnsavedChangesWarning(isDirty: Ref<boolean>, message = '当前修改尚未保存，确定离开吗？') {
  function handleBeforeUnload(event: BeforeUnloadEvent) {
    if (!isDirty.value) return
    event.preventDefault()
    event.returnValue = ''
  }

  onMounted(() => {
    window.addEventListener('beforeunload', handleBeforeUnload)
  })

  onBeforeUnmount(() => {
    window.removeEventListener('beforeunload', handleBeforeUnload)
  })

  onBeforeRouteLeave(() => {
    if (!isDirty.value) return true
    return new Promise<boolean>((resolve) => {
      Dialog.warning({
        title: '放弃未保存修改',
        description: message,
        confirmType: 'danger',
        confirmText: '放弃并离开',
        cancelText: '继续编辑',
        onConfirm: () => resolve(true),
        onCancel: () => resolve(false),
      })
    })
  })
}
