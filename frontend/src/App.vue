<script setup lang="ts">
import { watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useSessionStore } from '@/stores/session'
import AppShell from '@/ui/AppShell.vue'

const session = useSessionStore()
const route = useRoute()

// 包括浏览器后退到登录页的情况；登录成功到路由切换之间仍只渲染登录页。
watch(() => route.name, name => {
  if (name === 'login') session.clear()
}, { immediate: true, flush: 'sync' })
watch(() => session.generation, () => {
  ElMessage.closeAll()
  ElMessageBox.close()
})
</script>

<template>
  <router-view v-if="route.name === 'login'" />
  <AppShell v-else-if="session.isLoggedIn" :key="session.generation">
    <router-view />
  </AppShell>
</template>
