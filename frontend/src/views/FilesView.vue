<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteLeave, useRouter, type RouteLocationNormalized } from 'vue-router'
import { ElMessage } from 'element-plus'
import * as nodesApi from '@/api/nodes'
import { errorMessage } from '@/api/http'
import { useSessionStore } from '@/stores/session'
import Icon from '@/ui/Icon.vue'
import PageTools from '@/ui/PageTools.vue'
import { useNavigation } from '@/ui/navigation'
import { listTimeline, type TimelineItem } from '@/api/media'
import FileBrowser from '@/components/files/FileBrowser.vue'
import QuickLook from '@/components/files/QuickLook.vue'
import { matchThumbs, mediaCandidate, type CommandItem, type FileCommand } from '@/components/files/presentation'
import UploadQueue from '@/components/files/UploadQueue.vue'
import { useUploader } from '@/components/ChunkUploader'
import TransferDialog from '@/components/TransferDialog.vue'
import VersionDialog from '@/components/VersionDialog.vue'
import { labels, statuses, type BatchAction, type BatchResult } from '@/components/fileBatch'
import ShareDialog from '@/components/ShareDialog.vue'
import { isAccessLost, useFileLocation, type FileArea } from '@/components/useFileLocation'

const areas: Record<FileArea, string> = { home: '我的文件', shared: '共享给我', trash: '回收站' }
const {
  area, crumbs, current, nodes, loading, ready, loadFailed, error, currentParentId, canCreate, uploadParentId,
  switchArea, openDir, goCrumb, backToEntry, reload, canBack, canForward, back, forward,
} = useFileLocation()
const navigation = useNavigation()
const session = useSessionStore()
const generation = session.generation
let disposed = false
const active = () => !disposed && session.generation === generation
const atSharedEntry = computed(() => area.value === 'shared' && !current.value)
const sharing = ref<nodesApi.NodeDto | null>(null)
const editing = ref(false)
const renaming = ref<nodesApi.NodeDto>()
const name = ref('')
const saving = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)
const dragActive = ref(false)
const historyNode = ref<nodesApi.NodeDto | null>(null)
const atHome = computed(() => area.value === 'home' && !current.value)
const query = ref('')
const selectedIds = ref(new Set<string>())
const selected = computed(() => nodes.value.filter(row => selectedIds.value.has(row.id)))
const looking = ref<nodesApi.NodeDto>()
const thumbs = shallowRef(new Map<string, TimelineItem>())
const batch = ref<{
  op: BatchAction; rows: nodesApi.NodeDto[]; started: boolean
  invalidSources: Set<string>; sourceRevoked: boolean
} | null>(null)
const lostResults = ref('')
const dialogBusy = ref(false)
const busy = computed(() => dialogBusy.value || saving.value)

// 单项菜单、勾选、批量栏和提交前复核共用这一份命令，不在视图里另猜权限。
function commands(row: nodesApi.NodeDto) {
  const items: CommandItem[] = []
  const has = (right: string) => row.capabilities.includes(right)
  if (area.value === 'trash') {
    if (has('RESTORE')) items.push({ action: 'restore', label: labels.restore })
    if (has('PERMANENT') && row.trashedAt) items.push({ action: 'permanent', label: labels.permanent })
    return items
  }
  if (!atSharedEntry.value) {
    if (row.kind === 'FILE' && has('READ')) items.push({ action: 'download', label: '下载' })
    if (row.kind === 'DIR' && has('SHARE')) items.push({ action: 'share', label: '共享' })
    if (row.kind === 'FILE' && has('HISTORY')) items.push({ action: 'history', label: '版本' })
    if (has('RENAME')) items.push({ action: 'rename', label: '重命名' })
    if (has('MOVE')) items.push({ action: 'move', label: labels.move })
  }
  if (has('COPY')) items.push({ action: 'copy', label: labels.copy })
  if (!atSharedEntry.value && has('TRASH')) items.push({ action: 'trash', label: labels.trash })
  return items
}
function allows(row: nodesApi.NodeDto, action: FileCommand) {
  return commands(row).some(item => item.action === action)
}
function batchCommand(item: CommandItem): item is CommandItem & { action: BatchAction } {
  return Object.hasOwn(labels, item.action)
}
const commonActions = computed(() => {
  const [first, ...others] = selected.value
  return first ? commands(first).filter(batchCommand).filter(({ action }) => others.every(row => allows(row, action))) : []
})
function selectable(row: nodesApi.NodeDto) {
  return commands(row).some(batchCommand)
}
function begin(op: BatchAction, rows: nodesApi.NodeDto[]) {
  if (!active() || busy.value || batch.value || !ready.value || !rows.length || !rows.every(row => allows(row, op))) return
  batch.value = { op, rows: [...rows], started: false, invalidSources: new Set(), sourceRevoked: false }
}
function batchBusy(value: boolean) {
  if (!batch.value) return
  if (value) batch.value.started = true
  dialogBusy.value = value
}

function batchLost(results: BatchResult[]) {
  if (!active() || !batch.value) return
  const alreadyReturned = batch.value.sourceRevoked
  clearOperations()
  if (!alreadyReturned) void backToEntry()
  // 失权后仅按原顺序保留结果，不再显示名称、错误详情或重试入口。
  lostResults.value = results.map((row, i) => `第 ${i + 1} 项：${statuses[row.status]}`).join('；')
}

// 确认时立即封住旧队列；导航未成功时创建新队列，绝不重新启动旧 worker。
const router = useRouter()
type Departure = RouteLocationNormalized | 'logout'
const leaving = shallowRef<Departure>()
// 目标页面加载期间，已发出的提交仍可能结算。仅在导航未成功时补做一次目录复核。
let deferredRefresh: 'reload' | 'lost' | undefined
function onReceipt(parentId: string, result: 'reload' | 'lost') {
  if (!active() || parentId !== currentParentId.value) return
  if (leaving.value) {
    if (deferredRefresh !== 'lost') deferredRefresh = result
    return
  }
  if (result === 'lost') void backToEntry()
  else void reload()
}
function createUploader() {
  return useUploader(
    () => uploadParentId.value,
    parentId => onReceipt(parentId, 'reload'),
    (parentId, reason) => { if (isAccessLost(reason)) onReceipt(parentId, 'lost') },
    crumbs,
  )
}
const uploader = shallowRef(createUploader())
const tasks = computed(() => uploader.value.tasks.value)
const hasPending = computed(() => uploader.value.hasPending.value)
const picker = ref<HTMLDialogElement>()
const leaveDialog = ref<HTMLDialogElement>()
const pendingLeave = shallowRef<{ target: Departure; resolve: (leave: boolean) => void }>()

function answer(leave: boolean) {
  const pending = pendingLeave.value
  if (!pending) return
  pendingLeave.value = undefined
  if (leave && active() && !busy.value) {
    leaving.value = pending.target
    void uploader.value.interrupt()
  } else leaveDialog.value?.close()
  pending.resolve(!!leaving.value)
}

function confirmLeave(target: Departure) {
  if (!active()) return true
  if (busy.value) return false
  if (leaving.value) {
    // 守卫重定向仍属于同一次已同意的离页。
    return target !== 'logout' && target.redirectedFrom === leaving.value
  }
  if (!hasPending.value) return true
  return new Promise<boolean>(resolve => {
    // 连续后退只保留最后一次导航，不叠加弹窗。
    pendingLeave.value?.resolve(false)
    pendingLeave.value = { target, resolve }
    leaveDialog.value?.showModal()
  })
}

function restore(to: RouteLocationNormalized, cancelled = false) {
  if (!active() || !leaving.value || (leaving.value !== to && leaving.value !== to.redirectedFrom)) return
  leaving.value = undefined
  uploader.value = createUploader()
  if (deferredRefresh === 'lost') void backToEntry()
  else if (deferredRefresh === 'reload') void reload()
  deferredRefresh = undefined
  leaveDialog.value?.close()
  if (cancelled) ElMessage.warning('导航已取消，上传已中断，请重新选择文件')
}
onBeforeRouteLeave(to => confirmLeave(to))
navigation.beforeLogout = () => confirmLeave('logout')
const removeError = router.onError((_, to) => restore(to))
const removeAfter = router.afterEach((to, _, failure) => { if (failure) restore(to, true) })

const preventLeave = computed(() => active() && (busy.value || hasPending.value))
function beforeUnload(event: BeforeUnloadEvent) {
  if (!preventLeave.value) return
  event.preventDefault()
  event.returnValue = true
}
watch(preventLeave, (pending, _, cleanup) => {
  if (!pending) return
  window.addEventListener('beforeunload', beforeUnload)
  cleanup(() => window.removeEventListener('beforeunload', beforeUnload))
}, { flush: 'sync' })
onBeforeUnmount(() => {
  disposed = true
  navigation.beforeLogout = undefined
  removeError()
  removeAfter()
  answer(false)
  void uploader.value.interrupt()
})

function clearOperations() {
  sharing.value = null
  historyNode.value = null
  batch.value = null
  dialogBusy.value = false
}
watch(crumbs, () => {
  picker.value?.close()
  query.value = ''
  editing.value = false
  // 后台刷新强制回退可能早于或晚于当前项回执，先保留控制器，交由弹窗脱敏结算。
  if (batch.value?.started && (dialogBusy.value || loading.value)) batch.value.sourceRevoked = true
  else clearOperations()
  lostResults.value = ''
  dragActive.value = false
}, { flush: 'sync' })
watch([query, nodes], () => {
  selectedIds.value = new Set()
  looking.value = undefined
}, { flush: 'sync' })

// 上传可在弹窗背后刷新同一目录。复核待操作对象，但不因成功项已移出而清空批次结果。
watch([loading, nodes], () => {
  if (!active() || loading.value) return
  const pending = batch.value
  if (!sharing.value && !historyNode.value && !pending) return
  if (pending?.started && (pending.sourceRevoked || (pending.op !== 'move' && pending.op !== 'copy'))) return
  const latest = new Map(nodes.value.map(row => [row.id, row]))
  function valid(row: nodesApi.NodeDto, action: FileCommand) {
    const item = latest.get(row.id)
    return item && item.name === row.name && item.trashedAt === row.trashedAt && allows(item, action)
      && (action !== 'history' || !row.capabilities.includes('ROLLBACK') || item.capabilities.includes('ROLLBACK'))
  }
  if (pending?.started) {
    if (loadFailed.value) return // 网络错误不等于撤权，核实成功前禁止重试。
    // 刷新可能先于操作回执。由弹窗结合最终结果排除已成功移出的源。
    for (const row of pending.rows) {
      if (!valid(row, pending.op)) pending.invalidSources.add(row.id)
    }
    return
  }
  if ((sharing.value && !valid(sharing.value, 'share')) || (historyNode.value && !valid(historyNode.value, 'history'))
    || (pending && !pending.rows.every(row => valid(row, pending.op)))) {
    clearOperations()
    ElMessage.warning(ready.value ? '文件已变更或权限已失效，请重新选择' : '无法核实文件权限，请刷新后重新选择')
  }
})

// T3 每次加载（含刷新）都替换列表引用。只以它为请求边界，不跟随排序、过滤或布局变化。
watch(nodes, async rows => {
  thumbs.value = new Map()
  if (!atHome.value || !ready.value || !rows.some(mediaCandidate)) return
  try {
    const media = await listTimeline({ limit: 60 })
    if (active() && rows === nodes.value) thumbs.value = matchThumbs(rows, media)
  } catch {
    // 封面不可用不影响已授权的目录内容。
  }
}, { flush: 'post' })

function open(row: nodesApi.NodeDto) {
  if (!active() || busy.value || !nodes.value.includes(row) || (area.value === 'trash' && row.kind === 'DIR')) return
  if (row.kind === 'DIR') void openDir(row)
  else looking.value = row
}
function command(action: FileCommand, row: nodesApi.NodeDto) {
  if (!active() || busy.value || !nodes.value.includes(row) || !allows(row, action)) return
  switch (action) {
    case 'share': sharing.value = row; break
    case 'history': historyNode.value = row; break
    case 'rename': edit(row); break
    case 'download': {
      const link = document.createElement('a')
      link.href = nodesApi.contentUrl(row.id)
      link.download = row.name
      link.click()
      break
    }
    default: begin(action, [row])
  }
}

function edit(row?: nodesApi.NodeDto) {
  renaming.value = row
  name.value = row?.name ?? ''
  editing.value = true
}
function canEditName() {
  const row = renaming.value
  return row ? nodes.value.some(item => item.id === row.id && item.name === row.name && item.capabilities.includes('RENAME')) : canCreate.value
}
// 上传完成也会刷新当前目录；等新列表就绪后再核实弹窗的目标。
watch([loading, ready, nodes, saving], () => {
  if (!active() || !editing.value || loading.value || !ready.value || saving.value || canEditName()) return
  editing.value = false
  renaming.value = undefined
  name.value = ''
  ElMessage.warning('文件已变更或权限已失效，请重新选择')
}, { flush: 'post' })
async function saveName() {
  const parent = currentParentId.value
  const row = renaming.value
  const value = name.value.trim()
  if (!active() || saving.value || !ready.value || !parent || !value) return
  if (!editing.value || !canEditName()) return
  const path = crumbs.value
  saving.value = true
  try {
    if (row) await nodesApi.renameNode(row.id, value)
    else await nodesApi.createDir(parent, value)
    if (!active() || path !== crumbs.value) return
    editing.value = false
    await reload()
  } catch (reason) {
    if (!active() || path !== crumbs.value) return
    if (isAccessLost(reason)) void backToEntry()
    else ElMessage.error(errorMessage(reason, row ? '重命名失败' : '新建目录失败'))
  } finally {
    saving.value = false
  }
}

function addFiles(files?: FileList | null) {
  if (!active() || !uploadParentId.value || !files?.length) return
  picker.value?.close()
  void uploader.value.enqueue(files)
}

function onFilesPicked(event: Event) {
  const input = event.target as HTMLInputElement
  addFiles(input.files)
  input.value = ''
}

function onDragOver(event: DragEvent) {
  dragActive.value = !!uploadParentId.value && !!event.dataTransfer?.types.includes('Files')
}

function onDrop(event: DragEvent) {
  dragActive.value = false
  addFiles(event.dataTransfer?.files)
}

watch(area, next => { navigation.area.value = next }, { flush: 'sync' })
watch(navigation.entryId, () => {
  const next = navigation.takeEntry()
  if (busy.value) navigation.area.value = area.value
  else if (active()) void switchArea(next)
}, { immediate: true })
</script>

<template>
  <PageTools>
    <template #path>
      <nav class="location" aria-label="文件路径">
        <div class="arrows">
          <button aria-label="后退" :disabled="!canBack || loading || busy" @click="back"><Icon name="ChevronLeft" /></button>
          <button aria-label="前进" :disabled="!canForward || loading || busy" @click="forward"><Icon name="ChevronRight" /></button>
        </div>
        <button class="up" aria-label="返回上级" :disabled="!current || loading || busy" @click="goCrumb(crumbs.length - 2)">
          <Icon name="ChevronLeft" />
        </button>
        <div v-if="current" class="ancestors">
          <button :disabled="busy" @click="goCrumb(-1)">{{ areas[area] }}</button>
          <template v-for="(c, i) in crumbs.slice(0, -1)" :key="c.id">
            <Icon name="ChevronRight" />
            <button :title="c.name" :disabled="busy" @click="goCrumb(i)">{{ c.name }}</button>
          </template>
          <Icon name="ChevronRight" />
        </div>
        <div v-else-if="atHome" class="ancestors">个人空间<Icon name="ChevronRight" /></div>
        <span aria-current="page" :title="current?.name">{{ current?.name ?? areas[area] }}</span>
      </nav>
    </template>
    <template #search>
      <input v-model="query" type="search" aria-label="搜索文件" autocomplete="off"
        :placeholder="atSharedEntry ? '搜索共享目录' : area === 'trash' ? '搜索回收站' : '搜索当前目录'" />
    </template>
  </PageTools>
  <div class="files" @dragover.prevent="onDragOver" @dragleave.self="dragActive = false" @drop.prevent="onDrop">
    <header class="headline">
      <h1 :title="current?.name">{{ current?.name ?? areas[area] }}</h1>
      <button v-if="!error || ready" class="refresh" aria-label="刷新目录" title="刷新目录" :disabled="loading || busy" @click="reload">
        <Icon name="RotateCcw" />
      </button>
      <div class="tools">
        <button v-if="canCreate" aria-label="新建目录" @click="edit()"><Icon name="FolderPlus" />新建</button>
        <button v-if="uploadParentId" class="primary" aria-label="上传文件" @click="picker?.showModal()"><Icon name="ArrowUpFromLine" />上传</button>
      </div>
    </header>
    <input v-if="uploadParentId" ref="fileInput" type="file" multiple hidden @change="onFilesPicked" />
    <dialog v-if="uploadParentId" ref="picker" class="upload-dialog" aria-label="上传文件" @close="dragActive = false"
      @dragleave="dragActive = false">
      <header>
        <h2>上传文件</h2>
        <button class="close" aria-label="关闭" @click="picker?.close()"><Icon name="X" /></button>
      </header>
      <button autofocus class="drop" :class="{ highlight: dragActive }" aria-label="选择文件" @click="fileInput?.click()">
        <Icon name="CloudUpload" /><span>选择文件</span><small>也可以把文件拖到这里</small>
      </button>
      <p>位置：{{ current?.name ?? areas[area] }}</p>
    </dialog>
    <div v-if="dragActive && uploadParentId && !picker?.open" class="dropzone" @dragleave="dragActive = false">
      松开以上传到「{{ current?.name ?? areas[area] }}」
    </div>
    <dialog ref="leaveDialog" class="upload-dialog" aria-labelledby="leave-title" aria-describedby="leave-note"
      @cancel.prevent="answer(false)">
      <h2 id="leave-title">{{ (leaving ?? pendingLeave?.target) === 'logout' ? '中断上传并退出？' : '中断上传并离开？' }}</h2>
      <p v-if="leaving" id="leave-note" role="status">上传已中断，正在离开…</p>
      <p v-else id="leave-note">离开后会停止上传。回到原目录重新选择相同文件，可以从已上传的分块继续。已提交的文件仍可能完成上传。</p>
      <footer v-if="!leaving">
        <button autofocus @click="answer(false)">留在此页</button>
        <button class="interrupt" @click="answer(true)">{{ pendingLeave?.target === 'logout' ? '中断并退出' : '中断并离开' }}</button>
      </footer>
    </dialog>
    <div v-if="error" class="notice" role="alert">
      {{ error }}<el-button v-if="!ready && !loading" @click="reload">重试</el-button>
    </div>
    <p v-if="area === 'shared' && current && ready" class="owner">
      <template v-if="canCreate || uploadParentId">
        新增内容归{{ current.ownerDisplayName }}所有，覆盖已有文件不改变所有权。
      </template>
      <template v-else>只读目录 · 所有者：{{ current.ownerDisplayName }}</template>
    </p>
    <el-alert v-if="lostResults" :title="lostResults" type="info" @close="lostResults = ''" />
    <p v-if="loading" class="loading" role="status">正在加载…</p>
    <FileBrowser v-model:selected="selectedIds" :rows="nodes" :query="query" :home="atHome" :ready="ready"
      :shared-entry="atSharedEntry" :trash="area === 'trash'" :thumbs="thumbs" :selectable="selectable"
      :commands="commands" @open="open" @command="command">
      <template #actions>
        <el-button v-for="{ action, label } in commonActions" :key="action" :type="action === 'permanent' ? 'danger' : 'default'"
          @click="begin(action, selected)">批量{{ label }}</el-button>
        <span v-if="!commonActions.length">所选项没有共同操作</span>
      </template>
    </FileBrowser>
    <QuickLook v-if="looking" :node="looking" :thumb="thumbs.get(looking.id)" :downloadable="allows(looking, 'download')"
      @close="looking = undefined" @lost="reload" />
    <el-dialog class="file-operation" v-model="editing" :title="renaming ? '重命名' : '新建目录'" width="min(420px, 92vw)" align-center
      :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving" destroy-on-close>
      <form @submit.prevent="saveName">
        <el-input v-model="name" :placeholder="renaming ? '新的名称' : '新目录名'" aria-label="名称" :disabled="saving" />
        <div class="edit-actions">
          <el-button :disabled="saving" @click="editing = false">取消</el-button>
          <el-button type="primary" native-type="submit" :loading="saving" :disabled="!name.trim() || !ready">{{ renaming ? '保存' : '创建' }}</el-button>
        </div>
      </form>
    </el-dialog>
    <VersionDialog v-if="historyNode" :key="historyNode.id" :node="historyNode" :source-ready="ready"
      @busy-change="dialogBusy = $event" @close="historyNode = null" @changed="reload" @lost="backToEntry" />
    <TransferDialog v-if="batch" :rows="batch.rows" :op="batch.op" :source-area="area" :source-path="crumbs"
      :source-ready="ready" :source-failed="loadFailed" :invalid-sources="batch.invalidSources" :source-revoked="batch.sourceRevoked"
      @busy-change="batchBusy" @close="batch = null" @changed="reload" @lost="batchLost" @source-lost="backToEntry" />
    <ShareDialog v-if="sharing" :node="sharing" :source-ready="ready"
      @busy-change="dialogBusy = $event" @close="sharing = null" @lost="backToEntry" />

    <UploadQueue v-if="tasks.length" :tasks="tasks" @retry="uploader.retryTask" @cancel="uploader.cancelTask" @clear="uploader.clearFinished" />
  </div>
</template>

<style scoped>
.location, .arrows, .ancestors {
  display: flex;
  align-items: center;
  min-width: 0;
}
.location { gap: 9px; font-size: 13px; font-weight: 500; color: var(--deep); }
.location button {
  display: grid;
  place-items: center;
  border: none;
  background: none;
  color: var(--sub);
  padding: 0;
  font: inherit;
  cursor: pointer;
  transition: background var(--duration), color var(--duration);
}
.location button:disabled { opacity: .4; cursor: default; }
.location button:enabled:hover { color: var(--active-text); }
.arrows { flex: none; gap: 3px; margin: 0 3px 0 -9px; }
.arrows button { width: 36px; height: 36px; border-radius: 10px; }
.arrows button:enabled:hover { background: var(--soft); }
.arrows svg, .up svg { width: 19px; height: 19px; stroke-width: 2.1; }
.ancestors { gap: 9px; overflow-x: auto; scrollbar-width: thin; }
.ancestors svg { flex: none; width: 14px; height: 14px; color: var(--faint); }
.ancestors button, .location span {
  display: block;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.ancestors button { flex: none; max-width: 14em; height: 36px; outline-offset: -2px; }
.ancestors + span { flex: none; max-width: 50%; }
.location .up { display: none; }
@media (max-width: 740px) {
  .arrows, .ancestors { display: none; }
  .location { gap: 0; }
  .location .up { display: grid; flex: none; width: 44px; height: 44px; }
  .ancestors + span { flex: 0 1 auto; max-width: none; }
}
.files { min-height: 66vh; }
.headline, .tools, .headline button { display: flex; align-items: center; gap: 10px; }
h1 { margin: 0; font-size: 30px; letter-spacing: -.035em; line-height: 38px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.tools { margin-left: auto; flex: none; }
.headline button {
  justify-content: center; gap: 7px; padding: 0 15px; height: 36px; border-radius: 11px; border: none; color: inherit;
  background: var(--soft); font: inherit; font-weight: 550; cursor: pointer; transition: filter var(--duration);
}
.headline button:hover { filter: brightness(.94); }
.headline .primary { background: #0671e4; color: white; box-shadow: 0 2px 4px #097cfa24; }
.headline .refresh { width: 36px; padding: 0; flex: none; background: transparent; color: var(--sub); }
.headline .refresh:hover { background: var(--soft); }
.headline svg { width: 17px; height: 17px; }
.owner, .notice { margin: 18px 0 0; overflow-wrap: anywhere; color: var(--sub); }
.notice { padding: 12px; border-radius: 12px; background: var(--soft); display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.loading { text-align: center; color: var(--sub); padding: 12vh 0; }
.edit-actions { margin-top: 22px; text-align: right; }
.dropzone {
  position: fixed; inset: 12px; z-index: 25; display: grid; place-items: center; border: 2px dashed var(--accent);
  border-radius: 20px; background: var(--panel); color: var(--active-text); font-size: 20px;
  padding: 24px; text-align: center; overflow-wrap: anywhere;
}
.upload-dialog {
  width: min(395px, 92vw); max-height: 92dvh; overflow: auto; padding: 26px; border: 1px solid var(--line);
  border-radius: 23px; background: var(--panel); color: var(--ink); backdrop-filter: blur(38px) saturate(170%);
  box-shadow: 0 14px 50px #091b3925, 0 2px 8px #0b21370c;
}
.upload-dialog::backdrop { background: #10162442; backdrop-filter: blur(6px); }
.upload-dialog header, .upload-dialog footer { display: flex; align-items: center; justify-content: space-between; }
.upload-dialog header { margin-bottom: 16px; }
.upload-dialog h2 { font-size: 20px; margin: 0; }
.upload-dialog p { font-size: 13px; line-height: 1.7; color: var(--sub); margin: 15px 0 0; overflow-wrap: anywhere; }
.upload-dialog button {
  display: flex; justify-content: center; align-items: center; border: none; border-radius: 11px; background: var(--soft);
  font: inherit; font-weight: 550; cursor: pointer; min-height: 36px; padding: 0 15px; color: inherit;
}
.upload-dialog button:hover { filter: brightness(.94); }
.upload-dialog .close { background: none; padding: 0; width: 44px; height: 44px; margin: -10px; color: var(--sub); }
.upload-dialog .drop {
  flex-direction: column; gap: 10px; width: 100%; min-height: 150px; border-radius: 16px;
  color: var(--active-text); border: 1.5px dashed #859ab888; background: var(--hover);
}
.upload-dialog .highlight { background: var(--active); }
.drop svg { width: 32px; height: 32px; }
.drop small { font-size: 13px; font-weight: 400; color: var(--sub); }
.upload-dialog footer { margin-top: 24px; justify-content: flex-end; gap: 9px; flex-wrap: wrap; }
.upload-dialog .interrupt { color: white; background: #c43932; }
@media (max-width: 740px) {
  .headline { gap: 0; }
  h1 { font-size: 26px; line-height: 34px; }
  .tools { gap: 7px; }
  .headline button { position: relative; height: 34px; font-size: 13px; padding: 0 12px; }
  .headline button::after { content: ''; position: absolute; inset: -5px 0; }
  .headline .refresh { width: 44px; }
  .headline svg { width: 16px; height: 16px; }
  .el-button { min-height: 44px; margin-left: 0; }
  .upload-dialog button { min-height: 44px; }
}
@media (max-width: 380px) {
  h1 { font-size: 23px; }
  .headline button { padding-inline: 9px; }
}
</style>

<!-- 共享、版本、批处理和名称编辑统一使用此样式，包括传送到 body 的弹层。 -->
<style>
.el-dialog.file-operation {
  --el-dialog-padding-primary: 24px;
  --el-dialog-bg-color: var(--card);
  --el-dialog-border-radius: 22px;
  --el-dialog-box-shadow: 0 14px 50px #091b3925, 0 2px 8px #0b21370c;
  max-height: 90dvh; display: flex; flex-direction: column; border: 1px solid var(--line);
}
@supports (backdrop-filter: blur(1px)) {
  .el-dialog.file-operation { --el-dialog-bg-color: var(--panel); backdrop-filter: blur(38px) saturate(170%); }
}
.file-operation .el-dialog__title { font-size: 20px; font-weight: 650; color: var(--ink); }
.file-operation .el-alert__title { color: var(--ink); line-height: 1.6; }
.file-operation .el-alert { border-radius: 12px; }
.file-operation .el-tag { color: var(--deep); }
.file-operation .el-tag--danger, .file-operation .el-button--danger.is-text { color: #bd302b; }
html[data-theme=dark] .file-operation .el-tag--danger, html[data-theme=dark] .file-operation .el-button--danger.is-text { color: #ff948f; }
.file-operation .el-dialog__headerbtn { width: 48px; height: 48px; top: 12px; right: 10px; }
.file-operation .el-dialog__body { min-height: 0; overflow: auto; overscroll-behavior: contain; padding: 2px; }
.file-operation .el-dialog__footer, .file-operation .edit-actions { display: flex; gap: 8px; flex-wrap: wrap; justify-content: flex-end; }
.file-operation .el-button:not(.el-button-group *) { min-height: 36px; margin: 0; font-weight: 550; border-radius: 11px; }
.file-operation .el-button--primary:not(.is-text, .is-disabled) { background: #0671e4; border-color: transparent; }
.file-operation .el-button--danger:not(.is-text, .is-disabled) { background: #c43932; border-color: transparent; }
.file-operation .el-button.is-text.el-button--primary { color: var(--active-text); }
.file-operation .el-select__wrapper, .file-operation .el-input__wrapper { min-height: 36px; }
@media (max-width: 740px) {
  .el-dialog.file-operation { --el-dialog-padding-primary: 18px; }
  .file-operation .el-dialog__headerbtn { top: 6px; right: 4px; }
  .file-operation .el-button, .file-operation .el-select__wrapper, .file-operation .el-input__wrapper { min-height: 44px; }
  .file-operation .el-button:not(.el-button-group *) { min-height: 44px; padding-inline: 12px; }
}
</style>
