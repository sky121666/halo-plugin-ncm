import { watch, type Ref } from 'vue'

export function useUnsavedChangesWarning(dirty: Readonly<Ref<boolean>>) {
  watch(
    dirty,
    (hasChanges, _, onCleanup) => {
      if (!hasChanges) return
      const warn = (event: BeforeUnloadEvent) => event.preventDefault()
      window.addEventListener('beforeunload', warn)
      onCleanup(() => window.removeEventListener('beforeunload', warn))
    },
    { immediate: true },
  )
}
