import { http } from './http'

export interface AuditEventDto {
  id: string
  at: string
  actorId: string | null
  actorUsername: string | null
  action: string
  resourceType: string
  resourceId: string | null
  ip: string | null
  detail: Record<string, unknown>
}

export interface AuditPageDto {
  items: AuditEventDto[]
  nextCursor: string | null
}

interface AuditQuery {
  actorId?: string
  action?: string
  from?: string
  to?: string
  cursor?: string
  limit?: number
}

export async function listAuditEvents(params: AuditQuery = {}): Promise<AuditPageDto> {
  const response = await http.get<AuditPageDto>('/audit', { params })
  return response.data
}
