<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { listAuditEvents, type AuditEventDto } from '@/api/audit'
import { errorMessage } from '@/api/http'

const actionOptions = [
  'AUTH_LOGIN_SUCCESS', 'AUTH_LOGIN_FAILED', 'AUTH_LOGOUT',
  'SESSION_REVOKE', 'SESSION_REVOKE_OTHERS',
  'USER_CREATE', 'USER_STATUS_UPDATE', 'ADMIN_SESSION_REVOKE',
  'GROUP_CREATE', 'GROUP_RENAME', 'GROUP_DELETE',
  'GROUP_MEMBER_ADD', 'GROUP_MEMBER_REMOVE', 'ACL_UPDATE',
  'NODE_CREATE_DIR', 'NODE_RENAME', 'NODE_TRASH', 'NODE_RESTORE', 'UPLOAD_COMPLETE',
  'DEVICE_CREATE', 'DEVICE_REVOKE', 'BACKUP_RUN_FINISH',
  'OUTBOUND_TARGET_CREATE', 'OUTBOUND_TARGET_UPDATE', 'OUTBOUND_TARGET_DELETE',
  'OUTBOUND_BACKUP_TRIGGER', 'OUTBOUND_BACKUP_FINISH', 'SCRUB_TRIGGER', 'SCRUB_FINISH',
  'JOB_RETRY', 'JOB_CANCEL',
  'LIBRARY_CREATE', 'LIBRARY_UPDATE', 'LIBRARY_DELETE',
  'LIBRARY_SCAN_TRIGGER', 'LIBRARY_SCAN_FINISH', 'LIBRARY_ITEM_UPDATE',
  'STREAM_TRANSCODE_TRIGGER', 'STREAM_TRANSCODE_FINISH',
  'WEBHOOK_SETTINGS_UPDATE', 'WEBHOOK_TEST',
]

const events = ref<AuditEventDto[]>([])
const action = ref('')
const nextCursor = ref<string | null>(null)
const loading = ref(false)
let requestId = 0

async function loadPage(cursor?: string) {
  const id = ++requestId
  loading.value = true
  try {
    const page = await listAuditEvents({ action: action.value || undefined, cursor })
    if (id !== requestId) return
    events.value = cursor ? [...events.value, ...page.items] : page.items
    nextCursor.value = page.nextCursor
  } catch (e) {
    if (id === requestId) ElMessage.error(errorMessage(e, '加载审计日志失败'))
  } finally {
    if (id === requestId) loading.value = false
  }
}

function reload() {
  events.value = []
  nextCursor.value = null
  void loadPage()
}

function loadMore() {
  if (!loading.value && nextCursor.value) void loadPage(nextCursor.value)
}

onMounted(reload)
onUnmounted(() => {
  requestId++
})
</script>

<template>
  <div class="audit">
    <div class="toolbar">
      <el-select v-model="action" clearable placeholder="全部动作" aria-label="筛选动作" @change="reload">
        <el-option v-for="option in actionOptions" :key="option" :label="option" :value="option" />
      </el-select>
      <el-button :loading="loading" @click="reload">刷新</el-button>
    </div>

    <el-table v-loading="loading" :data="events" row-key="id" size="small" empty-text="暂无审计日志">
      <el-table-column label="时间" width="185">
        <template #default="{ row }">{{ new Date(row.at).toLocaleString() }}</template>
      </el-table-column>
      <el-table-column label="操作人" min-width="120" show-overflow-tooltip>
        <template #default="{ row }">{{ row.actorUsername || row.actorId || '匿名' }}</template>
      </el-table-column>
      <el-table-column label="动作" width="185">
        <template #default="{ row }"><el-tag size="small">{{ row.action }}</el-tag></template>
      </el-table-column>
      <el-table-column label="资源" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">
          {{ row.resourceType }}<template v-if="row.resourceId"> / {{ row.resourceId }}</template>
        </template>
      </el-table-column>
      <el-table-column label="IP" min-width="135" show-overflow-tooltip>
        <template #default="{ row }">{{ row.ip || '—' }}</template>
      </el-table-column>
      <el-table-column label="详情" min-width="220" show-overflow-tooltip>
        <template #default="{ row }"><code>{{ JSON.stringify(row.detail) }}</code></template>
      </el-table-column>
    </el-table>

    <div class="pagination">
      <el-button :disabled="loading || !nextCursor" @click="loadMore">加载更多</el-button>
    </div>
  </div>
</template>

<style scoped>
.audit {
  padding: 1rem;
  max-width: 100%;
  overflow-x: auto;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  margin-bottom: 0.75rem;
  flex-wrap: wrap;
}
.toolbar .el-select {
  width: 220px;
}
.pagination {
  margin-top: 0.75rem;
}
</style>
