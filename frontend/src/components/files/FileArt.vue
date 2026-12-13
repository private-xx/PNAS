<script setup lang="ts">
import { computed, ref, useId, watchEffect } from 'vue'
import { thumbUrl, type TimelineItem } from '@/api/media'
import type { NodeDto } from '@/api/nodes'
import Icon from '@/ui/Icon.vue'
import { durationText } from '@/utils/format'
import { fileType } from './presentation'

const props = defineProps<{ node: NodeDto; thumb?: TimelineItem; cover?: boolean; compact?: boolean }>()
const id = useId()
const type = computed(() => fileType(props.node))
const badge = computed(() => {
  const name = props.node.name
  if (/照片|相册|图片|photo|image/i.test(name)) return 'Image'
  if (/设计|素材|design/i.test(name)) return 'palette'
  if (/工作|项目|work|project/i.test(name)) return 'BriefcaseBusiness'
  if (/影视|电影|视频|movie|video/i.test(name)) return 'Film'
  if (/音乐|music/i.test(name)) return 'Music'
  if (/旅行|旅游|假期|trip|travel/i.test(name)) return 'plane'
  if (/个人|私人|personal/i.test(name)) return 'UserRound'
  if (/共享|团队|share/i.test(name)) return 'Users'
  if (/备份|backup/i.test(name)) return 'CloudCheck'
  return 'Layers3'
})

const art = ref<HTMLElement>()
const source = ref('')
const loaded = ref(false)
// 横滑区以外及长目录下方均不取图；失败时保留底层类型图。
watchEffect(cleanup => {
  const asset = props.thumb?.assetId
  const target = art.value
  const size = props.cover ? 512 : 256
  loaded.value = false
  source.value = ''
  if (!asset || !target) return
  const observer = new IntersectionObserver(([entry]) => {
    if (entry.isIntersecting && props.thumb?.assetId === asset && target.isConnected) {
      source.value = thumbUrl(asset, size)
      observer.disconnect()
    }
  })
  observer.observe(target)
  cleanup(() => observer.disconnect())
})
</script>

<template>
  <span ref="art" aria-hidden="true" class="art" :class="{ cover, compact }" :style="{ '--tint': type.color }">
    <span v-if="node.kind === 'DIR'" class="folder">
      <svg viewBox="0 0 128 104">
        <defs>
          <linearGradient :id="`${id}-back`" x2="0" y2="1">
            <stop stop-color="#6aceff"/><stop offset=".24" stop-color="#218ee7"/><stop offset="1" stop-color="#2582e7"/>
          </linearGradient>
          <linearGradient :id="`${id}-face`" x2=".17" y2="1">
            <stop stop-color="#9ce5ff"/><stop offset=".17" stop-color="#7cd5ff"/>
            <stop offset=".72" stop-color="#55b9ff"/><stop offset="1" stop-color="#40a9fc"/>
          </linearGradient>
          <linearGradient :id="`${id}-edge`" x2="0" y2="1">
            <stop stop-color="#a6e9ff"/><stop offset="1" stop-color="#1386e3"/>
          </linearGradient>
        </defs>
        <path d="M4 16Q4 6 14 6H46Q51 6 55 10L61 16H113Q124 16 124 27V87Q124 98 113 98H15Q4 98 4 87Z" :fill="`url(#${id}-back)`"/>
        <path d="M5 18Q5 7 15 7H45Q50 7 54 11L60 17" fill="none" stroke="#b6edff"/>
        <rect x="10" y="21" width="108" height="65" rx="5" fill="#ebfbff"/>
        <rect x="8" y="24" width="112" height="64" rx="5" fill="#c9edff"/>
        <path d="M3 35Q3 26 13 26H115Q125 26 125 35L123 88Q123 98 113 98H15Q5 98 5 88Z"
          :stroke="`url(#${id}-edge)`" stroke-width="1.2" :fill="`url(#${id}-face)`"/>
        <path d="M4 36Q4 27 14 27H114Q124 27 124 36" stroke="#edfbff" stroke-width="1.6" fill="none"/>
        <path d="M7 87Q7 96 16 96H112Q121 96 121 87" stroke="#83d3ff" opacity=".75" fill="none"/>
      </svg>
      <svg v-if="badge === 'plane' || badge === 'palette'" class="stamp" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linejoin="round">
        <path v-if="badge === 'plane'" d="M21 3Q19 2 16 5L13 8 4 6 2 8 10 13 6 17 3 16 2 17 7 22 8 21 7 18 11 14 16 22 18 20 16 11 19 8Q22 5 21 3Z"/>
        <g v-else><path d="M12 22a10 10 0 1 1 10-10q0 4-5 4h-3q-3 0-1 3t-1 3Z"/>
          <path d="M6 12h.1M9 7h.1M14 6h.1M18 10h.1" stroke-linecap="round" stroke-width="2.6"/></g>
      </svg>
      <Icon v-else :name="badge" class="stamp" />
    </span>
    <svg v-else-if="!loaded" viewBox="0 0 130 132" class="sheet">
      <path fill="#fff" stroke="#dfe3e9" d="M20 1H91L115 25V125Q115 131 109 131H21Q15 131 15 125V7Q15 1 20 1Z"/>
      <path fill="#e3e7eb" d="M90 1V19Q90 26 97 26H115Z"/>
      <rect x="28" y="20" width="44" height="6" rx="2" fill="currentColor"/>
      <g v-if="type.icon === 'FileSpreadsheet'">
        <path fill="currentColor" opacity=".14" d="M28 33H101V83H28Z"/>
        <path fill="currentColor" opacity=".6" d="M28 33H101V40H28Z"/>
        <path d="M33 40V83M53 40V83M73 40V83M93 40V83M28 47H101M28 57H101M28 67H101M28 77H101" stroke="white" stroke-width="2"/>
      </g>
      <g v-else-if="type.icon === 'FileText' || type.icon === 'File'">
        <path d="M29 36H100M29 44H100M29 52H100M29 60H100M29 68H70" stroke="#d9dfe7" stroke-width="3.6" stroke-linecap="round"/>
        <path d="M28 81H101V100H28Z" fill="currentColor" opacity=".13"/>
        <path d="M28 95L46 88L59 91L76 84L88 88L101 82" stroke="currentColor" fill="none" opacity=".65" stroke-width="2"/>
      </g>
      <g v-else>
        <rect x="27" y="34" width="76" height="54" rx="5" fill="currentColor" opacity=".14"/>
        <Icon :name="type.icon" x="44" y="40" width="42" height="42" />
      </g>
      <rect x="4" y="93" :width="22 + 9 * type.tag.length" height="24" rx="5" fill="currentColor"/>
      <text :x="15 + 4.5 * type.tag.length" y="110" text-anchor="middle" font-size="14" font-weight="700" fill="white">{{ type.tag }}</text>
    </svg>
    <span v-if="source" class="frame" :class="{ loaded }">
      <img :key="source" :src="source" alt="" @load="loaded = true" @error="source = ''" />
      <span v-if="!compact && thumb?.kind === 'VIDEO' && thumb.durationMs" class="duration">
        <Icon name="Play" />{{ durationText(thumb.durationMs) }}
      </span>
    </span>
  </span>
</template>

<style scoped>
.art { position: relative; display: flex; align-items: center; justify-content: center; color: var(--tint); }
.folder { position: relative; aspect-ratio: 128/104; height: 100%; max-width: 96%; filter: drop-shadow(0 3px 3px #0055931a); }
.folder > svg:first-child { width: 100%; height: 100%; }
.stamp {
  position: absolute; top: 59%; left: 50%; transform: translate(-50%, -50%); width: 31%; height: 37%;
  color: #0671c8; opacity: .54; filter: drop-shadow(0 1px .4px #c7efffb0);
}
.sheet { height: 100%; max-width: 100%; filter: drop-shadow(0 2px 3px #24324814); }
.frame {
  position: absolute; height: 91%; max-width: 95%; aspect-ratio: 1.36; border-radius: 8px; overflow: hidden;
  border: 3px solid var(--card); box-shadow: 0 2px 5px #102a4518, 0 0 0 1px var(--line); opacity: 0;
}
.loaded { opacity: 1; }
.frame img { width: 100%; height: 100%; object-fit: cover; display: block; }
.compact .frame { border-width: 1px; border-radius: 4px; }
.duration {
  position: absolute; bottom: 4px; right: 4px; padding: 0 4px; display: flex; align-items: center; gap: 4px;
  background: #0b162a94; border-radius: 5px; font-size: 10px; line-height: 16px; color: white;
}
.duration svg { width: 8px; height: 8px; fill: currentColor; }
.cover {
  aspect-ratio: 1.91; overflow: hidden;
  background: linear-gradient(135deg, color-mix(in srgb, var(--tint) 24%, var(--card)), color-mix(in srgb, var(--tint) 64%, var(--card)));
}
.cover .sheet { position: absolute; height: 75%; transform: rotate(-7deg); filter: drop-shadow(0 6px 8px #31293d27); }
.cover .frame { inset: 0; border: 0; border-radius: 0; height: 100%; max-width: none; width: 100%; }
.cover .duration { bottom: 9px; right: 9px; font-size: 11px; padding: 2px 7px; }
@media (max-width: 1100px) { .cover { aspect-ratio: 1.62; } }
</style>
