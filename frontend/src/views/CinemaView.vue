<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { errorMessage } from '@/api/http'
import * as nodesApi from '@/api/nodes'
import * as streamApi from '@/api/stream'
import type {
  LibraryDto, LibraryItemDto, LibraryType, PlaybackProgressDto, TranscodeStatus, UpdateLibraryItemInput,
} from '@/api/stream'
import { isAccessLost } from '@/components/useFileLocation'
import Icon from '@/ui/Icon.vue'
import PageTools from '@/ui/PageTools.vue'
import { useSessionStore } from '@/stores/session'
import { durationText } from '@/utils/format'

const session = useSessionStore()
const libraryLabels: Record<LibraryType, string> = { MOVIE: '电影', TV: '剧集', PHOTO: '照片' }
const statusLabels: Record<TranscodeStatus, string> = {
  PENDING: '排队中', RUNNING: '转码中', READY: 'HLS 就绪', DIRECT: '可直放', FAILED: '转码失败',
}
const generation = session.generation
let mounted = true
const active = () => mounted && session.generation === generation
const admin = () => active() && session.isAdmin
const libraries = ref<LibraryDto[]>([])
const libraryId = ref('')
const library = computed(() => libraries.value.find((entry) => entry.id === libraryId.value))
const librariesLoading = ref(false)
const failure = ref('')
const itemsLoading = ref(false)
const items = ref<LibraryItemDto[]>([])
const searchText = ref('')
const activeSearch = ref('')
const brokenPosters = reactive(new Set<string>())
const scanIds = reactive(new Set<string>())
const panel = ref<HTMLDialogElement>()
const action = ref<'create' | 'edit' | 'delete'>('create')
const panelError = ref('')
const panelOpen = ref(false)
const saving = ref(false)
let librariesRequest = 0
let itemsRequest = 0

// 首次播放才加载；单个节点失权时保留空控制器，继续接收其他节点的在途回执。
const VideoPlayerDialog = shallowRef<typeof import('@/components/VideoPlayerDialog.vue').default>()
const playerFailed = ref(false)
const retryPlayer = ref<HTMLButtonElement>()
const playerOpen = ref(false)
const playingItem = shallowRef<LibraryItemDto | null>(null)
const playingPhotoLibrary = ref(false)

const dirsLoading = ref(false)
const rootDirs = ref<nodesApi.NodeDto[]>([])
const libraryForm = reactive({ name: '', type: 'MOVIE' as LibraryType, rootNodeId: '' })

const loadingEditNodeId = ref<string>()
const editItem = shallowRef<LibraryItemDto | null>(null)
const posterFile = shallowRef<File | null>(null)
const editForm = reactive({
  title: '',
  releaseYear: null as number | null | '',
  seasonNo: null as number | null | '',
  episodeNo: null as number | null | '',
  overview: '',
})
let panelRequest = 0

function loseAccess() {
  if (!active()) return
  librariesRequest++
  itemsRequest++
  librariesLoading.value = itemsLoading.value = false
  closePanel()
  playerOpen.value = false
  playingItem.value = null
  VideoPlayerDialog.value = undefined
  playerFailed.value = false
  libraries.value = []
  libraryId.value = ''
  failure.value = '媒体已移除或访问权限已变更'
}

function onPlaybackLost(target?: Pick<LibraryItemDto, 'libraryId' | 'nodeId'>) {
  if (!target) return loseAccess()
  if (!active() || target.libraryId !== libraryId.value) return
  // 关闭后的 PUT 仍可能失权。只移除原节点，不中断另一部影片，也不让旧列表把它带回来。
  itemsRequest++
  itemsLoading.value = false
  items.value = items.value.filter(item => item.nodeId !== target.nodeId)
  if (playingItem.value?.nodeId === target.nodeId) {
    playerOpen.value = false
    playingItem.value = null
  }
  if (loadingEditNodeId.value === target.nodeId || editItem.value?.nodeId === target.nodeId) closePanel()
  failure.value = '媒体已移除或访问权限已变更'
}

async function loadLibraries(preferredId?: string) {
  const id = ++librariesRequest
  librariesLoading.value = true
  failure.value = ''
  try {
    const result = await streamApi.listLibraries()
    if (!active() || id !== librariesRequest) return
    libraries.value = result
    const selected = result.find(entry => entry.id === preferredId)
      ?? result.find(entry => entry.id === libraryId.value)
    const next = selected?.id ?? result[0]?.id ?? ''
    if (next !== libraryId.value) libraryId.value = next
    else if (next) void loadItems()
  } catch (cause) {
    if (!active() || id !== librariesRequest) return
    if (isAccessLost(cause)) return loseAccess()
    failure.value = '媒体库加载失败'
  } finally {
    if (active() && id === librariesRequest) librariesLoading.value = false
  }
}

// 正常刷新以服务端为准；编辑后的复核只更新搜索结果，不回退已收到的播放回执。
let playbackChanges = new Map<string, Partial<LibraryItemDto>>()
async function loadItems(keepPlayback = false) {
  const id = ++itemsRequest
  const target = libraryId.value
  playbackChanges = new Map()
  if (keepPlayback) {
    for (const { nodeId, progress, transcodeStatus } of items.value) {
      playbackChanges.set(nodeId, { progress, transcodeStatus })
    }
  }
  failure.value = ''
  itemsLoading.value = !!target
  if (!target) return
  try {
    const result = await streamApi.listLibraryItems(target, activeSearch.value || undefined)
    if (!active() || id !== itemsRequest) return
    items.value = result.map(item => ({ ...item, ...playbackChanges.get(item.nodeId) }))
    brokenPosters.clear()
  } catch (cause) {
    if (!active() || id !== itemsRequest) return
    if (isAccessLost(cause)) return loseAccess()
    failure.value = '条目加载失败'
  } finally {
    if (active() && id === itemsRequest) itemsLoading.value = false
  }
}

watch(libraryId, () => {
  playerOpen.value = false
  searchText.value = activeSearch.value = ''
  items.value = []
  brokenPosters.clear()
  void loadItems()
}, { flush: 'sync' })

function switchLibrary(event: Event) {
  // 用户主动切库优先于先前的刷新，即使旧库列表最后才返回。
  librariesRequest++
  librariesLoading.value = false
  libraryId.value = (event.target as HTMLSelectElement).value
}

function search() {
  const term = searchText.value.trim()
  if (!library.value || (term === activeSearch.value && itemsLoading.value)) return
  if (term !== activeSearch.value) {
    activeSearch.value = term
    items.value = []
  }
  void loadItems()
}
watch(searchText, value => { if (!value && activeSearch.value) search() })

function posterUrl(item: LibraryItemDto) {
  return item.posterSha ? streamApi.libraryPosterUrl(item.libraryId, item.id, item.posterSha) : ''
}

function hasPoster(item: LibraryItemDto) {
  const url = posterUrl(item)
  return !!url && !brokenPosters.has(url)
}

function onPosterError(event: Event) {
  const url = (event.currentTarget as HTMLImageElement).getAttribute('src')
  if (url) brokenPosters.add(url)
}

function episodeLabel(item: LibraryItemDto) {
  const pad = (value: number) => String(value).padStart(2, '0')
  const season = item.seasonNo == null ? '' : `S${pad(item.seasonNo)}`
  const episode = item.episodeNo == null ? '' : `E${pad(item.episodeNo)}`
  return season + episode
}

function itemDurationLabel(item: LibraryItemDto) {
  const durationMs = item.durationMs ?? (item.progress.durationSec == null ? null : item.progress.durationSec * 1000)
  return durationMs == null ? '' : durationText(durationMs)
}

function progressPercent(item: LibraryItemDto) {
  if (item.progress.completed) return 100
  const duration = item.progress.durationSec ?? (item.durationMs ?? 0) / 1000
  if (!duration) return null
  return Math.min(99, Math.max(0, Math.round(item.progress.positionSec * 100 / duration)))
}

function progressLabel(item: LibraryItemDto) {
  if (item.progress.completed) return '已看完'
  const percent = progressPercent(item)
  return percent == null ? `看到 ${durationText(item.progress.positionSec * 1000)}` : `已观看 ${percent}%`
}

function isPhoto(item: LibraryItemDto) {
  return library.value?.type === 'PHOTO' && item.durationMs == null && item.transcodeStatus == null
}

function reloadPlayer() {
  // 同一文档可能缓存失败的动态模块，刷新后仍由用户主动选择播放。
  window.location.reload()
}

async function openPlayer(item: LibraryItemDto, event: MouseEvent) {
  // Safari 点击按钮不一定聚焦；让模态框关闭时能原位归还焦点。
  if (!active() || playerOpen.value) return
  const button = event.currentTarget as HTMLElement
  button.focus({ preventScroll: true })
  playingItem.value = item
  playingPhotoLibrary.value = library.value?.type === 'PHOTO'
  playerOpen.value = true
  if (VideoPlayerDialog.value) return
  try {
    const player = await import('@/components/VideoPlayerDialog.vue')
    if (!active() || !playerOpen.value || playingItem.value !== item) return
    playerFailed.value = false
    VideoPlayerDialog.value = player.default
  } catch {
    if (!active() || !playerOpen.value || playingItem.value !== item) return
    playerOpen.value = false
    playingItem.value = null
    playerFailed.value = true
    await nextTick()
    if (active()) retryPlayer.value?.focus()
  }
}

function updateNode(nodeId: string, change: Partial<LibraryItemDto>) {
  if (!active()) return
  if (itemsLoading.value) playbackChanges.set(nodeId, { ...playbackChanges.get(nodeId), ...change })
  items.value = items.value.map((item) => item.nodeId === nodeId ? { ...item, ...change } : item)
  const current = playingItem.value
  if (current?.nodeId === nodeId) playingItem.value = { ...current, ...change }
}

function onProgress(nodeId: string, progress: PlaybackProgressDto) {
  updateNode(nodeId, { progress })
}

function onStatus(nodeId: string, transcodeStatus: TranscodeStatus | null) {
  updateNode(nodeId, { transcodeStatus })
}

function closePanel() {
  panelRequest++
  panel.value?.close()
  panelOpen.value = false
  loadingEditNodeId.value = undefined
  posterFile.value = editItem.value = null
  saving.value = false
}

function showPanel(kind: typeof action.value) {
  action.value = kind
  panelError.value = ''
  panelOpen.value = true
  const id = ++panelRequest
  void nextTick(() => { if (admin() && id === panelRequest) panel.value?.showModal() })
  return id
}

async function openCreate() {
  if (!admin()) return
  Object.assign(libraryForm, { name: '', type: 'MOVIE', rootNodeId: '' })
  rootDirs.value = []
  dirsLoading.value = true
  const id = showPanel('create')
  try {
    const dirs = await nodesApi.listNodes(null)
    if (admin() && id === panelRequest) rootDirs.value = dirs.filter(dir => dir.kind === 'DIR')
  } catch {
    if (admin() && id === panelRequest) panelError.value = '无法读取根目录列表，仍可输入目录 UUID。'
  } finally {
    if (admin() && id === panelRequest) dirsLoading.value = false
  }
}

async function createLibrary() {
  if (!admin() || saving.value) return
  const name = libraryForm.name.trim()
  const rootNodeId = libraryForm.rootNodeId.trim()
  if (!name) {
    panelError.value = '请输入媒体库名称。'
    return
  }
  if (!/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(rootNodeId)) {
    panelError.value = '请选择目录或输入有效的目录 UUID。'
    return
  }
  saving.value = true
  const id = panelRequest
  try {
    const created = await streamApi.createLibrary({ name, type: libraryForm.type, rootNodeId })
    if (!admin() || id !== panelRequest) return
    closePanel()
    ElMessage.success('媒体库已创建。')
    void loadLibraries(created.id)
  } catch (cause) {
    if (admin() && id === panelRequest) panelError.value = errorMessage(cause, '创建媒体库失败')
  } finally {
    if (admin() && id === panelRequest) saving.value = false
  }
}

async function scanLibrary() {
  const target = library.value
  if (!admin() || !target || scanIds.has(target.id)) return
  scanIds.add(target.id)
  try {
    await streamApi.scanLibrary(target.id)
    if (admin()) ElMessage.success(`「${target.name}」扫描任务已提交，完成后可刷新列表。`)
  } catch (cause) {
    if (!admin()) return
    if (isAccessLost(cause) && libraryId.value === target.id) return loseAccess()
    const status = (cause as { response?: { status?: number } }).response?.status
    if (status === 409) ElMessage.info(`「${target.name}」已有扫描任务正在排队或运行。`)
    else ElMessage.error(errorMessage(cause, '提交扫描任务失败'))
  } finally {
    scanIds.delete(target.id)
  }
}

async function deleteLibrary() {
  const target = library.value
  if (!admin() || !target || saving.value) return
  saving.value = true
  const id = panelRequest
  try {
    await streamApi.deleteLibrary(target.id)
    if (!admin() || id !== panelRequest) return
    closePanel()
    libraries.value = libraries.value.filter(entry => entry.id !== target.id)
    libraryId.value = libraries.value[0]?.id ?? ''
    ElMessage.success('媒体库已删除。')
  } catch (cause) {
    if (!admin() || id !== panelRequest) return
    if (isAccessLost(cause)) return loseAccess()
    panelError.value = errorMessage(cause, '删除媒体库失败')
  } finally {
    if (admin() && id === panelRequest) saving.value = false
  }
}

async function openEdit(item: LibraryItemDto) {
  if (!admin()) return
  loadingEditNodeId.value = item.nodeId
  const id = showPanel('edit')
  try {
    const current = await streamApi.getLibraryItem(item.libraryId, item.id)
    if (!admin() || id !== panelRequest) return
    editItem.value = current
    Object.assign(editForm, {
      title: current.title,
      releaseYear: current.releaseYear,
      seasonNo: current.seasonNo,
      episodeNo: current.episodeNo,
      overview: current.overview,
    })
  } catch (cause) {
    if (!admin() || id !== panelRequest) return
    if (isAccessLost(cause)) return loseAccess()
    panelError.value = errorMessage(cause, '加载条目失败')
  } finally {
    if (admin() && id === panelRequest) loadingEditNodeId.value = undefined
  }
}

function choosePoster(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  posterFile.value = null
  if (!file) return
  const validType = file.type ? ['image/jpeg', 'image/png'].includes(file.type) : /\.(?:jpe?g|png)$/i.test(file.name)
  if (!validType || file.size === 0 || file.size > 5 * 1024 * 1024) {
    input.value = ''
    panelError.value = '请选择不超过 5 MiB 的 JPEG 或 PNG 图片。'
    return
  }
  panelError.value = ''
  posterFile.value = file
}

function replaceItem(item: LibraryItemDto) {
  // 更新编辑字段，保留弹窗操作期间播放器同步的进度与转码状态。
  items.value = items.value.map((current) => current.id === item.id
    ? { ...item, progress: current.progress, transcodeStatus: current.transcodeStatus }
    : current)
}

async function saveEdit() {
  let current = editItem.value
  if (!admin() || !current || saving.value) return
  const id = panelRequest
  const title = editForm.title.trim()
  if (!title) {
    panelError.value = '请输入标题。'
    return
  }
  const patch: UpdateLibraryItemInput = {}
  if (title !== current.title) patch.title = title
  for (const field of ['releaseYear', 'seasonNo', 'episodeNo'] as const) {
    const value = editForm[field] === '' ? null : editForm[field]
    if (value !== current[field]) patch[field] = value
  }
  if (editForm.overview !== current.overview) patch.overview = editForm.overview

  saving.value = true
  let metadataSaved = false
  try {
    if (Object.keys(patch).length) {
      current = await streamApi.updateLibraryItem(current.libraryId, current.id, patch)
      if (!admin() || id !== panelRequest) return
      editItem.value = current
      replaceItem(current)
      metadataSaved = true
    }
    if (posterFile.value) {
      current = await streamApi.uploadLibraryPoster(current.libraryId, current.id, posterFile.value)
      if (!admin() || id !== panelRequest) return
      brokenPosters.delete(posterUrl(current))
      replaceItem(current)
    }
    if (metadataSaved || posterFile.value) ElMessage.success('媒体条目已更新。')
    closePanel()
  } catch (cause) {
    if (!admin() || id !== panelRequest) return
    if (isAccessLost(cause)) return loseAccess()
    const message = errorMessage(cause, '保存条目失败')
    panelError.value = metadataSaved ? `元数据已保存，海报上传失败。 ${message}` : message
  } finally {
    if (admin() && id === panelRequest) saving.value = false
  }
  // 标题已提交但后续海报上传失败时，也应复核搜索命中和排序。
  if (metadataSaved && patch.title && activeSearch.value) void loadItems(true)
}

onMounted(() => void loadLibraries())
onBeforeUnmount(() => {
  mounted = false
  closePanel()
})
</script>

<template>
  <PageTools>
    <template #search>
      <input v-model="searchText" type="search" enterkeyhint="search" aria-label="搜索当前媒体库" placeholder="搜片名"
        :disabled="!library || librariesLoading" @keydown.enter="!$event.isComposing && search()" />
    </template>
  </PageTools>
  <section class="cinema">
    <header>
      <h1>影音</h1>
      <button class="tool" aria-label="刷新" title="刷新" :disabled="librariesLoading || itemsLoading" @click="loadLibraries()">
        <Icon name="RotateCcw" />
      </button>
      <button v-if="session.isAdmin" class="primary" :disabled="librariesLoading" @click="openCreate"><Icon name="Plus" />新建媒体库</button>
    </header>
    <div v-if="library" class="toolbar">
      <label class="library">
        <Icon name="LibraryBig" />
        <select aria-label="媒体库" :value="libraryId" @change="switchLibrary">
          <option v-for="entry in libraries" :key="entry.id" :value="entry.id">{{ entry.name }} · {{ libraryLabels[entry.type] }} · {{ entry.itemCount }} 项</option>
        </select>
        <Icon name="ChevronDown" />
      </label>
      <template v-if="session.isAdmin">
        <button class="tool" aria-label="扫描当前库" title="扫描当前库" :disabled="scanIds.has(libraryId) || librariesLoading" @click="scanLibrary">
          <Icon name="Search" />{{ scanIds.has(libraryId) ? '提交中…' : '扫描' }}
        </button>
        <button class="tool danger" aria-label="删除当前库" title="删除当前库" :disabled="librariesLoading || itemsLoading" @click="showPanel('delete')">
          <Icon name="Trash2" />
        </button>
      </template>
    </div>
    <div v-if="playerFailed" class="state" role="alert">
      播放器加载失败，请检查网络后重新加载页面。
      <button ref="retryPlayer" @click="reloadPlayer">重新加载</button>
    </div>
    <div v-if="failure" class="state" role="alert">
      {{ failure }}{{ items.length || library ? '，当前内容可能已过期' : '' }}
      <button @click="loadLibraries()">重试</button>
    </div>
    <div v-else-if="librariesLoading || itemsLoading" class="state" role="status">正在加载…</div>
    <div v-else-if="!items.length" class="state empty" role="status">
      <Icon name="Film" />
      <span>{{ !library ? '暂无可访问的媒体库' : activeSearch ? '没有匹配的条目' : '媒体库暂无条目' }}</span>
      <button v-if="activeSearch" @click="searchText = ''">清除搜索</button>
    </div>
    <div v-if="items.length" class="poster-grid">
      <article v-for="item in items" :key="item.id">
        <button type="button" class="card" :aria-label="`${isPhoto(item) ? '查看' : '播放'} ${item.title}`" @click="openPlayer(item, $event)">
          <span class="cover">
            <img v-if="hasPoster(item)" :key="posterUrl(item)" :src="posterUrl(item)" alt="" loading="lazy" @error="onPosterError" />
            <span v-else class="placeholder"><Icon :name="isPhoto(item) ? 'Image' : 'Film'" /><span>{{ item.title }}</span></span>
            <span v-if="itemDurationLabel(item)" class="runtime">{{ itemDurationLabel(item) }}</span>
            <span v-if="item.progress.completed || item.progress.positionSec > 0" class="progress">
              {{ progressLabel(item) }}
              <progress v-if="progressPercent(item) != null" :value="progressPercent(item) ?? 0" max="100" :aria-label="progressLabel(item)" />
            </span>
            <span class="play"><Icon :name="isPhoto(item) ? 'Maximize2' : 'Play'" /></span>
          </span>
          <strong :title="item.title">{{ item.title }}</strong>
          <span class="meta">
            <span v-if="item.releaseYear != null">{{ item.releaseYear }}</span>
            <span v-if="episodeLabel(item)">{{ episodeLabel(item) }}</span>
            <span v-if="!isPhoto(item)" :class="{ danger: item.transcodeStatus === 'FAILED' }">{{ item.transcodeStatus ? statusLabels[item.transcodeStatus] : '待检测' }}</span>
          </span>
        </button>
        <button v-if="session.isAdmin" class="edit" :aria-label="`编辑 ${item.title}`" title="编辑元数据与海报"
          :disabled="librariesLoading || itemsLoading" @click="openEdit(item)"><Icon name="Pencil" /></button>
      </article>
    </div>

    <VideoPlayerDialog v-if="VideoPlayerDialog" v-model="playerOpen" :item="playingItem" :photo-library="playingPhotoLibrary"
      @progress-update="onProgress" @status-update="onStatus" @lost="onPlaybackLost" />

    <dialog v-if="session.isAdmin && panelOpen" ref="panel" aria-labelledby="operation" @cancel.prevent="!saving && closePanel()">
      <h2 id="operation">{{ action === 'delete' ? '删除媒体库' : action === 'create' ? '新建媒体库' : '编辑元数据与海报' }}</h2>
      <p v-if="action === 'delete'">删除媒体库「{{ library?.name }}」？目录中的原文件会保留。</p>
      <form v-else-if="action === 'create'" id="library-form" @submit.prevent="createLibrary">
        <fieldset :disabled="saving">
          <label>名称<input v-model="libraryForm.name" required autocomplete="off" /></label>
          <label>类型<select v-model="libraryForm.type">
            <option v-for="(label, type) in libraryLabels" :key="type" :value="type">{{ label }}</option>
          </select></label>
          <label>绑定目录 UUID<input v-model="libraryForm.rootNodeId" required placeholder="输入 UUID 或使用快捷选择" autocomplete="off" /></label>
          <label v-if="dirsLoading || rootDirs.length">快捷选择
            <select :disabled="dirsLoading" :value="libraryForm.rootNodeId" @change="libraryForm.rootNodeId = ($event.target as HTMLSelectElement).value">
              <option disabled value="">{{ dirsLoading ? '正在加载…' : '根目录下的文件夹' }}</option>
              <option v-for="dir in rootDirs" :key="dir.id" :value="dir.id">{{ dir.name }}</option>
            </select>
          </label>
        </fieldset>
      </form>
      <p v-else-if="loadingEditNodeId" role="status">正在加载…</p>
      <form v-else-if="editItem" id="library-form" @submit.prevent="saveEdit">
        <fieldset :disabled="saving">
          <label>标题<input v-model="editForm.title" required /></label>
          <div class="numbers">
            <label>年份<input v-model.number="editForm.releaseYear" type="number" min="1" max="9999" /></label>
            <label>季号<input v-model.number="editForm.seasonNo" type="number" min="0" max="2147483647" /></label>
            <label>集号<input v-model.number="editForm.episodeNo" type="number" min="0" max="2147483647" /></label>
          </div>
          <label>简介<textarea v-model="editForm.overview" rows="3" /></label>
          <label>海报（JPEG 或 PNG，最多 5 MiB）
            <img v-if="hasPoster(editItem)" :key="posterUrl(editItem)" :src="posterUrl(editItem)" alt="当前海报" @error="onPosterError" />
            <input aria-label="选择海报" type="file" accept="image/jpeg,image/png,.jpg,.jpeg,.png" @change="choosePoster" />
          </label>
        </fieldset>
      </form>
      <p v-if="panelError" role="alert" class="danger">{{ panelError }}</p>
      <footer>
        <button :disabled="saving" @click="closePanel">取消</button>
        <button v-if="action === 'delete'" class="remove" :disabled="saving" @click="deleteLibrary">删除</button>
        <button v-else class="primary" type="submit" form="library-form" :disabled="saving || (action === 'edit' && !editItem)">
          {{ action === 'create' ? '创建' : '保存' }}
        </button>
      </footer>
    </dialog>
  </section>
</template>

<style scoped>
.cinema { --hit: 36px; }
header, .toolbar, footer, button, .state, .library { display: flex; align-items: center; gap: 10px; }
h1, h2 { margin: 0; letter-spacing: -.035em; }
h1 { margin-right: auto; font-size: 30px; line-height: 1.28; font-weight: 680; }
h2 { font-size: 20px; margin-bottom: 20px; }
button, select, input, textarea { color: inherit; border: none; font: inherit; border-radius: 11px; }
button, select { cursor: pointer; }
button { justify-content: center; min-height: var(--hit); padding: 0 15px; background: var(--soft); font-weight: 500; transition: background var(--duration); }
button:disabled { opacity: .5; cursor: default; }
button:enabled:hover { background: var(--chip); }
.primary { background: var(--accent); color: white; gap: 5px; }
.primary:enabled:hover { background: #006ddd; }
button svg, .library svg { width: 18px; height: 18px; flex: none; }
.tool { min-width: var(--hit); padding: 0 9px; gap: 6px; color: var(--deep); }
.toolbar { margin: 22px 0 24px; }
.library { position: relative; min-width: 0; width: min(310px, 100%); margin-right: auto; }
.library select { width: 100%; min-width: 0; height: var(--hit); appearance: none; padding: 0 37px; background: var(--soft); text-overflow: ellipsis; font-weight: 500; }
.library svg { position: absolute; pointer-events: none; color: var(--sub); }
.library svg:first-child { left: 11px; color: var(--active-text); }
.library svg:last-child { right: 10px; width: 16px; }
.state { justify-content: center; margin: 22px 0; color: var(--sub); flex-wrap: wrap; }
.state button { color: var(--active-text); }
.empty { flex-direction: column; margin-top: 15vh; }
.empty svg { color: var(--faint); width: 42px; height: 42px; }
.poster-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(164px, 1fr)); gap: 26px 20px; }
article { position: relative; min-width: 0; }
.card, .card:enabled:hover { display: block; padding: 0; width: 100%; background: transparent; text-align: left; scroll-margin-block: calc(var(--top-height) + 12px) 108px; }
.cover { display: block; position: relative; width: 100%; aspect-ratio: 2/3; overflow: hidden; background: var(--soft); border-radius: 16px; box-shadow: var(--shadow); color: white; }
.cover img, .placeholder { display: block; width: 100%; height: 100%; object-fit: cover; }
.placeholder { display: flex; flex-direction: column; justify-content: center; padding: 14%; gap: 14px; background: linear-gradient(145deg, #476988, #18263e); }
article:nth-child(3n + 2) .placeholder { background: linear-gradient(150deg, #676582, #292639); }
article:nth-child(3n) .placeholder { background: linear-gradient(145deg, #447276, #163039); }
.placeholder svg { width: 24px; height: 24px; opacity: .65; }
.placeholder span { display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; font-size: 19px; font-weight: 600; }
.runtime, .progress { position: absolute; font-size: 12px; font-variant-numeric: tabular-nums; }
.runtime { top: 11px; left: 11px; padding: 3px 7px; background: #10131c99; border-radius: 7px; }
.progress { inset: auto 0 0; padding: 34px 13px 12px; background: linear-gradient(transparent, #070916c9); }
progress { display: block; appearance: none; width: 100%; height: 4px; border: 0; margin-top: 6px; border-radius: 4px; background: #ffffff52; overflow: hidden; }
progress::-webkit-progress-bar { background: transparent; }
progress::-webkit-progress-value { background: #399cff; }
progress::-moz-progress-bar { background: #399cff; }
.play { position: absolute; inset: 0; display: grid; place-items: center; opacity: 0; transition: opacity var(--duration); background: #0b13232a; }
.play svg { width: 48px; height: 48px; padding: 13px; border-radius: 50%; background: #10131cad; }
@media (hover: hover) { .card:hover .play { opacity: 1; } }
.card:focus-visible .play { opacity: 1; }
strong { display: block; margin: 11px 1px 4px; text-overflow: ellipsis; white-space: nowrap; overflow: hidden; font-size: 15px; }
.meta { color: var(--sub); font-weight: 400; font-size: 12px; display: flex; flex-wrap: wrap; gap: 3px 8px; margin-left: 1px; }
.edit, .edit:enabled:hover { position: absolute; top: 4px; right: 4px; width: var(--hit); padding: 0; background: radial-gradient(circle closest-side, #10131ca8 80%, transparent 84%); color: white; }
.edit svg { width: 15px; }
.danger { color: var(--el-color-danger); }
.remove, .remove:enabled:hover { color: white; background: #cc3038; }
:global(html:has(.cinema dialog[open])) { overflow: hidden; }
dialog { width: min(480px, 100% - 24px); max-width: none; max-height: calc(100dvh - 32px - env(safe-area-inset-bottom)); padding: 24px; border: 0; border-radius: 18px; color: var(--ink); background: var(--bg); box-shadow: 0 16px 64px #0003; overflow-wrap: anywhere; overscroll-behavior: contain; }
dialog::backdrop { background: #10162266; }
fieldset, fieldset label { display: grid; gap: 14px; min-width: 0; padding: 0; margin: 0; border: 0; }
fieldset label { gap: 7px; color: var(--deep); font-size: 13px; }
fieldset img { max-width: 70px; max-height: 88px; border-radius: 8px; }
fieldset :is(input, select, textarea) { min-height: var(--hit); width: 100%; min-width: 0; color: var(--ink); background: var(--soft); font-size: 14px; padding: 8px 10px; resize: vertical; }
.numbers { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
footer { margin-top: 22px; justify-content: flex-end; }
@media (max-width: 740px) {
  .cinema { --hit: 44px; }
  h1 { font-size: 24px; }
  header, .toolbar { gap: 6px; }
  .toolbar { margin: 14px 0 18px; }
  .library { flex: 1; }
  .tool[aria-label="扫描当前库"] svg { display: none; }
  .poster-grid { grid-template-columns: repeat(auto-fill, minmax(140px, 1fr)); gap: 20px 14px; }
  strong { margin-top: 8px; font-size: 14px; }
  .cover { border-radius: 13px; }
  dialog { padding: 18px; }
  fieldset :is(input, select, textarea) { font-size: 16px; }
  .numbers { gap: 6px; }
  .numbers input { padding-inline: 7px; }
  input[type=file] { padding: 0; font-size: 13px; }
  input::file-selector-button { min-height: 44px; }
}
@media (max-width: 490px) { .poster-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
