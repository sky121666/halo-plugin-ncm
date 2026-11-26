import { inject, onScopeDispose, type InjectionKey } from 'vue'

type DraftCheck = () => boolean | Promise<boolean>

export const settingsDraftsKey: InjectionKey<Set<DraftCheck>> = Symbol('ncm-settings-drafts')

export function registerSettingsDraft(check: DraftCheck) {
  const drafts = inject(settingsDraftsKey, undefined)
  if (!drafts) return

  drafts.add(check)
  onScopeDispose(() => drafts.delete(check))
}
