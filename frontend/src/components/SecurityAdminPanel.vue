<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { isAxiosError } from 'axios'
import {
  createUser, getWebhookSettings, listUsers, revokeUserSessions, testWebhookSettings, updateUser, updateUserStatus,
  updateWebhookSettings, type UserAdminDto, type WebhookConfigDto, type WebhookLevel,
} from '@/api/security'
import { useSessionStore } from '@/stores/session'
import Icon from '@/ui/Icon.vue'
import { memberPatch, type ConfirmAction } from './adminWorkflows'
import GroupAdminPanel from './GroupAdminPanel.vue'
import StorageAdminPanel from './StorageAdminPanel.vue'

const props = defineProps<{ confirm: ConfirmAction }>()
const emit = defineEmits<{ denied: [] }>()
const session = useSessionStore()
const router = useRouter()
const generation = session.generation
let disposed = false
const canManage = () => !disposed && session.isAdmin && generation === session.generation
function deny() {
  if (!canManage()) return
  disposed = true
  emit('denied')
}
const confirm: ConfirmAction = async (...args) => canManage() && await props.confirm(...args) && canManage()

const users = ref<UserAdminDto[]>([])
const usersLoading = ref(false)
const stale = ref(false)
const saving = ref(false)
const busy = computed(() => usersLoading.value || saving.value || stale.value)
const userError = ref('')
const userNotice = ref('')
const editor = ref<HTMLDialogElement>()
let editorOpener: HTMLElement | undefined
const editing = ref<UserAdminDto>()
const form = ref({ username: '', displayName: '', password: '', role: 'MEMBER' as UserAdminDto['role'] })
const patch = computed(() => editing.value && memberPatch(editing.value, form.value.displayName, form.value.role, session.username))

async function loadUsers() {
  if (!canManage() || usersLoading.value) return
  usersLoading.value = true
  userError.value = ''
  try {
    const result = await listUsers()
    if (!canManage()) return
    users.value = result
    stale.value = false
  } catch (e) {
    if (!canManage()) return
    if (isAxiosError(e) && e.response?.status === 403) return deny()
    stale.value = true
    userError.value = users.value.length ? '账号刷新失败，数据可能已过期，请重试。' : '加载账号失败，请重试。'
  } finally {
    if (canManage()) usersLoading.value = false
  }
}
function edit(row?: UserAdminDto) {
  if (!canManage() || busy.value) return
  editorOpener = document.activeElement instanceof HTMLElement ? document.activeElement : undefined
  editing.value = row
  userError.value = userNotice.value = ''
  form.value = { username: row?.username ?? '', displayName: row?.displayName ?? '', role: row?.role ?? 'MEMBER', password: '' }
  void nextTick(() => { if (canManage()) editor.value?.showModal() })
}
function closeEditor() {
  if (!saving.value) editorOpener = undefined
  editor.value?.close()
  form.value.password = ''
  editing.value = undefined
  userError.value = ''
}
async function changeUser(operation: () => Promise<void>) {
  if (busy.value || !canManage()) return
  saving.value = true
  userError.value = userNotice.value = ''
  try {
    await operation()
  } catch (e) {
    if (!canManage()) return
    if (isAxiosError(e) && e.response?.status === 403) return deny()
    userError.value = '账号操作失败，请核对后重试。'
  } finally {
    if (canManage()) {
      saving.value = false
      await nextTick()
      if (canManage() && !editor.value?.open) {
        if (document.activeElement === document.body) editorOpener?.focus({ preventScroll: true })
        editorOpener = undefined
      }
    }
  }
}
function saveUser() {
  const row = editing.value
  const changes = patch.value
  const { username, displayName, password } = form.value
  return changeUser(async () => {
    if (row) {
      if (!changes) return
      if (changes.role && !await confirm(
        `将「${row.username}」改为${changes.role === 'ADMIN' ? '管理员' : '普通成员'}，会吊销其会话、设备令牌和播放票据。该用户需重新登录并重新绑定设备。`,
        '变更角色', '确认变更')) return
      if (!canManage()) return
      const updated = await updateUser(row.id, changes)
      if (!canManage()) return
      Object.assign(row, updated)
      if (row.username === session.username) session.displayName = updated.displayName
    } else {
      if (!username.trim() || password.length < 8) {
        userError.value = '请输入用户名和至少 8 位密码。'
        return
      }
      await createUser({ username: username.trim(), displayName: displayName.trim(), password })
      if (!canManage()) return
    }
    closeEditor()
    userNotice.value = row ? '已更新账号' : '已创建成员'
    await loadUsers()
  })
}
function toggleStatus(row: UserAdminDto) {
  if (row.username === session.username) return
  const disabling = row.status === 'ACTIVE'
  const action = disabling ? '禁用' : '启用'
  return changeUser(async () => {
    const impact = disabling ? '同时吊销全部登录会话与设备令牌' : '允许该用户重新登录'
    if (!await confirm(`${action}「${row.username}」将${impact}。`, action + '账号', action) || !canManage()) return
    await updateUserStatus(row.id, disabling ? 'DISABLED' : 'ACTIVE')
    if (!canManage()) return
    row.status = disabling ? 'DISABLED' : 'ACTIVE'
    if (disabling) row.activeSessionCount = 0
    userNotice.value = `已${action}账号`
    await loadUsers()
  })
}
function forceSignOut(row: UserAdminDto) {
  return changeUser(async () => {
    const self = row.username === session.username
    const impact = self ? '此账号的全部登录会话都会被吊销，你将退出登录。' : `「${row.username}」的全部登录会话都会被吊销。`
    if (!await confirm(impact, '强制下线', '强制下线') || !canManage()) return
    const { revoked } = await revokeUserSessions(row.id)
    if (self) {
      if (session.generation !== generation) return
      session.clear()
      await router.replace({ name: 'login' })
      return
    }
    if (!canManage()) return
    row.activeSessionCount = 0
    userNotice.value = `已吊销 ${revoked} 个登录会话`
    await loadUsers()
  })
}

// 已保存的 URL 也可能包含密钥。只在内存中保留，输入框始终从空白开始。
const config = ref<WebhookConfigDto>()
const webhook = ref({ enabled: false, url: '', minLevel: 'INFO' as WebhookLevel, secret: '', clearSecret: false, clearUrl: false })
const hookBusy = ref(false)
const hookError = ref('')
const hookNotice = ref('')
function applyConfig(value: WebhookConfigDto) {
  config.value = value
  webhook.value = { enabled: value.enabled, minLevel: value.minLevel, url: '', secret: '', clearSecret: false, clearUrl: false }
}
async function handleWebhook(mode: 'load' | 'save' | 'test') {
  if (!canManage() || hookBusy.value) return
  hookBusy.value = true
  hookError.value = hookNotice.value = ''
  try {
    if (mode === 'load') {
      const result = await getWebhookSettings()
      if (canManage()) applyConfig(result)
      return
    }
    if (!config.value) return
    if (mode === 'test') {
      if (!config.value.url || !await confirm('将向已保存的 Webhook 地址发送一条测试通知，不使用未保存的修改。', '发送测试通知', '确认发送') || !canManage()) return
      const result = await testWebhookSettings()
      if (!canManage()) return
      const status = result.statusCode == null ? '无接收端 HTTP 状态码' : `HTTP ${result.statusCode}`
      if (result.ok) hookNotice.value = `测试通知发送成功 · ${status}`
      else hookError.value = `测试通知发送失败 · ${status}`
      return
    }
    const { enabled, minLevel, secret, clearSecret, clearUrl } = webhook.value
    const url = clearUrl ? '' : webhook.value.url.trim() || config.value.url
    if (enabled && !url) {
      hookError.value = '启用前请填写 Webhook URL。'
      return
    }
    const impact = enabled ? `将向${webhook.value.url.trim() ? '新' : '已保存的'}地址发送 ${minLevel} 及以上级别的通知。` : '保存后将停止发送外部通知。'
    const change = clearSecret ? '已有签名密钥将清空。' : secret ? '将更新签名密钥。' : ''
    if (!await confirm(impact + change + (clearUrl ? '已有地址将清空。' : ''), '保存 Webhook 配置', '确认保存') || !canManage()) return
    const result = await updateWebhookSettings({ enabled, url, minLevel, ...(clearSecret ? { secret: '' } : secret ? { secret } : {}) })
    if (!canManage()) return
    applyConfig(result)
    hookNotice.value = '已保存 Webhook 配置'
  } catch (e) {
    if (!canManage()) return
    if (isAxiosError(e) && e.response?.status === 403) return deny()
    hookError.value = { load: '加载配置失败，请重试。', save: '保存配置失败，请检查地址和设置。', test: '发送测试通知失败，请检查已保存的配置。' }[mode]
  } finally {
    if (canManage()) hookBusy.value = false
  }
}
onMounted(() => {
  void loadUsers()
  void handleWebhook('load')
})
onBeforeUnmount(() => {
  disposed = true
  closeEditor()
  config.value = undefined
  webhook.value.url = webhook.value.secret = ''
})
</script>

<template>
  <section aria-label="用户账号管理">
    <div class="bar">
      <h2>用户账号管理</h2>
      <div class="line">
        <button :disabled="usersLoading || saving" aria-label="刷新账号" @click="loadUsers">{{ stale ? '重试' : '刷新' }}</button>
        <button class="primary" :disabled="busy" @click="edit()"><Icon name="Plus" />新建成员</button>
      </div>
    </div>
    <p v-if="userNotice" role="status">{{ userNotice }}</p>
    <p v-if="userError && !editor?.open" class="issue" role="alert">{{ userError }}</p>
    <div class="card">
      <p v-if="!users.length && !stale" class="meta">{{ usersLoading ? '正在加载账号…' : '暂无用户' }}</p>
      <article v-for="row in users" :key="row.id" class="bar">
        <div class="line">
          <span class="symbol"><Icon name="UserRound" /></span>
          <div class="grow">
            <h3>{{ row.displayName }} <span class="meta">· {{ row.username }}</span></h3>
            <div :class="row.status === 'ACTIVE' ? 'meta' : 'issue'">{{ row.role === 'ADMIN' ? '管理员' : '成员' }} · {{ row.status === 'ACTIVE' ? '启用' : '已禁用' }} · 活跃会话 {{ row.activeSessionCount }}</div>
            <div class="meta">创建于 {{ new Date(row.createdAt).toLocaleString() }}</div>
          </div>
        </div>
        <div class="line">
          <button :disabled="busy" @click="edit(row)">编辑</button>
          <button :class="{ danger: row.status === 'ACTIVE' }" :disabled="busy || row.username === session.username" @click="toggleStatus(row)">{{ row.status === 'ACTIVE' ? '禁用' : '启用' }}</button>
          <button class="danger" :disabled="busy" @click="forceSignOut(row)">强制下线</button>
        </div>
      </article>
    </div>
    <dialog ref="editor" aria-labelledby="account-title" @cancel.prevent="!saving && closeEditor()">
      <form class="stack" autocomplete="off" @submit.prevent="saveUser">
        <h2 id="account-title">{{ editing ? '编辑账号' : '新建成员' }}</h2>
        <p v-if="editing">登录名：{{ editing.username }}</p>
        <label v-else class="field">用户名<input v-model="form.username" :disabled="saving" required /></label>
        <label class="field">显示名<input v-model="form.displayName" :placeholder="editing ? '' : '留空使用用户名'" :disabled="saving" :required="!!editing" /></label>
        <label v-if="editing" class="field">角色
          <select v-model="form.role" :disabled="saving || editing.username === session.username">
            <option value="MEMBER">普通成员</option><option value="ADMIN">管理员</option>
          </select>
        </label>
        <label v-else class="field">密码<input v-model="form.password" type="password" autocomplete="new-password" :disabled="saving" placeholder="至少 8 位" required minlength="8" /></label>
        <p v-if="!editing" class="meta">创建普通成员账号，可使用此密码登录。</p>
        <p v-if="userError" role="alert" class="issue">{{ userError }}</p>
        <footer>
          <button type="button" :disabled="saving" @click="closeEditor">取消</button>
          <button class="primary" :disabled="saving || (!!editing && !patch)">{{ editing ? '保存账号' : '创建' }}</button>
        </footer>
      </form>
    </dialog>
  </section>

  <GroupAdminPanel :users="stale ? [] : users" :can-manage="canManage" :confirm="confirm" @denied="deny" />
  <StorageAdminPanel :can-manage="canManage" :confirm="confirm" @denied="deny" />

  <section aria-label="外部通知 Webhook">
    <h2>外部通知 Webhook</h2>
    <div class="card stack">
      <template v-if="config">
        <div class="bar">
          <h3>启用外部通知</h3>
          <button class="switch" role="switch" aria-label="启用外部通知" :aria-checked="webhook.enabled" :disabled="hookBusy" @click="webhook.enabled = !webhook.enabled" />
        </div>
        <div class="line">
          <label class="field grow">Webhook URL
            <input v-model="webhook.url" type="password" autocomplete="new-password" :disabled="hookBusy || webhook.clearUrl" :placeholder="config.url ? '已配置，留空保持不变' : '输入通知接收地址'" />
          </label>
          <label class="field">最低通知级别
            <select v-model="webhook.minLevel" :disabled="hookBusy"><option>INFO</option><option>WARN</option><option>CRITICAL</option></select>
          </label>
        </div>
        <label class="field">签名密钥
          <input v-model="webhook.secret" type="password" autocomplete="new-password" :disabled="hookBusy || webhook.clearSecret" :placeholder="config.hasSecret ? '已配置，留空保持不变' : '输入签名密钥'" />
        </label>
        <div v-if="config.hasSecret || config.url" class="line">
          <button v-if="config.url" :disabled="hookBusy" :aria-pressed="webhook.clearUrl" @click="webhook.clearUrl = !webhook.clearUrl">{{ webhook.clearUrl ? '撤销清空地址' : '清空已有地址' }}</button>
          <button v-if="config.hasSecret" :disabled="hookBusy" :aria-pressed="webhook.clearSecret" @click="webhook.clearSecret = !webhook.clearSecret">{{ webhook.clearSecret ? '撤销清空密钥' : '清空已有密钥' }}</button>
        </div>
        <div class="meta">{{ config.allowPrivateAddresses ? '部署配置允许访问私网与环回地址。' : '默认拒绝私网与环回地址。' }}测试只使用已保存的配置。</div>
        <div class="line">
          <button class="primary" :disabled="hookBusy" @click="handleWebhook('save')">保存配置</button>
          <button :disabled="hookBusy || !config.url" @click="handleWebhook('test')">发送测试通知</button>
        </div>
      </template>
      <p v-else-if="hookBusy" role="status">正在加载通知配置…</p>
      <button v-else @click="handleWebhook('load')">重新加载 Webhook 配置</button>
      <div v-if="hookNotice" role="status">{{ hookNotice }}</div>
      <div v-if="hookError" role="alert" class="issue">{{ hookError }}</div>
    </div>
  </section>
</template>
