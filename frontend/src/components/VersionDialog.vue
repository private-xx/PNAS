<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { versionContentUrl, type NodeDto } from '@/api/nodes'
import { sizeText } from '@/utils/format'
import { useVersionHistory } from './fileBatch'

const props = defineProps<{ node: NodeDto }>()
const emit = defineEmits<{ close: []; lost: []; changed: [] }>()
const { versions, current, busy, notice, error, load, restore } = useVersionHistory(
  props.node.id, () => emit('lost'), () => emit('changed'),
)
const source = ref<number>()

function confirmRollback() {
  if (!source.value || !props.node.capabilities.includes('ROLLBACK')) return
  void restore(source.value)
  source.value = undefined
}

onMounted(load)
</script>

<template>
  <el-dialog :model-value="true" title="版本历史" top="6vh" width="min(560px, 94vw)"
    :before-close="() => emit('close')" :close-on-click-modal="false">
    <div class="history">
      <strong>{{ node.name }}</strong>
      <template v-if="source">
        <p>将从 v{{ source }} 回滚，当前版本为 v{{ current }}。回滚会生成新版本，已有版本全部保留。</p>
      </template>
      <template v-else>
        <el-alert v-if="notice" :title="notice" :closable="false" />
        <el-alert v-if="error" :title="error" type="error" :closable="false" />
        <p v-if="busy">正在处理…</p>
        <p v-else-if="!error && !versions.length">暂无版本</p>
        <div v-for="version in versions" :key="version.versionNo" class="version">
          <div>
            v{{ version.versionNo }}{{ current === version.versionNo ? '（当前）' : '' }} · <span>{{ sizeText(version.sizeBytes) }}</span>
            <div class="time">{{ new Date(version.createdAt).toLocaleString() }}</div>
          </div>
          <div>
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
        <el-button type="primary" @click="confirmRollback">确认回滚</el-button>
      </template>
      <el-button v-else-if="error" @click="load">重新加载</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.history { overflow-wrap: anywhere; max-height: 65dvh; overflow-y: auto; }
.version {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.3rem;
  padding: 0.6rem 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.time { color: var(--el-text-color-secondary); font-size: 0.8rem; }
.el-alert { margin-top: 0.6rem; }
</style>
