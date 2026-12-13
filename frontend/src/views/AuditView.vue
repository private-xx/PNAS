<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { isAxiosError } from 'axios'
import { useSessionStore } from '@/stores/session'
import PageTools from '@/ui/PageTools.vue'
import Icon from '@/ui/Icon.vue'
import { listAuditEvents, type AuditEventDto } from '@/api/audit'
import { errorMessage } from '@/api/http'

const actionOptions = [
  'AUTH_LOGIN_SUCCESS', 'AUTH_LOGIN_FAILED', 'AUTH_LOGOUT',
  'SESSION_REVOKE', 'SESSION_REVOKE_OTHERS',
  'USER_CREATE', 'USER_UPDATE', 'USER_STATUS_UPDATE', 'ADMIN_SESSION_REVOKE',
  'GROUP_CREATE', 'GROUP_RENAME', 'GROUP_DELETE',
  'GROUP_MEMBER_ADD', 'GROUP_MEMBER_REMOVE', 'ACL_UPDATE',
  'NODE_CREATE_DIR', 'NODE_RENAME', 'NODE_MOVE', 'NODE_COPY', 'NODE_TRASH', 'NODE_RESTORE', 'NODE_PURGE',
  'VERSION_ROLLBACK', 'UPLOAD_COMPLETE', 'UPLOAD_EXPIRE',
  'DEVICE_CREATE', 'DEVICE_REVOKE', 'BACKUP_RUN_FINISH',
  'OUTBOUND_TARGET_CREATE', 'OUTBOUND_TARGET_UPDATE', 'OUTBOUND_TARGET_DELETE',
  'OUTBOUND_BACKUP_TRIGGER', 'OUTBOUND_BACKUP_FINISH', 'SCRUB_TRIGGER', 'SCRUB_FINISH',
  'JOB_RETRY', 'JOB_CANCEL',
  'STORAGE_POLICY', 'STORAGE_MAINTENANCE', 'TRASH_EXPIRE', 'STORAGE_GC', 'STORAGE_GC_BATCH',
  'LIBRARY_CREATE', 'LIBRARY_UPDATE', 'LIBRARY_DELETE',
  'LIBRARY_SCAN_TRIGGER', 'LIBRARY_SCAN_FINISH', 'LIBRARY_ITEM_UPDATE',
  'STREAM_TRANSCODE_TRIGGER', 'STREAM_TRANSCODE_FINISH',
  'WEBHOOK_SETTINGS_UPDATE', 'WEBHOOK_TEST',
]

const session = useSessionStore()
const generation = session.generation
const denied = ref(false)
let disposed = false
const active = () => !disposed && session.generation === generation && session.isAdmin && !denied.value
const events = ref<AuditEventDto[]>([])
const action = ref('')
const nextCursor = ref<string | null>(null)
const loading = ref(false)
const problem = ref('')
const expanded = ref('')
const copying = ref(false)
const copyMessage = ref('')
const json = (row: AuditEventDto) => JSON.stringify(row.detail, null, 2)
let request = 0
let failedCursor: string | undefined

function reset() {
  request++
  events.value = []
  nextCursor.value = null
  expanded.value = copyMessage.value = problem.value = ''
}
watch(active, allowed => { if (!allowed) reset() }, { flush: 'sync' })
onBeforeUnmount(() => { disposed = true; reset() })

async function loadPage(cursor?: string) {
  if (!active()) return
  const id = ++request
  loading.value = true
  try {
    const page = await listAuditEvents({ action: action.value || undefined, cursor })
    if (!active() || id !== request) return
    events.value = cursor ? [...events.value, ...page.items] : page.items
    nextCursor.value = page.nextCursor
    if (!cursor) expanded.value = ''
    problem.value = ''
  } catch (e) {
    if (!active()) return
    if (isAxiosError(e) && e.response?.status === 403) denied.value = true
    else if (id === request) {
      failedCursor = cursor
      problem.value = errorMessage(e, '加载审计日志失败')
    }
  } finally {
    if (active() && id === request) loading.value = false
  }
}
function filter() {
  reset()
  void loadPage()
}
onMounted(() => void loadPage())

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
  <div v-if="active()" class="audit">
    <PageTools><template #path><div class="audit-path"><span>管理</span><Icon name="ChevronRight" />审计</div></template></PageTools>
    <header>
      <h1>审计日志</h1>
      <div class="tools">
        <select v-model="action" aria-label="筛选动作" @change="filter">
          <option value="">全部动作</option>
          <option v-for="option in actionOptions" :key="option">{{ option }}</option>
        </select>
        <button :disabled="loading" @click="loadPage()"><Icon name="RotateCcw" />刷新</button>
      </div>
    </header>
    <p v-if="problem" role="alert">{{ problem }}。<template v-if="events.length">当前结果可能已过期。</template>
      <button :disabled="loading" @click="loadPage(failedCursor)">重试</button>
    </p>
    <table v-if="events.length" aria-label="审计日志">
      <thead><tr><th>时间</th><th>操作人</th><th>动作</th><th>资源</th><th>IP</th><th>详情</th></tr></thead>
      <tbody v-for="row in events" :key="row.id">
        <tr>
          <td>{{ new Date(row.at).toLocaleString() }}</td>
          <td>{{ row.actorUsername || row.actorId || '匿名' }}</td>
          <td><strong>{{ row.action }}</strong></td>
          <td class="desktop">{{ row.resourceType }}<template v-if="row.resourceId"> / {{ row.resourceId }}</template></td>
          <td class="desktop">{{ row.ip || '—' }}</td>
          <td><button :aria-expanded="expanded === row.id" :aria-label="expanded === row.id ? '收起审计详情' : '展开审计详情'"
            @click="expanded = expanded === row.id ? '' : row.id">{{ expanded === row.id ? '收起' : '展开' }}</button></td>
        </tr>
        <tr v-if="expanded === row.id" class="details"><td colspan="6">
          <div class="phone">资源：{{ row.resourceType }}<template v-if="row.resourceId"> / {{ row.resourceId }}</template><br>IP：{{ row.ip || '—' }}</div>
          <pre>{{ json(row) }}</pre>
          <div class="tools">
            <button :disabled="copying" @click="copy(json(row))"><Icon name="Copy" />复制详情</button>
            <button v-if="row.resourceId" :disabled="copying" @click="copy(row.resourceId)">复制资源 ID</button>
            <span role="status">{{ copyMessage }}</span>
          </div>
        </td></tr>
      </tbody>
    </table>
    <p v-else-if="!problem" role="status">{{ loading ? '正在加载审计日志…' : action ? '没有匹配的审计记录' : '暂无审计日志' }}</p>
    <button v-if="nextCursor && !problem" class="more" :disabled="loading" @click="loadPage(nextCursor)">加载更多</button>
  </div>
  <p v-else role="alert">无权查看审计日志，请检查管理员权限。</p>
</template>

<style scoped>
.audit-path { display: flex; align-items: center; gap: 9px; font-size: 13px; font-weight: 500; }
.audit-path span { color: var(--sub); }
.audit-path svg { width: 14px; color: var(--faint); }
.audit { --danger: #ba3439; line-height: 1.55; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
:global(html[data-theme='dark'] .audit) { --danger: #ff918b; color-scheme: dark; }
header, .tools { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
header { justify-content: space-between; margin-bottom: 24px; }
h1 { font-size: 30px; letter-spacing: -.6px; margin: 0; }
th { padding: 8px; font-size: 13px; color: var(--sub); font-weight: 400; }
button, select { font: inherit; border: none; border-radius: 10px; padding: 0 12px; min-height: 36px; max-width: 100%; background: var(--soft); color: var(--active-text); cursor: pointer; scroll-margin-block: 100px 120px; }
button { display: inline-flex; align-items: center; justify-content: center; gap: 6px; text-decoration: none; transition: background var(--duration); }
button svg { width: 16px; height: 16px; }
button:hover { background: var(--active); }
select { color: var(--ink); }
:disabled { cursor: default; opacity: .52; }
table { width: 100%; table-layout: fixed; border-collapse: collapse; text-align: left; }
th:last-child { width: 78px; }
th:nth-child(4) { width: 24%; }
tbody { border-top: 1px solid var(--line); }
td { padding: 16px 8px; user-select: text; }
td:first-child, td:nth-child(5) { font-size: 13px; color: var(--sub); }
strong { color: var(--active-text); font-size: 13px; font-weight: 500; }
header .tools { max-width: 100%; flex-wrap: nowrap; }
select { width: 250px; min-width: 0; }
header button { flex: none; }
[role=alert] { color: var(--danger); }
.details { background: var(--soft); }
.details td { padding: 16px; color: var(--deep); }
.details button { background: var(--card); }
pre { margin: 0 0 14px; font-size: 13px; white-space: pre-wrap; overflow-wrap: anywhere; }
.more { margin: 20px auto; display: flex; }
.phone { display: none; }
@media (max-width: 740px) {
  header { margin-bottom: 16px; }
  button, select { min-height: 44px; min-width: 44px; padding: 0 9px; }
  select { font-size: 16px; }
  table, tbody, td, .details, .phone { display: block; }
  thead, .desktop { display: none; }
  tr:first-child { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 4px 12px; padding: 14px 0; align-items: center; }
  td { padding: 0; grid-column: 1; }
  td:nth-child(3) { grid-row: 1; }
  td:last-child { grid-column: 2; grid-row: 1 / span 3; }
  .details td { padding: 12px; }
  .phone { margin-bottom: 12px; }
}
</style>
