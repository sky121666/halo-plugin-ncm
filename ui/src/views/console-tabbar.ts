import type { ObjectDirective } from 'vue'

const tabItem = '.tabbar-items > div.tabbar-item'
const keyboardTab = '[data-ncm-keyboard-tab]'

function updateAccessibleItems(element: HTMLElement) {
  // Halo 2.27 renders its clickable tab items as non-focusable divs.
  element.querySelectorAll<HTMLElement>(tabItem).forEach((item) => {
    if (item.hasAttribute('tabindex') && !item.matches(keyboardTab)) return
    item.setAttribute('data-ncm-keyboard-tab', '')
    item.tabIndex = 0
    item.setAttribute('role', 'button')
    item.setAttribute('aria-pressed', String(item.classList.contains('tabbar-item-active')))
  })
}

function activateByKey(event: KeyboardEvent) {
  const item = event.target
  if (!(item instanceof HTMLElement) || !item.matches(keyboardTab)) return
  if (event.key !== 'Enter' && event.key !== ' ') return
  event.preventDefault()
  if (!event.repeat) item.click()
}

function revealFocusedTab(event: FocusEvent) {
  if (event.target instanceof HTMLElement && event.target.matches(keyboardTab)) {
    event.target.scrollIntoView?.({ block: 'nearest', inline: 'center' })
  }
}

let detailObserver: MutationObserver | undefined

export function enablePluginDetailTabbar() {
  const onPluginDetail = () => window.location.pathname.endsWith('/console/plugins/plugin-ncm')
  if (detailObserver || !onPluginDetail()) return

  const main = document.querySelector('main.main-content')
  if (!main) return

  let tabbar: HTMLElement | null = null
  let detailLayout: HTMLElement | null = null
  function detach() {
    detailLayout?.classList.remove('ncm-plugin-detail-layout')
    detailLayout = null
    tabbar?.removeEventListener('keydown', activateByKey)
    tabbar?.removeEventListener('focusin', revealFocusedTab)
    tabbar?.querySelectorAll(keyboardTab).forEach((item) => {
      item.removeAttribute('data-ncm-keyboard-tab')
      item.removeAttribute('tabindex')
      item.removeAttribute('role')
      item.removeAttribute('aria-pressed')
    })
  }

  const sync = () => {
    if (!onPluginDetail()) {
      detach()
      detailObserver?.disconnect()
      detailObserver = undefined
      return
    }

    const current = main.querySelector<HTMLElement>(
      ':scope > div > .card-wrapper > .card-header > .tabbar-wrapper',
    )
    if (current !== tabbar) {
      detach()
      tabbar = current
      detailLayout = tabbar?.closest('.card-wrapper')?.parentElement ?? null
      detailLayout?.classList.add('ncm-plugin-detail-layout')
      tabbar?.addEventListener('keydown', activateByKey)
      tabbar?.addEventListener('focusin', revealFocusedTab)
    }
    if (tabbar) updateAccessibleItems(tabbar)
  }

  detailObserver = new MutationObserver(sync)
  detailObserver.observe(main, {
    childList: true,
    subtree: true,
    attributes: true,
    attributeFilter: ['class'],
  })
  sync()
}

export const vKeyboardTabbar: ObjectDirective<HTMLElement> = {
  mounted(element) {
    updateAccessibleItems(element)
    element.addEventListener('keydown', activateByKey)
  },
  updated: updateAccessibleItems,
  beforeUnmount(element) {
    element.removeEventListener('keydown', activateByKey)
  },
}
