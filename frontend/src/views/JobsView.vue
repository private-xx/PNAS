<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRoute } from 'vue-router'
import PageTools from '@/ui/PageTools.vue'
import Icon from '@/ui/Icon.vue'
import { useSessionStore } from '@/stores/session'
import { maintenance, maintenanceSummary, maintenanceType } from '@/components/adminWorkflows'
import * as jobsApi from '@/api/jobs'
import * as mediaApi from '@/api/media'
import { errorMessage } from '@/api/http'

const AUTO_REFRESH_MS = 5000

const session = useSessionStore()
const route = useRoute()
const target = computed(() => route.query.id)
const jobs = ref<jobsApi.JobDto[]>([])
const visible = computed(() => target.value ? jobs.value.filter(j => j.id === target.value) : jobs.value)
const loadError = ref('')
const action = ref('')
let confirming = false
const state = ref('')
const loading = ref(false)
const reindexing = ref(false)
let timer: number | undefined
let reloadInFlight = false
let pendingReload: { silent: boolean } | null = null
let disposed = false
const generation = session.generation
const active = () => !disposed && session.generation === generation && session.isAdmin

const stateOptions: { label: string; value: jobsApi.JobState }[] = [
  { label: '排队中', value: 'QUEUED' },
  { label: '执行中', value: 'RUNNING' },
  { label: '成功', value: 'SUCCESS' },
  { label: '失败', value: 'FAILED' },
  { label: '死信', value: 'DEAD' },
]

const stateLabels: Record<jobsApi.JobState, string> = {
  QUEUED: '排队中',
  RUNNING: '执行中',
  SUCCESS: '成功',
  FAILED: '失败',
  DEAD: '死信',
}

const stateTagTypes: Record<jobsApi.JobState, 'primary' | 'success' | 'warning' | 'danger' | 'info'> = {
  QUEUED: 'info',
  RUNNING: 'primary',
  SUCCESS: 'success',
  FAILED: 'warning',
  DEAD: 'danger',
}

function stateLabel(job: jobsApi.JobDto): string {
  if (job.error === 'cancelled by admin') return '已取消'
  if (job.state === 'SUCCESS' && maintenanceType(job)) return job.result?.failed ? '部分失败' : '执行结束'
  return stateLabels[job.state]
}

function stateTagType(job: jobsApi.JobDto): 'primary' | 'success' | 'warning' | 'danger' | 'info' {
  if (maintenanceType(job) && job.result?.failed) return 'danger'
  return stateTagTypes[job.state]
}

function formatTime(iso: string | null): string {
  if (!iso) return '—'
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString()
}

async function reload(silent = false): Promise<void> {
  if (!active()) return
  // 已有请求在飞:排队一次(非静默优先),等它结束后立即补拉,避免刷新被丢弃。
  if (reloadInFlight) {
    pendingReload = { silent: (pendingReload?.silent ?? true) && silent }
    return
  }
  reloadInFlight = true
  const requestedState = state.value
  // 自动刷新不显示 loading 遮罩,避免列表每 5 秒闪烁一次。
  if (!silent) loading.value = true
  try {
    const result = await jobsApi.listJobs(requestedState || undefined)
    // 筛选在请求期间被切换时丢弃旧结果,由排队的 reload 按新筛选拉取。
    if (active() && requestedState === state.value) {
      loadError.value = ''
      jobs.value = result
    }
  } catch (e) {
    if (!active()) return
    loadError.value = errorMessage(e, '加载任务失败')
  } finally {
    reloadInFlight = false
    if (!silent) loading.value = false
    const pending = pendingReload
    pendingReload = null
    if (pending && active()) {
      void reload(pending.silent)
    }
  }
}

/** 用接口返回的最新任务替换列表中的对应项,避免刷新排队时操作按钮状态滞后。 */
function patchJob(updated: jobsApi.JobDto): void {
  const index = jobs.value.findIndex((job) => job.id === updated.id)
  if (index !== -1) {
    jobs.value[index] = updated
  }
}

function canRetry(job: jobsApi.JobDto) {
  return job.state === 'FAILED' || job.state === 'DEAD'
}

function canCancel(job: jobsApi.JobDto) {
  return job.state === 'QUEUED' || (job.state === 'RUNNING' && !maintenanceType(job))
}

async function control(job: jobsApi.JobDto, retry: boolean) {
  if (action.value || !active()) return
  action.value = job.id
  const type = maintenanceType(job)
  try {
    if (type) {
      const real = job.payload.dryRun === false
      const title = `${retry ? '重试' : '取消'}${maintenance[type].title}${real ? '实删' : '预览'}`
      confirming = true
      const confirmed = await ElMessageBox.confirm(
        `任务 ${job.id}。${retry && real ? maintenance[type].risk : '请确认操作。'}`, title,
        { type: 'warning', confirmButtonText: retry ? '确认重试' : '确认取消', cancelButtonText: '返回' },
      ).then(() => true, () => false)
      confirming = false
      if (!confirmed) return
    }
    if (!active()) return
    const current = jobs.value.find(row => row.id === job.id)
    if (!current || !(retry ? canRetry(current) : canCancel(current))) {
      ElMessage.warning('任务状态已变化，请刷新后核对')
      return
    }
    const updated = await (retry ? jobsApi.retryJob(job.id) : jobsApi.cancelJob(job.id))
    if (!active()) return
    patchJob(updated)
    ElMessage.success(retry ? '已重新排队' : '已取消')
    await reload()
  } catch (e) {
    if (!active()) return
    ElMessage.error(errorMessage(e, retry ? '重试失败' : '取消失败'))
  } finally {
    action.value = ''
  }
}

async function reindex(): Promise<void> {
  if (!active() || reindexing.value) return
  reindexing.value = true
  try {
    const { jobId } = await mediaApi.reindexMedia()
    if (!active()) return
    ElMessage.success(`已触发重建媒体索引(${jobId.slice(0, 8)}…)`)
    await reload()
  } catch (e) {
    if (!active()) return
    // 非管理员会收到 403,优先展示后端返回的消息。
    ElMessage.error(errorMessage(e, '重建媒体索引失败(需要管理员权限)'))
  } finally {
    reindexing.value = false
  }
}

onMounted(() => {
  void reload()
  timer = window.setInterval(() => void reload(true), AUTO_REFRESH_MS)
})

onBeforeUnmount(() => {
  disposed = true
  if (confirming) ElMessageBox.close()
  window.clearInterval(timer)
})
</script>

<template>
  <div v-if="session.isAdmin" class="jobs">
    <PageTools>
      <template #path>
        <div class="job-path"><span>管理</span><Icon name="ChevronRight" />任务</div>
      </template>
    </PageTools>
    <div class="toolbar">
      <el-select v-if="!target" v-model="state" placeholder="全部状态" style="width: 160px" @change="reload()">
        <el-option label="全部" value="" />
        <el-option v-for="option in stateOptions" :key="option.value" :label="option.label" :value="option.value" />
      </el-select>
      <router-link v-else :to="{ name: 'jobs' }">全部任务</router-link>
      <el-button :loading="loading" @click="reload()">刷新</el-button>
      <el-button type="primary" :loading="reindexing" @click="reindex">重建媒体索引</el-button>
      <span class="auto-hint">每 5 秒自动刷新</span>
    </div>

    <p v-if="loadError" role="alert" class="failure">{{ loadError }}，当前结果可能已过期。</p>
    <p v-if="target">任务 ID：{{ target }}</p>
    <div v-loading="loading">
      <p v-if="!loading && !visible.length">{{ target ? '未找到该任务' : '暂无任务' }}</p>
      <article v-for="job in visible" :key="job.id">
        <div class="details">
          <div class="heading">
            <strong>{{ job.type }}</strong>
            <el-tag :type="stateTagType(job)">{{ stateLabel(job) }}</el-tag>
            <span class="id">{{ job.id }}</span>
          </div>
          <p v-if="maintenanceType(job)" :class="{ failure: job.error || job.result?.failed || job.state === 'FAILED' || job.state === 'DEAD' }">
            {{ maintenanceSummary(job) }}
          </p>
          <p v-else-if="job.error" class="failure">{{ job.error }}</p>
          <small>尝试 {{ job.attempt }}/{{ job.maxAttempts }}
            <template v-if="job.state === 'QUEUED' || job.state === 'FAILED'"> · 下次执行 {{ formatTime(job.nextRunAt) }}</template>
            <template v-if="job.finishedAt"> · 结束于 {{ formatTime(job.finishedAt) }}</template>
          </small>
        </div>
        <el-button
          v-if="canRetry(job) || canCancel(job)" :disabled="!!action" :type="canRetry(job) ? 'primary' : 'danger'" plain
          :aria-label="`${canRetry(job) ? '重试' : '取消'}任务 ${job.type} ${job.id.slice(0, 8)}`"
          @click="control(job, canRetry(job))"
        >{{ canRetry(job) ? '重试' : '取消' }}</el-button>
      </article>
    </div>
  </div>
</template>

<style scoped>
.job-path { display: flex; align-items: center; gap: 9px; font-size: 13px; font-weight: 500; }
.job-path span { color: var(--sub); }
.job-path svg { width: 14px; color: var(--faint); }
.jobs {
  padding: 1rem;
  max-width: 100%;
  overflow-wrap: anywhere;
}
article, .heading {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.6rem;
}
article {
  padding: 1rem;
  background: white;
  border-bottom: 1px solid var(--el-border-color);
}
.details { min-width: 0; flex: 1 1 22rem; }
.id, small { color: var(--el-text-color-regular); font-size: 0.85rem; }
p { margin: 0.5rem 0; font-size: 0.925rem; line-height: 1.6; }
.failure { color: var(--el-color-danger-dark-2); }
.toolbar {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  margin-bottom: 0.75rem;
  flex-wrap: wrap;
}
.auto-hint {
  color: #909399;
  font-size: 0.8rem;
}
</style>
