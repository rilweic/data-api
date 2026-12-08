<script setup lang="ts">
import { zhCn } from '@data-api/shared/element-plus'
import { onBeforeUnmount, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useSessionStore } from '@/stores/session'

const router = useRouter()
const route = useRoute()
const session = useSessionStore()

function handleUnauthorized(event: Event) {
  if ((event as CustomEvent<string>).detail !== 'data_api_console_token') return
  session.clear()
  if (route.path !== '/login') {
    router.replace({ path: '/login', query: { redirect: route.fullPath } })
  }
}

onMounted(() => window.addEventListener('data-api:unauthorized', handleUnauthorized))
onBeforeUnmount(() => window.removeEventListener('data-api:unauthorized', handleUnauthorized))
</script>

<template>
  <el-config-provider :locale="zhCn"><router-view /></el-config-provider>
</template>
