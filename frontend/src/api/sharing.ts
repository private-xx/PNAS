import { http } from './http'

export interface Target {
  principalType: 'USER' | 'GROUP'
  principalId: string
  displayName: string
}

export interface AclEntry extends Pick<Target, 'principalType' | 'principalId'> {
  perms: string
  inherit: boolean
}

export async function findTargets(id: string, q: string): Promise<Target[]> {
  const response = await http.get<Target[]>(`/nodes/${id}/share-targets`, { params: { q } })
  return response.data
}

// 服务端兼容不带条件的旧客户端；本页面不能回退到无条件覆盖。
function requireEtag(etag: unknown): string {
  if (typeof etag !== 'string' || !etag.trim()) throw new Error('缺少共享设置 ETag，请重新加载')
  return etag
}

export async function getAcl(id: string): Promise<{ entries: AclEntry[]; etag: string }> {
  const response = await http.get<AclEntry[]>(`/nodes/${id}/acl`)
  return { entries: response.data, etag: requireEtag(response.headers.etag) }
}

export async function putAcl(id: string, entries: AclEntry[], etag: string): Promise<void> {
  const body = entries.map(({ principalType, principalId, perms, inherit }) => ({
    principalType, principalId, perms, inherit,
  }))
  await http.put(`/nodes/${id}/acl`, body, { headers: { 'If-Match': requireEtag(etag) } })
}
