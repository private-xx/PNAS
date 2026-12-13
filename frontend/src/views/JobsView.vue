<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { isAxiosError } from 'axios'
import { useRoute } from 'vue-router'
import PageTools from '@/ui/PageTools.vue'
import Icon from '@/ui/Icon.vue'
import { useSessionStore } from '@/stores/session'
import { maintenance, maintenanceSummary, maintenanceType } from '@/components/adminWorkflows'
import { cancelJob, listJobs, retryJob, type JobDto, type JobState } from '@/api/jobs'
import { reindexMedia } from '@/api/media'
import { errorMessage } from '@/api/http'

const session = useSessionStore()
const generation = session.generation
const route = useRoute()
const target = computed(() => route.query.id)
const jobs = ref<JobDto[]>([])
const visible = computed(() => target.value ? jobs.value.filter(j => j.id === target.value) : jobs.value)
const state = ref('')
const loadError = ref('')
const notice = ref('')
const loading = ref(false)
const acting = ref(false)
const denied = ref(false)
const expanded = ref('')
const modal = ref<HTMLDialogElement>()
const pending = ref<{ job: JobDto; retry: boolean; title: string; impact: string }>()
const armed = ref(false)
let armTimer: number | undefined
let timer: number | undefined
let request = 0
let disposed = false
const active = () => !disposed && session.generation === generation && session.isAdmin && !denied.value
const stateLabels: Record<JobState, string> = {
  QUEUED: '排队中', RUNNING: '执行中', SUCCESS: '成功', FAILED: '失败', DEAD: '死信',
}
function stateLabel(job: JobDto) {
  if (job.error === 'cancelled by admin') return '已取消'
  if (job.state === 'SUCCESS' && maintenanceType(job)) return job.result?.failed ? '部分失败' : '执行结束'
  return stateLabels[job.state]
}
function progress(job: JobDto) {
  if (job.state === 'QUEUED' || job.state === 'FAILED') return `下次执行 ${new Date(job.nextRunAt).toLocaleString()}`
  if (job.finishedAt) return `结束于 ${new Date(job.finishedAt).toLocaleString()}`
  if (job.startedAt) return `开始于 ${new Date(job.startedAt).toLocaleString()}`
  return '—'
}
const canRetry = (job: JobDto) => job.state === 'FAILED' || job.state === 'DEAD'
const canCancel = (job: JobDto) => job.state === 'QUEUED' || (job.state === 'RUNNING' && !maintenanceType(job))
const real = (job: JobDto) => !!maintenanceType(job) && job.payload.dryRun === false

function closePrompt() {
  window.clearTimeout(armTimer)
  armed.value = false
  modal.value?.close()
  pending.value = undefined
}
function stop() {
  request++
  window.clearInterval(timer)
  closePrompt()
  jobs.value = []
  notice.value = loadError.value = expanded.value = ''
}
watch(active, allowed => { if (!allowed) stop() }, { flush: 'sync' })
onBeforeUnmount(() => { disposed = true; stop() })

// 确认期间仍然轮询。即使新状态也能重试，也不能沿用旧的确认。
function unchanged(job: JobDto) {
  const row = visible.value.find(j => j.id === job.id)
  return row && row.type === job.type && row.state === job.state && row.attempt === job.attempt &&
    row.nextRunAt === job.nextRunAt && row.payload.dryRun === job.payload.dryRun &&
    row.payload.retentionDays === job.payload.retentionDays
}
async function reload(silent = false) {
  if (!active() || (silent && (loading.value || acting.value))) return
  const id = ++request
  loading.value = true
  try {
    const rows = await listJobs(state.value || undefined)
    if (!active() || id !== request) return
    jobs.value = rows
    loadError.value = ''
    if (!visible.value.some(j => j.id === expanded.value)) expanded.value = ''
    if (pending.value && !unchanged(pending.value.job)) {
      closePrompt()
      notice.value = '任务状态已变化，请核对后重新操作。'
    }
  } catch (e) {
    if (!active()) return
    if (isAxiosError(e) && e.response?.status === 403) denied.value = true
    else if (id === request) {
      closePrompt()
      loadError.value = errorMessage(e, '加载任务失败')
    }
  } finally {
    if (active() && id === request) loading.value = false
  }
}
function filter() {
  closePrompt()
  jobs.value = []
  expanded.value = notice.value = loadError.value = ''
  if (!acting.value) void reload()
}
watch(target, () => { state.value = ''; filter() })
onMounted(() => {
  if (!active()) return
  void reload()
  timer = window.setInterval(() => void reload(true), 5000)
})

async function control(job: JobDto) {
  if (!active() || acting.value || pending.value || loadError.value) return
  const type = maintenanceType(job)
  const retry = canRetry(job)
  if (!type) return submit(job, retry)
  const spec = maintenance[type]
  pending.value = {
    job, retry, title: `${retry ? '重试' : '取消'}${spec.title}${real(job) ? '实删' : '预览'}`,
    impact: retry && real(job) ? spec.risk : retry ? '重新执行预览，不会实际删除。' : '取消排队，不会撤销已完成的操作。',
  }
  await nextTick()
  if (!active() || !pending.value || !modal.value) return
  modal.value.showModal()
  armTimer = window.setTimeout(() => { armed.value = true }, 450)
}
function confirm() {
  if (!armed.value || !pending.value) return
  const { job, retry } = pending.value
  closePrompt()
  void submit(job, retry)
}
async function submit(job?: JobDto, retry = false) {
  if (!active() || acting.value || loadError.value) return
  if (job && (!unchanged(job) || !(retry ? canRetry(job) : canCancel(job)))) {
    notice.value = '任务状态已变化，请核对后重新操作。'
    await reload()
    return
  }
  acting.value = true
  notice.value = ''
  // 写前已发出的轮询不能覆盖写回执。写后只补读，即使 409 也不重放。
  request++
  loading.value = false
  try {
    if (job) {
      const updated = await (retry ? retryJob(job.id) : cancelJob(job.id))
      if (!active()) return
      jobs.value = jobs.value.map(j => j.id === updated.id ? updated : j).filter(j => !state.value || j.state === state.value)
      notice.value = retry ? '已重新排队' : '已取消任务'
    } else {
      const { jobId } = await reindexMedia()
      if (!active()) return
      notice.value = `已触发重建媒体索引，任务 ID：${jobId}`
    }
  } catch (e) {
    if (!active()) return
    const status = isAxiosError(e) && e.response?.status
    if (status === 403) denied.value = true
    else if (status === 409) notice.value = `任务状态已变化或存在冲突：${errorMessage(e, '请核对任务')}。未自动重试。`
    else notice.value = errorMessage(e, job ? (retry ? '重试失败' : '取消失败') : '重建媒体索引失败')
  } finally {
    if (active()) {
      await reload()
      if (active()) acting.value = false
    }
  }
}

const copying = ref(false)
const copyMessage = ref('')
watch(expanded, () => { copyMessage.value = '' })
async function copy(text: string) {
  if (!active() || copying.value) return
  const row = expanded.value
  copying.value = true
  copyMessage.value = ''
  try {
    await navigator.clipboard.writeText(text)
    if (active() && expanded.value === row) copyMessage.value = '已复制'
  } catch {
    if (active() && expanded.value === row) copyMessage.value = '复制失败，请选择文字手动复制。'
  } finally { copying.value = false }
}
</script>

<template>
  <div v-if="active()" class="jobs">
    <PageTools><template #path><div class="job-path"><span>管理</span><Icon name="ChevronRight" />任务</div></template></PageTools>
    <header>
      <div><h1>任务</h1><small>每 5 秒自动刷新</small></div>
      <div class="tools">
        <router-link v-if="target" :to="{ name: 'jobs' }">全部任务</router-link>
        <select v-else v-model="state" aria-label="筛选状态" :disabled="acting" @change="filter">
          <option value="">全部状态</option>
          <option v-for="(label, value) in stateLabels" :key="value" :value="value">{{ label }}</option>
        </select>
        <button :disabled="loading || acting" @click="reload()"><Icon name="RotateCcw" />刷新</button>
        <button class="primary" :disabled="acting || !!loadError" @click="submit()">重建媒体索引</button>
      </div>
    </header>
    <p v-if="target && !visible.length && !loading">任务 ID：{{ target }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="loadError" role="alert" class="danger">{{ loadError }}。当前结果可能已过期。
      <button :disabled="loading || acting" @click="reload()">重试</button>
    </p>
    <table v-if="visible.length" aria-label="任务列表">
      <thead><tr><th>任务类型与 ID</th><th>状态</th><th>执行进度</th><th>操作</th></tr></thead>
      <tbody v-for="job in visible" :key="job.id">
        <tr>
          <td><strong>{{ job.type }}</strong> <b v-if="real(job)" class="danger">实删</b>
            <small :class="{ desktop: !target }">{{ job.id }}</small>
            <small v-if="!target" class="phone">{{ job.id.length > 12 ? job.id.slice(0, 8) + '…' : job.id }}</small>
          </td>
          <td><span class="tag" :class="[job.state, { danger: job.result?.failed }]">{{ stateLabel(job) }}</span></td>
          <td>尝试 {{ job.attempt }}/{{ job.maxAttempts }}<small class="desktop">{{ progress(job) }}</small></td>
          <td><div class="tools">
            <button :aria-expanded="expanded === job.id" :aria-label="expanded === job.id ? '收起任务详情' : '展开任务详情'"
              @click="expanded = expanded === job.id ? '' : job.id">{{ expanded === job.id ? '收起' : '详情' }}</button>
            <button v-if="canRetry(job) || canCancel(job)" :disabled="acting || !!loadError" :class="{ danger: !canRetry(job) || real(job) }"
              :aria-label="`${canRetry(job) ? '重试' : '取消'}任务 ${job.type} ${job.id.slice(0, 8)}`"
              @click="control(job)">{{ canRetry(job) ? '重试' : '取消' }}</button>
          </div></td>
        </tr>
        <tr v-if="expanded === job.id" class="details"><td colspan="4">
          <div class="phone"><template v-if="!target">任务 ID：{{ job.id }}<br></template>{{ progress(job) }}</div>
          <p v-if="maintenanceType(job) || job.error" :class="{ danger: job.error || job.result?.failed }">{{ maintenanceSummary(job) || job.error }}</p>
          <div class="tools">
            <button :disabled="copying" @click="copy(job.id)"><Icon name="Copy" />复制任务 ID</button>
            <button v-if="job.error" :disabled="copying" @click="copy(job.error)">复制错误</button>
            <span role="status">{{ copyMessage }}</span>
          </div>
        </td></tr>
      </tbody>
    </table>
    <p v-else-if="!loadError" role="status">{{ loading ? '正在加载任务…' : target ? '未找到该任务' : state ? '没有匹配的任务' : '暂无任务' }}</p>
    <dialog v-if="pending" ref="modal" aria-labelledby="job-title" aria-describedby="job-impact" @cancel.prevent="closePrompt"
      @keydown="($event.repeat && ['Enter', ' '].includes($event.key)) && $event.preventDefault()">
      <h2 id="job-title">{{ pending.title }}</h2>
      <p id="job-impact">{{ pending.impact }}</p><p>任务 ID：{{ pending.job.id }}</p>
      <div class="tools"><button autofocus @click="closePrompt">返回</button>
        <button class="danger" :disabled="!armed" @click="$event.detail <= 1 && confirm()">{{ pending.retry ? '确认重试' : '确认取消' }}</button>
      </div>
    </dialog>
  </div>
  <p v-else role="alert">无权管理任务，请检查管理员权限。</p>
</template>

<style scoped>
.job-path { display: flex; align-items: center; gap: 9px; font-size: 13px; font-weight: 500; }
.job-path span { color: var(--sub); }
.job-path svg { width: 14px; color: var(--faint); }
.jobs { --danger: #ba3439; line-height: 1.55; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
:global(html[data-theme='dark'] .jobs) { --danger: #ff918b; color-scheme: dark; }
header, .tools { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
header { justify-content: space-between; margin-bottom: 24px; }
h1 { font-size: 30px; letter-spacing: -.6px; margin: 0; }
h2 { margin: 0; font-size: 20px; }
small, th { font-size: 13px; color: var(--sub); font-weight: 400; }
button, select, a { font: inherit; border: none; border-radius: 10px; padding: 0 12px; min-height: 36px; max-width: 100%; background: var(--soft); color: var(--active-text); cursor: pointer; scroll-margin-block: 100px 120px; }
button, a { display: inline-flex; align-items: center; justify-content: center; gap: 6px; text-decoration: none; transition: background var(--duration); }
button svg { width: 16px; height: 16px; }
button:hover, a:hover { background: var(--active); }
select { color: var(--ink); }
button.primary { background: var(--accent); color: white; font-weight: 500; }
:disabled { cursor: default; opacity: .52; }
table { width: 100%; table-layout: fixed; border-collapse: collapse; text-align: left; }
th { padding: 8px; }
th:nth-child(2) { width: 15%; }
th:last-child { width: 154px; }
tbody { border-top: 1px solid var(--line); }
td { padding: 16px 8px; user-select: text; }
td small { display: block; margin-top: 4px; }
.tag, b { font-size: 12px; font-weight: 500; border-radius: 8px; background: var(--soft); padding: 4px 8px; color: var(--sub); }
.RUNNING { color: var(--active-text); background: var(--active); }
.SUCCESS { color: #16804c; }
:global(html[data-theme='dark'] .jobs .SUCCESS) { color: #6bdfa6; }
.FAILED, .DEAD, .danger { color: var(--danger); }
.details { background: var(--soft); }
.details td { padding: 16px; }
.details p { margin: 0; white-space: pre-wrap; }
.details .tools { margin-top: 10px; }
.details button { background: var(--card); }
td .phone { display: none; }
dialog { width: min(460px, 100% - 24px); max-width: none; max-height: calc(100dvh - 36px - env(safe-area-inset-bottom)); padding: 20px; border-radius: 18px; border: 1px solid var(--line); color: var(--ink); background: var(--card); box-shadow: var(--shadow); overscroll-behavior: contain; }
dialog .tools { justify-content: flex-end; }
dialog::backdrop { background: #12162166; }
:global(html:has(.jobs dialog[open])) { overflow: hidden; }
@media (max-width: 740px) {
  header { margin-bottom: 16px; }
  header > div:first-child { display: flex; align-items: center; justify-content: space-between; width: 100%; }
  button, select, a { min-height: 44px; min-width: 44px; padding: 0 9px; }
  select { font-size: 16px; }
  table, tbody, td, .details, td .phone { display: block; }
  thead, td .desktop { display: none; }
  tr:first-child { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 6px; padding: 14px 0; align-items: center; }
  td { padding: 0; }
  td:nth-child(2) { text-align: right; }
  td .tools { justify-content: flex-end; }
  td:nth-child(3) { color: var(--sub); font-size: 13px; }
  .details td { padding: 12px; }
  .details .phone { margin-bottom: 8px; }
}
</style>
