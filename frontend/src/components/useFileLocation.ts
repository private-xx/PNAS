import { computed, ref } from 'vue'
import { getHome, listNodes, listSharedRoots, type NodeDto } from '@/api/nodes'
import { errorMessage } from '@/api/http'

export type FileArea = 'home' | 'shared' | 'trash'

export function isAccessLost(error: unknown): boolean {
  const status = (error as { response?: { status?: number } })?.response?.status
  return status === 403 || status === 404
}

export function useFileLocation() {
  const area = ref<FileArea>('home')
  const homeId = ref<string | null>(null)
  // 共享入口本身不入栈；第一段始终是所选共享根，绝不沿 parentId 向上找。
  const crumbs = ref<NodeDto[]>([])
  const nodes = ref<NodeDto[]>([])
  const loading = ref(false)
  const error = ref('')
  let sequence = 0

  const current = computed(() => crumbs.value.at(-1))
  const shareRootId = computed(() => area.value === 'shared' ? crumbs.value[0]?.id : undefined)
  const currentParentId = computed(() => current.value?.id ?? (area.value === 'home' ? homeId.value : null))
  const ready = ref(false)
  function allows(action: 'CREATE' | 'UPLOAD') {
    return ready.value && !!currentParentId.value && (!current.value || current.value.capabilities.includes(action))
  }
  const canCreate = computed(() => allows('CREATE'))
  const uploadParentId = computed(() => allows('UPLOAD') ? currentParentId.value : null)

  async function listAt(depth: number): Promise<NodeDto[]> {
    if (area.value === 'trash') return listNodes(null, true)
    if (depth === 0) {
      if (area.value === 'shared') return listSharedRoots()
      return listNodes(homeId.value)
    }
    return listNodes(crumbs.value[depth - 1].id, false, shareRootId.value)
  }

  async function load(refreshDirectory = false, notice = ''): Promise<void> {
    const request = ++sequence
    loading.value = true
    ready.value = false
    error.value = notice
    nodes.value = []
    try {
      if (area.value === 'home' && !homeId.value) {
        const home = await getHome()
        if (request !== sequence) return
        if (!home.id) throw new Error('无法取得我的文件根目录')
        homeId.value = home.id
      }
      const depth = crumbs.value.length
      // 列表只返回子项，刷新或回到上级时需从入口/父列表重新取得目录能力。
      if (refreshDirectory && depth) {
        const siblings = await listAt(depth - 1)
        if (request !== sequence) return
        const updated = siblings.find(node => node.id === current.value?.id)
        if (!updated) return backToEntry()
        crumbs.value[depth - 1] = updated
      }
      const items = await listAt(depth)
      if (request !== sequence) return
      nodes.value = items
      ready.value = true
    } catch (reason) {
      if (request !== sequence) return
      if (crumbs.value.length && isAccessLost(reason)) return backToEntry()
      error.value = errorMessage(reason, '加载目录失败')
    } finally {
      if (request === sequence) loading.value = false
    }
  }

  function switchArea(next: FileArea) {
    area.value = next
    crumbs.value = []
    return load()
  }

  function backToEntry() {
    crumbs.value = []
    return load(false, '目录已不可用或权限已变更，已返回入口')
  }

  function openDir(node: NodeDto) {
    if (area.value === 'trash' || node.kind !== 'DIR' || !node.capabilities.includes('READ')) return
    crumbs.value = [...crumbs.value, node]
    return load()
  }

  function goCrumb(index: number) {
    crumbs.value = crumbs.value.slice(0, index + 1)
    return load(true)
  }

  return {
    area, crumbs, current, nodes, loading, error, shareRootId, currentParentId, canCreate, uploadParentId,
    switchArea, openDir, goCrumb, backToEntry, reload: () => load(true),
  }
}
