import { computed, reactive, ref, watch } from 'vue'
import { errorMessage } from '@/api/http'
import { listJobs, type JobDto } from '@/api/jobs'
import type { UserAdminDto, UserPatch } from '@/api/security'
import { getPolicy, maintain, putPolicy, type MaintenanceType, type Policy } from '@/api/storage'

export type ConfirmAction = (message: string, title: string, action: string) => Promise<boolean>

export function memberPatch(user: UserAdminDto, name: string, role: UserAdminDto['role'], self: string): UserPatch | null {
  const displayName = name.trim()
  if (!displayName || (user.username === self && role !== user.role)) return null
  const patch: UserPatch = {}
  if (user.displayName !== displayName) patch.displayName = displayName
  if (user.role !== role) patch.role = role
  return Object.keys(patch).length ? patch : null
}

export function deleteGroupWarning(name: string): string {
  return `删除「${name}」会同时清理组 ACL，成员将失去来自该组的授权。个人授权仍保留。`
}

export const maintenance = {
  TRASH: { job: 'trash.expire', title: '回收站元数据', flag: 'trashEnabled', risk: '永久清除到期子树、历史版本和授权，无法恢复，不会立即释放磁盘。' },
  GC: { job: 'storage.gc', title: '物理回收', flag: 'gcEnabled', risk: '取消连续空闲满 30 天的上传，并永久删除复查通过的无引用对象，无法恢复。' },
} as const
export const types = Object.keys(maintenance) as MaintenanceType[]
export function maintenanceType(job: JobDto) {
  return types.find(type => maintenance[type].job === job.type)
}

const reasons: Record<string, string> = {
  BUSY: '维护锁忙', DISABLED: '实删已关闭', REFERENCED: '仍有引用', CHANGED: '对象已变化', GRACE: '保护期内',
  SOURCE_FAILED: '源卷检查失败', CHECK_FAILED: '校验失败', STALE_BATCH: '批次已变化', PROTECTED_PATH: '受保护路径',
  MIXED_OWNER: '混合归属', NOT_EXPIRED: '未到期', NESTED_NOT_EXPIRED: '子项未到期', TREE_CHANGED: '子树已变化',
  LIBRARY_ROOT: '媒体库根', OPEN_UPLOAD: '活动上传', TREE_FAILED: '子树处理失败',
}
const count = (n: unknown): n is number => typeof n === 'number' && Number.isSafeInteger(n) && n >= 0
const show = (n: unknown) => count(n) ? n : '—'
const record = (v: unknown): Record<string, unknown> => v && typeof v === 'object' ? v as Record<string, unknown> : {}

export function maintenanceSummary(job: JobDto): string {
  const type = maintenanceType(job)
  if (!type) return ''
  const r = job.result
  const mode = job.payload.dryRun === false ? '实删' : '预览'
  const days = job.payload.retentionDays
  const parts = [maintenance[type].title + mode + (count(days) ? ` · 试算 ${days} 天` : '')]
  if (job.state === 'FAILED') parts.push('失败，等待重试')
  if (job.state === 'DEAD') parts.push('已终止')
  if (job.error) parts.push(job.error === 'cancelled by admin' ? '管理员已取消' : job.error)
  if (!r) {
    if (job.state === 'SUCCESS') parts.push('缺少结果')
    else if (job.state === 'RUNNING' || job.state === 'QUEUED') parts.push('等待结果')
    return parts.join('；')
  }
  if (job.state === 'SUCCESS' && r.failed) parts.push('部分失败')
  if (job.state === 'QUEUED') parts.push('以下为上次记录，等待重新执行')
  parts.push(`扫描 ${show(r.scanned)}，保护 ${show(r.protected)}，候选 ${show(r.candidates)}，失败 ${show(r.failed)}`)
  if (type === 'TRASH') {
    parts.push(`实际删除 ${show(r.deleted)} 棵子树，不代表释放磁盘空间`)
  } else {
    parts.push(`候选 ${show(r.candidateBytes)} 字节`)
    const totals = (v: Record<string, unknown>) => `实际删除 ${show(v.deleted)} 个 / ${show(v.deletedBytes)} 字节，取消上传 ${show(v.cancelledUploads)} 个`
    parts.push(`累计${totals(r)}`)
    // 取消、失败或中断也可能保留前次结果；只有成功终态能确认增量属于这次执行。
    const attempt = job.state === 'QUEUED' ? '上次' : job.state === 'SUCCESS' ? '本次' : '最近记录'
    if (r.attemptDelta) parts.push(`${attempt}${totals(record(r.attemptDelta))}`)
  }
  const skipped = Object.entries(record(r.skipReasons)).map(([key, n]) => `${reasons[key] ?? key} ${show(n)}`)
  if (skipped.length) parts.push(`跳过原因：${skipped.join('、')}`)
  return parts.join('；')
}

interface Track {
  id: string
  dryRun: boolean
  days?: number
  message: string
  state?: JobDto['state']
  ready?: boolean
  stale?: boolean
  failed?: boolean
}

// 任务列表可能包含同类型的调度任务、失败重试的旧结果。只认本次提交返回的 ID 和参数。
function previewReady(track: Track, job: JobDto): boolean {
  const r = job.result
  if (!r || job.state !== 'SUCCESS' || job.error || !track.dryRun || job.payload.dryRun !== true ||
    job.payload.retentionDays !== track.days || r.dryRun !== true || r.failed !== 0 || r.deleted !== 0 ||
    r.deletedBytes !== 0 || !count(r.candidates) || !count(r.scanned) || !count(r.protected) || !count(r.candidateBytes)) return false
  const skip = record(r.skipReasons)
  return r.candidates + r.protected === r.scanned && !skip.BUSY && !skip.DISABLED &&
    !skip.CHECK_FAILED && !skip.SOURCE_FAILED && !skip.TREE_FAILED
}

function samePolicy(a: Policy, b: Policy): boolean {
  return a.retentionDays === b.retentionDays && a.gcEnabled === b.gcEnabled && a.trashEnabled === b.trashEnabled
}

export function useStorageAdmin(canManage: () => boolean, confirm: ConfirmAction) {
  const saved = ref<Policy>()
  let savedTag = ''
  const draft = reactive<Policy>({ retentionDays: 30, trashEnabled: false, gcEnabled: false })
  const tracks = reactive<Partial<Record<MaintenanceType, Track>>>({})
  const busy = ref(false)
  const refreshing = ref(false)
  const error = ref('')
  const notice = ref('')
  const validDays = computed(() => Number.isInteger(draft.retentionDays) && draft.retentionDays >= 1 && draft.retentionDays <= 3650)
  const changed = computed(() => !saved.value || !samePolicy(draft, saved.value))
  const blocked = computed(() => {
    const policy = saved.value
    if (!policy || !validDays.value) return '保留期须为 1 至 3650 的整数。'
    if ((draft.retentionDays < policy.retentionDays || (draft.trashEnabled && !policy.trashEnabled)) &&
      !(tracks.TRASH?.ready && tracks.TRASH.days === draft.retentionDays)) return '请先按当前天数试算，查看成功的回收站预览。'
    if (draft.gcEnabled && !policy.gcEnabled && !tracks.GC?.ready) return '请先查看成功的物理回收预览。'
    return ''
  })
  function inProgress(type: MaintenanceType) {
    const task = tracks[type]
    return !!task?.id && task.state !== 'SUCCESS' && task.state !== 'DEAD'
  }

  // 策略变化只撤销预览资格，不解除任务锁。迟到的成功结果也只能用于查看。
  function invalidatePreview(type: MaintenanceType) {
    const task = tracks[type]
    if (!task || task.dryRun === false) return
    if (!inProgress(type)) delete tracks[type]
    else {
      task.stale = true
      task.ready = false
    }
  }
  watch(() => draft.retentionDays, () => invalidatePreview('TRASH'), { flush: 'sync' })

  function invalidatePolicy() {
    saved.value = undefined
    savedTag = ''
    types.forEach(invalidatePreview)
    error.value = '存储策略已变化，请重载策略并重新核对。'
  }

  async function run(operation: () => Promise<void>) {
    if (!canManage() || busy.value) return
    busy.value = true
    error.value = notice.value = ''
    try {
      await operation()
    } catch (e) {
      if (!canManage()) return
      if ((e as { response?: { status: number } }).response?.status === 412) invalidatePolicy()
      else error.value = errorMessage(e, '存储操作失败')
    } finally {
      busy.value = false
    }
  }

  function load() {
    return run(async () => {
      const { policy, etag } = await getPolicy()
      if (!canManage()) return
      if (!saved.value || savedTag !== etag || !samePolicy(saved.value, policy)) types.forEach(invalidatePreview)
      savedTag = etag
      saved.value = policy
      Object.assign(draft, policy)
    })
  }

  // 策略是整表 PUT，不能用过期的另一项开关或保留期覆盖其他管理员的更改。
  async function stillCurrent() {
    if (!canManage() || !saved.value) return false
    const current = await getPolicy()
    if (!canManage()) return false
    if (savedTag !== current.etag || !samePolicy(saved.value, current.policy)) {
      invalidatePolicy()
      return false
    }
    return true
  }

  async function refresh() {
    if (!canManage() || refreshing.value || busy.value || !Object.keys(tracks).length) return
    refreshing.value = true
    const requested = { ...tracks }
    try {
      const jobs = await listJobs()
      if (!canManage()) return
      for (const type of types) {
        const track = requested[type]
        if (!track || tracks[type] !== track) continue
        const job = jobs.find(row => row.id === track.id && maintenanceType(row) === type)
        const valid = !!job && previewReady(track, job)
        track.ready = !track.stale && valid
        track.state = job?.state
        track.failed = !job || job.state === 'FAILED' || job.state === 'DEAD' || !!job.result?.failed ||
          (job.state === 'SUCCESS' && track.dryRun && !valid)
        track.message = job ? maintenanceSummary(job) : '未找到匹配任务，请刷新或到任务中心核对。'
      }
    } catch (e) {
      if (!canManage()) return
      for (const track of Object.values(requested)) {
        track.ready = false
        track.failed = true
        track.message = errorMessage(e, '查询任务失败，请刷新')
      }
    } finally {
      refreshing.value = false
    }
  }

  async function start(type: MaintenanceType, dryRun = true) {
    const spec = maintenance[type]
    if (!saved.value || inProgress(type) || (type === 'TRASH' && dryRun && !validDays.value)) return
    if (!dryRun && (!saved.value[spec.flag] || changed.value)) return
    await run(async () => {
      const days = dryRun && type === 'TRASH' ? draft.retentionDays : undefined
      const policy = type === 'TRASH' ? `保留 ${saved.value?.retentionDays} 天` : '已保存策略'
      if (!dryRun && !await confirm(`按${policy}执行：${spec.risk}`, `${spec.title}实删`, '确认实删')) return
      if (!canManage() || (!dryRun && !await stillCurrent())) return
      delete tracks[type]
      const { jobId } = await maintain(type, dryRun, days)
      if (canManage()) tracks[type] = { id: jobId, dryRun, days, message: '已提交，等待结果' }
    })
    if (tracks[type]) await refresh()
  }

  function save() {
    if (!saved.value || blocked.value || !changed.value || refreshing.value) return
    const previous = saved.value
    const policy = { ...draft }
    return run(async () => {
      for (const type of types) {
        const { flag, title, risk } = maintenance[type]
        if (policy[flag] && !previous[flag] && !await confirm(`每日任务将执行实删：${risk}`, `启用${title}实删`, '确认启用')) return
      }
      if (policy.retentionDays < previous.retentionDays && !await confirm(
        `将保留期从 ${previous.retentionDays} 天缩短至 ${policy.retentionDays} 天。${tracks.TRASH?.message}。${policy.trashEnabled ? maintenance.TRASH.risk : ''}`,
        '缩短保留期', '确认缩短')) return
      if (!await stillCurrent() || blocked.value || !samePolicy(draft, policy)) return
      const result = await putPolicy(policy, savedTag)
      if (!canManage()) return
      types.forEach(invalidatePreview)
      savedTag = result.etag
      saved.value = result.policy
      Object.assign(draft, result.policy)
      notice.value = '已保存存储策略'
    })
  }
  return { saved, draft, busy, refreshing, error, notice, changed, blocked, validDays, tracks, inProgress, load, save, start, refresh }
}
