<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { versionContentUrl, type NodeDto } from '@/api/nodes'
import { sizeText } from '@/utils/format'
import { useVersionHistory } from './fileBatch'

const props = withDefaults(defineProps<{ node: NodeDto; sourceReady?: boolean }>(), { sourceReady: true })
const emit = defineEmits<{ close: []; lost: []; changed: []; 'busy-change': [value: boolean] }>()
const { versions, current, busy, notice, error, load, restore } = useVersionHistory(
  props.node.id, () => emit('lost'), () => emit('changed'),
)
const source = ref<number>()
watch(busy, value => emit('busy-change', value), { flush: 'sync' })

function confirmRollback() {
  if (!props.sourceReady || !source.value || !props.node.capabilities.includes('ROLLBACK')) return
  void restore(source.value)
  source.value = undefined
}

onMounted(load)
</script>

<template>
  <el-dialog :model-value="true" title="版本历史" class="file-operation" align-center append-to-body width="min(500px, 92vw)"
    :show-close="!busy" :close-on-press-escape="!busy" :before-close="() => !busy && emit('close')" :close-on-click-modal="false">
    <div class="history">
      <strong>{{ node.name }}</strong>
      <template v-if="source">
        <p>将从 v{{ source }} 回滚，当前版本为 v{{ current }}。回滚会生成新版本，已有版本全部保留。</p>
      </template>
      <template v-else>
        <el-alert v-if="notice" :title="notice" :closable="false" />
        <el-alert v-if="error" :title="error" type="error" :closable="false" />
        <p v-if="busy" role="status">正在处理…</p>
        <p v-else-if="!error && !versions.length">暂无版本</p>
        <div v-for="version in versions" :key="version.versionNo" class="version">
          <div>
            v{{ version.versionNo }}{{ current === version.versionNo ? '（当前）' : '' }} · <span>{{ sizeText(version.sizeBytes) }}</span>
            <div class="time">{{ new Date(version.createdAt).toLocaleString() }}</div>
          </div>
          <div v-if="!busy && sourceReady">
            <el-button text tag="a" :href="versionContentUrl(node.id, version.versionNo)" download>下载</el-button>
            <el-button v-if="node.capabilities.includes('ROLLBACK') && current !== version.versionNo"
              text type="primary" :disabled="busy" @click="source = version.versionNo">回滚</el-button>
          </div>
        </div>
      </template>
    </div>
    <template #footer>
      <template v-if="source">
        <el-button @click="source = undefined">取消</el-button>
        <el-button type="primary" :disabled="!sourceReady" @click="confirmRollback">确认回滚</el-button>
      </template>
      <el-button v-else-if="error" @click="load">重新加载</el-button>
      <el-button v-else :disabled="busy" @click="emit('close')">完成</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.history { overflow-wrap: anywhere; line-height: 1.6; }
strong { display: block; padding: 12px 14px; color: var(--ink); background: var(--soft); border-radius: 14px; }
.version {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.3rem;
  padding: 0.6rem 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.time { color: var(--sub); font-size: 12px; font-variant-numeric: tabular-nums; }
.el-alert { margin-top: 0.6rem; }
</style>
