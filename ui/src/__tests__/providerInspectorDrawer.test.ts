import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { MusicAccountsAuditResponse, MusicDenylistResponse, MusicProviderView } from '@/api'
import ProviderInspectorDrawer from '../views/providers/ProviderInspectorDrawer.vue'

type Read<T> = (params: { p: string }, options: { signal: AbortSignal }) => Promise<{ data: T }>
type Write = (params: Record<string, unknown>) => Promise<void>

const sdk = vi.hoisted(() => ({
  listConsoleProviderAccounts: vi.fn<Read<MusicAccountsAuditResponse>>(),
  listConsoleDenylist: vi.fn<Read<MusicDenylistResponse>>(),
  removeConsoleDenylist: vi.fn<Write>(),
  revokeConsoleBinding: vi.fn<Write>(),
  cancelConsoleReservation: vi.fn<Write>(),
  verifyConsoleBinding: vi.fn<(params: Record<string, unknown>) => Promise<{ data: { outcome: string; message: string; status: string; notified: boolean; bindingId: string } }>>(),
}))
const toast = vi.hoisted(() => ({
  error: vi.fn<(message: string) => void>(),
  warning: vi.fn<(message: string) => void>(),
  success: vi.fn<(message: string) => void>(),
}))

vi.mock('@/api', () => ({
  MUSIC_WRITE_HEADER: { xMusicRequest: '1' },
  musicConsoleApi: sdk,
  formatApiError: (_error: unknown, fallback: string) => fallback,
}))
vi.mock('@halo-dev/components', () => {
  const button = { template: '<button><slot /></button>' }
  const empty = { render: () => null }
  return {
    Toast: toast,
    VAvatar: empty,
    VButton: button,
    VDropdown: { template: '<div><slot /><slot name="popper" /></div>' },
    VDropdownItem: { props: ['type'], template: '<button :data-type="type"><slot /></button>' },
    VLoading: { template: '<div role="status">加载中</div>' },
    VPopover: { template: '<div><slot :open="false" /><slot name="content" /></div>' },
    VTabbar: empty,
    VTag: {
      props: { color: String, size: String, dot: Boolean },
      template: `<span class="v-tag" :data-color="color" :data-dot="dot ? 'true' : undefined"><slot /></span>`,
    },
    VPagination: {
      props: ['page', 'size'],
      template: `<button class="next" @click="$emit('update:page', page + 1)">{{ page }}/{{ size }}</button>`,
    },
    VModal: { props: ['visible'], template: '<div v-if="visible" class="pool"><slot /></div>' },
    VDialog: {
      name: 'VDialog',
      props: ['visible', 'description', 'onConfirm'],
      emits: ['update:visible', 'close'],
      template: `<div v-if="visible">
        <button class="confirm" @click="confirm">{{ description }}</button>
        <button class="dismiss" @click="$emit('update:visible', false)">取消</button>
      </div>`,
      methods: {
        async confirm(this: { onConfirm: () => Promise<void>; $emit: (event: string, value?: boolean) => void }) {
          await this.onConfirm()
          this.$emit('update:visible', false)
        },
      },
    },
  }
})

function provider(id: string) {
  return {
    id,
    displayName: '音源' + id,
    badge: { glyph: id, color: '#000' },
    accessModel: 'ACCOUNT_ONLY',
    operations: ['PROFILE'],
  } as MusicProviderView
}

function accounts(id: string, count = 1, label = id): { data: MusicAccountsAuditResponse } {
  const bindings = Array.from({ length: count }, (_, i) => ({
    accountId: '账号' + label + i,
    bindingId: 'binding-' + i,
    ownerKey: '用户' + label + i,
    status: 'ACTIVE' as const,
    authFlowId: i === 0 ? 'cookie' : undefined,
    verifiedAt: '2026-12-22T01:02:00Z',
  }))
  const reservations = [
    {
      ownerKey: '占位' + label,
      flowId: 'flow',
      opId: 'op',
      kind: 'NEW' as const,
      slotDeadline: '2026-01-01T00:00:00Z',
    },
  ]
  return { data: { provider: id, poolVersion: 1, bindings, reservations } }
}

function pending<T>() {
  let resolve!: (value: T) => void
  let reject!: (error: Error) => void
  const promise = new Promise<T>((ok, fail) => {
    resolve = ok
    reject = fail
  })
  return { promise, resolve, reject }
}

function render() {
  return mount(ProviderInspectorDrawer, {
    props: { provider: provider('A'), quota: null },
    global: {
      stubs: {
        teleport: true,
        FormKit: { template: `<button class="submit" @click="$emit('submit')">提交</button>` },
      },
    },
  })
}

enableAutoUnmount(afterEach)
beforeEach(() => {
  vi.resetAllMocks()
  sdk.listConsoleProviderAccounts.mockImplementation(async ({ p }) => accounts(p))
  sdk.listConsoleDenylist.mockImplementation(async ({ p }) => ({
    data: { items: [{ ownerKey: '禁用' + p }] },
  }))
})

it('关闭 A 后打开 B，即使 A 忽略取消并更晚返回，三组列表都只属于 B', async () => {
  const late = pending<ReturnType<typeof accounts>>()
  sdk.listConsoleProviderAccounts.mockReturnValueOnce(late.promise)
  const view = render()
  await view.get('[aria-label="关闭抽屉"]').trigger('click')
  expect(view.emitted('close')).toHaveLength(1)
  await view.setProps({ provider: null })
  await view.setProps({ provider: provider('B') })
  await flushPromises()
  expect(view.text()).toContain('账号B0')
  expect(view.get('.v-tag').text()).toBe('有效')
  expect(view.get('.v-tag').attributes('data-color')).toBe('success')
  expect(view.get('.v-tag').attributes('data-dot')).toBe('true')
  expect(view.text()).toContain('Cookie')
  sdk.verifyConsoleBinding.mockResolvedValueOnce({
    data: { bindingId: 'binding-0', status: 'ACTIVE', outcome: 'VALID', notified: false, message: '账号登录状态有效' },
  })
  const verifyBtn = view.findAll('button').find((b) => b.text() === '立即验活')
  expect(verifyBtn).toBeTruthy()
  await verifyBtn!.trigger('click')
  await flushPromises()
  expect(sdk.verifyConsoleBinding).toHaveBeenCalledWith({
    xMusicRequest: '1',
    p: 'B',
    musicAdminVerifyBindingRequest: { bindingId: 'binding-0' },
  })
  expect(toast.success).toHaveBeenCalledWith('账号登录状态有效')
  late.resolve(accounts('A'))
  await flushPromises()
  expect(view.get('header').text()).toContain('音源B')
  expect.soft(view.get('.wb-list-item').text()).toContain('账号B0')
  await view.findAll('.wb-filter-chip')[1]!.trigger('click')
  expect.soft(view.get('.wb-list-item').text()).toContain('占位B')
  await view.findAll('.wb-filter-chip')[2]!.trigger('click')
  expect(view.get('.wb-list-item').text()).toContain('禁用B')
})

it('重开同一音源，上一轮的黑名单迟到也不能覆盖新一轮的数据', async () => {
  const late = pending<{ data: MusicDenylistResponse }>()
  sdk.listConsoleDenylist.mockReturnValueOnce(late.promise)
  sdk.listConsoleProviderAccounts.mockResolvedValueOnce(accounts('A', 1, '旧'))
  const view = render()
  await view.setProps({ provider: null })
  await view.setProps({ provider: provider('A') })
  await flushPromises()
  late.resolve({ data: { items: [{ ownerKey: '旧黑名单' }] } })
  await flushPromises()
  expect(view.get('.wb-list-item').text()).toContain('账号A0')
  await view.findAll('.wb-filter-chip')[2]!.trigger('click')
  expect(view.get('.wb-list-item').text()).toContain('禁用A')
})

it('同源多次刷新先清旧列表，旧请求失败和 finally 不能干扰最新加载', async () => {
  const view = render()
  await flushPromises()
  const first = pending<ReturnType<typeof accounts>>()
  const last = pending<ReturnType<typeof accounts>>()
  sdk.listConsoleProviderAccounts
    .mockReturnValueOnce(first.promise)
    .mockReturnValueOnce(last.promise)
  const refresh = view.get('[aria-label="刷新"]')
  await refresh.trigger('click')
  expect(view.find('.wb-list-item').exists()).toBe(false)
  await refresh.trigger('click')
  first.reject(new Error('过期'))
  await flushPromises()
  expect(toast.error).not.toHaveBeenCalled()
  expect(view.get('[role="status"]').text()).toBe('加载中')
  last.resolve(accounts('A', 1, '最新'))
  await flushPromises()
  expect(view.text()).toContain('账号最新0')
})

it('一项读取失败时取消同一轮的另一项，不保留旧记录或显示单边结果', async () => {
  const view = render()
  await flushPromises()
  const late = pending<ReturnType<typeof accounts>>()
  sdk.listConsoleProviderAccounts.mockReturnValueOnce(late.promise)
  sdk.listConsoleDenylist.mockRejectedValueOnce(new Error('当前请求失败'))
  await view.get('[aria-label="刷新"]').trigger('click')
  await flushPromises()
  expect(toast.error).toHaveBeenCalledExactlyOnceWith('加载详情失败')
  expect(sdk.listConsoleProviderAccounts.mock.calls[1]![1].signal.aborted).toBe(true)
  expect(view.find('[role="status"]').exists()).toBe(false)
  late.resolve(accounts('A'))
  await flushPromises()
  expect(view.find('.wb-list-item').exists()).toBe(false)
})

it('切换音源立刻清空旧行、筛选、页码和弹窗，响应音源不匹配时不展示任何记录', async () => {
  sdk.listConsoleProviderAccounts.mockResolvedValueOnce(accounts('A', 11))
  const view = render()
  await flushPromises()
  await view.get('[aria-label="筛选记录"]').setValue('账号A')
  await view.get('[aria-label="状态筛选"]').setValue('ACTIVE')
  await view.get('.next').trigger('click')
  expect(view.get('.wb-list-item').text()).toContain('账号A10')
  await view.get('.wb-list-item [data-type="danger"]').trigger('click')
  expect(view.get('.pool').text()).toContain('账号A10')

  const next = pending<ReturnType<typeof accounts>>()
  sdk.listConsoleProviderAccounts.mockReturnValueOnce(next.promise)
  await view.setProps({ provider: provider('B') })
  expect(view.find('.pool').exists()).toBe(false)
  expect(view.find('.wb-list-item').exists()).toBe(false)
  next.resolve(accounts('B', 11))
  await flushPromises()
  expect(view.get('.wb-list-item').text()).toContain('账号B0')
  expect(view.get<HTMLInputElement>('[aria-label="筛选记录"]').element.value).toBe('')
  expect(view.get<HTMLSelectElement>('[aria-label="状态筛选"]').element.value).toBe('ALL')
  sdk.listConsoleProviderAccounts.mockResolvedValueOnce(accounts('A'))
  await view.get('[aria-label="刷新"]').trigger('click')
  await flushPromises()
  expect(toast.error).toHaveBeenCalledOnce()
  expect(view.find('.wb-list-item').exists()).toBe(false)
  await view.findAll('.wb-filter-chip')[2]!.trigger('click')
  expect(view.find('.wb-list-item').exists()).toBe(false)
})

it('A 的解绑请求完成时，不能关闭 B 的占位弹窗、重载 B 或给 B 发送变更通知', async () => {
  const late = pending<void>()
  sdk.revokeConsoleBinding.mockReturnValueOnce(late.promise)
  const view = render()
  await flushPromises()
  await view.get('.wb-list-item [data-type="danger"]').trigger('click')
  await view.get('.pool .submit').trigger('click')
  expect(sdk.revokeConsoleBinding).toHaveBeenCalledExactlyOnceWith({
    p: 'A',
    bindingId: 'binding-0',
    deny: '1',
    xMusicRequest: '1',
    reason: undefined,
  })
  await view.setProps({ provider: provider('B') })
  await flushPromises()
  await view.findAll('.wb-filter-chip')[1]!.trigger('click')
  await view.get('.wb-list-item button').trigger('click')
  late.resolve()
  await flushPromises()
  expect(view.get('.pool').text()).toContain('占位B')
  expect(toast.success).not.toHaveBeenCalled()
  expect(sdk.listConsoleProviderAccounts).toHaveBeenCalledTimes(2)
  expect(view.emitted('mutated')).toBeUndefined()
  await view.get('.pool .submit').trigger('click')
  await flushPromises()
  expect(sdk.cancelConsoleReservation).toHaveBeenCalledExactlyOnceWith({
    p: 'B',
    xMusicRequest: '1',
    musicAdminCancelReservationRequest: {
      ownerKey: '占位B',
      opId: 'op',
      deny: false,
      reason: undefined,
    },
  })
  expect(view.emitted('mutated')).toEqual([['B']])
  expect(toast.success).toHaveBeenCalledExactlyOnceWith('已取消占位')
  expect(sdk.listConsoleProviderAccounts).toHaveBeenCalledTimes(3)
  expect(view.find('.pool').exists()).toBe(false)
})

it('取消占位只提交一次，切换音源后旧操作失败不弹提示', async () => {
  const late = pending<void>()
  sdk.cancelConsoleReservation.mockReturnValueOnce(late.promise)
  const view = render()
  await flushPromises()
  await view.findAll('.wb-filter-chip')[1]!.trigger('click')
  await view.get('.wb-list-item button').trigger('click')
  const submit = view.get('.pool .submit')
  await submit.trigger('click')
  await submit.trigger('click')
  expect.soft(sdk.cancelConsoleReservation).toHaveBeenCalledOnce()
  await view.setProps({ provider: provider('B') })
  late.reject(new Error('旧操作失败'))
  await flushPromises()
  expect(toast.error).not.toHaveBeenCalled()
  expect(toast.success).not.toHaveBeenCalled()
  expect(view.get('.wb-list-item').text()).toContain('账号B0')
})

it('切换后不能用旧确认框移出黑名单，当前确认只操作当前音源', async () => {
  const view = render()
  await flushPromises()
  await view.findAll('.wb-filter-chip')[2]!.trigger('click')
  await view.get('.wb-list-item button').trigger('click')
  const confirmA = view.getComponent({ name: 'VDialog' }).props('onConfirm')
  window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
  expect(view.emitted('close')).toBeUndefined()
  await view.setProps({ provider: provider('B') })
  await flushPromises()
  expect(view.find('.confirm').exists()).toBe(false)
  expect(view.get('.wb-list-item').text()).toContain('账号B0')
  await view.findAll('.wb-filter-chip')[2]!.trigger('click')
  await view.get('.wb-list-item button').trigger('click')
  await confirmA()
  expect(sdk.removeConsoleDenylist).not.toHaveBeenCalled()
  expect(view.get('.confirm').text()).toContain('禁用B')
  await view.get('.confirm').trigger('click')
  await flushPromises()
  expect(sdk.removeConsoleDenylist).toHaveBeenCalledExactlyOnceWith({
    p: 'B',
    xMusicRequest: '1',
    musicRemoveDenylistRequest: { ownerKey: '禁用B' },
  })
  expect(view.emitted('mutated')).toEqual([['B']])
  expect(view.find('.confirm').exists()).toBe(false)
})

it.each(['成功', '失败'])(
  '移出请求迟到%s时，保留同一音源新开的确认框并忽略旧反馈',
  async (result) => {
    const late = pending<void>()
    sdk.removeConsoleDenylist.mockReturnValueOnce(late.promise)
    const view = render()
    await flushPromises()
    await view.findAll('.wb-filter-chip')[2]!.trigger('click')
    await view.get('.wb-list-item button').trigger('click')
    await view.get('.confirm').trigger('click')
    await view.get('.dismiss').trigger('click')
    await view.get('.wb-list-item button').trigger('click')
    if (result === '成功') late.resolve()
    else late.reject(new Error('旧操作'))
    await flushPromises()
    expect(view.get('.confirm').text()).toContain('禁用A')
    expect(sdk.listConsoleDenylist).toHaveBeenCalledTimes(1)
    expect(view.emitted('mutated')).toBeUndefined()
    expect(toast.success).not.toHaveBeenCalled()
    expect(toast.error).not.toHaveBeenCalled()
  },
)

it.each(['关闭', '卸载'])('%s会取消两个读取请求，迟到失败不弹提示', async (action) => {
  const late = pending<{ data: MusicDenylistResponse }>()
  sdk.listConsoleDenylist.mockReturnValueOnce(late.promise)
  const view = render()
  if (action === '关闭') await view.get('[aria-label="关闭抽屉"]').trigger('click')
  else view.unmount()
  expect(sdk.listConsoleProviderAccounts.mock.calls[0]![1].signal.aborted).toBe(true)
  expect(sdk.listConsoleDenylist.mock.calls[0]![1].signal.aborted).toBe(true)
  late.reject(new Error('迟到的错误'))
  await flushPromises()
  expect(toast.error).not.toHaveBeenCalled()
})

it('具备 Halo 2.28 data-halo-overlay、aria-modal="true" 并在打开/关闭时管理焦点', async () => {
  const trigger = document.createElement('button')
  trigger.textContent = '打开详情'
  document.body.append(trigger)
  trigger.focus()
  expect(document.activeElement).toBe(trigger)

  const view = mount(ProviderInspectorDrawer, {
    attachTo: document.body,
    props: { provider: null, quota: null },
    global: {
      stubs: {
        teleport: true,
        FormKit: { template: `<button class="submit" @click="$emit('submit')">提交</button>` },
      },
    },
  })
  try {
    await view.setProps({ provider: provider('A') })
    await flushPromises()
    expect(view.get('.wb-drawer-mask').attributes('data-halo-overlay')).toBeDefined()
    const drawer = view.get('.wb-drawer')
    expect(drawer.attributes('aria-modal')).toBe('true')
    expect(document.activeElement).toBe(drawer.element)

    await view.setProps({ provider: null })
    await flushPromises()
    expect(document.activeElement).toBe(trigger)
  } finally {
    view.unmount()
    trigger.remove()
  }
})
