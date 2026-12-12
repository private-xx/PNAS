import { http } from './http'

export interface NodeDto {
  id: string
  parentId: string | null
  name: string
  kind: 'DIR' | 'FILE'
  sizeBytes: number
  updatedAt: string
  trashedAt: string | null
  ownerDisplayName: string
  capabilities: string[]
}

export interface VersionDto {
  versionNo: number
  sizeBytes: number
  mimeType: string
  manifestSha256: string
  createdAt: string
}

export async function getHome(): Promise<{ id: string }> {
  const response = await http.get<{ id: string }>('/nodes/home')
  return response.data
}

export async function listSharedRoots(): Promise<NodeDto[]> {
  const response = await http.get<NodeDto[]>('/nodes/shared-with-me')
  return response.data
}

export async function listNodes(parentId: string | null, trash = false, shareRootId?: string): Promise<NodeDto[]> {
  const params: Record<string, unknown> = {}
  if (parentId) {
    params.parentId = parentId
  }
  if (shareRootId) {
    params.shareRootId = shareRootId
  }
  if (trash) {
    params.trash = true
  }
  const response = await http.get<NodeDto[]>('/nodes', { params })
  return response.data
}

export async function createDir(parentId: string | null, name: string): Promise<NodeDto> {
  const response = await http.post<NodeDto>('/nodes', { parentId, name })
  return response.data
}

export async function renameNode(id: string, name: string): Promise<NodeDto> {
  const response = await http.patch<NodeDto>(`/nodes/${id}`, { name })
  return response.data
}

export async function trashNode(id: string): Promise<void> {
  await http.delete(`/nodes/${id}`)
}

export async function restoreNode(id: string): Promise<NodeDto> {
  const response = await http.post<NodeDto>(`/nodes/${id}/restore`)
  return response.data
}

export async function listVersions(id: string): Promise<VersionDto[]> {
  const response = await http.get<VersionDto[]>(`/nodes/${id}/versions`)
  return response.data
}

/** 下载直链(鉴权走 Cookie;若将来需要一次性票据应替换为票据 URL)。 */
export function contentUrl(id: string): string {
  return `/api/v1/nodes/${id}/content`
}

export async function transfer(id: string, op: 'move' | 'copy', destParentId: string, name?: string): Promise<NodeDto> {
  const response = await http.post<NodeDto>(`/nodes/${id}/${op}`, { destParentId, name })
  return response.data
}

export async function rollback(id: string, no: number, expectedCurrentVersionNo: number): Promise<VersionDto> {
  const response = await http.post<VersionDto>(`/nodes/${id}/versions/${no}/rollback`, { expectedCurrentVersionNo })
  return response.data
}

export async function purge(id: string, trashedAt: string): Promise<void> {
  await http.delete(`/nodes/${id}/permanent`, { params: { trashedAt } })
}

export function versionContentUrl(id: string, no: number): string {
  return `/api/v1/nodes/${id}/versions/${no}/content`
}
