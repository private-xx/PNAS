<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { isAxiosError } from 'axios'
import { http } from '@/api/http'
import type { MaintenanceType } from '@/api/storage'
import { maintenance, types, useStorageAdmin, type ConfirmAction } from './adminWorkflows'

const props = defineProps<{ canManage: () => boolean; confirm: ConfirmAction }>()
const emit = defineEmits<{ denied: [] }>()
let disposed = false
const active = () => !disposed && props.canManage()
const { saved, draft, busy, refreshing, changed, blocked, validDays, error, notice, tracks, load, save, start, refresh } =
  useStorageAdmin(active, props.confirm)
const results = computed(() => Object.values(tracks))
const locked = computed(() => busy.value || refreshing.value || !!error.value)
function inProgress(type: MaintenanceType) {
  const task = tracks[type]
  return task && (!task.state || ['QUEUED', 'RUNNING', 'FAILED'].includes(task.state))
}
let timer: number | undefined
// 工作流将请求异常转换为文案。仅在本面板的请求期间识别 403，不依赖后端错误文本。
const interceptor = http.interceptors.response.use(undefined, e => {
  if (active() && isAxiosError(e) && e.response?.status === 403) {
    const url = e.config?.url
    if ((refreshing.value && url === '/jobs') ||
      (busy.value && (url === '/admin/storage/policy' || url === '/admin/storage/maintenance'))) emit('denied')
  }
  return Promise.reject(e)
})
onMounted(() => {
  void load()
  timer = window.setInterval(() => {
    if (active() && !locked.value && types.some(inProgress)) void refresh()
  }, 5000)
})
onBeforeUnmount(() => {
  disposed = true
  http.interceptors.response.eject(interceptor)
  window.clearInterval(timer)
})
</script>

<template>
  <section aria-label="存储策略">
    <div class="bar"><h2>存储策略</h2><button :disabled="busy || refreshing" @click="load">重载策略</button></div>
    <p v-if="error" class="issue" role="alert">{{ error }}{{ saved ? ' · 数据可能已过期，请重载策略后核对。' : '' }}</p>
    <p v-else-if="!saved" role="status">正在加载存储策略…</p>
    <div v-if="saved" class="card">
      <article class="bar">
        <div>
          <h3>回收站保留天数</h3>
          <p class="meta">已保存 {{ saved.retentionDays }} 天 · 按 UTC 整天计算</p>
        </div>
        <input v-model.number="draft.retentionDays" aria-label="回收站保留天数" type="number" min="1" max="3650" step="1" :disabled="locked || !!inProgress('TRASH')" />
      </article>
      <article v-for="type in types" :key="type" class="bar">
        <div class="grow">
          <h3>{{ maintenance[type].title }} · 允许实删</h3>
          <p class="meta">已保存：{{ saved[maintenance[type].flag] ? '允许实删' : '仅预览' }}</p>
        </div>
        <button class="switch" role="switch" :aria-checked="draft[maintenance[type].flag]" :aria-label="`${maintenance[type].title}实删`"
          :disabled="locked" @click="draft[maintenance[type].flag] = !draft[maintenance[type].flag]" />
      </article>
      <div class="bar divide">
        <div class="grow">
          <div class="meta">两项开关独立生效。保存后控制每日任务和手动清除，关闭时每日只预览。</div>
          <p v-if="blocked" role="status">{{ blocked }}</p>
          <p v-if="notice && !changed" role="status">{{ notice }}</p>
        </div>
        <button class="primary" :disabled="locked || !changed || !!blocked" @click="save">保存存储策略</button>
      </div>
    </div>
  </section>
  <section v-if="saved" aria-label="维护预览">
    <div class="bar">
      <h2>维护预览</h2>
      <button v-if="results.length" :disabled="locked" @click="refresh">刷新任务</button>
    </div>
    <div class="card">
      <article class="bar">
        <div class="grow"><h3>回收站元数据</h3><p class="meta">按输入的保留天数试算到期子树，不保存策略、不删除数据。</p></div>
        <button :disabled="locked || !!inProgress('TRASH') || !validDays" @click="start('TRASH')">试算到期数量</button>
      </article>
      <article class="bar">
        <div class="grow"><h3>物理回收</h3><p class="meta">预览和实删前均需运维离线核验并登记源卷身份，否则任务会失败。无引用对象至少保护 24 小时，下一轮复查后才可能删除。</p></div>
        <button :disabled="locked || !!inProgress('GC')" @click="start('GC')">预览物理回收</button>
      </article>
    </div>
  </section>
  <section v-if="saved && results.length" aria-label="维护任务" aria-live="polite">
    <h2>维护任务</h2>
    <div class="card">
      <article v-for="track in results" :key="track.id">
        <router-link :to="{ name: 'jobs', query: { id: track.id } }">任务中心 · {{ track.id }}</router-link>
        <p :class="{ issue: track.failed }">{{ track.ready ? '预览完成：' : track.state === 'RUNNING' ? '执行中：' : '' }}{{ track.message }}</p>
      </article>
    </div>
  </section>
  <section v-if="saved" aria-label="实际清除">
    <h2>实际清除</h2>
    <p class="meta">只按已保存的策略提交任务。提交不代表清除完成，请核对任务结果。</p>
    <div class="card">
      <article v-for="type in types" :key="type" class="bar">
        <div class="grow">
          <h3>{{ maintenance[type].title }}</h3>
          <p class="meta">{{ maintenance[type].risk }}</p>
        </div>
        <button class="danger" :disabled="locked || !!inProgress(type) || changed || !saved[maintenance[type].flag]" @click="start(type, false)">
          {{ type === 'TRASH' ? '清除到期项' : '执行物理回收' }}
        </button>
      </article>
    </div>
  </section>
</template>
