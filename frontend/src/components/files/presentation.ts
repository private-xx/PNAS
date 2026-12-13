import type { NodeDto } from '@/api/nodes'
import type { TimelineItem } from '@/api/media'
import type { BatchAction } from '../fileBatch'

export type SortKey = 'name' | 'updatedAt' | 'sizeBytes'
export type FileCommand = BatchAction | 'rename' | 'history' | 'share' | 'download'
export interface CommandItem { action: FileCommand; label: string }

const names = new Intl.Collator('zh-CN', { numeric: true, sensitivity: 'base' })
export function visibleNodes(rows: NodeDto[], query: string, key: SortKey, descending: boolean): NodeDto[] {
  const text = query.trim().toLowerCase()
  return rows.filter(row => row.name.toLowerCase().includes(text)).sort((a, b) => {
    if (a.kind !== b.kind) return a.kind === 'DIR' ? -1 : 1
    if (key === 'sizeBytes' && a.kind === 'DIR') return names.compare(a.name, b.name)
    const diff = key === 'name' ? names.compare(a.name, b.name)
      : key === 'sizeBytes' ? a.sizeBytes - b.sizeBytes : Date.parse(a.updatedAt) - Date.parse(b.updatedAt)
    return (descending ? -diff : diff) || names.compare(a.name, b.name)
  })
}

function readableFile(row: NodeDto) {
  return row.kind === 'FILE' && row.capabilities.includes('READ')
}

export function recentFiles(rows: NodeDto[]): NodeDto[] {
  return visibleNodes(rows.filter(readableFile), '', 'updatedAt', true).slice(0, 4)
}

export function matchThumbs(rows: NodeDto[], media: TimelineItem[]): Map<string, TimelineItem> {
  const ids = new Set(rows.filter(readableFile).map(row => row.id))
  return new Map(media.filter(item => ids.has(item.nodeId) && item.thumbStatus === 'READY' && item.assetId)
    .map(item => [item.nodeId, item]))
}

// NodeDto 不含 MIME。扩展名只决定图形与是否值得查询，绝不用名称关联资产。
function extension(name: string) {
  const clean = name.replace(/( \(restored(?: \d+)?\))+$/, '')
  return clean.match(/\.([a-z0-9]+)$/i)?.[1]?.toLowerCase() ?? ''
}
const image = /^(jpe?g|png|gif|bmp|tiff?|webp|heic|heif|avif)$/
const video = /^(mp4|m4v|mov|webm|mkv|avi)$/
export function mediaCandidate(row: NodeDto) {
  const ext = extension(row.name)
  return readableFile(row) && (image.test(ext) || video.test(ext))
}

export function fileType(row: NodeDto) {
  const ext = extension(row.name)
  const tag = ext.length <= 5 && ext ? ext.toUpperCase() : 'FILE'
  if (row.kind === 'DIR') return { tag, label: '文件夹', icon: 'Folder', color: '#218de9' }
  if (image.test(ext)) return { tag, label: '图片', icon: 'Image', color: '#1689f9' }
  if (video.test(ext)) return { tag, label: '视频', icon: 'Video', color: '#9051ef' }
  if (/^(pptx?|key|odp)$/.test(ext)) return { tag, label: '演示文稿', icon: 'Presentation', color: '#f58036' }
  if (/^(xlsx?|csv|numbers|ods)$/.test(ext)) return { tag, label: '电子表格', icon: 'FileSpreadsheet', color: '#0eb779' }
  if (ext === 'pdf') return { tag, label: 'PDF 文稿', icon: 'FileText', color: '#f34b45' }
  if (/^(docx?|pages|txt|md|rtf|odt)$/.test(ext)) return { tag, label: '文稿', icon: 'FileText', color: '#4086fa' }
  if (/^(mp3|wav|aac|flac|m4a|ogg)$/.test(ext)) return { tag, label: '音频', icon: 'Music', color: '#e54781' }
  if (/^(zip|gz|rar|tar|7z)$/.test(ext)) return { tag, label: '压缩包', icon: 'FileArchive', color: '#ba8435' }
  return { tag, label: '文件', icon: 'File', color: '#77869a' }
}

const shortDate = new Intl.DateTimeFormat('zh-CN', { month: 'short', day: 'numeric' })
const longDate = new Intl.DateTimeFormat('zh-CN', { year: 'numeric', month: 'short', day: 'numeric' })
export function dateText(iso: string) {
  const date = new Date(iso)
  if (!Number.isFinite(date.getTime())) return '—'
  const now = new Date()
  const today = now.toDateString()
  const thisYear = now.getFullYear()
  now.setDate(now.getDate() - 1)
  const day = date.toDateString()
  if (day === today || day === now.toDateString()) {
    return `${day === today ? '今天' : '昨天'} ${date.toTimeString().slice(0, 5)}`
  }
  return (date.getFullYear() === thisYear ? shortDate : longDate).format(date)
}
