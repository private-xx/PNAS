import { computed, onScopeDispose, ref } from 'vue'
import { useSessionStore } from '@/stores/session'
import { errorMessage } from '@/api/http'
import {
  getHome, listNodes, listSharedRoots, listVersions, purge, restoreNode, rollback, transfer, trashNode,
  type NodeDto, type VersionDto,
} from '@/api/nodes'
import { isAccessLost, type FileArea } from './useFileLocation'

export interface BatchResult {
  id: string
  status: 'success' | 'skipped' | 'failed'
  reason?: string
}

export async function runBatch(
  ids: string[], run: (id: string) => Promise<void>, signal: AbortSignal,
): Promise<BatchResult[]> {
  const results: BatchResult[] = []
  for (const id of ids) {
    // 只在两项之间检查取消，已提交的请求仍需等待真实结果。
    if (signal.aborted) {
      results.push({ id, status: 'skipped', reason: '未开始' })
      continue
    }
    try {
      await run(id)
      results.push({ id, status: 'success' })
    } catch (reason) {
      results.push({ id, status: 'failed', reason: errorMessage(reason) })
    }
  }
  return results
}

function isConflict(reason: unknown) {
  return (reason as { response?: { status?: number } })?.response?.status === 409
}

// 代次切换早于组件卸载。HTTP 拦截器只能丢弃旧回执，不能阻止后续请求。
export function useDialogActive() {
  const session = useSessionStore()
  const generation = session.generation
  let disposed = false
  onScopeDispose(() => { disposed = true })
  return () => !disposed && session.generation === generation
}

// 每次打开弹窗独立创建，即使重新打开同名或同一文件，也不复用旧请求。
export function useVersionHistory(id: string, lost: () => void, changed: () => void) {
  const versions = ref<VersionDto[]>([])
  const current = computed(() => versions.value[0]?.versionNo)
  const busy = ref(false)
  const notice = ref('')
  const error = ref('')
  const active = useDialogActive()

  async function load() {
    if (!active() || busy.value) return
    busy.value = true
    versions.value = []
    error.value = ''
    try {
      const data = await listVersions(id)
      if (active()) versions.value = data.sort((a, b) => b.versionNo - a.versionNo)
    } catch (reason) {
      if (!active()) return
      if (isAccessLost(reason)) lost()
      else error.value = errorMessage(reason, '读取版本历史失败')
    } finally {
      if (active()) busy.value = false
    }
  }

  async function restore(no: number) {
    const expected = current.value
    if (!active() || busy.value || !expected || no === expected) return
    busy.value = true
    error.value = notice.value = ''
    try {
      const result = await rollback(id, no, expected)
      if (!active()) return
      notice.value = `已从 v${no} 回滚，生成 v${result.versionNo}`
      changed()
    } catch (reason) {
      if (!active()) return
      if (isAccessLost(reason)) return lost()
      if (!isConflict(reason)) {
        error.value = errorMessage(reason, '回滚失败')
        return
      }
      notice.value = '当前版本已变化，请查看最新历史并重新确认。'
    } finally {
      if (active()) busy.value = false
    }
    await load()
  }

  return { versions, current, busy, notice, error, load, restore }
}

export const labels = { move: '移动', copy: '复制', trash: '移入回收站', restore: '恢复', permanent: '永久删除' }
export type BatchAction = keyof typeof labels
export const statuses = { success: '成功', skipped: '跳过', failed: '失败' }

export function useFileBatch(
  rows: NodeDto[], op: BatchAction, lost: (results: BatchResult[]) => void, changed: () => void,
) {
  const items = new Map(rows.map(row => [row.id, row]))
  const results = ref<BatchResult[]>([])
  const conflicts = ref(new Map<string, string>())
  const busy = ref(false)
  const cancelled = ref(false)
  const progress = ref(0)
  let destination = ''
  let controller: AbortController | undefined
  const active = useDialogActive()
  onScopeDispose(() => controller?.abort())

  function cancel() {
    cancelled.value = true
    controller?.abort()
  }

  async function execute(ids: string[], name?: string) {
    const batch = new AbortController()
    controller = batch
    busy.value = true
    cancelled.value = false
    progress.value = 0
    let accessLost = false
    const completed = await runBatch(ids, async id => {
      if (!active()) return batch.abort()
      const row = items.get(id)!
      progress.value++
      try {
        switch (op) {
          case 'move': case 'copy': await transfer(id, op, destination, name); break
          case 'trash': await trashNode(id); break
          case 'restore': await restoreNode(id); break
          case 'permanent':
            if (!row.trashedAt) throw new Error('缺少删除时间，请刷新回收站')
            await purge(id, row.trashedAt)
        }
        if (active()) conflicts.value.delete(id)
      } catch (reason) {
        if (!active()) return batch.abort()
        if (isAccessLost(reason)) {
          accessLost = true
          batch.abort()
        } else if (op === 'move' || op === 'copy') {
          const code = (reason as { response?: { data?: { code?: string } } })?.response?.data?.code
          if (isConflict(reason) && code === 'name_conflict') conflicts.value.set(id, name ?? row.name)
          else conflicts.value.delete(id)
        }
        throw reason
      }
    }, batch.signal)
    if (!active()) return
    busy.value = false
    // 只有改名重试会产生局部结果，原批次顺序和其他项的状态不变。
    if (name) {
      const index = results.value.findIndex(row => row.id === ids[0])
      results.value[index] = completed[0]
    } else {
      results.value = completed
    }
    if (accessLost) lost(results.value)
    else if (op === 'permanent' || completed.some(row => row.status === 'success')) changed()
  }

  function start(destParentId: string | null) {
    if (!active() || busy.value || results.value.length) return
    if ((op === 'move' || op === 'copy') && !destParentId) return
    destination = destParentId ?? ''
    return execute([...items.keys()])
  }

  function canRetry(id: string, name: string) {
    return active() && !busy.value && conflicts.value.has(id) && !!name && !!name.trim()
      && name !== conflicts.value.get(id) && name !== '.' && name !== '..' && !/[/\\\p{Cc}]/u.test(name)
  }

  function retry(id: string, name: string) {
    if (canRetry(id, name)) return execute([id], name)
  }

  return { start, cancel, retry, canRetry, results, conflicts, busy, cancelled, progress }
}

export interface TransferProps {
  rows: NodeDto[]
  op: BatchAction
  sourceArea: FileArea
  sourcePath: NodeDto[]
}

export function useTransferTarget(props: TransferProps, sourceLost: () => void) {
  const sourceIds = props.sourcePath.map(row => row.id)
  const sources = new Map(props.rows.map(row => [row.id, row]))

  // 仅在目标列表成功返回后发布可提交的目录 ID。关闭或切换也要阻断后续的取数请求。
  type TargetArea = Exclude<FileArea, 'trash'>
  const area = ref<TargetArea>(props.op === 'move' && props.sourceArea === 'shared' ? 'shared' : 'home')
  const crumbs = ref<NodeDto[]>([])
  const current = computed(() => crumbs.value.at(-1))
  const directories = ref<NodeDto[]>([])
  const destination = ref<string | null>(null)
  const loading = ref(false)
  const error = ref('')
  let homeId: string | null = null
  let request = 0
  const active = useDialogActive()

  function readable(row: NodeDto) {
    return row.kind === 'DIR' && row.capabilities.includes('READ') && !sources.has(row.id)
  }

  async function browse(next: TargetArea, path: NodeDto[] = [], refresh = false) {
    if (!active()) return
    const sequence = ++request
    const stale = () => !active() || sequence !== request
    area.value = next
    crumbs.value = path
    directories.value = []
    destination.value = null
    loading.value = true
    error.value = ''

    // 返回上级会先查父列表。按实际发起请求的路径判断，不能只比较末级 ID：
    // 同一目录可能通过不同的直接共享入口到达。
    let listedPath: NodeDto[] = []
    function onSourcePath() {
      return next === props.sourceArea && listedPath.every((row, i) => row.id === sourceIds[i])
    }
    function accept(items: NodeDto[]) {
      if (stale()) return false
      const childId = sourceIds[listedPath.length]
      if (onSourcePath() && childId && !items.some(row => row.id === childId && readable(row))) {
        crumbs.value = []
        sourceLost()
        return false
      }
      return true
    }

    try {
      const shared = next === 'shared'
      if (!shared && !homeId) {
        const home = await getHome()
        if (stale()) return
        homeId = home.id
      }
      function list(dirs: NodeDto[]) {
        listedPath = dirs
        if (!dirs.length && shared) return listSharedRoots()
        const parentId = dirs.length ? dirs[dirs.length - 1].id : homeId
        if (!parentId) throw new Error('无法取得目标目录')
        return listNodes(parentId, false, shared ? path[0].id : undefined)
      }
      // 返回上层时重新读取目录能力，不用面包屑里的旧权限决定能否提交。
      if (refresh && path.length) {
        const siblings = await list(path.slice(0, -1))
        if (!accept(siblings)) return
        const updated = siblings.find(row => row.id === current.value?.id && readable(row))
        if (!updated) {
          crumbs.value = []
          error.value = '目标已不可用，请重新选择目录'
          return
        }
        crumbs.value[path.length - 1] = updated
      }
      const items = await list(path)
      if (!accept(items)) return
      directories.value = items.filter(readable)
      if (!current.value) destination.value = shared ? null : homeId
      else if (current.value.capabilities.includes('CREATE')) destination.value = current.value.id
    } catch (reason) {
      if (stale()) return
      if (isAccessLost(reason)) {
        crumbs.value = []
        if (onSourcePath()) sourceLost()
        else error.value = '目标已不可用，请重新选择目录'
      } else error.value = errorMessage(reason, '读取目标目录失败')
    } finally {
      if (!stale()) loading.value = false
    }
  }

  return { sources, area, crumbs, current, directories, destination, loading, error, browse }
}
