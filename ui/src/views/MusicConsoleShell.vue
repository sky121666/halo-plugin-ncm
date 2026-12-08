<script setup lang="ts">
import { ref } from 'vue'
import ConsoleProvidersView from './ConsoleProvidersView.vue'
import ConsoleFeaturedView from './ConsoleFeaturedView.vue'
import './music.css'

const activeTab = ref<'providers' | 'featured'>('providers')
</script>

<template>
  <div class="hm-page">
    <div class="hm-row" style="justify-content: space-between">
      <div>
        <h2 style="margin: 0; font-size: 18px">多音源音乐</h2>
        <p class="hm-muted" style="margin: 4px 0 0">
          常规前台/主题播放器/网络限流/AI 参数请直接在「插件详情 → 设置」（Halo 原生 FormKit）中修改。
        </p>
      </div>
      <a class="hm-btn" href="/music" target="_blank" rel="noopener">预览 /music</a>
    </div>

    <div class="hm-tabs" role="tablist">
      <button
        type="button"
        role="tab"
        class="hm-tab"
        :class="{ 'is-active': activeTab === 'providers' }"
        @click="activeTab = 'providers'"
      >
        音源与账号池管理
      </button>
      <button
        type="button"
        role="tab"
        class="hm-tab"
        :class="{ 'is-active': activeTab === 'featured' }"
        @click="activeTab = 'featured'"
      >
        精选歌单与预检
      </button>
    </div>

    <ConsoleProvidersView v-if="activeTab === 'providers'" />
    <ConsoleFeaturedView v-else />
  </div>
</template>
