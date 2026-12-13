import { computed, getCurrentScope, onScopeDispose, ref, shallowRef } from 'vue'
import { getHome, listNodes, listSharedRoots, type NodeDto } from '@/api/nodes'
import { errorMessage } from '@/api/http'
import { useSessionStore } from '@/stores/session'

export type FileArea = 'home' | 'shared' | 'trash'
interface Position { area: FileArea; ids: string[] }
interface LoadOptions { index?: number; opening?: boolean; notice?: string }

export function isAccessLost(error: unknown): boolean {
  const status = (error as { response?: { status?: number } })?.response?.status
  return status === 403 || status === 404
}

function under(item: Position, prefix: Position) {
  return item.area === prefix.area && prefix.ids.every((id, i) => item.ids[i] === id)
}

function readable(node: NodeDto) {
  return node.kind === 'DIR' && node.capabilities.includes('READ')
}

export function useFileLocation() {
  const area = ref<FileArea>('home')
  const homeId = ref<string | null>(null)
  // 共享入口本身不入栈；第一段始终是所选共享根，绝不沿 parentId 向上找。
  const crumbs = ref<NodeDto[]>([])
  const nodes = ref<NodeDto[]>([])
  const loading = ref(false)
  const error = ref('')
  const session = useSessionStore()
  const generation = session.generation
  let sequence = 0
  let disposed = false
  if (getCurrentScope()) onScopeDispose(() => { disposed = true })

  const current = computed(() => crumbs.value.at(-1))
  const shareRootId = computed(() => area.value === 'shared' ? crumbs.value[0]?.id : undefined)
  const currentParentId = computed(() => current.value?.id ?? (area.value === 'home' ? homeId.value : null))
  const ready = ref(false)
  function allows(action: 'CREATE' | 'UPLOAD') {
    return ready.value && !!currentParentId.value && (!current.value || current.value.capabilities.includes(action))
  }
  const canCreate = computed(() => allows('CREATE'))
  const uploadParentId = computed(() => allows('UPLOAD') ? currentParentId.value : null)

  const history = ref<Position[]>([])
  const cursor = ref(-1)
  // 当前入口整体失权时，光标停在删除位置之前，错误页自身不计入历史。
  const between = ref(false)
  const backIndex = computed(() => between.value ? cursor.value : cursor.value - 1)
  const canBack = computed(() => backIndex.value >= 0)
  const canForward = computed(() => cursor.value + 1 < history.value.length)
  const retry = shallowRef<{ target: Position; index?: number }>()

  function position(): Position {
    return { area: area.value, ids: crumbs.value.map(node => node.id) }
  }

  function commit(target: Position, index?: number) {
    between.value = false
    if (index !== undefined) {
      cursor.value = index
      return
    }
    const previous = history.value[cursor.value]
    if (previous && under(previous, target) && previous.ids.length === target.ids.length) return
    history.value.splice(cursor.value + 1, Infinity, target)
    cursor.value++
  }

  // 仅删除失效分支；同一目录通过另一个共享根打开时是独立位置。
  function forget(prefix: Position, index = cursor.value, unavailable = false) {
    const previous = history.value[cursor.value]
    const keep = (item: Position) => !under(item, prefix)
    if (unavailable) {
      const before = history.value.slice(0, cursor.value + 1).filter(keep)
      between.value = between.value || !previous || !keep(previous)
      history.value = [...before, ...history.value.slice(cursor.value + 1).filter(keep)]
      cursor.value = before.length - 1
      return
    }
    const past = history.value.slice(0, index + 1).filter(keep)
    const future = history.value.slice(index + 1).filter(keep)
    // 失权发生在后退/前进途中时，入口应在目标原位，而不是追加到历史末尾。
    const isEntry = (item?: Position) => item?.area === prefix.area && !item.ids.length
    if (isEntry(past.at(-1))) past.pop()
    if (isEntry(future[0])) future.shift()
    history.value = [...past, { area: prefix.area, ids: [] }, ...future]
    // 原位置仍有效时先保留游标，入口重读也可能因断网失败。
    const retained = history.value.indexOf(previous)
    cursor.value = retained < 0 ? past.length : retained
    return past.length
  }

  function recover(prefix: Position, index?: number) {
    const entry = forget(prefix, index)
    area.value = prefix.area
    // 必须同步换引用且只换一次：上传按视图区分回执，批处理随后写入脱敏结果。
    crumbs.value = []
    return load(position(), { index: entry, notice: '目录已不可用或权限已变更，已返回入口' })
  }

  async function load(target: Position, { index, opening, notice = '' }: LoadOptions = {}): Promise<void> {
    if (disposed || generation !== session.generation) return
    const request = ++sequence
    const stale = () => disposed || generation !== session.generation || request !== sequence
    loading.value = true
    ready.value = false
    retry.value = undefined
    error.value = notice
    nodes.value = []
    const { ids, area: next } = target
    const shared = next === 'shared'
    // 单步进入使用本次列表里的可读节点。历史、上级和刷新一律从入口重验。
    const path = opening ? [...crumbs.value] : []
    let home = homeId.value
    function list() {
      const parent = path.at(-1)
      if (parent) return listNodes(parent.id, false, shared ? ids[0] : undefined)
      if (shared) return listSharedRoots()
      return next === 'trash' ? listNodes(null, true) : listNodes(home)
    }
    try {
      if (next === 'home' && !opening) {
        home = (await getHome()).id
        if (stale()) return
        if (!home) throw new Error('无法取得我的文件根目录')
      }
      let items = await list()
      if (stale()) return
      for (const id of ids.slice(path.length)) {
        const node = items.find(item => item.id === id && readable(item))
        if (!node) return recover({ area: next, ids: ids.slice(0, path.length + 1) }, index)
        path.push(node)
        items = await list()
        if (stale()) return
      }
      homeId.value = home
      area.value = next
      // 刷新不能替换数组，否则会丢弃同一视图的其他上传完成回调。
      crumbs.value.splice(0, crumbs.value.length, ...path)
      nodes.value = items
      ready.value = true
      commit(target, index)
    } catch (reason) {
      if (stale()) return
      if (isAccessLost(reason)) {
        if (path.length) return recover({ area: next, ids: ids.slice(0, path.length) }, index)
        // 入口本身不可用，不能无限回退重试。
        forget({ area: next, ids: [] }, index, true)
        area.value = next
        if (crumbs.value.length) crumbs.value = []
        if (next === 'home') homeId.value = null
        error.value = '目录已不可用或权限已变更，请重试'
        return
      }
      retry.value = { target, index }
      error.value = errorMessage(reason, '加载目录失败')
    } finally {
      if (!stale()) loading.value = false
    }
  }

  function switchArea(next: FileArea) {
    area.value = next
    crumbs.value = []
    return load(position())
  }

  function openDir(node: NodeDto) {
    if (!ready.value || area.value === 'trash') return
    const item = nodes.value.find(row => row.id === node.id && readable(row))
    if (!item) return
    crumbs.value = [...crumbs.value, item]
    return load(position(), { opening: true })
  }

  function goCrumb(index: number) {
    if (index < -1 || index >= crumbs.value.length - 1) return
    crumbs.value = crumbs.value.slice(0, index + 1)
    return load(position())
  }

  async function travel(index: number) {
    const target = history.value[index]
    if (!target) return
    // 导航开始即隔离旧回调；路径和游标只在整条链验证成功后切换。
    crumbs.value = [...crumbs.value]
    await load(target, { index })
  }

  return {
    area, crumbs, current, nodes, loading, ready, error, shareRootId, currentParentId, canCreate, uploadParentId,
    switchArea, openDir, goCrumb, backToEntry: () => recover(position()),
    loadFailed: computed(() => !!retry.value),
    reload: () => retry.value ? load(retry.value.target, { index: retry.value.index }) : load(position()),
    canBack, canForward, back: () => travel(backIndex.value), forward: () => travel(cursor.value + 1),
  }
}
