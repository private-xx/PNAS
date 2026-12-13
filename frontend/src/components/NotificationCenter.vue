<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import { isAxiosError } from 'axios'
import * as api from '@/api/notifications'
import Icon from '@/ui/Icon.vue'

const levels = { INFO: '信息', WARN: '警告', CRITICAL: '严重' } as const
const panel = ref<HTMLDialogElement>()
const unreadOnly = ref(false)
const unreadCount = ref(0)
const countFailed = ref(false)
const items = ref<api.NotificationDto[]>([])
const nextCursor = ref<string | null>(null)
const loading = ref(false)
const reading = ref(false)
const error = ref('')
const hasUnread = computed(() => (!countFailed.value && unreadCount.value > 0) || items.value.some(item => !item.readAt))
let retryCursor: string | undefined
let pageId = 0
let countId = 0
let timer: number
let disposed = false

function accessLost(reason: unknown) {
  if (!isAxiosError(reason) || reason.response?.status !== 403) return false
  reset()
  countId++
  unreadCount.value = 0
  countFailed.value = true
  error.value = '无权查看通知'
  return true
}

async function count() {
  const id = ++countId
  try {
    const value = await api.getUnreadCount()
    if (id !== countId) return
    unreadCount.value = value
    countFailed.value = false
  } catch (reason) {
    if (id === countId && !accessLost(reason)) countFailed.value = true
  }
}

async function load(cursor?: string) {
  const id = ++pageId
  loading.value = true
  error.value = ''
  retryCursor = cursor
  try {
    const page = await api.listNotifications({ unreadOnly: unreadOnly.value, cursor })
    if (id !== pageId) return
    const rows = new Map((cursor ? items.value : []).map(item => [item.id, item]))
    for (const item of page.items) rows.set(item.id, item)
    items.value = [...rows.values()]
    nextCursor.value = page.nextCursor
  } catch (reason) {
    if (id !== pageId || accessLost(reason)) return
    error.value = cursor ? '加载更多失败' : items.value.length ? '刷新失败，内容可能已过期' : '加载通知失败'
  } finally {
    if (id === pageId) loading.value = false
  }
}

function reset() {
  pageId++
  loading.value = false
  items.value = []
  nextCursor.value = null
  retryCursor = undefined
  error.value = ''
}
function refresh() {
  void count()
  void load()
}
function retry() {
  if (countFailed.value) void count()
  if (error.value) void load(retryCursor)
}
function open() {
  panel.value?.showModal()
  refresh()
}
function close() {
  panel.value?.close()
  reset()
  unreadOnly.value = false
  // 铃铛属于常驻顶栏，关闭面板不应废弃已读操作触发的计数刷新。
}
function filter() {
  unreadOnly.value = !unreadOnly.value
  reset()
  void load()
}
async function markRead(item?: api.NotificationDto) {
  if (reading.value || loading.value) return
  reading.value = true
  const id = pageId
  countId++
  try {
    const updated = item ? await api.markNotificationRead(item.id) : await api.markAllNotificationsRead()
    if (disposed) return
    // 已读操作不能撤销。若期间关闭并重新打开，重读当前筛选，不拼回旧列表。
    if (panel.value?.open) {
      if (id !== pageId || 'updated' in updated) {
        void load()
      } else if (unreadOnly.value) {
        items.value = items.value.filter(row => row.id !== updated.id)
        if (!items.value.length && nextCursor.value) void load()
      } else {
        items.value = items.value.map(row => row.id === updated.id ? updated : row)
      }
    }
    void count()
  } catch (reason) {
    if (id !== pageId || accessLost(reason)) return
    error.value = item ? '标为已读失败，请刷新后重试' : '全部已读失败，请刷新后重试'
    retryCursor = undefined
  } finally {
    reading.value = false
  }
}

onMounted(() => {
  void count()
  timer = window.setInterval(() => { if (!reading.value) void count() }, 30_000)
})
onBeforeUnmount(() => {
  disposed = true
  countId++
  window.clearInterval(timer)
  close()
})
</script>

<template>
  <button class="bell" :class="{ unread: unreadCount && !countFailed }" aria-haspopup="dialog"
    :aria-label="countFailed ? '通知，未读数获取失败' : unreadCount ? `通知，${unreadCount} 条未读` : '通知'" @click="open">
    <Icon name="Bell" />
  </button>
  <dialog ref="panel" aria-label="站内通知" @cancel.prevent="close" @click.self="close">
    <div class="sheet">
      <header>
        <div class="row">
          <h2>站内通知</h2>
          <span v-if="!countFailed">{{ unreadCount }} 条未读</span>
          <button class="end" aria-label="关闭通知" autofocus @click="close"><Icon name="X" /></button>
        </div>
        <div class="row actions">
          <button :aria-pressed="unreadOnly" :disabled="reading" @click="filter">仅看未读</button>
          <button :disabled="loading || reading" @click="refresh">刷新</button>
          <button class="end" :disabled="loading || reading || !hasUnread" @click="markRead()">全部已读</button>
        </div>
      </header>
      <div v-if="error || countFailed" class="notice" role="alert">
        {{ error || '未读数获取失败' }}
        <button :disabled="loading || reading" @click="retry">重试</button>
      </div>
      <ul :aria-busy="loading">
        <li v-for="item in items" :key="item.id" :class="{ unread: !item.readAt }">
          <div class="row heading">
            <span :class="item.level">{{ levels[item.level] }}</span><strong>{{ item.title }}</strong>
          </div>
          <p v-if="item.body">{{ item.body }}</p>
          <div class="row meta">
            <span>{{ item.category }}</span>
            <time :datetime="item.createdAt">{{ new Date(item.createdAt).toLocaleString() }}</time>
            <button v-if="!item.readAt" class="end" :disabled="loading || reading" @click="markRead(item)">标为已读</button>
          </div>
        </li>
      </ul>
      <div v-if="loading" class="notice" role="status">加载中…</div>
      <button v-else-if="nextCursor && !error" class="more" :disabled="reading" @click="load(nextCursor)">加载更多</button>
      <div v-else-if="!items.length && !error" class="notice">{{ unreadOnly ? '暂无未读通知' : '暂无通知' }}</div>
    </div>
  </dialog>
</template>

<style scoped>
button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: 35px;
  padding: 0 10px;
  border-radius: 11px;
  border: 0;
  color: var(--active-text);
  font: inherit;
  font-size: 13px;
  font-weight: 500;
  background: transparent;
  cursor: pointer;
  transition: background var(--duration);
}
button:disabled { opacity: .55; cursor: default; }
button:enabled:hover { background: var(--hover); }
.bell { position: relative; flex: none; width: 35px; padding: 0; border-radius: 50%; color: var(--deep); }
.bell.unread::after {
  content: '';
  position: absolute;
  top: calc(50% - 12px);
  right: calc(50% - 12px);
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent);
  border: 1.5px solid var(--bg);
}
dialog {
  position: fixed;
  inset: 0 0 0 auto;
  width: min(100%, 460px);
  max-width: none;
  height: 100dvh;
  max-height: none;
  margin: 0;
  padding: 0;
  border: none;
  box-shadow: -12px 0 50px #091b3920;
  color: var(--ink);
  background: var(--side);
  overscroll-behavior: contain;
}
dialog[open] { animation: slide var(--duration) ease-out; }
@keyframes slide { from { transform: translateX(100%); } }
dialog::backdrop { background: #0e1e3340; backdrop-filter: blur(4px); }
.sheet { min-height: 100%; padding-bottom: calc(20px + env(safe-area-inset-bottom)); }
header { position: sticky; top: 0; background: var(--side); padding: calc(22px + env(safe-area-inset-top)) 20px 14px; }
.row { display: flex; align-items: center; gap: 8px; }
h2 { font-size: 22px; margin: 0; }
header span, .meta, .notice { color: var(--sub); font-size: 12px; }
header .end svg { color: var(--deep); }
.end { margin-left: auto; }
.actions { margin-top: 14px; gap: 4px; }
.actions button { background: var(--card); }
.actions [aria-pressed=true] { background: var(--active); }
ul { list-style: none; padding: 0 16px; margin: 0; }
li { padding: 16px; border-radius: 16px; background: var(--card); overflow-wrap: anywhere; box-shadow: var(--shadow); }
li + li { margin-top: 10px; }
.heading span { flex: none; border-radius: 7px; font-size: 12px; padding: 3px 7px; background: color-mix(in srgb, currentColor 10%, transparent); }
.INFO { color: var(--active-text); }
.WARN { color: #925400; }
.CRITICAL { color: #bd243d; }
html.dark .WARN { color: #ffc466; }
html.dark .CRITICAL { color: #ff8693; }
.unread .heading::after { content: ''; flex: none; margin-left: auto; background: var(--accent); border-radius: 50%; width: 7px; height: 7px; }
p { white-space: pre-wrap; color: var(--deep); line-height: 1.55; margin: 10px 0; }
.meta { flex-wrap: wrap; margin-top: 8px; }
.meta button { margin-right: -8px; }
.notice { text-align: center; padding: 20px; font-size: 14px; }
.more { display: flex; margin: 14px auto 0; }
@media (max-width: 740px) {
  dialog { width: 100%; }
  button { min-height: 44px; min-width: 44px; }
  .bell svg { width: 18px; height: 18px; }
  header { padding-inline: 16px; }
}
</style>
