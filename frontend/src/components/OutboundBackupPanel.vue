<script lang="ts">
import { shallowReactive } from 'vue'
import { isAxiosError } from 'axios'
import { errorMessage } from '@/api/http'

export function formatTime(iso: string | null) {
  if (!iso) return '—'
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? iso : date.toLocaleString()
}

// 设备、运行与管理列表共用同一刷新规则。切换目标或完成写入时废弃旧请求。
export function useBackupList<T>(fetchRows: () => Promise<T[]>, active: () => boolean, deny: () => void) {
  let request = 0
  const list = shallowReactive({ rows: [] as T[], loaded: false, loading: false, error: '', load, reset })
  function reset() {
    request++
    list.rows = []
    list.loading = list.loaded = false
    list.error = ''
  }
  async function load(replace = false) {
    if (!active() || (list.loading && !replace)) return
    const id = ++request
    const current = () => active() && id === request
    list.loading = true
    try {
      const rows = await fetchRows()
      if (!current()) return
      list.rows = rows
      list.loaded = true
      list.error = ''
    } catch (e) {
      if (!current()) return
      if (isAxiosError(e) && e.response?.status === 403) deny()
      else list.error = (list.loaded ? '刷新失败，数据可能已过期。' : '加载失败，请刷新重试。') + errorMessage(e, '')
    } finally {
      if (current()) list.loading = false
    }
  }
  return list
}
</script>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as api from '@/api/backup'
import { useSessionStore } from '@/stores/session'
import Icon from '@/ui/Icon.vue'
import { sizeText } from '@/utils/format'

const emit = defineEmits<{ denied: [] }>()
const session = useSessionStore()
const generation = session.generation
let disposed = false
let timer: number | undefined
const active = () => !disposed && session.isAdmin && generation === session.generation
const statuses = { RUNNING: '进行中', SUCCESS: '成功', FAILED: '执行失败', CORRUPTED: '发现损坏' }
const targets = useBackupList(api.listOutboundTargets, active, deny)
const scrub = useBackupList(api.listScrubRuns, active, deny)
const historyId = ref('')
const history = useBackupList(() => api.listOutboundRuns(historyId.value), () => active() && !!historyId.value, deny)
const targetBusy = ref(false)
const scrubBusy = ref(false)
const notice = ref('')
const scrubNotice = ref('')
const dialog = ref<HTMLDialogElement>()
const newButton = ref<HTMLButtonElement>()
const mode = ref<'new' | 'edit' | 'delete'>()
const problem = ref('')
const defaults = { name: '', path: '', retentionCount: 7, intervalHours: 24, enabled: true }
const form = ref({ ...defaults })
let editingId = ''
let opener: HTMLElement | null = null
const scrubbing = computed(() => scrub.rows.some(r => r.status === 'RUNNING'))

// 入队回执没有运行 ID。只短暂追踪列表是否出现新记录，不将它判作该任务的结果。
// 如果队列长时间没有变化，一分钟后恢复手动刷新，避免无界轮询或永久禁用。
const waiting = ref(new Map<string, { previous?: string; until: number }>())
function follow(key: string, previous?: string) {
  waiting.value.set(key, { previous, until: Date.now() + 60_000 })
}
function observed(key: string, latest?: string) {
  const pending = waiting.value.get(key)
  if (pending && latest && latest !== pending.previous) waiting.value.delete(key)
}
watch(() => scrub.rows, rows => {
  observed('scrub', rows[0]?.id)
  if (!waiting.value.has('scrub') && !scrubbing.value) scrubNotice.value = ''
})

// 目标摘要和历史首条都取最近开始的运行。按目标暂存先到的历史，避免切换历史或迟到的
// 目标列表让已知运行消失。同一运行的终态优先，目标列表追平后即移除暂存。
const historyAhead = ref(new Map<string, api.OutboundRunDto>())
function isNewerRun(run: api.OutboundRunDto, last: api.OutboundRunDto | null) {
  if (!last) return true
  if (run.id === last.id) return run.status !== 'RUNNING' && last.status === 'RUNNING'
  return Date.parse(run.startedAt) >= Date.parse(last.startedAt)
}
const displayedTargets = computed(() => targets.rows.map(target => {
  const lastRun = historyAhead.value.get(target.id)
  return lastRun ? { ...target, lastRun } : target
}))
const activeHistoryRun = computed(() => history.rows.find(r => r.targetId === historyId.value && r.status === 'RUNNING'))
function isTargetPending(target: api.OutboundTargetDto) {
  return waiting.value.has(target.id) || target.lastRun?.status === 'RUNNING' || activeHistoryRun.value?.targetId === target.id
}
watch(() => history.rows, rows => {
  const run = rows[0]
  if (!run || run.targetId !== historyId.value) return
  const target = displayedTargets.value.find(t => t.id === run.targetId)
  if (!target) return
  if (historyAhead.value.get(target.id)?.id === run.id && target.lastRun?.status === run.status) {
    historyAhead.value.set(target.id, run) // 同一次运行的进度更新，不再额外拉取目标
    return
  }
  if (!isNewerRun(run, target.lastRun)) return
  historyAhead.value.set(target.id, run)
  observed(target.id, run.id)
  void targets.load()
})
watch(() => targets.rows, (rows, old) => {
  for (const [id, run] of historyAhead.value) {
    const target = rows.find(t => t.id === id)
    if (!target || !isNewerRun(run, target.lastRun)) historyAhead.value.delete(id)
  }
  for (const target of rows) {
    if (historyAhead.value.has(target.id)) continue
    const current = target.lastRun
    observed(target.id, current?.id)
    if (historyId.value !== target.id) continue
    const previous = old.find(t => t.id === target.id)?.lastRun
    if (previous?.id !== current?.id || previous?.status !== current?.status) void history.load(true)
    else if (current?.status === 'RUNNING') void history.load()
  }
  if (historyId.value && !rows.some(t => t.id === historyId.value)) toggleHistory(historyId.value)
})

function stop() {
  disposed = true
  window.clearInterval(timer)
  closeDialog()
}
function deny() {
  stop()
  emit('denied')
}
function toggleHistory(id: string) {
  history.reset()
  historyId.value = id === historyId.value ? '' : id
  if (historyId.value) void history.load()
}

async function openDialog(next: NonNullable<typeof mode.value>, target?: api.OutboundTargetDto) {
  if (!active() || targetBusy.value || mode.value) return
  opener = document.activeElement instanceof HTMLElement ? document.activeElement : null
  mode.value = next
  editingId = target?.id ?? ''
  form.value = target ? {
    name: target.name, path: target.path, retentionCount: target.retentionCount,
    intervalHours: target.intervalHours, enabled: target.enabled,
  } : { ...defaults }
  await nextTick()
  if (active()) dialog.value?.showModal()
}
function closeDialog() {
  dialog.value?.close()
  mode.value = undefined
  problem.value = ''
}

async function submitTarget(run?: api.OutboundTargetDto) {
  if (!active() || targetBusy.value || (!run && !mode.value)) return
  if (run && isTargetPending(run)) return
  const action = run ? 'run' : mode.value
  const id = run?.id ?? editingId
  const input = { ...form.value, name: form.value.name.trim(), kind: 'LOCAL_DIR' as const }
  if ((action === 'edit' || action === 'new') && (!input.name || !input.path.trim())) {
    problem.value = '请输入目标名称和路径'
    return
  }
  targetBusy.value = true
  notice.value = problem.value = ''
  try {
    if (action === 'run') await api.triggerOutboundRun(id)
    else if (action === 'delete') await api.deleteOutboundTarget(id)
    else if (action === 'edit') await api.updateOutboundTarget(id, input)
    else await api.createOutboundTarget(input)
    if (!active()) return
    if (action === 'delete') {
      waiting.value.delete(id)
      if (historyId.value === id) toggleHistory(id)
      targets.rows = targets.rows.filter(t => t.id !== id)
    }
    closeDialog()
    if (run) {
      follow(id, run.lastRun?.id)
      notice.value = `「${run.name}」出站备份任务已入队，请查看运行历史确认结果。`
    } else notice.value = action === 'delete' ? '已删除备份目标' : action === 'edit' ? '已更新备份目标' : '已创建备份目标'
    await targets.load(true)
  } catch (e) {
    if (!active()) return
    if (isAxiosError(e) && e.response?.status === 403) deny()
    else if (run) notice.value = errorMessage(e, '触发出站备份失败')
    else problem.value = errorMessage(e, '操作失败，请重试')
  } finally {
    if (active()) {
      targetBusy.value = false
      if (!run && !mode.value) {
        await nextTick()
        if (active() && document.activeElement === document.body) {
          const restore = opener?.isConnected ? opener : newButton.value
          restore?.focus({ preventScroll: true })
        }
      }
    }
  }
}

const scrubBlocked = computed(() => !scrub.loaded || scrub.loading || scrubBusy.value || scrubbing.value || waiting.value.has('scrub'))

async function runScrub() {
  if (!active() || scrubBlocked.value) return
  scrubBusy.value = true
  scrubNotice.value = ''
  try {
    await api.triggerScrubRun()
    if (!active()) return
    follow('scrub', scrub.rows[0]?.id)
    scrubNotice.value = '完整性巡检任务已入队，请刷新记录确认结果。'
    await scrub.load(true)
  } catch (e) {
    if (!active()) return
    if (isAxiosError(e) && e.response?.status === 403) deny()
    else if (isAxiosError(e) && e.response?.status === 409) {
      follow('scrub', scrub.rows[0]?.id)
      scrubNotice.value = '已有完整性巡检任务正在排队或执行中'
      await scrub.load(true)
    } else scrubNotice.value = errorMessage(e, '触发完整性巡检失败')
  } finally {
    if (active()) scrubBusy.value = false
  }
}

onMounted(() => {
  void targets.load()
  void scrub.load()
  timer = window.setInterval(() => {
    if (!active()) return
    for (const [key, job] of waiting.value) {
      if (job.until > Date.now()) continue
      waiting.value.delete(key)
      if (key === 'scrub') scrubNotice.value = '暂未发现新的巡检记录，请手动刷新确认结果。'
    }
    if (!targetBusy.value && displayedTargets.value.some(isTargetPending)) void targets.load()
    if (activeHistoryRun.value && !targets.rows.some(t => t.id === historyId.value && t.lastRun?.status === 'RUNNING')) {
      void history.load()
    }
    if (!scrubBusy.value && (scrubbing.value || waiting.value.has('scrub'))) void scrub.load()
  }, 5000)
})
onBeforeUnmount(stop)
</script>

<template>
  <div class="outbound-backup">
    <section aria-labelledby="target-heading">
      <div class="bar">
        <h2 id="target-heading">NAS 出站备份</h2>
        <div class="line">
          <button aria-label="刷新备份目标" :disabled="targets.loading || targetBusy" @click="targets.load()"><Icon name="RotateCcw" /></button>
          <button ref="newButton" class="primary" :disabled="targetBusy" @click="openDialog('new')"><Icon name="Plus" />新建目标</button>
        </div>
      </div>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="targets.error" class="issue" role="alert">{{ targets.error }}</p>
      <p v-if="!targets.rows.length && !targets.error" class="group empty">{{ targets.loading ? '正在加载备份目标…' : '暂无出站备份目标' }}</p>
      <div v-else-if="targets.rows.length" class="group">
        <article v-for="target in displayedTargets" :key="target.id">
          <div class="bar">
            <div class="line"><Icon name="HardDrive" /><h3>{{ target.name }}</h3><span class="badge">{{ target.enabled ? '启用' : '停用' }}</span></div>
            <div class="line actions">
              <button :disabled="targetBusy || isTargetPending(target)" @click="submitTarget(target)">立即备份</button>
              <button :aria-expanded="historyId === target.id" @click="toggleHistory(target.id)">运行历史</button>
              <button :disabled="targetBusy" @click="openDialog('edit', target)">编辑</button>
              <button class="danger" :disabled="targetBusy" @click="openDialog('delete', target)">删除</button>
            </div>
          </div>
          <p>{{ target.path }}</p>
          <p class="meta">每 {{ target.intervalHours }} 小时 · 保留 {{ target.retentionCount }} 份 <span v-if="target.lastRunAt"> · 上次成功 {{ formatTime(target.lastRunAt) }}</span></p>
          <template v-if="target.lastRun">
            <p class="line">最近运行 <span class="badge" :data-status="target.lastRun.status">{{ statuses[target.lastRun.status] }}</span>
              {{ formatTime(target.lastRun.startedAt) }} · 复制 {{ target.lastRun.blobsCopied }} 块，跳过 {{ target.lastRun.blobsSkipped }} 块</p>
            <p v-if="target.lastRun.error" class="issue">{{ target.lastRun.error }}</p>
          </template>
          <div v-if="historyId === target.id" class="history">
            <div class="bar"><h3>运行历史 · {{ target.name }}</h3><button aria-label="刷新运行历史" :disabled="history.loading" @click="history.load()">刷新</button></div>
            <p v-if="history.error" class="issue" role="alert">{{ history.error }}</p>
            <p v-if="!history.rows.length && !history.error" class="meta">{{ history.loading ? '正在加载运行历史…' : '暂无出站备份运行记录' }}</p>
            <ol class="timeline" aria-label="出站备份历史">
              <li v-for="run in history.rows" :key="run.id" :data-status="run.status">
                <div class="line">
                  <span class="badge">{{ statuses[run.status] }}</span>
                  {{ run.triggerMode === 'MANUAL' ? '手动' : '定时' }} · {{ formatTime(run.startedAt) }}
                  <span v-if="run.finishedAt">结束 {{ formatTime(run.finishedAt) }}</span>
                </div>
                <p>快照 ID：{{ run.snapshotId ?? '—' }}</p>
                <div class="counts">
                  <span>数据库 {{ sizeText(run.dbBytes) }}</span><span>共 {{ run.blobsTotal }} 块</span>
                  <span>复制 {{ run.blobsCopied }} 块（{{ sizeText(run.bytesCopied) }}）</span>
                  <span>跳过 {{ run.blobsSkipped }} 块</span><span>清理 {{ run.prunedSnapshots }} 份快照</span>
                </div>
                <p v-if="run.error" class="issue">{{ run.error }}</p>
              </li>
            </ol>
          </div>
        </article>
      </div>
    </section>
    <section aria-labelledby="scrub-heading">
      <div class="bar">
        <h2 id="scrub-heading">数据完整性巡检</h2>
        <div class="line">
          <button aria-label="刷新巡检记录" :disabled="scrub.loading || scrubBusy" @click="scrub.load()"><Icon name="RotateCcw" /></button>
          <button class="primary" :disabled="scrubBlocked" @click="runScrub"><Icon name="ShieldCheck" />立即巡检</button>
        </div>
      </div>
      <p v-if="scrubNotice" role="status">{{ scrubNotice }}</p>
      <p v-if="scrub.error" class="issue" role="alert">{{ scrub.error }}</p>
      <p v-if="!scrub.rows.length && !scrub.error" class="group empty">{{ scrub.loading ? '正在加载巡检记录…' : '暂无巡检记录' }}</p>
      <ol v-else-if="scrub.rows.length" class="group timeline" aria-label="巡检记录">
        <li v-for="run in scrub.rows" :key="run.id" :data-status="run.status">
          <div class="line">
            <span class="badge">{{ statuses[run.status] }}</span>
            <span>开始 {{ formatTime(run.startedAt) }}</span>
            <span v-if="run.finishedAt">结束 {{ formatTime(run.finishedAt) }}</span>
          </div>
          <div class="counts"><span>已检 {{ run.blobsChecked }} 块</span><span>缺失 {{ run.blobsMissing }} 块</span><span>损坏 {{ run.blobsCorrupted }} 块</span></div>
          <p v-if="run.error" class="issue">{{ run.error }}</p>
          <details v-if="Object.keys(run.detail).length"><summary>查看详情</summary><pre>{{ JSON.stringify(run.detail, null, 2) }}</pre></details>
        </li>
      </ol>
    </section>
    <dialog v-if="mode" ref="dialog" aria-labelledby="target-title" @cancel.prevent="!targetBusy && closeDialog()">
      <h2 id="target-title">{{ mode === 'new' ? '新建备份目标' : mode === 'edit' ? '编辑备份目标' : '删除备份目标' }}</h2>
      <p v-if="mode === 'delete'">确定删除备份目标「{{ form.name }}」吗？仅删除配置，目标目录中已有的备份文件会保留。</p>
      <form v-else id="target-form" @submit.prevent="submitTarget()">
        <label>名称<input v-model="form.name" required autofocus :disabled="targetBusy"></label>
        <label>路径<input v-model="form.path" required placeholder="服务器上的绝对路径" :disabled="targetBusy"></label>
        <label>保留份数<input v-model.number="form.retentionCount" type="number" min="1" max="2147483647" required :disabled="targetBusy"></label>
        <label>备份间隔（小时）<input v-model.number="form.intervalHours" type="number" min="1" max="2147483647" required :disabled="targetBusy"></label>
        <label class="line"><input v-model="form.enabled" type="checkbox" :disabled="targetBusy">启用</label>
      </form>
      <p v-if="problem" class="issue" role="alert">{{ problem }}</p>
      <footer>
        <button :autofocus="mode === 'delete'" :disabled="targetBusy" @click="closeDialog">取消</button>
        <button v-if="mode === 'delete'" class="danger" :disabled="targetBusy" @click="submitTarget()">删除</button>
        <button v-else class="primary" form="target-form" type="submit" :disabled="targetBusy">保存</button>
      </footer>
    </dialog>
  </div>
</template>

<style scoped>
.history { border-top: 1px solid var(--line); padding-top: 14px; margin-top: 15px; }
@media (max-width: 740px) {
  .backup .actions { order: 2; gap: 4px; }
  .backup .actions button { padding-inline: 7px; }
}
</style>
