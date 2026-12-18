import { flushPromises, mount } from '@vue/test-utils'
import type { AxiosRequestConfig } from 'axios'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, onBeforeUnmount } from 'vue'
import { encodeResourceRef } from '@/api/resourceRef'
import { ExtensionMusicCard } from '@/editor'
import MusicCardNodeView from '@/editor/MusicCardNodeView.vue'

const http = vi.hoisted(() => ({
  send: vi.fn<(req: AxiosRequestConfig) => Promise<{ data: unknown }>>(),
  toastError: vi.fn<(msg: string) => void>(),
  formSubmits: new Map<string, () => void>(),
}))

vi.mock('@formkit/core', () => ({
  submitForm: (id: string) => http.formSubmits.get(id)?.(),
}))

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: {
    defaults: {},
    request: http.send,
    get: (url: string, config?: AxiosRequestConfig) =>
      http.send({ method: 'GET', url, ...config }),
  },
}))

vi.mock('@halo-dev/components', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    VAvatar: defineComponent({
      props: ['src', 'alt', 'size'],
      render() {
        return h('img', { src: this.src, alt: this.alt })
      },
    }),
    VButton: defineComponent({
      props: ['size', 'type'],
      emits: ['click'],
      setup(_, { slots, emit }) {
        return () => h('button', { type: 'button', onClick: (e: Event) => emit('click', e) }, slots.default?.())
      },
    }),
    VSpace: defineComponent({
      setup(_, { slots }) {
        return () => h('div', slots.default?.())
      },
    }),
    VTag: defineComponent({
      setup(_, { slots }) {
        return () => h('span', { class: 'v-tag' }, slots.default?.())
      },
    }),
    Toast: { error: http.toastError, success: vi.fn<(msg: string) => void>() },
  }
})

vi.mock('@halo-dev/richtext-editor', async () => {
  const { defineComponent, h } = await import('vue')
  return {
    Node: {
      create: (config: Record<string, unknown>) => ({ config }),
    },
    ToolboxItem: defineComponent({ render: () => null }),
    VueNodeViewRenderer: () => () => null,
    NodeViewWrapper: defineComponent({
      setup(_, { slots }) {
        return () => h('div', { class: 'node-view-wrapper' }, slots.default?.())
      },
    }),
  }
})

const providersPayload = {
  items: [
    {
      id: 'netease',
      displayName: '网易云音乐',
      enabled: true,
      order: 1,
      serverModel: 'PUBLIC_CATALOG',
      capabilities: ['SEARCH'],
      operations: [],
      authFlows: [],
      badge: { glyph: '云', color: '#ec4141' },
      effective: { canPublicRead: true, bound: false, ownerKey: 'guest' },
    },
  ],
}

function makeNodeViewProps(
  attrs: Record<string, unknown>,
  updateAttributes = vi.fn<(attrs: Record<string, unknown>) => void>(),
) {
  return {
    node: { attrs } as never,
    editor: {} as never,
    getPos: () => 0,
    decorations: [] as never,
    innerDecorations: [] as never,
    selected: false,
    extension: ExtensionMusicCard as never,
    HTMLAttributes: {},
    view: {} as never,
    updateAttributes,
    deleteNode: vi.fn<() => void>(),
  }
}

const FormKitStub = defineComponent({
  props: ['id', 'type', 'name', 'label', 'options', 'modelValue'],
  emits: ['submit', 'update:modelValue'],
  setup(props, { emit, slots }) {
    if (props.type === 'form' && props.id) {
      http.formSubmits.set(String(props.id), () => emit('submit'))
      onBeforeUnmount(() => {
        http.formSubmits.delete(String(props.id))
      })
    }
    return () => {
      if (props.type === 'form') {
        return h(
          'form',
          {
            id: props.id,
            onSubmit: (e: Event) => {
              e.preventDefault()
              emit('submit')
            },
          },
          slots.default?.(),
        )
      }
      if (props.type === 'select') {
        const opts = Array.isArray(props.options) ? props.options : []
        return h(
          'select',
          {
            name: props.name,
            'aria-label': props.label,
            value: props.modelValue,
            onChange: (e: Event) => emit('update:modelValue', (e.target as HTMLSelectElement).value),
          },
          opts.map((opt: { value: string; label: string }) =>
            h('option', { key: opt.value, value: opt.value }, opt.label),
          ),
        )
      }
      return h('input', {
        name: props.name,
        'aria-label': props.label,
        value: props.modelValue,
        onInput: (e: Event) => emit('update:modelValue', (e.target as HTMLInputElement).value),
      })
    }
  },
})

function emptyNodeAttrs() {
  return {
    encodedRef: '',
    provider: '',
    serverId: '',
    kind: 'TRACK',
    itemId: '',
    title: '',
    subtitle: '',
    coverUrl: '',
    href: '/music',
    legacyType: '',
    legacyId: '',
  }
}

beforeEach(() => {
  http.send.mockReset()
  http.toastError.mockReset()
  http.formSubmits.clear()
})

afterEach(() => {
  vi.useRealTimers()
})

describe('MusicCard editor search & kind restoration', () => {
  it.each([
    {
      scope: 'TRACK' as const,
      label: '单曲',
      payload: {
        scope: 'TRACK',
        tracks: {
          items: [
            {
              ref: { provider: 'netease', serverId: null, kind: 'TRACK', itemId: '186016' },
              title: '晴天',
              artists: [{ name: '周杰伦' }],
              coverUrl: 'https://img.example.com/t.jpg',
            },
          ],
        },
      },
      itemId: '186016',
    },
    {
      scope: 'ALBUM' as const,
      label: '专辑',
      payload: {
        scope: 'ALBUM',
        albums: {
          items: [
            {
              ref: { provider: 'netease', serverId: null, kind: 'ALBUM', itemId: '18905' },
              title: '叶惠美',
              artists: [{ name: '周杰伦' }],
              coverUrl: 'https://img.example.com/a.jpg',
            },
          ],
        },
      },
      itemId: '18905',
    },
    {
      scope: 'PLAYLIST' as const,
      label: '歌单',
      payload: {
        scope: 'PLAYLIST',
        playlists: {
          items: [
            {
              ref: { provider: 'netease', serverId: null, kind: 'PLAYLIST', itemId: '24381616' },
              title: '我的歌单',
              creatorName: '测试作者',
              coverUrl: 'https://img.example.com/p.jpg',
            },
          ],
        },
      },
      itemId: '24381616',
    },
  ])('parses PageResult.items for %s search and selects the hit', async ({ scope, label, payload, itemId }) => {
    vi.useFakeTimers()
    http.send.mockImplementation(async (req) => {
      if ((req.url ?? '').includes('/providers')) return { data: providersPayload }
      if ((req.url ?? '').includes('/search/netease')) return { data: payload }
      throw new Error(`Unexpected request: ${req.url}`)
    })

    const updateAttributes = vi.fn<(attrs: Record<string, unknown>) => void>()
    const wrapper = mount(MusicCardNodeView, {
      props: makeNodeViewProps({
        encodedRef: '',
        provider: '',
        serverId: '',
        kind: 'TRACK',
        itemId: '',
        title: '',
        subtitle: '',
        coverUrl: '',
        href: '/music',
        legacyType: '',
        legacyId: '',
      }, updateAttributes),
      global: { stubs: { FormKit: { template: '<div />' } } },
    })
    await flushPromises()

    await wrapper.find('select[aria-label="类型"]').setValue(scope)
    await wrapper.find('input[aria-label="搜索音乐或粘贴链接"]').setValue('hello')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()

    const hitBtn = wrapper.find('.wb-hit')
    expect(hitBtn.exists()).toBe(true)
    expect(hitBtn.text()).toContain(label)
    await hitBtn.trigger('click')

    expect(updateAttributes).toHaveBeenCalledWith(
      expect.objectContaining({
        provider: 'netease',
        kind: scope,
        itemId,
        encodedRef: encodeResourceRef({ provider: 'netease', serverId: null, kind: scope, itemId }),
      }),
    )
    wrapper.unmount()
  })

  it.each([
    { kind: 'PLAYLIST' as const, label: '歌单', itemId: '24381616', title: '珍藏歌单' },
    { kind: 'ALBUM' as const, label: '专辑', itemId: '18905', title: '叶惠美' },
  ])('restores %s kind when reopening saved div[data-music-card]', async ({ kind, label, itemId, title }) => {
    const encodedRef = encodeResourceRef({ provider: 'netease', serverId: null, kind, itemId })
    const doc = document.implementation.createHTMLDocument()
    doc.body.innerHTML = `<div class="music-card" data-music-card="" data-ref="${encodedRef}" data-provider="netease"><a href="/music/netease/${kind.toLowerCase()}/${itemId}">${title}</a></div>`
    const el = doc.querySelector('div[data-music-card]')!

    const rule = ExtensionMusicCard.config.parseHTML!.call(ExtensionMusicCard as never)![0]!
    const parsedAttrs = rule.getAttrs!(el as HTMLElement)
    expect(parsedAttrs).toMatchObject({
      encodedRef,
      provider: 'netease',
      kind,
      itemId,
      title,
    })

    // 即使外部节点初始 attrs.kind 仍为默认 TRACK，NodeView 解码 encodedRef 后也必须展示正确类型
    http.send.mockImplementation(async (req) => {
      if ((req.url ?? '').includes('/providers')) return { data: providersPayload }
      if ((req.url ?? '').includes('/cards/')) {
        return { data: { ref: encodedRef, title, subtitle: '', coverUrl: 'https://img.example.com/c.jpg' } }
      }
      throw new Error(`Unexpected request: ${req.url}`)
    })
    const wrapper = mount(MusicCardNodeView, {
      props: makeNodeViewProps({
        encodedRef,
        provider: 'netease',
        serverId: '',
        kind: 'TRACK',
        itemId: '',
        title,
        subtitle: '',
        coverUrl: '',
        href: `/music/netease/${kind.toLowerCase()}/${itemId}`,
        legacyType: '',
        legacyId: '',
      }),
      global: { stubs: { FormKit: { template: '<div />' } } },
    })
    await flushPromises()
    expect(wrapper.find('.v-tag').text()).toBe(label)
    wrapper.unmount()
  })

  it('clears stale hits on input edit and re-resolves URL inputs on source/scope change', async () => {
    vi.useFakeTimers()
    let finishSearchA!: (value: { data: unknown }) => void
    const resolvedPayloads: unknown[] = []
    http.send.mockImplementation(async (req) => {
      const url = req.url ?? ''
      const query = new URL(url, 'http://localhost').searchParams
      if (url.includes('/providers')) return { data: providersPayload }
      if (url.includes('/link-resolve')) {
        const raw = req.data
        const payload = (typeof raw === 'string' ? JSON.parse(raw) : raw) as { preferredKind?: string }
        resolvedPayloads.push(payload)
        return {
          data: {
            matched: true,
            providerId: 'netease',
            kind: payload?.preferredKind || 'TRACK',
            itemId: payload?.preferredKind === 'PLAYLIST' ? 'pl-url' : 'tr-url',
            title: payload?.preferredKind === 'PLAYLIST' ? '链接歌单' : '链接单曲',
          },
        }
      }
      if (url.includes('/search/netease')) {
        const q = query.get('q') ?? ''
        if (q === 'song-A') {
          return new Promise((resolve) => {
            finishSearchA = resolve
          })
        }
        return {
          data: {
            scope: 'TRACK',
            tracks: {
              items: [
                {
                  ref: { provider: 'netease', serverId: null, kind: 'TRACK', itemId: 'id-B' },
                  title: '新歌曲 B',
                  artists: [{ name: '歌手 B' }],
                },
              ],
            },
          },
        }
      }
      throw new Error(`Unexpected request: ${req.url}`)
    })

    const updateAttributes = vi.fn<(attrs: Record<string, unknown>) => void>()
    const wrapper = mount(MusicCardNodeView, {
      props: makeNodeViewProps(emptyNodeAttrs(), updateAttributes),
      global: { components: { FormKit: FormKitStub } },
    })
    await flushPromises()

    const input = wrapper.find('input[aria-label="搜索音乐或粘贴链接"]')
    await input.setValue('song-A')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()

    // 在 song-A 请求尚未返回前改输入为 song-B，立即按 Enter 也不得插入旧结果
    await input.setValue('song-B')
    await input.trigger('keydown', { key: 'Enter' })
    expect(updateAttributes).not.toHaveBeenCalled()

    // 即使随后到达陈旧的 song-A 响应，也不得覆盖 song-B 候选
    finishSearchA({
      data: {
        scope: 'TRACK',
        tracks: {
          items: [
            {
              ref: { provider: 'netease', serverId: null, kind: 'TRACK', itemId: 'id-A' },
              title: '旧歌曲 A',
            },
          ],
        },
      },
    })
    await flushPromises()

    expect(wrapper.findAll('.wb-hit')).toHaveLength(1)
    expect(wrapper.find('.wb-hit').text()).toContain('新歌曲 B')
    await input.trigger('keydown', { key: 'Enter' })
    expect(updateAttributes).toHaveBeenLastCalledWith(
      expect.objectContaining({ itemId: 'id-B', kind: 'TRACK' }),
    )

    // URL 模式下切换类型必须清掉旧候选并按新 preferredKind 重新解析
    await wrapper.find('button[aria-label="编辑卡片"]').trigger('click')
    const reopenedInput = wrapper.find('input[aria-label="搜索音乐或粘贴链接"]')
    await reopenedInput.setValue('https://music.163.com/song?id=1')
    await vi.advanceTimersByTimeAsync(100)
    await flushPromises()
    expect(wrapper.find('.wb-hit').text()).toContain('链接单曲')

    await wrapper.find('select[aria-label="类型"]').setValue('PLAYLIST')
    await flushPromises()
    expect(resolvedPayloads).toHaveLength(2)
    expect(resolvedPayloads[1]).toMatchObject({ preferredKind: 'PLAYLIST' })
    expect(wrapper.find('.wb-hit').text()).toContain('链接歌单')
    wrapper.unmount()
  })

  it('isolates preview from cancelled edits and resyncs form on TipTap attribute changes', async () => {
    const refA = encodeResourceRef({ provider: 'netease', serverId: null, kind: 'TRACK', itemId: '101' })
    const refB = encodeResourceRef({ provider: 'netease', serverId: null, kind: 'PLAYLIST', itemId: '202' })
    http.send.mockImplementation(async (req) => {
      if ((req.url ?? '').includes('/providers')) return { data: providersPayload }
      throw new Error(`Unexpected request: ${req.url}`)
    })

    const updateAttributes = vi.fn<(attrs: Record<string, unknown>) => void>()
    const wrapper = mount(MusicCardNodeView, {
      props: makeNodeViewProps({
        ...emptyNodeAttrs(),
        encodedRef: refA,
        provider: 'netease',
        kind: 'TRACK',
        itemId: '101',
        title: '单曲 A',
        coverUrl: 'https://img.example.com/a.jpg',
      }, updateAttributes),
      global: { components: { FormKit: FormKitStub } },
    })
    await flushPromises()

    expect(wrapper.find('.v-tag').text()).toBe('单曲')
    await wrapper.find('button[aria-label="编辑卡片"]').trigger('click')
    await wrapper.findAll('button').find((b) => b.text() === 'ID')!.trigger('click')
    await wrapper.find('select[name="kind"]').setValue('PLAYLIST')
    await wrapper.find('input[name="itemId"]').setValue('999')
    await wrapper.findAll('button').find((b) => b.text() === '取消')!.trigger('click')

    // 取消后预览与表单都回到已保存的 refA
    expect(wrapper.find('.v-tag').text()).toBe('单曲')
    expect(wrapper.text()).toContain('单曲 A')

    // 模拟 TipTap 从 refA 变为 refB 再撤销回 refA
    await wrapper.setProps(
      makeNodeViewProps({
        ...emptyNodeAttrs(),
        encodedRef: refB,
        provider: 'netease',
        kind: 'PLAYLIST',
        itemId: '202',
        title: '歌单 B',
        coverUrl: 'https://img.example.com/b.jpg',
      }, updateAttributes),
    )
    expect(wrapper.find('.v-tag').text()).toBe('歌单')
    expect(wrapper.text()).toContain('歌单 B')

    await wrapper.setProps(
      makeNodeViewProps({
        ...emptyNodeAttrs(),
        encodedRef: refA,
        provider: 'netease',
        kind: 'TRACK',
        itemId: '101',
        title: '单曲 A',
        coverUrl: 'https://img.example.com/a.jpg',
      }, updateAttributes),
    )
    expect(wrapper.find('.v-tag').text()).toBe('单曲')

    await wrapper.find('button[aria-label="编辑卡片"]').trigger('click')
    expect((wrapper.find('select[name="kind"]').element as HTMLSelectElement).value).toBe('TRACK')
    expect((wrapper.find('input[name="itemId"]').element as HTMLInputElement).value).toBe('101')
    await wrapper.findAll('button').find((b) => b.text() === '插入')!.trigger('click')
    expect(updateAttributes).toHaveBeenLastCalledWith(
      expect.objectContaining({ encodedRef: refA, kind: 'TRACK', itemId: '101' }),
    )
    wrapper.unmount()
  })

  it('prevents stale NAS server list writes across provider switches and preserves pickHit serverId', async () => {
    vi.useFakeTimers()
    const multiProviders = {
      items: [
        ...providersPayload.items,
        {
          id: 'fnmusic',
          displayName: '飞牛音乐',
          enabled: true,
          order: 2,
          serverModel: 'ADMIN_MANAGED_SERVER',
          capabilities: ['SEARCH'],
          operations: [],
          authFlows: [],
          badge: { glyph: '飞', color: '#2563eb' },
          effective: { canPublicRead: false, bound: true, ownerKey: 'u1' },
        },
        {
          id: 'subsonic',
          displayName: 'Navidrome',
          enabled: true,
          order: 3,
          serverModel: 'ADMIN_MANAGED_SERVER',
          capabilities: ['SEARCH'],
          operations: [],
          authFlows: [],
          badge: { glyph: 'S', color: '#0f766e' },
          effective: { canPublicRead: false, bound: true, ownerKey: 'u1' },
        },
      ],
    }
    let finishFnServers!: (value: { data: unknown }) => void
    http.send.mockImplementation(async (req) => {
      const url = req.url ?? ''
      if (url.includes('/servers/list')) {
        if (url.includes('/providers/fnmusic/servers/list')) {
          return new Promise((resolve) => {
            finishFnServers = resolve
          })
        }
        return {
          data: {
            items: [
              { serverId: 'sub-1', displayName: 'Sub 1' },
              { serverId: 'srv-2', displayName: 'Sub 2' },
            ],
          },
        }
      }
      if (url.endsWith('/providers')) return { data: multiProviders }
      if (url.includes('/search/subsonic')) {
        return {
          data: {
            scope: 'TRACK',
            tracks: {
              items: [
                {
                  ref: { provider: 'subsonic', serverId: 'srv-2', kind: 'TRACK', itemId: 'nas-9' },
                  title: 'NAS 曲目',
                },
              ],
            },
          },
        }
      }
      throw new Error(`Unexpected request: ${req.url}`)
    })

    const updateAttributes = vi.fn<(attrs: Record<string, unknown>) => void>()
    const wrapper = mount(MusicCardNodeView, {
      props: makeNodeViewProps(emptyNodeAttrs(), updateAttributes),
      global: { components: { FormKit: FormKitStub } },
    })
    await flushPromises()

    await wrapper.findAll('button').find((b) => b.text() === 'ID')!.trigger('click')
    await wrapper.find('select[name="provider"]').setValue('fnmusic')
    await wrapper.find('select[name="provider"]').setValue('subsonic')
    await flushPromises()

    expect((wrapper.find('select[name="serverId"]').element as HTMLSelectElement).value).toBe('sub-1')

    // 晚到的 fnmusic 服务器列表不得覆盖当前 subsonic 的 serverId
    finishFnServers({ data: { items: [{ serverId: 'fn-1', displayName: 'Fn 1' }] } })
    await flushPromises()
    expect((wrapper.find('select[name="serverId"]').element as HTMLSelectElement).value).toBe('sub-1')

    // 切回 netease 再转回搜歌，从跨源搜索结果选中带 serverId='srv-2' 的 NAS 曲目，不得被 provider watcher 清空
    await wrapper.find('select[name="provider"]').setValue('netease')
    await wrapper.findAll('button').find((b) => b.text() === '搜歌')!.trigger('click')
    await wrapper.find('select[aria-label="音源"]').setValue('subsonic')
    await wrapper.find('input[aria-label="搜索音乐或粘贴链接"]').setValue('nas')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()

    await wrapper.find('.wb-hit').trigger('click')
    await flushPromises()

    const expectedRef = encodeResourceRef({
      provider: 'subsonic',
      serverId: 'srv-2',
      kind: 'TRACK',
      itemId: 'nas-9',
    })
    expect(updateAttributes).toHaveBeenLastCalledWith(
      expect.objectContaining({
        provider: 'subsonic',
        serverId: 'srv-2',
        itemId: 'nas-9',
        encodedRef: expectedRef,
      }),
    )

    // 同步属性并再次编辑时仍保留 srv-2
    await wrapper.setProps(
      makeNodeViewProps({
        ...emptyNodeAttrs(),
        encodedRef: expectedRef,
        provider: 'subsonic',
        serverId: 'srv-2',
        kind: 'TRACK',
        itemId: 'nas-9',
        title: 'NAS 曲目',
      }, updateAttributes),
    )
    await wrapper.find('button[aria-label="编辑卡片"]').trigger('click')
    await wrapper.findAll('button').find((b) => b.text() === 'ID')!.trigger('click')
    await flushPromises()
    expect((wrapper.find('select[name="serverId"]').element as HTMLSelectElement).value).toBe('srv-2')
    wrapper.unmount()
  })
})
