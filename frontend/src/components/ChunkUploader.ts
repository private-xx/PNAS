import { ref, watch, type Ref, type WatchSource } from 'vue'
import * as uploadsApi from '@/api/uploads'
import { errorMessage } from '@/api/http'
import { uuid } from '@/api/sha256'
import { useSessionStore } from '@/stores/session'

export type UploadStatus = 'pending' | 'uploading' | 'done' | 'error' | 'cancelled'

export interface UploadTask {
  id: string
  queueNo: number
  file: File
  progress: number
  status: UploadStatus
  /** 目标目录(入队时冻结,避免切换到别的目录后写错位置) */
  parentId: string
  /** 入队时的视图代次，仅用于隔离页面回调，不参与续传或重试寻址。 */
  viewGeneration: number
  username: string
  /** 仅在逐块计算清单后才可用于续传。 */
  fingerprint?: string
  uploadId?: string
  message?: string
}

const RESUME_KEY = 'pnas-upload-resume'
const CONCURRENCY = 3
const CHUNK_RETRIES = 3

interface ResumeEntry {
  uploadId: string
  next: number
}

function chunk(file: File, seq: number): Blob {
  const start = seq * uploadsApi.CHUNK_SIZE
  return file.slice(start, start + uploadsApi.CHUNK_SIZE)
}

// 先逐块计算清单，避免同名任务在确认内容相同前共享会话（包括提交回执丢失的情况）。
async function fingerprint(task: UploadTask, total: number): Promise<string> {
  const hashes: string[] = []
  for (let seq = 0; seq < total; seq++) {
    if (isCancelled(task)) return ''
    hashes.push(await uploadsApi.sha256Hex(chunk(task.file, seq)))
  }
  const manifest = await uploadsApi.sha256Hex(new Blob(hashes))
  const { name, size, lastModified } = task.file
  return JSON.stringify(['v2', task.username, task.parentId, name, size, lastModified, uploadsApi.CHUNK_SIZE, manifest])
}

function loadResume(): Record<string, ResumeEntry> {
  try {
    const map = JSON.parse(localStorage.getItem(RESUME_KEY) ?? '{}')
    return map && typeof map === 'object' && !Array.isArray(map) ? map : {}
  } catch {
    return {}
  }
}

function saveResume(map: Record<string, ResumeEntry>): void {
  localStorage.setItem(RESUME_KEY, JSON.stringify(map))
}

function dropResume(task: UploadTask): void {
  const map = loadResume()
  const fp = task.fingerprint
  if (fp && map[fp]?.uploadId === task.uploadId) delete map[fp]
  saveResume(map)
}

/** 经函数边界读取状态,避免 TS 把 status 收窄成字面量后误判"不可能相等"。 */
function isCancelled(task: UploadTask): boolean {
  return task.status === 'cancelled'
}

// 分块遇到非 OPEN 时可能已经完成。只有 complete 明确判定会话失效才允许重建。
function invalidSession(error: unknown): boolean {
  const response = (error as { response?: { status: number; data?: { code?: string } } })?.response
  return response?.status === 400 && response.data?.code === 'upload_session_invalid'
}

function requireUser(task: UploadTask) {
  if (useSessionStore().username !== task.username) throw new Error('登录用户已变化，请重新选择文件')
}

async function cancelSession(uploadId: string) {
  try {
    await uploadsApi.cancelUpload(uploadId)
  } catch {
    /* 会话可能已完成或已失效 */
  }
}

async function putChunkWithRetry(task: UploadTask, uploadId: string, seq: number, blob: Blob): Promise<void> {
  let lastError: unknown
  for (let attempt = 1; attempt <= CHUNK_RETRIES; attempt++) {
    if (isCancelled(task)) return
    requireUser(task)
    try {
      await uploadsApi.putChunk(uploadId, seq, blob)
      return
    } catch (error) {
      const status = (error as { response?: { status?: number } })?.response?.status
      if (status && status >= 400 && status < 500) {
        throw error // 失权、冲突或无效分块不能靠重发解决
      }
      lastError = error
      if (attempt < CHUNK_RETRIES) {
        await new Promise((resolve) => setTimeout(resolve, 300 * attempt))
      }
    }
  }
  throw lastError instanceof Error ? lastError : new Error('分块上传失败')
}

/**
 * 分块上传器:并发 3、逐块 SHA-256、失败重试;按用户、目标目录和清单摘要持久化进度,**刷新/中断后可续**;
 * 取消会在下一个分块边界停止且**不会被任何恢复路径复活**。
 */
export function useUploader(
  destParentId: () => string | null,
  onCompleted: (parentId: string) => void,
  onFailed?: (parentId: string, error: unknown) => void,
  view?: WatchSource,
) {
  const session = useSessionStore()
  const tasks: Ref<UploadTask[]> = ref([])
  // 指纹在 worker 中异步计算。按完成时的入队序号界定重叠，即使用户清空已完成项也不能重复发布。
  let queueNo = 0
  const completedThrough = new Map<string, number>()
  let viewGeneration = 0
  if (view) watch(view, () => { viewGeneration++ }, { flush: 'sync' })

  function finishTask(task: UploadTask, fp: string): void {
    completedThrough.set(fp, queueNo)
    dropResume(task)
    task.progress = 100
    task.status = 'done'
  }

  async function uploadOne(task: UploadTask, allowSessionReset = true): Promise<void> {
    if (isCancelled(task)) {
      return
    }
    const parentId = task.parentId
    if (!parentId) {
      throw new Error('未选择目标目录')
    }
    task.status = 'uploading'

    requireUser(task)
    const total = Math.ceil(task.file.size / uploadsApi.CHUNK_SIZE)
    const fp = task.fingerprint ?? await fingerprint(task, total)
    if (isCancelled(task)) return
    requireUser(task)
    const alreadyCompleted = task.queueNo <= (completedThrough.get(fp) ?? 0)
    if (alreadyCompleted || tasks.value.some(t => t.id !== task.id && t.fingerprint === fp &&
      (t.status === 'uploading' || t.status === 'pending' || t.status === 'error'))) {
      tasks.value = tasks.value.filter(t => t.id !== task.id)
      return
    }
    task.fingerprint = fp
    const record = loadResume()[fp]
    const resume = typeof record?.uploadId === 'string' && record.uploadId &&
      Number.isInteger(record.next) && record.next >= 0 && record.next <= total ? record : undefined
    let uploadId = task.uploadId ?? resume?.uploadId
    if (!uploadId) {
      uploadId = await uploadsApi.startUpload(parentId, task.file)
      if (isCancelled(task)) {
        if (session.username === task.username) await cancelSession(uploadId)
        return
      }
      requireUser(task)
      saveResume({ ...loadResume(), [fp]: { uploadId, next: 0 } })
    }
    task.uploadId = uploadId
    const next = resume?.uploadId === uploadId ? resume.next : 0
    try {
      for (let seq = next; seq < total; seq++) {
        if (isCancelled(task)) return
        await putChunkWithRetry(task, uploadId, seq, chunk(task.file, seq))
        if (isCancelled(task)) return
        requireUser(task)
        const current = loadResume()
        if (current[fp]?.uploadId === uploadId) {
          current[fp].next = seq + 1
          saveResume(current)
        }
        task.progress = Math.round(((seq + 1) / total) * 100)
      }
      if (isCancelled(task)) {
        return
      }
      requireUser(task)
      await uploadsApi.completeUpload(uploadId)
    } catch (error) {
      if (isCancelled(task)) {
        return // 取消导致的失败不得触发任何恢复逻辑
      }
      if (!allowSessionReset || !invalidSession(error)) throw error
      try {
        // 分块可能碰到已完成会话，先向原会话查询提交结果。
        requireUser(task)
        await uploadsApi.completeUpload(uploadId)
      } catch (probeError) {
        if (isCancelled(task)) return
        if (!invalidSession(probeError)) throw probeError
        dropResume(task)
        task.uploadId = undefined
        return uploadOne(task, false)
      }
    }

    if (isCancelled(task)) {
      return // 完成请求期间被取消:不标记完成、不触发刷新
    }
    requireUser(task)
    finishTask(task, fp)
    if (task.viewGeneration === viewGeneration) onCompleted(parentId)
  }

  // 所有入队和重试共享并发上限；领取时同步置为 uploading，不重复消费队列快照。
  const workers = new Set<Promise<void>>()
  const pending = () => tasks.value.find(task => task.status === 'pending')

  async function work() {
    let next = pending()
    while (next) {
      try {
        await uploadOne(next)
      } catch (error) {
        if (!isCancelled(next)) {
          next.status = 'error'
          next.message = errorMessage(error, '上传失败')
          if (session.username === next.username && next.viewGeneration === viewGeneration) {
            onFailed?.(next.parentId, error)
          }
        }
      }
      next = pending()
    }
  }

  async function drain(): Promise<void> {
    do {
      while (workers.size < CONCURRENCY && pending()) {
        const worker = work().finally(() => workers.delete(worker))
        workers.add(worker)
      }
      await Promise.all(workers)
    } while (pending())
    if (!workers.size) completedThrough.clear()
  }

  async function enqueue(files: FileList | File[]): Promise<void> {
    const parentId = destParentId()
    const username = session.username
    if (!parentId || !username) {
      return
    }
    for (const file of Array.from(files)) {
      const active = tasks.value.some(
        (t) =>
          t.file === file && t.parentId === parentId && t.username === username &&
          (t.status === 'pending' || t.status === 'uploading' || t.status === 'error'),
      )
      if (active) {
        continue // 同一目标目录的同一文件已在队列(含待重试)时不重复入队
      }
      tasks.value.push({
        id: uuid(),
        queueNo: ++queueNo,
        file,
        progress: 0,
        status: 'pending',
        parentId,
        viewGeneration,
        username,
      })
    }
    await drain()
  }

  /** 重试失败的任务(复用已记录的 uploadId 与分块进度)。 */
  async function retryTask(id: string): Promise<void> {
    const task = tasks.value.find((t) => t.id === id)
    if (!task || task.username !== session.username || task.status !== 'error') {
      return
    }
    task.status = 'pending'
    task.message = undefined
    await drain()
  }

  /** 取消上传:先置取消态(在飞上传会在下一分块边界停止且不被复活),再作废服务端会话。 */
  async function cancelTask(id: string): Promise<void> {
    const task = tasks.value.find((t) => t.id === id)
    if (!task || task.username !== session.username || task.status === 'done') {
      return
    }
    task.status = 'cancelled'
    task.message = '已取消'
    dropResume(task)
    if (task.uploadId) await cancelSession(task.uploadId)
  }

  /** 清理已结束的任务(避免队列无限增长)。 */
  function clearFinished(): void {
    tasks.value = tasks.value.filter((t) => t.status !== 'done' && t.status !== 'cancelled')
  }

  return { tasks, enqueue, retryTask, cancelTask, clearFinished }
}
