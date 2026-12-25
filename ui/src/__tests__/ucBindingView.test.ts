import { flushPromises, mount } from '@vue/test-utils'
import type { AxiosRequestConfig } from 'axios'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import UcBindingView from '../views/UcBindingView.vue'

const toast = vi.hoisted(() => ({
  success: vi.fn<(message: string) => void>(),
  warning: vi.fn<(message: string) => void>(),
  error: vi.fn<(message: string) => void>(),
}))
const http = vi.hoisted(() => ({
  send: vi.fn<(req: AxiosRequestConfig) => Promise<{ data: unknown }>>(),
  query: {} as Record<string, string>,
}))
const confirmRelease = vi.hoisted(() => vi.fn<(options: { onConfirm: () => Promise<void> }) => void>())

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: {
    defaults: {},
    request: http.send,
    get: (url: string) => http.send({ method: 'GET', url }),
  },
}))
vi.mock('vue-router', () => ({
  useRoute: () => ({ query: http.query }),
  useRouter: () => ({ hasRoute: () => true, push: vi.fn<(to: unknown) => void>() }),
}))
vi.mock('../views/uc/UcBindModal.vue', () => ({
  default: {
    props: ['provider', 'initialFlowId', 'expectedBindingId'],
    template: '<aside v-if="provider" :data-flow="initialFlowId || \'\'" :data-target="expectedBindingId">{{ provider.id }}</aside>',
  },
}))
vi.mock('@halo-dev/components', async () => {
  const { defineComponent, h } = await import('vue')
  const block = defineComponent({
    setup:
      (_, { slots }) =>
      () =>
        h('div', slots.default?.()),
  })
  return {
    VPageHeader: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('header', slots.actions?.()),
    }),
    VPageShell: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('div', { class: 'v-page' }, [slots.header?.(), slots.default?.()]),
    }),
    VButton: defineComponent({
      props: ['label'],
      setup:
        (props, { slots }) =>
        () =>
          h('button', props.label ? { 'aria-label': props.label } : {}, slots.default?.()),
    }),
    VAvatar: { render: () => h('img') },
    VAlert: block,
    VLoading: block,
    VEmpty: block,
    VSpace: block,
    VTag: defineComponent({
      props: { color: String, size: String, dot: Boolean },
      setup:
        (props, { slots }) =>
        () =>
          h(
            'span',
            { class: 'v-tag', 'data-color': props.color, 'data-dot': props.dot ? 'true' : undefined },
            slots.default?.(),
          ),
    }),
    VDropdown: defineComponent({
      setup:
        (_, { slots }) =>
        () =>
          h('div', [slots.default?.(), slots.popper?.()]),
    }),
    VDropdownDivider: block,
    VDropdownItem: defineComponent({
      emits: ['click'],
      setup:
        (_, { slots, emit }) =>
        () =>
          h('button', { type: 'button', onClick: () => emit('click') }, slots.default?.()),
    }),
    Toast: toast,
    Dialog: { warning: confirmRelease },
  }
})

const source = (id = 'qq', readable = true) => ({
  id,
  displayName: id,
  enabled: true,
  order: 1,
  capabilities: ['AUTH', 'LIBRARY_READ'],
  operations: ['AUTH', 'PROFILE'],
  authFlows: [{ id: 'qr', kind: 'QR' }],
  badge: { glyph: 'Q', color: '#222' },
  effective: {
    ownerKey: 'member',
    bound: true,
    bindingId: 'first',
    canBind: true,
    canReadLibrary: readable,
    canWrite: readable,
  },
})
const status = (state = 'ACTIVE', nickname = 'Stored') => ({
  bound: true,
  denied: false,
  binding: { status: state, bindingId: 'first', profile: { nickname, avatarUrl: '/avatar.jpg' } },
})
const bindingUrl = '/apis/uc.api.music.5ee.net/v1alpha1/providers/qq/binding/status'
const requests = () => http.send.mock.calls.map(([req]) => req.url)
let sources: ReturnType<typeof source>[]
let read: (url: string) => Promise<unknown>
let view: ReturnType<typeof mount>

async function enter() {
  view = mount(UcBindingView)
  await flushPromises()
}

beforeEach(() => {
  sources = [source()]
  read = async () => status()
  http.send.mockImplementation(async ({ url = '' }) => {
    if (url.endsWith('/branding')) return { data: { title: 'Music' } }
    if (url.endsWith('/providers')) return { data: { items: sources } }
    if (url.includes('/binding/status')) return { data: await read(url) }
    throw Error('unexpected live profile request')
  })
})

afterEach(() => {
  view?.unmount()
  delete http.query.provider
  vi.resetAllMocks()
})

it('uses the SDK to check a readable binding once on entry and refresh without a second profile GET', async () => {
  await enter()
  expect(requests().filter((url) => url?.includes('/providers/'))).toEqual([
    bindingUrl + '?refreshProfile=true',
  ])
  const req = http.send.mock.calls.find(([req]) => req.url?.startsWith(bindingUrl))![0]
  expect(req.headers).toMatchObject({ 'X-Music-Expected-Owner': 'member' })
  expect(view.text()).toContain('Stored')
  expect(view.text()).toContain('有效')
  expect(view.get('img').attributes('src')).toBe('/avatar.jpg')
  expect(view.get('.v-tag').attributes('data-color')).toBe('success')
  expect(view.get('.v-tag').attributes('data-dot')).toBe('true')
  read = async () => status('ACTIVE', 'Fresh')
  await view.get('[aria-label="刷新连接状态"]').trigger('click')
  await flushPromises()
  expect(view.text()).toContain('Fresh')
  expect(requests().filter((url) => url?.includes('/providers/'))).toHaveLength(2)
})

it('offers reconnection in place and keeps account management available without unbinding', async () => {
  read = async () => status('REBIND_REQUIRED')
  await enter()
  expect(view.text()).toContain('登录已失效')
  expect(view.text()).not.toContain('可写曲库')
  expect(view.get('.v-tag').attributes('data-color')).toBe('danger')
  expect(view.find('[aria-label="账号操作"]').exists()).toBe(true)
  await view
    .findAll('button')
    .find((b) => b.text() === '重新连接')!
    .trigger('click')
  expect(view.get('aside').text()).toBe('qq')
  expect(requests().some((url) => url?.includes('/unbind'))).toBe(false)
})

it('only suggests reimport for a rejected binding with permission and a Cookie flow', async () => {
  const account = source('netease')
  account.authFlows.push({ id: 'cookie', kind: 'COOKIE' })
  sources = [account, source('qq')]
  read = async () => status('REBIND_REQUIRED')
  await enter()
  const cards = view.findAll('article')
  expect(cards[0]!.text()).toContain('重新导入 Cookie')
  expect(cards[0]!.text()).toContain('重新连接')
  expect(cards[1]!.text()).not.toContain('Cookie')
  account.effective.canBind = false
  await view.get('[aria-label="刷新连接状态"]').trigger('click')
  await flushPromises()
  expect(view.get('article').text()).not.toContain('Cookie')
  expect(view.get('article').text()).not.toContain('重新连接')
  account.effective.canBind = true
  read = async () => ({ ...status(), profileUnavailable: true })
  await view.get('[aria-label="刷新连接状态"]').trigger('click')
  await flushPromises()
  expect(view.get('article').text()).toContain('资料暂未更新')
  expect(view.get('article').text()).not.toContain('重新导入 Cookie')
  expect(view.get('article').text()).not.toContain('重新连接')
})

it.each([
  ['ACTIVE', status(), 'success', '登录有效', '有效'],
  ['PENDING_RECOVERY', status('PENDING_RECOVERY'), 'warning', '恢复中', '恢复中'],
  ['UNBOUND', { bound: false, denied: false }, 'warning', '已解绑', '未连接'],
  ['DENIED', { ...status(), denied: true }, 'error', '无访问权限', '已限制'],
  ['REBIND_REQUIRED', status('REBIND_REQUIRED'), 'error', '登录已失效', '已失效'],
  ['UNAVAILABLE', { ...status(), profileUnavailable: true }, 'warning', '暂无法验证', '暂无法验证'],
  ['INCOMPLETE', { bound: true, denied: false }, 'warning', '暂无法验证', '暂无法验证'],
] as const)('reports the current verification result for %s', async (_, next, kind, message, card) => {
  await enter()
  read = async () => next
  await view.findAll('button').find((b) => b.text() === '验证有效性')!.trigger('click')
  await flushPromises()
  expect(toast[kind]).toHaveBeenCalledWith(expect.stringContaining(message))
  expect(toast.success).toHaveBeenCalledTimes(kind === 'success' ? 1 : 0)
  expect(view.get('article').text()).toContain(card)
})

it('ignores a verification which returns after a newer account refresh', async () => {
  await enter()
  let resolve!: (value: unknown) => void
  read = () => new Promise((done) => { resolve = done })
  const verify = view.findAll('button').find((b) => b.text() === '验证有效性')!
  await verify.trigger('click')
  await flushPromises()
  read = async () => status('REBIND_REQUIRED')
  await view.get('[aria-label="刷新连接状态"]').trigger('click')
  await flushPromises()
  resolve(status())
  await flushPromises()
  expect(toast.success).not.toHaveBeenCalled()
  expect(view.get('.v-tag').text()).toBe('已失效')
})

it('offers a deliberate same-account Cookie update for the current binding without unbinding', async () => {
  const account = source('netease')
  account.authFlows.push({ id: 'cookie', kind: 'COOKIE' })
  sources = [account, source('qq')]
  http.query.provider = 'netease'
  await enter()
  expect(view.find('aside').exists()).toBe(false)
  const buttons = view.findAll('button').filter((b) => b.text() === '更新 Cookie')
  expect(buttons).toHaveLength(1)
  await buttons[0]!.trigger('click')
  const dialog = view.get('aside')
  expect(dialog.text()).toBe('netease')
  expect(dialog.attributes('data-target')).toBe('first')
  expect(dialog.attributes('data-flow')).toBe('cookie')
  expect(requests().some((url) => url?.includes('/unbind'))).toBe(false)
})

it.each([
  ['denied', { ...status(), denied: true }],
  ['unbound', { bound: false }],
  ['pending', status('PENDING_RECOVERY')],
  ['expired', status('REBIND_REQUIRED')],
  ['reserved', { ...status(), activeReservation: { opId: 'other' } }],
  ['no permission', status()],
] as const)('does not offer Cookie updates for %s', async (reason, next) => {
  const account = source('netease')
  account.authFlows.push({ id: 'cookie', kind: 'COOKIE' })
  account.effective.canBind = reason !== 'no permission'
  sources = [account]
  read = async () => next
  await enter()
  expect(view.text()).not.toContain('更新 Cookie')
})

it.each([true, false])('lets a bound user release an interrupted update without unbinding (canceled=%s)', async (canceled) => {
  const account = source('netease')
  account.authFlows.push({ id: 'cookie', kind: 'COOKIE' })
  sources = [account]
  read = async () => ({
    ...status(), activeReservation: { opId: 'stale', slotDeadline: '2026-12-22T01:02:00Z' },
  })
  await enter()
  expect(view.text()).toContain('占位截止')
  expect(view.text()).not.toContain('更新 Cookie')
  await view.findAll('button').find((b) => b.text() === '释放')!.trigger('click')
  expect(confirmRelease).toHaveBeenCalledOnce()
  http.send.mockResolvedValueOnce({ data: { canceled, opId: 'stale' } })
  read = async () => status()
  await confirmRelease.mock.calls[0]![0].onConfirm()
  await flushPromises()
  const cancel = http.send.mock.calls.find(([r]) => r.url?.endsWith('/binding/cancel'))![0]
  expect(cancel.headers).toMatchObject({ 'X-Music-Expected-Owner': 'member' })
  expect(JSON.parse(cancel.data)).toEqual({ opId: 'stale' })
  expect(requests().some((u) => u?.endsWith('/unbind'))).toBe(false)
  expect(toast.success).toHaveBeenCalledTimes(canceled ? 1 : 0)
  expect(view.text()).toContain('更新 Cookie')
  expect(view.text()).not.toContain('占位截止')
})

it('does not probe profiles without library access, a binding or PROFILE support', async () => {
  const signedOut = source('netease')
  signedOut.effective.bound = false
  const unsupported = source('local')
  unsupported.operations = ['AUTH']
  sources = [source('qq', false), signedOut, unsupported]
  read = async (url) => (url.includes('netease') ? { bound: false, denied: false } : status())
  await enter()
  expect(requests().filter((url) => url?.includes('/providers/'))).toHaveLength(3)
  expect(
    requests().some((url) => url?.includes('refreshProfile') || url?.includes('/me/profile')),
  ).toBe(false)
  expect(view.get('article').text()).toContain('曲库不可用')
  expect(view.get('article').get('.v-tag').attributes('data-color')).toBe('warning')
  const local = view.findAll('article')[2]!
  expect(local.get('.v-tag').text()).toBe('未验证')
  expect(local.text()).not.toContain('验证有效性')
})

it('does not claim a new binding is verified when the provider list was signed out', async () => {
  sources[0]!.effective.bound = false
  await enter()
  expect(requests()).toContain(bindingUrl)
  expect(view.get('.v-tag').text()).toBe('未验证')
  await view.findAll('button').find((b) => b.text() === '验证有效性')!.trigger('click')
  await flushPromises()
  expect(view.get('.v-tag').text()).toBe('有效')
})

it('retains the nickname on transient errors and does not prompt for a new login', async () => {
  read = async () => ({ ...status(), profileUnavailable: true })
  await enter()
  expect(view.text()).toContain('Stored')
  expect(view.text()).toContain('资料暂未更新')
  expect(view.text()).not.toContain('重新连接')
  expect(view.get('.v-tag').attributes('data-color')).toBe('warning')
})

it('forgets an old binding on a failed refresh and never auto-opens a bind dialog on error', async () => {
  sources = [source(), source('netease')]
  http.query.provider = 'qq'
  await enter()
  read = async (url) => {
    if (url.startsWith(bindingUrl)) throw Error('temporary')
    return status('ACTIVE', 'Other')
  }
  await view.get('[aria-label="刷新连接状态"]').trigger('click')
  await flushPromises()
  expect(view.text()).not.toContain('Stored')
  expect(view.text()).toContain('Other')
  expect(view.text()).toContain('状态读取失败')
  expect(view.find('aside').exists()).toBe(false)
  expect(view.get('article').find('button').exists()).toBe(false)
})

it('blocks the reconnect action when the owner has been denied', async () => {
  read = async () => ({ ...status('REBIND_REQUIRED'), denied: true })
  http.query.provider = 'qq'
  await enter()
  expect(view.text()).toContain('已限制')
  expect(view.text()).not.toContain('重新连接')
  expect(view.find('aside').exists()).toBe(false)
})

it('keeps the five provider cards independent when only one needs reconnection', async () => {
  const unbound = source('subsonic', false)
  unbound.effective.bound = false
  sources = [source('netease'), source('qq'), source('kugou', false), source('fnmusic'), unbound]
  read = async (url) => {
    if (url.includes('/kugou/')) return status('REBIND_REQUIRED', 'K')
    if (url.includes('/fnmusic/')) return { ...status('ACTIVE', 'NAS'), profileUnavailable: true }
    if (url.includes('/subsonic/')) return { bound: false, denied: false }
    return status()
  }
  await enter()
  const cards = view.findAll('article')
  expect(cards).toHaveLength(5)
  expect(cards[0]!.get('.v-tag').attributes('data-color')).toBe('success')
  expect(cards[1]!.get('.v-tag').attributes('data-color')).toBe('success')
  expect(cards[2]!.get('.v-tag').attributes('data-color')).toBe('danger')
  expect(cards[2]!.text()).toContain('重新连接')
  expect(cards[3]!.get('.v-tag').attributes('data-color')).toBe('warning')
  expect(cards[3]!.text()).toContain('资料暂未更新')
  expect(cards[3]!.text()).not.toContain('重新连接')
  expect(cards[4]!.text()).toContain('未连接')
  const reads = requests().filter((url) => url?.includes('/providers/'))
  expect(reads).toHaveLength(5)
  for (const p of sources) {
    const query = p.effective.canReadLibrary ? '?refreshProfile=true' : ''
    expect(reads).toContain(bindingUrl.replace('/qq/', `/${p.id}/`) + query)
  }
})

it('hides the music page shortcut while the playback page is disabled', async () => {
  const { refreshMusicBranding } = await import('../composables/useMusicBranding')
  await enter()
  expect(view.text()).toContain('音乐页')
  http.send.mockResolvedValueOnce({ data: { title: 'Music', pageEnabled: false } })
  try {
    await refreshMusicBranding()
    expect(view.text()).not.toContain('音乐页')
    expect(view.text()).toContain('Stored')
  } finally {
    await refreshMusicBranding()
  }
})

it('shows validity badge, auth method, verified time, manual verify action and passes initialFlowId', async () => {
  const account = source('netease')
  account.authFlows.push({ id: 'cookie', kind: 'COOKIE' })
  sources = [account]
  read = async () => ({
    bound: true,
    denied: false,
    binding: {
      status: 'ACTIVE',
      bindingId: 'first',
      authFlowId: 'cookie',
      verifiedAt: '2026-12-22T01:02:00Z',
      profile: { nickname: 'CookieUser', avatarUrl: '/avatar.jpg' },
    },
  })
  await enter()
  expect(view.get('.v-tag').text()).toBe('有效')
  expect(view.text()).toContain('已验证')
  expect(view.text()).toContain('Cookie · 可写曲库')

  read = async () => ({
    bound: true,
    denied: false,
    binding: {
      status: 'REBIND_REQUIRED',
      bindingId: 'first',
      authFlowId: 'cookie',
      verifiedAt: '2026-12-22T01:02:00Z',
      profile: { nickname: 'CookieUser', avatarUrl: '/avatar.jpg' },
    },
  })
  const verifyBtn = view.findAll('button').find((b) => b.text() === '验证有效性')
  expect(verifyBtn).toBeTruthy()
  await verifyBtn!.trigger('click')
  await flushPromises()
  expect(toast.error).toHaveBeenCalledWith(expect.stringContaining('登录已失效'))
  expect(view.get('.v-tag').text()).toBe('已失效')

  await view.findAll('button').find((b) => b.text() === '重新连接')!.trigger('click')
  expect(view.get('aside').attributes('data-flow')).toBe('cookie')
  expect(view.text()).toContain('通知配置')
})
