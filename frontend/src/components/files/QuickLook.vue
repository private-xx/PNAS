<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { TimelineItem } from '@/api/media'
import { contentUrl, type NodeDto } from '@/api/nodes'
import { useNavigation } from '@/ui/navigation'
import Icon from '@/ui/Icon.vue'
import { sizeText } from '@/utils/format'
import MediaViewer from '../MediaViewer.vue'
import FileArt from './FileArt.vue'
import { fileType } from './presentation'

const props = defineProps<{ node: NodeDto; thumb?: TimelineItem; downloadable: boolean }>()
const emit = defineEmits<{ close: [] }>()
const visible = ref(true)
const index = ref(-1)
const { immersive } = useNavigation()
const items = computed(() => props.thumb && props.downloadable ? [props.thumb] : [])
watch(index, value => { immersive.value = value >= 0 })
onBeforeUnmount(() => { immersive.value = false })
</script>

<template>
  <el-dialog v-model="visible" title="快速查看" width="min(410px, 92vw)" align-center append-to-body
    :close-on-press-escape="index < 0" class="quick-look" @closed="emit('close')">
    <div class="look">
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
        <button v-if="items.length" @click="index = 0"><Icon name="Eye" />预览</button>
        <a :href="contentUrl(node.id)" :download="node.name"><Icon name="Download" />下载</a>
      </div>
    </div>
  </el-dialog>
  <MediaViewer v-if="items.length" v-model:index="index" :items="items" />
</template>

<style scoped>
:global(.el-dialog.quick-look) { border-radius: 20px; padding: 22px; }
:global(.quick-look .el-dialog__headerbtn) { width: 48px; height: 48px; }
.look { max-height: 72dvh; overflow: auto; overflow-wrap: anywhere; color: var(--ink); }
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
