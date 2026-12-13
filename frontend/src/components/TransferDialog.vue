<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref, watch, watchEffect } from 'vue'
import Icon from '@/ui/Icon.vue'
import { labels, statuses, useFileBatch, useTransferTarget, type BatchResult, type TransferProps } from './fileBatch'

const props = withDefaults(defineProps<TransferProps & {
  sourceReady?: boolean; sourceFailed?: boolean; invalidSources?: ReadonlySet<string>; sourceRevoked?: boolean
}>(), { sourceReady: true })
const emit = defineEmits<{
  close: []; lost: [results: BatchResult[]]; sourceLost: []; changed: []; 'busy-change': [value: boolean]
}>()
const redacted = ref(false)
const { start, cancel, retry, canRetry, results, conflicts, busy, cancelled, progress } = useFileBatch(
  props.rows, props.op, results => emit('lost', results), () => { if (!redacted.value) emit('changed') },
)
const choosing = props.op === 'move' || props.op === 'copy'
const permanent = props.op === 'permanent'
const confirmed = ref(false)
const armed = ref(false)
let armTimer: number | undefined
onScopeDispose(() => window.clearTimeout(armTimer))
const cancelButton = ref<{ $el: HTMLButtonElement }>()
const names = ref<Record<string, string>>({})
const { sources, area, crumbs, current, directories, destination, loading, error, browse } =
  useTransferTarget(props, () => emit('sourceLost'))
watch(busy, value => emit('busy-change', value), { flush: 'sync' })

// 只有成功移动会使源正常消失。重试中的移动可能先从目录消失、后收到成功回执。
const invalidResult = computed(() => results.value.some(row => props.invalidSources?.has(row.id)
  && !(props.op === 'move' && row.status === 'success')))
watchEffect(() => {
  if (!redacted.value) {
    const revoked = props.op === 'copy' ? props.invalidSources?.size : !busy.value && invalidResult.value
    if (!props.sourceRevoked && !revoked) return
    redacted.value = true
    if (busy.value) cancel()
  }
  if (!busy.value && results.value.length) emit('lost', results.value)
})

function close() {
  if (!busy.value) emit('close')
}

function preventRepeat(event: KeyboardEvent) {
  if (permanent && event.repeat && ['Enter', ' '].includes(event.key)) event.preventDefault()
}

function confirm(event: MouseEvent) {
  if (!props.sourceReady || (choosing && !destination.value) || busy.value) return
  if (permanent && !confirmed.value) {
    confirmed.value = true
    armTimer = window.setTimeout(() => { armed.value = true }, 450)
    cancelButton.value?.$el.focus()
    return
  }
  if (permanent && (!armed.value || event.detail > 1)) return
  void start(destination.value)
}

onMounted(() => {
  if (choosing) void browse(area.value)
})
</script>

<template>
  <el-dialog :model-value="true" :title="`${labels[op]} · ${rows.length} 项`" class="file-operation" align-center append-to-body width="min(500px, 92vw)"
    :show-close="!busy" :before-close="close" :close-on-click-modal="false" :close-on-press-escape="!busy">
    <div v-if="redacted || invalidResult" class="body" role="status">权限已变更，正在等待当前项完成…</div>
    <div v-else-if="results.length" class="body" aria-live="polite">
      <div v-if="sourceFailed && conflicts.size" role="status">
        目录刷新失败，核实权限后才能改名重试。
        <el-button text type="primary" :disabled="busy" @click="emit('changed')">重新核实目录</el-button>
      </div>
      <div v-for="result in results" :key="result.id" class="result">
        <el-tag disable-transitions :type="result.status === 'failed' ? 'danger' : result.status === 'success' ? 'success' : 'info'">
          {{ statuses[result.status] }}
        </el-tag>
        {{ sources.get(result.id)?.name }}
        <span v-if="result.reason && !conflicts.has(result.id)"> · {{ result.reason }}</span>
        <template v-if="conflicts.has(result.id)">
          <p>目标冲突：已有同名项。请改名后重试，不会覆盖或合并。</p>
          <div class="rename">
            <el-input v-model="names[result.id]" aria-label="新的名称" placeholder="输入新的名称" :disabled="busy" />
            <el-button type="primary" :disabled="!sourceReady || !canRetry(result.id, names[result.id])"
              @click="sourceReady && retry(result.id, names[result.id])">改名重试</el-button>
          </div>
        </template>
      </div>
    </div>
    <div v-else-if="busy" class="body" role="status">
      <strong>正在{{ labels[op] }} · {{ progress }} / {{ rows.length }}</strong>
      <progress :value="progress - 1" :max="rows.length" aria-label="已处理" />
      <span v-if="rows.length > 1">取消只会跳过未开始的项。</span>
    </div>
    <div v-else class="body">
      <div class="sources">
        <div v-for="row in rows" :key="row.id">
          <Icon :name="row.kind === 'DIR' ? 'Folder' : 'File'" />
          <div>{{ row.name }}<div v-if="permanent" class="time">删除时间：{{ row.trashedAt }}</div></div>
        </div>
      </div>
      <template v-if="choosing">
        <p v-if="op === 'move'">只能在同一私人根内移动。移动可能改变继承权限，协作者须在同一共享根和授权范围内操作。</p>
        <p v-else>仅复制当前版本，不带历史和原共享设置。副本归目标目录所有者，继承目标权限。</p>
        <el-button-group v-if="op === 'copy'">
          <el-button :type="area === 'home' ? 'primary' : 'default'" @click="browse('home')">我的文件</el-button>
          <el-button :type="area === 'shared' ? 'primary' : 'default'" @click="browse('shared')">共享给我</el-button>
        </el-button-group>
        <div class="destination">
          目标：<button class="path" @click="browse(area)">{{ area === 'home' ? '我的文件' : '共享给我' }}</button>
          <template v-for="(crumb, index) in crumbs" :key="crumb.id">
            / <button class="path" @click="browse(area, crumbs.slice(0, index + 1), true)">{{ crumb.name }}</button>
          </template>
        </div>
        <p v-if="loading">正在加载目录…</p>
        <template v-else>
          <el-alert v-if="error" type="warning" :title="error" :closable="false" />
          <el-button v-if="error" text @click="browse(area, [...crumbs], true)">重新加载</el-button>
          <p v-else-if="!current && area === 'shared'">请选择实际共享目录</p>
          <p v-else-if="!destination">当前目录只读</p>
          <p v-else-if="current && area === 'shared'">
            目标目录所有者：{{ current.ownerDisplayName }}。{{ op === 'copy' ? '新增内容归该所有者。' : '移动不改变所有权。' }}
          </p>
          <button v-for="dir in directories" :key="dir.id" class="path folder" @click="browse(area, [...crumbs, dir])">
            <Icon name="Folder" />{{ dir.name }}<span v-if="area === 'shared' && !current">（来自{{ dir.ownerDisplayName }}）</span>
          </button>
        </template>
      </template>
      <p v-else-if="op === 'restore'">恢复后，原共享授权将按当前权限重新生效。遇到同名项将自动改名。</p>
      <p v-else-if="op === 'trash'">移入回收站后，其他人将无法访问这些内容。只有内容所有者或管理员可以从回收站恢复。</p>
      <el-alert v-else type="warning" :closable="false"
        :title="`${confirmed ? '再次确认：' : ''}永久删除上述内容及全部历史版本？此操作不可撤销，不会立即释放空间。`" />
    </div>
    <template #footer>
      <el-button v-if="busy && rows.length > 1 && !results.length" :disabled="cancelled" @click="cancel">
        {{ cancelled ? '等待当前项完成' : '取消未开始项' }}
      </el-button>
      <el-button v-else-if="busy" loading>处理中</el-button>
      <el-button v-else-if="results.length" @click="close">完成</el-button>
      <template v-else>
        <el-button ref="cancelButton" @keydown="preventRepeat" @click="close">取消</el-button>
        <el-button :key="String(confirmed)" :type="permanent || op === 'trash' ? 'danger' : 'primary'"
          :disabled="!sourceReady || (choosing && !destination) || (confirmed && !armed)"
          @pointerdown="confirmed && !armed && $event.preventDefault()" @keydown="preventRepeat" @click="confirm">
          {{ permanent && !confirmed ? '继续永久删除' : `确认${labels[op]}` }}
        </el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.body { overflow-wrap: anywhere; line-height: 1.6; }
.sources { max-height: 20dvh; overflow-y: auto; margin-bottom: 16px; padding: 8px 14px; border-radius: 14px; background: var(--soft); }
.sources > div { display: flex; align-items: center; gap: 10px; padding-block: 6px; color: var(--ink); font-weight: 550; }
.sources svg, .folder svg { flex: none; color: var(--active-text); }
.folder svg { margin-right: 9px; vertical-align: middle; }
.time, p { color: var(--sub); font-weight: 400; font-size: 13px; }
progress { width: 100%; margin: 12px 0; accent-color: var(--accent); }
.destination { margin-top: 0.65rem; }
.path {
  max-width: 100%;
  overflow-wrap: anywhere;
  background: transparent;
  border: none;
  padding: 0.5rem 0;
  color: var(--active-text);
  font: inherit;
  text-align: left;
  cursor: pointer;
}
.result, .folder {
  display: block;
  width: 100%;
  border-top: 1px solid var(--el-border-color-lighter);
  padding: 0.75rem 0;
}
.rename { display: flex; gap: 0.5rem; }
.rename .el-input { min-width: 0; }
.result:first-child { border: none; }
.result .el-tag { margin-right: 8px; }
@media (max-width: 740px) { .path { min-height: 44px; min-width: 44px; } }
</style>
