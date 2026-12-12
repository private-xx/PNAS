<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { errorMessage } from '@/api/http'
import type { NodeDto } from '@/api/nodes'
import { findTargets, getAcl, putAcl, type AclEntry, type Target } from '@/api/sharing'
import { isAccessLost } from './useFileLocation'

const props = defineProps<{ node: NodeDto }>()
const emit = defineEmits<{ close: []; lost: [] }>()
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
const locked = computed(() => busy.value || conflict.value || !etag.value)
const presets = { r: '只读', rw: '读写', rwd: '读写删除', '-': '拒绝' }
let searchId = 0
let disposed = false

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
  const request = ++searchId
  selected.value = ''
  targets.value = []
  try {
    const result = await findTargets(props.node.id, query)
    if (disposed || request !== searchId) return
    targets.value = result
    for (const item of result) names.value.set(key(item), item.displayName)
  } catch (reason) {
    if (disposed || request !== searchId) return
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
  busy.value = true
  error.value = ''
  try {
    const acl = await getAcl(props.node.id)
    if (disposed) return
    // 冲突只保留快照供人工比对；新 ETag 永远与刚读到的服务端列表配对。
    if (conflict.value) draft.value = entries.value
    entries.value = acl.entries
    etag.value = acl.etag
    conflict.value = false
    void search('')
  } catch (reason) {
    if (disposed) return
    if (isAccessLost(reason)) emit('lost')
    else error.value = errorMessage(reason, '读取共享设置失败')
  } finally {
    busy.value = false
  }
}

async function save() {
  if (locked.value) return
  busy.value = true
  error.value = ''
  try {
    await putAcl(props.node.id, entries.value, etag.value)
    if (disposed) return
    ElMessage.success('共享设置已保存')
    visible.value = false
  } catch (reason) {
    if (disposed) return
    if (isAccessLost(reason)) emit('lost')
    else if ((reason as { response?: { status?: number } }).response?.status === 412) conflict.value = true
    else error.value = errorMessage(reason, '保存共享设置失败')
  } finally {
    busy.value = false
  }
}

onMounted(load)
onBeforeUnmount(() => { disposed = true })
</script>

<template>
  <el-dialog
    v-model="visible" width="min(620px, 94vw)" top="6vh" :close-on-click-modal="false"
    :close-on-press-escape="!busy" :show-close="!busy" @closed="emit('close')"
  >
    <template #header><strong class="title">共享 · {{ node.name }}</strong></template>
    <div class="share-body">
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
          v-model="selected" fit-input-width filterable remote :remote-method="search" :disabled="locked"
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
          <el-select v-model="item.perms" :disabled="locked" aria-label="权限">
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
  max-height: 10vh;
  overflow-y: auto;
}
.share-body {
  max-height: 62vh;
  overflow-y: auto;
}
p, small {
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}
p { margin: 0 0 0.75rem; }
.draft {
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
.controls .el-select { width: 144px; }
.entry {
  padding: 0.75rem 0;
  border-top: 1px solid var(--el-border-color-lighter);
}
</style>
