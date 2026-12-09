import { computed, onMounted, ref } from 'vue'
import { getMusicBranding, type MusicBrandingView } from '@/api'

export const DEFAULT_BRAND_ICON = '/plugins/plugin-ncm/assets/static/brand-mark.png'

const brandingState = ref<MusicBrandingView>({
  title: '网抑云',
  subtitle: '',
  icon: DEFAULT_BRAND_ICON,
  pageEnabled: true,
  defaultHomeTab: 'auto',
  showMyPlaylistsTab: true,
  showLocalTab: true,
})

let loadedOnce = false
let inFlight: Promise<MusicBrandingView> | null = null

export async function refreshMusicBranding(): Promise<MusicBrandingView> {
  if (inFlight) return inFlight
  inFlight = getMusicBranding()
    .then(({ data }) => {
      brandingState.value = {
        title: data?.title?.trim() || '网抑云',
        subtitle: typeof data?.subtitle === 'string' ? data.subtitle.trim() : '',
        icon: data?.icon?.trim() || DEFAULT_BRAND_ICON,
        pageEnabled: data?.pageEnabled !== false,
        defaultHomeTab: data?.defaultHomeTab || 'auto',
        showMyPlaylistsTab: data?.showMyPlaylistsTab !== false,
        showLocalTab: data?.showLocalTab !== false,
      }
      loadedOnce = true
      return brandingState.value
    })
    .catch(() => brandingState.value)
    .finally(() => {
      inFlight = null
    })
  return inFlight
}

export function useMusicBranding() {
  onMounted(() => {
    if (!loadedOnce) {
      void refreshMusicBranding()
    }
  })

  const branding = computed(() => brandingState.value)
  const hasCustomIcon = computed(() => {
    const icon = brandingState.value.icon.trim()
    return Boolean(icon) && icon !== DEFAULT_BRAND_ICON
  })

  return {
    branding,
    hasCustomIcon,
    refreshMusicBranding,
  }
}
