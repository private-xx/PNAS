<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { TimelineItem } from '@/api/media'
import { contentUrl, type NodeDto } from '@/api/nodes'
import Icon from '@/ui/Icon.vue'
import { sizeText } from '@/utils/format'
import MediaViewer from '../MediaViewer.vue'
import FileArt from './FileArt.vue'
import { fileType } from './presentation'

const props = defineProps<{ node: NodeDto; thumb?: TimelineItem; downloadable: boolean }>()
const emit = defineEmits<{ close: []; lost: [] }>()
const panel = ref<HTMLDialogElement>()
const preview = ref<HTMLButtonElement>()
const index = ref(-1)
const items = computed(() => props.thumb && props.downloadable ? [props.thumb] : [])
// 先释放原生模态框，再移交给灯箱；Esc 返回时恢复触发按钮。
function openPreview() {
  panel.value?.close()
  index.value = 0
}
onMounted(() => panel.value?.showModal())
watch(index, value => {
  if (value !== -1 || !panel.value) return
  panel.value.showModal()
  preview.value?.focus({ preventScroll: true })
}, { flush: 'post' })
onBeforeUnmount(() => panel.value?.close())
</script>

<template>
  <dialog ref="panel" class="quick-look" aria-label="快速查看" @cancel.prevent="emit('close')" @click.self="emit('close')">
    <div class="look">
      <header>快速查看<button aria-label="关闭快速查看" @click="emit('close')"><Icon name="X" /></button></header>
      <FileArt class="artwork" :node="node" :thumb="items[0]" />
      <h2>{{ node.name }}</h2>
      <dl>
        <dt>种类</dt><dd>{{ fileType(node).label }}</dd>
        <dt>大小</dt><dd>{{ sizeText(node.sizeBytes) }}</dd>
        <template v-if="node.updatedAt"><dt>修改时间</dt><dd>{{ new Date(node.updatedAt).toLocaleString('zh-CN') }}</dd></template>
        <template v-if="node.trashedAt"><dt>删除时间</dt><dd>{{ new Date(node.trashedAt).toLocaleString('zh-CN') }}</dd></template>
        <template v-if="node.ownerDisplayName"><dt>所有者</dt><dd>{{ node.ownerDisplayName }}</dd></template>
      </dl>
      <div v-if="downloadable" class="buttons">
        <button v-if="items.length" ref="preview" @click="openPreview"><Icon name="Eye" />预览</button>
        <a :href="contentUrl(node.id)" :download="node.name"><Icon name="Download" />下载</a>
      </div>
    </div>
  </dialog>
  <MediaViewer v-if="items.length" v-model:index="index" :items="items" @lost="emit('lost')" />
</template>

<style scoped>
:global(html:has(.quick-look[open])) { overflow: hidden; }
.quick-look { border: 0; border-radius: 20px; padding: 0; width: min(410px, 92vw); background: var(--card); color: var(--ink); }
.quick-look::backdrop { background: #0007; }
.look { padding: 22px; max-height: 85dvh; overflow: auto; overflow-wrap: anywhere; }
header { display: flex; align-items: center; justify-content: space-between; margin: -10px -10px 6px 0; font-size: 18px; }
header button { width: 44px; padding: 0; background: transparent; color: var(--sub); }
header button:hover { background: var(--hover); }
.artwork { height: 124px; }
h2 { margin: 12px 0 22px; font-size: 18px; text-align: center; }
dl { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 12px; margin: 0; padding: 16px; border-radius: 14px; background: var(--soft); }
dt { color: var(--sub); }
dd { margin: 0; text-align: right; }
.buttons { margin-top: 20px; display: flex; justify-content: center; gap: 12px; }
a, button { border: 0; background: var(--soft); color: inherit; font: inherit; cursor: pointer; border-radius: 11px; text-decoration: none;
  display: inline-flex; align-items: center; justify-content: center; gap: 8px; min-height: 44px; padding: 0 24px; }
a { background: #0671e4; color: white; }
</style>
