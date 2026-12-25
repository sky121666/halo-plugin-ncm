import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { MusicTrafficRow, MusicTrafficSummary } from '@/api'
import ConsoleProvidersView from '../views/ConsoleProvidersView.vue'
import ProviderTraffic from '../views/providers/ProviderTraffic.vue'

interface Request {
  url: string
  method: string
  signal: AbortSignal
  timeout: number
}

const { traffic, matrix } = vi.hoisted(() => ({
  traffic: vi.fn<(request: Request) => Promise<{ data: MusicTrafficSummary }>>(),
  matrix: vi.fn<(url: string) => void>(),
}))

// 保留生成的 SDK，验证无路径参数的选项确实传到了 Axios。
vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: {
    defaults: {},
    request(config: Request) {
      if (config.url.endsWith('/traffic/summary')) return traffic(config)
      matrix(config.url)
      if (config.url.endsWith('/providers')) {
        return { data: { items: [{ id: 'a', displayName: '甲', badge: { glyph: '甲' } }] } }
      }
      if (config.url.endsWith('/policy')) {
        return { data: { enabled: true, publicReadMode: 'ALL', bindMode: 'AUTHENTICATED' } }
      }
      if (config.url.endsWith('/quota')) {
        return { data: { effectiveMaxBindings: 6, occupied: 1, maxAllowedBindings: 32 } }
      }
      throw new Error('意外请求 ' + config.url)
    },
  },
}))
vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({}),
  onBeforeRouteLeave: () => undefined,
  onBeforeRouteUpdate: () => undefined,
}))
vi.mock('@halo-dev/components', () => {
  const empty = { render: () => null }
  return {
    VCard: { template: '<section><slot name="header" /><slot /></section>' },
    VSpace: { template: '<div><slot /></div>' },
    VAlert: empty,
    VButton: empty,
    VDropdown: empty,
    VDropdownItem: empty,
    VDropdownDivider: empty,
    VEmpty: empty,
    VLoading: empty,
    VModal: empty,
    VSwitch: empty,
    VTag: empty,
  }
})

const providers = [
  { id: 'a', displayName: '甲' },
  { id: 'nas', displayName: '曲库' },
  { id: 'idle', displayName: '乙' },
]

function row(provider: string, kind: string, rate: number, first = 0, last = 0): MusicTrafficRow {
  return {
    provider,
    kind,
    bytesPerSecond: rate,
    todayBytes: 1024 ** 2,
    monthBytes: 1024 ** 3,
    recentBytes: [first, ...Array<number>(58).fill(0), last],
  }
}

function response(...items: MusicTrafficRow[]) {
  return { data: { zoneId: 'Asia/Shanghai', windowSeconds: 5, items } }
}

function deferredResponse() {
  let resolve!: (value: ReturnType<typeof response>) => void
  let reject!: (reason: Error) => void
  const promise = new Promise<ReturnType<typeof response>>((ok, fail) => {
    resolve = ok
    reject = fail
  })
  return { promise, resolve, reject }
}

function render() {
  return mount(ProviderTraffic, { props: { providers } })
}

function visibility(hidden: boolean) {
  vi.spyOn(document, 'hidden', 'get').mockReturnValue(hidden)
  document.dispatchEvent(new Event('visibilitychange'))
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  traffic.mockReset().mockResolvedValue(response())
  matrix.mockClear()
})

enableAutoUnmount(afterEach)
afterEach(() => {
  vi.restoreAllMocks()
  vi.useRealTimers()
})

it('默认收起，展开只读一次汇总，收起取消请求且不触碰名额草稿', async () => {
  const pending = deferredResponse()
  traffic.mockReturnValueOnce(pending.promise)
  const view = mount(ConsoleProvidersView, {
    global: { stubs: { FormKit: true, ProviderInspectorDrawer: true, ProviderServerModals: true } },
  })
  await flushPromises()
  const button = view.get('.wb-head [aria-expanded]')
  expect(button.text()).toBe('转发流量')
  expect(button.attributes('aria-expanded')).toBe('false')
  await view.get('[aria-label="增加名额"]').trigger('click')
  await vi.advanceTimersByTimeAsync(5000)
  expect(traffic).not.toHaveBeenCalled()
  expect(matrix).toHaveBeenCalledTimes(3)
  await button.trigger('click')
  await flushPromises()
  expect(button.attributes('aria-controls')).toBe(view.get('.traffic').attributes('id'))
  expect(traffic).toHaveBeenCalledExactlyOnceWith(
    expect.objectContaining({
      url: '/apis/console.api.music.5ee.net/v1alpha1/traffic/summary',
      method: 'GET',
      timeout: 10000,
      signal: expect.any(AbortSignal),
    }),
  )
  await button.trigger('click')
  expect(traffic.mock.calls[0]![0].signal.aborted).toBe(true)
  pending.resolve(response())
  await flushPromises()
  await vi.advanceTimersByTimeAsync(5000)
  expect(view.find('.traffic').exists()).toBe(false)
  expect(traffic).toHaveBeenCalledTimes(1)
  await button.trigger('click')
  await flushPromises()
  await vi.advanceTimersByTimeAsync(2000)
  expect(traffic).toHaveBeenCalledTimes(3)
  expect(matrix).toHaveBeenCalledTimes(3)
  expect(view.get<HTMLInputElement>('[aria-label="甲名额上限"]').element.value).toBe('7')
  expect(view.get('.wb-dirty-bar').text()).toContain('1 项待应用')
})

it('按矩阵顺序合并各类流量，云盘明细不重复计入，切换类型直接重算数字和逐秒趋势', async () => {
  traffic.mockResolvedValue(
    response(
      row('nas', 'AUDIO', 2048, 0, 60),
      row('a', 'AUDIO', 512, 40),
      row('a', 'CLOUD', 1024, 0, 10),
      row('a', 'COVER', 512, 0, 10),
    ),
  )
  const view = render()
  await flushPromises()
  const table = () =>
    view.findAll('tbody tr').map((tr) => tr.findAll('th,td').map((cell) => cell.text()))
  const trend = () =>
    view
      .get('tbody polyline')
      .attributes('points')!
      .split(' ')
      .map((p) => Number(p.split(',')[1]))
  const filters = view.findAll('[aria-pressed]')
  expect(filters[0]!.attributes('aria-pressed')).toBe('true')
  expect(table()).toEqual([
    ['合计', '4 KiB/s', '4 MiB', '4 GiB'],
    ['甲', '2 KiB/s', '3 MiB', '3 GiB'],
    ['其中云盘', '1 KiB/s', '1 MiB', '1 GiB'],
    ['曲库', '2 KiB/s', '1 MiB', '1 GiB'],
    ['乙', '0 B/s', '0 B', '0 B'],
  ])
  expect(trend()).toHaveLength(60)
  expect(trend()[0]).toBeLessThan(trend()[1]!)
  expect(trend()[59]).toBeLessThan(trend()[0]!)
  await filters[1]!.trigger('click')
  expect(table()[0]).toEqual(['合计', '3.5 KiB/s', '3 MiB', '3 GiB'])
  expect(table()[1]).toEqual(['甲', '1.5 KiB/s', '2 MiB', '2 GiB'])
  await filters[2]!.trigger('click')
  expect(table()[0]).toEqual(['合计', '512 B/s', '1 MiB', '1 GiB'])
  expect(view.text()).not.toContain('其中云盘')
  expect(trend()[0]).toBe(trend()[1])
  expect(trend()[59]).toBeLessThan(trend()[0]!)
  expect(traffic).toHaveBeenCalledTimes(1)
})

it('空快照保留统计范围、音源和零线，口径按需展开', async () => {
  const view = render()
  await flushPromises()
  expect(view.get('thead').text()).toContain('近 60 秒')
  for (const label of ['实时', '今日', '本月', '音频（含云盘）', '封面', '曲库']) {
    expect(view.text()).toContain(label)
  }
  expect(view.findAll('tbody tr')).toHaveLength(4)
  expect(view.get('tbody td').text()).toBe('0 B/s')
  const heights = view
    .get('tbody polyline')
    .attributes('points')!
    .split(' ')
    .map((p) => p.split(',')[1])
  expect(heights).toHaveLength(60)
  expect(new Set(heights).size).toBe(1)
  expect(view.text()).not.toContain('服务器时区')
  await view.get('[aria-label="统计口径"]').trigger('click')
  expect(view.text()).toContain('当前节点近 5 秒平均')
  expect(view.text()).toContain('服务器时区（Asia/Shanghai）')
  expect(view.text()).toContain('直连不计')
})

it('已移除音源也有明细，单位随流量变化，跨单位舍入不显示 1024 KiB', async () => {
  traffic.mockResolvedValue(
    response({
      ...row('archive', 'AUDIO', 1024 ** 2 - 1),
      todayBytes: 1.5 * 1024 ** 3,
      monthBytes: 2 * 1024 ** 4,
    }),
  )
  const view = render()
  await flushPromises()
  expect(
    view
      .get('tbody tr:last-child')
      .findAll('th,td')
      .map((cell) => cell.text()),
  ).toEqual(['archive', '1 MiB/s', '1.5 GiB', '2 TiB'])
})

it('隐藏时暂停，慢请求不重叠，恢复后忽略旧请求，卸载终止后续更新', async () => {
  visibility(true)
  const late = deferredResponse()
  const last = deferredResponse()
  traffic
    .mockReturnValueOnce(late.promise)
    .mockResolvedValueOnce(response(row('a', 'AUDIO', 24)))
    .mockReturnValueOnce(last.promise)
  const view = render()
  await flushPromises()
  expect(traffic).not.toHaveBeenCalled()
  visibility(false)
  await flushPromises()
  await vi.advanceTimersByTimeAsync(12000)
  expect(traffic).toHaveBeenCalledTimes(1)
  visibility(true)
  expect(traffic.mock.calls[0]![0].signal.aborted).toBe(true)
  await vi.advanceTimersByTimeAsync(6000)
  expect(traffic).toHaveBeenCalledTimes(1)
  visibility(false)
  await flushPromises()
  late.resolve(response(row('a', 'AUDIO', 42)))
  await flushPromises()
  expect(view.get('tbody td').text()).toBe('24 B/s')
  await vi.advanceTimersByTimeAsync(1999)
  expect(traffic).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(1)
  expect(traffic).toHaveBeenCalledTimes(3)
  view.unmount()
  expect(traffic.mock.calls[2]![0].signal.aborted).toBe(true)
  last.reject(new Error('cancelled'))
  visibility(true)
  visibility(false)
  await vi.advanceTimersByTimeAsync(10000)
  expect(traffic).toHaveBeenCalledTimes(3)
})

it('残缺数据不绘图不补零，失败后退避，成功恢复；再失败时标明上次数据', async () => {
  traffic
    .mockResolvedValueOnce(response({ ...row('a', 'CLOUD', 100), recentBytes: [1, 2] }))
    .mockRejectedValueOnce(new Error('timeout'))
    .mockResolvedValueOnce(response(row('a', 'AUDIO', 256)))
    .mockRejectedValueOnce({ isAxiosError: true, response: { status: 403 } })
  const view = render()
  const status = view.get('[role="status"]')
  expect(status.text()).toBe('正在更新流量')
  expect(status.element.closest('.traffic-toolbar')).toBeTruthy()
  await flushPromises()
  expect(status.text()).toContain('失败')
  expect(view.find('tbody svg').exists()).toBe(false)
  expect(view.get('tbody td').text()).toBe('—')
  await vi.advanceTimersByTimeAsync(3999)
  expect(traffic).toHaveBeenCalledTimes(1)
  await vi.advanceTimersByTimeAsync(8000)
  expect(traffic).toHaveBeenCalledTimes(2)
  await vi.advanceTimersByTimeAsync(1)
  expect(status.text()).toBe('')
  expect(view.get('tbody td').text()).toBe('256 B/s')
  await vi.advanceTimersByTimeAsync(2000)
  expect(view.get('[role="status"]').text()).toContain('显示上次数据')
  expect(view.get('thead').text()).toContain('上次速率')
  expect(view.get('tbody td').text()).toBe('256 B/s')
  await vi.advanceTimersByTimeAsync(60000)
  expect(traffic).toHaveBeenCalledTimes(4)
  // A 403 stops the current session. Returning to the tab starts a new one.
  visibility(true)
  traffic.mockResolvedValueOnce(response(row('a', 'AUDIO', 512)))
  visibility(false)
  await flushPromises()
  expect(traffic).toHaveBeenCalledTimes(5)
  expect(view.get('[role="status"]').element).toBe(status.element)
  expect(status.text()).toBe('')
  expect(view.get('tbody td').text()).toBe('512 B/s')
})
