<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { isAxiosError } from 'axios'
import { useRouter } from 'vue-router'
import { listMySessions, revokeMySession, revokeOtherSessions, type SessionDto } from '@/api/security'
import SecurityAdminPanel from '@/components/SecurityAdminPanel.vue'
import { useSessionStore } from '@/stores/session'
import Icon from '@/ui/Icon.vue'

const session = useSessionStore()
const router = useRouter()
const generation = session.generation
let disposed = false
const current = () => !disposed && session.generation === generation
const denied = ref(false)
const adminDenied = ref(false)
const canManage = () => current() && session.isAdmin && !denied.value && !adminDenied.value
const sessions = ref<SessionDto[]>([])
const groups = computed(() => [
  { title: '本机', local: true, rows: sessions.value.filter(s => s.current) },
  { title: '其他设备', local: false, rows: sessions.value.filter(s => !s.current) },
])
const loading = ref(false)
const acting = ref(false)
const busy = computed(() => loading.value || acting.value)
const problem = ref('')
const notice = ref('')
const formatTime = (iso: string | null) => iso ? new Date(iso).toLocaleString() : '—'

// 每步独立确认。不要让上一轮的 click、按键自动重复或延迟回调接受下一步。
const modal = ref<HTMLDialogElement>()
const pending = ref<{ message: string; title: string; action: string; admin: boolean; resolve: (ok: boolean) => void }>()
const armed = ref(false)
let armTimer: number | undefined
let focusFrame: number | undefined
let opener: HTMLElement | undefined
function ask(message: string, title: string, action: string, admin = true): Promise<boolean> {
  if (pending.value || !current() || denied.value || (admin && !canManage())) return Promise.resolve(false)
  // 相邻两步之间原按钮仍在忙碌状态，保留首步前的焦点。
  if (focusFrame !== undefined) cancelAnimationFrame(focusFrame)
  if (!opener && document.activeElement instanceof HTMLElement) opener = document.activeElement
  return new Promise<boolean>(resolve => {
    pending.value = { message, title, action, admin, resolve }
    const step = pending.value
    void nextTick(() => {
      if (step !== pending.value) return
      if (!modal.value || !current() || (admin && !canManage())) return finish(false)
      modal.value.showModal()
      armTimer = window.setTimeout(() => { if (pending.value === step) armed.value = true }, 450)
    })
  })
}
function finish(ok: boolean) {
  const step = pending.value
  if (!step || (ok && !armed.value)) return
  window.clearTimeout(armTimer)
  armed.value = false
  pending.value = undefined
  modal.value?.close()
  step.resolve(ok && current() && !denied.value && (!step.admin || canManage()))
  if (!current()) return
  const section = opener?.closest('section')
  focusFrame = requestAnimationFrame(() => {
    focusFrame = undefined
    const target = opener
    opener = undefined
    if (!current() || !target || document.activeElement !== document.body) return
    if (target.isConnected && !target.matches(':disabled')) target.focus({ preventScroll: true })
    else if (section?.isConnected) {
      section.tabIndex = -1
      section.focus({ preventScroll: true })
    }
  })
}
watch(canManage, allowed => { if (!allowed && pending.value?.admin) finish(false) }, { flush: 'sync' })

function failed(e: unknown, message: string) {
  if (!current()) return
  if (isAxiosError(e) && e.response?.status === 403) {
    denied.value = true
    sessions.value = []
    notice.value = ''
    problem.value = '无权查看登录会话，请检查账号权限。'
  } else problem.value = message
}
async function loadSessions() {
  if (!current() || loading.value) return
  loading.value = true
  problem.value = ''
  try {
    const rows = await listMySessions()
    if (!current()) return
    sessions.value = rows
    denied.value = false
  } catch (e) {
    failed(e, sessions.value.length ? '刷新失败，数据可能已过期，请刷新会话。' : '加载登录会话失败，请重试。')
  } finally {
    if (current()) loading.value = false
  }
}
async function revoke(row?: SessionDto) {
  if (busy.value || !current() || denied.value || problem.value) return
  acting.value = true
  notice.value = ''
  try {
    const confirmed = row
      ? await ask(row.current ? '吊销当前会话后，本机会立即退出登录。' : '吊销后，对应设备需要重新登录。', '吊销登录会话', '吊销', false)
      : await ask('其他设备需要重新登录，本机保持登录。', '注销其他设备', '注销', false)
    if (!confirmed || !current()) return
    if (row) {
      await revokeMySession(row.id)
      if (row.current) {
        // 吊销的是整次登录，离开安全页后仍应生效，但不能清理新登录。
        if (session.generation !== generation) return
        session.clear()
        await router.replace({ name: 'login' })
        return
      }
      if (!current()) return
      sessions.value = sessions.value.filter(s => s.id !== row.id)
      notice.value = '已吊销登录会话'
    } else {
      const { revoked } = await revokeOtherSessions()
      if (!current()) return
      sessions.value = sessions.value.filter(s => s.current)
      notice.value = `已吊销 ${revoked} 个其他登录会话`
    }
    await loadSessions()
  } catch (e) {
    failed(e, '注销失败，请刷新会话后核对。')
  } finally {
    if (current()) acting.value = false
  }
}
onMounted(loadSessions)
onBeforeUnmount(() => {
  disposed = true
  if (focusFrame !== undefined) cancelAnimationFrame(focusFrame)
  finish(false)
})
</script>

<template>
  <div class="security">
    <header class="bar">
      <h1>安全</h1>
      <button :disabled="busy" @click="loadSessions"><Icon name="RotateCcw" />{{ problem && !sessions.length ? '重试' : '刷新会话' }}</button>
    </header>
    <p v-if="problem" class="issue" role="alert">{{ problem }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <p v-if="loading && !sessions.length" role="status">正在加载登录会话…</p>
    <template v-if="!denied && (sessions.length || (!loading && !problem))">
      <section v-for="group in groups" :key="group.title" :aria-label="group.title">
        <div class="bar">
          <h2>{{ group.title }}</h2>
          <button v-if="!group.local" class="danger" :disabled="busy || !!problem || !group.rows.length" @click="revoke()">注销其他设备</button>
        </div>
        <div class="card">
          <p v-if="!group.rows.length" class="meta">{{ group.local ? '暂无本机会话' : '暂无其他设备' }}</p>
          <article v-for="row in group.rows" :key="row.id" class="device">
            <span class="symbol"><Icon :name="group.local ? 'Monitor' : 'Laptop'" /></span>
            <div>
              <h3>{{ row.userAgent || '未知设备' }}</h3>
              <p class="meta">来源 IP · {{ row.clientIp || '—' }}</p>
            </div>
            <div class="meta dates">
              <div>最近活跃 {{ formatTime(row.lastSeenAt) }}</div>
              <span>登录 {{ formatTime(row.createdAt) }}</span> <span>过期 {{ formatTime(row.expiresAt) }}</span>
            </div>
            <button class="danger" :disabled="busy || !!problem" @click="revoke(row)">吊销</button>
          </article>
        </div>
      </section>
    </template>
    <template v-if="session.isAdmin && !denied">
      <div v-if="adminDenied" class="card bar" role="alert">无权管理安全设置。<button @click="adminDenied = false">重试</button></div>
      <SecurityAdminPanel v-else :confirm="ask" @denied="adminDenied = true" />
    </template>
    <dialog v-if="pending" ref="modal" aria-labelledby="security-prompt" aria-describedby="security-impact"
      @cancel.prevent="finish(false)" @pointerdown="!armed && $event.preventDefault()"
      @keydown="($event.repeat && ['Enter', ' '].includes($event.key)) && $event.preventDefault()">
      <h2 id="security-prompt">{{ pending.title }}</h2>
      <p id="security-impact">{{ pending.message }}</p>
      <footer>
        <button autofocus @click="finish(false)">取消</button>
        <button class="danger" :disabled="!armed" @click="$event.detail <= 1 && finish(true)">{{ pending.action }}</button>
      </footer>
    </dialog>
  </div>
</template>

<style>
/* 仅安全设置页共用：原生表单与弹层也跟随系统主题。 */
.security { --danger: #ba3439; line-height: 1.55; overflow-wrap: anywhere; max-width: 1140px; }
html[data-theme='dark'] .security { --danger: #ff918b; color-scheme: dark; }
.security :is(h1,h2,h3,p) { margin: 0; }
.security h1 { font-size: 30px; letter-spacing: -.6px; }
.security h2 { font-size: 20px; }
.security h3 { font-size: 15px; font-weight: 600; }
.security section, .security > .card { margin-top: 28px; }
.security :is(.bar,.line,footer) { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.security .bar { justify-content: space-between; }
.security :is(.bar,.line) > * { min-width: 0; max-width: 100%; }
.security .card { margin-top: 12px; padding: 18px 20px; border-radius: 16px; border: 1px solid var(--line); background: var(--card); box-shadow: var(--shadow); }
.security article + article, .security .divide { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 16px; }
.security section, .security :is(input,select,button,a) { scroll-margin-block: calc(var(--top-height) + 12px + env(safe-area-inset-top)) calc(104px + env(safe-area-inset-bottom)); }
.security .dates span { display: inline-block; margin-right: 6px; }
.security .device { display: grid; grid-template-columns: auto minmax(150px, 1fr) minmax(180px, 1.2fr) auto; gap: 14px; align-items: center; }
.security .symbol { display: grid; place-items: center; width: 44px; height: 44px; border-radius: 13px; color: var(--active-text); background: var(--active); }
.security .symbol svg { width: 24px; height: 24px; }
.security .meta { font-size: 13px; color: var(--sub); }
.security p:not(:first-child) { margin-top: 6px; }
.security :is(.danger,.issue) { color: var(--danger); }
.security :is(button,input,select,a) { font: inherit; min-height: 36px; max-width: 100%; min-width: 0; border-radius: 10px; }
.security :is(button,a) { display: inline-flex; align-items: center; justify-content: center; gap: 6px; cursor: pointer; color: var(--active-text); }
.security button { padding: 0 13px; background: var(--soft); border: none; transition: background var(--duration); }
.security button svg { width: 17px; height: 17px; }
.security button:hover { background: var(--active); }
.security button.primary { background: var(--accent); color: white; font-weight: 500; }
.security button.danger { color: var(--danger); background: color-mix(in srgb, currentColor 9%, transparent); }
.security button:is(.primary,.danger):hover { filter: brightness(.94); }
.security :disabled { opacity: .52; cursor: default; }
.security :is(input,select) { border: 1px solid var(--divider); color: var(--ink); background: var(--bg); padding: 0 10px; }
.security .field { display: grid; gap: 6px; min-width: 0; }
.security .grow { flex: 1 1 12rem; }
.security .stack { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; }
.security .switch { position: relative; width: 46px; padding: 0; background: none; }
.security .switch::before { content: ''; width: 44px; height: 26px; border-radius: 20px; background: var(--faint); transition: background var(--duration); }
.security .switch::after { content: ''; position: absolute; width: 22px; height: 22px; border-radius: 50%; background: white; transform: translateX(-9px); transition: transform var(--duration); }
.security .switch[aria-checked=true]::before { background: var(--accent); }
.security .switch[aria-checked=true]::after { transform: translateX(9px); }
.security dialog { width: min(460px, 100% - 24px); max-width: none; max-height: calc(100dvh - 36px - env(safe-area-inset-bottom)); padding: 24px; border-radius: 18px; border: 1px solid var(--line); color: var(--ink); background: var(--card); box-shadow: var(--shadow); overscroll-behavior: contain; }
.security dialog::backdrop { background: #12162166; }
.security footer { justify-content: flex-end; margin-top: 18px; }
html:has(.security dialog[open]) { overflow: hidden; }
@media (max-width: 740px) {
  .security :is(button,input,select,a) { min-height: 44px; min-width: 44px; }
  .security :is(input,select) { font-size: 16px; }
  .security .card { padding: 14px; }
  .security .device { gap: 10px; grid-template-columns: auto minmax(0, 1fr) auto; }
  .security .dates { grid-area: 2 / 1 / 3 / -1; }
  .security dialog { padding: 18px; }
}
</style>
