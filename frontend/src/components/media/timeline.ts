import { computed, onScopeDispose, ref, shallowRef } from 'vue'
import { errorMessage } from '@/api/http'
import { listTimeline, type MediaKind, type TimelineItem } from '@/api/media'
import { isAccessLost } from '@/components/useFileLocation'
import { useSessionStore } from '@/stores/session'

const PAGE_SIZE = 60

// 后端返回 UTC Instant；分组使用浏览器本地日历，游标则始终使用原字符串。
function localDay(iso: string): string {
  const date = new Date(iso)
  const month = String(date.getMonth() + 1).padStart(2, '0')
  const day = String(date.getDate()).padStart(2, '0')
  return `${date.getFullYear()}-${month}-${day}`
}

export function groupDays(items: TimelineItem[], query: string) {
  const match = query.trim().toLowerCase()
  const days = new Map<string, TimelineItem[]>()
  for (const item of items) {
    if (match && !item.name.toLowerCase().includes(match)) continue
    const day = localDay(item.takenAt)
    const group = days.get(day)
    if (group) group.push(item)
    else days.set(day, [item])
  }
  return Array.from(days, ([day, items]) => ({ day, items }))
}

export function useTimeline() {
  const session = useSessionStore()
  const generation = session.generation
  let disposed = false
  let sequence = 0
  const active = () => !disposed && session.generation === generation
  onScopeDispose(() => { disposed = true })

  const items = shallowRef<TimelineItem[]>([])
  const kind = ref<MediaKind | ''>('')
  const query = ref('')
  const viewerIndex = ref(-1)
  const loading = ref(false)
  const finished = ref(false)
  const error = ref('')
  const loaded = computed(() => items.value.length)
  const groups = computed(() => groupDays(items.value, query.value))
  const visible = computed(() => groups.value.flatMap(group => group.items))

  function clearItems() {
    viewerIndex.value = -1
    items.value = []
    finished.value = false
  }

  async function loadMore() {
    if (!active() || loading.value || finished.value) return
    const request = ++sequence
    const current = () => active() && request === sequence
    const last = items.value.at(-1)
    const cursor = last ? `${last.takenAt}|${last.assetId}` : null
    loading.value = true
    error.value = ''
    try {
      const page = await listTimeline({ cursor, limit: PAGE_SIZE, kind: kind.value || null })
      if (!current()) return
      items.value = items.value.concat(page)
      finished.value = page.length < PAGE_SIZE
    } catch (reason) {
      if (!current()) return
      if (isAccessLost(reason)) {
        clearItems()
        error.value = '无权查看时间线或内容已移除'
      } else {
        error.value = errorMessage(reason, '') || '加载时间线失败'
      }
    } finally {
      if (current()) loading.value = false
    }
  }

  function switchKind(next: MediaKind | '') {
    if (!active() || kind.value === next) return
    kind.value = next
    query.value = ''
    return reload()
  }

  function reload() {
    if (!active()) return
    clearItems()
    loading.value = false
    return loadMore()
  }

  return { kind, query, groups, visible, viewerIndex, loaded, loading, finished, error, loadMore, reload, switchKind }
}
