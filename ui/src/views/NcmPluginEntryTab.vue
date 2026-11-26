<script setup lang="ts">
import { VButton } from '@halo-dev/components'
import { utils } from '@halo-dev/ui-shared'
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import RiArrowRightSLine from '~icons/ri/arrow-right-s-line'
import {
  accountsRoute,
  apiDebugTabId,
  featuredRoute,
  maintenanceTabId,
  musicPageSettingsLabel,
  musicPageSettingsRoute,
  ncmToolsRoute,
  networkSettingsTabId,
  pluginSettingsRoute,
  toolSettingsRoute,
} from '@/consoleNavigation'

const groups = [
  {
    id: 'tools',
    title: '站点内容与设置',
    links: [
      {
        label: '精选歌单',
        description: '预览、排序和发布精选歌单。',
        route: featuredRoute,
        permission: 'plugin:ncm:manage',
      },
      {
        label: musicPageSettingsLabel,
        description: '设置名称、图标、搜索和分享。',
        route: musicPageSettingsRoute,
        permission: 'system:plugins:manage',
      },
      {
        label: '账号与游客',
        description: '管理站长账号，查看游客会话。',
        route: accountsRoute,
        permission: 'plugin:ncm:account',
      },
      {
        label: '工具设置',
        description: '设置小播放器和音乐 AI。',
        route: toolSettingsRoute,
        permission: 'system:plugins:manage',
      },
    ],
  },
  {
    id: 'operations',
    title: '接口与维护',
    links: [
      {
        label: '维护',
        description: '查看运行状态，初始化游客或重置设备。',
        route: pluginSettingsRoute(maintenanceTabId),
        permission: 'system:plugins:manage',
      },
      {
        label: '接口调试',
        description: '以游客身份调试公开只读接口。',
        route: pluginSettingsRoute(apiDebugTabId),
        permission: 'plugin:ncm:debug',
      },
      {
        label: '网络与限流',
        description: '配置代理、请求额度和缓存。',
        route: pluginSettingsRoute(networkSettingsTabId),
        permission: 'system:plugins:manage',
      },
    ],
  },
]

const availableGroups = computed(() =>
  groups
    .map((group) => ({
      ...group,
      links: group.links.filter(({ permission }) => utils.permission.has([permission])),
    }))
    .filter((group) => group.links.length),
)
const canOpenTools = computed(() => availableGroups.value.some((group) => group.id === 'tools'))
</script>

<template>
  <section class="ncm-entry" aria-labelledby="ncm-plugin-entry-title">
    <div class="ncm-settings-heading mb-4">
      <h2 id="ncm-plugin-entry-title" class="font-medium">管理入口</h2>
      <VButton v-if="canOpenTools" size="sm" :route="ncmToolsRoute">打开工具页</VButton>
    </div>
    <div class="ncm-entry-groups">
      <section v-for="group in availableGroups" :key="group.id" class="min-w-0">
        <h3 class="mb-2 text-sm font-medium text-gray-700">{{ group.title }}</h3>
        <ul class="ncm-entry-list divide-y divide-gray-100">
          <li v-for="link in group.links" :key="link.label">
            <RouterLink :to="link.route" class="ncm-entry-link">
              <span class="min-w-0">
                <span class="block font-medium">{{ link.label }}</span>
                <span class="mt-1 block text-xs text-gray-600">{{ link.description }}</span>
              </span>
              <RiArrowRightSLine class="shrink-0 text-gray-500" aria-hidden="true" />
            </RouterLink>
          </li>
        </ul>
      </section>
    </div>
  </section>
</template>

<style scoped>
.ncm-entry {
  padding: 1rem;
}

.ncm-entry-groups {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 20rem), 1fr));
  gap: 1rem 1.5rem;
}

.ncm-entry-list {
  border-block: 1px solid #e5e7eb;
}

.ncm-entry-link {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 3.5rem;
  gap: 0.75rem;
  padding: 0.625rem 0.5rem;
  font-size: 0.875rem;
}

.ncm-entry-link:hover {
  background: #f9fafb;
}

.ncm-entry-link:focus-visible {
  outline: 2px solid rgb(var(--colors-secondary));
  outline-offset: -2px;
}
</style>
