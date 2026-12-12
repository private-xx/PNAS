<script setup lang="ts">
import { computed, onMounted, onScopeDispose, ref } from 'vue'
import { errorMessage } from '@/api/http'
import { getHome, listNodes, listSharedRoots, type NodeDto } from '@/api/nodes'
import { isAccessLost, type FileArea } from './useFileLocation'
import { labels, statuses, useFileBatch, type BatchAction, type BatchResult } from './fileBatch'

const props = defineProps<{ rows: NodeDto[]; op: BatchAction; sourceArea: FileArea }>()
const emit = defineEmits<{ close: []; lost: [results: BatchResult[]]; changed: [] }>()
const { start, cancel, retry, canRetry, results, conflicts, busy, cancelled, progress } = useFileBatch(
  props.rows, props.op, results => emit('lost', results), () => emit('changed'),
)
const choosing = props.op === 'move' || props.op === 'copy'
const permanent = props.op === 'permanent'
const confirmed = ref(false)
const names = ref<Record<string, string>>({})
const sources = new Map(props.rows.map(row => [row.id, row]))

// 仅在目标列表成功返回后发布可提交的目录 ID。关闭或切换也要阻断后续的取数请求。
type TargetArea = Exclude<FileArea, 'trash'>
const area = ref<TargetArea>(props.op === 'move' && props.sourceArea === 'shared' ? 'shared' : 'home')
const crumbs = ref<NodeDto[]>([])
const current = computed(() => crumbs.value.at(-1))
const directories = ref<NodeDto[]>([])
const destination = ref<string | null>(null)
const loading = ref(false)
const error = ref('')
let homeId: string | null = null
let request = 0
onScopeDispose(() => { request++ })

function readable(row: NodeDto) {
  return row.kind === 'DIR' && row.capabilities.includes('READ') && !sources.has(row.id)
}

async function browse(next: TargetArea, path: NodeDto[] = [], refresh = false) {
  const sequence = ++request
  area.value = next
  crumbs.value = path
  directories.value = []
  destination.value = null
  loading.value = true
  error.value = ''
  try {
    const shared = next === 'shared'
    if (!shared && !homeId) {
      const home = await getHome()
      if (sequence !== request) return
      homeId = home.id
    }
    function list(depth: number) {
      if (!depth && shared) return listSharedRoots()
      const parentId = depth ? path[depth - 1].id : homeId
      if (!parentId) throw new Error('无法取得目标目录')
      return listNodes(parentId, false, shared ? path[0].id : undefined)
    }
    // 返回上层时重新读取目录能力，不用面包屑里的旧权限决定能否提交。
    if (refresh && path.length) {
      const siblings = await list(path.length - 1)
      if (sequence !== request) return
      const updated = siblings.find(row => row.id === current.value?.id && readable(row))
      if (!updated) {
        crumbs.value = []
        error.value = '目标已不可用，请重新选择目录'
        return
      }
      crumbs.value[path.length - 1] = updated
    }
    const items = await list(path.length)
    if (sequence !== request) return
    directories.value = items.filter(readable)
    if (!current.value) destination.value = shared ? null : homeId
    else if (current.value.capabilities.includes('CREATE')) destination.value = current.value.id
  } catch (reason) {
    if (sequence !== request) return
    if (isAccessLost(reason)) {
      crumbs.value = []
      error.value = '目标已不可用，请重新选择目录'
    } else error.value = errorMessage(reason, '读取目标目录失败')
  } finally {
    if (sequence === request) loading.value = false
  }
}

function confirm() {
  if ((choosing && !destination.value) || busy.value) return
  if (permanent && !confirmed.value) {
    confirmed.value = true
    return
  }
  void start(destination.value)
}

onMounted(() => {
  if (choosing) void browse(area.value)
})
</script>

<template>
  <el-dialog :model-value="true" :title="`${labels[op]} · ${rows.length} 项`" top="6vh" width="min(560px, 94vw)"
    :before-close="() => emit('close')" :close-on-click-modal="false" :close-on-press-escape="!busy">
    <div v-if="results.length" class="body">
      <div v-for="result in results" :key="result.id" class="result">
        <el-tag :type="result.status === 'failed' ? 'danger' : result.status === 'success' ? 'success' : 'info'">
          {{ statuses[result.status] }}
        </el-tag>
        {{ sources.get(result.id)?.name }}
        <span v-if="result.reason"> · {{ result.reason }}</span>
        <template v-if="conflicts.has(result.id)">
          <p>目标冲突，不覆盖或合并。同名时请改名后重试。</p>
          <div class="rename">
            <el-input v-model="names[result.id]" placeholder="输入新的名称" :disabled="busy" />
            <el-button type="primary" :disabled="!canRetry(result.id, names[result.id])"
              @click="retry(result.id, names[result.id])">改名重试</el-button>
          </div>
        </template>
      </div>
    </div>
    <div v-else-if="busy" class="body">
      正在{{ labels[op] }}第 {{ progress }} / {{ rows.length }} 项。取消或关闭只会跳过未开始的项。
    </div>
    <div v-else class="body">
      <div class="sources">
        <div v-for="row in rows" :key="row.id">
          {{ row.name }}<div v-if="permanent" class="time">删除时间：{{ row.trashedAt }}</div>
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
            📁 {{ dir.name }}<span v-if="area === 'shared' && !current">（来自{{ dir.ownerDisplayName }}）</span>
          </button>
        </template>
      </template>
      <p v-else-if="op === 'restore'">恢复后，原共享授权将按当前权限重新生效。遇到同名项将自动改名。</p>
      <p v-else-if="op === 'trash'">将以上内容移入回收站？</p>
      <el-alert v-else type="warning" :closable="false"
        :title="`${confirmed ? '再次确认：' : ''}永久删除上述内容及全部历史版本？此操作不可撤销，不会立即释放空间。`" />
    </div>
    <template #footer>
      <el-button v-if="busy && rows.length > 1 && !results.length" :disabled="cancelled" @click="cancel">
        {{ cancelled ? '等待当前项完成' : '取消未开始项' }}
      </el-button>
      <el-button v-else-if="busy" loading>处理中</el-button>
      <el-button v-else-if="results.length" @click="emit('close')">完成</el-button>
      <template v-else>
        <el-button @click="emit('close')">取消</el-button>
        <el-button :type="permanent || op === 'trash' ? 'danger' : 'primary'" :disabled="choosing && !destination" @click="confirm">
          {{ permanent && !confirmed ? '继续永久删除' : `确认${labels[op]}` }}
        </el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.body { overflow-wrap: anywhere; max-height: 64dvh; overflow-y: auto; }
.sources { max-height: 14dvh; overflow-y: auto; margin-bottom: 0.75rem; font-weight: 600; }
.time { color: var(--el-text-color-secondary); font-weight: 400; }
.destination { margin-top: 0.65rem; }
.path {
  max-width: 100%;
  overflow-wrap: anywhere;
  background: transparent;
  border: none;
  padding: 0.5rem 0;
  color: var(--el-color-primary);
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
</style>
