import { http } from './http'

export type NotificationLevel = 'INFO' | 'WARN' | 'CRITICAL'

export interface NotificationDto {
  id: string
  level: NotificationLevel
  category: string
  title: string
  body: string
  readAt: string | null
  createdAt: string
}

export interface NotificationPageDto {
  items: NotificationDto[]
  nextCursor: string | null
}

interface NotificationQuery {
  unreadOnly?: boolean
  cursor?: string
  limit?: number
}

export async function listNotifications(params: NotificationQuery = {}): Promise<NotificationPageDto> {
  return (await http.get<NotificationPageDto>('/notifications', { params })).data
}

export async function getUnreadCount(): Promise<number> {
  return (await http.get<{ unreadCount: number }>('/notifications/unread-count')).data.unreadCount
}

export async function markNotificationRead(id: string): Promise<NotificationDto> {
  return (await http.post<NotificationDto>(`/notifications/${id}/read`)).data
}

export async function markAllNotificationsRead(): Promise<{ updated: number }> {
  return (await http.post<{ updated: number }>('/notifications/read-all')).data
}
