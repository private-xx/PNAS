<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { errorMessage } from '@/api/http'
import {
  createUser, getWebhookSettings, listUsers, revokeUserSessions, testWebhookSettings, updateUser, updateUserStatus,
  updateWebhookSettings, type UserAdminDto, type WebhookConfigDto, type WebhookLevel, type WebhookTestResultDto,
} from '@/api/security'
import { useSessionStore } from '@/stores/session'
import { memberPatch } from './adminWorkflows'

const GroupAdminPanel = defineAsyncComponent(() => import('./GroupAdminPanel.vue'))
const StorageAdminPanel = defineAsyncComponent(() => import('./StorageAdminPanel.vue'))
const session = useSessionStore()
const router = useRouter()

const users = ref<UserAdminDto[]>([])
const usersLoading = ref(false)
const userAction = ref<{ id: string; kind: 'status' | 'revoke' | 'edit' } | null>(null)
const memberDialogOpen = ref(false)
const memberForm = ref({ username: '', displayName: '', password: '' })
const creatingMember = ref(false)
const usersBusy = computed(() => usersLoading.value || creatingMember.value || !!userAction.value)

const webhookConfig = ref<WebhookConfigDto | null>(null)
const webhookForm = ref({ enabled: false, url: '', minLevel: 'INFO' as WebhookLevel, secret: '' })
const clearSecret = ref(false)
const webhookLoading = ref(false)
const webhookSaving = ref(false)
const webhookTesting = ref(false)
const webhookBusy = computed(() => webhookLoading.value || webhookSaving.value || webhookTesting.value)
const testResult = ref<WebhookTestResultDto | null>(null)
const levels: WebhookLevel[] = ['INFO', 'WARN', 'CRITICAL']

let usersRequestId = 0
let webhookRequestId = 0
let disposed = false
let confirming = false

function canManage(): boolean {
  return session.isAdmin && !disposed
}

async function loadUsers(): Promise<void> {
  if (!canManage()) return
  const id = ++usersRequestId
  usersLoading.value = true
  try {
    const rows = await listUsers()
    if (id === usersRequestId && canManage()) users.value = rows
  } catch (e) {
    if (id === usersRequestId && canManage()) ElMessage.error(errorMessage(e, '加载用户列表失败'))
  } finally {
    if (id === usersRequestId) usersLoading.value = false
  }
}

function resetMemberForm(): void {
  memberForm.value = { username: '', displayName: '', password: '' }
}

async function saveMember(): Promise<void> {
  if (!canManage() || usersBusy.value) return
  const { username, displayName, password } = memberForm.value
  if (!username.trim()) {
    ElMessage.warning('请输入用户名')
    return
  }
  if (password.length < 8) {
    ElMessage.warning('密码至少 8 位')
    return
  }

  creatingMember.value = true
  try {
    await createUser({ username: username.trim(), displayName: displayName.trim(), password })
    if (!canManage()) return
    resetMemberForm()
    memberDialogOpen.value = false
    ElMessage.success('已创建成员')
    await loadUsers()
  } catch (e) {
    if (canManage()) ElMessage.error(errorMessage(e, '创建成员失败'))
  } finally {
    creatingMember.value = false
  }
}

async function confirmUserAction(message: string, title: string, buttonText: string): Promise<boolean> {
  confirming = true
  try {
    return await ElMessageBox.confirm(message, title, {
      type: 'warning', confirmButtonText: buttonText, cancelButtonText: '取消',
    }).then(canManage, () => false)
  } finally {
    confirming = false
  }
}

const editing = ref<UserAdminDto>()
const editName = ref('')
const editRole = ref<UserAdminDto['role']>('MEMBER')
const patch = computed(() => editing.value && memberPatch(editing.value, editName.value, editRole.value, session.username))

function editUser(row: UserAdminDto) {
  editing.value = row
  editName.value = row.displayName
  editRole.value = row.role
}

async function saveUser() {
  const row = editing.value
  const changes = patch.value
  if (!row || !changes || usersBusy.value || !canManage()) return
  userAction.value = { id: row.id, kind: 'edit' }
  try {
    if (changes.role && !await confirmUserAction(
      `将「${row.username}」改为${changes.role === 'ADMIN' ? '管理员' : '普通成员'}，会吊销其会话、设备令牌和播放票据。该用户需重新登录并重新绑定设备。`,
      '变更角色', '确认变更',
    )) return
    if (!canManage()) return
    const updated = await updateUser(row.id, changes)
    if (!canManage()) return
    Object.assign(row, updated)
    if (row.username === session.username) session.displayName = updated.displayName
    editing.value = undefined
    ElMessage.success('已更新账号')
  } catch (e) {
    if (canManage()) ElMessage.error(errorMessage(e, '更新账号失败'))
  } finally {
    userAction.value = null
  }
}

async function toggleStatus(row: UserAdminDto): Promise<void> {
  if (!canManage() || usersBusy.value) return
  const disabling = row.status === 'ACTIVE'
  if (disabling && row.username === session.username) return
  const status = disabling ? 'DISABLED' : 'ACTIVE'

  userAction.value = { id: row.id, kind: 'status' }
  try {
    if (disabling && !await confirmUserAction(
      `禁用「${row.username}」会同时吊销该账号的全部登录会话与设备令牌。`,
      '禁用账号',
      '禁用',
    )) return
    await updateUserStatus(row.id, status)
    if (!canManage()) return
    row.status = status
    if (disabling) row.activeSessionCount = 0
    ElMessage.success(disabling ? '已禁用账号' : '已启用账号')
    await loadUsers()
  } catch (e) {
    if (canManage()) ElMessage.error(errorMessage(e, disabling ? '禁用账号失败' : '启用账号失败'))
  } finally {
    userAction.value = null
  }
}

async function forceSignOut(row: UserAdminDto): Promise<void> {
  if (!canManage() || usersBusy.value) return
  userAction.value = { id: row.id, kind: 'revoke' }
  try {
    const self = row.username === session.username
    const confirmed = await confirmUserAction(
      self ? '此账号的全部登录会话都会被吊销，你将退出登录。' : `「${row.username}」的全部登录会话都会被吊销。`,
      '强制下线',
      '强制下线',
    )
    if (!confirmed) return
    const { username, csrf } = session
    const { revoked } = await revokeUserSessions(row.id)
    if (self) {
      if (session.username === username && session.csrf === csrf) {
        session.clear()
        await router.replace({ name: 'login' })
      }
      return
    }
    if (!canManage()) return
    row.activeSessionCount = 0
    ElMessage.success(`已吊销 ${revoked} 个登录会话`)
    await loadUsers()
  } catch (e) {
    if (canManage()) ElMessage.error(errorMessage(e, '强制下线失败'))
  } finally {
    userAction.value = null
  }
}

function useSavedWebhookConfig(config: WebhookConfigDto): void {
  webhookConfig.value = config
  webhookForm.value = { enabled: config.enabled, url: config.url, minLevel: config.minLevel, secret: '' }
  clearSecret.value = false
  testResult.value = null
}

async function loadWebhook(): Promise<void> {
  if (!canManage()) return
  const id = ++webhookRequestId
  webhookLoading.value = true
  try {
    const config = await getWebhookSettings()
    if (id === webhookRequestId && canManage()) useSavedWebhookConfig(config)
  } catch (e) {
    if (id === webhookRequestId && canManage()) ElMessage.error(errorMessage(e, '加载 Webhook 配置失败'))
  } finally {
    if (id === webhookRequestId) webhookLoading.value = false
  }
}

async function saveWebhook(): Promise<void> {
  if (!canManage() || !webhookConfig.value || webhookBusy.value) return
  const { enabled, url, minLevel, secret } = webhookForm.value
  if (enabled && !url.trim()) {
    ElMessage.warning('请填写 Webhook URL')
    return
  }

  webhookSaving.value = true
  try {
    const config = await updateWebhookSettings({
      enabled, url: url.trim(), minLevel,
      ...(clearSecret.value ? { secret: '' } : secret ? { secret } : {}),
    })
    if (!canManage()) return
    useSavedWebhookConfig(config)
    ElMessage.success('已保存 Webhook 配置')
  } catch (e) {
    if (canManage()) ElMessage.error(errorMessage(e, '保存 Webhook 配置失败'))
  } finally {
    webhookSaving.value = false
  }
}

async function testWebhook(): Promise<void> {
  if (!canManage() || !webhookConfig.value?.url || webhookBusy.value) return
  webhookTesting.value = true
  testResult.value = null
  try {
    const result = await testWebhookSettings()
    if (canManage()) testResult.value = result
  } catch (e) {
    if (canManage()) {
      testResult.value = { ok: false, statusCode: null, message: errorMessage(e, '发送测试通知失败') }
    }
  } finally {
    webhookTesting.value = false
  }
}

onMounted(() => {
  void loadUsers()
  void loadWebhook()
})

onUnmounted(() => {
  disposed = true
  usersRequestId++
  webhookRequestId++
  users.value = []
  resetMemberForm()
  webhookConfig.value = null
  webhookForm.value.secret = ''
  testResult.value = null
  if (confirming) ElMessageBox.close()
})
</script>

<template>
  <div v-if="session.isAdmin" class="security-admin">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <strong>用户账号管理</strong>
          <div class="actions">
            <el-button size="small" type="primary" :disabled="usersBusy" @click="memberDialogOpen = true">
              新建成员
            </el-button>
            <el-button size="small" :loading="usersLoading" :disabled="usersBusy" @click="loadUsers">刷新</el-button>
          </div>
        </div>
      </template>

      <div v-loading="usersLoading">
        <p v-if="!users.length && !usersLoading">暂无用户</p>
        <div v-for="row in users" :key="row.id" class="account">
          <div>
            <strong>{{ row.displayName }}</strong> · {{ row.username }}
            <el-tag size="small" :type="row.status === 'ACTIVE' ? 'success' : 'info'">
              {{ row.role === 'ADMIN' ? '管理员' : '成员' }} · {{ row.status === 'ACTIVE' ? '启用' : '已禁用' }}
            </el-tag>
            <div class="hint">活跃会话 {{ row.activeSessionCount }} · 创建于 {{ new Date(row.createdAt).toLocaleString() }}</div>
          </div>
          <div class="actions">
            <el-button :disabled="usersBusy" @click="editUser(row)">编辑</el-button>
            <el-button
              plain :type="row.status === 'ACTIVE' ? 'danger' : 'primary'"
              :disabled="usersBusy || (row.status === 'ACTIVE' && row.username === session.username)"
              :loading="userAction?.id === row.id && userAction?.kind === 'status'"
              @click="toggleStatus(row)"
            >{{ row.status === 'ACTIVE' ? '禁用' : '启用' }}</el-button>
            <el-button
              plain type="danger" :disabled="usersBusy"
              :loading="userAction?.id === row.id && userAction?.kind === 'revoke'"
              @click="forceSignOut(row)"
            >强制下线</el-button>
          </div>
        </div>
      </div>
    </el-card>

    <el-dialog
      :model-value="!!editing" title="编辑账号" width="min(460px, 94vw)"
      :close-on-click-modal="false" :close-on-press-escape="!usersBusy" :show-close="!usersBusy"
      @close="editing = undefined"
    >
      <el-form v-if="editing" label-position="top" :disabled="usersBusy" @submit.prevent="saveUser">
        <p>登录名：{{ editing.username }}</p>
        <el-form-item label="显示名" required><el-input v-model="editName" /></el-form-item>
        <el-form-item label="角色">
          <el-radio-group v-model="editRole" :disabled="editing.username === session.username">
            <el-radio value="MEMBER">普通成员</el-radio>
            <el-radio value="ADMIN">管理员</el-radio>
          </el-radio-group>
        </el-form-item>
        <div class="actions">
          <el-button @click="editing = undefined">取消</el-button>
          <el-button type="primary" native-type="submit" :disabled="!patch" :loading="usersBusy">保存账号</el-button>
        </div>
      </el-form>
    </el-dialog>

    <GroupAdminPanel :users="users" :can-manage="canManage" :confirm="confirmUserAction" />
    <StorageAdminPanel :can-manage="canManage" :confirm="confirmUserAction" />

    <el-card v-loading="webhookLoading" shadow="never">
      <template #header><strong>外部通知 Webhook</strong></template>

      <el-form
        v-if="webhookConfig"
        class="webhook-form"
        label-position="top"
        :disabled="webhookBusy"
        @submit.prevent="saveWebhook"
      >
        <el-form-item label="启用">
          <el-switch v-model="webhookForm.enabled" />
        </el-form-item>
        <el-form-item label="Webhook URL" :required="webhookForm.enabled">
          <el-input v-model="webhookForm.url" placeholder="https://example.com/webhook" />
        </el-form-item>
        <el-form-item label="最低通知级别">
          <el-select v-model="webhookForm.minLevel">
            <el-option v-for="level in levels" :key="level" :label="level" :value="level" />
          </el-select>
        </el-form-item>
        <el-form-item label="签名密钥">
          <el-input
            v-model="webhookForm.secret"
            type="password"
            show-password
            autocomplete="new-password"
            :disabled="clearSecret"
            :placeholder="webhookConfig.hasSecret ? '已配置，留空保持不变' : '输入签名密钥'"
          />
          <el-checkbox v-if="webhookConfig.hasSecret" v-model="clearSecret">清空已有密钥</el-checkbox>
        </el-form-item>

        <p class="hint">
          {{ webhookConfig.allowPrivateAddresses
            ? '部署配置允许 Webhook 访问私网与环回地址'
            : '已启用 SSRF 防护：默认拒绝私网与环回地址' }}
        </p>
        <div class="actions">
          <el-button type="primary" native-type="submit" :loading="webhookSaving">保存配置</el-button>
          <el-button :disabled="!webhookConfig.url" :loading="webhookTesting" @click="testWebhook">
            发送测试通知
          </el-button>
        </div>
        <p class="hint">测试使用已保存的配置。</p>

        <el-alert
          v-if="testResult"
          :title="testResult.ok ? '测试通知发送成功' : '测试通知发送失败'"
          :type="testResult.ok ? 'success' : 'error'"
          :closable="false"
          show-icon
        >
          <div>{{ testResult.statusCode == null ? '无接收端 HTTP 状态码' : `HTTP ${testResult.statusCode}` }}</div>
          <div>{{ testResult.message }}</div>
        </el-alert>
      </el-form>
      <el-button v-else-if="!webhookLoading" @click="loadWebhook">重新加载 Webhook 配置</el-button>
    </el-card>

    <el-dialog
      v-model="memberDialogOpen"
      title="新建成员"
      width="min(480px, 95vw)"
      :close-on-click-modal="false"
      :close-on-press-escape="!creatingMember"
      :show-close="!creatingMember"
      @close="resetMemberForm"
    >
      <el-form
        id="new-member-form"
        label-width="90px"
        :disabled="creatingMember"
        @submit.prevent="saveMember"
      >
        <el-form-item label="用户名" required>
          <el-input v-model="memberForm.username" autocomplete="off" />
        </el-form-item>
        <el-form-item label="显示名">
          <el-input v-model="memberForm.displayName" placeholder="留空使用用户名" />
        </el-form-item>
        <el-form-item label="密码" required>
          <el-input
            v-model="memberForm.password"
            type="password"
            show-password
            autocomplete="new-password"
            placeholder="至少 8 位"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="creatingMember" @click="memberDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="creatingMember" native-type="submit" form="new-member-form">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.security-admin {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 1rem;
}
.security-admin > .el-card {
  min-width: 0;
}
.account {
  justify-content: space-between;
  overflow-wrap: anywhere;
  padding: 0.75rem 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.account,
.card-header,
.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.5rem;
}
.card-header {
  justify-content: space-between;
}
.actions :deep(.el-button + .el-button) {
  margin-left: 0;
}
.webhook-form {
  max-width: 36rem;
}
.hint {
  color: var(--el-text-color-secondary);
  font-size: 0.85rem;
}
</style>
