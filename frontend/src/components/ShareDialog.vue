<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { errorMessage } from '@/api/http'
import type { NodeDto } from '@/api/nodes'
import { findTargets, getAcl, putAcl, type AclEntry, type Target } from '@/api/sharing'
import { isAccessLost } from './useFileLocation'
import { useDialogActive } from './fileBatch'

const props = withDefaults(defineProps<{ node: NodeDto; sourceReady?: boolean }>(), { sourceReady: true })
const emit = defineEmits<{ close: []; lost: []; 'busy-change': [value: boolean] }>()
const visible = ref(true)
const busy = ref(false)
const conflict = ref(false)
const error = ref('')
const etag = ref('')
const entries = ref<AclEntry[]>([])
const draft = ref<AclEntry[] | null>(null)
const selected = ref('')
const targets = ref<Target[]>([])
const names = ref(new Map<string, string>())
const locked = computed(() => !props.sourceReady || busy.value || conflict.value || !etag.value)
const presets = { r: '只读', rw: '读写', rwd: '读写删除', '-': '拒绝' }
let searchId = 0
const active = useDialogActive()
watch(busy, value => emit('busy-change', value), { flush: 'sync' })

function key(item: Target | AclEntry) {
  return `${item.principalType}:${item.principalId}`
}

function label(item: Target | AclEntry) {
  const type = item.principalType === 'GROUP' ? '组' : '用户'
  return `${type} · ${names.value.get(key(item)) || item.principalId}`
}

function exists(target: Target) {
  return entries.value.some(item => key(item) === key(target))
}

async function search(query: string) {
  if (!active() || !visible.value || locked.value) return
  const request = ++searchId
  selected.value = ''
  targets.value = []
  try {
    const result = await findTargets(props.node.id, query)
    if (!active() || !visible.value || request !== searchId) return
    targets.value = result
    for (const item of result) names.value.set(key(item), item.displayName)
  } catch (reason) {
    if (!active() || !visible.value || request !== searchId) return
    if (isAccessLost(reason)) emit('lost')
    else ElMessage.error(errorMessage(reason, '查找共享对象失败'))
  }
}

function add() {
  const target = targets.value.find(item => key(item) === selected.value)
  if (locked.value || !target || exists(target)) return
  const { principalType, principalId } = target
  entries.value.push({ principalType, principalId, perms: 'r', inherit: true })
  selected.value = ''
}

async function load() {
  if (!active() || !visible.value || busy.value) return
  searchId++
  busy.value = true
  error.value = ''
  try {
    const acl = await getAcl(props.node.id)
    if (!active()) return
    // 冲突只保留快照供人工比对；新 ETag 永远与刚读到的服务端列表配对。
    if (conflict.value) draft.value = entries.value
    entries.value = acl.entries
    etag.value = acl.etag
    conflict.value = false
  } catch (reason) {
    if (!active()) return
    if (isAccessLost(reason)) emit('lost')
    else error.value = errorMessage(reason, '读取共享设置失败')
    return
  } finally {
    if (active()) busy.value = false
  }
  void search('')
}

async function save() {
  if (!active() || !visible.value || locked.value) return
  searchId++
  busy.value = true
  error.value = ''
  try {
    await putAcl(props.node.id, entries.value, etag.value)
    if (!active()) return
    ElMessage.success('共享设置已保存')
    visible.value = false
  } catch (reason) {
    if (!active()) return
    if (isAccessLost(reason)) emit('lost')
    else if ((reason as { response?: { status?: number } }).response?.status === 412) conflict.value = true
    else error.value = errorMessage(reason, '保存共享设置失败')
  } finally {
    if (active()) busy.value = false
  }
}

onMounted(load)
</script>

<template>
  <el-dialog
    v-model="visible" title="共享设置" class="file-operation" width="min(540px, 92vw)" align-center append-to-body :close-on-click-modal="false"
    :close-on-press-escape="!busy" :show-close="!busy" @closed="emit('close')"
  >
    <div class="share-body">
      <strong class="title">{{ node.name }}</strong>
      <p v-if="busy" role="status">正在处理…</p>
      <p>撤销只移除这一条共享授权。其他授权仍可能生效，历史文件的所有者仍有所有权。</p>
      <el-alert v-if="conflict" type="warning" :closable="false" title="共享设置已变更，请重新加载后对照本地草稿修改。" />
      <el-alert v-if="error" type="error" :closable="false" :title="error" />
      <section v-if="draft" class="draft">
        <strong>本地草稿（仅供比对）</strong>
        <div v-if="!draft.length">无直接授权</div>
        <div v-for="item in draft" :key="key(item)">
          {{ label(item) }} <small v-if="names.has(key(item))">{{ item.principalId }}</small>
          · {{ item.perms }} · {{ item.inherit ? '向下继承' : '不继承' }}
        </div>
      </section>
      <strong v-if="draft">重新加载的共享设置</strong>
      <div class="search">
        <el-select
          v-model="selected" fit-input-width filterable remote :remote-method="search" :disabled="locked" popper-class="file-options"
          placeholder="搜索用户或组" no-data-text="未找到可授权对象" aria-label="搜索用户或组"
        >
          <el-option
            v-for="item in targets" :key="key(item)" class="candidate"
            :value="key(item)" :label="label(item)" :disabled="exists(item)"
          >
            {{ label(item) }} <small>{{ item.principalId }}</small>
          </el-option>
        </el-select>
        <el-button :disabled="locked || !selected" @click="add">添加</el-button>
      </div>
      <p v-if="!entries.length && etag">暂无直接授权</p>
      <div v-for="(item, index) in entries" :key="key(item)" class="entry">
        <div>
          {{ label(item) }}
          <small v-if="names.has(key(item))">{{ item.principalId }}</small>
        </div>
        <div class="controls">
          <el-select v-model="item.perms" :disabled="locked" aria-label="权限" popper-class="file-options">
            <el-option v-if="!Object.hasOwn(presets, item.perms)" :value="item.perms" :label="`原权限 ${item.perms}`" />
            <el-option v-for="(name, value) in presets" :key="value" :value="value" :label="`${name} (${value})`" />
          </el-select>
          <el-checkbox v-model="item.inherit" :disabled="locked">向下继承</el-checkbox>
          <el-button type="danger" text :disabled="locked" @click="entries.splice(index, 1)">撤销</el-button>
        </div>
      </div>
    </div>
    <template #footer>
      <el-button :disabled="busy" @click="visible = false">取消</el-button>
      <el-button v-if="conflict || !etag" :disabled="busy" @click="load">重新加载</el-button>
      <el-button type="primary" :disabled="locked" :loading="busy" @click="save">保存</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.title, .share-body {
  overflow-wrap: anywhere;
}
.title {
  display: block;
  margin-bottom: 8px;
  color: var(--ink);
}
p, small {
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}
p { margin: 0 0 0.75rem; }
.draft {
  border-radius: 12px;
  background: var(--el-fill-color-light);
  padding: 0.75rem;
  line-height: 1.7;
  margin-bottom: 0.75rem;
}
.search, .controls {
  display: flex;
  gap: 0.5rem;
  align-items: center;
  margin-top: 0.5rem;
}
.candidate {
  height: auto;
  line-height: 1.5;
  white-space: normal;
  overflow-wrap: anywhere;
  padding-block: 0.4rem;
}
.candidate small { display: block; }
.search { margin-bottom: 0.75rem; }
.search .el-select { min-width: 0; }
.controls { flex-wrap: wrap; }
.controls .el-select { width: 144px; flex: 1 0 130px; }
.entry {
  padding: 0.75rem 0;
  border-top: 1px solid var(--el-border-color-lighter);
}
@media (max-width: 740px) {
  .controls .el-select { flex-basis: 100%; }
  .controls { justify-content: space-between; }
  .controls .el-checkbox, :global(.file-options .el-select-dropdown__item) { min-height: 44px; }
}
</style>
