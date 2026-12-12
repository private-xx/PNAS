<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import NotificationCenter from '@/components/NotificationCenter.vue'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const route = useRoute()
const router = useRouter()

const isLoginPage = computed(() => route.name === 'login')

async function logout() {
  await session.logout()
  await router.replace({ name: 'login' })
}
</script>

<template>
  <div class="app">
    <header v-if="!isLoginPage" class="topbar">
      <div class="brand">PNAS</div>
      <nav class="nav">
        <router-link to="/">文件</router-link>
        <router-link to="/media">媒体</router-link>
        <router-link to="/media/albums">相册</router-link>
        <router-link to="/cinema">影音</router-link>
        <router-link to="/backup">备份</router-link>
        <router-link to="/security">安全</router-link>
        <router-link v-if="session.isAdmin" to="/admin/jobs">任务</router-link>
        <router-link v-if="session.isAdmin" to="/admin/audit">审计</router-link>
      </nav>
      <div class="spacer" />
      <NotificationCenter v-if="session.isLoggedIn" :key="session.username" />
      <span class="user">{{ session.displayName || session.username }}</span>
      <el-button size="small" text @click="logout">退出</el-button>
    </header>
    <main class="content">
      <router-view />
    </main>
  </div>
</template>

<style scoped>
.app {
  min-height: 100vh;
  display: flex;
  flex-direction: column;
}
.topbar {
  display: flex;
  align-items: center;
  gap: 1rem;
  padding: 0.6rem 1rem;
  background: #fff;
  border-bottom: 1px solid #ebeef5;
}
.brand {
  font-weight: 700;
  letter-spacing: 0.2rem;
}
.nav {
  display: flex;
  gap: 1rem;
  margin-left: 1.5rem;
}
.nav a {
  color: #606266;
  text-decoration: none;
  font-size: 0.9rem;
}
/* 用 exact-active:根路径 `/` 的 router-link-active 会在所有页面命中 */
.nav a.router-link-exact-active {
  color: #409eff;
  font-weight: 600;
}
.spacer {
  flex: 1;
}
.user {
  color: #606266;
  font-size: 0.9rem;
}
.content {
  flex: 1;
}
@media (max-width: 720px) {
  .topbar {
    flex-wrap: wrap;
    gap: 0.5rem;
  }
  .nav {
    order: 1;
    width: 100%;
    flex-wrap: wrap;
    gap: 0.5rem 0.9rem;
    margin-left: 0;
  }
}
</style>
