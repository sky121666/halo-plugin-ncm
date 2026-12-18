/**
 * Halo 默认编辑器多源插歌卡片扩展（MIT）。
 * - 新插入卡片严禁硬编码默认 providerId，由运行时 `/apis/api.music.5ee.net/v1alpha1/providers` 动态提供；
 * - 输出：<div class="music-card" data-music-card="" data-ref="..." data-provider="..."><a href="...">标题</a></div>
 * - 兼容解析旧版 v0.1.1 文章的 <div class="ncm-card" data-ncm-card data-type="song|playlist|album" data-id="...">（仅该历史分支固定映射 netease）。
 */
import {
  Node,
  ToolboxItem,
  VueNodeViewRenderer,
  type Editor,
  type ExtensionOptions,
  type Range,
} from '@halo-dev/richtext-editor'
import { markRaw } from 'vue'
import RiMusic2Line from '~icons/ri/music-2-line'
import { decodeResourceRef } from '@/api/resourceRef'
import MusicCardNodeView from './MusicCardNodeView.vue'

export const MUSIC_CARD_NODE = 'musicCard'

function insertMusicCard(editor: Editor, range?: Range) {
  const chain = editor.chain().focus()
  if (range) chain.deleteRange(range)
  chain.insertContent({ type: MUSIC_CARD_NODE }).run()
}

export const ExtensionMusicCard = Node.create<ExtensionOptions>({
  name: MUSIC_CARD_NODE,
  group: 'block',
  atom: true,
  selectable: true,
  draggable: true,

  addAttributes() {
    return {
      encodedRef: { default: '' },
      provider: { default: '' },
      serverId: { default: '' },
      kind: { default: 'TRACK' },
      itemId: { default: '' },
      title: { default: '' },
      subtitle: { default: '' },
      coverUrl: { default: '' },
      href: { default: '/music' },
      legacyType: { default: '' },
      legacyId: { default: '' },
    }
  },

  parseHTML() {
    return [
      {
        tag: 'div[data-music-card]',
        getAttrs: (el) => {
          if (!(el instanceof HTMLElement)) return false
          const a = el.querySelector('a[href]')
          const encodedRef = el.getAttribute('data-ref') || ''
          let decoded: ReturnType<typeof decodeResourceRef> | null = null
          if (encodedRef) {
            try {
              decoded = decodeResourceRef(encodedRef)
            } catch {
              decoded = null
            }
          }
          return {
            encodedRef,
            provider: decoded?.provider || el.getAttribute('data-provider') || '',
            serverId: decoded?.serverId || '',
            kind: decoded?.kind || 'TRACK',
            itemId: decoded?.itemId || '',
            title: a?.textContent?.trim() || '',
            href: a?.getAttribute('href') || '/music',
          }
        },
      },
      {
        // 旧版 v0.1.1 历史文章卡片兼容分支：仅此分支固定映射至 netease
        tag: 'div[data-ncm-card]',
        getAttrs: (el) => {
          if (!(el instanceof HTMLElement)) return false
          const a = el.querySelector('a[href]')
          const legacyType = el.getAttribute('data-type') || 'song'
          const legacyId = el.getAttribute('data-id') || ''
          return {
            provider: 'netease',
            kind: legacyType === 'playlist' ? 'PLAYLIST' : legacyType === 'album' ? 'ALBUM' : 'TRACK',
            itemId: legacyId,
            legacyType,
            legacyId,
            title: a?.textContent?.trim() || '',
            href: a?.getAttribute('href') || `/music/${legacyType}/${legacyId}`,
          }
        },
      },
    ]
  },

  renderHTML({ node }) {
    const attrs = node.attrs as Record<string, string>
    if (attrs.legacyId && !attrs.encodedRef) {
      const t = attrs.legacyType || 'song'
      const href = attrs.href || `/music/${t}/${attrs.legacyId}`
      return [
        'div',
        { class: 'ncm-card', 'data-ncm-card': '', 'data-type': t, 'data-id': attrs.legacyId },
        ['a', { href }, attrs.title || `网易云 ${t} ${attrs.legacyId}`],
      ]
    }
    const href = attrs.href || (attrs.encodedRef ? `/music/r/${attrs.encodedRef}` : '/music')
    return [
      'div',
      {
        class: 'music-card',
        'data-music-card': '',
        'data-ref': attrs.encodedRef || '',
        'data-provider': attrs.provider || '',
      },
      ['a', { href }, attrs.title || '音乐卡片'],
    ]
  },

  addNodeView() {
    return VueNodeViewRenderer(MusicCardNodeView)
  },

  addOptions() {
    return {
      ...this.parent?.(),
      getToolboxItems({ editor }: { editor: Editor }) {
        return [
          {
            priority: 65,
            component: markRaw(ToolboxItem),
            props: {
              editor,
              icon: markRaw(RiMusic2Line),
              title: '音乐卡片',
              action: () => insertMusicCard(editor),
            },
          },
        ]
      },
      getCommandMenuItems() {
        return {
          priority: 65,
          icon: markRaw(RiMusic2Line),
          title: '音乐卡片',
          keywords: ['music', 'song', 'playlist', 'album', 'ncm', '音乐', '歌单', '卡片'],
          command: ({ editor, range }: { editor: Editor; range: Range }) => insertMusicCard(editor, range),
        }
      },
    }
  },
})
