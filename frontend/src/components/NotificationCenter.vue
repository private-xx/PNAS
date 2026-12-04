<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { errorMessage } from '@/api/http'
import * as notificationsApi from '@/api/notifications'

const UNREAD_REFRESH_MS = 30_000

const levelTags = {
  INFO: { label: '信息', type: 'info' },
  WARN: { label: '警告', type: 'warning' },
  CRITICAL: { label: '严重', type: 'danger' },
} as const satisfies Record<notificationsApi.NotificationLevel, { label: string; type: string }>

const drawerOpen = ref(false)
const unreadOnly = ref(false)
const unreadCount = ref(0)
const items = ref<notificationsApi.NotificationDto[]>([])
const nextCursor = ref<string | null>(null)
const loading = ref(false)
const reading = ref<string | null>(null)
let requestId = 0
let countRequestId = 0
let timer: number | undefined
let disposed = false

async function loadUnreadCount(silent = true): Promise<void> {
  const id = ++countRequestId
  try {
    const count = await notificationsApi.getUnreadCount()
    if (id === countRequestId) unreadCount.value = count
  } catch (e) {
    if (id === countRequestId && !silent) ElMessage.error(errorMessage(e, '加载未读通知数量失败'))
  }
}

async function loadPage(cursor?: string): Promise<void> {
  const id = ++requestId
  loading.value = true
  try {
    const page = await notificationsApi.listNotifications({ unreadOnly: unreadOnly.value, cursor })
    if (id !== requestId) return
    items.value = cursor ? [...items.value, ...page.items] : page.items
    nextCursor.value = page.nextCursor
  } catch (e) {
    if (id === requestId) ElMessage.error(errorMessage(e, '加载通知失败'))
  } finally {
    if (id === requestId) loading.value = false
  }
}

function resetList(): void {
  items.value = []
  nextCursor.value = null
  void loadPage()
}

function refresh(): void {
  void loadPage()
  void loadUnreadCount(false)
}

function loadMore(): void {
  if (!loading.value && nextCursor.value && !reading.value) void loadPage(nextCursor.value)
}

async function markRead(notification?: notificationsApi.NotificationDto): Promise<void> {
  if (reading.value || loading.value) return
  reading.value = notification?.id ?? 'all'
  countRequestId++
  try {
    if (notification) {
      const updated = await notificationsApi.markNotificationRead(notification.id)
      if (disposed) return
      unreadCount.value = Math.max(0, unreadCount.value - 1)
      if (drawerOpen.value && loading.value) {
        resetList()
      } else if (unreadOnly.value) {
        items.value = items.value.filter((item) => item.id !== updated.id)
      } else {
        items.value = items.value.map((item) => item.id === updated.id ? updated : item)
      }
    } else {
      const { updated } = await notificationsApi.markAllNotificationsRead()
      if (disposed) return
      unreadCount.value = Math.max(0, unreadCount.value - updated)
      if (drawerOpen.value) resetList()
    }
    await loadUnreadCount()
  } catch (e) {
    if (!disposed) ElMessage.error(errorMessage(e, notification ? '标为已读失败' : '全部已读失败'))
  } finally {
    reading.value = null
  }
}

watch(drawerOpen, (open) => {
  if (open) {
    resetList()
    if (!reading.value) void loadUnreadCount()
  } else {
    requestId++
    loading.value = false
  }
})

// 顶栏只为已登录的会话挂载此组件。
onMounted(() => {
  void loadUnreadCount()
  timer = window.setInterval(() => {
    if (!reading.value) void loadUnreadCount()
  }, UNREAD_REFRESH_MS)
})

onUnmounted(() => {
  disposed = true
  requestId++
  countRequestId++
  window.clearInterval(timer)
})
</script>

<template>
  <el-badge :value="unreadCount" :max="99" :hidden="unreadCount === 0" type="danger">
    <el-button
      size="small"
      text
      :aria-label="unreadCount > 0 ? `通知，${unreadCount} 条未读` : '通知'"
      @click="drawerOpen = true"
    >
      通知
    </el-button>
  </el-badge>

  <el-drawer v-model="drawerOpen" title="站内通知" size="min(100%, 480px)" append-to-body>
    <div class="toolbar">
      <el-checkbox v-model="unreadOnly" :disabled="!!reading" @change="resetList">仅看未读</el-checkbox>
      <el-button :loading="loading" :disabled="!!reading" @click="refresh">刷新</el-button>
      <el-button
        :loading="reading === 'all'"
        :disabled="unreadCount === 0 || loading || !!reading"
        @click="markRead()"
      >
        全部已读
      </el-button>
    </div>

    <div v-loading="loading" class="notifications">
      <el-empty v-if="!loading && !items.length" :description="unreadOnly ? '暂无未读通知' : '暂无通知'" />
      <ul v-else class="notification-list">
        <li v-for="item in items" :key="item.id" class="notification" :class="{ unread: !item.readAt }">
          <div class="heading">
            <el-tag :type="levelTags[item.level].type" size="small">{{ levelTags[item.level].label }}</el-tag>
            <strong>{{ item.title }}</strong>
          </div>
          <p v-if="item.body" class="body">{{ item.body }}</p>
          <div class="metadata">
            <span>{{ item.category }}</span>
            <time :datetime="item.createdAt">{{ new Date(item.createdAt).toLocaleString() }}</time>
            <el-button
              v-if="!item.readAt"
              size="small"
              type="primary"
              text
              :loading="reading === item.id"
              :disabled="loading || !!reading"
              @click="markRead(item)"
            >
              标为已读
            </el-button>
          </div>
        </li>
      </ul>
    </div>
    <el-button v-if="nextCursor" class="load-more" :disabled="loading || !!reading" @click="loadMore">
      加载更多
    </el-button>
  </el-drawer>
</template>

<style scoped>
.toolbar,
.heading,
.metadata {
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.toolbar,
.metadata {
  flex-wrap: wrap;
}

.toolbar {
  margin-bottom: 0.75rem;
}

.toolbar :deep(.el-button + .el-button) {
  margin-left: 0;
}

.notifications {
  min-height: 3rem;
}

.notification-list {
  display: grid;
  gap: 0.5rem;
  padding: 0;
  margin: 0;
  list-style: none;
}

.notification {
  padding: 0.75rem;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: var(--el-border-radius-base);
  overflow-wrap: anywhere;
}

.unread {
  border-left: 3px solid var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}

.body {
  margin: 0.5rem 0;
  white-space: pre-wrap;
}

.metadata {
  margin-top: 0.5rem;
  color: var(--el-text-color-secondary);
  font-size: 0.8rem;
}

.metadata .el-button {
  margin-left: auto;
}

.load-more {
  margin-top: 0.75rem;
}
</style>
