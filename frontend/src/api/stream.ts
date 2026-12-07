import { http } from './http'

export type LibraryType = 'MOVIE' | 'TV' | 'PHOTO'
export type TranscodeStatus = 'PENDING' | 'RUNNING' | 'READY' | 'DIRECT' | 'FAILED'

export interface LibraryDto {
  id: string
  name: string
  rootNodeId: string
  type: LibraryType
  options: Record<string, unknown>
  itemCount: number
}

export interface LibraryInput {
  name?: string | null
  rootNodeId?: string | null
  type?: LibraryType | null
  options?: Record<string, unknown> | null
}

export interface LibraryItemDto {
  id: string
  libraryId: string
  nodeId: string
  title: string
  releaseYear: number | null
  seasonNo: number | null
  episodeNo: number | null
  overview: string
  posterSha: string | null
  meta: Record<string, unknown>
  manualOverride: boolean
  durationMs: number | null
  hasThumb: boolean
  transcodeStatus: TranscodeStatus | null
  progress: PlaybackProgressDto
}

export interface UpdateLibraryItemInput {
  title?: string
  releaseYear?: number | null
  seasonNo?: number | null
  episodeNo?: number | null
  overview?: string | null
}

export interface PlaybackProgressDto {
  positionSec: number
  durationSec: number | null
  completed: boolean
}

export interface SavePlaybackProgressInput {
  positionSec: number
  durationSec?: number | null
  completed?: boolean | null
}

interface StreamMediaInfo {
  transcodeStatus: TranscodeStatus | null
  profiles: string[]
  videoCodec: string | null
  audioCodec: string | null
  width: number | null
  height: number | null
  durationMs: number | null
}

export interface StreamTicketDto extends StreamMediaInfo {
  ticket: string
  expiresAt: string
  mode: 'DIRECT' | 'HLS' | 'TRANSCODING'
  directUrl: string
  hlsUrl: string | null
}

export interface StreamStatusDto extends StreamMediaInfo {
  error: string | null
}

export async function listLibraries(): Promise<LibraryDto[]> {
  return (await http.get<LibraryDto[]>('/libraries')).data
}

export async function createLibrary(input: LibraryInput): Promise<LibraryDto> {
  return (await http.post<LibraryDto>('/libraries', input)).data
}

export async function updateLibrary(id: string, input: LibraryInput): Promise<LibraryDto> {
  return (await http.patch<LibraryDto>(`/libraries/${id}`, input)).data
}

export async function deleteLibrary(id: string): Promise<void> {
  await http.delete(`/libraries/${id}`)
}

export async function scanLibrary(id: string): Promise<{ jobId: string }> {
  return (await http.post<{ jobId: string }>(`/libraries/${id}/scan`)).data
}

function itemsPath(libraryId: string) {
  return `/libraries/${libraryId}/items`
}

export async function listLibraryItems(libraryId: string, q?: string): Promise<LibraryItemDto[]> {
  return (await http.get<LibraryItemDto[]>(itemsPath(libraryId), { params: { q } })).data
}

export async function getLibraryItem(libraryId: string, itemId: string): Promise<LibraryItemDto> {
  return (await http.get<LibraryItemDto>(`${itemsPath(libraryId)}/${itemId}`)).data
}

export async function updateLibraryItem(libraryId: string, itemId: string, input: UpdateLibraryItemInput): Promise<LibraryItemDto> {
  return (await http.patch<LibraryItemDto>(`${itemsPath(libraryId)}/${itemId}`, input)).data
}

export async function uploadLibraryPoster(libraryId: string, itemId: string, file: File): Promise<LibraryItemDto> {
  const response = await http.put<LibraryItemDto>(`${itemsPath(libraryId)}/${itemId}/poster`, file, {
    headers: { 'Content-Type': file.type || 'application/octet-stream' },
  })
  return response.data
}

export function libraryPosterUrl(libraryId: string, itemId: string, posterSha: string): string {
  return `/api/v1${itemsPath(libraryId)}/${itemId}/poster?v=${encodeURIComponent(posterSha)}`
}

export async function issueStreamTicket(nodeId: string, forceTranscode = false, signal?: AbortSignal): Promise<StreamTicketDto> {
  return (await http.post<StreamTicketDto>('/stream/ticket', { nodeId, forceTranscode }, { signal })).data
}

export async function triggerTranscode(nodeId: string, signal?: AbortSignal): Promise<{ jobId: string }> {
  return (await http.post<{ jobId: string }>(`/stream/${nodeId}/transcode`, undefined, { signal })).data
}

export async function getStreamStatus(nodeId: string, signal?: AbortSignal): Promise<StreamStatusDto> {
  return (await http.get<StreamStatusDto>(`/stream/${nodeId}/status`, { signal })).data
}

export async function getPlaybackProgress(nodeId: string, signal?: AbortSignal): Promise<PlaybackProgressDto> {
  return (await http.get<PlaybackProgressDto>(`/stream/progress/${nodeId}`, { signal })).data
}

export async function savePlaybackProgress(nodeId: string, body: SavePlaybackProgressInput): Promise<PlaybackProgressDto> {
  return (await http.put<PlaybackProgressDto>(`/stream/progress/${nodeId}`, body)).data
}
