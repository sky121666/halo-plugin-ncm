import { mount } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import ProviderAudioDelivery from '../views/providers/ProviderAudioDelivery.vue'

// Halo re-exports this widget. Load its actual dependency without pulling in the entire console.
vi.mock('@halo-dev/components', async () => {
  const { createRequire } = await import('node:module')
  const fromHalo = createRequire(import.meta.resolve('@halo-dev/components'))
  return { VDropdown: fromHalo('floating-vue').Dropdown }
})

type Provider = InstanceType<typeof ProviderAudioDelivery>['$props']['provider']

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

  it('点按时获得焦点仍能展开，移开焦点后收起', async () => {
    const button = render({ trackDelivery: 'DIRECT' }).get('button')
    button.element.focus()
    await button.trigger('click')
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('true'))
    button.element.blur()
    await vi.waitFor(() => expect(button.attributes('aria-expanded')).toBe('false'))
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
