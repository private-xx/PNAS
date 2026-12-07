<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { errorMessage } from '@/api/http'
import * as nodesApi from '@/api/nodes'
import * as streamApi from '@/api/stream'
import type {
  LibraryDto, LibraryItemDto, LibraryType, PlaybackProgressDto, TranscodeStatus, UpdateLibraryItemInput,
} from '@/api/stream'
import VideoPlayerDialog from '@/components/VideoPlayerDialog.vue'
import { useSessionStore } from '@/stores/session'
import { durationText } from '@/utils/format'

const session = useSessionStore()
const libraryLabels: Record<LibraryType, string> = { MOVIE: '电影', TV: '剧集', PHOTO: '照片' }
const statusLabels = {
  PENDING: { text: '排队中', type: 'warning' },
  RUNNING: { text: '转码中', type: 'warning' },
  READY: { text: 'HLS 就绪', type: 'success' },
  DIRECT: { text: '可直放', type: 'info' },
  FAILED: { text: '转码失败', type: 'danger' },
} as const

const libraries = ref<LibraryDto[]>([])
const libraryId = ref('')
const library = computed(() => libraries.value.find((entry) => entry.id === libraryId.value))
const librariesLoading = ref(false)
const librariesError = ref(false)
const itemsLoading = ref(false)
const itemsError = ref(false)
const items = ref<LibraryItemDto[]>([])
const searchText = ref('')
const activeSearch = ref('')
const brokenPosters = reactive(new Set<string>())
const scanIds = reactive(new Set<string>())
const deleting = ref(false)
let librariesRequest = 0
let itemsRequest = 0

const playerOpen = ref(false)
const playingItem = shallowRef<LibraryItemDto | null>(null)
const playingPhotoLibrary = ref(false)

const creating = ref(false)
const createOpen = ref(false)
const dirsLoading = ref(false)
const rootDirs = ref<nodesApi.NodeDto[]>([])
const libraryForm = reactive({ name: '', type: 'MOVIE' as LibraryType, rootNodeId: '' })

const editOpen = ref(false)
const editLoading = ref(false)
const editSaving = ref(false)
const editItem = shallowRef<LibraryItemDto | null>(null)
const posterFile = shallowRef<File | null>(null)
const editForm = reactive({
  title: '',
  releaseYear: null as number | null | undefined,
  seasonNo: null as number | null | undefined,
  episodeNo: null as number | null | undefined,
  overview: '',
})
let editRequest = 0

async function loadLibraries(preferredId?: string) {
  const id = ++librariesRequest
  librariesLoading.value = true
  librariesError.value = false
  try {
    const result = await streamApi.listLibraries()
    if (id !== librariesRequest) return
    libraries.value = result
    const selected = result.find((entry) => entry.id === preferredId)
      ?? result.find((entry) => entry.id === libraryId.value)
    libraryId.value = selected?.id ?? result[0]?.id ?? ''
  } catch (cause) {
    if (id !== librariesRequest) return
    librariesError.value = true
    ElMessage.error(errorMessage(cause, '无法加载媒体库'))
  } finally {
    if (id === librariesRequest) librariesLoading.value = false
  }
}

async function loadItems() {
  const id = ++itemsRequest
  const target = libraryId.value
  itemsError.value = false
  itemsLoading.value = !!target
  if (!target) return
  try {
    const result = await streamApi.listLibraryItems(target, activeSearch.value || undefined)
    if (id !== itemsRequest) return
    items.value = result
    brokenPosters.clear()
  } catch (cause) {
    if (id !== itemsRequest) return
    itemsError.value = true
    ElMessage.error(errorMessage(cause, '无法加载媒体条目'))
  } finally {
    if (id === itemsRequest) itemsLoading.value = false
  }
}

watch(libraryId, () => {
  items.value = []
  void loadItems()
}, { flush: 'sync' })

function search() {
  activeSearch.value = searchText.value.trim()
  void loadItems()
}

async function refresh() {
  const previous = libraryId.value
  await loadLibraries()
  if (libraryId.value === previous) await loadItems()
}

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

function openPlayer(item: LibraryItemDto) {
  playingItem.value = item
  playingPhotoLibrary.value = library.value?.type === 'PHOTO'
  playerOpen.value = true
}

function updateNode(nodeId: string, change: Partial<LibraryItemDto>) {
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

async function openCreate() {
  Object.assign(libraryForm, { name: '', type: 'MOVIE', rootNodeId: '' })
  createOpen.value = true
  if (dirsLoading.value) return
  dirsLoading.value = true
  try {
    rootDirs.value = (await nodesApi.listNodes(null)).filter((dir) => dir.kind === 'DIR')
  } catch {
    rootDirs.value = []
    if (createOpen.value) ElMessage.warning('无法读取根目录列表，仍可输入目录 UUID。')
  } finally {
    dirsLoading.value = false
  }
}

function chooseDirectory(id: string) {
  libraryForm.rootNodeId = id
}

async function createLibrary() {
  if (creating.value) return
  const name = libraryForm.name.trim()
  const rootNodeId = libraryForm.rootNodeId.trim()
  if (!name) {
    ElMessage.warning('请输入媒体库名称。')
    return
  }
  if (!/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(rootNodeId)) {
    ElMessage.warning('请选择目录或输入有效的目录 UUID。')
    return
  }

  creating.value = true
  try {
    const created = await streamApi.createLibrary({ name, type: libraryForm.type, rootNodeId })
    createOpen.value = false
    searchText.value = ''
    activeSearch.value = ''
    await loadLibraries(created.id)
    ElMessage.success('媒体库已创建。')
  } catch (cause) {
    ElMessage.error(errorMessage(cause, '创建媒体库失败'))
  } finally {
    creating.value = false
  }
}

async function scanLibrary() {
  const target = library.value
  if (!target || scanIds.has(target.id)) return
  scanIds.add(target.id)
  try {
    await streamApi.scanLibrary(target.id)
    ElMessage.success('扫描任务已提交，完成后可刷新列表。')
  } catch (cause) {
    const status = (cause as { response?: { status?: number } }).response?.status
    if (status === 409) ElMessage.info('此媒体库已有扫描任务正在排队或运行。')
    else ElMessage.error(errorMessage(cause, '提交扫描任务失败'))
  } finally {
    scanIds.delete(target.id)
  }
}

async function deleteLibrary() {
  const target = library.value
  if (!target || deleting.value) return
  try {
    await ElMessageBox.confirm(
      `删除媒体库「${target.name}」？目录中的原文件会保留。`,
      '删除媒体库',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  deleting.value = true
  try {
    await streamApi.deleteLibrary(target.id)
    libraries.value = libraries.value.filter((entry) => entry.id !== target.id)
    if (libraryId.value === target.id) libraryId.value = libraries.value[0]?.id ?? ''
    ElMessage.success('媒体库已删除。')
    await loadLibraries()
  } catch (cause) {
    ElMessage.error(errorMessage(cause, '删除媒体库失败'))
  } finally {
    deleting.value = false
  }
}

async function openEdit(item: LibraryItemDto) {
  const id = ++editRequest
  editItem.value = null
  posterFile.value = null
  editLoading.value = true
  editOpen.value = true
  try {
    const current = await streamApi.getLibraryItem(item.libraryId, item.id)
    if (id !== editRequest || !editOpen.value) return
    editItem.value = current
    Object.assign(editForm, {
      title: current.title,
      releaseYear: current.releaseYear,
      seasonNo: current.seasonNo,
      episodeNo: current.episodeNo,
      overview: current.overview,
    })
  } catch (cause) {
    if (id === editRequest && editOpen.value) ElMessage.error(errorMessage(cause, '加载条目失败'))
  } finally {
    if (id === editRequest) editLoading.value = false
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
    ElMessage.warning('请选择不超过 5 MiB 的 JPEG 或 PNG 图片。')
    return
  }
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
  if (!current || editSaving.value) return
  const title = editForm.title.trim()
  if (!title) {
    ElMessage.warning('请输入标题。')
    return
  }
  const patch: UpdateLibraryItemInput = {}
  if (title !== current.title) patch.title = title
  if ((editForm.releaseYear ?? null) !== current.releaseYear) patch.releaseYear = editForm.releaseYear ?? null
  if ((editForm.seasonNo ?? null) !== current.seasonNo) patch.seasonNo = editForm.seasonNo ?? null
  if ((editForm.episodeNo ?? null) !== current.episodeNo) patch.episodeNo = editForm.episodeNo ?? null
  if (editForm.overview !== current.overview) patch.overview = editForm.overview

  editSaving.value = true
  let metadataSaved = false
  try {
    if (Object.keys(patch).length) {
      current = await streamApi.updateLibraryItem(current.libraryId, current.id, patch)
      editItem.value = current
      replaceItem(current)
      metadataSaved = true
    }
    if (posterFile.value) {
      current = await streamApi.uploadLibraryPoster(current.libraryId, current.id, posterFile.value)
      brokenPosters.delete(posterUrl(current))
      replaceItem(current)
    }
    editOpen.value = false
    if (metadataSaved || posterFile.value) {
      ElMessage.success('媒体条目已更新。')
      void loadItems()
    }
  } catch (cause) {
    const message = errorMessage(cause, '保存条目失败')
    ElMessage.error(metadataSaved ? `元数据已保存，海报上传失败。 ${message}` : message)
  } finally {
    editSaving.value = false
  }
}

onMounted(() => void loadLibraries())
onBeforeUnmount(() => {
  librariesRequest++
  itemsRequest++
  editRequest++
})
</script>

<template>
  <section class="cinema">
    <h1>影音</h1>
    <div class="toolbar">
      <el-select v-model="libraryId" aria-label="媒体库" placeholder="选择媒体库" :loading="librariesLoading">
        <el-option
          v-for="entry in libraries"
          :key="entry.id"
          :label="`${entry.name} · ${libraryLabels[entry.type]} · ${entry.itemCount} 项`"
          :value="entry.id"
        />
      </el-select>
      <form class="search" @submit.prevent="search">
        <el-input v-model="searchText" clearable aria-label="按标题搜索" placeholder="按标题搜索" :disabled="!library" @clear="search" />
        <el-button native-type="submit" :disabled="!library">搜索</el-button>
      </form>
      <el-button :loading="librariesLoading" @click="refresh">刷新</el-button>
      <div v-if="session.isAdmin" class="admin-actions">
        <el-button type="primary" @click="openCreate">新建媒体库</el-button>
        <el-button :disabled="!library" :loading="scanIds.has(libraryId)" @click="scanLibrary">扫描当前库</el-button>
        <el-button type="danger" plain :disabled="!library" :loading="deleting" @click="deleteLibrary">删除当前库</el-button>
      </div>
    </div>

    <div v-loading="itemsLoading || (librariesLoading && !library)" class="wall">
      <el-empty v-if="librariesError && !library" description="媒体库加载失败，请刷新重试。" />
      <el-empty v-else-if="itemsError && !items.length" description="条目加载失败，请刷新重试。" />
      <el-empty v-else-if="!librariesLoading && !library" description="暂无可访问的媒体库" />
      <el-empty
        v-else-if="library && !itemsLoading && !items.length"
        :description="activeSearch ? '没有匹配的条目' : '媒体库暂无条目'"
      />
      <div v-else-if="items.length" class="poster-grid">
        <article v-for="item in items" :key="item.id" class="card">
          <button type="button" class="card-main" @click="openPlayer(item)">
            <span class="cover">
              <img v-if="hasPoster(item)" :key="posterUrl(item)" :src="posterUrl(item)" alt="" loading="lazy" @error="onPosterError" />
              <span v-else class="placeholder">
                <span>{{ item.title }}</span>
                <small v-if="item.releaseYear != null">{{ item.releaseYear }}</small>
              </span>
            </span>
            <span class="card-body">
              <strong class="card-title" :title="item.title">{{ item.title }}</strong>
              <span class="card-meta">
                <span v-if="item.releaseYear != null">{{ item.releaseYear }}</span>
                <span v-if="episodeLabel(item)">{{ episodeLabel(item) }}</span>
                <span v-if="itemDurationLabel(item)">{{ itemDurationLabel(item) }}</span>
              </span>
              <el-tag v-if="item.transcodeStatus" size="small" :type="statusLabels[item.transcodeStatus].type">
                {{ statusLabels[item.transcodeStatus].text }}
              </el-tag>
              <el-tag v-else-if="library?.type !== 'PHOTO' || item.durationMs != null" size="small" type="info">待检测</el-tag>
              <span v-if="item.progress.completed || item.progress.positionSec > 0" class="progress">
                <progress
                  v-if="progressPercent(item) != null"
                  :value="progressPercent(item) ?? 0"
                  max="100"
                  :aria-label="progressLabel(item)"
                />
                <small>{{ progressLabel(item) }}</small>
              </span>
            </span>
          </button>
          <div v-if="session.isAdmin" class="card-admin">
            <el-button size="small" link type="primary" :aria-label="`编辑 ${item.title}`" @click="openEdit(item)">编辑</el-button>
          </div>
        </article>
      </div>
    </div>

    <VideoPlayerDialog
      v-model="playerOpen"
      :item="playingItem"
      :photo-library="playingPhotoLibrary"
      @progress-update="onProgress"
      @status-update="onStatus"
    />

    <el-dialog
      v-if="session.isAdmin"
      v-model="createOpen"
      title="新建媒体库"
      width="min(92vw, 480px)"
      :close-on-click-modal="!creating"
      :close-on-press-escape="!creating"
      :show-close="!creating"
      destroy-on-close
    >
      <el-form id="library-create" label-position="top" :disabled="creating" @submit.prevent="createLibrary">
        <el-form-item label="名称" required>
          <el-input v-model="libraryForm.name" autocomplete="off" />
        </el-form-item>
        <el-form-item label="类型" required>
          <el-select v-model="libraryForm.type">
            <el-option v-for="(label, type) in libraryLabels" :key="type" :label="label" :value="type" />
          </el-select>
        </el-form-item>
        <el-form-item label="绑定目录 UUID" required>
          <el-input v-model="libraryForm.rootNodeId" placeholder="输入 UUID 或使用快捷选择" autocomplete="off" />
        </el-form-item>
        <el-form-item v-if="dirsLoading || rootDirs.length" label="快捷选择">
          <el-select
            :model-value="libraryForm.rootNodeId"
            filterable
            placeholder="根目录下的文件夹"
            :loading="dirsLoading"
            @change="chooseDirectory"
          >
            <el-option v-for="dir in rootDirs" :key="dir.id" :label="dir.name" :value="dir.id" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="creating" @click="createOpen = false">取消</el-button>
        <el-button type="primary" native-type="submit" form="library-create" :loading="creating">创建</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-if="session.isAdmin"
      v-model="editOpen"
      title="编辑元数据与海报"
      width="min(92vw, 560px)"
      :close-on-click-modal="!editSaving"
      :close-on-press-escape="!editSaving"
      :show-close="!editSaving"
      destroy-on-close
    >
      <el-skeleton v-if="editLoading" :rows="4" animated />
      <el-empty v-else-if="!editItem" description="无法加载此条目" />
      <el-form v-else id="library-item-edit" label-position="top" :disabled="editSaving" @submit.prevent="saveEdit">
        <el-form-item label="标题" required>
          <el-input v-model="editForm.title" />
        </el-form-item>
        <div class="edit-numbers">
          <el-form-item label="年份">
            <el-input-number v-model="editForm.releaseYear" :controls="false" :precision="0" :min="1" :max="9999" />
          </el-form-item>
          <el-form-item label="季号">
            <el-input-number v-model="editForm.seasonNo" :controls="false" :precision="0" :min="0" :max="2147483647" />
          </el-form-item>
          <el-form-item label="集号">
            <el-input-number v-model="editForm.episodeNo" :controls="false" :precision="0" :min="0" :max="2147483647" />
          </el-form-item>
        </div>
        <el-form-item label="简介">
          <el-input v-model="editForm.overview" type="textarea" :rows="4" />
        </el-form-item>
        <el-form-item label="海报（JPEG 或 PNG，最多 5 MiB）">
          <div class="poster-editor">
            <img
              v-if="hasPoster(editItem)"
              :key="posterUrl(editItem)"
              :src="posterUrl(editItem)"
              alt="当前海报"
              @error="onPosterError"
            />
            <input aria-label="选择海报" type="file" accept="image/jpeg,image/png,.jpg,.jpeg,.png" :disabled="editSaving" @change="choosePoster" />
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="editSaving" @click="editOpen = false">取消</el-button>
        <el-button
          type="primary"
          native-type="submit"
          form="library-item-edit"
          :disabled="!editItem || editLoading"
          :loading="editSaving"
        >保存</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.cinema {
  width: min(100%, 1500px);
  margin-inline: auto;
  padding: clamp(1rem, 3vw, 2.5rem);
  color: var(--el-text-color-primary);
}
h1 {
  margin: 0 0 1rem;
  font-size: 1.6rem;
}
.toolbar,
.search,
.admin-actions {
  display: flex;
  gap: 0.5rem;
  align-items: center;
}
.toolbar,
.admin-actions {
  flex-wrap: wrap;
}
.toolbar > .el-select {
  width: min(100%, 17rem);
}
.toolbar .el-button {
  margin-left: 0;
}
.search {
  flex: 0 1 17rem;
  min-width: 0;
}
.wall {
  margin-top: 1.25rem;
  min-height: 10rem;
}
.poster-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 10rem), 1fr));
  gap: clamp(0.65rem, 2vw, 1.2rem);
}
.card {
  min-width: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 0.8rem;
  background: var(--el-bg-color);
}
.card-main {
  flex: 1;
  min-width: 0;
  width: 100%;
  display: flex;
  flex-direction: column;
  padding: 0;
  border: 0;
  background: transparent;
  color: inherit;
  text-align: left;
  font: inherit;
  cursor: pointer;
}
.card-main:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: -3px;
}
.card-main:hover .card-title {
  color: var(--el-color-primary);
}
.cover {
  width: 100%;
  aspect-ratio: 2 / 3;
  overflow: hidden;
  background: linear-gradient(155deg, #314356, #161c2a 72%);
}
.cover img,
.placeholder {
  width: 100%;
  height: 100%;
}
.cover img {
  display: block;
  object-fit: cover;
}
.placeholder {
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  gap: 0.4rem;
  overflow: hidden;
  padding: 0.8rem;
  color: #f3f5f8;
  font-size: clamp(1rem, 2vw, 1.2rem);
  font-weight: 600;
  overflow-wrap: anywhere;
}
.placeholder small {
  color: #c3cedd;
}
.placeholder > span {
  display: -webkit-box;
  overflow: hidden;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 4;
}
.card-body {
  width: 100%;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 0.4rem;
  padding: 0.65rem 0.75rem;
}
.card-title {
  width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.card-meta,
.progress {
  color: var(--el-text-color-secondary);
  font-size: 0.8rem;
}
.card-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 0.2rem 0.5rem;
}
.card-meta:empty {
  display: none;
}
.progress {
  display: grid;
  gap: 0.2rem;
  width: 100%;
}
.progress progress {
  width: 100%;
  height: 0.5rem;
  accent-color: var(--el-color-primary);
}
.card-admin {
  padding: 0 0.75rem 0.55rem;
}
.edit-numbers {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0.65rem;
}
.edit-numbers .el-input-number,
.poster-editor,
.poster-editor input {
  width: 100%;
}
.poster-editor img {
  display: block;
  max-width: 5rem;
  max-height: 7.5rem;
  margin-bottom: 0.5rem;
  border-radius: 0.3rem;
}
@media (max-width: 520px) {
  .poster-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .search {
    flex-basis: 100%;
  }
}
</style>
