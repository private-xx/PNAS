<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { http } from '@/api/http'
import { getAsset, mediaContentUrl, thumbUrl, type AssetDetail, type TimelineItem } from '@/api/media'
import { isAccessLost } from '@/components/useFileLocation'
import { useSessionStore } from '@/stores/session'
import Icon from '@/ui/Icon.vue'
import { useNavigation } from '@/ui/navigation'
import { durationText, sizeText } from '@/utils/format'

const props = defineProps<{ items: TimelineItem[] }>()
const index = defineModel<number>('index', { default: -1 })
const emit = defineEmits<{ lost: [] }>()
const { immersive } = useNavigation()
const session = useSessionStore()
const generation = session.generation
const panel = ref<HTMLDialogElement>()
const strip = ref<HTMLElement>()
const video = ref<HTMLVideoElement>()
const detail = ref<AssetDetail>()
const original = ref('')
const ready = ref(false)
const failed = ref(false)
const rangeVerified = ref(false)
const rotation = ref(0)

// 续页可能在前面插入同日项目。只有调用方换下标才换 ID，重排仅同步新下标。
const assetId = ref<string>()
watch(index, i => { assetId.value = props.items[i]?.assetId }, { immediate: true })
const position = computed(() => assetId.value == null ? -1 : props.items.findIndex(item => item.assetId === assetId.value))
watch(position, i => {
  if (i !== index.value) index.value = i
  // 禁用首尾翻页按钮前接住焦点，否则方向键会发给 body，无法反向翻页。
  const el = panel.value
  if (!el?.open || i < 0) return
  if ((i === 0 && el.querySelector('.prev:focus')) ||
      (i === props.items.length - 1 && el.querySelector('.next:focus'))) {
    el.focus({ preventScroll: true })
  }
})
const current = computed(() => session.generation === generation ? props.items[position.value] : undefined)
const poster = computed(() => current.value?.thumbStatus === 'READY' ? thumbUrl(current.value.assetId, 512) : undefined)
const metaText = computed(() => {
  const item = current.value
  if (!item) return ''
  const parts = []
  const date = new Date(detail.value?.takenAt ?? item.takenAt)
  if (!Number.isNaN(date.getTime())) parts.push(date.toLocaleString('zh-CN'))
  const width = detail.value?.width ?? item.width
  const height = detail.value?.height ?? item.height
  if (width && height) parts.push(`${width}×${height}`)
  const duration = detail.value?.durationMs ?? item.durationMs
  if (item.kind === 'VIDEO' && duration != null) parts.push(durationText(duration))
  parts.push(sizeText(detail.value?.sizeBytes ?? item.sizeBytes))
  return parts.join(' · ')
})

function close() {
  panel.value?.close()
  index.value = -1
}
function step(delta: number) {
  const next = position.value + delta
  if (props.items[next]) index.value = next
}
function onKey(event: KeyboardEvent) {
  if (event.defaultPrevented || event.isComposing || !['ArrowRight', 'ArrowLeft'].includes(event.key)) return
  if (event.target instanceof Element && event.target.closest('video, input, textarea, select, [contenteditable]')) return
  event.preventDefault()
  step(event.key === 'ArrowRight' ? 1 : -1)
}
let start: Touch | undefined
function touchStart(event: TouchEvent) {
  start = event.touches.length === 1 ? event.touches[0] : undefined
  // 保留视频底部控制条的拖动进度手势。
  if (start && event.target instanceof HTMLVideoElement && start.clientY >= event.target.getBoundingClientRect().bottom - 64) {
    start = undefined
  }
}
function touchEnd(event: TouchEvent) {
  const from = start
  start = undefined
  const to = event.changedTouches[0]
  if (!from || !to || from.identifier !== to.identifier) return
  const dx = to.clientX - from.clientX
  if (Math.abs(dx) > Math.max(44, Math.abs(to.clientY - from.clientY) * 1.5)) step(dx < 0 ? 1 : -1)
}

// 每次切项拥有独立的取消信号，也用它隔离无法取消的详情回执和同 ID 的再次打开。
let checkVideo: (() => void) | undefined
watch(() => current.value?.assetId, (id, _, cleanup) => {
  start = undefined
  rotation.value = 0
  detail.value = undefined
  ready.value = failed.value = rangeVerified.value = false
  original.value = ''
  if (!id) return
  const controller = new AbortController()
  const { signal } = controller
  const active = () => !signal.aborted && session.generation === generation && current.value?.assetId === id
  function reject(error: unknown) {
    if (!active()) return
    if (isAccessLost(error)) {
      controller.abort()
      close()
      ElMessage.warning('媒体已移除或访问权限已变更，正在刷新')
      emit('lost')
    } else {
      failed.value = true
    }
  }
  cleanup(() => {
    controller.abort()
    checkVideo = undefined
    if (original.value) URL.revokeObjectURL(original.value)
    if (video.value) {
      video.value.pause()
      video.value.removeAttribute('src')
      video.value.load()
    }
  })
  getAsset(id).then(value => {
    if (active() && value.assetId === id) detail.value = value
  }).catch(error => {
    // 普通详情错误仍能使用列表元信息；失权则不允许沿用旧图或下载地址。
    if (isAccessLost(error)) reject(error)
  })
  const url = mediaContentUrl(id)
  if (current.value?.kind === 'VIDEO') {
    // 原生播放器直连以保留 Range。error 不暴露状态码，仅失败时复核一个字节。
    checkVideo = () => {
      if (!active()) return
      http.get(url, { baseURL: '', signal, headers: { Range: 'bytes=0-0' }, responseType: 'blob' })
        .then(() => {
          if (!active()) return
          rangeVerified.value = true
          failed.value = true
        }).catch(reject)
    }
  } else {
    http.get<Blob>(url, { baseURL: '', signal, responseType: 'blob' }).then(({ data }) => {
      if (active()) original.value = URL.createObjectURL(data)
    }).catch(reject)
  }
}, { immediate: true })

// 切项替换整个舞台，忽略已移除元素的迟到事件。
function mediaEvent(event: Event) {
  const target = event.currentTarget
  if (!(target instanceof HTMLElement) || !target.isConnected || !current.value) return
  if (event.type !== 'error') ready.value = true
  else if (target === video.value) checkVideo?.()
  else failed.value = true
}
watch([panel, current, position], ([el, item]) => {
  if (!el) return
  immersive.value = !!item
  if (!item) return el.close()
  if (!el.open) el.showModal()
  strip.value?.querySelector('[aria-current=true]')?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
}, { flush: 'post' })
onBeforeUnmount(() => {
  panel.value?.close()
  immersive.value = false
})

// 横向序列不使用浏览器的 lazy 预取距离，进入条带的图片才设 src。
watch([strip, () => props.items], ([root], _, cleanup) => {
  if (!root) return
  const observer = new IntersectionObserver(entries => {
    for (const entry of entries) {
      const img = entry.target as HTMLImageElement
      if (!entry.isIntersecting || !root.contains(img) || root !== strip.value) continue
      img.src = img.dataset.src!
      observer.unobserve(img)
    }
  }, { root })
  root.querySelectorAll('img:not([src])').forEach(img => observer.observe(img))
  cleanup(() => observer.disconnect())
}, { flush: 'post' })
</script>

<template>
  <dialog ref="panel" class="viewer" aria-label="媒体预览" @cancel.prevent="close" @keydown="onKey">
    <template v-if="current">
      <header>
        <div class="info" aria-live="polite">
          <strong :title="current.name">{{ current.name }}</strong>
          <small>{{ metaText }}</small>
        </div>
        <button v-if="current.kind === 'IMAGE'" aria-label="旋转" title="向左旋转" @click="rotation -= 90"><Icon name="RotateCcw" /></button>
        <a v-if="detail || ready || original || rangeVerified" :href="mediaContentUrl(current.assetId)" :download="current.name"
          aria-label="下载原件" title="下载原件"><Icon name="Download" /></a>
        <button autofocus aria-label="关闭预览" title="关闭预览 (Esc)" @click="close"><Icon name="X" /></button>
      </header>
      <div :key="current.assetId" class="stage" @touchstart.passive="touchStart" @touchend.passive="touchEnd" @touchcancel="start = undefined">
        <div v-if="failed" role="status">{{ current.kind === 'VIDEO' ? '无法播放该视频，格式可能不受支持' : '该图片暂时无法预览' }}</div>
        <video v-else-if="current.kind === 'VIDEO'" ref="video" controls playsinline preload="metadata"
          :poster="poster" :src="mediaContentUrl(current.assetId)" @loadedmetadata="mediaEvent" @error="mediaEvent" />
        <div v-else class="picture" :class="{ sideways: rotation % 180 }" :style="{ transform: `rotate(${rotation}deg)` }">
          <span v-if="!ready" role="status">正在加载…</span>
          <img v-if="poster && !ready" :src="poster" alt="" @error="($event.target as HTMLImageElement).hidden = true" />
          <img v-if="original" v-show="ready" class="full-layer" :src="original" :alt="current.name" @load="mediaEvent" @error="mediaEvent" />
        </div>
      </div>
      <button class="prev" aria-label="上一张" :disabled="position <= 0" @click="step(-1)"><Icon name="ChevronLeft" /></button>
      <button class="next" aria-label="下一张" :disabled="position >= items.length - 1" @click="step(1)"><Icon name="ChevronRight" /></button>
      <div ref="strip" class="strip" role="group" aria-label="预览序列">
        <button v-for="(item, i) in items" :key="item.assetId" :aria-label="`预览：${item.name}`"
          :aria-current="item.assetId === current.assetId" :tabindex="i === position ? 0 : -1" @click="index = i">
          <Icon :name="item.kind === 'VIDEO' ? 'Video' : 'Image'" />
          <img v-if="item.thumbStatus === 'READY'" :data-src="thumbUrl(item.assetId)" alt=""
            @error="($event.target as HTMLImageElement).hidden = true" />
          <Icon v-if="item.kind === 'VIDEO'" class="play" name="Play" />
        </button>
      </div>
    </template>
  </dialog>
</template>

<style scoped>
:global(html:has(.viewer[open])) { overflow: hidden; }
.viewer {
  position: fixed; inset: 0; width: 100%; height: 100dvh; max-width: none; max-height: none; margin: 0;
  border: none; padding: 0; overflow: hidden; color: white; background: #0a0b0e; color-scheme: dark;
  --top: env(safe-area-inset-top, 0px); --bottom: env(safe-area-inset-bottom, 0px);
}
.viewer::backdrop { background: #0a0b0e; }
header { position: absolute; inset: var(--top) 0 auto; display: flex; align-items: center; gap: 8px; padding: 0 30px; height: 75px; }
.info { min-width: 0; margin-right: auto; }
strong { display: block; font-size: 15px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
small { display: block; font-size: 12px; line-height: 15px; margin-top: 4px; color: #ffffffa8; }
button, a {
  display: grid; place-items: center; position: relative; flex: none; padding: 0; border: none; width: 37px; height: 37px;
  color: inherit; border-radius: 50%; background: #ffffff17; cursor: pointer; transition: background var(--duration), opacity var(--duration);
}
button:hover:enabled, a:hover { background: #ffffff30; }
button:disabled { opacity: .35; cursor: default; }
:focus-visible { outline-color: #7ec1ff; }
.stage {
  position: absolute; inset: calc(78px + var(--top)) 76px calc(94px + var(--bottom)); display: grid;
  place-items: center; container-type: size; overflow: hidden; color: #ffffffb3; touch-action: pan-y pinch-zoom;
}
.picture, .stage img, video { position: absolute; width: 100%; height: 100%; object-fit: contain; }
.picture { display: grid; place-items: center; transition: transform var(--duration); }
.picture.sideways { width: 100cqh; height: 100cqw; }
.prev, .next { position: absolute; top: 50%; transform: translateY(-50%); }
.prev { left: 20px; }
.next { right: 20px; }
.strip {
  position: absolute; left: 50%; transform: translateX(-50%); bottom: calc(14px + var(--bottom));
  display: flex; gap: 5px; padding: 6px 12px; width: max-content; max-width: min(95vw, 940px);
  overflow-x: auto; overscroll-behavior: contain; scrollbar-width: none; scroll-padding: 12px;
}
.strip button { width: 51px; height: 47px; border-radius: 6px; opacity: .55; overflow: hidden; }
.strip button:hover, .strip button[aria-current=true] { opacity: 1; }
.strip [aria-current=true] { outline: 2px solid white; outline-offset: 2px; }
.strip button:focus-visible { outline: 2px solid #7ec1ff; }
.strip img { position: absolute; width: 100%; height: 100%; object-fit: cover; }
.strip .play { position: absolute; width: 14px; fill: white; filter: drop-shadow(0 1px 3px #0009); }
@media (max-width: 740px) {
  header { height: 66px; padding: 0 10px 0 16px; gap: 0; }
  strong { font-size: 13px; }
  small { font-size: 12px; line-height: 16px; }
  button, a { width: 44px; height: 44px; background-clip: content-box; padding: 5px; }
  .stage { inset: calc(69px + var(--top)) 8px calc(114px + var(--bottom)); }
  .prev, .next { top: auto; bottom: calc(68px + var(--bottom)); transform: none; padding: 4px; }
  .prev { left: 11px; }
  .next { right: 11px; }
  .strip { bottom: calc(12px + var(--bottom)); gap: 2px; }
  .strip button { width: 44px; height: 44px; padding: 0; border-radius: 6px; }
  .strip [aria-current=true] { outline-offset: 0; }
}
</style>
