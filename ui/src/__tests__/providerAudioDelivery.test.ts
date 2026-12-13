import { mount, type DOMWrapper } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import ProviderAudioDelivery from '../views/providers/ProviderAudioDelivery.vue'

// Halo re-exports this widget. Load its actual dependency without pulling in the entire console.
vi.mock('@halo-dev/components', async () => {
  const { createRequire } = await import('node:module')
  const fromHalo = createRequire(import.meta.resolve('@halo-dev/components'))
  return { VDropdown: fromHalo('floating-vue').Dropdown }
})

type Provider = InstanceType<typeof ProviderAudioDelivery>['$props']['provider']

const wait = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

type DeliveryButton = Omit<DOMWrapper<HTMLButtonElement>, 'exists'>

function trackExpanded(button: DeliveryButton) {
  const changes: Array<string | undefined> = []
  const observer = new MutationObserver(() => {
    changes.push(button.attributes('aria-expanded'))
  })
  observer.observe(button.element, { attributes: true, attributeFilter: ['aria-expanded'] })
  return { changes, stop: () => observer.disconnect() }
}

const source = { displayName: '测试音源', serverModel: 'FIXED_UPSTREAM' } as const
let wrapper: ReturnType<typeof mount> | undefined

function render(fields: Partial<Provider>) {
  const host = document.createElement('div')
  host.className = 'wb-matrix-wrap'
  document.body.append(host)
  const view = mount(ProviderAudioDelivery, {
    attachTo: host,
    props: { provider: { ...source, ...fields } },
  })
  wrapper = view
  return view
}

afterEach(() => {
  wrapper?.unmount()
  document.body.replaceChildren()
})

describe('音频传输标签', () => {
  it('未声明普通歌曲传输方式时不猜测，包括旧服务端和仅声明云盘的源', () => {
    const view = render({ cloudTrackDelivery: 'PROXY' })
    expect(view.find('button').exists()).toBe(false)
  })

  it('关闭转发后区分普通直连与只能浏览的云盘', async () => {
    const button = render({
      trackDelivery: 'DIRECT',
      cloudTrackDelivery: 'PROXY',
      cloudPlaybackEnabled: false,
    }).get('button')
    expect(button.text()).toBe('音频直连')
    await button.trigger('mouseenter')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'))
    const popper = document.getElementById(button.attributes('aria-describedby')!)
    expect(popper?.textContent).toContain('云盘仅可浏览')
  })

  it('鼠标快速划过不弹出，静止约 450ms 才显示', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    await button.trigger('mouseenter')
    await wait(150)
    await button.trigger('mouseleave')
    await wait(600)
    expect(button.attributes('aria-expanded')).toBe('false')

    await button.trigger('mouseenter')
    await wait(250)
    expect(button.attributes('aria-expanded')).toBe('false')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'), {
      timeout: 800,
    })
  })

  it('移开后留有宽限，可以把指针移到说明上继续阅读', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    await button.trigger('mouseenter')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'), {
      timeout: 1200,
    })
    const popper = document.getElementById(button.attributes('aria-describedby')!)!
    const expanded = trackExpanded(button)

    await button.trigger('mouseleave')
    await wait(150)
    popper.dispatchEvent(new MouseEvent('mouseenter'))
    await wait(400)
    expect(button.attributes('aria-expanded')).toBe('true')
    expect(expanded.changes).toEqual([])

    popper.dispatchEvent(new MouseEvent('mouseleave'))
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'), {
      timeout: 1200,
    })
    expanded.stop()
  })

  it('在说明与标签之间往返不会重新等待或闪断', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    await button.trigger('mouseenter')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'), {
      timeout: 1200,
    })
    const popper = document.getElementById(button.attributes('aria-describedby')!)!
    const expanded = trackExpanded(button)

    await button.trigger('mouseleave')
    await wait(150)
    popper.dispatchEvent(new MouseEvent('mouseenter'))
    await wait(60)
    popper.dispatchEvent(new MouseEvent('mouseleave'))
    await wait(60)
    await button.trigger('mouseenter')
    await wait(600)

    expect(button.attributes('aria-expanded')).toBe('true')
    expect(expanded.changes).toEqual([])
    expanded.stop()
  })

  it('键盘聚焦不等待悬停延迟', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    button.element.focus()
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'), {
      timeout: 350,
    })
    button.element.blur()
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'), {
      timeout: 1200,
    })
  })

  it('触控点按不等待悬停延迟', async () => {
    vi.stubGlobal('matchMedia', (query: string) => ({ matches: query === '(hover: none)' }))
    try {
      const button = render({ trackDelivery: 'PROXY' }).get('button')
      await button.trigger('mouseenter')
      await wait(550)
      expect(button.attributes('aria-expanded')).toBe('false')
      await button.trigger('click')
      await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'), {
        timeout: 350,
      })
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('鼠标悬停不转移焦点，按 Escape 也能关闭', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    await button.trigger('mouseenter')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'))
    expect(document.activeElement).not.toBe(button.element)
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'))
  })

  it('点击外部可收起', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    await button.trigger('mouseenter')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'), {
      timeout: 1200,
    })
    document.body.click()
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'), {
      timeout: 1200,
    })
  })

  it('悬停后再点按不会重复开闭', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    const expanded = trackExpanded(button)
    await button.trigger('mouseenter')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'), {
      timeout: 1200,
    })
    await button.trigger('click')
    await button.trigger('focus')
    await wait(600)
    expanded.stop()
    expect(expanded.changes).toEqual(['true'])
    expect(button.attributes('aria-expanded')).toBe('true')
  })

  it('点按时获得焦点仍能展开，移开焦点后收起', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    button.element.focus()
    await button.trigger('click')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'))
    button.element.blur()
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'))
    expect(document.body.classList.contains('v-popper--some-open--tooltip')).toBe(false)
  })

  it('只在说明可见时截获 Escape，第二次可关闭所在抽屉', async () => {
    const view = render({ trackDelivery: 'DIRECT' })
    const button = view.get('button')
    const escape = vi.fn<(event: KeyboardEvent) => void>()
    view.element.parentElement!.addEventListener('keydown', escape)
    button.element.focus()
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'))
    await button.trigger('keydown', { key: 'Escape' })
    expect(escape).not.toHaveBeenCalled()
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'))
    await button.trigger('keydown', { key: 'Escape' })
    expect(escape).toHaveBeenCalledTimes(1)
  })

  it.each([
    [
      'hover',
      { trackDelivery: 'DIRECT', cloudTrackDelivery: 'PROXY' },
      '直连优先',
      '私有云盘音频由站点转发',
    ],
    ['focus', { trackDelivery: 'DIRECT' }, '音频直连', '不占用站点带宽'],
    [
      'click',
      { trackDelivery: 'PROXY', serverModel: 'ADMIN_MANAGED_SERVER' },
      '站点转发',
      '内网曲库',
    ],
    ['click', { trackDelivery: 'PROXY' }, '站点转发', '播放会占用站点带宽'],
  ] as const)('%s 可打开%s的详细说明，Escape 关闭', async (event, fields, label, text) => {
    const view = render(fields)
    const button = view.get('button')
    expect(button.text()).toBe(label)
    expect(button.attributes('aria-label')).toContain('测试音源')
    expect(button.attributes('aria-expanded')).toBe('false')
    if (event === 'focus') button.element.focus()
    else await button.trigger(event === 'hover' ? 'mouseenter' : event)
    const focused = document.activeElement
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'))
    const id = button.attributes('aria-describedby')!
    const tip = document.getElementById(id)
    expect(tip?.querySelector('[role=tooltip]')?.textContent).toContain(text)
    expect(tip?.closest('.wb-matrix-wrap')).toBeNull()
    expect(document.activeElement).toBe(focused)
    await button.trigger('keydown', { key: 'Escape' })
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'))
  })
})
