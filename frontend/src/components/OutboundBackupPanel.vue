<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { isAxiosError } from 'axios'
import { ElMessage, ElMessageBox } from 'element-plus'
import * as backupApi from '@/api/backup'
import { errorMessage } from '@/api/http'
import { sizeText } from '@/utils/format'

const MAX_TARGET_SETTING = 2_147_483_647
const targetDefaults = { name: '', path: '', retentionCount: 7, intervalHours: 24, enabled: true }
const runStatuses = {
  RUNNING: { label: '进行中', type: 'info' },
  SUCCESS: { label: '成功', type: 'success' },
  FAILED: { label: '失败', type: 'danger' },
  CORRUPTED: { label: '发现异常', type: 'danger' },
} as const satisfies Record<backupApi.ScrubRunStatus, { label: string; type: string }>

const targets = ref<backupApi.OutboundTargetDto[]>([])
const targetsLoading = ref(false)
const targetAction = ref<{ id: string; kind: 'run' | 'delete' } | null>(null)
const editorOpen = ref(false)
const editingId = ref<string | null>(null)
const savingTarget = ref(false)
const targetBusy = computed(() => savingTarget.value || targetAction.value !== null)
const form = ref<{
  name: string
  path: string
  retentionCount: number | undefined
  intervalHours: number | undefined
  enabled: boolean
}>({ ...targetDefaults })

const historyOpen = ref(false)
const historyTarget = ref<backupApi.OutboundTargetDto | null>(null)
const historyRuns = ref<backupApi.OutboundRunDto[]>([])
const historyLoading = ref(false)

const scrubRuns = ref<backupApi.ScrubRunDto[]>([])
const scrubLoading = ref(false)
const scrubTriggering = ref(false)

let targetsRequestId = 0
let historyRequestId = 0
let scrubRequestId = 0
let disposed = false

function formatTime(iso: string | null): string {
  return iso ? new Date(iso).toLocaleString() : '—'
}

function runStatus(status: backupApi.ScrubRunStatus) {
  return runStatuses[status]
}

async function loadTargets(): Promise<void> {
  const id = ++targetsRequestId
  targetsLoading.value = true
  try {
    const rows = await backupApi.listOutboundTargets()
    if (id === targetsRequestId) targets.value = rows
  } catch (e) {
    if (id === targetsRequestId) ElMessage.error(errorMessage(e, '加载备份目标失败'))
  } finally {
    if (id === targetsRequestId) targetsLoading.value = false
  }
}

async function loadHistory(): Promise<void> {
  if (!historyTarget.value) return
  const id = ++historyRequestId
  historyLoading.value = true
  try {
    const rows = await backupApi.listOutboundRuns(historyTarget.value.id)
    if (id === historyRequestId && historyOpen.value) historyRuns.value = rows
  } catch (e) {
    if (id === historyRequestId && historyOpen.value) ElMessage.error(errorMessage(e, '加载出站备份运行历史失败'))
  } finally {
    if (id === historyRequestId) historyLoading.value = false
  }
}

function openHistory(target: backupApi.OutboundTargetDto): void {
  historyTarget.value = target
  historyRuns.value = []
  historyOpen.value = true
  void loadHistory()
}

async function loadScrubRuns(): Promise<void> {
  const id = ++scrubRequestId
  scrubLoading.value = true
  try {
    const rows = await backupApi.listScrubRuns()
    if (id === scrubRequestId) scrubRuns.value = rows
  } catch (e) {
    if (id === scrubRequestId) ElMessage.error(errorMessage(e, '加载巡检记录失败'))
  } finally {
    if (id === scrubRequestId) scrubLoading.value = false
  }
}

function openEditor(target?: backupApi.OutboundTargetDto): void {
  editingId.value = target?.id ?? null
  form.value = target ? {
    name: target.name,
    path: target.path,
    retentionCount: target.retentionCount,
    intervalHours: target.intervalHours,
    enabled: target.enabled,
  } : { ...targetDefaults }
  editorOpen.value = true
}

async function saveTarget(): Promise<void> {
  if (targetBusy.value) return
  const { name, path, retentionCount, intervalHours, enabled } = form.value
  if (!name.trim() || !path.trim()) {
    ElMessage.warning('请输入目标名称和路径')
    return
  }
  if (!retentionCount || !intervalHours) {
    ElMessage.warning('请输入保留份数和备份间隔')
    return
  }
  const input: backupApi.OutboundTargetInput = {
    name: name.trim(), kind: 'LOCAL_DIR', path, retentionCount, intervalHours, enabled,
  }
  const id = editingId.value
  savingTarget.value = true
  try {
    if (id) {
      await backupApi.updateOutboundTarget(id, input)
    } else {
      await backupApi.createOutboundTarget(input)
    }
    if (disposed) return
    editorOpen.value = false
    ElMessage.success(id ? '已更新备份目标' : '已创建备份目标')
    await loadTargets()
  } catch (e) {
    if (!disposed) ElMessage.error(errorMessage(e, id ? '更新备份目标失败' : '创建备份目标失败'))
  } finally {
    savingTarget.value = false
  }
}

async function deleteTarget(target: backupApi.OutboundTargetDto): Promise<void> {
  if (targetBusy.value) return
  targetAction.value = { id: target.id, kind: 'delete' }
  try {
    const confirmed = await ElMessageBox.confirm(
      `确定删除备份目标「${target.name}」吗？此操作仅删除配置，目标目录中已有的备份文件会保留。`,
      '删除备份目标',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    ).then(() => true, () => false)
    if (!confirmed || disposed) return
    await backupApi.deleteOutboundTarget(target.id)
    if (disposed) return
    targets.value = targets.value.filter((row) => row.id !== target.id)
    ElMessage.success('已删除备份目标')
    await loadTargets()
  } catch (e) {
    if (!disposed) ElMessage.error(errorMessage(e, '删除备份目标失败'))
  } finally {
    targetAction.value = null
  }
}

async function runBackup(target: backupApi.OutboundTargetDto): Promise<void> {
  if (targetBusy.value) return
  targetAction.value = { id: target.id, kind: 'run' }
  try {
    await backupApi.triggerOutboundRun(target.id)
    if (disposed) return
    ElMessage.success('出站备份任务已入队')
    await loadTargets()
  } catch (e) {
    if (!disposed) ElMessage.error(errorMessage(e, '触发出站备份失败'))
  } finally {
    targetAction.value = null
  }
}

async function runScrub(): Promise<void> {
  if (scrubTriggering.value) return
  scrubTriggering.value = true
  try {
    await backupApi.triggerScrubRun()
    if (disposed) return
    ElMessage.success('完整性巡检任务已入队')
    await loadScrubRuns()
  } catch (e) {
    if (disposed) return
    if (isAxiosError(e) && e.response?.status === 409) {
      ElMessage.warning('已有完整性巡检任务正在排队或执行中')
      await loadScrubRuns()
    } else {
      ElMessage.error(errorMessage(e, '触发完整性巡检失败'))
    }
  } finally {
    scrubTriggering.value = false
  }
}

onMounted(() => {
  void loadTargets()
  void loadScrubRuns()
})

onUnmounted(() => {
  disposed = true
  targetsRequestId++
  historyRequestId++
  scrubRequestId++
})
</script>

<template>
  <div class="outbound-backup">
    <el-card shadow="never">
      <template #header>
        <div class="toolbar">
          <h2>NAS 出站备份</h2>
          <el-button type="primary" :disabled="targetBusy" @click="openEditor()">新建目标</el-button>
          <el-button :loading="targetsLoading" @click="loadTargets">刷新</el-button>
        </div>
      </template>

      <el-table v-loading="targetsLoading" :data="targets" row-key="id" size="small" empty-text="暂无出站备份目标">
        <el-table-column prop="name" label="名称" min-width="130" show-overflow-tooltip />
        <el-table-column prop="path" label="路径" min-width="160" show-overflow-tooltip />
        <el-table-column prop="retentionCount" label="保留份数" width="90" align="right" />
        <el-table-column prop="intervalHours" label="备份间隔（小时）" width="130" align="right" />
        <el-table-column label="状态" width="80">
          <template #default="{ row }">
            <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '启用' : '停用' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="上次成功时间" width="176">
          <template #default="{ row }">{{ formatTime(row.lastRunAt) }}</template>
        </el-table-column>
        <el-table-column label="最近运行" min-width="175">
          <template #default="{ row }">
            <template v-if="row.lastRun">
              <el-tag :type="runStatus(row.lastRun.status).type" size="small">
                {{ runStatus(row.lastRun.status).label }}
              </el-tag>
              <div>复制 {{ row.lastRun.blobsCopied }} 块，跳过 {{ row.lastRun.blobsSkipped }} 块</div>
              <div v-if="row.lastRun.error" class="error-summary" :title="row.lastRun.error">{{ row.lastRun.error }}</div>
            </template>
            <span v-else>—</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="220">
          <template #default="{ row }">
            <div class="target-actions">
              <el-button
                size="small"
                type="primary"
                text
                :loading="targetAction?.kind === 'run' && targetAction.id === row.id"
                :disabled="targetBusy"
                @click="runBackup(row)"
              >立即备份</el-button>
              <el-button size="small" text @click="openHistory(row)">运行历史</el-button>
              <el-button size="small" text :disabled="targetBusy" @click="openEditor(row)">编辑</el-button>
              <el-button
                size="small"
                text
                type="danger"
                :loading="targetAction?.kind === 'delete' && targetAction.id === row.id"
                :disabled="targetBusy"
                @click="deleteTarget(row)"
              >删除</el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card shadow="never">
      <template #header>
        <div class="toolbar">
          <h2>数据完整性巡检</h2>
          <el-button type="primary" :loading="scrubTriggering" @click="runScrub">立即巡检</el-button>
          <el-button :loading="scrubLoading" @click="loadScrubRuns">刷新</el-button>
        </div>
      </template>

      <el-table v-loading="scrubLoading" :data="scrubRuns" row-key="id" size="small" empty-text="暂无巡检记录">
        <el-table-column label="开始时间" width="176">
          <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
        </el-table-column>
        <el-table-column label="结束时间" width="176">
          <template #default="{ row }">{{ formatTime(row.finishedAt) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="runStatus(row.status).type" size="small">{{ runStatus(row.status).label }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="blobsChecked" label="已检块数" width="90" align="right" />
        <el-table-column prop="blobsMissing" label="缺失块数" width="90" align="right" />
        <el-table-column prop="blobsCorrupted" label="损坏块数" width="90" align="right" />
        <el-table-column label="异常详情" min-width="180">
          <template #default="{ row }">
            <div v-if="row.error" class="error-summary" :title="row.error">{{ row.error }}</div>
            <el-popover v-if="Object.keys(row.detail).length" trigger="click" width="min(420px, 90vw)">
              <pre class="scrub-detail">{{ JSON.stringify(row.detail, null, 2) }}</pre>
              <template #reference>
                <el-button type="primary" text size="small">查看详情</el-button>
              </template>
            </el-popover>
            <span v-else-if="!row.error">—</span>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-dialog
      v-model="editorOpen"
      :title="editingId ? '编辑备份目标' : '新建备份目标'"
      width="min(480px, 95vw)"
      :close-on-click-modal="false"
      :close-on-press-escape="!savingTarget"
      :show-close="!savingTarget"
    >
      <el-form label-width="130px" :disabled="savingTarget" @submit.prevent="saveTarget">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" />
        </el-form-item>
        <el-form-item label="路径" required>
          <el-input v-model="form.path" placeholder="服务器上的绝对路径" />
        </el-form-item>
        <el-form-item label="保留份数" required>
          <el-input-number v-model="form.retentionCount" :min="1" :max="MAX_TARGET_SETTING" :precision="0" />
        </el-form-item>
        <el-form-item label="备份间隔（小时）" required>
          <el-input-number v-model="form.intervalHours" :min="1" :max="MAX_TARGET_SETTING" :precision="0" />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.enabled" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="savingTarget" @click="editorOpen = false">取消</el-button>
        <el-button type="primary" :loading="savingTarget" @click="saveTarget">保存</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="historyOpen" :title="`运行历史 · ${historyTarget?.name ?? ''}`" size="min(960px, 100%)" append-to-body>
      <el-button class="history-refresh" :loading="historyLoading" @click="loadHistory">刷新</el-button>
      <el-table v-loading="historyLoading" :data="historyRuns" row-key="id" size="small" empty-text="暂无出站备份运行记录">
        <el-table-column label="开始时间" width="176">
          <template #default="{ row }">{{ formatTime(row.startedAt) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="runStatus(row.status).type" size="small">{{ runStatus(row.status).label }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="快照 ID" min-width="156" show-overflow-tooltip>
          <template #default="{ row }">{{ row.snapshotId ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="数据库大小" width="100" align="right">
          <template #default="{ row }">{{ sizeText(row.dbBytes) }}</template>
        </el-table-column>
        <el-table-column prop="blobsCopied" label="复制块数" width="80" align="right" />
        <el-table-column prop="blobsSkipped" label="跳过块数" width="80" align="right" />
        <el-table-column prop="prunedSnapshots" label="清理快照数" width="94" align="right" />
        <el-table-column label="错误" min-width="148" show-overflow-tooltip>
          <template #default="{ row }">{{ row.error || '—' }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<style scoped>
.outbound-backup {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 1.5rem;
}

.toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.5rem;
}

.toolbar h2 {
  margin: 0 0.5rem 0 0;
  font-size: 1rem;
  font-weight: 600;
}

.toolbar :deep(.el-button + .el-button) {
  margin-left: 0;
}

.target-actions {
  display: flex;
  gap: 0.25rem;
}

.target-actions .el-button {
  margin-left: 0;
  padding-inline: 0.25rem;
}

.error-summary {
  overflow: hidden;
  color: var(--el-color-danger);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.scrub-detail {
  max-height: 40vh;
  margin: 0;
  overflow: auto;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}

.history-refresh {
  margin-bottom: 0.75rem;
}
</style>
