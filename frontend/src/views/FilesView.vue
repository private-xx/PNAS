<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import * as nodesApi from '@/api/nodes'
import { errorMessage } from '@/api/http'
import { sizeText } from '@/utils/format'
import { useUploader } from '@/components/ChunkUploader'
import TransferDialog from '@/components/TransferDialog.vue'
import VersionDialog from '@/components/VersionDialog.vue'
import { labels, statuses, type BatchAction, type BatchResult } from '@/components/fileBatch'
import ShareDialog from '@/components/ShareDialog.vue'
import { isAccessLost, useFileLocation, type FileArea } from '@/components/useFileLocation'

const areas: Record<FileArea, string> = { home: '我的文件', shared: '共享给我', trash: '回收站' }
const {
  area, crumbs, current, nodes, loading, error, currentParentId, canCreate, uploadParentId,
  switchArea, openDir, goCrumb, backToEntry, reload,
} = useFileLocation()
const atSharedEntry = computed(() => area.value === 'shared' && !current.value)
const sharing = ref<nodesApi.NodeDto | null>(null)
const newDirName = ref('')
const fileInput = ref<HTMLInputElement | null>(null)
const dragActive = ref(false)
const historyNode = ref<nodesApi.NodeDto | null>(null)
const selected = ref<nodesApi.NodeDto[]>([])
const batch = ref<{ op: BatchAction; rows: nodesApi.NodeDto[] } | null>(null)
const lostResults = ref('')
const actions = computed<BatchAction[]>(() => area.value === 'trash'
  ? ['restore', 'permanent'] : atSharedEntry.value ? ['copy'] : ['move', 'copy', 'trash'])
const commonActions = computed(() => actions.value.filter(op => selected.value.every(row => allows(row, op))))

function allows(row: nodesApi.NodeDto, op: BatchAction) {
  return row.capabilities.includes(op.toUpperCase()) && (op !== 'permanent' || !!row.trashedAt)
}

function selectable(row: nodesApi.NodeDto) {
  return actions.value.some(op => allows(row, op))
}

function begin(op: BatchAction, rows: nodesApi.NodeDto[]) {
  if (!rows.length || !rows.every(row => allows(row, op))) return
  batch.value = { op, rows: [...rows] }
}

function batchLost(results: BatchResult[]) {
  void backToEntry()
  // 失权后仅按原顺序保留结果，不再显示名称、错误详情或重试入口。
  lostResults.value = results.map((row, i) => `第 ${i + 1} 项：${statuses[row.status]}`).join('；')
}

const { tasks, enqueue, retryTask, cancelTask, clearFinished } = useUploader(
  () => uploadParentId.value,
  parentId => { if (parentId === currentParentId.value) void reload() },
  (parentId, reason) => {
    if (parentId === currentParentId.value && isAccessLost(reason)) void backToEntry()
  },
  // 导航会替换路径数组；同一视图的刷新只更新数组内的目录能力。
  crumbs,
)

watch(crumbs, () => {
  newDirName.value = ''
  sharing.value = null
  historyNode.value = null
  batch.value = null
  lostResults.value = ''
  dragActive.value = false
}, { flush: 'sync' })
watch(nodes, () => { selected.value = [] })

function actionError(reason: unknown, fallback: string) {
  if (isAccessLost(reason)) void backToEntry()
  else ElMessage.error(errorMessage(reason, fallback))
}

async function createDir() {
  const parentId = currentParentId.value
  if (!parentId || !canCreate.value) return
  if (!newDirName.value.trim()) {
    ElMessage.warning('请输入目录名')
    return
  }
  const path = crumbs.value
  try {
    await nodesApi.createDir(parentId, newDirName.value.trim())
    if (path !== crumbs.value) return
    newDirName.value = ''
    await reload()
  } catch (reason) {
    if (path === crumbs.value) actionError(reason, '新建目录失败')
  }
}

async function rename(node: nodesApi.NodeDto) {
  const path = crumbs.value
  try {
    const { value } = await ElMessageBox.prompt('新的名称', '重命名', {
      inputValue: node.name,
      inputValidator: (v) => (v && v.trim() ? true : '名称不能为空'),
    })
    if (path !== crumbs.value) return
    await nodesApi.renameNode(node.id, value.trim())
    if (path === crumbs.value) await reload()
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      if (path === crumbs.value) actionError(error, '重命名失败')
    }
  }
}

function pickFiles() {
  fileInput.value?.click()
}

function onFilesPicked(event: Event) {
  const input = event.target as HTMLInputElement
  if (input.files?.length) {
    void enqueue(input.files)
    input.value = ''
  }
}

async function onDrop(event: DragEvent) {
  dragActive.value = false
  const files = event.dataTransfer?.files
  if (files?.length) {
    await enqueue(files)
  }
}

onMounted(reload)
</script>

<template>
  <div class="files">
    <div class="toolbar">
      <el-button-group>
        <el-button
          v-for="(label, key) in areas" :key="key" :type="area === key ? 'primary' : 'default'"
          :aria-pressed="area === key" @click="switchArea(key)"
        >{{ label }}</el-button>
      </el-button-group>
      <el-button text @click="reload">刷新</el-button>
    </div>
    <el-breadcrumb v-if="crumbs.length" separator="/">
      <el-breadcrumb-item>
        <button class="path" @click="goCrumb(-1)">{{ areas[area] }}</button>
      </el-breadcrumb-item>
      <el-breadcrumb-item v-for="(c, i) in crumbs" :key="c.id">
        <button class="path" @click="goCrumb(i)">
          {{ c.name }}<span v-if="area === 'shared' && i === 0">（来自{{ c.ownerDisplayName }}）</span>
        </button>
      </el-breadcrumb-item>
    </el-breadcrumb>
    <el-alert v-if="error" :title="error" type="warning" :closable="false" />
    <p v-if="area === 'shared' && current" class="owner">
      <template v-if="canCreate || uploadParentId">
        新增内容归{{ current.ownerDisplayName }}所有，覆盖已有文件不改变所有权。
      </template>
      <template v-else-if="!loading">只读目录 · 所有者：{{ current.ownerDisplayName }}</template>
    </p>
    <div v-if="canCreate || uploadParentId" class="actions">
      <template v-if="canCreate">
        <el-input v-model="newDirName" placeholder="新目录名" class="new-dir" @keyup.enter="createDir" />
        <el-button @click="createDir">新建目录</el-button>
      </template>
      <el-button v-if="uploadParentId" type="primary" @click="pickFiles">上传文件</el-button>
    </div>
    <div
      v-if="uploadParentId"
      class="dropzone"
      :class="{ active: dragActive }"
      @dragover.prevent="dragActive = true"
      @dragleave.prevent="dragActive = false"
      @drop.prevent="onDrop"
    >
      拖拽文件到此处上传（支持断点续传，分块 4 MiB）
      <input ref="fileInput" type="file" multiple hidden @change="onFilesPicked" />
    </div>

    <el-alert v-if="lostResults" :title="lostResults" type="info" @close="lostResults = ''" />
    <div v-if="selected.length" class="actions">
      已选 {{ selected.length }} 项
      <el-button v-for="op in commonActions" :key="op" :type="op === 'permanent' ? 'danger' : 'default'"
        @click="begin(op, selected)">批量{{ labels[op] }}</el-button>
      <span v-if="!commonActions.length">所选项没有共同操作</span>
    </div>
    <el-table v-loading="loading" :data="nodes" size="small" @selection-change="selected = $event" :empty-text="atSharedEntry ? '暂无共享目录' : '这里什么都没有'">
      <el-table-column v-if="nodes.some(selectable)" type="selection" width="36" :selectable="selectable" />
      <el-table-column label="名称" min-width="120">
        <template #default="{ row }">
          <div class="filename">
            <span aria-hidden="true">{{ row.kind === 'DIR' ? '📁' : '📄' }}</span>
            <button v-if="row.kind === 'DIR' && area !== 'trash' && row.capabilities.includes('READ')" class="path" @click="openDir(row)">
              {{ row.name }}
            </button>
            <span v-else>{{ row.name }}</span>
          </div>
          <div v-if="atSharedEntry" class="meta">
            来自{{ row.ownerDisplayName }}
          </div>
          <div v-else class="meta">
            <span v-if="row.kind === 'FILE'">{{ sizeText(row.sizeBytes) }} · </span>
            <span v-if="row.updatedAt">{{ new Date(row.updatedAt).toLocaleString() }}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column :label="atSharedEntry ? '目录权限' : '操作'" width="140" align="right">
        <template #default="{ row }">
          <div v-if="atSharedEntry" class="row-actions">
            <el-tag v-if="row.capabilities.includes('CREATE')" size="small">可新建</el-tag>
            <el-tag v-if="row.capabilities.includes('UPLOAD')" size="small">可上传</el-tag>
            <el-tag v-if="!row.capabilities.includes('CREATE') && !row.capabilities.includes('UPLOAD')" size="small" type="info">只读</el-tag>
            <el-button v-if="allows(row, 'copy')" text @click="begin('copy', [row])">复制</el-button>
          </div>
          <div v-else-if="area === 'trash'" class="row-actions">
            <el-button v-if="allows(row, 'restore')" type="primary" text @click="begin('restore', [row])">恢复</el-button>
            <el-button v-if="allows(row, 'permanent')" type="danger" text @click="begin('permanent', [row])">永久删除</el-button>
          </div>
          <div v-else class="row-actions">
            <el-button v-if="row.kind === 'FILE' && row.capabilities.includes('READ')" text tag="a" :href="nodesApi.contentUrl(row.id)">
              下载
            </el-button>
            <el-button v-if="row.kind === 'DIR' && row.capabilities.includes('SHARE')" text type="primary" @click="sharing = row">共享</el-button>
            <el-dropdown
              v-if="['HISTORY', 'RENAME', 'MOVE', 'COPY', 'TRASH'].some(action => row.capabilities.includes(action))"
              trigger="click" placement="bottom-end"
            >
              <el-button text>更多</el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item v-if="row.capabilities.includes('HISTORY')" @click="historyNode = row">版本</el-dropdown-item>
                  <el-dropdown-item v-if="row.capabilities.includes('RENAME')" @click="rename(row)">重命名</el-dropdown-item>
                  <el-dropdown-item v-for="op in actions.filter(action => allows(row, action))" :key="op"
                    @click="begin(op, [row])">{{ labels[op] }}</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </div>
        </template>
      </el-table-column>
    </el-table>
    <VersionDialog v-if="historyNode" :key="historyNode.id" :node="historyNode"
      @close="historyNode = null" @changed="reload" @lost="backToEntry" />
    <TransferDialog v-if="batch" :rows="batch.rows" :op="batch.op" :source-area="area" :source-path="crumbs"
      @close="batch = null" @changed="reload" @lost="batchLost" @source-lost="backToEntry" />
    <ShareDialog v-if="sharing" :node="sharing" @close="sharing = null" @lost="backToEntry" />

    <div v-if="tasks.length" class="uploads">
      <div class="uploads-title">
        上传队列
        <el-button size="small" text @click="clearFinished">清理已完成</el-button>
      </div>
      <div v-for="task in tasks" :key="task.id" class="upload-item">
        <span class="name">{{ task.file.name }}</span>
        <el-progress :percentage="task.progress" :status="task.status === 'error' ? 'exception' : undefined" />
        <span class="status">
          {{ task.message || (task.status === 'done' ? '完成' : task.status === 'pending' ? '等待中' : '上传中') }}
        </span>
        <el-button v-if="task.status === 'error'" size="small" text type="primary" @click="retryTask(task.id)">
          重试
        </el-button>
        <el-button
          v-if="task.status === 'error' || task.status === 'uploading' || task.status === 'pending'"
          size="small"
          text
          type="danger"
          @click="cancelTask(task.id)"
        >
          取消
        </el-button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.files {
  padding: 1rem;
  max-width: 100%;
  overflow-x: auto;
}
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.5rem;
  flex-wrap: wrap;
  margin-bottom: 0.75rem;
}
.actions {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  flex-wrap: wrap;
  margin-bottom: 0.75rem;
}
.actions .el-button { margin-left: 0; }
.el-breadcrumb, .el-alert { margin-bottom: 0.75rem; }
.el-breadcrumb__item { max-width: 100%; }
.path {
  cursor: pointer;
  border: none;
  padding: 0.35rem 0;
  text-align: left;
  background: transparent;
  color: var(--el-color-primary);
  font: inherit;
  overflow-wrap: anywhere;
}
.filename, .row-actions {
  display: flex;
  align-items: center;
}
.filename { gap: 0.35rem; font-size: 0.9rem; }
.filename > *, .meta, .owner { overflow-wrap: anywhere; min-width: 0; }
.row-actions { justify-content: flex-end; flex-wrap: wrap; gap: 0.25rem; }
.row-actions .el-button { margin-left: 0; }
.owner, .meta { color: var(--el-text-color-regular); }
.owner { font-size: 0.9rem; }
.meta { margin-left: 1.5rem; }
.new-dir {
  width: 140px;
}
.dropzone {
  border: 1px dashed #c0c4cc;
  border-radius: 6px;
  padding: 1rem;
  text-align: center;
  color: #909399;
  margin-bottom: 0.75rem;
}
.dropzone.active {
  border-color: #409eff;
  color: #409eff;
}
.uploads {
  margin-top: 1rem;
}
.uploads-title {
  font-weight: 600;
  margin-bottom: 0.4rem;
}
.upload-item {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(120px, 2fr) minmax(0, 1fr) auto auto;
  gap: 0.75rem;
  align-items: center;
  padding: 0.25rem 0;
}
.name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.status {
  overflow-wrap: anywhere;
  color: #909399;
  font-size: 0.85rem;
}
@media (max-width: 600px) {
  .files { padding: 0.75rem; }
  .toolbar .el-button, .actions .el-button { padding: 0 0.6rem; }
  .new-dir { flex: 1; min-width: 110px; }
  .dropzone { padding: 0.6rem; font-size: 0.8rem; }
  .upload-item { grid-template-columns: minmax(0, 1fr) auto auto; gap: 0.25rem; }
  .upload-item .name, .upload-item .el-progress { grid-column: 1 / -1; }
}
</style>
