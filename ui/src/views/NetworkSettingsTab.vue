<script setup lang="ts">
import { loadNetworkSettings, saveNetworkSettings } from '@/api/networkSettings'
import NetworkSettingsFields from '@/components/NetworkSettingsFields.vue'
import SettingsForm from '@/components/SettingsForm.vue'
</script>

<template>
  <SettingsForm title="网络与限流" :load="loadNetworkSettings" :save="saveNetworkSettings">
    <template #default="fields"><NetworkSettingsFields v-bind="fields" /></template>
  </SettingsForm>
</template>
