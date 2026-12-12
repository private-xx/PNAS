<script setup lang="ts">
import { onMounted, onUnmounted } from 'vue'
import { maintenance, types, useStorageAdmin, type ConfirmAction } from './adminWorkflows'

const props = defineProps<{ canManage: () => boolean; confirm: ConfirmAction }>()
const { saved, draft, busy, refreshing, changed, blocked, validDays, error, notice, tracks, load, save, start, refresh } =
  useStorageAdmin(props.canManage, props.confirm)
let timer: number
onMounted(() => {
  void load()
  timer = window.setInterval(() => {
    if (Object.values(tracks).some(t => !t.state || ['QUEUED', 'RUNNING', 'FAILED'].includes(t.state))) void refresh()
  }, 5000)
})
onUnmounted(() => window.clearInterval(timer))
</script>

<template>
  <el-card shadow="never">
    <template #header>
      <div class="line">
        <strong>存储策略</strong>
        <el-button :disabled="busy" @click="load">重载策略</el-button>
      </div>
    </template>
    <template v-if="saved">
      <div class="line">
        <label>回收站保留天数
          <input v-model.number="draft.retentionDays" type="number" min="1" max="3650" step="1" :disabled="busy" />
        </label>
        <span>已保存 {{ saved.retentionDays }} 天 · 按 UTC 整天计算</span>
      </div>
      <p>开关独立生效，保存后控制每日实删和手动执行。关闭时每日只预览。</p>
      <div class="tasks">
        <section v-for="type in types" :key="type">
          <strong>{{ maintenance[type].title }}</strong>
          <p v-if="type === 'TRASH'">按输入天数试算到期子树。清除元数据和版本无法撤销，不代表立即释放磁盘。</p>
          <p v-else>预览和实删前均需运维离线核验并登记源卷身份，否则任务会失败。无引用对象至少保护 24 小时，下一轮复查后才可能删除。</p>
          <div class="line">
            <el-switch
              v-model="draft[maintenance[type].flag]" :disabled="busy"
              :aria-label="`${maintenance[type].title}实删`" active-text="允许实删"
            />
            <span>已保存：{{ saved[maintenance[type].flag] ? '允许实删' : '仅预览' }}</span>
          </div>
          <div class="line">
            <el-button type="primary" plain :disabled="busy || (type === 'TRASH' && !validDays)" @click="start(type)">
              {{ type === 'TRASH' ? '试算到期数量' : '预览物理回收' }}
            </el-button>
            <el-button type="danger" plain :disabled="busy || changed || !saved[maintenance[type].flag]" @click="start(type, false)">
              {{ type === 'TRASH' ? '清除到期项' : '执行物理回收' }}
            </el-button>
          </div>
          <div v-if="tracks[type]" class="result" aria-live="polite">
            <router-link :to="{ name: 'jobs', query: { id: tracks[type]!.id } }">任务中心 · {{ tracks[type]!.id }}</router-link>
            <p :class="{ failure: tracks[type]!.failed }">
              {{ tracks[type]!.ready ? '预览完成：' : tracks[type]!.state === 'RUNNING' ? '执行中：' : '' }}{{ tracks[type]!.message }}
            </p>
          </div>
        </section>
      </div>
      <p v-if="blocked" role="status">{{ blocked }}</p>
      <div class="line">
        <el-button type="primary" :disabled="busy || refreshing || !changed || !!blocked" @click="save">保存存储策略</el-button>
        <el-button v-if="tracks.TRASH || tracks.GC" :disabled="busy" :loading="refreshing" @click="refresh">刷新任务</el-button>
        <span v-if="notice && !changed" role="status">{{ notice }}</span>
      </div>
    </template>
    <p v-if="error" role="alert" class="failure">{{ error }}</p>
  </el-card>
</template>

<style scoped>
.line, .tasks {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.5rem;
}
.line .el-button { margin: 0; }
.line span, p { font-size: 0.9rem; color: var(--el-text-color-regular); line-height: 1.55; }
input { width: 6rem; height: 36px; padding: 0.5rem; border: 1px solid var(--el-border-color); border-radius: 4px; }
.tasks { margin-bottom: 1rem; align-items: stretch; }
section {
  flex: 1 1 21rem;
  min-width: 0;
  padding: 1rem;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  overflow-wrap: anywhere;
}
.line + .line, .result { margin-top: 0.75rem; }
.result a { font-size: 0.9rem; color: var(--el-color-primary-dark-2); }
.failure { color: var(--el-color-danger-dark-2); }
</style>
