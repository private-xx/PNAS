import { http } from './http'

export interface Policy {
  retentionDays: number
  trashEnabled: boolean
  gcEnabled: boolean
}

export type MaintenanceType = 'TRASH' | 'GC'

function strongTag(tag: unknown): string {
  if (typeof tag !== 'string' || !/^"[^"\s]+"$/.test(tag)) throw new Error('存储策略缺少有效 ETag，请重载策略')
  return tag
}

export async function getPolicy() {
  const { data, headers } = await http.get<Policy>('/admin/storage/policy')
  return { policy: data, etag: strongTag(headers?.etag) }
}

export async function putPolicy(policy: Policy, etag: string) {
  const { data, headers } = await http.put<Policy>('/admin/storage/policy', policy, {
    headers: { 'If-Match': strongTag(etag) },
  })
  return { policy: data, etag: strongTag(headers?.etag) }
}

export async function maintain(type: MaintenanceType, dryRun = true, retentionDays?: number): Promise<{ jobId: string }> {
  return (await http.post<{ jobId: string }>('/admin/storage/maintenance', { type, dryRun, retentionDays })).data
}
