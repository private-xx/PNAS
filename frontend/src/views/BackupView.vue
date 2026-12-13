<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { isAxiosError } from 'axios'
import * as api from '@/api/backup'
import { errorMessage } from '@/api/http'
import OutboundBackupPanel, { formatTime, useBackupList } from '@/components/OutboundBackupPanel.vue'
import { useSessionStore } from '@/stores/session'
import Icon from '@/ui/Icon.vue'

const platforms = { MAC: 'macOS', WINDOWS: 'Windows', OTHER: '其他' }
const modes = { MANUAL: '手动', SCHEDULED: '定时', REALTIME: '实时' }
const statuses = { RUNNING: '进行中', SUCCESS: '成功', PARTIAL: '部分成功', FAILED: '失败' }
function formatBytes(bytes: number) {
  if (!bytes) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB']
  const index = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1)
  const value = bytes / 1024 ** index
  return `${value.toFixed(!index || value >= 100 ? 0 : value >= 10 ? 1 : 2)} ${units[index]}`
}

const session = useSessionStore()
const generation = session.generation
let disposed = false
let timer: number | undefined
const denied = ref(false)
const adminDenied = ref(false)
const active = () => !disposed && generation === session.generation && !denied.value
const devices = useBackupList(api.listDevices, active, deny)
const runs = useBackupList(() => api.listRuns(50), active, deny)
const timeline = computed(() => [...runs.rows].sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt)))
const names = computed(() => new Map(devices.rows.map(d => [d.id, d.name])))
const latest = computed(() => {
  const labels = new Map<string, string>()
  for (const run of timeline.value) {
    if (!labels.has(run.deviceId)) labels.set(run.deviceId, statuses[run.status])
  }
  return labels
})

const dialog = ref<HTMLDialogElement>()
const newButton = ref<HTMLButtonElement>()
const mode = ref<'create' | 'token' | 'revoke'>()
const name = ref('')
const platform = ref<api.DevicePlatform>('MAC')
const selected = ref<api.DeviceDto>()
const saving = ref(false)
const problem = ref('')
const token = ref('')
const tokenText = ref<HTMLElement>()
const copying = ref(false)
let operation = 0

function closeDialog() {
  operation++
  token.value = ''
  copying.value = false
  problem.value = ''
  dialog.value?.close()
  mode.value = undefined
  selected.value = undefined
}

function deny() {
  denied.value = true
  window.clearInterval(timer)
  devices.reset()
  runs.reset()
  closeDialog()
  saving.value = false
}

function start() {
  denied.value = false
  if (!active()) return
  void devices.load()
  void runs.load()
  // 也要发现从设备端新发起的运行。慢请求不叠加；写入后的刷新优先。
  timer = window.setInterval(() => {
    if (!saving.value) void devices.load()
    void runs.load()
  }, 5000)
}

async function openDialog(next: NonNullable<typeof mode.value>, device?: api.DeviceDto) {
  if (!active() || mode.value || saving.value) return
  name.value = ''
  platform.value = 'MAC'
  selected.value = device
  mode.value = next
  await nextTick()
  if (active() && mode.value === next) dialog.value?.showModal()
}

async function submit() {
  if (!active() || saving.value || !mode.value || mode.value === 'token') return
  const device = selected.value
  if (!device && !name.value.trim()) {
    problem.value = '请输入设备名称'
    return
  }
  const id = ++operation
  const current = () => active() && operation === id
  saving.value = true
  problem.value = ''
  try {
    const created = device ? await api.revokeDevice(device.id) : await api.createDevice(name.value.trim(), platform.value)
    if (!current()) return
    dialog.value?.close()
    mode.value = undefined
    selected.value = undefined
    if (device) devices.rows = devices.rows.map(d => d.id === device.id ? { ...d, revoked: true } : d)
    await devices.load(true)
    // 刷新即使失败也会返回。离页、失权、退出换号后不能再弹出旧回执。
    if (!current()) return
    saving.value = false
    await nextTick()
    if (!current()) return
    if (document.activeElement === document.body) newButton.value?.focus({ preventScroll: true })
    if (created) {
      token.value = created.token
      await openDialog('token')
    }
  } catch (e) {
    if (!current()) return
    if (isAxiosError(e) && e.response?.status === 403) deny()
    else problem.value = errorMessage(e, device ? '吊销设备失败' : '新建设备失败')
  } finally {
    if (current()) saving.value = false
  }
}

async function copyToken() {
  if (!active() || !token.value || copying.value) return
  const id = operation
  copying.value = true
  let copied = false
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(token.value)
      copied = true
    }
  } catch { /* 不安全上下文或未获权限，降级为选择可见文本 */ }
  if (!active() || id !== operation) return
  if (!copied && tokenText.value) {
    try {
      window.getSelection()?.selectAllChildren(tokenText.value)
      copied = document.execCommand('copy')
    } catch { /* 保留选区供手动复制，不生成含令牌的隐藏节点 */ }
  }
  if (!active() || id !== operation) return
  copying.value = false
  problem.value = copied ? '令牌已复制到剪贴板' : '复制失败，请手动选中令牌复制'
}

onMounted(start)
onBeforeUnmount(() => {
  disposed = true
  window.clearInterval(timer)
  closeDialog()
})
</script>

<template>
  <div class="backup">
    <header class="bar">
      <h1>备份</h1>
      <button v-if="!denied" ref="newButton" class="primary" :disabled="saving" @click="openDialog('create')"><Icon name="Plus" />新建设备</button>
    </header>
    <div v-if="denied" class="group bar" role="alert">无权查看备份，请检查账户权限。<button @click="start">重试</button></div>
    <template v-else>
      <section aria-labelledby="devices-heading">
        <div class="bar">
          <h2 id="devices-heading">备份设备</h2>
          <button aria-label="刷新设备" :disabled="devices.loading || saving" @click="devices.load()"><Icon name="RotateCcw" />刷新</button>
        </div>
        <p v-if="devices.error" class="issue" role="alert">{{ devices.error }}</p>
        <p v-if="!devices.rows.length && !devices.error" class="group empty">{{ devices.loading ? '正在加载设备…' : '暂无备份设备' }}</p>
        <div v-else-if="devices.rows.length" class="group">
          <article v-for="device in devices.rows" :key="device.id" class="device">
            <span class="symbol"><Icon :name="device.platform === 'MAC' ? 'Laptop' : 'Monitor'" /></span>
            <div>
              <div class="line"><h3>{{ device.name }}</h3><span class="badge" :data-status="device.revoked ? 'REVOKED' : ''">{{ device.revoked ? '已吊销' : '正常' }}</span></div>
              <p class="meta">{{ platforms[device.platform] }} · 创建于 {{ formatTime(device.createdAt) }}</p>
            </div>
            <div class="seen">
              <span v-if="latest.has(device.id)">最近运行 · {{ latest.get(device.id) }}{{ runs.error ? '（可能已过期）' : '' }}</span>
              <p class="meta">最近活跃 {{ formatTime(device.lastSeenAt) }}</p>
            </div>
            <button v-if="!device.revoked" class="danger" :aria-label="`吊销设备 ${device.name}`" :disabled="saving" @click="openDialog('revoke', device)">吊销</button>
          </article>
        </div>
      </section>
      <section aria-labelledby="runs-heading">
        <div class="bar">
          <div class="line"><h2 id="runs-heading">运行记录</h2><span class="meta">每 5 秒自动刷新</span></div>
          <button aria-label="刷新运行记录" :disabled="runs.loading" @click="runs.load()"><Icon name="RotateCcw" />刷新</button>
        </div>
        <p v-if="runs.error" class="issue" role="alert">{{ runs.error }}</p>
        <p v-if="!timeline.length && !runs.error" class="group empty">{{ runs.loading ? '正在加载运行记录…' : '暂无运行记录' }}</p>
        <ol v-else-if="timeline.length" class="group timeline" aria-label="运行时间线">
          <li v-for="run in timeline" :key="run.id" :data-status="run.status">
            <div class="bar"><div class="line"><h3>{{ names.get(run.deviceId) ?? run.deviceId.slice(0, 8) }}</h3><span class="meta">{{ modes[run.mode] }}</span></div>
              <span class="badge">{{ statuses[run.status] }}</span>
            </div>
            <p class="meta">开始 {{ formatTime(run.startedAt) }} <span v-if="run.finishedAt"> · 结束 {{ formatTime(run.finishedAt) }}</span></p>
            <div class="counts">
              <span>已见 {{ run.filesSeen }}</span><span>已传 {{ run.filesUploaded }}</span><span>跳过 {{ run.filesSkipped }}</span>
              <span :class="{ danger: run.filesFailed }">失败 {{ run.filesFailed }}</span><span>上传 {{ formatBytes(run.bytesUploaded) }}</span>
            </div>
            <details v-if="run.error"><summary>错误详情</summary><p class="issue">{{ run.error }}</p></details>
          </li>
        </ol>
      </section>
      <template v-if="session.isAdmin">
        <div v-if="adminDenied" class="group bar" role="alert">无权管理出站备份与巡检。<button @click="adminDenied = false">重试</button></div>
        <OutboundBackupPanel v-else @denied="adminDenied = true" />
      </template>
    </template>

    <dialog v-if="mode" ref="dialog" :class="{ 'backup-token-dialog': mode === 'token' }" aria-labelledby="device-title" @cancel.prevent="!saving && closeDialog()">
      <h2 id="device-title">{{ mode === 'create' ? '新建设备' : mode === 'token' ? '设备创建成功' : '吊销设备' }}</h2>
      <form v-if="mode === 'create'" id="new-device" @submit.prevent="submit">
        <label>名称<input v-model="name" required autofocus maxlength="64" placeholder="例如 MacBook Pro" :disabled="saving"></label>
        <label>平台<select v-model="platform" :disabled="saving"><option v-for="(label, key) in platforms" :key="key" :value="key">{{ label }}</option></select></label>
      </form>
      <template v-else-if="mode === 'token'">
        <p>令牌仅显示这一次。请立即复制并妥善保存，关闭后无法再次查看。</p>
        <pre ref="tokenText">{{ token }}</pre>
      </template>
      <p v-else>确定吊销设备「{{ selected?.name }}」吗？吊销后该设备将无法再执行备份。</p>
      <p v-if="problem" role="status">{{ problem }}</p>
      <footer v-if="mode === 'token'">
        <button autofocus :disabled="copying" @click="copyToken"><Icon name="Copy" />复制令牌</button>
        <button class="primary" @click="closeDialog">我已保存令牌</button>
      </footer>
      <footer v-else>
        <button :autofocus="mode === 'revoke'" :disabled="saving" @click="closeDialog">取消</button>
        <button v-if="mode === 'create'" form="new-device" type="submit" class="primary" :disabled="saving">创建</button>
        <button v-else class="danger" :disabled="saving" @click="submit">吊销</button>
      </footer>
    </dialog>
  </div>
</template>

<style>
/* 仅在此页共享设备、出站和巡检分组样式。 */
.backup { --danger: #bc3135; --warning: #985500; --success: #167342; line-height: 1.55; overflow-wrap: anywhere; }
html[data-theme='dark'] .backup { --danger: #ff918b; --warning: #ffbf62; --success: #65d997; }
.backup h1, .backup h2, .backup h3, .backup ol, .backup p { margin: 0; }
.backup h1 { font-size: 30px; letter-spacing: -.6px; }
.backup h2 { font-size: 20px; }
.backup h3 { font-size: 15px; font-weight: 600; }
.backup section, .backup > .group { margin-top: 28px; }
.backup .line, .backup .bar, .backup .counts, .backup footer { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.backup .bar { justify-content: space-between; }
.backup .counts { gap: 5px 20px; margin-top: 10px; color: var(--deep); font-variant-numeric: tabular-nums; }
.backup .meta { color: var(--sub); font-size: 13px; }
.backup p { margin-top: 6px; }
.backup .group { padding: 0 20px; border-radius: 16px; border: 1px solid var(--line); background: var(--card); box-shadow: var(--shadow); }
.backup section > .group { margin-top: 13px; }
.backup .group.bar, .backup .empty { padding-block: 18px; color: var(--sub); }
.backup article { padding: 18px 0; }
.backup article + article, .backup li + li { border-top: 1px solid var(--line); }
.backup .device { display: grid; align-items: center; gap: 14px; grid-template-columns: auto minmax(0, 1.2fr) minmax(0, 1fr) 54px; }
.backup .symbol { width: 44px; height: 44px; display: grid; place-items: center; border-radius: 13px; color: var(--active-text); background: var(--active); }
.backup .symbol svg { width: 24px; height: 24px; }
.backup .timeline { list-style: none; padding-left: 42px; }
.backup li { position: relative; padding: 18px 0; }
.backup li::before { content: ''; position: absolute; width: 2px; left: -22px; top: 0; bottom: -1px; background: var(--divider); }
.backup li:first-child::before { top: 30px; }
.backup li:last-child::before { bottom: calc(100% - 31px); }
.backup li::after { content: ''; position: absolute; width: 10px; height: 10px; top: 25px; left: -26px; border-radius: 50%; background: var(--tone, var(--accent)); box-shadow: 0 0 0 4px var(--card); }
.backup [data-status='SUCCESS'] { --tone: var(--success); }
.backup [data-status='RUNNING'] { --tone: var(--active-text); }
.backup [data-status='PARTIAL'] { --tone: var(--warning); }
.backup [data-status='FAILED'], .backup [data-status='CORRUPTED'], .backup [data-status='REVOKED'] { --tone: var(--danger); }
.backup .badge { font-size: 12px; font-weight: 500; border-radius: 20px; padding: 3px 9px; color: var(--tone, var(--sub)); background: color-mix(in srgb, currentColor 10%, transparent); }
.backup .issue, .backup .danger { color: var(--danger); }
.backup .issue { white-space: pre-wrap; }
.backup button, .backup input, .backup select, .backup summary {
  font: inherit; min-height: 36px; color: var(--active-text); cursor: pointer; border: none; border-radius: 10px;
}
.backup button { display: inline-flex; gap: 5px; align-items: center; justify-content: center; padding: 0 12px; background: var(--soft); transition: background var(--duration); }
.backup button svg { width: 17px; height: 17px; }
.backup button:hover, .backup button[aria-expanded='true'] { background: var(--active); }
.backup .primary { color: #fff; background: var(--accent); font-weight: 500; }
.backup .primary:hover { background: var(--el-color-primary-light-3); }
.backup button:disabled { cursor: default; opacity: .55; }
.backup summary { width: fit-content; align-content: center; font-size: 13px; }
.backup pre { margin: 10px 0; padding: 12px; white-space: pre-wrap; background: var(--soft); border-radius: 10px; font-size: 13px; }
.backup-token-dialog pre { user-select: all; }
html:has(.backup dialog[open]) { overflow: hidden; }
.backup dialog {
  width: min(460px, 100% - 24px); max-width: none; max-height: calc(100dvh - 32px - env(safe-area-inset-bottom));
  border: 0; border-radius: 18px; padding: 24px; color: var(--ink); background: var(--card); box-shadow: 0 16px 64px #0003; overscroll-behavior: contain;
}
.backup dialog::backdrop { background: #10162266; }
.backup label { display: block; margin-top: 12px; }
.backup input, .backup select { display: block; width: 100%; padding: 6px 10px; border: 1px solid var(--divider); margin-top: 5px; color: inherit; background: var(--bg); cursor: auto; }
.backup input[type='checkbox'] { width: 22px; height: 22px; min-height: 0; margin: 0; accent-color: var(--accent); cursor: pointer; }
.backup footer { margin-top: 22px; justify-content: flex-end; }
@media (max-width: 740px) {
  .backup section { margin-top: 22px; }
  .backup .group { padding-inline: 14px; }
  .backup .timeline { padding-left: 32px; }
  .backup li::before { left: -17px; }
  .backup li::after { left: -21px; }
  .backup .device { grid-template-columns: minmax(0, 1fr) auto; gap: 6px; }
  .backup .device button { grid-area: 1 / 2; }
  .backup .seen { grid-column: 1 / -1; }
  .backup .symbol { display: none; }
  .backup .counts { gap: 4px 14px; font-size: 13px; }
  .backup dialog { padding: 18px; }
  .backup input, .backup select { font-size: 16px; }
  .backup button, .backup summary, .backup select, .backup input, .backup input[type='checkbox'] { min-height: 44px; min-width: 44px; }
  .backup button { padding-inline: 10px; }
}
</style>
