<script lang="ts">
// 同一会话离页后立即重进，也要等同节点上次关闭的写入结束再读进度。
const pendingSaves = new Map<string, Promise<void>>()
</script>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import type Hls from 'hls.js'
import { useSessionStore } from '@/stores/session'
import { isAccessLost } from '@/components/useFileLocation'
import { useNavigation } from '@/ui/navigation'
import Icon from '@/ui/Icon.vue'
import { contentUrl } from '@/api/nodes'
import {
  getPlaybackProgress,
  getStreamStatus,
  issueStreamTicket,
  libraryPosterUrl,
  savePlaybackProgress,
  triggerTranscode,
  type LibraryItemDto,
  type PlaybackProgressDto,
  type StreamTicketDto,
  type TranscodeStatus,
} from '@/api/stream'
import { durationText } from '@/utils/format'

const props = defineProps<{ item: LibraryItemDto | null; modelValue: boolean; photoLibrary?: boolean }>()
const emit = defineEmits<{
  lost: [target?: Pick<LibraryItemDto, 'libraryId' | 'nodeId'>]
  'update:modelValue': [open: boolean]
  'progress-update': [nodeId: string, progress: PlaybackProgressDto]
  'status-update': [nodeId: string, status: TranscodeStatus | null]
}>()

type Phase = 'loading' | 'waiting' | 'playing' | 'failed' | 'photo'
type PlayerSource = { kind: 'hls' | 'direct'; url: string }

const video = ref<HTMLVideoElement | null>(null)
const source = ref<PlayerSource | null>(null)
const phase = ref<Phase>('loading')
const ticket = shallowRef<StreamTicketDto | null>(null)
const transcodeStatus = ref<TranscodeStatus | null>(null)
const error = ref('')
const notice = ref('')
const resumeNotice = ref('')
const submitting = ref(false)
const quality = ref(-1)
const levels = ref<{ index: number; label: string }[]>([])
const canTryDirect = computed(() => !!ticket.value?.directUrl && !source.value)
const photoUrl = computed(() => props.item ? contentUrl(props.item.nodeId) : '')
const poster = computed(() => {
  const item = props.item
  return item?.posterSha ? libraryPosterUrl(item.libraryId, item.id, item.posterSha) : undefined
})
const panel = ref<HTMLDialogElement>()
const session = useSessionStore()
const generation = session.generation
const { immersive } = useNavigation()
let mounted = true
let lost = false
const sameUser = () => session.generation === generation && !lost
const queueKey = (target: string) => `${generation}:${target}`

function close() {
  endSession()
  panel.value?.close()
  immersive.value = false
  emit('update:modelValue', false)
}

function loseAccess() {
  lost = true
  close()
  emit('lost')
}

const POLL_MS = 3000
const SAVE_MS = 10000
const HLS_MIME = 'application/vnd.apple.mpegurl'
// 写入可能晚于关闭或下一次打开。每轮播放独立记录原目标、授权和已确认的快照。
let playback: {
  libraryId: string
  nodeId: string
  denied: boolean
  saved?: PlaybackProgressDto
} | null = null
let requestId = 0
let controller: AbortController | null = null
let pollTimer: ReturnType<typeof setTimeout> | undefined
let hls: Hls | null = null
let resume: PlaybackProgressDto | null = null
let metadataReady = false
let hasPlayed = false
let completed = false
let lastSaveAt = 0

function active(id: number) {
  return mounted && sameUser() && id === requestId && controller !== null
}

function updateStatus(status: TranscodeStatus | null) {
  transcodeStatus.value = status
  if (playback) emit('status-update', playback.nodeId, status)
}

function saveProgress(force = false) {
  const element = video.value
  const run = playback
  if (!sameUser() || !run || run.denied || !source.value || !element || !metadataReady || !hasPlayed) return
  const target = run.nodeId
  if (!force && (element.paused || Date.now() - lastSaveAt < SAVE_MS)) return
  if (!Number.isFinite(element.currentTime) || element.currentTime < 0) return

  const snapshot = {
    positionSec: element.currentTime,
    durationSec: Number.isFinite(element.duration) ? element.duration : null,
    completed,
  }
  resume = snapshot
  lastSaveAt = Date.now()

  // 暂停、结束和关闭可能紧接触发，按节点串行写入，防止旧进度覆盖结束标记。
  const key = queueKey(target)
  const write = (pendingSaves.get(key) ?? Promise.resolve())
    .then(async () => {
      // 等待上一次 PUT 期间可能已注销，不能用新会话发送旧快照。
      if (!sameUser() || run.denied) return
      // 出队时才去重：暂停成功则跳过同位置的关闭写入，失败则仍有机会补写。
      const saved = run.saved
      if (saved?.positionSec === snapshot.positionSec && saved.durationSec === snapshot.durationSec
        && saved.completed === snapshot.completed) return
      run.saved = await savePlaybackProgress(target, snapshot)
      if (mounted && sameUser()) emit('progress-update', target, run.saved)
    })
    .catch(cause => {
      if (isAccessLost(cause)) {
        run.denied = true
        if (mounted && sameUser()) emit('lost', { libraryId: run.libraryId, nodeId: target })
      } else if (mounted && sameUser() && playback === run) {
        notice.value = '进度暂未同步，继续播放后将再次保存。'
      }
    })
    .finally(() => {
      if (pendingSaves.get(key) === write) pendingSaves.delete(key)
    })
  pendingSaves.set(key, write)
}

function stopMedia() {
  saveProgress(true)
  metadataReady = false
  hasPlayed = false
  completed = false
  source.value = null
  levels.value = []
  hls?.destroy()
  hls = null
  const element = video.value
  if (element) {
    element.pause()
    element.removeAttribute('poster')
    element.removeAttribute('src')
    element.load()
  }
}

function endSession() {
  requestId++
  controller?.abort()
  controller = null
  clearTimeout(pollTimer)
  pollTimer = undefined
  stopMedia()
  playback = null
  ticket.value = null
  resume = null
}

function setSource(kind: PlayerSource['kind'], url: string) {
  stopMedia()
  resumeNotice.value = ''
  source.value = { kind, url }
}

function useDirectFallback(message: string) {
  const url = ticket.value?.directUrl
  if (url) {
    notice.value = message + '已切换到原文件，请手动播放。'
    setSource('direct', url)
  } else {
    stopMedia()
    phase.value = 'failed'
    error.value = message
  }
}

watch([video, source], async ([element, current]) => {
  if (!element || !current || !sameUser()) return
  if (current.kind === 'direct') {
    element.src = current.url
    return
  }

  const library = await import('hls.js').catch(() => null)
  if (!sameUser() || !playback || source.value !== current || video.value !== element) return
  const HlsPlayer = library?.default
  if (HlsPlayer?.isSupported()) {
    const base = `/api/v1/stream/${playback.nodeId}/`
    const instance = new HlsPlayer({
      xhrSetup(_, url) {
        const resource = new URL(url, location.href)
        if (resource.origin !== location.origin || !resource.pathname.startsWith(base)) {
          throw new Error('媒体资源地址无效')
        }
      },
    })
    hls = instance
    instance.on(HlsPlayer.Events.MANIFEST_PARSED, () => {
      if (hls !== instance) return
      levels.value = instance.levels.map((level, index) => ({
        index,
        label: level.height ? `${level.height}p · ${Math.round(level.bitrate / 1000)} kbps` : `档位 ${index + 1}`,
      }))
      instance.nextLevel = levels.value.some((level) => level.index === quality.value) ? quality.value : -1
    })
    instance.on(HlsPlayer.Events.ERROR, (_, data) => {
      if (data.fatal && hls === instance) onMediaError()
    })
    instance.loadSource(current.url)
    instance.attachMedia(element)
  } else if (element.canPlayType(HLS_MIME)) {
    element.src = current.url
  } else {
    useDirectFallback('当前浏览器无法播放 HLS。')
  }
}, { flush: 'post' })

function changeQuality() {
  if (hls) hls.nextLevel = quality.value
}

function onLoadedMetadata() {
  const element = video.value
  if (!element || !source.value || metadataReady) return

  const duration = Number.isFinite(element.duration) ? element.duration : resume?.durationSec
  const nearEnd = duration != null && resume != null
    && resume.positionSec >= duration - Math.min(10, duration * 0.05)
  if (resume && !resume.completed && resume.positionSec > 1 && !nearEnd) {
    element.currentTime = resume.positionSec
    resumeNotice.value = `已定位至 ${durationText(resume.positionSec * 1000)}`
  }
  metadataReady = true
}

// 已移除元素仍可能派发 pause、ended 等事件，不能修改下一次打开的状态。
function onVideoEvent(event: Event) {
  if (event.currentTarget !== video.value || !source.value || !sameUser()) return
  switch (event.type) {
    case 'loadedmetadata':
      onLoadedMetadata()
      break
    case 'play':
      hasPlayed = true
      completed = false
      lastSaveAt = Date.now()
      break
    case 'pause':
    case 'timeupdate':
      saveProgress(event.type === 'pause')
      break
    case 'ended':
      completed = true
      saveProgress(true)
      break
    case 'error':
      if (video.value?.error?.code !== 1) onMediaError()
  }
}

function onMediaError() {
  if (!source.value) return
  if (source.value.kind === 'hls') {
    useDirectFallback('HLS 播放失败。')
  } else {
    stopMedia()
    if (phase.value === 'waiting') {
      notice.value = '原文件无法直接播放，仍在等待转码。'
    } else {
      phase.value = 'failed'
      error.value = '原文件无法直接播放，请尝试转码。'
    }
  }
}

function safeTranscodeError(detail: string | null) {
  const safe = [
    '无法处理源文件或发布 HLS', '无法生成完整的 HLS 输出', '无法确认 HLS 输出尺寸',
    '无法确认 HLS 输出带宽', 'ffprobe 未返回有效的媒体信息', '无法解析 ffprobe 媒体信息',
  ]
  if (detail && (safe.includes(detail) || /^(?:ffmpeg|ffprobe) 执行超时$/.test(detail))) return `${detail}。`
  return '视频转码失败，请重试。'
}

function schedulePoll(id: number, target: string, signal: AbortSignal) {
  clearTimeout(pollTimer)
  pollTimer = setTimeout(async () => {
    if (!active(id)) return
    try {
      const status = await getStreamStatus(target, signal)
      if (!active(id)) return
      updateStatus(status.transcodeStatus)
      if (status.transcodeStatus === 'FAILED') {
        phase.value = 'failed'
        error.value = safeTranscodeError(status.error)
        return
      }
      if (status.transcodeStatus === 'DIRECT' || status.transcodeStatus === 'READY') {
        await loadTicket(id, target, signal)
        return
      }
    } catch (cause) {
      if (!active(id)) return
      if (isAccessLost(cause)) return loseAccess()
      const httpStatus = (cause as { response?: { status?: number } }).response?.status
      if (httpStatus && [400, 401].includes(httpStatus)) {
        phase.value = 'failed'
        error.value = '无法读取转码状态，请检查文件是否仍可访问。'
        return
      }
    }
    if (active(id)) schedulePoll(id, target, signal)
  }, POLL_MS)
}

// 只接受当前节点的同源票据地址。绝不将响应里的任意 URL 写到媒体元素。
function mediaUrl(url: string | null, target: string, file: 'direct' | 'master.m3u8') {
  if (!url) return null
  const parsed = new URL(url, location.href)
  if (parsed.origin !== location.origin || parsed.pathname !== `/api/v1/stream/${target}/${file}`) return null
  return parsed.pathname + parsed.search
}

async function loadTicket(id: number, target: string, signal: AbortSignal, previous?: PlaybackProgressDto) {
  try {
    const progress = previous
      ? (pendingSaves.get(queueKey(target)) ?? Promise.resolve())
        .then(() => active(id) ? getPlaybackProgress(target, signal) : null)
        .catch(cause => {
          if (isAccessLost(cause)) throw cause
          return null
        })
      : Promise.resolve(null)
    const [issued, stored] = await Promise.all([issueStreamTicket(target, false, signal), progress])
    if (!active(id)) return
    // 列表回退值只用于定位；只有成功读取的服务端进度能作为去重依据。
    if (previous) resume = stored ?? previous
    if (stored && playback) playback.saved = stored
    const directUrl = mediaUrl(issued.directUrl, target, 'direct')
    const hlsUrl = mediaUrl(issued.hlsUrl, target, 'master.m3u8')
    if (!directUrl || (issued.mode === 'HLS' && !hlsUrl)) throw new Error('媒体地址无效')
    ticket.value = { ...issued, directUrl, hlsUrl }
    updateStatus(issued.transcodeStatus)
    error.value = ''
    notice.value = ''

    if (issued.mode === 'HLS' && hlsUrl) {
      phase.value = 'playing'
      setSource('hls', hlsUrl)
    } else if (issued.mode === 'DIRECT') {
      phase.value = 'playing'
      setSource('direct', directUrl)
    } else if (issued.transcodeStatus === 'FAILED') {
      phase.value = 'failed'
      error.value = '视频转码失败，请重试。'
    } else {
      phase.value = 'waiting'
      schedulePoll(id, target, signal)
    }
  } catch (cause) {
    if (!active(id)) return
    if (isAccessLost(cause)) return loseAccess()
    ticket.value = null
    phase.value = 'failed'
    error.value = '无法获取播放票据，请重试。'
  }
}

function loadCurrentVideo() {
  if (!playback || !controller || !props.item || !sameUser()) return
  error.value = ''
  phase.value = 'loading'
  void loadTicket(requestId, playback.nodeId, controller.signal, props.item.progress)
}

function tryDirect() {
  const url = ticket.value?.directUrl
  if (!url) return
  notice.value = ''
  setSource('direct', url)
}

async function startTranscode() {
  if (!playback || !controller || submitting.value || !sameUser()) return
  const id = requestId
  const target = playback.nodeId
  const signal = controller.signal
  submitting.value = true
  error.value = ''
  try {
    await triggerTranscode(target, signal)
    if (!active(id)) return
    stopMedia()
    resumeNotice.value = ''
    notice.value = ''
    phase.value = 'waiting'
    updateStatus('PENDING')
    schedulePoll(id, target, signal)
  } catch (cause) {
    if (!active(id)) return
    if (isAccessLost(cause)) return loseAccess()
    error.value = '无法提交转码任务，请重试。'
  } finally {
    if (active(id)) submitting.value = false
  }
}

watch([() => props.modelValue, () => props.item?.nodeId], ([open, target]) => {
  endSession()
  const item = props.item
  if (!open || !target || !item || !sameUser()) return
  controller = new AbortController()
  playback = { libraryId: item.libraryId, nodeId: target, denied: false }
  ticket.value = null
  transcodeStatus.value = item.transcodeStatus
  submitting.value = false
  error.value = ''
  notice.value = ''
  resumeNotice.value = ''
  resume = null
  quality.value = -1
  if (props.photoLibrary && item.durationMs == null && item.transcodeStatus == null) {
    phase.value = 'photo'
  } else {
    loadCurrentVideo()
  }
}, { immediate: true })

watch([panel, () => props.modelValue, () => props.item?.nodeId], ([el, open, target]) => {
  if (!el) return
  immersive.value = !!(open && target && sameUser())
  if (!immersive.value) el.close()
  else if (!el.open) el.showModal()
}, { flush: 'post' })

onBeforeUnmount(() => {
  mounted = false
  endSession()
  panel.value?.close()
  immersive.value = false
})
</script>

<template>
  <dialog ref="panel" class="screen" :aria-label="item?.title" @cancel.prevent="close">
    <template v-if="modelValue && item">
      <header>
        <button aria-label="关闭播放器" autofocus @click="close"><Icon name="X" /></button>
        <h2 :title="item.title">{{ item.title }}</h2>
        <span v-if="source" class="badge">{{ source.kind === 'direct' ? '直放' : 'HLS' }}</span>
      </header>
      <div class="stage">
        <img v-if="phase === 'photo'" :key="item.nodeId" :src="photoUrl" :alt="item.title" @error="($event.currentTarget as HTMLImageElement).isConnected && loadCurrentVideo()" />
        <video v-else-if="source" :key="source.url" ref="video" :poster="poster" controls playsinline preload="metadata"
          @loadedmetadata="onVideoEvent" @play="onVideoEvent" @timeupdate="onVideoEvent"
          @pause="onVideoEvent" @ended="onVideoEvent" @error="onVideoEvent" />
        <Icon v-else :name="phase === 'failed' ? 'Info' : 'MonitorPlay'" />
      </div>
      <footer>
        <div class="messages">
          <p v-if="phase === 'loading'" role="status">正在读取播放信息…</p>
          <p v-if="phase === 'waiting'" role="status">
            {{ transcodeStatus === 'RUNNING' ? '正在转码为 HLS，就绪后可播放。' : '转码任务排队中，就绪后可播放。' }}
          </p>
          <p v-if="error" role="alert">{{ error }}</p>
          <p v-if="notice" role="status">{{ notice }}</p>
          <p v-if="resumeNotice && source" role="status">{{ resumeNotice }}</p>
        </div>
        <select v-if="levels.length" v-model="quality" aria-label="清晰度" @change="changeQuality">
          <option :value="-1">自动清晰度</option>
          <option v-for="level in levels" :key="level.index" :value="level.index">{{ level.label }}</option>
        </select>
        <button v-if="canTryDirect" :disabled="submitting" @click="tryDirect">尝试直放</button>
        <button v-if="phase === 'failed' && !ticket" @click="loadCurrentVideo">重新加载</button>
        <button v-else-if="phase === 'failed' || (phase === 'playing' && source?.kind === 'direct')"
          :disabled="submitting" @click="startTranscode">{{ phase === 'failed' ? '重试转码' : '转码为 HLS' }}</button>
      </footer>
    </template>
  </dialog>
</template>

<style scoped>
:global(html:has(.screen[open])) { overflow: hidden; }
.screen {
  width: min(1040px, 100% - 64px); max-width: none; max-height: calc(100dvh - 48px); padding: 0;
  color: #f5f5f7; color-scheme: dark; background: #15161a; border: none; border-radius: 20px;
  box-shadow: 0 12px 72px #0006; overscroll-behavior: contain;
}
.screen::backdrop { background: #090b12bc; }
header, footer, button { display: flex; align-items: center; gap: 12px; }
header, footer { padding: 14px 20px; }
h2 { font-size: 18px; margin: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
button, select, .badge { border: 0; color: inherit; font: inherit; background: #303137; padding: 0 14px; border-radius: 11px; }
button, select { min-height: 36px; cursor: pointer; max-width: 100%; transition: background var(--duration); }
button:focus-visible, select:focus-visible, video:focus-visible { outline-color: #81c0ff; }
button:hover, select:hover { background: #43454c; }
button:disabled { opacity: .6; cursor: wait; }
header button { flex: none; border-radius: 50%; width: 36px; padding: 0; justify-content: center; }
.badge { margin-left: auto; padding: 4px 8px; font-size: 12px; color: #d0d2da; white-space: nowrap; }
.stage { display: grid; place-items: center; background: #050506; aspect-ratio: 16/9; max-height: calc(100dvh - 212px); min-height: 144px; width: 100%; grid-template: minmax(0, 1fr) / minmax(0, 1fr); }
.stage svg { width: 56px; height: 56px; color: #81858e; stroke-width: 1.3; }
video, img { display: block; object-fit: contain; width: 100%; height: 100%; min-height: 0; }
footer { flex-wrap: wrap; justify-content: center; }
.messages { flex: 1; color: #c9cbd2; }
p { margin: 0; line-height: 1.6; }
[role=alert] { color: #ffb0aa; }
@media (max-width: 740px), (max-height: 500px) {
  .screen[open] { display: flex; flex-direction: column; width: 100%; height: 100dvh; max-height: none; border-radius: 0; padding: env(safe-area-inset-top) env(safe-area-inset-right) env(safe-area-inset-bottom) env(safe-area-inset-left); }
  header, footer { padding: 10px 14px; gap: 9px; }
  h2 { font-size: 16px; }
  button, select { min-height: 44px; }
  header button { width: 44px; }
  .stage { flex: 1; max-height: none; aspect-ratio: auto; }
  .messages { flex-basis: 100%; text-align: center; font-size: 13px; }
  .messages:empty { display: none; }
}
</style>
