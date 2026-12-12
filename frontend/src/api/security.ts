import { http } from './http'

export interface SessionDto {
  id: string
  clientIp: string | null
  userAgent: string | null
  createdAt: string
  lastSeenAt: string | null
  expiresAt: string
  current: boolean
}

interface RevokedSessionsDto {
  revoked: number
}

export async function listMySessions(): Promise<SessionDto[]> {
  return (await http.get<SessionDto[]>('/auth/sessions')).data
}

export async function revokeMySession(id: string): Promise<void> {
  await http.delete(`/auth/sessions/${id}`)
}

export async function revokeOtherSessions(): Promise<RevokedSessionsDto> {
  return (await http.post<RevokedSessionsDto>('/auth/sessions/revoke-others')).data
}

export type UserStatus = 'ACTIVE' | 'DISABLED'

export interface UserAdminDto {
  id: string
  username: string
  displayName: string
  role: 'ADMIN' | 'MEMBER'
  status: UserStatus
  createdAt: string
  activeSessionCount: number
}

export interface CreateUserInput {
  username: string
  displayName: string
  password: string
}

export async function listUsers(): Promise<UserAdminDto[]> {
  return (await http.get<UserAdminDto[]>('/users')).data
}

export async function createUser(input: CreateUserInput): Promise<Pick<UserAdminDto, 'id' | 'username' | 'role'>> {
  return (await http.post<Pick<UserAdminDto, 'id' | 'username' | 'role'>>('/users', input)).data
}

export async function updateUserStatus(id: string, status: UserStatus): Promise<void> {
  await http.patch(`/users/${id}/status`, { status })
}

export async function revokeUserSessions(id: string): Promise<RevokedSessionsDto> {
  return (await http.post<RevokedSessionsDto>(`/users/${id}/revoke-sessions`)).data
}

export type WebhookLevel = 'INFO' | 'WARN' | 'CRITICAL'

export interface WebhookConfigDto {
  enabled: boolean
  url: string
  hasSecret: boolean
  minLevel: WebhookLevel
  allowPrivateAddresses: boolean
}

export interface UpdateWebhookInput {
  enabled?: boolean
  url?: string
  /** 省略时保留现有密钥，空字符串会清空密钥。 */
  secret?: string
  minLevel?: WebhookLevel
}

export interface WebhookTestResultDto {
  ok: boolean
  statusCode: number | null
  message: string
}

export async function getWebhookSettings(): Promise<WebhookConfigDto> {
  return (await http.get<WebhookConfigDto>('/admin/settings/webhook')).data
}

export async function updateWebhookSettings(input: UpdateWebhookInput): Promise<WebhookConfigDto> {
  return (await http.put<WebhookConfigDto>('/admin/settings/webhook', input)).data
}

export async function testWebhookSettings(): Promise<WebhookTestResultDto> {
  return (await http.post<WebhookTestResultDto>('/admin/settings/webhook/test')).data
}

export type UserPatch = Partial<Pick<UserAdminDto, 'displayName' | 'role'>>

export async function updateUser(id: string, patch: UserPatch): Promise<UserAdminDto> {
  return (await http.patch<UserAdminDto>(`/users/${id}`, patch)).data
}

export interface GroupDto {
  id: string
  name: string
  members: { id: string; username: string }[]
}

export async function listGroups(): Promise<GroupDto[]> {
  return (await http.get<GroupDto[]>('/groups')).data
}

export async function saveGroup(name: string, id?: string): Promise<GroupDto> {
  return id
    ? (await http.patch<GroupDto>(`/groups/${id}`, { name })).data
    : (await http.post<GroupDto>('/groups', { name })).data
}

export async function setMembership(id: string, userId: string, add: boolean): Promise<GroupDto> {
  return add
    ? (await http.post<GroupDto>(`/groups/${id}/members`, { userId })).data
    : (await http.delete<GroupDto>(`/groups/${id}/members/${userId}`)).data
}

export async function deleteGroup(id: string): Promise<void> {
  await http.delete(`/groups/${id}`)
}
