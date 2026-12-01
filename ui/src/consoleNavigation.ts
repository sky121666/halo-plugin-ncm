import type { LocationQuery, LocationQueryRaw } from 'vue-router'

export const accountsTabId = 'account'
export const featuredTabId = 'featured'
export const musicPageTabId = 'music-page'
export const settingsTabId = 'ncm-general'
export const legacySettingsTabId = 'ncm-entry'
export const positionSettingsTabId = 'ncm-position'
export const maintenanceTabId = 'ncm-maintenance'
export const networkSettingsTabId = 'advanced'
export const musicAiSettingsTabId = 'ai'
export const legacyDebugTabId = 'basic'
export const pluginDisplayName = '网抑云'
const pluginName = 'plugin-ncm'
export const accountsRoute = { name: 'NcmConsole', query: { tab: accountsTabId } }
export const featuredRoute = { name: 'NcmConsole', query: { tab: featuredTabId } }
export const musicPageUrl = '/music'

export function pluginSettingsRoute(tab: string, query: LocationQueryRaw = {}) {
  return { name: 'PluginDetail', params: { name: pluginName }, query: { ...query, tab } }
}

export function settingsSectionRoute(section: 'music-page' | 'mini-player' | 'music-ai') {
  const route = pluginSettingsRoute(settingsTabId)
  if (section === 'mini-player') return { ...route, hash: '#ncm-mini-settings' }
  if (section === 'music-ai') return { ...route, hash: '#ncm-ai-settings' }
  return route
}

export const musicPageSettingsRoute = settingsSectionRoute('music-page')
export const miniPlayerSettingsRoute = settingsSectionRoute('mini-player')

export function legacyConsoleDestination(query: LocationQuery) {
  switch (query.tab) {
    case musicPageTabId:
      return musicPageSettingsRoute
    case 'tool-settings':
      if (query.section === 'music-ai') return settingsSectionRoute('music-ai')
      return miniPlayerSettingsRoute
    case 'maintenance':
      return pluginSettingsRoute(maintenanceTabId)
    case accountsTabId:
      return accountsRoute
    case featuredTabId:
      return featuredRoute
    default:
      return { name: 'NcmConsole' }
  }
}
