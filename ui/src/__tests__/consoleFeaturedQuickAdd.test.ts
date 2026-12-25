import { flushPromises, mount } from '@vue/test-utils'
import type { AxiosRequestConfig } from 'axios'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ConsoleFeaturedView from '@/views/ConsoleFeaturedView.vue'

const mockState = vi.hoisted(() => ({
  send: vi.fn<(req: AxiosRequestConfig) => Promise<{ data: unknown }>>(),
  toastError: vi.fn<(msg: string) => void>(),
  toastSuccess: vi.fn<(msg: string) => void>(),
}))

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: {
    defaults: {},
    request: mockState.send,
    get: (url: string, config?: AxiosRequestConfig) =>
      mockState.send({ method: 'GET', url, ...config }),
  },
}))

vi.mock('@halo-dev/components', async () => {
  const { defineComponent, h } = await import('vue')
  const slotDiv = defineComponent({
    setup(_, { slots }) {
      return () => h('div', [slots.header?.(), slots.default?.(), slots.footer?.()])
    },
  })
  return {
    VAlert: slotDiv,
    VAvatar: defineComponent({
      props: ['src', 'alt', 'size'],
      render() {
        return h('img', { src: this.src })
      },
    }),
    VButton: defineComponent({
      props: ['size', 'type', 'disabled', 'loading'],
      emits: ['click'],
      setup(props, { slots, emit }) {
        return () =>
          h(
            'button',
            {
              type: 'button',
              disabled: props.disabled,
              onClick: (e: Event) => {
                if (!props.disabled) emit('click', e)
              },
            },
            slots.default?.(),
          )
      },
    }),
    VCard: slotDiv,
    VDropdown: slotDiv,
    VDropdownDivider: { render: () => null },
    VDropdownItem: slotDiv,
    VLoading: { render: () => null },
    VPagination: { render: () => null },
    VSpace: slotDiv,
    VTag: slotDiv,
    Toast: { error: mockState.toastError, success: mockState.toastSuccess },
    Dialog: { warning: vi.fn<() => void>() },
  }
})

vi.mock('@/views/featured/FeaturedFormModal.vue', () => ({
  default: { render: () => null },
}))

vi.mock('@/views/featured/PreflightDetailModal.vue', () => ({
  default: { render: () => null },
}))

beforeEach(() => {
  mockState.send.mockReset()
  mockState.toastError.mockReset()
  mockState.toastSuccess.mockReset()
  mockState.send.mockImplementation(async (req) => {
    const url = req.url ?? ''
    if (url.includes('/providers')) return { data: { items: [] } }
    if (url.includes('/featured-playlists') && req.method?.toUpperCase() === 'GET') {
      return { data: { items: [] } }
    }
    if (url.includes('/preflight-jobs')) return { data: { items: [] } }
    throw new Error(`Unexpected request: ${req.method} ${url}`)
  })
})

describe('ConsoleFeaturedView quick-add preview invalidation', () => {
  it('clears the previous preview when input changes or a new link fails to resolve', async () => {
    let resolveStep = 0
    const createdPayloads: unknown[] = []
    mockState.send.mockImplementation(async (req) => {
      const url = req.url ?? ''
      const method = (req.method ?? 'GET').toUpperCase()
      if (url.includes('/providers')) return { data: { items: [] } }
      if (url.includes('/featured-playlists') && method === 'GET') return { data: { items: [] } }
      if (url.includes('/featured-playlists') && method === 'POST') {
        createdPayloads.push(req.data)
        return { data: {} }
      }
      if (url.includes('/preflight-jobs')) return { data: { items: [] } }
      if (url.includes('/link-resolve')) {
        resolveStep += 1
        if (resolveStep === 1) {
          return {
            data: {
              matched: true,
              providerId: 'netease',
              kind: 'PLAYLIST',
              itemId: 'pl-A',
              encodedRef: 'ref-A',
              title: '歌单 A',
              trackCount: 10,
            },
          }
        }
        return { data: { matched: false, message: '未识别出歌单链接' } }
      }
      throw new Error(`Unexpected request: ${method} ${url}`)
    })

    const wrapper = mount(ConsoleFeaturedView)
    await flushPromises()

    const input = wrapper.find('input[aria-label="粘贴歌单分享链接"]')
    await input.setValue('https://music.163.com/playlist?id=111')
    await wrapper.findAll('button').find((b) => b.text() === '识别')!.trigger('click')
    await flushPromises()

    expect(wrapper.find('.wb-preview-strip').exists()).toBe(true)
    expect(wrapper.find('.wb-preview-strip').text()).toContain('歌单 A')

    // 改填无效链接 B 后旧预览立刻失效；重新点击识别失败后不会回显旧预览或误提交旧歌单
    await input.setValue('not-a-valid-link')
    await flushPromises()
    expect(wrapper.find('.wb-preview-strip').exists()).toBe(false)

    await wrapper.findAll('button').find((b) => b.text() === '识别')!.trigger('click')
    await flushPromises()

    expect(mockState.toastError).toHaveBeenCalledWith('未识别出歌单链接')
    expect(wrapper.find('.wb-preview-strip').exists()).toBe(false)
    expect(wrapper.findAll('button').find((b) => b.text() === '加入')).toBeUndefined()
    expect(createdPayloads).toHaveLength(0)
    wrapper.unmount()
  })

  it('drops an out-of-order late resolve response after input changes', async () => {
    let finishFirstResolve!: (value: { data: unknown }) => void
    mockState.send.mockImplementation(async (req) => {
      const url = req.url ?? ''
      if (url.includes('/providers')) return { data: { items: [] } }
      if (url.includes('/featured-playlists')) return { data: { items: [] } }
      if (url.includes('/preflight-jobs')) return { data: { items: [] } }
      if (url.includes('/link-resolve')) {
        return new Promise((resolve) => {
          finishFirstResolve = resolve
        })
      }
      throw new Error(`Unexpected request: ${req.url}`)
    })

    const wrapper = mount(ConsoleFeaturedView)
    await flushPromises()

    const input = wrapper.find('input[aria-label="粘贴歌单分享链接"]')
    await input.setValue('https://music.163.com/playlist?id=111')
    await wrapper.findAll('button').find((b) => b.text() === '识别')!.trigger('click')

    // 请求尚未返回时用户修改了输入框
    await input.setValue('https://music.163.com/playlist?id=222')
    finishFirstResolve({
      data: {
        matched: true,
        providerId: 'netease',
        kind: 'PLAYLIST',
        itemId: 'pl-A',
        title: '过时歌单 A',
        trackCount: 5,
      },
    })
    await flushPromises()

    expect(wrapper.find('.wb-preview-strip').exists()).toBe(false)
    wrapper.unmount()
  })

  it('drops stale peek tracks and late failures across quick-add playlist switches', async () => {
    let resolveStep = 0
    let finishPeekA!: (value: { data: unknown }) => void
    let rejectLatePeek!: (err: Error) => void
    let catalogMode: 'normal' | 'late-error' = 'normal'
    mockState.send.mockImplementation(async (req) => {
      const url = req.url ?? ''
      if (url.includes('/providers')) return { data: { items: [] } }
      if (url.includes('/featured-playlists')) return { data: { items: [] } }
      if (url.includes('/preflight-jobs')) return { data: { items: [] } }
      if (url.includes('/link-resolve')) {
        resolveStep += 1
        return {
          data:
            resolveStep === 1
              ? {
                  matched: true,
                  providerId: 'netease',
                  kind: 'PLAYLIST',
                  itemId: 'pl-A',
                  encodedRef: 'ref-A',
                  title: '歌单 A',
                  trackCount: 1,
                }
              : {
                  matched: true,
                  providerId: 'netease',
                  kind: 'PLAYLIST',
                  itemId: 'pl-B',
                  encodedRef: 'ref-B',
                  title: '歌单 B',
                  trackCount: 1,
                },
        }
      }
      if (url.includes('/catalog/ref-A')) {
        return new Promise((resolve, reject) => {
          finishPeekA = resolve
          rejectLatePeek = reject
        })
      }
      if (url.includes('/catalog/ref-B')) {
        return {
          data: {
            tracks: [{ ref: { itemId: 'b1' }, title: 'B 的歌曲', artists: [{ name: '歌手 B' }] }],
          },
        }
      }
      throw new Error(`Unexpected request: ${req.url}`)
    })

    const wrapper = mount(ConsoleFeaturedView)
    await flushPromises()

    const input = wrapper.find('input[aria-label="粘贴歌单分享链接"]')
    await input.setValue('https://music.163.com/playlist?id=111')
    await wrapper.findAll('button').find((b) => b.text() === '识别')!.trigger('click')
    await flushPromises()

    // 展开歌单 A 曲目（保持在途）
    await wrapper.findAll('button').find((b) => b.text() === '曲目')!.trigger('click')

    // 切到歌单 B 并完成解析
    await input.setValue('https://music.163.com/playlist?id=222')
    await wrapper.findAll('button').find((b) => b.text() === '识别')!.trigger('click')
    await flushPromises()

    // 歌单 A 的在途曲目晚到，必须被丢弃
    finishPeekA({
      data: {
        tracks: [{ ref: { itemId: 'a1' }, title: '过期 A 歌曲' }],
      },
    })
    await flushPromises()

    // 点击 B 的曲目时应真实请求 ref-B 并展示 B 的歌曲
    await wrapper.findAll('button').find((b) => b.text() === '曲目')!.trigger('click')
    await flushPromises()
    expect(wrapper.find('.wb-list-rows').text()).toContain('B 的歌曲')
    expect(wrapper.find('.wb-list-rows').text()).not.toContain('过期 A 歌曲')

    // 第二阶段：验证晚到的旧曲目失败也不会清空当前 B 的曲目
    catalogMode = 'late-error'
    resolveStep = 0
    await input.setValue('https://music.163.com/playlist?id=111')
    await wrapper.findAll('button').find((b) => b.text() === '识别')!.trigger('click')
    await flushPromises()
    await wrapper.findAll('button').find((b) => b.text() === '曲目')!.trigger('click')

    await input.setValue('https://music.163.com/playlist?id=222')
    await wrapper.findAll('button').find((b) => b.text() === '识别')!.trigger('click')
    await flushPromises()
    await wrapper.findAll('button').find((b) => b.text() === '曲目')!.trigger('click')
    await flushPromises()

    expect(catalogMode).toBe('late-error')
    rejectLatePeek(new Error('late timeout'))
    await flushPromises()
    expect(wrapper.find('.wb-list-rows').text()).toContain('B 的歌曲')
    wrapper.unmount()
  })

  it('chains preflight polling without overlap and aborts in-flight requests on unmount', async () => {
    vi.useFakeTimers()
    let finishFirstPoll!: (value: { data: unknown }) => void
    const pollSignals: Array<AbortSignal | undefined> = []
    mockState.send.mockImplementation(async (req) => {
      const url = req.url ?? ''
      if (url.includes('/providers')) return { data: { items: [] } }
      if (url.includes('/featured-playlists')) return { data: { items: [] } }
      if (url.endsWith('/preflight-jobs')) {
        return {
          data: {
            items: [
              {
                jobId: 'job-1',
                featuredId: 'fp-1',
                state: 'RUNNING',
                total: 10,
                full: 1,
                trial: 0,
                unavailable: 0,
              },
            ],
          },
        }
      }
      if (url.includes('/preflight-jobs/job-1')) {
        pollSignals.push(req.signal as AbortSignal | undefined)
        return new Promise((resolve) => {
          finishFirstPoll = resolve
        })
      }
      throw new Error(`Unexpected request: ${req.url}`)
    })

    const wrapper = mount(ConsoleFeaturedView)
    try {
      await flushPromises()
      expect(pollSignals).toHaveLength(0)

      await vi.advanceTimersByTimeAsync(1500)
      expect(pollSignals).toHaveLength(1)
      expect(pollSignals[0]).toBeInstanceOf(AbortSignal)
      expect(pollSignals[0]!.aborted).toBe(false)

      // 慢响应期间即使过了多个 1500ms 周期也不得并发重入
      await vi.advanceTimersByTimeAsync(6000)
      expect(pollSignals).toHaveLength(1)

      wrapper.unmount()
      expect(pollSignals[0]!.aborted).toBe(true)

      finishFirstPoll({
        data: {
          jobId: 'job-1',
          featuredId: 'fp-1',
          state: 'RUNNING',
          total: 10,
          full: 2,
          trial: 0,
          unavailable: 0,
        },
      })
      await flushPromises()
      await vi.advanceTimersByTimeAsync(6000)
      expect(pollSignals).toHaveLength(1)
    } finally {
      vi.useRealTimers()
    }
  })
})
