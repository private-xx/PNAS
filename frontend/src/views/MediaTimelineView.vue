<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { thumbUrl } from '@/api/media'
import MediaViewer from '@/components/MediaViewer.vue'
import { useTimeline } from '@/components/media/timeline'
import Icon from '@/ui/Icon.vue'
import PageTools from '@/ui/PageTools.vue'
import { durationText } from '@/utils/format'

const { kind, query, groups, visible, viewerIndex, loaded, loading, finished, error, loadMore, reload, switchKind } = useTimeline()
const filters = [['', '全部'], ['IMAGE', '照片'], ['VIDEO', '视频']] as const
const emptyText = computed(() => kind.value === 'IMAGE' ? '还没有照片' : kind.value === 'VIDEO' ? '还没有视频' : '还没有照片或视频')
const placeholders = { PENDING: '生成中…', FAILED: '缩略图生成失败', SKIPPED: '暂不支持缩略图', READY: '缩略图加载失败' }
const broken = ref(new Set<string>())
watch(loaded, count => { if (!count) broken.value.clear() }, { flush: 'sync' })
watch(query, () => { viewerIndex.value = -1 })

function dayLabel(day: string) {
  const [year, month, date] = day.split('-').map(Number)
  const prefix = year === new Date().getFullYear() ? '' : `${year} 年 `
  return `${prefix}${month} 月 ${date} 日`
}

// 按实际内容区宽度（含侧栏折叠变化）和屏幕像素比选择规格，首次测量前不发图请求。
const timeline = ref<HTMLElement>()
const width = ref(0)
const mobile = window.matchMedia('(max-width: 740px)')
const phone = ref(mobile.matches)
const dpr = ref(window.devicePixelRatio)
let resolution: MediaQueryList | undefined
function trackResolution() {
  resolution?.removeEventListener('change', trackResolution)
  dpr.value = window.devicePixelRatio
  resolution = window.matchMedia(`(resolution: ${dpr.value}dppx)`)
  resolution.addEventListener('change', trackResolution)
}
// 滑块向右放大：3 到 8 档分别对应每行 8 到 3 列。
const zoom = ref(6)
const columns = computed(() => phone.value ? 3 : 11 - zoom.value)
const thumbSize = computed(() => {
  const gap = phone.value ? 4 : 6
  const tile = (width.value + (phone.value ? 12 : 0) - (columns.value - 1) * gap) / columns.value
  return tile * dpr.value > 256 ? 512 : 256
})
const observer = new ResizeObserver(([entry]) => {
  width.value = entry.contentRect.width
  phone.value = mobile.matches
})

// 慢速连接下 Chrome 的原生 lazy 会提前取完整页。接近视口时才提供地址，
// 加载过的图片保留在原位；换规格时由新元素重新测量。
const nearby = new IntersectionObserver(entries => {
  for (const { target, isIntersecting } of entries) {
    if (!isIntersecting || !target.isConnected || !(target instanceof HTMLImageElement)) continue
    nearby.unobserve(target)
    if (target.dataset.src) target.src = target.dataset.src
  }
}, { rootMargin: '320px 0px' })
const vNearby = {
  mounted: (img: HTMLImageElement) => nearby.observe(img),
  beforeUnmount: (img: HTMLImageElement) => nearby.unobserve(img),
}

function markBroken(event: Event) {
  const img = event.currentTarget as HTMLImageElement
  const url = img.getAttribute('src')
  if (url && img.isConnected) broken.value.add(url)
}

function onScroll() {
  if (query.value.trim() || error.value || viewerIndex.value !== -1) return
  const el = document.documentElement
  if (el.scrollTop + el.clientHeight >= el.scrollHeight - 400) void loadMore()
}

onMounted(() => {
  trackResolution()
  if (timeline.value) observer.observe(timeline.value)
  window.addEventListener('scroll', onScroll, { passive: true })
  void loadMore()
})
onBeforeUnmount(() => {
  resolution?.removeEventListener('change', trackResolution)
  observer.disconnect()
  nearby.disconnect()
  window.removeEventListener('scroll', onScroll)
})
</script>

<template>
  <PageTools>
    <template #path>
      <div class="path"><span>个人空间</span><Icon name="ChevronRight" />照片</div>
    </template>
    <template #search>
      <input v-model="query" type="search" aria-label="搜索已加载的照片和视频" autocomplete="off"
        :placeholder="phone ? '搜已加载项' : '搜索已加载项'" />
    </template>
  </PageTools>
  <div ref="timeline" class="timeline" :style="{ '--columns': columns }">
    <header>
      <h1>照片</h1>
      <div class="zoom">
        <button aria-label="缩小缩略图" :disabled="zoom === 3" @click="zoom--"><Icon name="ZoomOut" /></button>
        <input v-model.number="zoom" type="range" min="3" max="8" aria-label="照片大小" :aria-valuetext="`每行 ${columns} 项`" />
        <button aria-label="放大缩略图" :disabled="zoom === 8" @click="zoom++"><Icon name="ZoomIn" /></button>
      </div>
      <div class="segment" role="group" aria-label="媒体类型">
        <button v-for="[value, label] in filters" :key="value" :aria-pressed="value === kind"
          :aria-label="`筛选${label}`" @click="switchKind(value)"><span>{{ label }}</span></button>
      </div>
      <RouterLink to="/media/albums"><span>日期相册</span></RouterLink>
    </header>
    <p v-if="query.trim() && loaded" role="status" class="summary">
      {{ visible.length ? `已加载 ${loaded} 项，匹配 ${visible.length} 项` : `已加载的 ${loaded} 项中没有匹配的名称` }}
    </p>
    <section v-for="group in groups" :key="group.day">
      <div class="day">
        <h2><time :datetime="group.day">{{ dayLabel(group.day) }}</time></h2>
        <span>{{ group.items.length }} 项</span>
      </div>
      <div class="wall">
        <button v-for="item in group.items" :key="item.assetId" class="tile" :title="item.name" :aria-label="item.name"
          :aria-description="item.kind === 'VIDEO' ? '视频' : '照片'" @click="viewerIndex = visible.findIndex(row => row.assetId === item.assetId)">
          <img v-if="width && item.thumbStatus === 'READY' && !broken.has(thumbUrl(item.assetId, thumbSize))"
            v-nearby :key="thumbSize" :data-src="thumbUrl(item.assetId, thumbSize)" loading="lazy" decoding="async" alt=""
            @error="markBroken" />
          <span v-else-if="width" class="placeholder">{{ placeholders[item.thumbStatus] }}</span>
          <span v-if="item.kind === 'VIDEO'" class="duration">
            <Icon name="Play" />{{ item.durationMs == null ? '视频' : durationText(item.durationMs) }}
          </span>
        </button>
      </div>
    </section>
    <div v-if="loading" class="status" role="status">正在加载…</div>
    <div v-else-if="error" class="status" role="alert">
      <span>{{ error }}{{ loaded ? '，已加载内容可能已过期' : '' }}</span>
      <button @click="loadMore">重试</button>
    </div>
    <div v-else-if="!loaded" class="status empty" role="status">
      <Icon :name="kind === 'VIDEO' ? 'Video' : 'Images'" />{{ emptyText }}
    </div>
    <div v-else-if="!finished" class="status"><button @click="loadMore">加载更多</button></div>
    <MediaViewer v-model:index="viewerIndex" :items="visible" @lost="reload" />
  </div>
</template>

<style scoped>
.path, header, .zoom, .segment, .day, .duration, .status, header a, button { display: flex; align-items: center; }
.path { gap: 9px; font-size: 13px; font-weight: 500; white-space: nowrap; }
.path span { color: var(--sub); }
.path svg { width: 14px; color: var(--faint); }
header { gap: 13px; }
h1, h2 { margin: 0; letter-spacing: -.035em; }
h1 { margin-right: auto; font-size: 30px; line-height: 1.28; font-weight: 680; }
button, header a {
  justify-content: center; padding: 0; border: 0; background: transparent; color: inherit;
  text-decoration: none; font: inherit; cursor: pointer; transition: background var(--duration), color var(--duration);
}
header a, .status button { padding: 0 15px; height: 35px; border-radius: 11px; background: var(--soft); font-weight: 500; }
header a:hover, .status button:hover, .zoom button:enabled:hover { background: var(--hover); }
.zoom { gap: 8px; color: var(--deep); }
.zoom input { width: 78px; height: 4px; margin: 0; accent-color: var(--accent); cursor: pointer; }
.zoom button { width: 28px; height: 28px; border-radius: 9px; }
.zoom button:disabled { opacity: .4; cursor: default; }
.zoom svg { width: 16px; }
.segment { gap: 2px; padding: 3px; border-radius: 10px; background: var(--chip); }
.segment button span { display: grid; place-items: center; width: 100%; height: 100%; border-radius: inherit; }
.segment button { min-width: 56px; height: 29px; border-radius: 7px; color: var(--sub); font-size: 13px; font-weight: 500; }
.segment button:hover { color: var(--ink); }
.segment [aria-pressed=true] span { color: var(--ink); background: var(--card); box-shadow: 0 1px 4px #07132720; }
section { margin-top: 36px; }
.day { justify-content: space-between; align-items: baseline; margin-bottom: 14px; }
h2 { font-size: 19px; line-height: 1.35; font-weight: 650; }
.day span { font-size: 12px; color: var(--sub); font-variant-numeric: tabular-nums; }
.wall { display: grid; grid-template-columns: repeat(var(--columns), minmax(0, 1fr)); gap: 6px; }
.tile {
  position: relative; overflow: hidden; width: 100%; aspect-ratio: 1.22; border-radius: 8px;
  background: var(--soft); scroll-margin-block: calc(var(--top-height) + 12px) 106px;
}
.tile img { width: 100%; height: 100%; object-fit: cover; transition: transform var(--duration); }
@media (hover: hover) { .tile:hover img { transform: scale(1.045); } }
.placeholder { padding: 4px; font-size: 12px; color: var(--sub); }
.duration {
  position: absolute; bottom: 9px; right: 10px; gap: 4px; padding: 0 6px; border-radius: 6px;
  background: #0009; color: white; font-size: 11px; line-height: 20px; font-variant-numeric: tabular-nums;
}
.duration svg { width: 10px; height: 10px; fill: currentColor; }
.summary, .status { margin: 28px 0 0; color: var(--sub); text-align: center; overflow-wrap: anywhere; }
.status { gap: 12px; justify-content: center; flex-wrap: wrap; }
.status button { color: var(--active-text); }
.empty { min-height: 35vh; flex-direction: column; }
.empty svg { width: 42px; height: 42px; color: var(--faint); stroke-width: 1.4; }
@media (max-width: 740px) {
  .path span, .path svg, .zoom { display: none; }
  header { gap: 8px; height: 34px; }
  h1 { font-size: 27px; }
  header a, header a:hover { height: 44px; padding: 0; background: transparent; font-size: 13px; }
  header a span { padding: 0 11px; line-height: 31px; background: var(--soft); border-radius: 11px; }
  .segment { height: 31px; }
  .segment button { min-width: 44px; height: 44px; font-size: 12px; }
  .segment button span { height: 25px; }
  .status button { height: 44px; }
  section { margin-top: 24px; }
  .day { margin-bottom: 10px; }
  h2 { font-size: 17px; }
  .day span { font-size: 11px; }
  .wall { margin-inline: -6px; gap: 4px; }
  .tile { aspect-ratio: 1; border-radius: 5px; }
  .duration { bottom: 5px; right: 5px; font-size: 10px; line-height: 16px; padding: 0 4px; }
}
@media (max-width: 380px) {
  input[type=search]::placeholder { font-size: 12px; }
  input[type=search]:placeholder-shown::-webkit-search-cancel-button { display: none; }
  h1 { font-size: 24px; }
  header a span { padding-inline: 8px; }
}
</style>
