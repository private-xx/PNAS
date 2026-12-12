import { http } from './http'

export interface Policy {
  retentionDays: number
  trashEnabled: boolean
  gcEnabled: boolean
}

export type MaintenanceType = 'TRASH' | 'GC'

export async function getPolicy(): Promise<Policy> {
  return (await http.get<Policy>('/admin/storage/policy')).data
}

export async function putPolicy(policy: Policy): Promise<Policy> {
  return (await http.put<Policy>('/admin/storage/policy', policy)).data
}

export async function maintain(type: MaintenanceType, dryRun = true, retentionDays?: number): Promise<{ jobId: string }> {
  return (await http.post<{ jobId: string }>('/admin/storage/maintenance', { type, dryRun, retentionDays })).data
}
