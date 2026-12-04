import { http } from './http'

/** 设备平台(与后端 DevicePlatform 一致)。 */
export type DevicePlatform = 'MAC' | 'WINDOWS' | 'OTHER'

/** 备份设备(M4a 后端 Device 实体 JSON)。 */
export interface DeviceDto {
  id: string
  name: string
  platform: DevicePlatform
  createdAt: string
  lastSeenAt: string | null
  revoked: boolean
}

/** 运行模式(与后端 RunMode 一致)。 */
export type RunMode = 'MANUAL' | 'SCHEDULED' | 'REALTIME'

/** 运行状态(与后端 RunStatus 一致)。 */
export type RunStatus = 'RUNNING' | 'SUCCESS' | 'PARTIAL' | 'FAILED'

/** 备份运行记录(M4a 后端 BackupRun 实体 JSON)。 */
export interface RunDto {
  id: string
  deviceId: string
  mode: RunMode
  status: RunStatus
  startedAt: string
  finishedAt: string | null
  filesSeen: number
  filesUploaded: number
  filesSkipped: number
  filesFailed: number
  bytesUploaded: number
  error: string | null
}

/** 新建设备的响应:令牌只在创建时返回一次。 */
export interface CreatedDeviceDto {
  device: DeviceDto
  token: string
}

/** 列出当前用户的备份设备。 */
export async function listDevices(): Promise<DeviceDto[]> {
  return (await http.get<DeviceDto[]>('/devices')).data
}

/** 新建设备并领取一次性令牌。 */
export async function createDevice(name: string, platform: DevicePlatform): Promise<CreatedDeviceDto> {
  return (await http.post<CreatedDeviceDto>('/devices', { name, platform })).data
}

/** 吊销设备(DELETE,后端返回 204)。 */
export async function revokeDevice(id: string): Promise<void> {
  await http.delete(`/devices/${id}`)
}

/** 列出最近的备份运行记录。 */
export async function listRuns(limit = 50): Promise<RunDto[]> {
  return (await http.get<RunDto[]>('/backup/runs', { params: { limit } })).data
}

export type OutboundRunStatus = 'RUNNING' | 'SUCCESS' | 'FAILED'
export type ScrubRunStatus = OutboundRunStatus | 'CORRUPTED'

export interface OutboundRunDto {
  id: string
  targetId: string
  triggerMode: 'MANUAL' | 'SCHEDULED'
  status: OutboundRunStatus
  snapshotId: string | null
  startedAt: string
  finishedAt: string | null
  dbBytes: number
  blobsTotal: number
  blobsCopied: number
  blobsSkipped: number
  bytesCopied: number
  prunedSnapshots: number
  error: string | null
}

export interface OutboundTargetDto {
  id: string
  name: string
  kind: 'LOCAL_DIR'
  path: string
  retentionCount: number
  intervalHours: number
  enabled: boolean
  lastRunAt: string | null
  createdAt: string
  updatedAt: string
  lastRun: OutboundRunDto | null
}

export interface OutboundTargetInput {
  name?: string | null
  kind?: 'LOCAL_DIR' | null
  path?: string | null
  retentionCount?: number | null
  intervalHours?: number | null
  enabled?: boolean | null
}

export interface ScrubRunDto {
  id: string
  status: ScrubRunStatus
  startedAt: string
  finishedAt: string | null
  blobsChecked: number
  blobsMissing: number
  blobsCorrupted: number
  detail: Record<string, unknown>
  error: string | null
}

const outboundTargetsPath = '/backup/outbound/targets'

export async function listOutboundTargets(): Promise<OutboundTargetDto[]> {
  return (await http.get<OutboundTargetDto[]>(outboundTargetsPath)).data
}

export async function createOutboundTarget(input: OutboundTargetInput): Promise<OutboundTargetDto> {
  return (await http.post<OutboundTargetDto>(outboundTargetsPath, input)).data
}

export async function updateOutboundTarget(id: string, input: OutboundTargetInput): Promise<OutboundTargetDto> {
  return (await http.patch<OutboundTargetDto>(`${outboundTargetsPath}/${id}`, input)).data
}

export async function deleteOutboundTarget(id: string): Promise<void> {
  await http.delete(`${outboundTargetsPath}/${id}`)
}

export async function triggerOutboundRun(id: string): Promise<{ jobId: string }> {
  return (await http.post<{ jobId: string }>(`${outboundTargetsPath}/${id}/run`)).data
}

export async function listOutboundRuns(id: string, limit?: number): Promise<OutboundRunDto[]> {
  return (await http.get<OutboundRunDto[]>(`${outboundTargetsPath}/${id}/runs`, { params: { limit } })).data
}

export async function triggerScrubRun(): Promise<{ jobId: string }> {
  return (await http.post<{ jobId: string }>('/backup/scrub/run')).data
}

export async function listScrubRuns(limit?: number): Promise<ScrubRunDto[]> {
  return (await http.get<ScrubRunDto[]>('/backup/scrub/runs', { params: { limit } })).data
}
