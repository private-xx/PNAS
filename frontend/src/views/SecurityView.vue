<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { errorMessage } from '@/api/http'
import { listMySessions, revokeMySession, revokeOtherSessions, type SessionDto } from '@/api/security'
import SecurityAdminPanel from '@/components/SecurityAdminPanel.vue'
import { useSessionStore } from '@/stores/session'

const session = useSessionStore()
const router = useRouter()
const sessions = ref<SessionDto[]>([])
const loading = ref(false)
const action = ref<string | null>(null)
const hasOtherSessions = computed(() => sessions.value.some((row) => !row.current))
let requestId = 0
let disposed = false
let confirming = false

function formatTime(iso: string | null): string {
  return iso ? new Date(iso).toLocaleString() : '—'
}

async function loadSessions(): Promise<void> {
  const id = ++requestId
  loading.value = true
  try {
    const rows = await listMySessions()
    if (id === requestId) sessions.value = rows
  } catch (e) {
    if (id === requestId) ElMessage.error(errorMessage(e, '加载登录会话失败'))
  } finally {
    if (id === requestId) loading.value = false
  }
}

async function confirmRevoke(message: string, title: string, buttonText: string): Promise<boolean> {
  confirming = true
  try {
    return await ElMessageBox.confirm(message, title, {
      type: 'warning', confirmButtonText: buttonText, cancelButtonText: '取消',
    }).then(() => !disposed, () => false)
  } finally {
    confirming = false
  }
}

async function revokeSession(row: SessionDto): Promise<void> {
  if (action.value || loading.value) return
  action.value = row.id
  try {
    const confirmed = await confirmRevoke(
      row.current ? '吊销当前会话后，此设备会立即退出登录。' : '吊销此会话后，对应设备需要重新登录。',
      '吊销登录会话',
      '吊销',
    )
    if (!confirmed) return
    const { username, csrf } = session
    await revokeMySession(row.id)
    if (row.current) {
      if (session.username === username && session.csrf === csrf) {
        session.clear()
        await router.replace({ name: 'login' })
      }
      return
    }
    if (disposed) return
    sessions.value = sessions.value.filter((item) => item.id !== row.id)
    ElMessage.success('已吊销登录会话')
    await loadSessions()
  } catch (e) {
    if (!disposed) ElMessage.error(errorMessage(e, '吊销登录会话失败'))
  } finally {
    action.value = null
  }
}

async function revokeOthers(): Promise<void> {
  if (action.value || loading.value || !hasOtherSessions.value) return
  action.value = 'others'
  try {
    const confirmed = await confirmRevoke(
      '其他设备上的登录会话会被吊销，它们需要重新登录。', '注销其他设备', '注销',
    )
    if (!confirmed) return
    const { revoked } = await revokeOtherSessions()
    if (disposed) return
    sessions.value = sessions.value.filter((row) => row.current)
    ElMessage.success(`已吊销 ${revoked} 个其他登录会话`)
    await loadSessions()
  } catch (e) {
    if (!disposed) ElMessage.error(errorMessage(e, '注销其他设备失败'))
  } finally {
    action.value = null
  }
}

onMounted(loadSessions)
onUnmounted(() => {
  disposed = true
  requestId++
  sessions.value = []
  if (confirming) ElMessageBox.close()
})
</script>

<template>
  <div class="security">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <strong>我的登录会话</strong>
          <div class="actions">
            <el-button size="small" :loading="loading" :disabled="!!action" @click="loadSessions">刷新</el-button>
            <el-button
              size="small"
              type="danger"
              plain
              :disabled="loading || !!action || !hasOtherSessions"
              :loading="action === 'others'"
              @click="revokeOthers"
            >
              注销其他设备
            </el-button>
          </div>
        </div>
      </template>

      <el-table v-loading="loading" :data="sessions" row-key="id" size="small" empty-text="暂无登录会话">
        <el-table-column label="来源 IP" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.clientIp || '—' }}</template>
        </el-table-column>
        <el-table-column label="设备 / User-Agent" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.userAgent || '—' }}</template>
        </el-table-column>
        <el-table-column label="登录时间" width="165">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="最近活跃" width="165">
          <template #default="{ row }">{{ formatTime(row.lastSeenAt) }}</template>
        </el-table-column>
        <el-table-column label="过期时间" width="165">
          <template #default="{ row }">{{ formatTime(row.expiresAt) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="105">
          <template #default="{ row }">
            <el-tag v-if="row.current" type="success" size="small">当前会话</el-tag>
            <span v-else>活跃</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="80">
          <template #default="{ row }">
            <el-button
              link
              type="danger"
              :disabled="loading || !!action"
              :loading="action === row.id"
              @click="revokeSession(row)"
            >吊销</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <SecurityAdminPanel v-if="session.isAdmin" />
  </div>
</template>

<style scoped>
.security {
  display: grid;
  gap: 1rem;
  padding: 1rem;
}
.security > * {
  min-width: 0;
}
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
</style>
