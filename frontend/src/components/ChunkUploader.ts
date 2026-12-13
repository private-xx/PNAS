import { computed, ref, watch, type Ref, type WatchSource } from 'vue'
import * as uploadsApi from '@/api/uploads'
import { errorMessage } from '@/api/http'
import { uuid } from '@/api/sha256'
import { useSessionStore } from '@/stores/session'

export type UploadStatus = 'pending' | 'uploading' | 'done' | 'error' | 'cancelled' | 'interrupted'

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

// 仅同一登录代次的重叠选择可共享提交。表中只保留在途请求，不能把成功历史当作永久去重依据。
interface Submission {
  generation: number
  uploadId: string
  progress: number
  receipt: ReturnType<typeof uploadsApi.completeUpload>
}
const submitting = new Map<string, Submission>()

interface ResumeEntry {
  uploadId: string
  next: number
}

function chunkProgress(sent: number, total: number): number {
  if (!total) return 0
  return sent === total ? 100 : Math.min(99, Math.round(sent / total * 100))
}

function chunk(file: File, seq: number): Blob {
  const start = seq * uploadsApi.CHUNK_SIZE
  return file.slice(start, start + uploadsApi.CHUNK_SIZE)
}

// 先逐块计算清单，避免同名任务在确认内容相同前共享会话（包括提交回执丢失的情况）。
async function fingerprint(task: UploadTask, total: number, canSend: () => boolean) {
  const hashes: string[] = []
  for (let seq = 0; seq < total; seq++) {
    if (!canSend()) return
    hashes.push(await uploadsApi.sha256Hex(chunk(task.file, seq)))
  }
  if (!canSend()) return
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

async function cancelSession(uploadId: string) {
  try {
    await uploadsApi.cancelUpload(uploadId)
  } catch {
    /* 会话可能已完成或已失效 */
  }
}

async function putChunkWithRetry(uploadId: string, seq: number, blob: Blob, canSend: () => boolean) {
  // 先算摘要，发送前再检查中断、取消及登录代次；重试复用同一摘要。
  const sha = await uploadsApi.sha256Hex(blob)
  let lastError: unknown
  for (let attempt = 1; attempt <= CHUNK_RETRIES; attempt++) {
    if (!canSend()) return false
    try {
      await uploadsApi.putChunk(uploadId, seq, blob, sha)
      return true
    } catch (error) {
      if (!canSend()) return false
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
  const { generation, username } = session
  const tasks: Ref<UploadTask[]> = ref([])
  const interrupted = ref(false)
  const sameSession = () => session.generation === generation && session.username === username
  const running = () => !interrupted.value && sameSession()
  const hasPending = computed(() => running() && tasks.value.some(t => t.status === 'pending' || t.status === 'uploading'))
  // 指纹在 worker 中异步计算。按完成时的入队序号界定重叠，即使用户清空已完成项也不能重复发布。
  let queueNo = 0
  const completedThrough = new Map<string, number>()
  // 每批入队共享一份在途快照，处理指纹晚于旧回执、甚至尚未领取的情况。
  const overlaps = new WeakMap<UploadTask, ReadonlyMap<string, Submission>>()
  let viewGeneration = 0
  const stopView = view && watch(view, () => { viewGeneration++ }, { flush: 'sync' })

  function finishTask(task: UploadTask, fp: string): void {
    completedThrough.set(fp, queueNo)
    task.progress = 100
    task.status = 'done'
    if (task.viewGeneration === viewGeneration) onCompleted(task.parentId)
  }

  function failTask(task: UploadTask, error: unknown) {
    task.status = 'error'
    task.message = errorMessage(error, '上传失败')
    if (task.viewGeneration === viewGeneration) onFailed?.(task.parentId, error)
  }

  async function uploadOne(task: UploadTask, allowSessionReset = true): Promise<void> {
    const canSend = () => running() && !isCancelled(task)
    if (!canSend()) return
    const parentId = task.parentId
    if (!parentId) {
      throw new Error('未选择目标目录')
    }
    task.status = 'uploading'

    const snapshot = overlaps.get(task)
    overlaps.delete(task)
    const total = Math.ceil(task.file.size / uploadsApi.CHUNK_SIZE)
    const fp = task.fingerprint ?? await fingerprint(task, total, canSend)
    if (!fp || !canSend()) return
    const alreadyCompleted = task.queueNo <= (completedThrough.get(fp) ?? 0)
    if (alreadyCompleted || tasks.value.some(t => t.id !== task.id && t.fingerprint === fp &&
      (t.status === 'uploading' || t.status === 'pending' || t.status === 'error'))) {
      tasks.value = tasks.value.filter(t => t.id !== task.id)
      return
    }
    task.fingerprint = fp
    const shared = snapshot?.get(fp) ?? submitting.get(fp)
    if (shared?.generation === generation && allowSessionReset) {
      // 按完整指纹复用真实回执，不重发 complete；只有原提交者负责清除续传记录。
      task.uploadId = shared.uploadId
      task.progress = shared.progress
      await shared.receipt
      if (canSend()) finishTask(task, fp)
      return
    }
    const record = loadResume()[fp]
    const resume = typeof record?.uploadId === 'string' && record.uploadId &&
      Number.isInteger(record.next) && record.next >= 0 && record.next <= total ? record : undefined
    let uploadId = task.uploadId ?? resume?.uploadId
    if (!uploadId) {
      uploadId = await uploadsApi.startUpload(parentId, task.file)
      if (!sameSession()) return
      if (isCancelled(task)) {
        await cancelSession(uploadId)
        return
      }
      // 中断前发出的创建仍可留下游标，但不能覆盖重选后建立的新会话。
      const current = loadResume()
      if (interrupted.value && current[fp]) return
      saveResume({ ...current, [fp]: { uploadId, next: 0 } })
    }
    task.uploadId = uploadId
    const next = resume?.uploadId === uploadId ? resume.next : 0
    task.progress = chunkProgress(next, total)
    try {
      for (let seq = next; seq < total; seq++) {
        if (!canSend()) return
        const sent = await putChunkWithRetry(uploadId, seq, chunk(task.file, seq), canSend)
        if (!sent || !sameSession() || isCancelled(task)) return
        // 只推进确实收到回执的分块，不能把新实例的进度回退。
        const current = loadResume()
        if (current[fp]?.uploadId === uploadId && current[fp].next <= seq) {
          current[fp].next = seq + 1
          saveResume(current)
        }
        task.progress = chunkProgress(seq + 1, total)
      }
    } catch (error) {
      if (!canSend()) return
      // 分块碰到已完成会话，下面同一条 complete 请求兼作探测。
      if (!allowSessionReset || !invalidSession(error)) throw error
    }

    if (!canSend()) return
    const submission = { generation, uploadId, progress: task.progress, receipt: uploadsApi.completeUpload(uploadId) }
    submitting.set(fp, submission)
    try {
      await submission.receipt
    } catch (error) {
      if (!sameSession() || isCancelled(task)) return
      if (interrupted.value || !allowSessionReset || !invalidSession(error)) return failTask(task, error)
      dropResume(task)
      task.uploadId = undefined
      return uploadOne(task, false)
    } finally {
      if (submitting.get(fp) === submission) submitting.delete(fp)
    }
    // 中断不能撤销已发送的提交；仅手动取消或旧登录代次丢弃回执。
    if (!sameSession() || isCancelled(task)) return
    dropResume(task)
    finishTask(task, fp)
  }

  // 所有入队和重试共享并发上限；领取时同步置为 uploading，不重复消费队列快照。
  const workers = new Set<Promise<void>>()
  const pending = () => running() ? tasks.value.find(task => task.status === 'pending') : undefined

  /** 同步封住所有发送入口；等待已发请求结算，不作废服务端会话。 */
  async function interrupt(): Promise<void> {
    interrupted.value = true
    for (const task of tasks.value) {
      if (task.status === 'pending') {
        overlaps.delete(task)
        task.status = 'interrupted'
      }
    }
    await Promise.all(workers)
    stopView?.()
  }

  async function work() {
    let next = pending()
    while (next) {
      try {
        await uploadOne(next)
      } catch (error) {
        if (running() && !isCancelled(next)) failTask(next, error)
      }
      if (!running() && next.status === 'uploading') next.status = 'interrupted'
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
    if (!running()) return
    const parentId = destParentId()
    if (!parentId || !username) {
      return
    }
    const snapshot = submitting.size ? new Map(submitting) : undefined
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
      if (snapshot) overlaps.set(tasks.value[tasks.value.length - 1], snapshot)
    }
    await drain()
  }

  /** 重试失败的任务(复用已记录的 uploadId 与分块进度)。 */
  async function retryTask(id: string): Promise<void> {
    const task = tasks.value.find((t) => t.id === id)
    if (!running() || !task || task.status !== 'error') {
      return
    }
    task.status = 'pending'
    task.message = undefined
    await drain()
  }

  /** 取消上传:先置取消态(在飞上传会在下一分块边界停止且不被复活),再作废服务端会话。 */
  async function cancelTask(id: string): Promise<void> {
    const task = tasks.value.find((t) => t.id === id)
    if (!running() || !task || task.status === 'done' || isCancelled(task)) {
      return
    }
    task.status = 'cancelled'
    task.message = '已取消'
    overlaps.delete(task)
    if (task.fingerprint && task.uploadId && submitting.get(task.fingerprint)?.uploadId === task.uploadId) {
      submitting.delete(task.fingerprint)
    }
    dropResume(task)
    if (task.uploadId) await cancelSession(task.uploadId)
  }

  /** 清理已结束的任务(避免队列无限增长)。 */
  function clearFinished(): void {
    tasks.value = tasks.value.filter((t) => t.status !== 'done' && t.status !== 'cancelled')
  }

  return { tasks, hasPending, interrupt, enqueue, retryTask, cancelTask, clearFinished }
}
