import { Dialog } from '@halo-dev/components'
import { inject, onBeforeUnmount, onMounted, type InjectionKey, type Ref } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate } from 'vue-router'

export type UnsavedLeaveGuard = () => boolean | Promise<boolean>

export const UNSAVED_LEAVE_GUARD_KEY: InjectionKey<Ref<UnsavedLeaveGuard | null>> = Symbol(
  'plugin-ncm-unsaved-leave-guard',
)

/**
 * 表单存在未保存修改时提示确认，覆盖浏览器关闭/刷新、Vue Router 离开与同路由参数/Tab 切换。
 */
export function useUnsavedChangesWarning(
  isDirty: Ref<boolean>,
  message = '当前修改尚未保存，确定离开吗？',
) {
  let skipNextRouteUpdate = false

  function confirmDiscard(consumeRouteUpdate = false): boolean | Promise<boolean> {
    if (!isDirty.value) return true
    return new Promise<boolean>((resolve) => {
      Dialog.warning({
        title: '放弃未保存修改',
        description: message,
        confirmType: 'danger',
        confirmText: '放弃并离开',
        cancelText: '继续编辑',
        onConfirm: () => {
          if (consumeRouteUpdate) skipNextRouteUpdate = true
          resolve(true)
        },
        onCancel: () => resolve(false),
      })
    })
  }

  function handleBeforeUnload(event: BeforeUnloadEvent) {
    if (!isDirty.value) return
    event.preventDefault()
    event.returnValue = ''
  }

  const parentTabGuard = inject(UNSAVED_LEAVE_GUARD_KEY, null)
  const guardForTab: UnsavedLeaveGuard = () => confirmDiscard(true)
  if (parentTabGuard) {
    parentTabGuard.value = guardForTab
  }

  onMounted(() => {
    window.addEventListener('beforeunload', handleBeforeUnload)
  })

  onBeforeUnmount(() => {
    window.removeEventListener('beforeunload', handleBeforeUnload)
    if (parentTabGuard && parentTabGuard.value === guardForTab) {
      parentTabGuard.value = null
    }
  })

  onBeforeRouteLeave(() => confirmDiscard(false))
  onBeforeRouteUpdate(() => {
    if (skipNextRouteUpdate) {
      skipNextRouteUpdate = false
      return true
    }
    return confirmDiscard(false)
  })
}
