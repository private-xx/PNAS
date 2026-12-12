import { computed, onScopeDispose, ref } from 'vue'
import { errorMessage } from '@/api/http'
import { listVersions, purge, restoreNode, rollback, transfer, trashNode, type NodeDto, type VersionDto } from '@/api/nodes'
import { isAccessLost } from './useFileLocation'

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

// 每次打开弹窗独立创建，即使重新打开同名或同一文件，也不复用旧请求。
export function useVersionHistory(id: string, lost: () => void, changed: () => void) {
  const versions = ref<VersionDto[]>([])
  const current = computed(() => versions.value[0]?.versionNo)
  const busy = ref(false)
  const notice = ref('')
  const error = ref('')
  let disposed = false
  onScopeDispose(() => { disposed = true })

  async function load() {
    if (disposed || busy.value) return
    busy.value = true
    versions.value = []
    error.value = ''
    try {
      const data = await listVersions(id)
      if (!disposed) versions.value = data.sort((a, b) => b.versionNo - a.versionNo)
    } catch (reason) {
      if (disposed) return
      if (isAccessLost(reason)) lost()
      else error.value = errorMessage(reason, '读取版本历史失败')
    } finally {
      busy.value = false
    }
  }

  async function restore(no: number) {
    const expected = current.value
    if (disposed || busy.value || !expected || no === expected) return
    busy.value = true
    error.value = notice.value = ''
    try {
      const result = await rollback(id, no, expected)
      if (disposed) return
      notice.value = `已从 v${no} 回滚，生成 v${result.versionNo}`
      changed()
    } catch (reason) {
      if (disposed) return
      if (isAccessLost(reason)) return lost()
      if (!isConflict(reason)) {
        error.value = errorMessage(reason, '回滚失败')
        return
      }
      notice.value = '当前版本已变化，请查看最新历史并重新确认。'
    } finally {
      busy.value = false
    }
    await load()
  }

  return { versions, current, busy, notice, error, load, restore }
}

export const labels = { move: '移动', copy: '复制', trash: '删除', restore: '恢复', permanent: '永久删除' }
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
  let disposed = false
  onScopeDispose(() => {
    disposed = true
    controller?.abort()
  })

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
        conflicts.value.delete(id)
      } catch (reason) {
        if (isAccessLost(reason)) {
          accessLost = true
          batch.abort()
        } else if (isConflict(reason) && (op === 'move' || op === 'copy')) {
          conflicts.value.set(id, name ?? row.name)
        }
        throw reason
      }
    }, batch.signal)
    if (disposed) return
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
    if (disposed || busy.value || results.value.length) return
    if ((op === 'move' || op === 'copy') && !destParentId) return
    destination = destParentId ?? ''
    return execute([...items.keys()])
  }

  function canRetry(id: string, name: string) {
    return !disposed && !busy.value && conflicts.value.has(id) && !!name && !!name.trim()
      && name !== conflicts.value.get(id) && name !== '.' && name !== '..' && !/[/\\\p{Cc}]/u.test(name)
  }

  function retry(id: string, name: string) {
    if (canRetry(id, name)) return execute([id], name)
  }

  return { start, cancel, retry, canRetry, results, conflicts, busy, cancelled, progress }
}
