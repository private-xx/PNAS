<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import type Hls from 'hls.js'
import { contentUrl } from '@/api/nodes'
import {
  getPlaybackProgress,
  getStreamStatus,
  issueStreamTicket,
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
  'update:modelValue': [open: boolean]
  'progress-update': [nodeId: string, progress: PlaybackProgressDto]
  'status-update': [nodeId: string, status: TranscodeStatus | null]
}>()

type Phase = 'loading' | 'waiting' | 'playing' | 'failed' | 'photo'
type PlayerSource = { kind: 'hls' | 'direct'; url: string; autoplay: boolean }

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
const visible = computed({
  get: () => props.modelValue,
  set: (open: boolean) => {
    if (!open) endSession()
    emit('update:modelValue', open)
  },
})

const POLL_MS = 3000
const SAVE_MS = 10000
const HLS_MIME = 'application/vnd.apple.mpegurl'
const pendingSaves = new Map<string, Promise<void>>()
let nodeId: string | null = null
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
  return id === requestId && controller !== null
}

function updateStatus(status: TranscodeStatus | null) {
  transcodeStatus.value = status
  if (nodeId) emit('status-update', nodeId, status)
}

function saveProgress(force = false) {
  const element = video.value
  const target = nodeId
  if (!target || !source.value || !element || !metadataReady || !hasPlayed) return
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
  const write = (pendingSaves.get(target) ?? Promise.resolve())
    .then(async () => {
      const saved = await savePlaybackProgress(target, snapshot)
      emit('progress-update', target, saved)
    })
    .catch(() => {
      // 保留本地进度供切换播放源使用，下次播放事件会再次保存。
    })
    .finally(() => {
      if (pendingSaves.get(target) === write) pendingSaves.delete(target)
    })
  pendingSaves.set(target, write)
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
    if (element.hasAttribute('src')) {
      element.removeAttribute('src')
      element.load()
    }
  }
}

function endSession() {
  requestId++
  controller?.abort()
  controller = null
  clearTimeout(pollTimer)
  pollTimer = undefined
  stopMedia()
  nodeId = null
}

function setSource(kind: PlayerSource['kind'], url: string, autoplay: boolean) {
  stopMedia()
  resumeNotice.value = ''
  source.value = { kind, url, autoplay }
}

function useDirectFallback(message: string) {
  const url = ticket.value?.directUrl
  if (url) {
    notice.value = message + '正在尝试直接播放原文件。'
    setSource('direct', url, true)
  } else {
    stopMedia()
    phase.value = 'failed'
    error.value = message
  }
}

watch([video, source], async ([element, current]) => {
  if (!element || !current) return
  if (current.kind === 'direct') {
    element.src = current.url
    return
  }

  const library = await import('hls.js').catch(() => null)
  if (source.value !== current || video.value !== element) return
  const HlsPlayer = library?.default
  if (HlsPlayer?.isSupported()) {
    const instance = new HlsPlayer()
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

function changeQuality(level: number) {
  if (hls) hls.nextLevel = level
}

function onLoadedMetadata() {
  const element = video.value
  if (!element || !source.value || metadataReady) return

  const duration = Number.isFinite(element.duration) ? element.duration : resume?.durationSec
  const nearEnd = duration != null && resume != null
    && resume.positionSec >= duration - Math.min(10, duration * 0.05)
  if (resume && !resume.completed && resume.positionSec > 1 && !nearEnd) {
    element.currentTime = resume.positionSec
    resumeNotice.value = `已续播至 ${durationText(resume.positionSec * 1000)}`
  }
  metadataReady = true
  if (source.value.autoplay) void element.play().catch(() => {})
}

function onPlay() {
  hasPlayed = true
  completed = false
  lastSaveAt = Date.now()
}

function onEnded() {
  completed = true
  saveProgress(true)
}

function onMediaError(event?: Event) {
  if (!source.value || (event && video.value?.error?.code === 1)) return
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
      const httpStatus = (cause as { response?: { status?: number } }).response?.status
      if (httpStatus && [400, 401, 403, 404].includes(httpStatus)) {
        phase.value = 'failed'
        error.value = '无法读取转码状态，请检查文件是否仍可访问。'
        return
      }
    }
    if (active(id)) schedulePoll(id, target, signal)
  }, POLL_MS)
}

async function loadTicket(id: number, target: string, signal: AbortSignal, previous?: PlaybackProgressDto) {
  try {
    const progress = previous
      ? (pendingSaves.get(target) ?? Promise.resolve())
        .then(() => signal.aborted ? previous : getPlaybackProgress(target, signal))
        .catch(() => previous)
      : Promise.resolve(null)
    const [issued, stored] = await Promise.all([issueStreamTicket(target, false, signal), progress])
    if (!active(id)) return
    if (stored) resume = stored
    ticket.value = issued
    updateStatus(issued.transcodeStatus)
    error.value = ''
    notice.value = ''

    const autoplay = !source.value || (!!video.value && !video.value.paused)
    if (issued.mode === 'HLS' && issued.hlsUrl) {
      phase.value = 'playing'
      setSource('hls', issued.hlsUrl, autoplay)
    } else if (issued.mode === 'DIRECT' && issued.directUrl) {
      phase.value = 'playing'
      setSource('direct', issued.directUrl, autoplay)
    } else if (issued.transcodeStatus === 'FAILED') {
      phase.value = 'failed'
      error.value = '视频转码失败，请重试。'
    } else {
      phase.value = 'waiting'
      schedulePoll(id, target, signal)
    }
  } catch {
    if (!active(id)) return
    phase.value = 'failed'
    error.value = '无法获取播放票据，请重试。'
  }
}

function loadCurrentVideo() {
  if (!nodeId || !controller || !props.item) return
  phase.value = 'loading'
  void loadTicket(requestId, nodeId, controller.signal, props.item.progress)
}

function tryDirect() {
  const url = ticket.value?.directUrl
  if (!url) return
  notice.value = ''
  setSource('direct', url, true)
}

async function startTranscode() {
  if (!nodeId || !controller || submitting.value) return
  const id = requestId
  const target = nodeId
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
  } catch {
    if (active(id)) error.value = '无法提交转码任务，请重试。'
  } finally {
    if (active(id)) submitting.value = false
  }
}

watch([() => props.modelValue, () => props.item?.nodeId], ([open, target]) => {
  endSession()
  const item = props.item
  if (!open || !target || !item) return
  controller = new AbortController()
  nodeId = target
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

onBeforeUnmount(endSession)
</script>

<template>
  <el-dialog v-model="visible" :title="item?.title" width="min(94vw, 960px)" top="5vh" destroy-on-close @close="endSession">
    <div class="player">
      <img v-if="phase === 'photo'" :src="photoUrl" :alt="item?.title" class="photo" @error="loadCurrentVideo" />
      <video
        v-if="source"
        ref="video"
        controls
        playsinline
        preload="metadata"
        @loadedmetadata="onLoadedMetadata"
        @play="onPlay"
        @timeupdate="saveProgress()"
        @pause="saveProgress(true)"
        @ended="onEnded"
        @error="onMediaError"
      />

      <p v-if="phase === 'loading'" role="status">正在读取播放信息…</p>
      <p v-if="phase === 'waiting'" role="status">
        {{ transcodeStatus === 'RUNNING' ? '正在转码为 HLS，就绪后自动切换。' : '转码任务排队中，就绪后自动播放。' }}
      </p>
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="resumeNotice && source" role="status">{{ resumeNotice }}</p>

      <div v-if="levels.length || canTryDirect || phase === 'failed' || source?.kind === 'direct'" class="actions">
        <el-select v-if="levels.length" v-model="quality" aria-label="清晰度" @change="changeQuality">
          <el-option label="自动清晰度" :value="-1" />
          <el-option v-for="level in levels" :key="level.index" :label="level.label" :value="level.index" />
        </el-select>
        <el-button v-if="canTryDirect" @click="tryDirect">尝试直放</el-button>
        <el-button
          v-if="phase === 'failed' || (phase === 'playing' && ticket?.mode === 'DIRECT' && source?.kind === 'direct')"
          type="primary"
          :loading="submitting"
          @click="startTranscode"
        >{{ phase === 'failed' ? '重试转码' : '转码为 HLS' }}</el-button>
      </div>
    </div>
  </el-dialog>
</template>

<style scoped>
.player {
  display: grid;
  gap: 0.75rem;
}
video,
.photo {
  display: block;
  width: 100%;
  max-height: 70vh;
  object-fit: contain;
  border-radius: 0.5rem;
  background: #111620;
}
.player p {
  margin: 0;
  color: var(--el-text-color-secondary);
}
.actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.5rem;
  align-items: center;
}
.actions .el-select {
  width: 12rem;
}
.actions .el-button {
  margin-left: 0;
}
</style>
